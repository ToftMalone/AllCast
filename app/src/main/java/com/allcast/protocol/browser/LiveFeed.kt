package com.allcast.protocol.browser

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.FrameSubscription
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import com.allcast.capture.pumpOnThread
import com.allcast.stream.Fmp4Fragmenter
import com.allcast.stream.Fmp4Muxer
import java.io.Closeable

/** One message to a viewer: JSON text or fMP4 bytes. */
internal sealed interface Out {
    data class Text(val text: String) : Out
    class Binary(val bytes: ByteArray) : Out
}

/**
 * The screen as one viewer's fMP4 stream: frames from the bus in, messages out. A stream starts at a key frame with a
 * `live` message (codecs string from the SPS, `avc1.PPCCLL`, and `mp4a.40.2`) and its init segment, then one
 * fragment per frame. A new stream (a new [seq], decode time back at 0) starts when the encoder restarts with another
 * format (a new generation), when the audio track appears, or after [restart]: the page then continues after what it
 * has buffered (timestampOffset) or builds a new MediaSource when the codecs changed.
 *
 * Not thread-safe: one viewer's pump thread drives it.
 */
internal class LiveMuxer(
    private val video: () -> VideoFormat?,
    private val audio: () -> AudioFormat?,
) {
    private var fragmenter: Fmp4Fragmenter? = null
    private var generation = Int.MIN_VALUE
    private var hasAudio = false

    /** The current stream's number (0 before the first). */
    @Volatile var seq = 0
        private set

    /** The capture time (µs, the frames' clock) of the current stream's decode time 0. */
    @Volatile var baseUs = 0L
        private set

    /** The current stream's MSE type, once started. */
    @Volatile var mimeType: String? = null
        private set

    /** Starts a new stream at the next key frame. */
    fun restart() {
        fragmenter = null
    }

    fun write(frame: EncodedFrame): List<Out> {
        val out = ArrayList<Out>(3)
        val a = audio()?.takeIf { it.codec == AudioCodec.Aac && it.config != null }
        val newFormat = frame.track == Track.Video && (frame.generation != generation || (a != null && !hasAudio))
        if (fragmenter == null || newFormat) {
            // A stream can only start at a key frame; until then nothing goes out.
            if (frame.track != Track.Video || !frame.key) {
                if (newFormat) fragmenter = null
                return out
            }
            val v = video() ?: return out
            val muxer = Fmp4Muxer(v, a)
            fragmenter = Fmp4Fragmenter(muxer)
            generation = frame.generation
            hasAudio = a != null
            baseUs = frame.ptsUs
            seq++
            mimeType = muxer.mimeType
            out += Out.Text(BrowserWire.live(muxer.mimeType, seq, v.width, v.height, hasAudio))
            out += Out.Binary(muxer.initSegment())
        }
        fragmenter!!.write(frame).forEach { out += Out.Binary(it) }
        return out
    }
}

/**
 * Pumps the bus into one viewer on its own thread, so that a slow viewer only slows itself: its subscription drops
 * to the next key frame when more than [maxLatencyMs] waits (the page then jumps over the gap).
 */
internal class LiveFeed(
    private val bus: FrameBus,
    name: String,
    private val send: (Out) -> Unit,
    maxLatencyMs: Long = 1000,
) : Closeable {
    val muxer = LiveMuxer({ bus.video.value }, { bus.audio.value })
    @Volatile private var restartRequested = false
    private val subscription: FrameSubscription = bus.subscribe(name, maxLatencyMs = maxLatencyMs)

    init {
        subscription.pumpOnThread(name) { frame ->
            if (restartRequested) {
                restartRequested = false
                muxer.restart()
            }
            muxer.write(frame).forEach(send)
        }
    }

    /** Starts a new stream at the next key frame, asked for now (the page reset its pipeline). */
    fun restart() {
        restartRequested = true
        bus.requestKeyFrame(force = true)
    }

    val isClosed: Boolean get() = subscription.isClosed

    override fun close() = subscription.close()
}
