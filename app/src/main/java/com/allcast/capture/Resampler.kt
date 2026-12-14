package com.allcast.capture

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Converts 16-bit interleaved PCM from [inRate] to [outRate] (and from [inChannels] to [outChannels]: a mono sound
 * duplicated, a stereo one averaged): one recording serves two TVs that take the sound at different rates (Google
 * Cast's AAC at 48 kHz, AirPlay's live screen at 44.1 kHz).
 *
 * A polyphase windowed-sinc filter: [taps] input samples per output sample, a Kaiser window (β 8), the cut-off at 0.45
 * of the lower rate, [PHASES] phases linearly interpolated. The position runs on an exact rational clock (an integer
 * index and a remainder over [outRate]), so the output never drifts from the input; the history and the position are
 * kept from one block to the next, so block boundaries leave no step. Not thread-safe: one caller (the sound's thread).
 */
class Resampler(
    val inRate: Int,
    val outRate: Int,
    val inChannels: Int,
    val outChannels: Int,
    taps: Int = 32,
) {
    init {
        require(inRate > 0 && outRate > 0 && inChannels in 1..2 && outChannels in 1..2 && taps >= 4 && taps % 2 == 0)
    }

    private val half = taps / 2
    private val width = taps

    /** [PHASES] + 1 rows of [width] coefficients: row j is the kernel for a position j / PHASES past an input sample. */
    private val table: Array<FloatArray>

    init {
        val fc = 0.45 * minOf(inRate, outRate) / inRate
        table = Array(PHASES + 1) { j ->
            val f = j.toDouble() / PHASES
            val row = DoubleArray(width) { i ->
                // Input sample at offset k = i - (half - 1) from the floor of the position; its distance from it.
                val d = (i - (half - 1)) - f
                val x = 2 * fc * d
                val sinc = if (abs(x) < 1e-9) 1.0 else sin(PI * x) / (PI * x)
                2 * fc * sinc * kaiser(d / half)
            }
            val sum = row.sum()
            FloatArray(width) { (row[it] / sum).toFloat() }
        }
    }

    /** The input (at [outChannels]) not consumed yet, history first; [pos] indexes it. */
    private var buf = FloatArray(0)
    private var frames = 0
    /** The position of the next output sample: an index into [buf] and a fraction [rem] / [outRate]. */
    private var pos = 0
    private var rem = 0
    private val stepInt = inRate / outRate
    private val stepRem = inRate % outRate

    /** Input frames taken so far, and the input index (absolute) of the next output sample's floor, for [lastLeadUs]. */
    private var taken = 0L
    private var dropped = 0L

    /**
     * How far before the last input block's first sample the output block [process] returned starts, in µs: its own
     * time is the input block's minus this (the filter holds back [half] samples until the ones after them come).
     */
    var lastLeadUs = 0L
        private set

    /** The filter's nominal delay: half its length, in µs at the input rate. */
    val delayUs: Long get() = half * 1_000_000L / inRate

    init {
        // Silence before the first sample, so that the first output sample is the first input sample's time.
        ensure(half)
        frames = half - 1
        pos = half - 1
        dropped = -(half - 1).toLong()
    }

    private fun ensure(more: Int) {
        val need = (frames + more) * outChannels
        if (buf.size < need) buf = buf.copyOf(maxOf(need, buf.size * 2))
    }

    /** Resamples [frames] frames of [input] (interleaved, [inChannels]); returns the output frames (interleaved, [outChannels]). */
    fun process(input: ShortArray, frames: Int): ShortArray {
        val blockStart = taken
        ensure(frames)
        var w = this.frames * outChannels
        for (n in 0 until frames) {
            when {
                inChannels == outChannels -> for (c in 0 until outChannels) buf[w++] = input[n * inChannels + c].toFloat()
                inChannels == 1 -> { val v = input[n].toFloat(); buf[w++] = v; buf[w++] = v }
                else -> buf[w++] = (input[2 * n].toFloat() + input[2 * n + 1]) / 2f
            }
        }
        this.frames += frames
        taken += frames
        // Outputs while the last input sample the kernel needs (pos + half) is there.
        val firstPosAbs = dropped + pos + rem.toDouble() / outRate
        val maxOut = ((this.frames - half - pos).toLong() * outRate / inRate + 2).toInt().coerceAtLeast(0)
        val out = ShortArray(maxOut * outChannels)
        var o = 0
        while (pos + half < this.frames) {
            val fj = rem.toDouble() * PHASES / outRate
            val j = fj.toInt()
            val t = (fj - j).toFloat()
            val a = table[j]
            val b = table[j + 1]
            val base = pos - (half - 1)
            for (c in 0 until outChannels) {
                var acc = 0f
                var idx = base * outChannels + c
                for (i in 0 until width) {
                    val h = a[i] + (b[i] - a[i]) * t
                    acc += buf[idx] * h
                    idx += outChannels
                }
                out[o++] = acc.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            pos += stepInt
            rem += stepRem
            if (rem >= outRate) { rem -= outRate; pos++ }
        }
        lastLeadUs = ((blockStart - firstPosAbs) * 1_000_000.0 / inRate).roundToInt().toLong()
        // Keeps what the next outputs need: from the kernel's first sample on.
        val keepFrom = (pos - (half - 1)).coerceIn(0, this.frames)
        if (keepFrom > 0) {
            System.arraycopy(buf, keepFrom * outChannels, buf, 0, (this.frames - keepFrom) * outChannels)
            this.frames -= keepFrom
            pos -= keepFrom
            dropped += keepFrom
        }
        return if (o == out.size) out else out.copyOf(o)
    }

    private fun kaiser(x: Double): Double {
        if (abs(x) > 1) return 0.0
        return bessel0(BETA * sqrt(1 - x * x)) / bessel0(BETA)
    }

    private fun bessel0(x: Double): Double {
        var sum = 1.0
        var term = 1.0
        var k = 1
        while (term > 1e-12 * sum) {
            term *= (x / (2 * k)) * (x / (2 * k))
            sum += term
            k++
        }
        return sum
    }

    private companion object {
        const val PHASES = 256
        const val BETA = 8.0
    }
}
