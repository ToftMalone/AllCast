package com.allcast.capture

import com.allcast.cast.Canvas
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.capture.AudioCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two TVs, one encode: what both take, when the encoder restarts, which TV limits the picture. */
class TapMergeTest {
    private val cast4k = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60, maxBitrate = 20_000_000, keyFrameIntervalS = 2)
    private val hls = StreamRequest(maxWidth = 1920, maxHeight = 1080, maxFps = 30, maxBitrate = 8_000_000, keyFrameIntervalS = 4, audio = AudioCodec.Aac)
    private val airplayLive = StreamRequest(maxWidth = 1920, maxHeight = 1080, maxFps = 60, maxBitrate = 10_000_000, keyFrameIntervalS = 2, audio = AudioCodec.Pcm16, audioSampleRate = 44_100)

    @Test fun theWeakerTvsLimitsWin() {
        val m = TapMerge.merge(listOf(cast4k, hls))
        assertEquals(1920, m.maxWidth)
        assertEquals(1080, m.maxHeight)
        assertEquals(30, m.maxFps)
        assertEquals(8_000_000, m.maxBitrate)
        // The shorter key-frame interval: every HLS segment still starts on a key frame.
        assertEquals(2, m.keyFrameIntervalS)
        assertEquals(Canvas.Landscape, m.canvas)
        // The sound fields are the first TV's (each TV gets its own form).
        assertEquals(cast4k.audio, m.audio)
        assertEquals(cast4k.audioSampleRate, m.audioSampleRate)
    }

    @Test fun oneRequestComesBackUnchanged() {
        assertEquals(hls, TapMerge.merge(listOf(hls)))
        assertEquals(cast4k, TapMerge.merge(listOf(cast4k)))
    }

    @Test fun theShortestKeyIntervalStaysAfterATvLeaves() {
        val both = TapMerge.merge(listOf(airplayLive, hls))
        assertEquals(2, both.keyFrameIntervalS)
        // The live TV left: the HLS one alone, its segments still valid with the shorter interval.
        val alone = TapMerge.merge(listOf(hls), keyFloorS = both.keyFrameIntervalS)
        assertEquals(2, alone.keyFrameIntervalS)
        assertEquals(30, alone.maxFps)
    }

    @Test fun theEncoderRestartsOnlyForTheFrameTheRateTheCanvasOrAShorterInterval() {
        assertTrue(TapMerge.restarts(null, hls))
        assertFalse(TapMerge.restarts(hls, hls.copy(maxBitrate = 2_000_000)))
        assertFalse(TapMerge.restarts(hls, hls.copy(audio = AudioCodec.Pcm16)))
        assertFalse(TapMerge.restarts(airplayLive, airplayLive.copy(keyFrameIntervalS = 4)))
        assertTrue(TapMerge.restarts(hls, hls.copy(keyFrameIntervalS = 2)))
        assertTrue(TapMerge.restarts(cast4k, hls.copy(keyFrameIntervalS = 2)))
        assertTrue(TapMerge.restarts(airplayLive, airplayLive.copy(maxFps = 30)))
        assertTrue(TapMerge.restarts(airplayLive, airplayLive.copy(canvas = Canvas.Native)))
    }

    @Test fun theLimiterIsTheStrictlyWeakerTv() {
        assertEquals("kitchen", TapMerge.limiter(mapOf("salon" to cast4k, "kitchen" to hls)))
        // Same lines, fewer frames.
        assertEquals("kitchen", TapMerge.limiter(mapOf("salon" to airplayLive, "kitchen" to hls)))
        assertNull(TapMerge.limiter(mapOf("salon" to hls, "kitchen" to hls.copy(maxBitrate = 4_000_000))))
        assertNull(TapMerge.limiter(mapOf("salon" to hls)))
        // The phone makes 1080p30 at most: neither TV is the weaker one then.
        assertNull(TapMerge.limiter(mapOf("salon" to cast4k, "kitchen" to hls), VideoMode(1920, 1080, 30)))
    }
}
