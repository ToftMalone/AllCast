package com.allcast.capture.media

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A video's states, without Android: what the user asks ([play], [pause], [seek]), what its two threads tell ([VideoLoop],
 * [SoundLoop]) and what comes of it, on [clock]. Any thread.
 *
 * - Each start and each seek is a [Job], told by its number: the threads take the last one, and what they still say of
 *   an older one is not heard. Until it is ready the video is settling: its clock stands at the job's place.
 * - It is ready once its picture is shown and [READY_MS] of its sound wait to be read; the sound is waited for
 *   [SOUND_WAIT_MS] at most. The clock then starts [LEAD_MS] later, for picture and sound together.
 * - It has ended once the pictures and the sound both ran out; [play] then starts over.
 */
internal class PlayerState(
    private val durationUs: Long,
    private var hasSound: Boolean,
    private val now: () -> Long = System::nanoTime,
    /** Stands for the wait in tests. */
    private val waiter: ((Long) -> Unit)? = null,
) {
    /** Where to take the video from. */
    data class Job(val number: Int, val atUs: Long)

    data class Told(val playing: Boolean, val seeking: Boolean, val ended: Boolean, val positionUs: Long, val hasSound: Boolean)

    /** What to do with a decoded picture. */
    sealed interface Turn {
        /** Its time came, [lateNs] ago. */
        data class Now(val dueNs: Long, val lateNs: Long) : Turn
        data object Later : Turn
        /** It belongs to a job that is over. */
        data object Never : Turn
    }

    val clock = MediaClock()

    /** Called at each change (and every few seconds while it plays), in order. It must not call back. */
    var onChange: ((Told) -> Unit)? = null

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var changes = 0

    private var job = Job(0, 0)
    private var playing = false
    private var settled = false
    private var ended = false
    private var gone = false
    /** When the job's picture was shown, null before. */
    private var pictureNs: Long? = null
    private var soundReady = false
    /** Where the pictures and the sound ran out, null while they go on. */
    private var picturesEndUs: Long? = null
    private var soundEndUs: Long? = null
    private var toldNs = 0L

    /** A picture was shown since the video was opened. */
    var everShown = false
        private set

    /** The job to do, null once it is over (closed, or failed). */
    fun job(): Job? = lock.withLock { job.takeIf { !gone } }

    /** The count of changes, to give to [await]. */
    fun serial(): Int = lock.withLock { changes }

    fun told(): Told = lock.withLock { tell() }

    /** The media time it is now, past the file's length too (its sound may be longer than it says). */
    fun clockUs(): Long = clock.position(now())

    fun begin(atUs: Long, play: Boolean) = change {
        playing = play
        newJob(atUs)
    }

    fun play() = change {
        if (ended) newJob(0)
        if (!playing) {
            playing = true
            if (settled) clock.start(clock.position(now()), now() + LEAD_NS)
        }
    }

    fun pause() = change {
        playing = false
        clock.stop(now())
    }

    /** Goes to [us]; the last of several calls wins. */
    fun seek(us: Long): Long = lock.withLock {
        change { newJob(us) }
        job.atUs
    }

    /** Takes the video again from where it is (another decoder). */
    fun again() = change { newJob(position()) }

    private fun newJob(us: Long) {
        val at = if (durationUs > 0) us.coerceIn(0, durationUs) else us.coerceAtLeast(0)
        job = Job(job.number + 1, at)
        clock.set(at)
        settled = false
        ended = false
        pictureNs = null
        soundReady = false
        picturesEndUs = null
        soundEndUs = null
    }

    /** The picture of job [number] is on the TV's side. */
    fun pictureShown(number: Int) = tellOf(number) {
        everShown = true
        if (pictureNs == null) pictureNs = now()
    }

    /** No more pictures; the last one stands until [endUs]. */
    fun picturesEnded(number: Int, endUs: Long) = tellOf(number) { picturesEndUs = endUs }

    fun soundReady(number: Int) = tellOf(number) { soundReady = true }

    fun soundEnded(number: Int, endUs: Long) = tellOf(number) { soundEndUs = endUs }

    /** Its sound cannot be decoded (any more): the pictures go on without. */
    fun soundLost() = change { hasSound = false }

    /** What to do with the picture at [us] of job [number]. */
    fun turn(number: Int, us: Long): Turn = lock.withLock {
        val due = clock.dueNs(us)
        val late = if (due == null) -1 else now() - due
        when {
            gone || number != job.number -> Turn.Never
            due == null || late < 0 -> Turn.Later
            else -> Turn.Now(due, late)
        }
    }

    /** What time alone changes: called now and then by the pictures' thread. */
    fun tick(): Unit = lock.withLock {
        if (gone) return
        settle()
        if (!playing || !settled) return
        val end = picturesEndUs
        val soundEnd = if (hasSound) soundEndUs else 0L
        val t = now()
        if (end != null && soundEnd != null && clock.position(t) >= maxOf(end, soundEnd)) {
            change {
                clock.set(if (durationUs > 0) durationUs else maxOf(end, soundEnd))
                playing = false
                ended = true
            }
        } else if (t - toldNs >= TELL_NS) {
            toldNs = t
            onChange?.invoke(tell())
        }
    }

    private fun settle() {
        if (settled) return
        val shown = pictureNs ?: return
        val t = now()
        if (hasSound && !soundReady && soundEndUs == null && t - shown < SOUND_WAIT_MS * 1_000_000) return
        settled = true
        if (playing) clock.start(job.atUs, t + LEAD_NS)
        signal()
    }

    /** Waits for a change since [serial] was read, or for the picture at [us] (null: none waits) to be due, or for the next [tick]. */
    fun await(serial: Int, us: Long? = null) {
        val ns = lock.withLock {
            if (gone || serial != changes) return
            val most = if (!settled) 20_000_000L else if (playing) 100_000_000L else 1_000_000_000L
            val due = us?.let { clock.dueNs(it) }?.let { it - now() } ?: most
            if (due <= 0) return
            minOf(due, most).also { if (waiter == null) changed.await(it, TimeUnit.NANOSECONDS) }
        }
        waiter?.invoke(ns)
    }

    /** It is over; false when it already was (closed, or an earlier failure). */
    fun over(): Boolean = lock.withLock {
        if (gone) return false
        clock.stop(now())
        gone = true
        changes++
        changed.signalAll()
        true
    }

    private fun position() = clock.position(now()).let { if (durationUs > 0) it.coerceAtMost(durationUs) else it }

    private fun tell() = Told(playing, playing && !settled, ended, position(), hasSound)

    private inline fun change(block: () -> Unit) = lock.withLock {
        if (gone) return@withLock
        block()
        settle()
        signal()
    }

    private inline fun tellOf(number: Int, block: () -> Unit) = change { if (number == job.number) block() }

    private fun signal() {
        changes++
        changed.signalAll()
        toldNs = now()
        onChange?.invoke(tell())
    }

    companion object {
        /** The sound that waits before the clock starts. */
        const val READY_MS = 100L
        const val SOUND_WAIT_MS = 500L
        private const val LEAD_NS = 20_000_000L
        private const val TELL_NS = 5_000_000_000L
    }
}
