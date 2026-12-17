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

    /** HEVC for every bit-42 (ScreenMultiCodec) receiver with the phone's HEVC encoder, whatever its display's size. */
    @Test fun hevcWheneverTheReceiverAdvertisesIt() {
        val uhd = ScreenDisplay.of(info(3840, 2160, 60))
        val hd = ScreenDisplay.of(info(1920, 1080, 60))
        val sd = ScreenDisplay(1280, 720, 30, null)
        val bit42 = 1L shl 42
        val enc = VideoMode(3840, 2160, 60)
        val hdEnc = VideoMode(1920, 1080, 60)
        assertTrue(AirPlayVideoLimits.hevc(uhd, bit42, enc, "enc", null).first)
        assertTrue(AirPlayVideoLimits.hevc(uhd, bit42, enc, "enc", null).second.startsWith("features bit 42 (ScreenMultiCodec): yes; HEVC, display 2160 lines"))
        // A 1080p display, or none given: HEVC too, with an encoder that reaches 1080 lines.
        assertTrue(AirPlayVideoLimits.hevc(hd, bit42, hdEnc, "enc", null).first)
        assertEquals("features bit 42 (ScreenMultiCodec): yes; HEVC, display 1080 lines; enc", AirPlayVideoLimits.hevc(hd, bit42, hdEnc, "enc", null).second)
        assertTrue(AirPlayVideoLimits.hevc(null, bit42, hdEnc, "enc", null).first)
        assertTrue(AirPlayVideoLimits.hevc(sd, bit42, VideoMode(1280, 720, 60), "enc", null).first)
        // No bit 42: H.264.
        assertEquals("features bit 42 (ScreenMultiCodec): no; H.264 (the receiver does not advertise HEVC)", AirPlayVideoLimits.hevc(uhd, 0L, enc, "enc", null).second)
        assertTrue(!AirPlayVideoLimits.hevc(hd, 0L, enc, "enc", null).first)
        // No HEVC encoder, or one that reaches fewer lines than H.264 would send: H.264.
        assertEquals("features bit 42 (ScreenMultiCodec): yes; H.264 (no HEVC hardware encoder)", AirPlayVideoLimits.hevc(uhd, bit42, null, "no HEVC hardware encoder", null).second)
        assertTrue(!AirPlayVideoLimits.hevc(hd, bit42, VideoMode(1280, 720, 60), "enc", null).first)
        assertTrue(AirPlayVideoLimits.hevc(sd, bit42, VideoMode(1280, 720, 60), "enc", null).first)
        // « Résolution maximale » 720p: H.264 would send 720 lines too, so a 720-line HEVC ceiling is enough.
        val hd720 = VideoMode(1280, 720, 30)
        assertTrue(AirPlayVideoLimits.hevc(hd, bit42, hd720, "enc", null, h264Ceiling = hd720).first)
        assertTrue(AirPlayVideoLimits.hevc(uhd, bit42, hd720, "enc", null, h264Ceiling = hd720).first)
        assertTrue(!AirPlayVideoLimits.hevc(hd, bit42, hd720, "enc", null, h264Ceiling = hdEnc).first)
        // HEVC failed with this receiver earlier in this run: H.264.
        assertTrue(!AirPlayVideoLimits.hevc(uhd, bit42, enc, "enc", "closed").first)
        // Turned off (HevcMemory.ENABLE false): H.264, and the journal says HEVC would have been sent.
        val off = AirPlayVideoLimits.hevc(uhd, bit42, enc, "enc", null, enabled = false)
        assertTrue(!off.first)
        assertEquals("features bit 42 (ScreenMultiCodec): yes; H.264 (HEVC turned off in Allcast, HevcMemory.ENABLE; it would be sent: enc)", off.second)
        // HEVC: up to the display, 2160 lines at most; H.264 stays at 1080.
        assertEquals(VideoMode(3840, 2160, 60), AirPlayVideoLimits.of(uhd, bit42, hevc = true).mode)
        assertEquals(VideoMode(1920, 1080, 60), AirPlayVideoLimits.of(hd, bit42, hevc = true).mode)
        assertEquals(VideoMode(1920, 1080, 60), AirPlayVideoLimits.of(uhd, bit42).mode)
        assertEquals(VideoMode(3840, 2160, 60), AirPlayVideoLimits.of(ScreenDisplay.of(info(7680, 4320, 60)), bit42, hevc = true).mode)
    }

    @Test fun hevcCodecPacketHeader() {
        val h = MirrorFraming.codecHeader(200, 5L, 3840, 2160, com.allcast.model.VideoCodec.Hevc)
        assertEquals(1, h[4].toInt()); assertEquals(0x1E, h[6].toInt()); assertEquals(1, h[7].toInt())
        assertEquals(0x16, MirrorFraming.codecHeader(200, 5L, 1920, 1080)[6].toInt())
        assertEquals(3840f, java.lang.Float.intBitsToFloat(MirrorFraming.int(h, 16)))
    }
}
