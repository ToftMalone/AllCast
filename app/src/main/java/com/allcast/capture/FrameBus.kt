package com.allcast.capture

import java.io.Closeable
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class Track { Video, Audio }

/** How the audio track is coded. */
enum class AudioCodec {
    /** AAC-LC, raw frames of 1024 samples (no ADTS header), [AudioFormat.config] = AudioSpecificConfig. */
    Aac,

    /** Signed 16-bit little-endian PCM, interleaved, for protocols that encode it themselves (Opus, ALAC…). */
    Pcm16,
}

/**
 * One encoded frame on the [FrameBus].
 * - Video: one H.264 access unit in Annex-B (start codes). A key frame (IDR) always begins with its SPS and PPS.
 * - Audio: one raw AAC frame (1024 samples), or a block of PCM ([AudioCodec.Pcm16]).
 * [ptsUs] is on the CLOCK_MONOTONIC base (System.nanoTime / 1000), shared by both tracks. [generation] changes
 * when the encoder restarts with a new format (rotation, quality): consumers then re-read [FrameBus.video].
 */
class EncodedFrame(
    val track: Track,
    val data: ByteArray,
    val ptsUs: Long,
    val key: Boolean,
    val generation: Int = 0,
)

/** The video stream's format: what a muxer needs before the first frame. */
data class VideoFormat(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    /** Sequence and picture parameter sets, without start codes. */
    val sps: ByteArray,
    val pps: ByteArray,
    val generation: Int = 0,
) {
    /** RFC 6381 codec string from the SPS (`avc1.640028` for High 4.0). */
    val codecString: String get() = com.allcast.stream.H264.codecString(sps)

    override fun equals(other: Any?) = other is VideoFormat && width == other.width && height == other.height &&
        fps == other.fps && bitrate == other.bitrate && sps.contentEquals(other.sps) && pps.contentEquals(other.pps) &&
        generation == other.generation

    override fun hashCode() = (width * 31 + height) * 31 + generation
}

data class AudioFormat(
    val sampleRate: Int,
    val channels: Int,
    val codec: AudioCodec,
    /** AAC: the AudioSpecificConfig (2 bytes for AAC-LC); null for PCM. */
    val config: ByteArray? = null,
    val bitrate: Int = 0,
) {
    override fun equals(other: Any?) = other is AudioFormat && sampleRate == other.sampleRate &&
        channels == other.channels && codec == other.codec && (config contentEquals other.config)

    override fun hashCode() = (sampleRate * 31 + channels) * 31 + codec.hashCode()
}

/** Where the video encoder puts its output: a [FrameBus], or a [BusFanout] that hands it to several. */
interface VideoSink {
    fun setVideoFormat(format: VideoFormat?)
    fun publish(frame: EncodedFrame)
}

/**
 * The video encoder's output, handed to every TV's [FrameBus] (two TVs at once: one encode, each TV its own bus, its own
 * sound form and its own backpressure). A bus attached late gets the current format at once; its subscribers start at
 * the next key frame, which subscribing asks for. [awaitKeyFrame] waits on the encoder's output itself, whichever bus is
 * left.
 */
class BusFanout : VideoSink {
    private val buses = CopyOnWriteArrayList<FrameBus>()
    @Volatile private var format: VideoFormat? = null
    @Volatile private var closed = false

    /** The buses fed now. */
    val attached: List<FrameBus> get() = buses.toList()

    fun attach(bus: FrameBus) {
        if (bus in buses) return
        buses += bus
        bus.setVideoFormat(format)
    }

    fun detach(bus: FrameBus) { buses -= bus }

    override fun setVideoFormat(format: VideoFormat?) {
        this.format = format
        for (b in buses) b.setVideoFormat(format)
    }

    override fun publish(frame: EncodedFrame) {
        if (closed) return
        for (b in buses) b.publish(frame)
        if (frame.track == Track.Video && frame.key && keyWaiters.isNotEmpty()) {
            for (w in keyWaiters) if (frame.ptsUs >= w.atOrAfterUs) w.done.complete(frame.ptsUs)
        }
    }

    private class KeyWaiter(val atOrAfterUs: Long, val done: CompletableDeferred<Long?>)

    private val keyWaiters = CopyOnWriteArrayList<KeyWaiter>()

    /**
     * Waits until the encoder publishes a video key frame stamped [atOrAfterUs] or later (the TV card's own picture,
     * ScreenCapture.showCard), and returns its time (µs); null after [timeoutMs] or once closed.
     */
    suspend fun awaitKeyFrame(atOrAfterUs: Long, timeoutMs: Long): Long? {
        val w = KeyWaiter(atOrAfterUs, CompletableDeferred())
        keyWaiters += w
        try {
            if (closed) return null
            return withTimeoutOrNull(timeoutMs) { w.done.await() }
        } finally {
            keyWaiters -= w
        }
    }

    fun close() {
        closed = true
        keyWaiters.forEach { it.done.complete(null) }
        buses.clear()
    }
}

/**
 * One encode, several consumers (docs/cast-core.md §4): the screen encoder publishes each frame once and every output
 * that subscribed gets it, at its own pace.
 *
 * Backpressure: each [FrameSubscription] holds a bounded queue. A consumer that falls behind (more than its latency
 * or byte budget queued) loses what is queued and restarts at the next key frame, which the bus asks the encoder for
 * (debounced). A new subscriber also starts at a key frame. A slow TV never stalls another reader, nor the reverse.
 */
class FrameBus : VideoSink {
    private val subscriptions = CopyOnWriteArrayList<FrameSubscription>()
    private val _video = MutableStateFlow<VideoFormat?>(null)
    private val _audio = MutableStateFlow<AudioFormat?>(null)

    /** The current video format; null until the encoder has produced its parameter sets. */
    val video: StateFlow<VideoFormat?> = _video.asStateFlow()

    /** The current audio format; null when the stream has no audio (yet). */
    val audio: StateFlow<AudioFormat?> = _audio.asStateFlow()

    /** Set by the encoder: makes the next frame an IDR. */
    @Volatile var keyFrameRequester: (() -> Unit)? = null

    @Volatile private var lastKeyRequestNs = 0L
    @Volatile private var closed = false

    /** Asks the encoder for a key frame, at most every 500 ms unless [force]. */
    fun requestKeyFrame(force: Boolean = false) {
        val now = System.nanoTime()
        if (!force && now - lastKeyRequestNs < KEY_DEBOUNCE_NS) return
        lastKeyRequestNs = now
        keyFrameRequester?.invoke()
    }

    override fun setVideoFormat(format: VideoFormat?) { _video.value = format }

    fun setAudioFormat(format: AudioFormat?) { _audio.value = format }

    /** Hands [frame] to every subscriber (the encoder's thread; never blocks). */
    override fun publish(frame: EncodedFrame) {
        if (closed) return
        for (s in subscriptions) s.offer(frame)
        if (frame.track == Track.Video && frame.key && keyWaiters.isNotEmpty()) {
            for (w in keyWaiters) if (frame.ptsUs >= w.atOrAfterUs) w.done.complete(frame.ptsUs)
        }
    }

    private class KeyWaiter(val atOrAfterUs: Long, val done: CompletableDeferred<Long?>)

    private val keyWaiters = CopyOnWriteArrayList<KeyWaiter>()

    /**
     * Waits until the encoder publishes a video key frame stamped [atOrAfterUs] or later (the TV card's own picture,
     * ScreenCapture.showCard), and returns its time (µs); null after [timeoutMs] or once the bus closes.
     */
    suspend fun awaitKeyFrame(atOrAfterUs: Long, timeoutMs: Long): Long? {
        val w = KeyWaiter(atOrAfterUs, CompletableDeferred())
        keyWaiters += w
        try {
            if (closed) return null
            return withTimeoutOrNull(timeoutMs) { w.done.await() }
        } finally {
            keyWaiters -= w
        }
    }

    /**
     * A new consumer of [tracks]. It gets nothing until the next video key frame (when it wants video), then every
     * frame in order. Over [maxLatencyMs] of queued video, or [maxBytes], it is reset to the next key frame.
     */
    fun subscribe(
        name: String,
        tracks: Set<Track> = setOf(Track.Video, Track.Audio),
        maxLatencyMs: Long = 1500,
        maxBytes: Int = 8 * 1024 * 1024,
    ): FrameSubscription {
        val s = FrameSubscription(this, name, tracks, maxLatencyMs * 1000, maxBytes)
        if (closed) s.close() else { subscriptions += s; countAudio() }
        if (Track.Video in tracks) requestKeyFrame(force = true)
        return s
    }

    internal fun remove(s: FrameSubscription) {
        subscriptions -= s
        countAudio()
    }

    private val _audioConsumers = MutableStateFlow(0)

    /** How many consumers take the sound now (a protocol carrying it to a TV). */
    val audioConsumers: StateFlow<Int> = _audioConsumers.asStateFlow()

    private fun countAudio() { _audioConsumers.value = subscriptions.count { it.wantsAudio } }

    val subscriberCount: Int get() = subscriptions.size

    /** Ends every subscription (their receive returns null). */
    fun close() {
        closed = true
        keyWaiters.forEach { it.done.complete(null) }
        subscriptions.forEach { it.close() }
        subscriptions.clear()
        countAudio()
    }

    private companion object {
        const val KEY_DEBOUNCE_NS = 500_000_000L
    }
}

/** One consumer's view of the bus: a bounded queue it drains with [receive] (coroutines) or [poll] (a thread). */
class FrameSubscription internal constructor(
    private val bus: FrameBus,
    val name: String,
    private val tracks: Set<Track>,
    private val maxLatencyUs: Long,
    private val maxBytes: Int,
) : Closeable {
    internal val wantsAudio: Boolean get() = Track.Audio in tracks
    private val lock = ReentrantLock()
    /** Signalled when a frame comes or the subscription closes ([poll] waits on it). */
    private val arrived = lock.newCondition()
    private val queue = ArrayDeque<EncodedFrame>()
    private var bytes = 0L
    private var waitingForKey = Track.Video in tracks
    private var closed = false
    private val signal = Channel<Unit>(Channel.CONFLATED)

    /** Frames this consumer lost to backpressure (and while waiting for a key frame). */
    @Volatile var dropped = 0L
        private set

    /** Times the queue overflowed and was reset to the next key frame. */
    @Volatile var resets = 0
        private set

    internal fun offer(f: EncodedFrame) {
        if (f.track !in tracks) return
        var overflow = false
        lock.withLock {
            if (closed) return
            if (waitingForKey) {
                if (f.track == Track.Video && f.key) waitingForKey = false
                else { dropped++; return }
            }
            queue.addLast(f)
            bytes += f.data.size
            if (overflowing()) {
                dropped += queue.size
                queue.clear()
                bytes = 0
                resets++
                waitingForKey = Track.Video in tracks
                overflow = true
            }
            arrived.signalAll()
        }
        if (overflow) bus.requestKeyFrame() else signal.trySend(Unit)
    }

    private fun overflowing(): Boolean {
        if (bytes > maxBytes) return true
        val firstVideo = queue.firstOrNull { it.track == Track.Video } ?: return false
        val lastVideo = queue.lastOrNull { it.track == Track.Video } ?: return false
        return lastVideo.ptsUs - firstVideo.ptsUs > maxLatencyUs
    }

    /** Frames waiting now. */
    val queued: Int get() = lock.withLock { queue.size }

    /** The next frame, suspending until there is one; null once closed. */
    suspend fun receive(): EncodedFrame? {
        while (true) {
            lock.withLock {
                if (queue.isNotEmpty()) return take()
                if (closed) return null
            }
            signal.receive()
        }
    }

    /** The next frame, waiting at most [timeoutMs]; null on timeout or once closed (see [isClosed]). */
    fun poll(timeoutMs: Long): EncodedFrame? {
        var left = timeoutMs * 1_000_000
        lock.withLock {
            while (queue.isEmpty() && !closed) {
                if (left <= 0) return null
                left = arrived.awaitNanos(left)
            }
            return if (queue.isEmpty()) null else take()
        }
    }

    private fun take(): EncodedFrame {
        val f = queue.removeFirst()
        bytes -= f.data.size
        return f
    }

    val isClosed: Boolean get() = lock.withLock { closed }

    override fun close() {
        lock.withLock {
            if (closed) return
            closed = true
            queue.clear()
            bytes = 0
            arrived.signalAll()
        }
        signal.trySend(Unit)
        bus.remove(this)
    }
}

/**
 * Drains this subscription on a daemon thread named [name], calling [onFrame] for each frame until the subscription
 * closes or [onFrame] throws (the consumer went away: the subscription is then closed).
 */
fun FrameSubscription.pumpOnThread(name: String, onFrame: (EncodedFrame) -> Unit): Thread =
    Thread({
        try {
            while (!isClosed) {
                val f = poll(500) ?: continue
                onFrame(f)
            }
        } catch (e: Exception) {
            // The consumer failed (socket closed…): stop reading.
        } finally {
            close()
        }
    }, name).apply { isDaemon = true; start() }
