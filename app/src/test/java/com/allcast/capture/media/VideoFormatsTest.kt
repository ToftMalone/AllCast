package com.allcast.capture.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A video's displayed size, and the decoders tried for it. */
class VideoFormatsTest {
    @Test fun displayedSizes() {
        assertEquals(1920 to 1080, displayedSize(1920, 1080))
        assertEquals(1080 to 1920, displayedSize(1920, 1080, rotation = 90))
        assertEquals(1920 to 1080, displayedSize(1920, 1080, rotation = 180))
        assertEquals(1080 to 1920, displayedSize(1920, 1080, rotation = 270))
        assertEquals(1080 to 1920, displayedSize(1920, 1080, rotation = -90))
        // 1088 lines coded, 1080 shown.
        assertEquals(1920 to 1080, displayedSize(1920, 1088, crop = listOf(0, 0, 1919, 1079)))
        assertEquals("a crop that makes no sense", 1920 to 1088, displayedSize(1920, 1088, crop = listOf(0, 0, -1, -1)))
        // A DVD's pixels are not square.
        assertEquals(1024 to 576, displayedSize(720, 576, sarWidth = 64, sarHeight = 45))
        assertEquals(576 to 1024, displayedSize(720, 576, rotation = 90, sarWidth = 64, sarHeight = 45))
        assertEquals(720 to 576, displayedSize(720, 576, sarWidth = 0, sarHeight = 0))
    }

    @Test fun decodersThatFitFirstThenTheHardware() {
        val fits = mapOf("hw too small" to Fit.TooMuch, "sw" to Fit.Yes, "other" to Fit.No, "hw" to Fit.Yes)
        assertEquals(listOf("hw", "sw", "hw too small"), decoderOrder(fits.keys.toList(), { it.startsWith("hw") }, fits::getValue))
    }

    @Test fun eachDecoderHasItsTurn() {
        val t = DecoderTurns(2)
        assertEquals(0, t.next(false))
        assertEquals("it had worked: once more", 0, t.next(true))
        assertEquals(1, t.next(true))
        assertEquals(1, t.next(true))
        assertNull(t.next(true))
        assertNull(DecoderTurns(1).also { it.next(false) }.next(false))
    }
}
