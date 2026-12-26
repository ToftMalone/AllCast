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
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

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

    /** How far the grey levels of [b] spread around their mean, in a square of its middle. */
    private fun spread(b: Bitmap): Double {
        val px = IntArray(200 * 200).also { b.getPixels(it, 0, 200, b.width / 2 - 100, b.height / 2 - 100, 200, 200) }.map { Color.green(it) }
        val mean = px.average()
        return sqrt(px.sumOf { (it - mean) * (it - mean) } / px.size)
    }

    /** A grey photo with the noise of a sensor. */
    private fun noisy(w: Int, h: Int): Bitmap {
        val r = Random(7)
        val px = IntArray(w * h) { (128 + r.nextGaussian() * 20).toInt().coerceIn(0, 255).let { v -> Color.rgb(v, v, v) } }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun file(name: String, b: Bitmap, format: Bitmap.CompressFormat) =
        folder.newFile(name).also { f -> f.outputStream().use { b.compress(format, 98, it) } }

    @Test fun everyPixelOfThePhotoCounts() {
        // One black pixel, one white, everywhere: grey on the TV, never the black and white grain of some of them.
        val w = 3000
        val h = 4000
        val board = Bitmap.createBitmap(IntArray(w * h) { if ((it % w + it / w) % 2 == 0) Color.BLACK else Color.WHITE }, w, h, Bitmap.Config.ARGB_8888)
        val b = load(file("board", board, Bitmap.CompressFormat.PNG))
        near(0xFF7F7F7F.toInt(), b, 960, 540)
        assertTrue("${spread(b)}", spread(b) < 2)
    }

    @Test fun theSensorsNoiseIsAveragedNotKept() {
        val photo = noisy(3000, 4000)
        val before = spread(photo)
        for ((name, format) in listOf("jpeg" to Bitmap.CompressFormat.JPEG, "png" to Bitmap.CompressFormat.PNG)) {
            val after = spread(load(file("noisy$name", photo, format)))
            // 3.7 pixels a side for one: a little over a quarter is left. Dropping pixels keeps most of it.
            assertTrue("$name: $before then $after", after < before * 0.4)
        }
        // Turned by its orientation too.
        val turned = file("noisyturned", noisy(4000, 3000), Bitmap.CompressFormat.JPEG)
        ExifInterface(turned.path).apply { setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString()); saveAttributes() }
        val b = load(turned)
        near(Color.BLACK, b, 500, 540)
        assertTrue(spread(b) < before * 0.4)
    }

    @Test fun transparencyIsOnBlackAndAPhotoOfTheFramesSizeIsKept() {
        val half = Bitmap.createBitmap(3840, 2160, Bitmap.Config.ARGB_8888).apply { eraseColor(0x80FFFFFF.toInt()) }
        near(0xFF808080.toInt(), load(file("half", half, Bitmap.CompressFormat.PNG)), 960, 540)
        val same = noisy(1920, 1080)
        assertTrue(load(file("same", same, Bitmap.CompressFormat.PNG)).sameAs(same))
    }

    @Test fun aHugePhotoIsDecodedSmaller() {
        fun at(w: Int, h: Int, jpeg: Boolean) = photoTarget(w, h, 1920, 1080).let { (tw, th) -> photoSample(w, h, tw, th, jpeg) }
        assertEquals(listOf(2, 1), listOf(at(4000, 3000, true), at(4000, 3000, false)))
        assertEquals(listOf(2, 1), listOf(at(3000, 4000, true), at(3000, 4000, false)))
        assertEquals(listOf(4, 2), listOf(at(8160, 6120, true), at(8160, 6120, false)))
        assertEquals(listOf(8, 4), listOf(at(16320, 12240, true), at(16320, 12240, false)))
        assertEquals(listOf(1, 1), listOf(at(1600, 1200, true), at(1600, 1200, false)))
    }

    @Test fun shrinkingKeepsTheMean() {
        val r = Random(3)
        val px = IntArray(101 * 67) { val v = r.nextInt(256); Color.rgb(v, v, v) }
        val out = areaShrink(101, 67, 40, 23) { y, into -> px.copyInto(into, 0, y * 101, (y + 1) * 101) }
        assertEquals(px.map { Color.red(it) }.average(), out.map { Color.red(it) }.average(), 0.5)
        val flat = areaShrink(101, 67, 40, 23) { _, into -> into.fill(0xFF123456.toInt()) }
        assertTrue(flat.all { it == 0xFF123456.toInt() })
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

    @Test fun theFrameFollowsThePhotosOwnSizeUpright() {
        var asked: Pair<Int, Int>? = null
        // Turned by its EXIF orientation: 600 × 800 as it shows.
        val r = loader.load(Uri.fromFile(jpeg(800, 600, ExifInterface.ORIENTATION_ROTATE_90))) { w, h ->
            asked = w to h
            1280 to 720
        }
        assertEquals(600 to 800, asked)
        r as PhotoLoader.Result.Ok
        assertEquals(600 to 800, r.width to r.height)
        assertEquals(1280 to 720, r.frame.width to r.frame.height)
    }

    @Test fun aPhotoReadInAdvanceIsGivenUpAsSoonAsNobodyWantsIt() {
        val f = Uri.fromFile(jpeg(800, 600))
        assertTrue(loader.load(f, { true }) { _, _ -> 1920 to 1080 } is PhotoLoader.Result.Ok)
        // No room for its frame.
        assertTrue(loader.load(f, { true }) { _, _ -> null } is PhotoLoader.Result.Failed)
        // Before it is decoded, and after: another photo was chosen.
        var framed = false
        assertTrue(loader.load(f, { false }) { _, _ -> framed = true; 1920 to 1080 } is PhotoLoader.Result.Failed)
        assertTrue(!framed)
        assertTrue(loader.load(f, { !framed }) { _, _ -> framed = true; 1920 to 1080 } is PhotoLoader.Result.Failed)
    }
}
