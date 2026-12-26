package com.allcast.capture.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import com.allcast.FakeApp
import com.allcast.model.FrameArea
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.PhotoView
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A part of a photo read again from its file: the right one, upright, finer than the frame's picture, or not at all. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FakeApp::class)
class PhotoDetailLoaderTest {
    @get:Rule val folder = TemporaryFolder()
    private val photos = PhotoLoader { ImageDecoder.createSource(ByteBuffer.wrap(File(it.path!!).readBytes())) }
    private var orientation: Int? = null
    private var closed = 0
    private val loader = PhotoDetailLoader { uri ->
        val f = File(uri.path!!)
        val stored = BitmapFactory.decodeFile(f.path)
        // Robolectric's region decoder is a stub: the region is cut out of the stored pixels, as Android's does.
        object : PhotoDetailLoader.File {
            override val width = stored.width
            override val height = stored.height
            override val orientation = this@PhotoDetailLoaderTest.orientation ?: f.inputStream().use(PhotoDetailLoader::orientationOf)
            override fun read(part: Rect, options: BitmapFactory.Options): Bitmap {
                val b = Bitmap.createBitmap(stored, part.left, part.top, part.width(), part.height())
                val n = options.inSampleSize
                return if (n <= 1) b else Bitmap.createScaledBitmap(b, part.width() / n, part.height() / n, true)
            }
            override fun close() { closed++ }
        }
    }

    /** Four quarters of different colours, and fine stripes in the first one: the stored picture, whatever [turn] says. */
    private fun jpeg(w: Int, h: Int, turn: Int): File {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            val p = Paint()
            listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW).forEachIndexed { i, c ->
                p.color = c
                val x = i % 2 * w / 2f
                val y = i / 2 * h / 2f
                drawRect(x, y, x + w / 2f, y + h / 2f, p)
            }
            p.color = Color.WHITE
            for (x in 0 until w / 2 step 16) drawRect(x.toFloat(), 0f, x + 8f, h / 2f, p)
        }
        val f = folder.newFile("p$turn-$w.jpg")
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        ExifInterface(f.path).apply { setAttribute(ExifInterface.TAG_ORIENTATION, turn.toString()); saveAttributes() }
        return f
    }

    private fun job(f: File, view: PhotoView): PhotoViewing.Job {
        val photo = photos.load(Uri.fromFile(f), 1920, 1080) as PhotoLoader.Result.Ok
        val item = MediaItem(1, MediaType.Photo, "", "", 0, Uri.fromFile(f).toString(), 0, "")
        val place = PhotoViewing.placeOf(photo)
        return PhotoViewing.Job(item, photo, place, view.area.with(place)!!, minOf(view.zoom, photo.width / (place.width * 1920)))
    }

    @Test fun everyOrientationGivesWhatTheTvShows() {
        for (turn in ExifInterface.ORIENTATION_NORMAL..ExifInterface.ORIENTATION_ROTATE_270) {
            val job = job(jpeg(3200, 2400, turn), PhotoView(2f, 0.45f, 0.45f))
            val r = loader.read(job)
            assertNotNull("$turn: ${r.why}", r.detail)
            val d = r.detail!!
            assertTrue("$turn: finer than the frame", d.picture.width > d.area.width * 1920 * 1.3f)
            assertTrue("$turn covers", d.area.covers(job.area))
            // The four corners of what was read, against the same places of the frame's picture (quarters: no stripes needed).
            assertTrue("$turn", PhotoDetailLoader.unlikeness(d.picture, job.photo.frame, d.area) < 10)
        }
    }

    @Test fun aWrongOrientationIsNotShown() {
        val f = jpeg(2400, 2400, ExifInterface.ORIENTATION_ROTATE_90)
        // HEIF: the decoder's pixels are upright though EXIF says turned. What fits what the TV shows is taken.
        orientation = ExifInterface.ORIENTATION_NORMAL
        val r = loader.read(job(f, PhotoView(2f, 0.5f, 0.5f)))
        assertNull(r.detail)
        assertTrue(r.why, r.why!!.contains("not what the TV shows"))
        val upright = jpeg(2404, 2404, ExifInterface.ORIENTATION_NORMAL)
        orientation = ExifInterface.ORIENTATION_ROTATE_90
        assertNotNull(loader.read(job(upright, PhotoView(2f, 0.5f, 0.5f))).detail)
    }

    @Test fun whatCannotBeReadIsSaidWithoutAPath() {
        val f = jpeg(3200, 2400, 1)
        val job = job(f, PhotoView(2f))
        for (e in listOf(IOException("/secret/$f"), SecurityException("$f"), IllegalArgumentException("$f"))) {
            val r = PhotoDetailLoader { throw e }.read(job)
            assertNull(r.detail)
            assertEquals(e.javaClass.simpleName, r.why)
        }
        job.wanted = false
        val r = loader.read(job)
        assertNull(r.detail)
        assertNull(r.why)
        assertEquals(1, closed)
    }

    @Test fun theStoredRectangleOfEachOrientation() {
        // An upright photo of 40 × 30, its rectangle at the top left.
        val r = Rect(0, 0, 10, 5)
        val at = { t: Int -> PhotoDetailLoader.stored(r, t, 40, 30) }
        assertEquals(Rect(0, 0, 10, 5), at(1))
        assertEquals(Rect(30, 0, 40, 5), at(2))
        assertEquals(Rect(30, 25, 40, 30), at(3))
        assertEquals(Rect(0, 25, 10, 30), at(4))
        assertEquals(Rect(0, 0, 5, 10), at(5))
        // Turned a quarter clockwise to be seen: its top left is stored at the bottom left.
        assertEquals(Rect(0, 30, 5, 40), at(6))
        assertEquals(Rect(25, 30, 30, 40), at(7))
        assertEquals(Rect(25, 0, 30, 10), at(8))
    }

    @Test fun thePartIsMadeOfWholePixelsInsideThePhoto() {
        val place = FrameArea(0.125f, 0f, 0.75f, 1f)
        assertEquals(Rect(0, 0, 4000, 3000), PhotoDetailLoader.part(FrameArea.FULL, place, 4000, 3000))
        val p = PhotoDetailLoader.part(FrameArea(0.5f, 0.5f, 0.1f, 0.1f), place, 4000, 3000)
        assertTrue(abs(p.left - 2000) <= 1 && abs(p.top - 1500) <= 1 && abs(p.width() - 533) <= 2 && abs(p.height() - 300) <= 2)
    }
}
