package com.allcast.protocol.googlecast

import com.allcast.capture.QualityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Google Cast's loss-driven rate control: a share of the running quality's own bitrate, never above all of it. */
class RateControlTest {
    private val set = ArrayList<Double>()
    private val rate = GoogleCastConnection.RateControl { set += it }

    private fun calm(reports: Int) = repeat(reports) { rate.onLoss(0) }

    @Test fun aCalmLinkNeverRaisesItPastTheQualitysOwn() {
        calm(60)
        assertTrue(set.toString(), set.isEmpty())
        assertEquals(1.0, rate.share, 0.0)
    }

    @Test fun lossCutsAtOnceAndCalmBringsItBack() {
        rate.onLoss(40)
        assertEquals(listOf(0.8), set)
        rate.onLoss(40)
        assertEquals(0.64, rate.share, 1e-9)
        calm(5)
        assertEquals(0.704, rate.share, 1e-9)
        calm(50)
        assertEquals(1.0, rate.share, 0.0)
        assertEquals(1.0, set.last(), 0.0)
        // Moderate loss: nothing changes, and the calm count starts again.
        val before = set.size
        rate.onLoss(10)
        assertEquals(before, set.size)
    }

    @Test fun aQualitySwitchKeepsTheShareNotTheOldFigure() {
        // Auto 1080p30 (6.2 Mbit/s), then Max 1080p60 (12.4 Mbit/s) after one loss: 80 % of Max's own, not Auto's.
        rate.onLoss(40)
        calm(5)
        val auto = 6_220_800
        val max = 12_441_600
        assertEquals((auto * 0.88).toInt().toDouble(), QualityPolicy.sharedBitrate(rate.share, auto, 20_000_000).toDouble(), 1.0)
        assertTrue(QualityPolicy.sharedBitrate(rate.share, max, 20_000_000) > auto)
    }

    @Test fun neverBelowItsFloor() {
        repeat(40) { rate.onLoss(200) }
        assertEquals(GoogleCastConnection.RateControl.MIN_SHARE, rate.share, 1e-9)
    }
}
