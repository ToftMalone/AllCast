package com.allcast.capture.media

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A video's sound ready to go, in the stream's format, found by its media time: the sound thread writes it ahead
 * ([write] waits while it is full), the session's sound reads the block due ([read], which never waits). Memory: two
 * seconds, 384 kB in 48 kHz stereo.
 */
internal class PcmQueue(private val rate: Int, private val channels: Int, capacityMs: Int = 2_000) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val capacity = rate * capacityMs / 1000
    private val ring = ShortArray(capacity * channels)
    // Places in the sound, in samples per channel from media time 0: what is held is [floor] until [end].
    private var floor = 0L
    private var end = 0L
    /** Nothing before it is taken: the place of the last [clear]. */
    private var from = 0L
    /** Where the next block written and read should start, -1 when unknown. */
    private var nextWrite = -1L
    private var nextRead = -1L
    private var closed = false

    private fun place(us: Long): Long = Math.round(us * rate / 1_000_000.0)

    /** Empties it: the sound from [mediaUs] on is waited for. */
    fun clear(mediaUs: Long) = lock.withLock {
        from = place(mediaUs)
        floor = from
        end = from
        nextWrite = -1
        nextRead = -1
    }

    /** The reader stopped (a pause): its next block is where it says, however near. */
    fun still() = lock.withLock { nextRead = -1 }

    fun close() = lock.withLock {
        closed = true
        changed.signalAll()
    }

    /** How much sound is held ahead of the last [clear]'s place or the last read. */
    fun bufferedMs(): Long = lock.withLock { (end - maxOf(from, nextRead)) * 1000 / rate }

    /** The media time its sound goes to. */
    fun endUs(): Long = lock.withLock { end * 1_000_000 / rate }

    /**
     * Adds [pcm], heard from [mediaUs] on; waits for room. A gap since the block before is silence, a time a few
     * milliseconds off is a rounding (the block then follows the one before). False once it is not [wanted] any more, or
     * closed. [clockUs], the media time it is now: what is well past makes room even when nobody reads (the sound turned
     * off, a TV that takes none), so the writer still reaches the end, and a reader that comes back finds the sound of now.
     */
    fun write(mediaUs: Long, pcm: ShortArray, clockUs: (() -> Long)? = null, wanted: () -> Boolean = { true }): Boolean = lock.withLock {
        val asked = place(mediaUs)
        var at = if (nextWrite >= 0 && kotlin.math.abs(asked - nextWrite) <= rate * WRITE_JITTER_MS / 1000) nextWrite else asked
        val last = at + pcm.size / channels
        // Heard already, or before the place asked for.
        var skip = 0L
        while (true) {
            if (closed) return false
            // The reader went past what was written: from where it is.
            if (end < floor) end = floor
            if (at < end) { skip += end - at; at = end }
            if (at >= last) break
            val room = floor + capacity - end
            if (room <= 0) {
                if (!wanted()) return false
                val past = clockUs?.let { place(it()) - rate * UNREAD_MS / 1000 } ?: 0L
                // By steps: a few samples at a time would keep this thread busy.
                if (past - floor >= rate * UNREAD_STEP_MS / 1000) {
                    floor = past
                    continue
                }
                changed.await(POLL_MS, TimeUnit.MILLISECONDS)
                continue
            }
            if (end < at) {
                val n = minOf(room, at - end).toInt()
                put(end, n) { 0 }
                end += n
                continue
            }
            val n = minOf(room, last - at).toInt()
            val base = (skip * channels).toInt()
            put(at, n) { pcm[base + it] }
            at += n
            skip += n
            end = at
        }
        nextWrite = last
        true
    }

    private inline fun put(at: Long, n: Int, sample: (Int) -> Short) {
        var o = (Math.floorMod(at, capacity.toLong()) * channels).toInt()
        for (i in 0 until n * channels) {
            ring[o] = sample(i)
            if (++o == ring.size) o = 0
        }
    }

    /**
     * The sound heard from [mediaUs] on, in [out]; silence where there is none. False when there is none at all. A time a
     * few milliseconds off the block before is a rounding: the block follows it, without a click.
     */
    fun read(mediaUs: Long, out: ShortArray): Boolean = lock.withLock {
        val asked = place(mediaUs)
        val at = if (nextRead >= 0 && kotlin.math.abs(asked - nextRead) <= rate * JITTER_MS / 1000) nextRead else asked
        val n = out.size / channels
        val a = maxOf(at, floor)
        val b = minOf(at + n, end)
        out.fill(0)
        if (b > a) {
            var i = (Math.floorMod(a, capacity.toLong()) * channels).toInt()
            var o = ((a - at) * channels).toInt()
            repeat(((b - a) * channels).toInt()) {
                out[o++] = ring[i]
                if (++i == ring.size) i = 0
            }
        }
        nextRead = at + n
        // A little of what was heard stays: a pause goes back to its place, a few milliseconds before.
        val keep = at + n - rate * HISTORY_MS / 1000
        if (keep > floor) {
            floor = keep
            changed.signalAll()
        }
        b > a
    }

    private companion object {
        /** Looser than the reader's: a jump is heard, a picture and a sound this far apart are not noticed. */
        const val WRITE_JITTER_MS = 20L
        const val JITTER_MS = 5L
        const val POLL_MS = 20L
        const val HISTORY_MS = 100L
        /** Unread this long after its time, it is not read any more: far behind any reader, which keeps [HISTORY_MS]. */
        const val UNREAD_MS = 500L
        const val UNREAD_STEP_MS = 100L
    }
}

/** Softens the sound's starts and stops (a pause, a seek, the end): a cut in the middle of a wave is heard as a click. */
internal class SoundEdges(rate: Int, private val channels: Int) {
    private val length = rate * EDGE_MS / 1000
    private val last = ShortArray(channels)
    private var sounding = false

    /** The block [out], [heard] when it has sound; returns whether it has some now (the end of the one before included). */
    fun shape(out: ShortArray, heard: Boolean): Boolean {
        val n = minOf(length, out.size / channels)
        if (heard) {
            if (!sounding) for (i in 0 until n) for (c in 0 until channels) scale(out, i * channels + c, i, n)
            out.copyInto(last, 0, out.size - channels)
            sounding = true
            return true
        }
        if (!sounding) return false
        sounding = false
        out.fill(0)
        for (i in 0 until n) for (c in 0 until channels) out[i * channels + c] = (last[c] * (n - 1 - i) / n).toShort()
        return true
    }

    private fun scale(out: ShortArray, index: Int, i: Int, n: Int) { out[index] = (out[index] * i / n).toShort() }

    private companion object { const val EDGE_MS = 5 }
}
