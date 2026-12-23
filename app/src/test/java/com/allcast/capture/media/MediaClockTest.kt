package com.allcast.capture.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The one clock of a video's pictures and sound. */
class MediaClockTest {
    private val clock = MediaClock()

    @Test fun runsStopsAndGoesOn() {
        assertNull(clock.mediaAt(0))
        assertNull(clock.dueNs(0))
        clock.start(2_000_000, 1_000_000_000)
        assertEquals(2_500_000L, clock.mediaAt(1_500_000_000))
        assertEquals(1_500_000_000L, clock.dueNs(2_500_000))
        assertEquals(2_500_000L, clock.stop(1_500_000_000))
        assertNull(clock.mediaAt(1_600_000_000))
        assertEquals("it stands", 2_500_000L, clock.position(9_000_000_000))
        clock.start(clock.position(9_000_000_000), 9_020_000_000)
        assertEquals(2_500_000L, clock.mediaAt(9_020_000_000))
        clock.set(7)
        assertEquals(7L, clock.position(0))
        assertNull(clock.dueNs(7))
    }

    @Test fun theSamePlaceBothWays() {
        clock.start(123_456, 987_654_321)
        for (us in listOf(0L, 123_456L, 1_000_001L, 7_200_000_000L)) assertEquals(us, clock.mediaAt(clock.dueNs(us)!!))
    }

    @Test fun beforeItsStart() {
        // The block of sound that holds the start: silence up to it, then the first samples.
        clock.start(5_000_000, 1_000_000_000)
        assertEquals(4_990_000L, clock.mediaAt(990_000_000))
        // The position shown never goes back.
        assertEquals(5_000_000L, clock.position(990_000_000))
        assertEquals(5_000_000L, clock.stop(990_000_000))
    }
}
