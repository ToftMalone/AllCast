package com.allcast.stream

import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.FrameSubscription
import com.allcast.capture.pumpOnThread
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import java.io.Closeable
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** What HLS segments are made of. */
enum class HlsContainer(val extension: String, val mimeType: String) {
    /** MPEG-TS segments: every HLS player, Apple TVs, LG and Samsung players. */
    Ts("ts", MimeTypes.MPEG_TS),

    /** fMP4 (CMAF) segments with an `EXT-X-MAP` init segment. */
    Fmp4("m4s", MimeTypes.MP4),
}

/** One finished segment. */
class HlsSegment(
    val sequence: Long,
    val name: String,
    val durationS: Double,
    val bytes: ByteArray,
    /** Wall clock of its first frame (EXT-X-PROGRAM-DATE-TIME). */
    val startedAtMs: Long,
    /** The first after a format change (EXT-X-DISCONTINUITY). */
    val discontinuity: Boolean,
    /** fMP4: the init segment it needs (EXT-X-MAP). */
    val initName: String?,
)

/**
 * A live HLS media playlist (RFC 8216 and Apple's authoring spec): a sliding window of the last segments, a fixed
 * EXT-X-TARGETDURATION, EXT-X-PROGRAM-DATE-TIME on every segment, EXT-X-DISCONTINUITY (and its sequence) after a
 * format change, EXT-X-ENDLIST once over.
 */
object HlsPlaylist {
    fun render(
        segments: List<HlsSegment>,
        targetDurationS: Int,
        discontinuitySequence: Long,
        ended: Boolean,
        container: HlsContainer,
    ): String {
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:").append(if (container == HlsContainer.Fmp4) 7 else 3).append('\n')
        sb.append("#EXT-X-TARGETDURATION:").append(targetDurationS).append('\n')
        sb.append("#EXT-X-MEDIA-SEQUENCE:").append(segments.firstOrNull()?.sequence ?: 0).append('\n')
        sb.append("#EXT-X-DISCONTINUITY-SEQUENCE:").append(discontinuitySequence).append('\n')
        sb.append("#EXT-X-INDEPENDENT-SEGMENTS\n")
        var map: String? = null
        for ((i, s) in segments.withIndex()) {
            if (s.discontinuity && i > 0) sb.append("#EXT-X-DISCONTINUITY\n")
            if (s.initName != null && s.initName != map) {
                sb.append("#EXT-X-MAP:URI=\"").append(s.initName).append("\"\n")
                map = s.initName
            }
            sb.append("#EXT-X-PROGRAM-DATE-TIME:").append(isoDate(s.startedAtMs)).append('\n')
            sb.append("#EXTINF:").append(String.format(Locale.ROOT, "%.3f", s.durationS)).append(",\n")
            sb.append(s.name).append('\n')
        }
        if (ended) sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    private val iso = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }

    fun isoDate(ms: Long): String = iso.get()!!.format(Date(ms))
}

/**
 * Cuts the bus's frames into HLS segments: a segment starts on a video key frame once the current one has lasted
 * about [targetDurationS] (so the encoder's key-frame interval should be the target duration, StreamRequest
 * .keyFrameIntervalS). [onKeyFrameNeeded] runs when a segment is due and no key frame came: the bus then asks the
 * encoder for one. A new format (frame generation) starts a new segment with a discontinuity.
 * Audio-only streams are cut on time.
 */
class HlsSegmenter(
    private val container: HlsContainer,
    private var video: VideoFormat?,
    private var audio: AudioFormat?,
    val targetDurationS: Int = 2,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onKeyFrameNeeded: () -> Unit = {},
) {
    private var sequence = 0L
    private var generation = video?.generation ?: 0
    private var initVersion = 0
    private var ts: TsMuxer? = null
    private var fmp4: Fmp4Fragmenter? = null
    private val current = ByteArrayOutputStream()
    private var segStartUs = Long.MIN_VALUE
    private var segStartWall = 0L
    private var nextDiscontinuity = false
    private var lastPtsUs = Long.MIN_VALUE

    /** fMP4: the current init segment and its name. */
    var init: Pair<String, ByteArray>? = null
        private set

    init { openMuxer() }

    private fun openMuxer() {
        when (container) {
            HlsContainer.Ts -> ts = ts?.also { it.reset(video, audio) } ?: TsMuxer(video, audio)
            HlsContainer.Fmp4 -> {
                val m = Fmp4Muxer(video, audio)
                fmp4 = Fmp4Fragmenter(m, Fmp4Fragmenter.Mode.PerSegment)
                initVersion++
                init = "init$initVersion.mp4" to m.initSegment()
            }
        }
    }

    /** Segments finished by [frame] (zero or one). */
    fun write(frame: EncodedFrame): List<HlsSegment> {
        val out = ArrayList<HlsSegment>(1)
        if (frame.track == Track.Video && frame.generation != generation) {
            // New format: close the segment, start again with the new parameters.
            finish(frame.ptsUs)?.let { out += it }
            generation = frame.generation
            nextDiscontinuity = true
            openMuxer()
        }
        val hasVideo = video != null
        if (segStartUs == Long.MIN_VALUE) {
            // The first segment starts on a key frame.
            if (hasVideo && !(frame.track == Track.Video && frame.key)) return out
            segStartUs = frame.ptsUs
            segStartWall = clock()
        }
        val age = frame.ptsUs - segStartUs
        val due = age >= targetDurationS * 1_000_000L - CUT_TOLERANCE_US
        val cutHere = if (hasVideo) frame.track == Track.Video && frame.key && due && age > 0 else due
        if (cutHere) {
            when (container) {
                HlsContainer.Ts -> {
                    finish(frame.ptsUs)?.let { out += it }
                    current.write(ts!!.write(frame))
                }
                HlsContainer.Fmp4 -> {
                    // The fragmenter holds the previous frame back: writing the key frame completes it.
                    fmp4!!.write(frame)
                    current.write(fmp4!!.cutBefore())
                    out += seal(frame.ptsUs)
                }
            }
            segStartUs = frame.ptsUs
            segStartWall = clock()
        } else {
            if (hasVideo && due && age > targetDurationS * 1_000_000L) onKeyFrameNeeded()
            when (container) {
                HlsContainer.Ts -> current.write(ts!!.write(frame))
                HlsContainer.Fmp4 -> fmp4!!.write(frame).forEach { current.write(it) }
            }
        }
        lastPtsUs = maxOf(lastPtsUs, frame.ptsUs)
        return out
    }

    /** Ends the stream: the last, partial segment. */
    fun flush(): HlsSegment? {
        if (segStartUs == Long.MIN_VALUE) return null
        if (container == HlsContainer.Fmp4) current.write(fmp4!!.cut())
        val end = if (lastPtsUs > segStartUs) lastPtsUs + 33_333 else segStartUs + 33_333
        return if (current.size() > 0) seal(end) else null
    }

    private fun finish(endUs: Long): HlsSegment? {
        if (segStartUs == Long.MIN_VALUE) return null
        if (container == HlsContainer.Fmp4) current.write(fmp4!!.cut())
        if (current.size() == 0) return null
        return seal(endUs)
    }

    private fun seal(endUs: Long): HlsSegment {
        val seq = sequence++
        val s = HlsSegment(
            seq,
            "seg$seq.${container.extension}",
            ((endUs - segStartUs).coerceAtLeast(1)) / 1_000_000.0,
            current.toByteArray(),
            segStartWall,
            nextDiscontinuity,
            init?.first,
        )
        nextDiscontinuity = false
        current.reset()
        return s
    }

    fun updateFormats(video: VideoFormat?, audio: AudioFormat?) {
        this.video = video
        this.audio = audio
    }

    private companion object {
        const val CUT_TOLERANCE_US = 150_000L
    }
}

/**
 * A live HLS stream served by a lease (docs/cast-core.md §5): `<prefix>/index.m3u8`, its segments and (fMP4) init
 * segments, CORS on. It subscribes to [bus] itself ([start]) and keeps a window of [windowSize] segments in the
 * playlist (Apple asks for at least six), still serving the [keepAfter] segments that just left it for players that
 * are fetching them. [close] ends the playlist with EXT-X-ENDLIST and stops reading the bus.
 *
 * Start it after MirrorSource.open() (the bus then has its formats), with StreamRequest.keyFrameIntervalS equal to
 * [targetDurationS], and hand [playlistUrl] to the receiver once [awaitReady] is true.
 */
class HlsLiveStream(
    private val lease: HttpLease,
    private val bus: FrameBus,
    private val prefix: String = "hls",
    val container: HlsContainer = HlsContainer.Ts,
    val targetDurationS: Int = 2,
    private val windowSize: Int = 6,
    private val keepAfter: Int = 4,
) : Closeable {
    private val segmenter = HlsSegmenter(container, bus.video.value, bus.audio.value, targetDurationS, onKeyFrameNeeded = { bus.requestKeyFrame() })
    private val window = ArrayDeque<HlsSegment>()
    private val retired = ArrayDeque<HlsSegment>()
    private var discontinuitySequence = 0L
    @Volatile private var playlist: ByteArray? = null
    private var ended = false
    private var declaredTarget = targetDurationS
    private val publishedInits = HashSet<String>()
    private var generation = bus.video.value?.generation ?: 0
    private var subscription: FrameSubscription? = null
    private val readyLatch = java.util.concurrent.CountDownLatch(1)

    /** The playlist's URL, to hand to the receiver. */
    val playlistUrl: String = lease.publish("$prefix/index.m3u8", DynamicResource(MimeTypes.HLS_PLAYLIST) { playlist })

    /** True once the first segment is out (a receiver given the URL earlier would find no playlist yet: 404). */
    val ready: Boolean get() = playlist != null

    /** Waits until the first segment is out; false on timeout. */
    fun awaitReady(timeoutMs: Long): Boolean = readyLatch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    /** Subscribes to the bus and segments what comes, on its own thread. */
    fun start(): HlsLiveStream {
        val sub = bus.subscribe("hls-$prefix", maxLatencyMs = 4000L * targetDurationS)
        subscription = sub
        sub.pumpOnThread("allcast-hls") { write(it) }
        return this
    }

    @Synchronized
    fun write(frame: EncodedFrame) {
        if (ended) return
        if (frame.track == Track.Video && frame.generation != generation) {
            generation = frame.generation
            segmenter.updateFormats(bus.video.value, bus.audio.value)
        }
        val init = segmenter.init
        if (init != null && publishedInits.add(init.first)) lease.publish("$prefix/${init.first}", BytesResource(init.second, MimeTypes.MP4))
        segmenter.write(frame).forEach { add(it) }
        // A new init segment (format change) is published before the segments that need it.
        segmenter.init?.let { i -> if (publishedInits.add(i.first)) lease.publish("$prefix/${i.first}", BytesResource(i.second, MimeTypes.MP4)) }
    }

    private fun add(s: HlsSegment) {
        lease.publish("$prefix/${s.name}", BytesResource(s.bytes, container.mimeType))
        window.addLast(s)
        while (window.size > windowSize) {
            val old = window.removeFirst()
            if (window.firstOrNull()?.discontinuity == true) discontinuitySequence++
            retired.addLast(old)
        }
        while (retired.size > keepAfter) lease.unpublish("$prefix/${retired.removeFirst().name}")
        // EXT-X-TARGETDURATION must not change: it only grows if a segment ever ran longer (no key frame in time).
        declaredTarget = maxOf(declaredTarget, kotlin.math.round(s.durationS).toInt())
        render()
        readyLatch.countDown()
    }

    private fun render() {
        playlist = HlsPlaylist.render(window.toList(), declaredTarget, discontinuitySequence, ended, container).toByteArray(Charsets.UTF_8)
    }

    @Synchronized
    override fun close() {
        subscription?.close()
        if (ended) return
        segmenter.flush()?.let { add(it) }
        ended = true
        render()
    }
}
