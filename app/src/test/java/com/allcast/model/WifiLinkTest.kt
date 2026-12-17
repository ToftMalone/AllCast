package com.allcast.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's Wi-Fi link: All Radio Tools' bands, words and weak threshold, the tip, the standards. */
class WifiLinkTest {
    @Test fun bands() {
        assertEquals(WifiBand.B24, bandOf(2412))
        assertEquals(WifiBand.B24, bandOf(2484))
        assertEquals(WifiBand.B5, bandOf(5180))
        assertEquals(WifiBand.B5, bandOf(5825))
        assertEquals(WifiBand.B6, bandOf(5955))
        assertEquals(WifiBand.B6, bandOf(7115))
        assertNull(bandOf(900))
    }

    @Test fun words() {
        assertEquals(SignalWord.Excellent, signalWord(-54))
        assertEquals(SignalWord.Good, signalWord(-55))
        assertEquals(SignalWord.Good, signalWord(-66))
        assertEquals(SignalWord.Fair, signalWord(-67))
        assertEquals(SignalWord.Fair, signalWord(-74))
        assertEquals(SignalWord.Weak, signalWord(-75))
    }

    @Test fun tipFromMinus67() {
        assertEquals(WifiTip.CloserOr5GHz, WifiLink(-67, 2437, null, null).tip)
        assertEquals(WifiTip.Closer, WifiLink(-67, 5500, null, null).tip)
        assertTrue(WifiLink(-67, 5500, null, null).weak)
        assertNull(WifiLink(-66, 2437, null, null).tip)
        assertFalse(WifiLink(-66, 2437, null, null).weak)
    }

    @Test fun standards() {
        assertEquals(WifiStandard.AX6E, WifiLink(-50, 5955, null, 6).standardName)
        assertEquals(WifiStandard.AX, WifiLink(-50, 5500, null, 6).standardName)
        assertEquals(WifiStandard.N, standardOf(4, WifiBand.B24))
        assertEquals(WifiStandard.AC, standardOf(5, WifiBand.B5))
        assertEquals(WifiStandard.BE, standardOf(8, WifiBand.B6))
        assertEquals(WifiStandard.Legacy, standardOf(1, WifiBand.B24))
        assertEquals(WifiStandard.AD, standardOf(7, null))
        assertNull(standardOf(0, WifiBand.B5))
        assertNull(standardOf(42, WifiBand.B5))
        assertNull(standardOf(null, WifiBand.B5))
    }

    @Test fun readings() {
        assertEquals(433, WifiLink.linkSpeedOf(-1, 433))
        assertEquals(866, WifiLink.linkSpeedOf(866, 433))
        assertNull(WifiLink.linkSpeedOf(-1, -1))
        assertFalse(WifiLink.valid(-127, 2437))
        assertFalse(WifiLink.valid(-60, -1))
        assertTrue(WifiLink.valid(-60, 2437))
    }

    @Test fun weakTipHoldsUntilMinus64() {
        // Shows at −67, not at −66 from a strong link.
        assertTrue(WifiLink(-67, 5500, null, null).weakAfter(false))
        assertFalse(WifiLink(-66, 5500, null, null).weakAfter(false))
        // Once shown, it stays between −66 and −65, and goes at −64.
        assertTrue(WifiLink(-66, 5500, null, null).weakAfter(true))
        assertTrue(WifiLink(-65, 5500, null, null).weakAfter(true))
        assertFalse(WifiLink(-64, 5500, null, null).weakAfter(true))
    }
}
