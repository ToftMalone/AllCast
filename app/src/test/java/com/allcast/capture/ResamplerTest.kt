package com.allcast.capture

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** One recording for two TVs: 48 kHz to AirPlay's 44.1 kHz and back, in blocks, without drift, steps or loss. */
class ResamplerTest {
    private fun sine(rate: Int, channels: Int, from: Long, frames: Int, hz: Double = 1_000.0, amp: Double = 10_000.0) =
        ShortArray(frames * channels) { i -> (amp * sin(2 * PI * hz * (from + i / channels) / rate)).roundToInt().toShort() }

    /** Runs [blocks] blocks of 1024 frames of a 1 kHz sine through [r]; returns the output's first channel. */
    private fun run(r: Resampler, blocks: Int): ShortArray {
        val out = ArrayList<ShortArray>()
        var t = 0L
        repeat(blocks) {
            out += r.process(sine(r.inRate, r.inChannels, t, 1024), 1024)
            t += 1024
        }
        val all = out.flatMap { it.toList() }
        return ShortArray(all.size / r.outChannels) { all[it * r.outChannels] }
    }

    @Test fun theLengthFollowsTheRatesWithoutDrift() {
        for ((inRate, outRate) in listOf(48_000 to 44_100, 44_100 to 48_000)) {
            val r = Resampler(inRate, outRate, 2, 2)
            var produced = 0L
            repeat(10_000) { produced += r.process(ShortArray(2048), 1024).size / 2 }
            val expected = 10_000L * 1024 * outRate / inRate
            assertTrue("$inRate → $outRate: $produced vs $expected", abs(produced - expected) <= 1 + 16)
        }
    }

    @Test fun aSineKeepsItsFrequencyAndLevel() {
        for ((inRate, outRate) in listOf(48_000 to 44_100, 44_100 to 48_000)) {
            val out = run(Resampler(inRate, outRate, 2, 2), 40)
            // Past the filter's start: the level (RMS) and the zero crossings of a 1 kHz sine at the output rate.
            val tail = out.copyOfRange(4_000, out.size)
            val rms = sqrt(tail.sumOf { it.toDouble() * it } / tail.size)
            val db = 20 * log10(rms / (10_000 / sqrt(2.0)))
            assertTrue("$inRate → $outRate: $db dB", abs(db) < 0.5)
            val crossings = (1 until tail.size).count { tail[it - 1] < 0 && tail[it] >= 0 }
            val hz = crossings * outRate.toDouble() / tail.size
            assertEquals(1_000.0, hz, 5.0)
        }
    }

    @Test fun blockBoundariesLeaveNoStep() {
        val out = run(Resampler(48_000, 44_100, 2, 2), 20)
        // A 1 kHz sine of 10 000 moves at most 2π·1000·10000/44100 ≈ 1425 per sample; a click would be far more.
        val worst = (2001 until out.size).maxOf { abs(out[it] - out[it - 1]) }
        assertTrue("$worst", worst < 1_500)
    }

    @Test fun silenceStaysSilence() {
        val r = Resampler(48_000, 44_100, 2, 2)
        repeat(50) { assertTrue(r.process(ShortArray(2048), 1024).all { it.toInt() == 0 }) }
    }

    @Test fun monoAndStereoConvert() {
        val up = Resampler(48_000, 44_100, 1, 2)
        val stereo = up.process(sine(48_000, 1, 0, 1024), 1024)
        assertEquals(0, stereo.size % 2)
        for (i in stereo.indices step 2) assertEquals(stereo[i], stereo[i + 1])
        val down = Resampler(44_100, 48_000, 2, 1)
        val src = ShortArray(2048) { if (it % 2 == 0) 1_000 else 3_000 }
        val mono = (0 until 5).map { down.process(src, 1024) }.last()
        assertTrue(mono.all { abs(it - 2_000) <= 2 })
    }

    @Test fun theDelayIsHalfTheFilter() {
        val r = Resampler(48_000, 44_100, 2, 2, taps = 32)
        assertEquals(16 * 1_000_000L / 48_000, r.delayUs)
        r.process(ShortArray(2048), 1024)
        // The first block's output starts with its first sample; later ones up to the filter's half before theirs.
        r.process(ShortArray(2048), 1024)
        assertTrue("${r.lastLeadUs}", r.lastLeadUs in 0..r.delayUs + 50)
    }
}
