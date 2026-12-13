package com.allcast.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** GlRelay's pacing: the screen's frames drawn for the encoder at its rate at most, the freshest ones, on time. */
class FramePacerTest {
    private class Drawn(val stamp: Long, val pts: Long)

    /**
     * Plays the screen's frames stamped [stamps] through the pacer as GlRelay does, each handed to the GL thread
     * [latencyNs] after its stamp, with the delayed draw of a frame that came too soon (cancelled by a frame drawn
     * before it fires). What was drawn: each picture's own stamp and its presentation time, both from the first stamp
     * (the screen's stamps are the phone's monotonic clock, far from zero).
     */
    private fun play(fps: Int, stamps: List<Long>, latencyNs: Long = 3_000_000): List<Drawn> {
        val base = 123_456_789_000L
        val pacer = FramePacer(1_000_000_000L / fps)
        val drawn = ArrayList<Drawn>()
        var newest = 0L
        var timerAt: Long? = null
        fun fire() {
            drawn += Drawn(newest - base, pacer.drawn(pacer.lateTs(newest)) - base)
            timerAt = null
        }
        for (s in stamps.map { it + base }) {
            val arrives = s + latencyNs
            timerAt?.let { if (it <= arrives) fire() }
            newest = s
            if (pacer.onTime(s)) {
                timerAt = null
                drawn += Drawn(s - base, pacer.drawn(s) - base)
            } else if (timerAt == null) {
                timerAt = arrives + pacer.waitMs(s) * 1_000_000
            }
        }
        if (timerAt != null) fire()
        return drawn
    }

    private fun screen(hz: Int, frames: Int) = (0 until frames).map { it * 1_000_000_000L / hz }

    @Test fun a120HzScreenIsDrawnAt30FpsWithItsOnTimeFrames() {
        val drawn = play(30, screen(120, 121))
        // One frame in four, each drawn as it comes (its own stamp), none a frame late.
        assertEquals((0..120 step 4).map { it * 1_000_000_000L / 120 }, drawn.map { it.stamp })
        assertTrue(drawn.all { it.pts == it.stamp })
    }

    @Test fun a60HzScreenIsDrawnAt30FpsWithItsOnTimeFrames() {
        val drawn = play(30, screen(60, 61))
        assertEquals((0..60 step 2).map { it * 1_000_000_000L / 60 }, drawn.map { it.stamp })
        assertTrue(drawn.all { it.pts == it.stamp })
    }

    @Test fun theLastFrameGoesEvenWhenItCameTooSoon() {
        // The screen changes twice, 8 ms apart, then stays still: the second picture goes at its turn.
        val drawn = play(30, listOf(0L, 8_333_333L))
        assertEquals(listOf(0L, 8_333_333L), drawn.map { it.stamp })
        assertEquals(1_000_000_000L / 30, drawn[1].pts)
    }

    @Test fun aFrameAFewMillisecondsEarlyIsStillDrawn() {
        // 60 Hz to 60 fps with jitter: each frame is drawn, the early one a little later, in order.
        val stamps = listOf(0L, 16_666_666L, 30_000_000L, 50_000_000L, 66_666_666L)
        val drawn = play(60, stamps)
        assertEquals(stamps, drawn.map { it.stamp })
        assertEquals(drawn.map { it.pts }.sorted(), drawn.map { it.pts })
        assertEquals(drawn.size, drawn.map { it.pts }.distinct().size)
    }
}
