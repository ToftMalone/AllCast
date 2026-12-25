package com.allcast.capture

import android.graphics.Matrix
import androidx.test.core.app.ApplicationProvider
import com.allcast.FakeApp
import com.allcast.model.TvCard
import com.allcast.saveBitmap
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The TV cards that move (CardScene.kt, TvCardArt.kt): their movements, and the places GL gets against the Canvas's. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FakeApp::class, qualifiers = "fr")
class CardSceneTest {
    private fun scene(card: TvCard, w: Int = 1920, h: Int = 1080) = TvCardArt.scene(ApplicationProvider.getApplicationContext(), card, w, h)

    /** The corners given to GL are those of the Canvas's matrix, for every picture of the card at any time. */
    @Test fun glDrawsWhereTheCanvasDoes() {
        val s = scene(TvCard.Paused)
        val got = FloatArray(8)
        for (ms in listOf(0L, 7_300L, 61_000L, 599_000L)) for (sprite in s.sprites) {
            val p = sprite.pose(ms)
            val w = sprite.bitmap.width.toFloat()
            val h = sprite.bitmap.height.toFloat()
            val m = Matrix().apply {
                setTranslate(-w / 2, -h / 2); postScale(p.scale, p.scale); postRotate(p.degrees); postTranslate(p.x, p.y)
            }
            val want = floatArrayOf(0f, h, w, h, 0f, 0f, w, 0f)
            m.mapPoints(want)
            CardMoves.corners(sprite.bitmap.width, sprite.bitmap.height, p, s.width, s.height, got)
            for (i in 0 until 4) {
                assertEquals(want[2 * i], (got[2 * i] + 1) / 2 * s.width, 0.05f)
                assertEquals(want[2 * i + 1], (1 - got[2 * i + 1]) / 2 * s.height, 0.05f)
            }
        }
    }

    /** From one picture to the next (34 ms) nothing jumps, over the whole time a card moves. */
    @Test fun nothingJumps() {
        val s = scene(TvCard.Paused, 640, 360)
        for (sprite in s.sprites) {
            var last = sprite.pose(0)
            for (ms in 34L..TvCard.Paused.moveMs step 34) {
                val p = sprite.pose(ms)
                val turned = abs(p.degrees - last.degrees).let { minOf(it, 360 - it) }
                assertTrue("at $ms: $last → $p", abs(p.x - last.x) < 0.5f && abs(p.y - last.y) < 0.5f && turned < 0.5f && abs(p.scale - last.scale) < 0.01f && abs(p.alpha - last.alpha) < 0.1f)
                last = p
            }
        }
    }

    @Test fun theLightLinesTakeTurns() {
        val n = TvCardArt.lines(TvCard.Paused).size
        for (i in 0 until n) {
            val middle = i * TvCardArt.LINE_MS + TvCardArt.LINE_MS / 2
            for (j in 0 until n) assertEquals(if (i == j) 1f else 0f, CardMoves.lineAlpha(middle, j, n, TvCardArt.LINE_MS), 0f)
            // Between two, none.
            for (j in 0 until n) assertEquals(0f, CardMoves.lineAlpha(i * TvCardArt.LINE_MS, j, n, TvCardArt.LINE_MS), 0f)
        }
        for (card in TvCard.entries) if (card != TvCard.Paused) assertTrue(TvCardArt.lines(card).isEmpty())
    }

    @Test fun eachPauseStartsWithAnotherLineAndTheHotPhonesCardIsStill() {
        val cards = TvCards(ApplicationProvider.getApplicationContext())
        val starts = List(3) { cards.get(TvCard.Paused, 640, 360)!!.motion!!.fromMs }
        assertEquals(3, starts.toSet().size)
        assertFalse(cards.get(TvCard.Private, 640, 360)!!.motion == null)
        assertNull(cards.get(TvCard.Heat, 640, 360)!!.motion)
        // Made once: a private app's card must show at once.
        assertTrue(cards.get(TvCard.Private, 640, 360)!!.still === cards.get(TvCard.Private, 640, 360)!!.still)
    }

    /** To look at: the pause with each of its light lines. */
    @Test fun pictures() {
        val s = scene(TvCard.Paused)
        for (i in TvCardArt.lines(TvCard.Paused).indices) saveBitmap("TV-carte-anim-${i + 1}", s.compose(i * TvCardArt.LINE_MS + 5_000))
    }
}
