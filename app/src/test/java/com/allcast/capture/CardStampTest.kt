package com.allcast.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The TV card's pictures as the encoder takes them (GlRelay): stamped where the codec keeps them (KEY_MAX_FPS_TO_ENCODER
 * drops a picture within a frame of the last one; the codec's repeats of the last picture come every 100 ms), drawn
 * again and again while it shows, and told apart from the screen's pictures (CardPictures).
 */
class CardStampTest {
    private val base = 123_456_789_000_000L
    private val ms = 1_000_000L

    @Test fun aCardRightAfterAScreenFrameWaitsForTheEncodersNextSlot() {
        val pacer = FramePacer(1_000_000_000L / 30)
        val screen = pacer.drawn(base)
        // The pause comes 5 ms after the screen's last frame: stamped then, the codec would drop the card.
        val card = pacer.drawn(pacer.keptTs(base + 5 * ms))
        assertTrue(card - screen >= pacer.intervalNs)
    }

    @Test fun aCardComesAfterTheRepeatsOfTheScreensLastPicture() {
        val pacer = FramePacer(1_000_000_000L / 30)
        val screen = pacer.drawn(base)
        // A still screen: the codec repeated its picture at +100 and +200 ms; the card at +230 ms (and one at +298 ms,
        // with the +300 ms repeat about to go) comes after them.
        val card = pacer.keptTs(screen + 230 * ms)
        assertTrue(card > screen + 200 * ms)
        assertTrue(FramePacer(1_000_000_000L / 30).also { it.drawn(base) }.keptTs(base + 298 * ms) > base + 300 * ms)
        // Never before the picture's own time, after the codec's ten repeats.
        assertEquals(base + 5_000 * ms, pacer.keptTs(base + 5_000 * ms))
    }

    @Test fun theCardDrawnAgainIsStampedOnTimeWithoutDrift() {
        for (fps in listOf(15, 30, 60)) {
            val pacer = FramePacer(1_000_000_000L / fps)
            pacer.drawn(base)
            var last = pacer.drawn(pacer.keptTs(base + 3 * ms))
            for (i in 1..400) {
                val now = base + 3 * ms + i * GlRelay.CARD_REPEAT_MS * ms
                val pts = pacer.drawn(pacer.keptTs(now))
                // Each one a frame or more after the one before (none dropped), and on time: no creeping ahead.
                assertTrue("fps $fps draw $i", pts - last >= pacer.intervalNs)
                assertEquals("fps $fps draw $i", now, pts)
                last = pts
            }
        }
    }

    @Test fun aNewPhotoDrawnOftenIsNeitherDroppedNorAheadOfItsTime() {
        val pacer = FramePacer(1_000_000_000L / 30)
        pacer.drawn(base)
        var last = pacer.drawn(pacer.keptTs(base + 3 * ms))
        for (i in 1..200) {
            val now = base + 40 * ms + i * GlRelay.CARD_MOVE_MS * ms
            val pts = pacer.drawn(pacer.keptTs(now))
            assertTrue("draw $i", pts - last >= pacer.intervalNs)
            if (i > 10) assertEquals("draw $i", now, pts)
            last = pts
        }
    }

    @Test fun theCardsTicksAreNeverDroppedNorBehindTheCodecsRepeats() {
        // Ticks every CARD_REPEAT_MS, from any phase against the screen's last picture; the codec repeats the last
        // picture every 100 ms until the next one: each tick is a frame or more after the picture before and after
        // every repeat of it already gone.
        for (fps in listOf(15, 30, 60)) for (phase in 0L until 100L step 7) {
            val pacer = FramePacer(1_000_000_000L / fps)
            var last = pacer.drawn(base)
            for (i in 0..40) {
                val now = base + (phase + 1) * ms + i * GlRelay.CARD_REPEAT_MS * ms
                val pts = pacer.drawn(pacer.keptTs(now))
                assertTrue("fps $fps phase $phase tick $i", pts - last >= pacer.intervalNs)
                val repeatsGone = minOf((now - last) / (VideoEncoder.REPEAT_AFTER_US * 1_000), VideoEncoder.MAX_REPEATS.toLong())
                assertTrue("fps $fps phase $phase tick $i", pts > last + repeatsGone * VideoEncoder.REPEAT_AFTER_US * 1_000)
                last = pts
            }
        }
    }

    @Test fun theScreenBackRightAfterTheCardIsNotDropped() {
        // The card drawn (a tick, or a key frame's redraw) 3 ms before the resume: the screen's picture is stamped a
        // frame or more after it, else the codec would drop it and keep repeating the card.
        for (fps in listOf(15, 30, 60)) {
            val pacer = FramePacer(1_000_000_000L / fps)
            pacer.drawn(base)
            val card = pacer.drawn(pacer.keptTs(base + 500 * ms))
            val screen = pacer.drawn(pacer.keptTs(base + 503 * ms))
            assertTrue("fps $fps", screen - card >= pacer.intervalNs)
        }
    }

    @Test fun aVideosFirstPictureRightAfterThePhotoIsNotDropped() {
        // Photos and videos: the video's own time is 5 ms after the photo's last tick. Kept as it is, the codec would
        // drop it (and the key frame asked with it would be the photo's): stamped as GlRelay.nextInput does.
        for (fps in listOf(15, 30, 60)) {
            val pacer = FramePacer(1_000_000_000L / fps)
            pacer.drawn(base)
            val photo = pacer.drawn(pacer.keptTs(base + 500 * ms))
            val first = pacer.drawn(pacer.keptTs(base + 505 * ms))
            assertTrue("fps $fps", first - photo >= pacer.intervalNs)
        }
    }

    @Test fun cardPicturesAreTheKeyFramesFromItsFirstDrawThatAreNotRepeatsOfThePictureBefore() {
        val pictures = CardPictures()
        // The screen's last picture at 0.90005 s, the card first drawn at 1 s.
        pictures.drawn(1_000_000_000, before = 900_050_000)
        assertTrue(pictures.contains(1_000_000))
        assertTrue(pictures.contains(1_100_000))
        assertTrue(pictures.contains(1_250_000))
        // An encoder whose stamps drift a little from the draws' still counts the card's pictures.
        assertTrue(pictures.contains(1_250_037))
        assertTrue(pictures.contains(5_000_000))
        // Before the card, and the codec's repeats of the screen's last picture stamped after the card's first draw.
        assertFalse(pictures.contains(999_000))
        assertFalse(pictures.contains(900_050 + 200_000))
        assertFalse(pictures.contains(900_050 + 300_100))
        // A repeat slot of the picture before that is the card's own draw, or its repeat, is the card.
        val onSlot = CardPictures().apply { drawn(1_100_000_000, before = 900_000_000) }
        assertTrue(onSlot.contains(1_100_000))
        assertTrue(onSlot.contains(1_200_000))
        pictures.clear()
        assertFalse(pictures.contains(1_250_000))
        assertNull(pictures.firstUs())
    }
}
