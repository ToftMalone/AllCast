package com.allcast.protocol.googlecast

import com.allcast.cast.VideoMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CastVideoLimitsTest {
    private val uhd60 = VideoMode(3840, 2160, 60)

    private fun answer(constraints: CastStreaming.Constraints? = null, display: CastStreaming.Display? = null) =
        CastStreaming.Answer(2344, mapOf(0 to 1L), constraints, display)

    private fun video(w: Int?, h: Int?, fps: Double?, pps: Double? = null) =
        CastStreaming.Constraints(w, h, fps, pps, null, null, null, null, null)

    @Test fun aFourKSixtyReceiverGetsWhatWasOffered() {
        val r = CastVideoLimits.of(answer(video(3840, 2160, 60.0), CastStreaming.Display(3840, 2160, 60.0)), uhd60)
        assertEquals(uhd60, r.mode)
        assertTrue(r.why, r.why.contains("display 3840×2160@60") && r.why.contains("maxDimensions 3840×2160@60"))
    }

    @Test fun neverMoreThanOffered() {
        assertEquals(VideoMode(1920, 1080, 30), CastVideoLimits.of(answer(video(3840, 2160, 60.0)), VideoMode(1920, 1080, 30)).mode)
    }

    @Test fun theDisplayAndTheDecoderBothBound() {
        // A 1080p TV whose decoder would take 4K: the display wins (Open Screen `ApplyDisplay`).
        assertEquals(VideoMode(1920, 1080, 60), CastVideoLimits.of(answer(video(3840, 2160, 60.0), CastStreaming.Display(1920, 1080, 60.0)), uhd60).mode)
        // A 4K display, a decoder limited to 1080p30.
        assertEquals(VideoMode(1920, 1080, 30), CastVideoLimits.of(answer(video(1920, 1080, 30.0), CastStreaming.Display(3840, 2160, 60.0)), uhd60).mode)
        // 30000/1001 reads as 29.97: 29.
        assertEquals(29, CastVideoLimits.of(answer(video(1920, 1080, 30000.0 / 1001)), uhd60).mode.fps)
    }

    @Test fun aDecoderLimitWithoutDisplayIsTakenAsTheMost() {
        // Unlike Open Screen's sender (which stays at 1080p), a stated 4K decoder limit allows 4K; its rate bounds.
        assertEquals(VideoMode(3840, 2160, 30), CastVideoLimits.of(answer(video(3840, 2160, 30.0)), uhd60).mode)
    }

    @Test fun noSizeStatedMeansOpenScreensDefault1080() {
        val r = CastVideoLimits.of(answer(), uhd60)
        assertEquals(VideoMode(1920, 1080, 60), r.mode)
        assertTrue(r.why, r.why.contains("default 1920×1080"))
        // A rate alone: the default size.
        assertEquals(VideoMode(1920, 1080, 30), CastVideoLimits.of(answer(video(null, null, 30.0)), uhd60).mode)
    }

    @Test fun pixelRateLowersTheRateFirstThenTheSize() {
        // 4K at 30 fits 3840 × 2160 × 30; 60 does not: 30.
        val r = CastVideoLimits.of(answer(video(3840, 2160, 60.0, 3840.0 * 2160 * 30)), uhd60)
        assertEquals(VideoMode(3840, 2160, 30), r.mode)
        // 1080p30's pixel rate: 1080p at 30.
        val s = CastVideoLimits.of(answer(video(3840, 2160, 60.0, 1920.0 * 1080 * 30)), uhd60)
        assertEquals(30, s.mode.fps)
        assertTrue(s.mode.toString(), s.mode.width <= 1920 && s.mode.height <= 1080 && s.mode.height >= 1072)
    }

    @Test fun answerDisplayAndPixelRateAreRead() {
        val msg = mapOf(
            "type" to "ANSWER", "seqNum" to 1, "result" to "ok",
            "answer" to mapOf(
                "udpPort" to 2344, "sendIndexes" to listOf(0), "ssrcs" to listOf(5),
                "constraints" to mapOf(
                    "video" to mapOf(
                        "maxDimensions" to mapOf("width" to 3840, "height" to 2160, "frameRate" to "60000/1000"),
                        "maxPixelsPerSecond" to 497664000.0, "maxBitRate" to 20000000,
                    ),
                ),
                "display" to mapOf("dimensions" to mapOf("width" to 3840, "height" to 2160, "frameRate" to 60), "scaling" to "sender"),
            ),
        )
        val a = (CastStreaming.parseAnswer(msg) as CastStreaming.AnswerResult.Accepted).answer
        assertEquals(CastStreaming.Display(3840, 2160, 60.0), a.display)
        assertEquals(60.0, a.constraints!!.maxFps!!, 0.0)
        assertEquals(497664000.0, a.constraints!!.maxPixelsPerSecond!!, 0.0)
        assertEquals(uhd60, CastVideoLimits.of(a, uhd60).mode)
    }

    @Test fun theOfferListsSmallerSizesUnderFourK() {
        val o = CastStreaming.offer(1, 3840, 2160, 60, 20_000_000, audio = false)
        assertEquals(listOf(3840 to 2160, 1920 to 1080, 1280 to 720), o.video!!.resolutions)
        assertEquals("60000/1000", o.video!!.toJson()["maxFrameRate"])
    }
}
