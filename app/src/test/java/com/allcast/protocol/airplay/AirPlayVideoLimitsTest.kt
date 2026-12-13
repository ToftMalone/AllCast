package com.allcast.protocol.airplay

import com.allcast.cast.VideoMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayVideoLimitsTest {
    /** `displays[0]` as UxPlay writes it (`lib/raop_handlers.h`): refreshRate a period, maxFPS its `-fps`. */
    private fun info(w: Int, h: Int, maxFps: Int?, refresh: Double? = 1.0 / 60) = mapOf(
        "displays" to listOf(
            buildMap<String, Any?> {
                put("width", w.toLong()); put("height", h.toLong()); put("widthPixels", w.toLong()); put("heightPixels", h.toLong())
                maxFps?.let { put("maxFPS", it.toLong()) }
                refresh?.let { put("refreshRate", it) }
                put("rotation", false); put("overscanned", false)
            },
        ),
    )

    @Test fun readsTheDisplay() {
        assertEquals(ScreenDisplay(3840, 2160, 60, 60.0), ScreenDisplay.of(info(3840, 2160, 60)))
        // A refresh rate given as a rate, not a period.
        assertEquals(50.0, ScreenDisplay.of(info(1920, 1080, 30, 50.0))!!.refreshHz!!, 0.001)
        assertNull(ScreenDisplay.of(mapOf("initialVolume" to -20.0)))
        assertNull(ScreenDisplay.of(null))
    }

    @Test fun uxPlayDefaultsAre1080p30() {
        assertEquals(VideoMode(1920, 1080, 30), AirPlayVideoLimits.of(ScreenDisplay.of(info(1920, 1080, 30)), 0).mode)
    }

    @Test fun sixtyWhenTheReceiverSaysSo() {
        assertEquals(VideoMode(1920, 1080, 60), AirPlayVideoLimits.of(ScreenDisplay.of(info(1920, 1080, 60)), 0).mode)
        // Never above the screen's refresh rate, never above 60.
        assertEquals(50, AirPlayVideoLimits.of(ScreenDisplay(1920, 1080, 60, 50.0), 0).mode.fps)
        assertEquals(60, AirPlayVideoLimits.of(ScreenDisplay(1920, 1080, 120, 120.0), 0).mode.fps)
    }

    @Test fun fourKReceiverGets1080BecauseTheLiveScreenIsH264() {
        val r = AirPlayVideoLimits.of(ScreenDisplay.of(info(3840, 2160, 60)), 1L shl 42)
        assertEquals(VideoMode(1920, 1080, 60), r.mode)
        assertTrue(r.why, r.why.contains("display 3840×2160 maxFPS 60") && r.why.contains("more only as HEVC, bit 42"))
    }

    @Test fun smallerDisplaysBound() {
        assertEquals(VideoMode(1280, 720, 30), AirPlayVideoLimits.of(ScreenDisplay(1280, 720, 30, null), 0).mode)
    }

    @Test fun nothingAdvertisedIs1080p30() {
        val r = AirPlayVideoLimits.of(null, 0)
        assertEquals(VideoMode(1920, 1080, 30), r.mode)
        assertEquals("no display advertised", r.why)
    }
}
