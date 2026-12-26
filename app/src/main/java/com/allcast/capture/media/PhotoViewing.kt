package com.allcast.capture.media

import com.allcast.cast.PhotoDetail
import com.allcast.cast.PhotoOnTv
import com.allcast.capture.QualityPolicy
import com.allcast.model.FrameArea
import com.allcast.model.MediaItem
import com.allcast.model.PhotoScene

/**
 * What is done with the photo on the TV (a zoom, a pointer, a drawing), for MediaCapture: which photo it is for, and when
 * its part in sight is read again from the file. One thread, but for [Job.wanted].
 *
 * - A scene is for one photo: what comes for another one is not drawn. A new photo is whole and plain; the same one shown
 *   again (after a pause, in another encoder's frame) keeps what was done with it.
 * - The frame's picture has no more than the frame's pixels: zoomed in, it is blurry. [SETTLE_MS] after the last move,
 *   the part in sight is read from the file ([Stage.read]). A move or another photo gives that reading up. What was read
 *   stays over the frame's picture at its place until a better one comes, so nothing jumps.
 */
internal class PhotoViewing(private val stage: Stage) {
    interface Stage {
        /** What the relay draws of the photo from now on, null for the plain photo; [now]: at once, not with the next picture. */
        fun draw(scene: PhotoScene?, now: Boolean)
        fun detail(detail: PhotoDetail?)
        /** Reads [job] off this thread, then [done]; may not, when the phone has better to do. */
        fun read(job: Job)
        /** Runs [block] on this thread in [ms]. */
        fun later(ms: Long, block: () -> Unit)
        fun publish(photo: PhotoOnTv?)
    }

    /** The part [area] of [photo] to read, [scale] times finer than the photo's frame at most. */
    class Job internal constructor(val item: MediaItem, val photo: PhotoLoader.Result.Ok, val place: FrameArea, val area: FrameArea, val scale: Float) {
        /** False: given up. Read by the thread that reads it. */
        @Volatile var wanted = true
            internal set
    }

    private class Shown(val item: MediaItem, val photo: PhotoLoader.Result.Ok, val place: FrameArea)

    private var shown: Shown? = null
    /** The last scene asked for, for whichever photo, and the one drawn. */
    private var asked: PhotoScene? = null
    private var scene: PhotoScene? = null
    private var detail: PhotoDetail? = null
    private var job: Job? = null
    private var moves = 0
    private var refused = false

    /** [photo] goes on the TV (the caller draws it next), or will once the pause's card goes. */
    fun shown(item: MediaItem, photo: PhotoLoader.Result.Ok) {
        val another = !item.sameFile(shown?.item)
        shown = Shown(item, photo, placeOf(photo))
        scene = asked?.takeIf { !refused && item.sameFile(it.item) }
        stage.draw(scene, now = false)
        // After the scene: the photo that leaves keeps its detail until then.
        if (another) setDetail(null)
        publish()
        settleLater()
    }

    /** Something else than a photo goes on the TV. */
    fun gone() {
        if (shown == null) return
        shown = null
        scene = null
        asked = null
        settleLater()
        setDetail(null)
        stage.draw(null, now = false)
        publish()
    }

    /** The user moved, pointed or drew ([s]); null: the plain photo again. */
    fun ask(s: PhotoScene?) {
        asked = s
        val on = shown ?: return
        if (refused || (s != null && !on.item.sameFile(s.item))) return
        val before = scene
        if (s == null && before == null) return
        scene = s
        stage.draw(s, now = true)
        if (s?.view != before?.view) settleLater()
        // The page is left: its memory too.
        if (s == null && detail != null) { setDetail(null); publish() }
    }

    /** The TV shows the cast again: a reading asked for meanwhile was not made. */
    fun again() = settleLater()

    /** The relay could not draw a scene: the plain photo stays, for the rest of the cast. */
    fun refuse() {
        if (refused) return
        refused = true
        scene = null
        settleLater()
        setDetail(null)
        stage.draw(null, now = true)
        publish()
    }

    /** [job] was read into [picture], [area] of the frame; null when it could not be. */
    fun done(job: Job, picture: PhotoDetail?) {
        if (job !== this.job || !job.wanted) return
        this.job = null
        if (picture == null) return
        setDetail(picture)
        publish()
    }

    /** The reading under way is for a view that is no more; another one comes once it settles. */
    private fun settleLater() {
        job?.wanted = false
        job = null
        val move = ++moves
        if (scene != null) stage.later(SETTLE_MS) { if (move == moves) settle() }
    }

    private fun settle() {
        val on = shown ?: return
        val view = scene?.view ?: return
        if (view.whole) {
            // Shrunk to the whole photo, the detail would only shimmer.
            if (detail != null) { setDetail(null); publish() }
            return
        }
        val area = view.area.with(on.place) ?: return
        // The photo's own pixels for one of its frame: no more can be had.
        val most = on.photo.width / (on.place.width * on.photo.frame.width)
        val scale = minOf(view.zoom, most)
        if (scale < WORTH) return
        detail?.let { d -> if (d.area.covers(area) && d.picture.width / (d.area.width * on.photo.frame.width) > scale * 0.9f) return }
        job = Job(on.item, on.photo, on.place, area, scale).also(stage::read)
    }

    private fun setDetail(d: PhotoDetail?) {
        if (d == null && detail == null) return
        detail = d
        stage.detail(d)
    }

    private fun publish() = stage.publish(shown?.let { PhotoOnTv(it.item, it.photo.frame, it.place, detail, refused) })

    companion object {
        /** A view that has not moved for this long is read in detail. */
        const val SETTLE_MS = 250L
        /** Under this many times the frame's own detail, a reading would not be seen. */
        private const val WORTH = 1.1f

        fun placeOf(photo: PhotoLoader.Result.Ok): FrameArea {
            val w = photo.frame.width
            val h = photo.frame.height
            val r = QualityPolicy.fit(photo.width, photo.height, w, h)
            return FrameArea(r.x / w.toFloat(), r.y / h.toFloat(), maxOf(1, r.width) / w.toFloat(), maxOf(1, r.height) / h.toFloat())
        }
    }
}
