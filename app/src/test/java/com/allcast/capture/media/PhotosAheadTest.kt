package com.allcast.capture.media

import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The photos read before they are chosen: the next one first, one at a time, never in the way of a choice. */
class PhotosAheadTest {
    /** A photo read for a frame of [lines]. */
    private data class Shot(val id: Long, val lines: Int)

    /** The lines a photo's frame has now. */
    private var lines = 1080
    private val jobs = ArrayList<PhotosAhead.Job>()
    private val ahead = PhotosAhead(object : PhotosAhead.Stage<Shot> {
        override fun read(job: PhotosAhead.Job) { jobs += job }
        override fun fits(photo: Shot) = photo.lines == lines
        override fun pixels(photo: Shot) = photo.lines * 16L / 9 * photo.lines
    })

    private fun item(id: Long) = MediaItem(id, MediaType.Photo, "p$id", "", uri = "u$id")
    private val a = item(1)
    private val b = item(2)
    private val c = item(3)
    private val video = MediaItem(9, MediaType.Video, "v", "", uri = "u9")

    private val job get() = jobs.last()
    private fun asked() = jobs.map { it.item.id }
    /** The job under way ends as MediaCapture's does: read when it is still wanted and its frame has room. */
    private fun end(shot: Shot? = Shot(job.item.id, lines).takeIf { job.wanted && it.lines * 16L / 9 * it.lines <= job.room }): Int? = ahead.done(job, shot)
    private fun ready(item: MediaItem): Shot? = (ahead.take(1, item) as? PhotosAhead.Taken.Ready)?.photo

    @Test fun theNextOneFirstThenTheOneBeforeInTheQualitysFrame() {
        ahead.want(listOf(a, b))
        assertEquals(listOf(1L), asked())
        end()
        assertEquals(listOf(1L, 2L), asked())
        end()
        assertEquals("two, no more", 2, jobs.size)
        assertEquals(Shot(1, 1080), ready(a))
        assertEquals(Shot(2, 1080), ready(b))
    }

    @Test fun in4kTheNextOneAlone() {
        lines = 2160
        ahead.want(listOf(a, b))
        end()
        assertEquals(listOf(1L), asked())
        // The user turns round: the other one takes its place.
        ahead.want(listOf(b, a))
        assertEquals(listOf(1L, 2L), asked())
        end()
        assertEquals("the first one keeps no room for the second", 2, jobs.size)
        assertEquals(PhotosAhead.Taken.Absent, ahead.take(1, a))
        assertEquals(Shot(2, 2160), ready(b))
    }

    @Test fun aChoiceNeverWaitsBehindAnother() {
        ahead.want(listOf(a, b))
        assertEquals(PhotosAhead.Taken.Absent, ahead.take(1, c))
        assertFalse("given up", job.wanted)
        ahead.busy = true
        end()
        assertEquals("nothing starts while the choice is read", 1, jobs.size)
        ahead.want(listOf(item(4)))
        assertEquals(1, jobs.size)
        ahead.busy = false
        assertEquals(listOf(1L, 4L), asked())
    }

    @Test fun aChoiceTakesTheReadingUnderWay() {
        ahead.want(listOf(a, b))
        assertEquals(PhotosAhead.Taken.Coming, ahead.take(7, a))
        assertTrue(job.wanted)
        // Neither the next neighbours, a pause nor a new frame stop what the user waits for.
        ahead.want(listOf(b))
        ahead.hold(true)
        ahead.frameChanged()
        assertTrue(job.wanted)
        assertEquals(7, end())
        // It failed: the caller reads it as any other, and says why it fails.
        ahead.hold(false)
        assertEquals(2L, job.item.id)
        ahead.take(8, b)
        assertEquals(8, end(shot = null))
    }

    @Test fun anotherChoiceMeanwhileFreesTheReading() {
        ahead.want(listOf(a, b))
        ahead.take(7, a)
        assertEquals(PhotosAhead.Taken.Absent, ahead.take(8, video))
        assertFalse(job.wanted)
        assertNull(end())
    }

    @Test fun aPhotoThatCannotBeReadSaysNothingAndIsNotTriedAgain() {
        ahead.want(listOf(a, b))
        assertNull(end(shot = null))
        end()
        ahead.want(listOf(a, b))
        assertEquals(listOf(1L, 2L), asked())
        assertEquals("read, and failing, once chosen", PhotosAhead.Taken.Absent, ahead.take(1, a))
    }

    /** A shared file whose app does not answer in time: given up once, its late answer changes nothing. */
    @Test fun aReadingGivenUpIsOverForGood() {
        ahead.want(listOf(a, b))
        val silent = job
        assertNull(ahead.done(silent, null))
        assertFalse(silent.wanted)
        assertEquals("the next one is read, not the silent one again", listOf(1L, 2L), asked())
        assertNull(ahead.done(silent, Shot(1, lines)))
        assertEquals(PhotosAhead.Taken.Coming, ahead.take(7, b))
        val awaited = job
        assertEquals("the choice reads it itself", 7, ahead.done(awaited, null))
        assertNull(ahead.done(awaited, Shot(2, lines)))
        assertEquals(PhotosAhead.Taken.Absent, ahead.take(8, a))
    }

    @Test fun aFileChangedSinceIsReadAgain() {
        ahead.want(listOf(a))
        end()
        val turned = a.copy(modified = 5)
        assertEquals(PhotosAhead.Taken.Absent, ahead.take(1, turned))
        ahead.want(listOf(turned))
        assertEquals(turned, job.item)
        assertEquals(2, jobs.size)
    }

    @Test fun anotherFrameIsReadAgain() {
        ahead.want(listOf(a, b))
        end()
        end()
        lines = 2160
        ahead.frameChanged()
        assertEquals(listOf(1L, 2L, 1L), asked())
        end()
        assertEquals(Shot(1, 2160), ready(a))
        // Read for a frame that changed meanwhile: not kept.
        ahead.want(listOf(c))
        lines = 1080
        ahead.frameChanged()
        assertFalse(job.wanted)
        end(Shot(3, 2160))
        assertEquals(3L, job.item.id)
        end()
        assertEquals(Shot(3, 1080), ready(c))
    }

    @Test fun nothingIsReadOnAPausedCastOrAHotPhone() {
        ahead.want(listOf(a, b))
        end()
        ahead.hold(true)
        assertFalse(job.wanted)
        assertNull(end())
        ahead.want(listOf(a, c))
        assertEquals(2, jobs.size)
        // What was ready stays, and the rest goes on after it.
        ahead.hold(false)
        assertEquals(listOf(1L, 2L, 3L), asked())
        assertEquals(Shot(1, 1080), ready(a))
    }

    @Test fun thePhotoThatLeavesTheTvIsReadyForPrevious() {
        ahead.want(listOf(b))
        end()
        assertEquals(Shot(2, 1080), ready(b))
        ahead.left(a, Shot(1, 1080))
        ahead.want(listOf(c, a))
        end()
        assertEquals("the one before is not read again", listOf(2L, 3L), asked())
        assertEquals(Shot(1, 1080), ready(a))
        // In 4K it has no room: the next one does.
        lines = 2160
        ahead.frameChanged()
        ahead.left(b, Shot(2, 2160))
        assertEquals(PhotosAhead.Taken.Absent, ahead.take(1, b))
    }

    @Test fun thePhotosThatLeaveTheTvDoNotPileUp() {
        for (i in 10L..20L) ahead.left(item(i), Shot(i, 1080))
        assertEquals(1, (10L..20L).count { ready(item(it)) != null })
    }

    @Test fun nothingOutlivesTheCast() {
        ahead.want(listOf(a, b))
        end()
        ahead.close()
        assertFalse(job.wanted)
        assertNull(end(Shot(2, 1080)))
        assertEquals(PhotosAhead.Taken.Absent, ahead.take(1, a))
        ahead.want(listOf(c))
        assertEquals(2, jobs.size)
    }
}
