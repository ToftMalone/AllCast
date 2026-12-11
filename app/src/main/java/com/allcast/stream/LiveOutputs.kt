package com.allcast.stream

import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.FrameSubscription
import com.allcast.capture.Track
import com.allcast.capture.pumpOnThread
import java.io.Closeable

/**
 * The screen as an endless MPEG-TS served over HTTP (docs/cast-core.md §5): a DLNA renderer's live URL, or mpegts.js
 * in a browser. Subscribes to [bus], muxes, and writes into a [LiveResource] published at [name]; each reader starts
 * at PAT/PMT + an IDR, and a key frame is asked for whenever one joins.
 *
 * [framing] is how the body ends on HTTP/1.1 (HTTP/1.0 readers always get a close-delimited body); [headers] are
 * added to the answer (DLNA's `transferMode.dlna.org`, `contentFeatures.dlna.org`). [padding]: a floor under each
 * reader's byte rate made of MPEG-TS null packets ([TsMuxer.nullPacket], see [LivePadding]); [freshStartMs]: how old
 * the IDR a reader starts on may be (see [LiveResource]).
 *
 * Each start point carries its media time ([LiveReaderStats.startPosition], µs), and the output remembers when each
 * video frame of the last [HISTORY] was captured ([capturedAtUs]): a renderer's playback position (its RelTime, counted
 * from the frame it started on) then gives its latency. [drain] slows the media clock down ([TsMuxer.drain]).
 */
class TsLiveOutput(
    lease: HttpLease,
    private val bus: FrameBus,
    name: String = "live.ts",
    framing: LiveFraming = LiveFraming.Chunked,
    headers: Map<String, String> = emptyMap(),
    mimeType: String = MimeTypes.MPEG_TS,
    padding: LivePadding? = null,
    freshStartMs: Long? = null,
) : Closeable {
    val resource = LiveResource(
        mimeType, framing, headers, onReaderJoined = { bus.requestKeyFrame(force = true) },
        padding = padding, freshStartMs = freshStartMs,
    )
    val url: String = lease.publish(name, resource)
    private var muxer = TsMuxer(bus.video.value, bus.audio.value)
    private var generation = bus.video.value?.generation ?: 0
    private var subscription: FrameSubscription? = null
    /** (media time, capture time) of the recent video frames, in µs, oldest first. */
    private val history = ArrayDeque<LongArray>()

    fun start(): TsLiveOutput {
        val sub = bus.subscribe("ts-live", maxLatencyMs = 2000)
        subscription = sub
        sub.pumpOnThread("allcast-ts-live") { write(it) }
        return this
    }

    @Synchronized
    fun write(frame: EncodedFrame) {
        if (frame.track == Track.Video && frame.generation != generation) {
            generation = frame.generation
            muxer.reset(bus.video.value, bus.audio.value)
        }
        val bytes = muxer.write(frame)
        val media = if (frame.track == Track.Video) muxer.lastVideoMediaUs else null
        if (media != null && bytes.isNotEmpty()) {
            history.addLast(longArrayOf(media, frame.ptsUs))
            while (history.size > HISTORY) history.removeFirst()
        }
        resource.write(bytes, startPoint = frame.track == Track.Video && frame.key, position = media)
    }

    /** When the video frame at media time [mediaUs] (the last one at or before it) was captured, µs on nanoTime's base. */
    @Synchronized
    fun capturedAtUs(mediaUs: Long): Long? = history.lastOrNull { it[0] <= mediaUs }?.get(1)

    /** The media clock runs at [rate] × real time until [maxUs] are gained, or [stopDrain] (see [TsMuxer.drain]). */
    @Synchronized
    fun drain(rate: Double, maxUs: Long) = muxer.drain(rate, maxUs)

    @Synchronized
    fun stopDrain() = muxer.stopDrain()

    /** Media time gained on real time so far, µs. */
    val drainedUs: Long @Synchronized get() = muxer.drainedUs

    /** Whether the media clock runs slow now. */
    val draining: Boolean @Synchronized get() = muxer.draining

    override fun close() {
        subscription?.close()
        resource.close()
    }

    companion object {
        /** A floor of [floorBitsPerSecond] made of MPEG-TS null packets, and a burst of [burstBytes] at the start. */
        fun nullPadding(floorBitsPerSecond: Long, burstBytes: Int): LivePadding =
            LivePadding(floorBitsPerSecond / 8, burstBytes, TsMuxer.nullPacket())

        /** Video frames remembered for [capturedAtUs]: 30 s at 30 fps. */
        const val HISTORY = 900
    }
}

/**
 * The screen as fMP4 fragments, one per frame (docs/cast-core.md §5): for MSE in a browser or a custom Cast
 * receiver. [sink] gets the init segment first ([Fmp4Muxer.initSegment], again after a format change), then each
 * `moof+mdat`. Use it with a WebSocket (`ws.send(bytes)` in [sink]) or a [LiveResource]. [mimeType] is what to pass
 * to `MediaSource.addSourceBuffer`.
 */
class Fmp4LiveOutput(
    private val bus: FrameBus,
    private val sink: (bytes: ByteArray, isInit: Boolean) -> Unit,
) : Closeable {
    private var fragmenter: Fmp4Fragmenter? = null
    private var generation = Int.MIN_VALUE
    private var subscription: FrameSubscription? = null

    /** The current codecs string for MSE, once the first frame went out. */
    @Volatile var mimeType: String? = null
        private set

    fun start(): Fmp4LiveOutput {
        val sub = bus.subscribe("fmp4-live", maxLatencyMs = 1000)
        subscription = sub
        sub.pumpOnThread("allcast-fmp4-live") { write(it) }
        return this
    }

    @Synchronized
    fun write(frame: EncodedFrame) {
        if (fragmenter == null || (frame.track == Track.Video && frame.generation != generation)) {
            if (frame.track != Track.Video || !frame.key) return
            generation = frame.generation
            val m = Fmp4Muxer(bus.video.value, bus.audio.value)
            fragmenter = Fmp4Fragmenter(m)
            mimeType = m.mimeType
            sink(m.initSegment(), true)
        }
        fragmenter!!.write(frame).forEach { sink(it, false) }
    }

    override fun close() {
        subscription?.close()
    }
}
