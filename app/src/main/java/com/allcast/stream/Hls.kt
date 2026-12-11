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
 * Cuts the bus's frames into HLS segments: a segment starts on a video key frame (SPS and PPS before it) once the
 * current one has lasted about [targetDurationS] (so the encoder's key-frame interval should be the target duration,
 * StreamRequest.keyFrameIntervalS). Segments stay within the target: as soon as a segment is due and its frame is no
 * key frame, [onKeyFrameNeeded] asks the bus for one (`force` false, debounced), and once the segment runs past the
 * target it asks with `force` true; an encoder that counts frames on a still screen (frames repeated every 100 ms)
 * would otherwise put its key frames seconds late, and RFC 8216 §4.3.3.1 wants every EXTINF, rounded, within the
 * target. A new format (frame generation) starts a new segment with a discontinuity. Audio-only streams are cut on
 * time.
 */
class HlsSegmenter(
    private val container: HlsContainer,
    private var video: VideoFormat?,
    private var audio: AudioFormat?,
    val targetDurationS: Int = 2,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onKeyFrameNeeded: (force: Boolean) -> Unit = {},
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
    private var lastVideoPtsUs = Long.MIN_VALUE
    private var askedThisSegment = 0

    /** Video frames whose time stamp did not increase (B-frames, which the TS muxer cannot order: DTS = PTS). */
    var videoPtsBackwards = 0
        private set

    /** Whether the stream carries audio (in the PMT, or an fMP4 track). */
    val hasAudio: Boolean get() = audio != null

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
        if (frame.track == Track.Video) {
            if (lastVideoPtsUs != Long.MIN_VALUE && frame.ptsUs <= lastVideoPtsUs) videoPtsBackwards++
            lastVideoPtsUs = frame.ptsUs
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
            askedThisSegment = 0
        } else {
            if (hasVideo && due && frame.track == Track.Video) {
                // Due and no key frame: ask for one now; past the target, insist.
                val late = age > targetDurationS * 1_000_000L + LATE_US
                if (askedThisSegment == 0 || late) {
                    onKeyFrameNeeded(late)
                    askedThisSegment++
                }
            }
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
        askedThisSegment = 0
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
        /** Past the target by this much without a key frame: the request is forced (no debounce). */
        const val LATE_US = 200_000L
    }
}

/** A request a receiver made for the stream (the technical journal shows them: did the TV fetch anything at all?). */
data class HlsFetch(
    /** `index.m3u8`, `seg12.ts`… */
    val name: String,
    val method: String,
    val client: String,
    val userAgent: String?,
    val range: String?,
    val httpVersion: String,
    /** How long serving took, in ms. */
    val ms: Long,
    /** The I/O error that cut it, if any. */
    val error: String? = null,
)

/** What the live stream holds now, for the technical journal. */
data class HlsStats(
    val targetDurationS: Int,
    val segments: Int,
    /** The EXTINF of each segment of the window, oldest first. */
    val durationsS: List<Double>,
    val mediaSequence: Long,
    val hasAudio: Boolean,
    /** Segments whose EXTINF, rounded, went over the target (RFC 8216 §4.3.3.1). */
    val overTarget: Int,
    val longestS: Double,
    val videoPtsBackwards: Int,
    val playlistFetches: Int,
    val segmentFetches: Int,
    val lastSegmentFetched: String?,
) {
    val windowS: Double get() = durationsS.sum()

    /** One line: `target 4 s, 4 segments (3.97 4.02 3.95 4.00 = 15.9 s), seq 0, audio yes`. */
    fun describe(): String = buildString {
        append("target ").append(targetDurationS).append(" s, ").append(segments).append(" segments (")
        append(durationsS.joinToString(" ") { String.format(Locale.ROOT, "%.2f", it) })
        append(String.format(Locale.ROOT, " = %.1f s), seq %d, audio %s", windowS, mediaSequence, if (hasAudio) "yes" else "no"))
        if (overTarget > 0) append(String.format(Locale.ROOT, ", %d over target (longest %.2f s)", overTarget, longestS))
        if (videoPtsBackwards > 0) append(", video pts backwards x").append(videoPtsBackwards)
    }
}

/**
 * A live playlist a player may start: RFC 8216 §6.3.3 keeps a client from starting on a segment less than three target
 * durations from the end of a playlist without EXT-X-ENDLIST, so the window must hold at least that much media, in at
 * least [MIN_START_SEGMENTS] segments. A playlist with one 2-second segment has no legal start point at all, and a
 * third-party receiver (the AirPlay receiver SDK of Philips, Sony and TCL TVs) can then wait forever.
 */
object HlsLiveStart {
    const val MIN_START_SEGMENTS = 3

    fun ready(durationsS: List<Double>, targetDurationS: Int): Boolean =
        durationsS.size >= MIN_START_SEGMENTS && durationsS.sum() >= 3.0 * targetDurationS
}

/**
 * A live HLS stream served by a lease (docs/cast-core.md §5): `<prefix>/index.m3u8`, its segments and (fMP4) init
 * segments, CORS on. It subscribes to [bus] itself ([start]) and keeps a window of [windowSize] segments in the
 * playlist (Apple asks for at least six), still serving the [keepAfter] segments that just left it for players that
 * are fetching them. [close] ends the playlist with EXT-X-ENDLIST and stops reading the bus.
 *
 * EXT-X-TARGETDURATION is [targetDurationS] from the first playlist to the last (RFC 8216 §6.2.1: it MUST NOT
 * change); the segmenter keeps the segments within it.
 *
 * Start it after MirrorSource.open() (the bus then has its formats), with StreamRequest.keyFrameIntervalS equal to
 * [targetDurationS], and hand [playlistUrl] to the receiver once [awaitLiveStart] is true. [onFetch] sees every
 * request a receiver makes for it.
 */
class HlsLiveStream(
    private val lease: HttpLease,
    private val bus: FrameBus,
    private val prefix: String = "hls",
    val container: HlsContainer = HlsContainer.Ts,
    val targetDurationS: Int = 2,
    private val windowSize: Int = 6,
    private val keepAfter: Int = 4,
    private val onFetch: ((HlsFetch) -> Unit)? = null,
) : Closeable {
    private val segmenter = HlsSegmenter(container, bus.video.value, bus.audio.value, targetDurationS, onKeyFrameNeeded = { force -> bus.requestKeyFrame(force) })
    private val window = ArrayDeque<HlsSegment>()
    private val retired = ArrayDeque<HlsSegment>()
    private var discontinuitySequence = 0L
    @Volatile private var playlist: ByteArray? = null
    @Volatile private var ended = false
    @Volatile private var startReady = false
    private var overTarget = 0
    private var longestS = 0.0
    private val playlistFetches = java.util.concurrent.atomic.AtomicInteger()
    private val segmentFetches = java.util.concurrent.atomic.AtomicInteger()
    @Volatile private var lastSegmentFetched: String? = null
    private val startSignal = Object()
    private val publishedInits = HashSet<String>()
    private var generation = bus.video.value?.generation ?: 0
    private var subscription: FrameSubscription? = null
    private val readyLatch = java.util.concurrent.CountDownLatch(1)

    /** The playlist's URL, to hand to the receiver. */
    val playlistUrl: String = publish("index.m3u8", DynamicResource(MimeTypes.HLS_PLAYLIST) { playlist })

    /** True once the first segment is out (a receiver given the URL earlier would find no playlist yet: 404). */
    val ready: Boolean get() = playlist != null

    /** Waits until the first segment is out; false on timeout. */
    fun awaitReady(timeoutMs: Long): Boolean = readyLatch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)

    /** True once the playlist has a legal live start point ([HlsLiveStart]). */
    val liveStartReady: Boolean get() = startReady

    /**
     * Waits until the playlist has a legal live start point ([HlsLiveStart]): about 3 to 4 segments. False on timeout
     * or once the stream is closed.
     */
    fun awaitLiveStart(timeoutMs: Long): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        synchronized(startSignal) {
            while (true) {
                if (liveStartReady) return true
                if (ended) return false
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) return false
                (startSignal as Object).wait(left)
            }
        }
    }

    /** What the stream holds now and what receivers fetched. */
    @Synchronized
    fun stats(): HlsStats = HlsStats(
        targetDurationS = targetDurationS,
        segments = window.size,
        durationsS = window.map { it.durationS },
        mediaSequence = window.firstOrNull()?.sequence ?: 0,
        hasAudio = segmenter.hasAudio,
        overTarget = overTarget,
        longestS = longestS,
        videoPtsBackwards = segmenter.videoPtsBackwards,
        playlistFetches = playlistFetches.get(),
        segmentFetches = segmentFetches.get(),
        lastSegmentFetched = lastSegmentFetched,
    )

    /** The playlist as served now (null before the first segment). */
    val playlistText: String? get() = playlist?.toString(Charsets.UTF_8)

    /** Publishes [resource] at `<prefix>/<name>`, counting and reporting the requests made for it. */
    private fun publish(name: String, resource: HttpResource): String = lease.publish("$prefix/$name") { exchange ->
        val r = exchange.request
        if (name.endsWith(".m3u8")) playlistFetches.incrementAndGet()
        else if (!name.startsWith("init")) { segmentFetches.incrementAndGet(); lastSegmentFetched = name }
        val t0 = System.nanoTime()
        var error: String? = null
        try {
            resource.serve(exchange)
        } catch (e: java.io.IOException) {
            error = e.javaClass.simpleName
            throw e
        } finally {
            onFetch?.let { report ->
                runCatching {
                    report(
                        HlsFetch(
                            name, r.method, r.remote.hostAddress ?: "?", r.header("user-agent"), r.header("range"),
                            r.version, (System.nanoTime() - t0) / 1_000_000, error,
                        ),
                    )
                }
            }
        }
    }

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
        if (init != null && publishedInits.add(init.first)) publish(init.first, BytesResource(init.second, MimeTypes.MP4))
        segmenter.write(frame).forEach { add(it) }
        // A new init segment (format change) is published before the segments that need it.
        segmenter.init?.let { i -> if (publishedInits.add(i.first)) publish(i.first, BytesResource(i.second, MimeTypes.MP4)) }
    }

    private fun add(s: HlsSegment) {
        publish(s.name, BytesResource(s.bytes, container.mimeType))
        window.addLast(s)
        while (window.size > windowSize) {
            val old = window.removeFirst()
            if (window.firstOrNull()?.discontinuity == true) discontinuitySequence++
            retired.addLast(old)
        }
        while (retired.size > keepAfter) lease.unpublish("$prefix/${retired.removeFirst().name}")
        // EXT-X-TARGETDURATION never changes (RFC 8216 §6.2.1); a segment that still ran over is counted for the journal.
        if (kotlin.math.round(s.durationS) > targetDurationS) overTarget++
        longestS = maxOf(longestS, s.durationS)
        startReady = HlsLiveStart.ready(window.map { it.durationS }, targetDurationS)
        render()
        readyLatch.countDown()
        synchronized(startSignal) { (startSignal as Object).notifyAll() }
    }

    private fun render() {
        playlist = HlsPlaylist.render(window.toList(), targetDurationS, discontinuitySequence, ended, container).toByteArray(Charsets.UTF_8)
    }

    @Synchronized
    override fun close() {
        subscription?.close()
        if (ended) return
        segmenter.flush()?.let { add(it) }
        ended = true
        render()
        synchronized(startSignal) { (startSignal as Object).notifyAll() }
    }
}
