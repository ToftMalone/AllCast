package com.allcast.capture.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.allcast.FakeApp
import com.allcast.model.MediaFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

/** A chosen photo in the TV's frame: whole, upright, black around it; and what is said of a file that cannot be read. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FakeApp::class)
class PhotoLoaderTest {
    @get:Rule val folder = TemporaryFolder()
    /** The files' bytes: off Android, ImageDecoder cannot read from the file descriptor a content resolver opens. */
    private val loader = PhotoLoader { ImageDecoder.createSource(ByteBuffer.wrap(File(it.path!!).readBytes())) }

    /** A photo red on its left half and blue on its right one. */
    private fun jpeg(w: Int, h: Int, orientation: Int? = null): File {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawColor(Color.BLUE)
            drawRect(0f, 0f, w / 2f, h.toFloat(), Paint().apply { color = Color.RED })
        }
        val f = folder.newFile("p${w}x$h-${orientation ?: 0}.jpg")
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        if (orientation != null) ExifInterface(f.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            saveAttributes()
        }
        return f
    }

    private fun load(f: File, w: Int = 1920, h: Int = 1080): Bitmap {
        val r = loader.load(Uri.fromFile(f), w, h)
        assertTrue("$r", r is PhotoLoader.Result.Ok)
        r as PhotoLoader.Result.Ok
        assertTrue("no path in the journal: ${r.detail}", !r.detail.contains("/") && !r.detail.contains("jpg"))
        assertEquals(w, r.frame.width)
        assertEquals(h, r.frame.height)
        return r.frame
    }

    private fun near(expected: Int, b: Bitmap, x: Int, y: Int) {
        val c = b.getPixel(x, y)
        val d = maxOf(abs(Color.red(c) - Color.red(expected)), abs(Color.green(c) - Color.green(expected)), abs(Color.blue(c) - Color.blue(expected)))
        assertTrue("($x, $y): ${Integer.toHexString(c)}, not ${Integer.toHexString(expected)}", d < 24 && Color.alpha(c) == 255)
    }

    @Test fun aLandscapePhotoFillsTheHeightWithBlackSides() {
        // 4:3 in 16:9: 1440 × 1080, from x = 240.
        val b = load(jpeg(1600, 1200))
        near(Color.BLACK, b, 200, 540)
        near(Color.RED, b, 300, 540)
        near(Color.BLUE, b, 1620, 540)
        near(Color.BLACK, b, 1720, 540)
        near(Color.RED, b, 300, 4)
        near(Color.RED, b, 300, 1075)
    }

    @Test fun aPortraitPhotoIsWhole() {
        // 3:4: 810 × 1080, from x = 555.
        val b = load(jpeg(1200, 1600))
        near(Color.BLACK, b, 500, 540)
        near(Color.RED, b, 600, 5)
        near(Color.BLUE, b, 1300, 1075)
        near(Color.BLACK, b, 1420, 540)
    }

    @Test fun theExifOrientationIsFollowed() {
        // Taken with the phone upright: stored landscape, turned a quarter clockwise to show. Its left is then the top.
        val b = load(jpeg(1600, 1200, ExifInterface.ORIENTATION_ROTATE_90))
        near(Color.BLACK, b, 500, 540)
        near(Color.RED, b, 960, 40)
        near(Color.BLUE, b, 960, 1040)
    }

    @Test fun aPanoramaAndASmallPhotoFitTheFrame() {
        val wide = load(jpeg(3000, 300))
        near(Color.BLACK, wide, 300, 400)
        near(Color.RED, wide, 300, 540)
        near(Color.BLUE, wide, 1900, 540)
        // Smaller than the frame: brought up to it, like any player.
        val small = load(jpeg(320, 180), 1280, 720)
        near(Color.RED, small, 5, 5)
        near(Color.BLUE, small, 1270, 710)
    }

    @Test fun aPhotoIsNeverDecodedAboveItsOwnSize() {
        assertEquals(1440 to 1080, photoTarget(8000, 6000, 1920, 1080))
        assertEquals(320 to 180, photoTarget(320, 180, 1920, 1080))
        assertEquals(810 to 1080, photoTarget(3000, 4000, 1920, 1080))
        // A strip's short side never rounds to nothing.
        val (w, h) = photoTarget(20_000, 4, 1920, 1080)
        assertTrue("$w×$h", w in 1..1920 && h >= 1)
    }

    @Test fun aFileThatIsGoneOrDamagedIsSaid() {
        val gone = PhotoLoader(ApplicationProvider.getApplicationContext<FakeApp>().contentResolver).load(Uri.fromFile(File(folder.root, "gone.jpg")), 1920, 1080)
        assertEquals(MediaFailure.Gone, (gone as PhotoLoader.Result.Failed).why)
        assertTrue("no path: ${gone.detail}", !gone.detail.contains("gone.jpg"))
        val not = folder.newFile("not.jpg").apply { writeText("not a photo at all") }
        assertEquals(MediaFailure.Unreadable, (loader.load(Uri.fromFile(not), 1920, 1080) as PhotoLoader.Result.Failed).why)
        val whole = jpeg(1600, 1200).readBytes()
        val cut = folder.newFile("cut.jpg").apply { writeBytes(whole.copyOf(whole.size / 2)) }
        assertEquals(MediaFailure.Unreadable, (loader.load(Uri.fromFile(cut), 1920, 1080) as PhotoLoader.Result.Failed).why)
        val empty = folder.newFile("empty.jpg")
        assertEquals(MediaFailure.Unreadable, (loader.load(Uri.fromFile(empty), 1920, 1080) as PhotoLoader.Result.Failed).why)
    }
}
