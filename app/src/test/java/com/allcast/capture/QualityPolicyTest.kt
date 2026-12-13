package com.allcast.capture

import com.allcast.cast.Canvas
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.data.Quality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityPolicyTest {
    @Test fun landscapeCanvasPillarBoxesAPortraitPhone() {
        val c = QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Auto, 1080)
        assertEquals(1920, c.width)
        assertEquals(1080, c.height)
        assertEquals(30, c.fps)
        // 1080 × 2400 fitted in 1080 lines: 486 wide, centred.
        assertEquals(ContentRect(717, 0, 486, 1080), c.content)
        assertTrue(c.bitrate in 1_000_000..20_000_000)
    }

    @Test fun smoothIs720At60() {
        val c = QualityPolicy.config(2400, 1080, StreamRequest(), Quality.Smooth, 2160)
        assertEquals(1280 to 720, c.width to c.height)
        assertEquals(60, c.fps)
        // A 20:9 landscape phone in 16:9: letterboxed.
        assertEquals(1280, c.content.width)
        assertTrue(c.content.height < 720 && c.content.y > 0)
    }

    @Test fun highFollowsTheSettingAndTheReceiver() {
        assertEquals(2160, QualityPolicy.config(1080, 2400, StreamRequest(maxWidth = 3840, maxHeight = 2160), Quality.High, 2160).height)
        assertEquals(1080, QualityPolicy.config(1080, 2400, StreamRequest(), Quality.High, 2160).height)
        assertEquals(720, QualityPolicy.config(1080, 2400, StreamRequest(), Quality.High, 720).height)
        assertEquals(24, QualityPolicy.config(1080, 2400, StreamRequest(maxFps = 24), Quality.Smooth, 1080).fps)
        assertEquals(2_000_000, QualityPolicy.config(1080, 2400, StreamRequest(maxBitrate = 2_000_000), Quality.High, 1080).bitrate)
    }

    @Test fun nativeCanvasKeepsThePhoneAspect() {
        // The receiver's 1920 limit on the long side: 0.8 of the screen.
        val c = QualityPolicy.config(1080, 2400, StreamRequest(canvas = Canvas.Native), Quality.Auto, 1080)
        assertEquals(864, c.width)
        assertEquals(1920, c.height)
        assertEquals(ContentRect(0, 0, 864, 1920), c.content)
        val big = QualityPolicy.config(1080, 2400, StreamRequest(canvas = Canvas.Native, maxWidth = 4096, maxHeight = 4096), Quality.Auto, 1080)
        assertEquals(1088 to 2400, big.width to big.height) // 1080 aligned to 16
        val small = QualityPolicy.config(1440, 3200, StreamRequest(canvas = Canvas.Native, maxWidth = 1920, maxHeight = 1080), Quality.Auto, 1080)
        assertTrue(small.width <= 1088 && small.height <= 1920)
        assertEquals(0, small.width % 16)
        assertEquals(0, small.height % 8)
    }

    @Test fun scaledStaysAligned() {
        val c = QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Auto, 1080).scaled(0.75, 1080, 2400)
        assertEquals(1440, c.width)
        assertEquals(808, c.height)
        assertEquals(0, c.width % 16)
    }

    // The phone side: the encoder's limits, the screen's lines.

    /** An encoder that takes up to [maxW] × [maxH] at [maxFpsAt] (size → rate), as MediaCodecInfo would say. */
    private fun caps(maxLines: Int, fpsAt: (Int) -> Int) = EncoderCaps { w, h, fps -> minOf(w, h) <= maxLines && fps <= fpsAt(minOf(w, h)) }

    @Test fun fourKWhenTheReceiverTheSettingTheEncoderAndTheScreenAllowIt() {
        val uhd = StreamRequest(maxWidth = 3840, maxHeight = 2160)
        val all = caps(2160) { 60 }
        assertEquals(3840 to 2160, QualityPolicy.config(1440, 3200, uhd, Quality.High, 2160, all).let { it.width to it.height })
        // An encoder that stops at 1440 lines: 1440, the next step.
        val qhd = caps(1440) { 60 }
        assertEquals(2560 to 1440, QualityPolicy.config(1440, 3200, uhd, Quality.High, 2160, qhd).let { it.width to it.height })
        // An encoder with no more than 1080p: 1080.
        assertEquals(1080, QualityPolicy.config(1440, 3200, uhd, Quality.High, 2160, caps(1080) { 60 }).height)
        // A 720 × 1600 screen: never more lines than its long side (1600), no upscale.
        assertEquals(1600, QualityPolicy.config(720, 1600, uhd, Quality.High, 2160, all).height)
        // Up to 1080, as before: a small screen still gets 1080 lines.
        assertEquals(1080, QualityPolicy.config(720, 1600, StreamRequest(), Quality.Auto, 1080, all).height)
    }

    @Test fun smoothKeepsSixtyAndLosesLinesHighKeepsLinesAndLosesRate() {
        val sixty = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60)
        // 60 fps only up to 540 lines.
        val small60 = caps(2160) { lines -> if (lines <= 544) 60 else 30 }
        val smooth = QualityPolicy.config(1080, 2400, sixty, Quality.Smooth, 1080, small60)
        assertEquals(60, smooth.fps)
        assertEquals(544, smooth.height)
        // No 60 at all: Smooth falls back to 30 at 720.
        val smooth30 = QualityPolicy.config(1080, 2400, sixty, Quality.Smooth, 1080, caps(2160) { 30 })
        assertEquals(30, smooth30.fps)
        assertEquals(720, smooth30.height)
        // The receiver's 30: Smooth sends 30.
        assertEquals(30, QualityPolicy.config(1080, 2400, StreamRequest(maxFps = 30), Quality.Smooth, 1080).fps)
    }

    @Test fun ceilingIsWhatAnUnlimitedReceiverWouldGet() {
        val all = caps(2160) { 60 }
        assertEquals(VideoMode(3840, 2160, 60), QualityPolicy.ceiling(1440, 3200, 2160, all))
        assertEquals(VideoMode(1920, 1080, 60), QualityPolicy.ceiling(1440, 3200, 1080, all))
        assertEquals(VideoMode(1280, 720, 60), QualityPolicy.ceiling(1440, 3200, 720, all))
        // 60 fps nowhere: the ceiling says 30.
        assertEquals(VideoMode(3840, 2160, 30), QualityPolicy.ceiling(1440, 3200, 2160, caps(2160) { 30 }))
        // An encoder without 4K: 1440 at most.
        assertEquals(1440, QualityPolicy.ceiling(1440, 3200, 2160, caps(1440) { 60 }).height)
    }

    @Test fun fourKIsOfferedOnlyWhenItCanHappen() {
        assertTrue(QualityPolicy.canMake4k(1080, 2400, caps(2160) { 30 }))
        assertTrue(QualityPolicy.canMake4k(1440, 3200, caps(2160) { 30 }))
        // The encoder stops at 1080 or 1440 lines.
        assertEquals(false, QualityPolicy.canMake4k(1440, 3200, caps(1080) { 60 }))
        assertEquals(false, QualityPolicy.canMake4k(1440, 3200, caps(1440) { 60 }))
        // A 720 × 1600 screen: 4K would be an upscale.
        assertEquals(false, QualityPolicy.canMake4k(720, 1600, caps(2160) { 60 }))
    }

    @Test fun heatTakesFramesFirstThenLines() {
        val base = QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Smooth, 1080)
        val one = QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Smooth, 1080, heat = 1)
        val two = QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Smooth, 1080, heat = 2)
        assertEquals(60, base.fps)
        assertEquals(false, base.capFps)
        assertEquals(30, one.fps)
        assertEquals(true, one.capFps)
        assertEquals(base.height, one.height)
        assertTrue(one.bitrate < base.bitrate)
        assertEquals(30, two.fps)
        assertEquals(480, two.height)
        assertTrue(two.bitrate < one.bitrate)
        // Never below 15 fps.
        assertEquals(15, QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Auto, 1080, heat = 1).fps)
        assertEquals(15, QualityPolicy.config(1080, 2400, StreamRequest(maxFps = 20), Quality.Auto, 1080, heat = 2).fps)
        assertEquals(720, QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Auto, 1080, heat = 2).height)
    }

    @Test fun heatLowersWhatWasNegotiatedNotTheSetting() {
        // 4K negotiated (receiver, setting, encoder, screen): heat 2 takes a third of its 2160 lines.
        val uhd = StreamRequest(maxWidth = 3840, maxHeight = 2160)
        val all = caps(2160) { 60 }
        val hot = QualityPolicy.config(1440, 3200, uhd, Quality.High, 2160, all, heat = 2)
        assertEquals(2560 to 1440, hot.width to hot.height)
        assertEquals(15, hot.fps)
        // A receiver capped at 720 lines (protocol limits): the heat cuts from its 720, not from the setting's 1080.
        val small = StreamRequest(maxWidth = 1280, maxHeight = 720)
        assertEquals(480, QualityPolicy.config(1080, 2400, small, Quality.Auto, 1080, heat = 2).height)
        // An encoder that falls back to 30 fps for « Fluide »: the heat halves that 30, down to 15.
        val smooth30 = QualityPolicy.config(1080, 2400, StreamRequest(maxFps = 60), Quality.Smooth, 1080, caps(2160) { 30 }, heat = 1)
        assertEquals(15, smooth30.fps)
    }
}
