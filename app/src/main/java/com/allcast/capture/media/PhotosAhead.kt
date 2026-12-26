package com.allcast.capture.media

import com.allcast.model.MediaItem

/**
 * The photos read in advance, so that « Suivant » and « Précédent » show at once: which one is read, which ones are
 * kept, without Android. MediaCapture reads them ([Stage]) on a coroutine of its own. [P]: a photo ready for the TV. One
 * thread.
 *
 * - The photos the gallery asked for ([want]: the one the user goes towards first), read one at a time, kept within
 *   [ROOM]: two in frames of 1080 or 1440 lines, the first one alone in 4K (33 MB). The photo that leaves the TV may
 *   be one of them ([left]): it is not read again.
 * - A choice always comes first ([take]). A photo ready is shown as it is, one being read is waited for rather than read
 *   twice, and the reading of any other is given up. Nothing starts while a choice is read ([busy]).
 * - Nothing is read while the cast is paused or lost, or the phone hot ([hold]).
 * - Kept in the frame it would show in: another one, or its file changed since, and it is read again.
 * - One that cannot be read says nothing: once chosen, it is read, and fails, as any other.
 */
internal class PhotosAhead<P>(private val stage: Stage<P>) {
    interface Stage<P> {
        /** Reads [job]'s photo off this thread, then [done]: always, given up or not. */
        fun read(job: Job)
        /** [photo] was made for the frame it would get now. */
        fun fits(photo: P): Boolean
        fun pixels(photo: P): Long
    }

    /** A photo to read, whose frame has [room] pixels at most. */
    class Job internal constructor(val item: MediaItem, val room: Long) {
        /** False: given up, whatever comes of it is dropped. Read by the thread that reads it. */
        @Volatile var wanted = true
            internal set
        /** The ticket of the choice that waits for it. */
        internal var choice: Int? = null
        /** [done] was told already. */
        internal var finished = false
    }

    /** What a choice finds here ([take]). */
    sealed interface Taken<out P> {
        class Ready<P>(val photo: P) : Taken<P>
        /** Being read: [done] gives it with the choice's ticket. */
        data object Coming : Taken<Nothing>
        data object Absent : Taken<Nothing>
    }

    private class Kept<P>(val item: MediaItem, val photo: P)

    private var wanted: List<MediaItem> = emptyList()
    private val kept = ArrayList<Kept<P>>()
    /** Those that could not be read, or had no room, until something changes. */
    private val failed = ArrayList<MediaItem>()
    private var job: Job? = null
    private var held = false
    private var closed = false

    /** A choice is being read: it has the phone for itself. */
    var busy = false
        set(value) {
            field = value
            if (!value) next()
        }

    /** Reads these photos next, the first one first; the others go. */
    fun want(items: List<MediaItem>) {
        if (closed) return
        wanted = items.take(MAX)
        kept.removeAll { k -> wanted.none { it.sameFile(k.item) } }
        failed.removeAll { f -> wanted.none { it.sameFile(f) } }
        trim()
        job?.let { j -> if (j.choice == null && wanted.none { it.sameFile(j.item) }) j.wanted = false }
        next()
    }

    /**
     * [item] was chosen ([ticket]: the choice's own), a video included. [Taken.Absent]: the caller reads it, and says so
     * with [busy].
     */
    fun take(ticket: Int, item: MediaItem): Taken<P> {
        // On its way to the TV: no longer one of the next.
        wanted = wanted.filterNot { it.sameFile(item) }
        job?.let { j ->
            j.choice = null
            if (j.wanted && j.item.sameFile(item)) {
                j.choice = ticket
                return Taken.Coming
            }
            j.wanted = false
        }
        val k = kept.firstOrNull { it.item.sameFile(item) } ?: return Taken.Absent
        kept -= k
        return if (stage.fits(k.photo)) Taken.Ready(k.photo) else Taken.Absent
    }

    /**
     * [job] ended with [photo], null when it was not read. The ticket of the choice that waits for it, null for none:
     * the caller shows it, or reads it as any other. Only once: whatever comes after it was given up is dropped.
     */
    fun done(job: Job, photo: P?): Int? {
        if (job.finished) return null
        job.finished = true
        val given = job.wanted
        job.wanted = false
        if (this.job === job) this.job = null
        val choice = job.choice
        if (choice == null) {
            when {
                closed || !given -> Unit
                photo != null && stage.fits(photo) -> { kept += Kept(job.item, photo); trim() }
                else -> failed += job.item
            }
            next()
        }
        return choice
    }

    /** [photo] of [item] left the TV: the next one asked for may be it. */
    fun left(item: MediaItem, photo: P) {
        if (closed || stage.pixels(photo) > ROOM / 2 || !stage.fits(photo) || kept.any { it.item.sameFile(item) }) return
        // One such at a time until [want] says which ones are next.
        kept.removeAll { k -> wanted.none { it.sameFile(k.item) } }
        kept += Kept(item, photo)
    }

    /** The photos' frame changed: those made for another one are read again. */
    fun frameChanged() {
        kept.removeAll { !stage.fits(it.photo) }
        failed.clear()
        job?.let { if (it.choice == null) it.wanted = false }
        next()
    }

    /** Nothing is read while [on]; what is ready stays. */
    fun hold(on: Boolean) {
        if (on == held) return
        held = on
        if (on) job?.let { if (it.choice == null) it.wanted = false } else next()
    }

    fun close() {
        closed = true
        job?.wanted = false
        kept.clear()
        wanted = emptyList()
    }

    private fun next() {
        if (closed || held || busy || job != null) return
        var room = ROOM
        for (item in wanted) {
            if (room <= 0) return
            val k = kept.firstOrNull { it.item.sameFile(item) }
            if (k != null) {
                room -= stage.pixels(k.photo)
            } else if (failed.none { it.sameFile(item) }) {
                job = Job(item, room)
                return stage.read(job!!)
            }
        }
    }

    /** What has no room goes, the last ones first. */
    private fun trim() {
        var room = ROOM
        for (item in wanted) {
            val k = kept.firstOrNull { it.item.sameFile(item) } ?: continue
            if (stage.pixels(k.photo) <= room) room -= stage.pixels(k.photo) else kept -= k
        }
    }

    companion object {
        /** The next one and the one before. */
        const val MAX = 2
        /** The pixels kept in all: one 4K frame. */
        const val ROOM = 3840L * 2160
    }
}
