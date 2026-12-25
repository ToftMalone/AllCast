package com.allcast.capture.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StillSizesTest {
    @Test fun thePhotosKeyFrameThenWhatRefinesIt() {
        val s = StillSizes(10_000_000)
        s.add(9_990_000, true, 999_000) // the picture before
        s.add(10_010_000, false, 999_000)
        assertNull(s.words())
        s.add(10_020_000, true, 142_000)
        s.add(10_060_000, false, 400_000)
        s.add(11_000_000, false, 210_000)
        s.add(11_500_000, false, 90_000)
        s.add(12_500_000, false, 999_000)
        assertEquals("key frame 142 kB, then 610 kB in 1 s, 90 kB in the next", s.words())
        s.add(12_600_000, true, 1)
        assertEquals("key frame 142 kB, then 610 kB in 1 s, 90 kB in the next, 1 more key frame", s.words())
    }
}
