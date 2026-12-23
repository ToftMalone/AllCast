package com.allcast.capture.media

import com.allcast.model.MediaFailure

/** A video's decoder and the track it reads ([CodecPictures]). One thread. */
internal interface PictureSource : java.io.Closeable {
    /** What [next] gives. */
    sealed interface Out {
        /** Nothing yet (it waited a few milliseconds). */
        data object None : Out
        class Picture(val index: Int, val us: Long) : Out
        data object End : Out
    }

    /** Reads from the last key picture at or before [us]; the pictures not given back yet are dropped before. */
    fun seek(us: Long)
    /** Gives the decoder its input, and takes the next picture out of it (in the order they show). */
    fun next(): Out
    /** Leaves out what is between the last picture read and the last key one at or before [us]; false when no key one is there. */
    fun skipTo(us: Long): Boolean
    /** Sends [picture] to the surface, stamped [atNs]. */
    fun show(picture: Out.Picture, atNs: Long)
    fun drop(picture: Out.Picture)
}

/**
 * The pictures' thread: takes them from the decoder and shows each when it is due, on [PlayerState]'s clock.
 *
 * - After a start or a seek, the picture of that very moment is shown at once: the last one at or before it (a screen
 *   recording may keep a picture for seconds), the first one of the file when nothing comes before.
 * - A picture more than [LATE_NS] late is dropped, never more than [DROPS] in a row.
 * - A decoder too slow for the video (a large one, while the phone also encodes) would fall ever further behind the
 *   sound: more than [BEHIND_NS] late, it goes on from the last key picture before the present, when there is one ahead.
 * - A decoder that fails, or gives nothing for [STALL_NS], leaves its place to the next one ([open]), where the video is.
 */
internal class VideoLoop(
    private val state: PlayerState,
    private val now: () -> Long = System::nanoTime,
    /** The next decoder to try, ready to [PictureSource.seek]; [worked]: the one before had shown pictures. Null: none is left. */
    private val open: (worked: Boolean) -> PictureSource?,
    private val note: (String) -> Unit = {},
    private val fail: (MediaFailure, String) -> Unit,
) {
    private var source: PictureSource? = null
    private var job = -1
    private var atUs = 0L
    /** The job's picture is still to be shown. */
    private var first = true
    /** Before the job's place: shown if nothing nearer comes. */
    private var before: PictureSource.Out.Picture? = null
    /** Decoded, and not due yet. */
    private var waiting: PictureSource.Out.Picture? = null
    private var atEnd = false
    private var worked = false
    private var heardNs = 0L
    private var lastUs = 0L
    private var gapUs = 0L
    private var dropsInARow = 0
    private var shown = 0
    private var dropped = 0
    private var latestNs = 0L
    private var skips = 0
    private var skipTryNs = 0L

    /** Until the video is closed or fails. */
    fun run() {
        try {
            source = open(false) ?: return fail(MediaFailure.NotSupported, "no decoder started")
            while (true) {
                // Read before the state: what changes meanwhile is not waited for.
                val serial = state.serial()
                val j = state.job() ?: return
                val why = try {
                    if (j.number != job) start(j)
                    state.tick()
                    step(serial)
                } catch (e: RuntimeException) {
                    e.javaClass.simpleName
                } ?: continue
                if (!another(why)) return
            }
        } finally {
            runCatching { giveBack() }
            runCatching { source?.close() }
            if (shown > 0) note("pictures: $shown shown, $dropped dropped as late, ${latestNs / 1_000_000} ms late at most${if (skips > 0) ", $skips jumps ahead" else ""}")
        }
    }

    private fun giveBack() {
        listOfNotNull(before, waiting).forEach { source?.drop(it) }
        before = null
        waiting = null
    }

    private fun start(j: PlayerState.Job) {
        giveBack()
        source!!.seek(j.atUs)
        job = j.number
        atUs = j.atUs
        first = true
        atEnd = false
        dropsInARow = 0
        lastUs = j.atUs
        heardNs = now()
    }

    /** One picture's worth of work; why the decoder must go, null when all is well. */
    private fun step(serial: Int): String? {
        waiting?.let { p ->
            // Not waited for from the decoder meanwhile (a pause may last).
            heardNs = now()
            when (val t = state.turn(job, p.us)) {
                is PlayerState.Turn.Now -> {
                    waiting = null
                    if (t.lateNs > LATE_NS && dropsInARow < DROPS) {
                        dropsInARow++
                        dropped++
                        source!!.drop(p)
                    } else {
                        // Late all the same: its own time would be behind what the relay drew since.
                        show(p, if (t.lateNs > LATE_NS) now() else t.dueNs)
                        latestNs = maxOf(latestNs, t.lateNs)
                    }
                    if (t.lateNs > BEHIND_NS && now() - skipTryNs > BEHIND_NS) {
                        skipTryNs = now()
                        if (source!!.skipTo(p.us + t.lateNs / 1_000)) skips++
                    }
                }
                PlayerState.Turn.Later -> state.await(serial, p.us)
                PlayerState.Turn.Never -> Unit
            }
            return null
        }
        if (atEnd) {
            state.await(serial)
            return null
        }
        when (val out = source!!.next()) {
            PictureSource.Out.None -> if (now() - heardNs > STALL_NS) return "no picture for ${STALL_NS / 1_000_000_000} s"
            is PictureSource.Out.Picture -> {
                heardNs = now()
                gapUs = (out.us - lastUs).coerceIn(0, 100_000)
                lastUs = out.us
                if (first) take(out) else waiting = out
            }
            PictureSource.Out.End -> return end()
        }
        return null
    }

    /** A picture of a job whose own is still to be shown. */
    private fun take(p: PictureSource.Out.Picture) {
        val held = before
        if (p.us < atUs - EXACT_US) {
            before = p
            held?.let { source!!.drop(it) }
            return
        }
        before = null
        first = false
        if (held == null || p.us <= atUs + EXACT_US) {
            held?.let { source!!.drop(it) }
            show(p, now())
        } else {
            waiting = p
            show(held, now())
        }
        state.pictureShown(job)
    }

    private fun end(): String? {
        atEnd = true
        if (first) {
            val held = before
            before = null
            // The place asked for is past the last picture.
            if (held != null) show(held, now())
            else if (!state.everShown) return NOTHING
            first = false
            state.pictureShown(job)
        }
        state.picturesEnded(job, lastUs + gapUs)
        return null
    }

    private fun show(p: PictureSource.Out.Picture, atNs: Long) {
        source!!.show(p, atNs)
        dropsInARow = 0
        worked = true
        shown++
    }

    /** The decoder is given up for [why]; false when no other takes its place (told to [fail]). */
    private fun another(why: String): Boolean {
        runCatching { giveBack() }
        before = null
        waiting = null
        runCatching { source?.close() }
        source = null
        if (state.job() == null) return false
        note("decoder: given up ($why)")
        source = open(worked)
        worked = false
        if (source == null) {
            // A file that ends without a picture is damaged; anything else is the decoders' doing.
            fail(if (why == NOTHING) MediaFailure.Unreadable else MediaFailure.NotSupported, why)
            return false
        }
        state.again()
        return true
    }

    private companion object {
        const val LATE_NS = 50_000_000L
        const val DROPS = 10
        const val BEHIND_NS = 1_000_000_000L
        const val STALL_NS = 8_000_000_000L
        /** This near to the place asked for, a picture is its own. */
        const val EXACT_US = 500L
        const val NOTHING = "the file ended without a picture"
    }
}
