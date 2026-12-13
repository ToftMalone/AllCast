package com.allcast.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The heat's quality steps, with hysteresis, and the call modes. */
class ThermalGovernorTest {
    private val g = ThermalGovernor(stepDownMs = 30_000, stepUpMs = 60_000)

    private fun tick(now: Long) = g.onTick(now)

    @Test fun coolPhoneNeverSteps() {
        g.onStatus(ThermalGovernor.MODERATE, 0)
        assertEquals(0, g.step)
        assertNull(g.nextCheckAt())
        assertFalse(g.critical)
    }

    @Test fun severeStepsDownAtOnceThenOnceMore() {
        g.onStatus(ThermalGovernor.SEVERE, 1_000)
        assertEquals(1, g.step)
        assertEquals(31_000L, g.nextCheckAt())
        tick(30_999)
        assertEquals(1, g.step)
        tick(31_000)
        assertEquals(2, g.step)
        // The last step: nothing more to wait for while it stays severe.
        assertNull(g.nextCheckAt())
        tick(1_000_000)
        assertEquals(2, g.step)
    }

    @Test fun stepsBackUpOnlyAfterStayingCool() {
        g.onStatus(ThermalGovernor.SEVERE, 0)
        tick(30_000)
        assertEquals(2, g.step)
        g.onStatus(ThermalGovernor.MODERATE, 40_000)
        tick(99_999)
        assertEquals(2, g.step)
        tick(100_000)
        assertEquals(1, g.step)
        tick(160_000)
        assertEquals(0, g.step)
        assertNull(g.nextCheckAt())
    }

    @Test fun aShortCoolingDoesNotFlapOnTheEdge() {
        g.onStatus(ThermalGovernor.SEVERE, 0)
        assertEquals(1, g.step)
        g.onStatus(ThermalGovernor.MODERATE, 10_000)
        tick(50_000)
        g.onStatus(ThermalGovernor.SEVERE, 50_000)
        // Hot again before a minute of cool: still step 1, and no immediate extra step either.
        assertEquals(1, g.step)
        assertEquals(80_000L, g.nextCheckAt())
        g.onStatus(ThermalGovernor.MODERATE, 60_000)
        tick(119_999)
        assertEquals(1, g.step)
        tick(120_000)
        assertEquals(0, g.step)
    }

    @Test fun criticalPausesAtTheLastStepAndResumesBelowIt() {
        g.onStatus(ThermalGovernor.CRITICAL, 0)
        assertTrue(g.critical)
        assertEquals(ThermalGovernor.MAX_STEP, g.step)
        assertNull(g.nextCheckAt())
        g.onStatus(ThermalGovernor.SEVERE, 5_000)
        assertFalse(g.critical)
        assertEquals(ThermalGovernor.MAX_STEP, g.step)
        g.onStatus(6, 6_000) // SHUTDOWN
        assertTrue(g.critical)
    }

    @Test fun callModes() {
        // NORMAL 0 is not a call; RINGTONE 1, IN_CALL 2, IN_COMMUNICATION 3, CALL_SCREENING 4, the redirects 5 and 6 are.
        assertFalse(isCallMode(0))
        assertFalse(isCallMode(-1))
        for (m in 1..6) assertTrue(isCallMode(m))
        assertEquals(android.media.AudioManager.MODE_RINGTONE, 1)
        assertEquals(android.media.AudioManager.MODE_IN_CALL, 2)
        assertEquals(android.media.AudioManager.MODE_IN_COMMUNICATION, 3)
        assertEquals(android.media.AudioManager.MODE_COMMUNICATION_REDIRECT, 6)
        assertEquals(android.os.PowerManager.THERMAL_STATUS_SEVERE, ThermalGovernor.SEVERE)
        assertEquals(android.os.PowerManager.THERMAL_STATUS_CRITICAL, ThermalGovernor.CRITICAL)
        assertEquals(android.os.PowerManager.THERMAL_STATUS_MODERATE, ThermalGovernor.MODERATE)
    }
}
