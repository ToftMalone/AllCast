package com.allcast.capture.media

import com.allcast.cast.LinkHealth

/**
 * Whether the photos may have a larger frame than the quality's own, without Android: QualityPolicy.photoConfig says
 * which one, this says whether the session bears it. A larger frame costs the phone a new encoder and the TV's decoder
 * another size, and nobody asked for it: at the first sign that something does not take it, the photos go back to the
 * quality's own frame, and no sign is tried again and again.
 *
 * - For the rest of the session: the encoder was refused or died ([refused]), the TV dropped the cast within
 *   [DROP_MS] of the larger frame ([opened]), it kept asking for key frames, or fell behind, in the first seconds of it
 *   ([health]); or, at any time, the link could not carry it: AirPlay has no congestion control to say so, only the
 *   pictures dropped.
 * - For a weak link ([share]: congestion control took a good part of the bitrate) or a hot phone ([heat]): until the
 *   link carries everything again, or the phone cooled, and [MAX_BACKS] times in all. The frame grows back with a next
 *   photo only (MediaCapture), never under the one that shows.
 *
 * One thread; [lines] and [allowed] are read from any.
 */
internal class PhotoFraming(private val now: () -> Long) {
    /** The lines of the larger frame that the encoder makes now; 0 while it makes the quality's own. */
    @Volatile var lines = 0
        private set

    /** A photo may have a larger frame now. */
    @Volatile var allowed = true
        private set

    /** Given up for the rest of the session. */
    var over = false
        private set
    private var weak = false
    /** How many times the link or the heat took the larger frame back. */
    private var backs = 0
    /** When the frame changed size last. */
    private var since = 0L
    private var troubles = 0
    /** What the link counted of trouble so far, null before its first figures. */
    private var counted: Long? = null
    /** Pictures dropped for a link that fell behind: the count so far, and which of the last [RESET_WINDOW] figures had some. */
    private var resets: Int? = null
    private val behind = ArrayDeque<Boolean>()

    /** The encoder makes a photo's frame of [lines] from now on, or the quality's own (0). */
    fun runs(lines: Int) {
        if (lines == this.lines) return
        this.lines = lines
        since = now()
        troubles = 0
        behind.clear()
    }

    /** The phone could not make the larger frame. */
    fun refused() {
        over = true
        changed()
    }

    /** The part of its bitrate that the encoder may send now. True: back to the quality's own frame at once. */
    fun share(share: Double): Boolean {
        if (share < WEAK_SHARE) {
            if (!weak) back()
            weak = true
        } else if (share >= WHOLE_SHARE) {
            weak = false
        }
        return changed()
    }

    /** The phone's heat step: above 0, the frame is the quality's own (QualityPolicy). */
    fun heat(step: Int) {
        if (step > 0) back()
        changed()
    }

    private fun back() { if (lines > 0 && ++backs >= MAX_BACKS) over = true }

    /** The TV takes the stream anew: at the start, or after it was lost. True: as [share]. */
    fun opened(): Boolean {
        counted = null
        resets = null
        behind.clear()
        if (lines > 0 && now() - since < DROP_MS) over = true
        return changed()
    }

    /** The link's figures, once a second. True: as [share]. */
    fun health(h: LinkHealth): Boolean {
        val n = h.pictureLossRequests + h.refused + h.busResets
        val before = counted
        counted = n
        if (lines > 0 && before != null && n > before && now() - since <= WATCH_MS && ++troubles >= MAX_TROUBLES) over = true
        val last = resets
        resets = h.busResets
        if (lines > 0 && last != null) {
            behind.addLast(h.busResets > last)
            if (behind.size > RESET_WINDOW) behind.removeFirst()
            if (behind.count { it } >= MAX_TROUBLES) over = true
        }
        return changed()
    }

    private fun changed(): Boolean {
        allowed = !over && !weak
        return lines > 0 && !allowed
    }

    companion object {
        /** RateControl takes a fifth off at each second of losses: the third in a row, not one bad moment. */
        const val WEAK_SHARE = 0.6
        const val WHOLE_SHARE = 0.95
        const val MAX_BACKS = 2
        const val DROP_MS = 60_000L
        /** Its first seconds, and how many of them with trouble are too many (one is the new size's own). */
        const val WATCH_MS = 10_000L
        const val MAX_TROUBLES = 3
        /** Among how many of the last figures (one a second) that many with dropped pictures are too many. */
        const val RESET_WINDOW = 10
    }
}
