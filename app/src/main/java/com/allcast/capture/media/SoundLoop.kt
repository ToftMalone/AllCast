package com.allcast.capture.media

import java.io.Closeable
import java.nio.ByteBuffer

/** A video's sound decoder and the track it reads ([CodecSound]). One thread. */
internal interface SoundSource : Closeable {
    sealed interface Out {
        data object None : Out
        /** [pcm], heard from [us] on, is its own copy. */
        class Sound(val us: Long, val pcm: ByteBuffer, val format: PcmFormat) : Out
        data object End : Out
    }

    /** Reads from [us], or a little before. */
    fun seek(us: Long)
    fun next(): Out
}

/** A video's sound in the format the protocol takes, between the thread that decodes it and the session's sound. */
internal class SoundTrack(private val clock: MediaClock) : PcmSource {
    /** One format, and its queue. */
    class Line(val rate: Int, val channels: Int) {
        val queue = PcmQueue(rate, channels)
        val edges = SoundEdges(rate, channels)
    }

    @Volatile var line: Line? = null
        private set

    /** The sound is wanted in this format from now on. */
    fun setFormat(rate: Int, channels: Int) {
        val old = line
        if (old?.rate == rate && old.channels == channels) return
        line = Line(rate, channels)
        old?.queue?.close()
    }

    fun close() { line?.queue?.close() }

    override fun read(ptsUs: Long, out: ShortArray): Boolean {
        val l = line ?: return false
        // A block asked for in the format before this one.
        if (out.size % l.channels != 0) return false
        val at = clock.mediaAt(ptsUs * 1_000)
        if (at == null) l.queue.still()
        return l.edges.shape(out, at != null && l.queue.read(at, out))
    }
}

/** The sound's thread: decodes it ahead of the pictures' clock, converted ([PcmConverter]), into [track]. */
internal class SoundLoop(
    private val state: PlayerState,
    private val source: SoundSource,
    private val track: SoundTrack,
    private val note: (String) -> Unit = {},
) {
    private var job = -1
    private var line: SoundTrack.Line? = null
    private var atUs = 0L
    private var ready = false
    private var atEnd = false
    private var converter: PcmConverter? = null
    private var format: PcmFormat? = null

    /** Until the video is closed, or its sound fails: it then goes on without. */
    fun run() {
        try {
            while (true) {
                val serial = state.serial()
                val j = state.job() ?: return
                val l = track.line ?: return
                if (j.number != job) start(j.atUs, l).also { job = j.number }
                // Another format: from where the video is.
                else if (l !== line) start(state.told().positionUs, l)
                if (atEnd) state.await(serial) else step(l)
            }
        } catch (e: RuntimeException) {
            if (state.job() == null) return
            note("sound: given up (${e.javaClass.simpleName}); the video goes on without")
            track.close()
            state.soundLost()
        } finally {
            runCatching { source.close() }
        }
    }

    private fun start(us: Long, l: SoundTrack.Line) {
        line = l
        atUs = us
        ready = false
        atEnd = false
        l.queue.clear(us)
        // The first blocks a decoder gives after a seek are not right yet: they come before the place asked for.
        source.seek((us - BEFORE_US).coerceAtLeast(0))
        converter?.reset()
    }

    private fun step(l: SoundTrack.Line) {
        when (val out = source.next()) {
            SoundSource.Out.None -> Unit
            is SoundSource.Out.Sound -> {
                val c = converter(out.format, l)
                val from = out.us + c.leadUs()
                val pcm = c.convert(out.pcm)
                // It begins later than the place asked for: silence until then, nothing to wait for.
                if (!ready && from - atUs >= PlayerState.READY_MS * 1_000) isReady()
                if (write(l, from, pcm) && !ready && l.queue.bufferedMs() >= PlayerState.READY_MS) isReady()
            }
            SoundSource.Out.End -> {
                if (converter?.let { write(l, l.queue.endUs(), it.flush()) } == false) return
                atEnd = true
                state.soundEnded(job, l.queue.endUs())
            }
        }
    }

    /** Waits while two seconds are ahead, read or not; given up when the video goes elsewhere meanwhile. */
    private fun write(l: SoundTrack.Line, us: Long, pcm: ShortArray): Boolean =
        l.queue.write(us, pcm, clockUs = state::clockUs) { state.job()?.number == job }

    private fun isReady() {
        ready = true
        state.soundReady(job)
    }

    /** Made again when the decoder's own format changes (some tell the right one only with the first sound). */
    private fun converter(f: PcmFormat, l: SoundTrack.Line): PcmConverter {
        converter?.let { if (f == format && it.outRate == l.rate && it.outChannels == l.channels) return it }
        note("sound: ${f.rate} Hz ×${f.channels} ${f.encoding} → ${l.rate} Hz ×${l.channels}")
        format = f
        return PcmConverter(f, l.rate, l.channels).also { converter = it }
    }

    private companion object { const val BEFORE_US = 80_000L }
}
