package com.allcast

import androidx.test.core.app.ApplicationProvider
import com.allcast.capture.TvCardArt
import com.allcast.model.TvCard
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The card the TV shows instead of the phone's screen (capture/TvCardArt.kt), as the GL relay gets it: 1920 × 1080 for
 * each kind, English and French, plus a 720p frame and a 4K one (rendered at half size). Always dark. Look at them for
 * the glyph (the Material Symbols ligature must draw), lines that fit, and the footer inside a 5 % overscan.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FakeApp::class)
class TvCardScreenshotTest {
    private fun render(card: TvCard, w: Int = 1920, h: Int = 1080) =
        TvCardArt.render(ApplicationProvider.getApplicationContext(), card, w, h)

    private fun all(suffix: String) {
        for (card in listOf(TvCard.Paused, TvCard.Call, TvCard.Locked, TvCard.Hidden, TvCard.Heat, TvCard.Private, TvCard.Choosing)) {
            val b = render(card)
            assertEquals(1920, b.width)
            assertEquals(1080, b.height)
            saveBitmap("TV-carte-${card.name.lowercase()}$suffix", b)
        }
    }

    @Test fun english() = all("-en")

    @Test @Config(qualifiers = "fr")
    fun french() = all("")

    @Test @Config(qualifiers = "fr")
    fun sizes() {
        val small = render(TvCard.Private, 1280, 720)
        assertEquals(1280, small.width)
        saveBitmap("TV-carte-private-720p", small)
        saveBitmap("TV-carte-choosing-720p", render(TvCard.Choosing, 1280, 720))
        // A 4K frame gets a half-size card (the GL relay scales it up).
        val big = render(TvCard.Paused, 3840, 2160)
        assertEquals(1920, big.width)
        assertEquals(1080, big.height)
        saveBitmap("TV-carte-paused-4k", big)
    }
}
