package com.allcast.capture

import com.allcast.cast.Canvas
import com.allcast.cast.StreamRequest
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
}
