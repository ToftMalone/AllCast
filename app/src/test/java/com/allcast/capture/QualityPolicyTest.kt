package com.allcast.capture

import android.media.MediaCodecInfo.CodecProfileLevel
import com.allcast.cast.Canvas
import com.allcast.cast.PhotoLimits
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.data.Quality
import com.allcast.model.QualityReach
import com.allcast.model.ReachLimit
import com.allcast.model.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        // « Max » is in it only when it is the quality at the start: the encoder's and the screen's most, whatever
        // « Résolution maximale » says; no other quality offers 4K60 at 20 Mbit/s to a receiver.
        assertEquals(VideoMode(3840, 2160, 60), QualityPolicy.ceiling(1440, 3200, 720, all, withMax = true))
        assertEquals(VideoMode(3840, 2160, 60), QualityPolicy.ceiling(1440, 3200, 1080, all, withMax = true))
        // 60 fps nowhere: the ceiling says 30.
        assertEquals(VideoMode(3840, 2160, 30), QualityPolicy.ceiling(1440, 3200, 2160, caps(2160) { 30 }))
        // An encoder without 4K: 1440 at most.
        assertEquals(1440, QualityPolicy.ceiling(1440, 3200, 2160, caps(1440) { 60 }).height)
        // The encoder's limits unknown: 1080p60, as before.
        assertEquals(VideoMode(1920, 1080, 60), QualityPolicy.ceiling(1440, 3200, 1080))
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

    // « Max »: the most lines and frames per second the encoder, the screen and the receiver allow together.

    private val uhd60 = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60)

    private fun EncoderConfig.mode() = VideoMode(width, height, fps)

    @Test fun maxIs2160At60WhenEverythingAllows() {
        val c = QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 1080, caps(2160) { 60 })
        assertEquals(VideoMode(3840, 2160, 60), c.mode())
        // 49.8 Mbit/s at 0.10 bit per pixel: the receiver's 20 Mbit/s.
        assertEquals(20_000_000, c.bitrate)
        // A portrait phone pillar-boxed: its 2160 lines, 972 wide.
        assertEquals(ContentRect(1434, 0, 972, 2160), c.content)
    }

    @Test fun maxKeepsSixtyDownTo1080() {
        // 4K and 1440 only at 30, 1080 at 60: 1080p60 rather than 4K30.
        val c = QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 1080, caps(2160) { lines -> if (lines > 1080) 30 else 60 })
        assertEquals(VideoMode(1920, 1080, 60), c.mode())
    }

    @Test fun maxTakes1440At60UnderA4k30PerformancePoint() {
        // An encoder rated 3840 × 2160 at 30 (249 Mpx/s): 1440p60 (221 Mpx/s) fits, 2160p60 does not.
        val pp = EncoderCaps { w, h, f -> minOf(w, h) <= 2160 && w.toLong() * h * f <= 3840L * 2160 * 30 }
        assertEquals(VideoMode(2560, 1440, 60), QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 1080, pp).mode())
    }

    @Test fun maxFallsTo30AtTheMostLinesBelow1080p60() {
        // An encoder with no 60 fps at 1080 lines: 30 fps at the most lines (4K), not 720p60 (that is « Fluide »).
        val c = QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 1080, caps(2160) { lines -> if (lines >= 1080) 30 else 60 })
        assertEquals(VideoMode(3840, 2160, 30), c.mode())
        assertEquals(60, QualityPolicy.config(1440, 3200, uhd60, Quality.Smooth, 1080, caps(2160) { lines -> if (lines >= 1080) 30 else 60 }).fps)
    }

    @Test fun theReceiversPixelRateIsSplitByEachQuality() {
        // A receiver whose decoder takes 1080p30's pixel rate (62.2 Mpx/s) on a 4K display at 60.
        val r = uhd60.copy(maxPixelsPerSecond = 1920.0 * 1080 * 30)
        val all = caps(2160) { 60 }
        assertEquals(VideoMode(1920, 1080, 30), QualityPolicy.config(1440, 3200, r, Quality.Max, 2160, all).mode())
        assertEquals(VideoMode(1280, 720, 60), QualityPolicy.config(1440, 3200, r, Quality.Smooth, 2160, all).mode())
        assertEquals(VideoMode(1920, 1080, 30), QualityPolicy.config(1440, 3200, r, Quality.High, 2160, all).mode())
        assertEquals(VideoMode(1920, 1080, 30), QualityPolicy.config(1440, 3200, r, Quality.Auto, 2160, all).mode())
        // 4K30's rate: 4K at 30 for Max, but 1440p60 fits it too, and keeps the rate.
        val k = uhd60.copy(maxPixelsPerSecond = 3840.0 * 2160 * 30)
        assertEquals(VideoMode(2560, 1440, 60), QualityPolicy.config(1440, 3200, k, Quality.Max, 2160, all).mode())
        // Less than 540p30: the frame shrinks into it.
        val tiny = uhd60.copy(maxPixelsPerSecond = 640.0 * 360 * 30)
        val t = QualityPolicy.config(1440, 3200, tiny, Quality.Max, 2160, all)
        assertEquals(30, t.fps)
        assertTrue(t.toString(), t.width.toDouble() * t.height * t.fps <= 640.0 * 360 * 30 && t.height >= 344)
    }

    @Test fun maxIgnoresTheResolutionSetting() {
        assertEquals(2160, QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 720, caps(2160) { 60 }).height)
    }

    @Test fun maxNeverUpscales() {
        // A 720 × 1600 screen: its 1600 lines, at 60.
        assertEquals(VideoMode(2848, 1600, 60), QualityPolicy.config(720, 1600, uhd60, Quality.Max, 2160, caps(2160) { 60 }).mode())
        // A 1080p receiver: 1080p60 (a smaller receiver bounds the frame, never the rate).
        assertEquals(VideoMode(1920, 1080, 60), QualityPolicy.config(1440, 3200, StreamRequest(maxFps = 60), Quality.Max, 2160, caps(2160) { 60 }).mode())
        assertEquals(VideoMode(1280, 720, 60), QualityPolicy.config(1440, 3200, StreamRequest(1280, 720, 60), Quality.Max, 2160, caps(2160) { 60 }).mode())
    }

    @Test fun maxWithUnknownEncoderStopsAt1080() {
        assertEquals(VideoMode(1920, 1080, 60), QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 2160).mode())
    }

    @Test fun maxOnAThirtyFpsReceiver() {
        assertEquals(VideoMode(3840, 2160, 30), QualityPolicy.config(1440, 3200, uhd60.copy(maxFps = 30), Quality.Max, 1080, caps(2160) { 60 }).mode())
        // AirPlay's live screen: 1080 lines at the receiver's maxFPS (30 when unstated, 60 on an Apple TV).
        assertEquals(VideoMode(1920, 1080, 30), QualityPolicy.config(1080, 2400, StreamRequest(maxFps = 30, maxBitrate = 10_000_000), Quality.Max, 1080, caps(2160) { 60 }).mode())
        assertEquals(VideoMode(1920, 1080, 60), QualityPolicy.config(1080, 2400, StreamRequest(maxFps = 60, maxBitrate = 10_000_000), Quality.Max, 1080, caps(2160) { 60 }).mode())
    }

    @Test fun maxNativeCanvasInPortrait() {
        // A receiver that takes the phone's own aspect: the screen's own size, never more.
        val c = QualityPolicy.config(1080, 2400, uhd60.copy(maxWidth = 4096, maxHeight = 4096, canvas = Canvas.Native), Quality.Max, 720, caps(2160) { 60 })
        assertEquals(VideoMode(1088, 2400, 60), c.mode())
        // Landscape, a 2160-line bound on the short side: the same.
        val l = QualityPolicy.config(2400, 1080, uhd60.copy(maxWidth = 4096, maxHeight = 4096, canvas = Canvas.Native), Quality.Max, 720, caps(2160) { 60 })
        assertEquals(VideoMode(2400, 1080, 60), l.mode())
    }

    @Test fun maxBitrate() {
        // 0.10 bit per pixel at 60 fps: 1080p60 is 12.4 Mbit/s, within a 20 Mbit/s receiver.
        assertEquals(12_441_600, QualityPolicy.config(1440, 3200, StreamRequest(maxFps = 60), Quality.Max, 1080, caps(2160) { 60 }).bitrate)
        // The receiver's 10 Mbit/s bounds it.
        assertEquals(10_000_000, QualityPolicy.config(1440, 3200, StreamRequest(maxFps = 60, maxBitrate = 10_000_000), Quality.Max, 1080, caps(2160) { 60 }).bitrate)
        // At 30 fps, as « Haute qualité »: 0.16.
        assertEquals(9_953_280, QualityPolicy.config(1440, 3200, StreamRequest(maxFps = 30), Quality.Max, 1080, caps(2160) { 60 }).bitrate)
    }

    @Test fun heatOnMax() {
        val all = caps(2160) { 60 }
        // Above 1080p at 60: the first step takes a rung of lines off and keeps the rate; the second halves it.
        assertEquals(VideoMode(2560, 1440, 60), QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 1080, all, heat = 1).mode())
        assertEquals(VideoMode(2560, 1440, 30), QualityPolicy.config(1440, 3200, uhd60, Quality.Max, 1080, all, heat = 2).mode())
        assertTrue(QualityPolicy.heatDropsLines(2160, 60))
        assertTrue(QualityPolicy.heatDropsLines(1440, 60))
        assertTrue(!QualityPolicy.heatDropsLines(1080, 60) && !QualityPolicy.heatDropsLines(2160, 30))
        // 4K30 (a 30 fps receiver): as the others, half the rate.
        assertEquals(VideoMode(3840, 2160, 15), QualityPolicy.config(1440, 3200, uhd60.copy(maxFps = 30), Quality.Max, 1080, all, heat = 1).mode())
        val hd = StreamRequest(maxFps = 60)
        assertEquals(VideoMode(1920, 1080, 30), QualityPolicy.config(1440, 3200, hd, Quality.Max, 1080, all, heat = 1).mode())
        assertEquals(VideoMode(1280, 720, 30), QualityPolicy.config(1440, 3200, hd, Quality.Max, 1080, all, heat = 2).mode())
    }

    @Test fun reachSaysWhatBoundsMax() {
        val all = caps(2160) { 60 }
        assertEquals(QualityReach(2160, 60, ReachLimit.Top), QualityPolicy.reach(1440, 3200, uhd60, all))
        // A 1080p30 TV, a 4K60 phone: the TV.
        assertEquals(QualityReach(1080, 30, ReachLimit.Tv), QualityPolicy.reach(1440, 3200, StreamRequest(maxFps = 30), all))
        // A 4K60 TV, a phone that encodes 1080p60 at most: the phone.
        assertEquals(QualityReach(1080, 60, ReachLimit.Phone), QualityPolicy.reach(1440, 3200, uhd60, caps(1080) { 60 }))
        // A 4K30 TV and a 1440p60 phone: both (1440 for the phone, 30 for the TV).
        assertEquals(QualityReach(1440, 30, ReachLimit.Both), QualityPolicy.reach(1440, 3200, uhd60.copy(maxFps = 30), caps(1440) { 60 }))
        // The TV's pixel rate.
        assertEquals(QualityReach(1080, 30, ReachLimit.Tv), QualityPolicy.reach(1440, 3200, uhd60.copy(maxPixelsPerSecond = 1920.0 * 1080 * 30), all))
    }

    @Test fun congestionControlTakesAShareOfTheQualitysOwnBitrate() {
        // « Fluide » 720p60 (4.4 Mbit/s): all of it at most, whatever the receiver's 20 Mbit/s.
        val smooth = QualityPolicy.config(1080, 2400, StreamRequest(), Quality.Smooth, 1080)
        assertEquals(4_423_680, smooth.bitrate)
        assertEquals(4_423_680, QualityPolicy.sharedBitrate(1.0, smooth.bitrate, 20_000_000))
        assertEquals(4_423_680, QualityPolicy.sharedBitrate(2.0, smooth.bitrate, 20_000_000))
        assertEquals(3_538_944, QualityPolicy.sharedBitrate(0.8, smooth.bitrate, 20_000_000))
        assertEquals(2_000_000, QualityPolicy.sharedBitrate(1.0, smooth.bitrate, 2_000_000))
        assertEquals(QualityPolicy.MIN_BITRATE, QualityPolicy.sharedBitrate(0.01, smooth.bitrate, null))
        // The same share of a heavier quality after a switch (Max 1080p60, 12.4 Mbit/s): never the old quality's figure.
        assertEquals(9_953_280, QualityPolicy.sharedBitrate(0.8, 12_441_600, 20_000_000))
    }

    @Test fun levelsAbove1080p60AreAskedOnlyWhenTheCodecListsThem() {
        assertTrue(VideoEncoder.levelListed(CodecProfileLevel.AVCLevel52, null))
        assertTrue(VideoEncoder.levelListed(CodecProfileLevel.AVCLevel52, CodecProfileLevel.AVCLevel52))
        assertTrue(!VideoEncoder.levelListed(CodecProfileLevel.AVCLevel52, CodecProfileLevel.AVCLevel51))
        assertTrue(VideoEncoder.levelListed(CodecProfileLevel.AVCLevel51, CodecProfileLevel.AVCLevel51))
        // Up to 4.2 (1080p60), as before levels were checked, whatever the codec lists.
        assertTrue(VideoEncoder.levelListed(CodecProfileLevel.AVCLevel42, CodecProfileLevel.AVCLevel41))
    }

    @Test fun h264LevelFitsTheFrameAndItsRate() {
        assertEquals(CodecProfileLevel.AVCLevel31, VideoEncoder.levelFor(1280, 720, 30))
        assertEquals(CodecProfileLevel.AVCLevel4, VideoEncoder.levelFor(1280, 720, 60))
        assertEquals(CodecProfileLevel.AVCLevel4, VideoEncoder.levelFor(1920, 1080, 30))
        assertEquals(CodecProfileLevel.AVCLevel42, VideoEncoder.levelFor(1920, 1080, 60))
        assertEquals(CodecProfileLevel.AVCLevel5, VideoEncoder.levelFor(2560, 1440, 30))
        assertEquals(CodecProfileLevel.AVCLevel51, VideoEncoder.levelFor(2560, 1440, 60))
        assertEquals(CodecProfileLevel.AVCLevel51, VideoEncoder.levelFor(3840, 2160, 30))
        assertEquals(CodecProfileLevel.AVCLevel52, VideoEncoder.levelFor(3840, 2160, 60))
    }

    /** The phone's HEVC encoder takes 4K60 where its H.264 one stops at 4K30's pixel rate: « Max » follows the codec's caps. */
    @Test fun hevcCapsReachFurtherThanH264s() {
        val h264 = EncoderCaps { w, h, f -> minOf(w, h) <= 2160 && w.toLong() * h * f <= 3840L * 2160 * 30 }
        val hevc = EncoderCaps { w, h, f -> minOf(w, h) <= 2160 && w.toLong() * h * f <= 3840L * 2160 * 60 }
        val uhd = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60, maxBitrate = 20_000_000)
        val a = QualityPolicy.config(1080, 2400, uhd, Quality.Max, 1080, h264)
        assertEquals(Triple(2560, 1440, 60), Triple(a.width, a.height, a.fps))
        val b = QualityPolicy.config(1080, 2400, uhd.copy(videoCodec = VideoCodec.Hevc), Quality.Max, 1080, hevc)
        assertEquals(Triple(3840, 2160, 60), Triple(b.width, b.height, b.fps))
        assertEquals(VideoMode(3840, 2160, 60), QualityPolicy.ceiling(1080, 2400, 1080, hevc, withMax = true))
        assertEquals(VideoMode(2560, 1440, 60), QualityPolicy.ceiling(1080, 2400, 1080, h264, withMax = true))
    }

    /** HEVC takes a quarter fewer bits below the receiver's cap; at the cap (4K) the gain is picture quality, not fewer bits. */
    @Test fun hevcBitrateIsLowerOnlyBelowTheCap() {
        val r = StreamRequest(maxBitrate = 20_000_000)
        val h264 = QualityPolicy.config(1080, 2400, r, Quality.High, 1080)
        val hevc = QualityPolicy.config(1080, 2400, r.copy(videoCodec = VideoCodec.Hevc), Quality.High, 1080)
        assertEquals(9_953_280, h264.bitrate)
        assertEquals(7_464_960, hevc.bitrate)
        assertEquals(h264.width to h264.height, hevc.width to hevc.height)
        val uhd = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60, maxBitrate = 20_000_000)
        val any = EncoderCaps { _, _, _ -> true }
        assertEquals(20_000_000, QualityPolicy.config(1080, 2400, uhd, Quality.Max, 1080, any).bitrate)
        assertEquals(20_000_000, QualityPolicy.config(1080, 2400, uhd.copy(videoCodec = VideoCodec.Hevc), Quality.Max, 1080, any).bitrate)
        // Never below the floor.
        val tiny = QualityPolicy.config(1080, 2400, StreamRequest(maxWidth = 640, maxHeight = 360, videoCodec = VideoCodec.Hevc), Quality.Auto, 1080)
        assertTrue(tiny.bitrate >= QualityPolicy.MIN_BITRATE)
    }

    /**
     * HEVC gets 0.75 × H.264's bits per pixel in every quality, at every heat step, below the receiver's cap: the same
     * frame and rate, a quarter fewer bits; congestion control's share applies to that figure, never H.264's.
     */
    @Test fun hevcIsThreeQuartersOfH264sBitsInEveryQuality() {
        val caps = EncoderCaps { _, _, _ -> true }
        val r = StreamRequest(maxWidth = 1920, maxHeight = 1080, maxFps = 60, maxBitrate = 40_000_000)
        for (q in Quality.entries) for (heat in 0..2) {
            val h264 = QualityPolicy.config(1080, 2400, r, q, 1080, caps, heat)
            val hevc = QualityPolicy.config(1080, 2400, r.copy(videoCodec = VideoCodec.Hevc), q, 1080, caps, heat)
            val what = "$q heat $heat"
            assertEquals(what, Triple(h264.width, h264.height, h264.fps), Triple(hevc.width, hevc.height, hevc.fps))
            if (h264.bitrate > QualityPolicy.MIN_BITRATE * 2) {
                assertEquals(what, h264.bitrate * QualityPolicy.HEVC_BPP_FACTOR, hevc.bitrate.toDouble(), 2.0)
            }
            for (share in listOf(1.0, 0.5, 0.2)) {
                assertEquals(
                    what,
                    QualityPolicy.sharedBitrate(share, hevc.bitrate, r.maxBitrate),
                    maxOf(QualityPolicy.MIN_BITRATE, Math.round(hevc.bitrate * share).toInt()),
                )
            }
        }
        assertEquals(0.75, QualityPolicy.HEVC_BPP_FACTOR, 0.0)
    }

    @Test fun hevcLevelFitsTheFrameAndItsRate() {
        assertEquals(CodecProfileLevel.HEVCMainTierLevel4, VideoEncoder.hevcLevelFor(1920, 1080, 30))
        assertEquals(CodecProfileLevel.HEVCMainTierLevel41, VideoEncoder.hevcLevelFor(1920, 1080, 60))
        assertEquals(CodecProfileLevel.HEVCMainTierLevel5, VideoEncoder.hevcLevelFor(3840, 2160, 30))
        assertEquals(CodecProfileLevel.HEVCMainTierLevel5, VideoEncoder.hevcLevelFor(2560, 1440, 60))
        assertEquals(CodecProfileLevel.HEVCMainTierLevel51, VideoEncoder.hevcLevelFor(3840, 2160, 60))
        assertEquals("5.1", VideoEncoder.levelName(CodecProfileLevel.HEVCMainTierLevel51))
        assertEquals("5.1", VideoEncoder.levelName(CodecProfileLevel.HEVCHighTierLevel51))
    }

    @Test fun aStillPhotoGetsMoreBitsWithinTheReceiversMaximum() {
        for (codec in listOf(VideoCodec.H264, VideoCodec.Hevc)) for (quality in Quality.entries) {
            val r = StreamRequest(maxWidth = 1920, maxHeight = 1080, maxFps = 60, maxBitrate = 10_000_000, videoCodec = codec)
            val c = QualityPolicy.config(2160, 3840, r, quality, 1080)
            val still = QualityPolicy.stillBitrate(c, r.maxBitrate)
            assertTrue("$codec $quality", still in c.bitrate..10_000_000)
            if (c.height == 1080) assertEquals("$codec $quality", 10_000_000, still)
        }
        val auto = QualityPolicy.config(2160, 3840, StreamRequest(maxWidth = 1920, maxHeight = 1080), Quality.Auto, 1080)
        // Under what HEVC's level 4 takes (12 Mbit/s).
        assertTrue(QualityPolicy.stillBitrate(auto, null) in 10_000_000..12_000_000)
    }

    // A still photo's larger frame, in the cast of photos and videos (a landscape 4K « screen »).

    private val tv4k = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60, maxBitrate = 20_000_000)
    private val all = caps(2160) { 60 }

    /** The lines of the larger frame, null for the quality's own; the photo: 12 megapixels unless said. */
    private fun photoLines(
        request: StreamRequest = tv4k, quality: Quality = Quality.Auto, setting: Int = 1080, caps: EncoderCaps = all, heat: Int = 0,
        w: Int = 4000, h: Int = 3000, atLeast: Int = 0,
    ) = QualityPolicy.photoConfig(3840, 2160, request, quality, setting, caps, heat, w, h, atLeast)?.lines

    @Test fun aPhotoGets4kOnATvThatTakesIt() {
        for (quality in listOf(Quality.Auto, Quality.High)) {
            val c = QualityPolicy.photoConfig(3840, 2160, tv4k, quality, 1080, all, 0, 4000, 3000)!!
            assertEquals("$quality", Triple(3840, 2160, 30), Triple(c.width, c.height, c.fps))
            // All that the receiver allows, for the photo to come out sharp.
            assertEquals("$quality", 20_000_000, c.bitrate)
            // A video keeps the quality's own frame.
            assertEquals("$quality", 1080, QualityPolicy.config(3840, 2160, tv4k, quality, 1080, all).lines)
        }
        // « Max » is there on its own, unless its frame stops lower.
        assertNull(photoLines(quality = Quality.Max))
        // A portrait photo fills the frame's height: the same.
        assertEquals(2160, photoLines(w = 3000, h = 4000))
    }

    @Test fun aPhotoKeepsTheQualitysFrameWhereAWeakLinkOrAHotPhoneAsksForLess() {
        assertNull(photoLines(quality = Quality.Smooth))
        assertNull(photoLines(setting = 720))
        assertNull(photoLines(quality = Quality.High, setting = 720))
        assertNull(photoLines(heat = 1))
        // AirPlay's delayed stream.
        assertNull(photoLines(tv4k.copy(adaptive = false)))
        // An encoder whose limits are not known.
        assertNull(photoLines(caps = EncoderCaps.Any))
    }

    @Test fun aPhotosFrameStopsWhereTheTvAndTheEncoderDo() {
        assertNull(photoLines(StreamRequest(maxWidth = 1920, maxHeight = 1080, maxBitrate = 20_000_000)))
        assertEquals(1440, photoLines(StreamRequest(maxWidth = 2560, maxHeight = 1440, maxBitrate = 20_000_000)))
        assertEquals(1440, photoLines(caps = caps(1440) { 60 }))
        assertNull(photoLines(caps = caps(1080) { 60 }))
        // 4K at 24 fps only: not a photo's 30.
        assertEquals(1440, photoLines(caps = caps(2160) { if (it > 1440) 24 else 60 }))
        // The receiver's pixel rate: 1440p30 fits, 4K30 does not.
        assertEquals(1440, photoLines(tv4k.copy(maxPixelsPerSecond = 2560.0 * 1440 * 30)))
        // Too few bits for that many pixels: the first pictures would be coarser than in the smaller frame.
        assertEquals(1440, photoLines(tv4k.copy(maxBitrate = 10_000_000)))
        assertNull(photoLines(tv4k.copy(maxBitrate = 5_000_000)))
    }

    @Test fun whatTheTvTakesOfAPhotoAloneNeverReachesAVideo() {
        val r = StreamRequest(maxWidth = 1920, maxHeight = 1080, maxBitrate = 10_000_000, photo = PhotoLimits(3840, 2160, 20_000_000))
        assertEquals(2160, photoLines(r))
        assertEquals(20_000_000, QualityPolicy.photoConfig(3840, 2160, r, Quality.Auto, 1080, all, 0, 4000, 3000)!!.bitrate)
        for (quality in Quality.entries) {
            val alone = r.copy(photo = null)
            assertEquals("$quality", QualityPolicy.config(3840, 2160, alone, quality, 1080, all), QualityPolicy.config(3840, 2160, r, quality, 1080, all))
            assertEquals("$quality", QualityPolicy.reach(3840, 2160, alone, all), QualityPolicy.reach(3840, 2160, r, all))
        }
    }

    @Test fun aPhotoWithoutThePixelsForItKeepsTheFrame() {
        assertNull(photoLines(w = 1920, h = 1080))
        assertNull(photoLines(w = 1080, h = 1080))
        // A screenshot of a tall phone: 2400 lines, all of which the frame can show.
        assertEquals(2160, photoLines(w = 1080, h = 2400))
        // 4 megapixels: 1440 lines show them all.
        assertEquals(1440, photoLines(w = 2304, h = 1728))
        // A panorama is as wide as the frame, whatever its height.
        assertEquals(2160, photoLines(w = 8000, h = 1500))
    }

    @Test fun theLargerFrameStaysForTheNextPhotos() {
        assertEquals(2160, photoLines(w = 640, h = 480, atLeast = 2160))
        // One of 1440 lines grows for a photo that fills 4K, never the other way round.
        assertEquals(2160, photoLines(atLeast = 1440))
        assertEquals(1440, photoLines(w = 640, h = 480, atLeast = 1440))
        // What takes it away does so all the same.
        assertNull(photoLines(atLeast = 2160, heat = 1))
    }

    @Test fun theOfferTellsThePhotosLinesApart() {
        fun ceiling(setting: Int, caps: EncoderCaps, withMax: Boolean = false) =
            QualityPolicy.photoCeiling(3840, 2160, setting, caps, QualityPolicy.ceiling(3840, 2160, setting, caps, withMax), withMax)
        // The ceiling itself is as before: a video is offered at the setting's lines.
        assertEquals(1080, QualityPolicy.ceiling(3840, 2160, 1080, all).lines)
        assertEquals(VideoMode(3840, 2160, 30), ceiling(1080, all))
        assertEquals(VideoMode(2560, 1440, 30), ceiling(1080, caps(1440) { 60 }))
        assertNull(ceiling(1080, caps(1080) { 60 }))
        assertNull(ceiling(720, all))
        assertNull(ceiling(1080, EncoderCaps.Any))
        // Offered already.
        assertNull(ceiling(2160, all))
        assertNull(ceiling(1080, all, withMax = true))
    }
}
