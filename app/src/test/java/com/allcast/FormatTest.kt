package com.allcast

import com.allcast.util.clock
import com.allcast.util.fmt
import com.allcast.util.mediaTime
import org.junit.Assert.assertEquals
import org.junit.Test

/** The tests run in French (build.gradle.kts). */
class FormatTest {
    @Test fun numbers() {
        assertEquals("8,4", fmt(8.4, 1))
        assertEquals("1 080", fmt(1080))
        assertEquals("−3", fmt(-3))
        assertEquals("0", fmt(-0.2))
    }

    @Test fun durations() {
        assertEquals("12:47", clock(767_000))
        assertEquals("1:02:03", clock(3_723_000))
    }

    @Test fun positionsInAVideo() {
        assertEquals("2:14", mediaTime(134_000))
        assertEquals("8:31", mediaTime(511_000))
        assertEquals("1:02:03", mediaTime(3_723_000))
        assertEquals("0:00", mediaTime(-5))
    }
}
