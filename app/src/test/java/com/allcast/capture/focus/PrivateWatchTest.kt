package com.allcast.capture.focus

import org.junit.Assert.assertEquals
import org.junit.Test

/** « Private apps »: when a private app is in sight, and how long the TV keeps its card after it left. */
class PrivateWatchTest {
    private val set = setOf("org.bank", "org.messages")

    @Test fun aPrivateAppInSightIsHiddenAtOnce() {
        val w = PrivateWatch("com.allcast")
        assertEquals(PrivateWatch.State(null, false), w.update(setOf("org.launcher"), set, 0))
        assertEquals(PrivateWatch.State("org.bank", true), w.update(setOf("org.launcher", "org.bank"), set, 100))
    }

    @Test fun leavingDropsTheNameAtOnceAndTheCardAfterHalfASecond() {
        val w = PrivateWatch("com.allcast")
        w.update(setOf("org.bank"), set, 0)
        assertEquals(PrivateWatch.State(null, true), w.update(setOf("org.launcher"), set, 1_000))
        assertEquals(PrivateWatch.State(null, true), w.update(setOf("org.launcher"), set, 1_499))
        assertEquals(PrivateWatch.State(null, false), w.update(setOf("org.launcher"), set, 1_500))
        assertEquals(PrivateWatch.State(null, false), w.update(setOf("org.launcher"), set, 1_600))
    }

    @Test fun backWithinTheGraceKeepsTheCardWithoutAGap() {
        val w = PrivateWatch("com.allcast")
        w.update(setOf("org.bank"), set, 0)
        assertEquals(PrivateWatch.State(null, true), w.update(emptySet(), set, 100))
        assertEquals(PrivateWatch.State("org.messages", true), w.update(setOf("org.messages"), set, 300))
        // The grace counts again from the second leave.
        assertEquals(PrivateWatch.State(null, true), w.update(emptySet(), set, 700))
        assertEquals(PrivateWatch.State(null, true), w.update(emptySet(), set, 1_100))
        assertEquals(PrivateWatch.State(null, false), w.update(emptySet(), set, 1_200))
    }

    @Test fun theOneInFrontIsNamedFirst() {
        val w = PrivateWatch("com.allcast")
        assertEquals("org.messages", w.update(setOf("org.bank", "org.messages"), set, 0, front = "org.messages").inFront)
        assertEquals("org.bank", w.update(setOf("org.bank", "org.messages"), set, 10, front = "org.launcher").inFront)
    }

    @Test fun allcastIsNeverPrivate() {
        val w = PrivateWatch("com.allcast")
        assertEquals(PrivateWatch.State(null, false), w.update(setOf("com.allcast"), setOf("com.allcast"), 0))
    }

    @Test fun theSetChangesLive() {
        val w = PrivateWatch("com.allcast")
        assertEquals(PrivateWatch.State("org.bank", true), w.update(setOf("org.bank"), set, 0))
        // Taken out of the list while in sight: like leaving it.
        assertEquals(PrivateWatch.State(null, true), w.update(setOf("org.bank"), setOf("org.messages"), 100))
        assertEquals(PrivateWatch.State(null, false), w.update(setOf("org.bank"), setOf("org.messages"), 600))
        // Put in while in sight: hidden at once.
        assertEquals(PrivateWatch.State("org.bank", true), w.update(setOf("org.bank"), set, 700))
    }

    @Test fun anEmptySetHidesNothing() {
        val w = PrivateWatch("com.allcast")
        assertEquals(PrivateWatch.State(null, false), w.update(setOf("org.bank", "org.messages"), emptySet(), 0))
    }

    @Test fun resetForgetsTheGrace() {
        val w = PrivateWatch("com.allcast")
        w.update(setOf("org.bank"), set, 0)
        w.reset()
        assertEquals(PrivateWatch.State(null, false), w.update(emptySet(), set, 100))
    }

    /** A failed read of the usage events (access still granted) keeps the card: the guard fails closed. */
    @Test fun anUnreadableTickKeepsTheLastState() {
        val w = PrivateWatch("com.allcast")
        assertEquals(PrivateWatch.State(null, false), w.unread())
        w.update(setOf("org.bank"), set, 0)
        assertEquals(PrivateWatch.State("org.bank", true), w.unread())
        assertEquals(PrivateWatch.State("org.bank", true), w.unread())
        // The next successful read decides.
        assertEquals(PrivateWatch.State(null, true), w.update(setOf("org.launcher"), set, 1_000))
        assertEquals(PrivateWatch.State(null, false), w.update(setOf("org.launcher"), set, 2_000))
        assertEquals(PrivateWatch.State(null, false), w.unread())
        w.update(setOf("org.bank"), set, 3_000)
        w.reset()
        assertEquals(PrivateWatch.State(null, false), w.unread())
    }
}
