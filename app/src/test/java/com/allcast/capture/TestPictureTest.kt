package com.allcast.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.core.app.ApplicationProvider
import com.allcast.FakeApp
import com.allcast.saveBitmap
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The picture « Tester ma TV » sends: detailed, moving everywhere, and never a flash. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr", application = FakeApp::class)
class TestPictureTest {
    private val picture = TestPicture(ApplicationProvider.getApplicationContext<FakeApp>(), 1920, 1080)

    private fun at(t: Long): Bitmap = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888).also { picture.draw(Canvas(it), t) }

    private fun light(b: Bitmap): IntArray {
        val px = IntArray(1920 * 1080).also { b.getPixels(it, 0, 1920, 0, 0, 1920, 1080) }
        return IntArray(px.size) { i -> val p = px[i]; ((p shr 16 and 255) * 54 + (p shr 8 and 255) * 183 + (p and 255) * 19) shr 8 }
    }

    @Test fun itMovesWithDetailAndWithoutFlashing() {
        val first = at(5_000)
        saveBitmap("TestTV-image", first)
        val a = light(first)
        val b = light(at(5_033))
        // Grain: neighbours differ nearly everywhere outside the plate.
        val grain = (1 until a.size).count { abs(a[it] - a[it - 1]) > 2 } / a.size.toDouble()
        assertTrue("detail $grain", grain > 0.4)
        // From one picture to the next, most of it changed.
        val moved = a.indices.count { abs(a[it] - b[it]) > 2 } / a.size.toDouble()
        assertTrue("moved $moved", moved > 0.4)
        // Its light as a whole hardly changes over the whole test.
        val means = (0L..20_000L step 1_700).map { light(at(it)).average() }
        assertTrue("light $means", means.max() - means.min() < 12)
    }
}
