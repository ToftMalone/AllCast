package com.allcast.capture.media

import com.allcast.cast.LinkHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the photos leave their larger frame, and when they may have it again: never back and forth. */
class PhotoFramingTest {
    private var now = 100_000L
    private val framing = PhotoFraming { now }

    @Test fun aWeakLinkTakesItBackUntilItCarriesEverythingAgain() {
        framing.runs(2160)
        // One bad moment, or two: congestion control's own answer is enough.
        assertFalse(framing.share(0.8))
        assertFalse(framing.share(0.64))
        assertTrue(framing.share(0.51))
        framing.runs(0)
        assertFalse(framing.allowed)
        // The share climbs back: nothing before it is whole.
        for (s in listOf(0.56, 0.62, 0.75, 0.9)) {
            assertFalse(framing.share(s))
            assertFalse("$s", framing.allowed)
        }
        assertFalse(framing.share(1.0))
        assertTrue(framing.allowed)
    }

    @Test fun theSecondTimeIsTheLast() {
        framing.runs(2160)
        assertTrue(framing.share(0.5))
        framing.runs(0)
        framing.share(1.0)
        framing.runs(2160)
        assertTrue(framing.share(0.5))
        framing.runs(0)
        framing.share(1.0)
        assertFalse(framing.allowed)
        assertTrue(framing.over)
    }

    @Test fun aWeakLinkCountsOnlyAgainstALargerFrame() {
        repeat(5) { framing.share(0.3); framing.share(1.0) }
        repeat(5) { framing.heat(1); framing.heat(0) }
        assertTrue(framing.allowed)
    }

    @Test fun aPhoneThatHeatsTwiceWithItGoesWithout() {
        framing.runs(2160)
        framing.heat(1)
        framing.runs(0)
        // Hotter still: the same time.
        framing.heat(2)
        framing.heat(0)
        assertTrue(framing.allowed)
        framing.runs(2160)
        framing.heat(1)
        assertTrue(framing.over)
    }

    @Test fun anEncoderThatRefusedIsNotAskedAgain() {
        framing.refused()
        assertFalse(framing.allowed)
        framing.share(1.0)
        framing.heat(0)
        framing.opened()
        assertFalse(framing.allowed)
    }

    @Test fun aTvLostSoonAfterItGetsTheQualitysFrame() {
        framing.opened()
        framing.runs(2160)
        now += 20_000
        assertTrue(framing.opened())
        assertFalse(framing.allowed)
    }

    @Test fun aTvLostLongAfterItKeepsIt() {
        framing.opened()
        framing.runs(2160)
        now += 120_000
        assertFalse(framing.opened())
        assertTrue(framing.allowed)
        // Nor is a cast without it to blame.
        framing.runs(0)
        assertFalse(framing.opened())
        assertTrue(framing.allowed)
    }

    @Test fun aTvThatKeepsAskingForKeyFramesGetsTheQualitysFrame() {
        fun second(requests: Long): Boolean { now += 1_000; return framing.health(LinkHealth(pictureLossRequests = requests)) }
        second(4)
        framing.runs(2160)
        // The one for the new size is expected.
        assertFalse(second(5))
        assertFalse(second(5))
        assertFalse(second(6))
        assertTrue(second(8))
        framing.runs(0)
        assertTrue(framing.over)
    }

    @Test fun aKeyFrameAskedForNowAndThenIsNoTrouble() {
        fun second(requests: Long): Boolean { now += 1_000; return framing.health(LinkHealth(pictureLossRequests = requests)) }
        second(0)
        framing.runs(2160)
        assertFalse(second(1))
        now += 10_000
        for (n in 2L..9L) assertFalse(second(n))
        assertTrue(framing.allowed)
        assertEquals(2160, framing.lines)
        // A stream started anew, well after it, counts from zero.
        now += 60_000
        framing.opened()
        assertFalse(second(1))
        assertTrue(framing.allowed)
    }

    /** AirPlay has no congestion control to say the link is weak: pictures dropped again and again do, whenever it is. */
    @Test fun aLinkThatFallsBehindLaterTakesTheFrameBack() {
        fun second(resets: Long): Boolean { now += 1_000; return framing.health(LinkHealth(busResets = resets.toInt())) }
        second(0)
        framing.runs(2160)
        repeat(30) { assertFalse(second(0)) }
        assertFalse(second(1))
        // One now and then is nothing.
        repeat(12) { assertFalse(second(1)) }
        assertFalse(second(2))
        assertFalse(second(3))
        assertTrue(second(4))
        assertTrue(framing.over)
    }
}
