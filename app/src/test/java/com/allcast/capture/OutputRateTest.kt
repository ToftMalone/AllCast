package com.allcast.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OutputRateTest {
    @Test fun ratesOverTheLastTwoSeconds() {
        val r = OutputRate()
        assertNull(r.rate(0))
        // 30 frames a second of 10 000 bytes for 3 s: the window keeps the last 2 s.
        for (i in 0..90) r.add(i * 100L / 3, 10_000)
        val now = 90 * 100L / 3
        val rate = r.rate(now)!!
        assertEquals(30, rate.fps)
        assertEquals(30 * 10_000 * 8, rate.bitsPerSecond)
    }

    @Test fun nothingEncodedReadsZeroOnceTheWindowIsEmpty() {
        val r = OutputRate()
        for (i in 0..20) r.add(i * 50L, 1_000)
        assertEquals(20, r.rate(1_000)!!.fps)
        // Suspended: no frame for more than the window.
        assertEquals(Rate(0, 0), r.rate(3_100))
        // Too little after it: the last figures stay.
        r.add(3_200, 1_000)
        assertEquals(Rate(0, 0), r.rate(3_200))
    }

    @Test fun aFullRingDropsItsOldest() {
        val r = OutputRate(windowMs = 10_000, capacity = 8)
        // 10 frames a second for 10 s: the ring holds the last 8, 700 ms from the first to the last.
        for (i in 0 until 100) r.add(i * 100L, 500)
        val rate = r.rate(9_900)!!
        assertEquals(10, rate.fps)
        assertEquals(10 * 500 * 8, rate.bitsPerSecond)
    }

    @Test fun halfASecondIsNeededForAFirstFigure() {
        val r = OutputRate()
        r.add(0, 1_000)
        r.add(100, 1_000)
        assertNull(r.rate(100))
    }
}
