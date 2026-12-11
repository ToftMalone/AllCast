package com.allcast.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session page's preview is made at most once per interval, whatever the readback's rate (4 a second). */
class PreviewThrottleTest {
    @Test fun atMostOncePerInterval() {
        val t = PreviewThrottle(1_000)
        assertTrue(t.due(0))
        assertFalse(t.due(250))
        assertFalse(t.due(999))
        assertTrue(t.due(1_000))
        // The readback every 250 ms for 10 s: 10 previews, not 40.
        val made = (1..40).count { t.due(1_000L + it * 250L) }
        assertEquals(10, made)
    }

    @Test fun theFirstReadbackMakesOneWhateverTheClock() {
        assertTrue(PreviewThrottle(1_000).due(Long.MIN_VALUE + 1))
        assertTrue(PreviewThrottle(500).due(12_345))
    }
}
