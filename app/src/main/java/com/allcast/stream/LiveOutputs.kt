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
        resource.write(bytes, startPoint = frame.track == Track.Video && frame.key)
    }

    override fun close() {
        subscription?.close()
        resource.close()
    }

    companion object {
        /** A floor of [floorBitsPerSecond] made of MPEG-TS null packets, and a burst of [burstBytes] at the start. */
        fun nullPadding(floorBitsPerSecond: Long, burstBytes: Int): LivePadding =
            LivePadding(floorBitsPerSecond / 8, burstBytes, TsMuxer.nullPacket())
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
