package com.allcast.capture.media

import android.graphics.Bitmap
import com.allcast.FakeApp
import com.allcast.cast.PhotoDetail
import com.allcast.cast.PhotoOnTv
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.PhotoScene
import com.allcast.model.PhotoView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The photo zoomed in on the TV: whose scene is drawn, and when its part in sight is read again. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FakeApp::class)
class PhotoViewingTest {
    /** What the relay was told, in order. */
    private val said = ArrayList<String>()
    private val drawn = ArrayList<PhotoScene?>()
    private var detail: PhotoDetail? = null
    private val jobs = ArrayList<PhotoViewing.Job>()
    private val timers = ArrayList<() -> Unit>()
    private var published: PhotoOnTv? = null
    private val viewing = PhotoViewing(object : PhotoViewing.Stage {
        override fun draw(scene: PhotoScene?, now: Boolean) { drawn += scene; said += if (now) "now" else "with the next picture" }
        override fun detail(detail: PhotoDetail?) { this@PhotoViewingTest.detail = detail; said += if (detail == null) "no detail" else "detail" }
        override fun read(job: PhotoViewing.Job) { jobs += job }
        override fun later(ms: Long, block: () -> Unit) { timers += block }
        override fun publish(photo: PhotoOnTv?) { published = photo }
    })

    private fun item(id: Long) = MediaItem(id, MediaType.Photo, "file", "", 0, "content://test/$id", 0, "")
    private val a = item(1)
    private val b = item(2)
    private fun photo(w: Int = 4000, h: Int = 3000) =
        PhotoLoader.Result.Ok(Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888), "", w, h)
    private fun scene(item: MediaItem = a, zoom: Float = 2f) = PhotoScene(item, PhotoView(zoom))
    /** Time passes: every wait is over. */
    private fun settle() { val t = timers.toList(); timers.clear(); t.forEach { it() } }
    private fun answer(job: PhotoViewing.Job): PhotoDetail =
        PhotoDetail(Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888), job.area).also { viewing.done(job, it) }

    @Test fun theDetailIsReadOnceTheViewSettles() {
        viewing.shown(a, photo())
        viewing.ask(scene(zoom = 1.5f))
        viewing.ask(scene(zoom = 1.8f))
        viewing.ask(scene(zoom = 2f))
        assertTrue(jobs.isEmpty())
        settle()
        assertEquals(1, jobs.size)
        assertEquals(2f, jobs[0].scale, 1e-3f)
        val d = answer(jobs[0])
        assertTrue(detail === d && published?.detail === d)
        // The same view pointed at: nothing to read again.
        viewing.ask(scene(zoom = 2f))
        settle()
        assertEquals(1, jobs.size)
    }

    @Test fun aMoveGivesTheReadingUp() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        settle()
        viewing.ask(scene(zoom = 3f))
        assertFalse(jobs[0].wanted)
        answer(jobs[0])
        assertNull(detail)
        settle()
        assertEquals(2, jobs.size)
        answer(jobs[1])
        assertNotNull(detail)
    }

    @Test fun anotherPhotoIsPlainAndTheLateSceneOfTheFirstOneIsNotForIt() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        settle()
        viewing.shown(b, photo())
        assertNull(drawn.last())
        assertFalse(jobs[0].wanted)
        val n = drawn.size
        viewing.ask(scene(a))
        assertEquals(n, drawn.size)
        assertEquals(b, published?.item)
        // And one that comes before its photo is kept for it.
        viewing.ask(scene(a, 3f))
        viewing.shown(a, photo())
        assertEquals(3f, drawn.last()!!.view.zoom, 0f)
    }

    @Test fun thePhotoThatLeavesKeepsItsZoomAndDetailUntilTheNextPicture() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        settle()
        answer(jobs[0])
        said.clear()
        viewing.shown(b, photo())
        // In that order: the relay then drops the detail with the picture, not before (GlRelay.setPhotoDetail).
        assertEquals(listOf("with the next picture", "no detail"), said)
    }

    @Test fun theSamePhotoInAnotherFrameKeepsItsZoom() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        settle()
        val d = answer(jobs[0])
        viewing.shown(a, photo())
        assertEquals(2f, drawn.last()!!.view.zoom, 0f)
        assertTrue(detail === d)
    }

    @Test fun aSmallPhotoHasNothingMoreToGive() {
        viewing.shown(a, photo(1440, 1080))
        viewing.ask(scene(zoom = 5f))
        settle()
        assertTrue(jobs.isEmpty())
    }

    @Test fun theWholePhotoDropsTheDetail() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        settle()
        answer(jobs[0])
        viewing.ask(scene(zoom = 1f))
        settle()
        assertNull(detail)
        assertNull(published?.detail)
    }

    @Test fun leavingThePageOrThePhotoGivesEverythingBack() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        settle()
        answer(jobs[0])
        viewing.ask(null)
        assertNull(drawn.last())
        assertNull(detail)
        viewing.ask(scene())
        viewing.gone()
        assertNull(drawn.last())
        assertNull(published)
        settle()
        assertEquals(1, jobs.size)
        // Shown again later: whole.
        viewing.shown(a, photo())
        assertNull(drawn.last())
    }

    @Test fun aPhoneThatCannotDrawItSaysSoAndKeepsThePlainPhoto() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        viewing.refuse()
        assertNull(drawn.last())
        assertTrue(published!!.refused)
        val n = drawn.size
        viewing.ask(scene(zoom = 3f))
        assertEquals(n, drawn.size)
        viewing.shown(b, photo())
        assertTrue(published!!.refused)
        settle()
        assertTrue(jobs.isEmpty())
    }

    @Test fun aReadingNotMadeIsAskedAgainOnceTheTvShowsThePhoto() {
        viewing.shown(a, photo())
        viewing.ask(scene())
        settle()
        viewing.again()
        settle()
        assertEquals(2, jobs.size)
        // It cannot be read: the picture stays enlarged, nothing more is tried for that view.
        viewing.done(jobs[1], null)
        settle()
        assertEquals(2, jobs.size)
        assertNull(detail)
    }
}
