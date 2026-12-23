package com.allcast.capture.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** How a decoder writes its samples (little-endian, but [Pcm8], unsigned). */
internal enum class PcmEncoding(val bytes: Int) { Pcm8(1), Pcm16(2), Pcm24(3), Pcm32(4), Float(4) }

/** The sound a decoder gives, interleaved. */
internal data class PcmFormat(val rate: Int, val channels: Int, val encoding: PcmEncoding = PcmEncoding.Pcm16)

/**
 * Turns a video's decoded sound into the protocol's: 16 bits, [outRate], [outChannels] (1 or 2). It keeps its state from
 * one block to the next: the same sound comes out whatever the blocks' sizes.
 *
 * - Channels: mono goes to both sides; more than two are mixed down (centre and surrounds at −3 dB, no low-frequency
 *   channel), lowered as much as it takes for a full-scale sound never to clip.
 * - Rate: a windowed sinc (Kaiser, about 70 dB), one set of coefficients per position between two input samples. The
 *   same rate goes through untouched.
 */
internal class PcmConverter(val input: PcmFormat, val outRate: Int, val outChannels: Int) {
    private val mix: Array<FloatArray> = downmix(input.channels, outChannels)
    /** One output sample every [step]/[phases] input samples. */
    private val phases: Int
    private val step: Int
    private val resampler: Boolean
    /** Input samples used on each side of an output one. */
    private val half: Int
    private val kernels: Array<FloatArray>

    // The input still needed, mixed ([outChannels] lanes); [first]: the input position of its first sample.
    private var lanes = Array(outChannels) { FloatArray(0) }
    private var kept = 0
    private var first = 0L
    /** Input samples taken since the start, and the next output one's place among them. */
    private var taken = 0L
    private var pos = 0L
    private var frac = 0

    init {
        require(input.rate > 0 && input.channels > 0 && outRate > 0 && outChannels in 1..2)
        val g = gcd(input.rate, outRate)
        step = input.rate / g
        phases = outRate / g
        resampler = step != phases
        // Fewer samples out than in: the cut follows the output's, and the filter gets longer.
        val scale = minOf(1.0, outRate.toDouble() / input.rate)
        half = if (resampler) ceil(HALF / scale).toInt() else 0
        kernels = if (resampler) kernels(minOf(phases, MAX_KERNELS), half, scale) else emptyArray()
        reset()
    }

    /** Starts anew (a seek): nothing of the sound before stays. */
    fun reset() {
        // Silence before the first sample: the first output is right on it.
        kept = (half - 1).coerceAtLeast(0)
        first = -kept.toLong()
        lanes = Array(outChannels) { FloatArray(kept + 4096) }
        taken = 0
        pos = 0
        frac = 0
    }

    /** How long after (µs; before: negative) the next block's first sample the next output one is heard. */
    fun leadUs(): Long = ((pos - taken + frac.toDouble() / phases) * 1_000_000 / input.rate).let(Math::round)

    /** The [data] left in the buffer, converted, but the last samples, which wait for the ones after them. */
    fun convert(data: ByteBuffer): ShortArray {
        val b = data.order(ByteOrder.LITTLE_ENDIAN)
        val n = b.remaining() / (input.channels * input.encoding.bytes)
        room(n)
        val frame = FloatArray(input.channels)
        for (i in 0 until n) {
            for (c in frame.indices) frame[c] = sample(b)
            for (o in lanes.indices) {
                val gains = mix[o]
                var v = 0f
                for (c in frame.indices) v += gains[c] * frame[c]
                lanes[o][kept + i] = v
            }
        }
        b.position(b.limit())
        kept += n
        taken += n
        return produce()
    }

    /** The last samples, once the sound ended (silence after them). */
    fun flush(): ShortArray {
        if (!resampler) return ShortArray(0)
        room(half)
        for (l in lanes) l.fill(0f, kept, kept + half)
        kept += half
        return produce()
    }

    private fun sample(b: ByteBuffer): Float = when (input.encoding) {
        PcmEncoding.Pcm8 -> ((b.get().toInt() and 0xFF) - 128) * 256f
        PcmEncoding.Pcm16 -> b.short.toFloat()
        PcmEncoding.Pcm24 -> {
            val low = b.short.toInt() and 0xFFFF
            ((b.get().toInt() shl 16) or low) / 256f
        }
        PcmEncoding.Pcm32 -> b.int / 65_536f
        PcmEncoding.Float -> b.float * 32_768f
    }

    /** Room for [n] more input samples; the ones no output needs any more go. */
    private fun room(n: Int) {
        val need = if (resampler) pos - half + 1 else pos
        val gone = (need - first).coerceIn(0, kept.toLong()).toInt()
        val size = kept - gone + n
        lanes = Array(lanes.size) { o ->
            val from = lanes[o]
            val to = if (from.size >= size) from else FloatArray(size * 2)
            from.copyInto(to, 0, gone, kept)
            to
        }
        kept -= gone
        first += gone
    }

    private fun produce(): ShortArray {
        // Every output whose input samples are all there, and none past the last one taken.
        val end = minOf(taken, first + kept - half)
        if (pos >= end) return ShortArray(0)
        val count = if (resampler) (((end - pos) * phases - frac + step - 1) / step).toInt() else (end - pos).toInt()
        val out = ShortArray(count * outChannels)
        var o = 0
        repeat(count) {
            val at = (pos - first).toInt()
            if (!resampler) {
                for (l in lanes) out[o++] = to16(l[at])
                pos++
            } else {
                val k = kernels[(frac.toLong() * kernels.size / phases).toInt()]
                val from = at - half + 1
                for (l in lanes) {
                    var v = 0f
                    for (j in k.indices) v += k[j] * l[from + j]
                    out[o++] = to16(v)
                }
                frac += step
                pos += frac / phases
                frac %= phases
            }
        }
        return out
    }

    private companion object {
        /** Input samples on each side of an output one (more when the rate goes down). */
        const val HALF = 32
        /** The part of the narrower band kept: about 19 kHz of a 44.1 kHz sound, everything folded back being cut. */
        const val ROLL_OFF = 0.93
        const val BETA = 6.76
        /** Positions between two samples computed at most: past it (odd rates), the nearest before, 1/2048 of a sample off. */
        const val MAX_KERNELS = 2048
        const val MINUS_3_DB = 0.70710677f

        fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

        /** Saturated: a peak past full scale is cut, never folded to the other side. */
        fun to16(v: Float): Short = if (v.isNaN()) 0 else v.roundToInt().coerceIn(-32_768, 32_767).toShort()

        fun kernels(count: Int, half: Int, scale: Double): Array<FloatArray> {
            val band = scale * ROLL_OFF
            val i0 = bessel(BETA)
            return Array(count) { p ->
                val at = p.toDouble() / count
                val k = DoubleArray(2 * half) { j ->
                    val t = (j - half + 1) - at
                    val x = t / half
                    if (abs(x) >= 1) 0.0
                    else band * (if (t == 0.0) 1.0 else sin(PI * band * t) / (PI * band * t)) * bessel(BETA * sqrt(1 - x * x)) / i0
                }
                // The same level whatever the position: a steady sound does not ripple.
                val sum = k.sum()
                FloatArray(k.size) { (k[it] / sum).toFloat() }
            }
        }

        /** The Kaiser window's I0. */
        fun bessel(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            var n = 1
            while (term > sum * 1e-12) {
                term *= (x / 2 / n) * (x / 2 / n)
                sum += term
                n++
            }
            return sum
        }

        /** What each output side takes of each input channel (Android's channel order). */
        fun downmix(input: Int, output: Int): Array<FloatArray> {
            val h = MINUS_3_DB
            val left: FloatArray
            val right: FloatArray
            when (input) {
                1 -> { left = floatArrayOf(1f); right = floatArrayOf(1f) }
                2 -> { left = floatArrayOf(1f, 0f); right = floatArrayOf(0f, 1f) }
                // Left, right, centre; then left and right, back left and right.
                3 -> { left = floatArrayOf(1f, 0f, h); right = floatArrayOf(0f, 1f, h) }
                4 -> { left = floatArrayOf(1f, 0f, h, 0f); right = floatArrayOf(0f, 1f, 0f, h) }
                5 -> { left = floatArrayOf(1f, 0f, h, h, 0f); right = floatArrayOf(0f, 1f, h, 0f, h) }
                // Left, right, centre, low frequencies, then the surrounds.
                6 -> { left = floatArrayOf(1f, 0f, h, 0f, h, 0f); right = floatArrayOf(0f, 1f, h, 0f, 0f, h) }
                7 -> { left = floatArrayOf(1f, 0f, h, 0f, h, h, 0f); right = floatArrayOf(0f, 1f, h, 0f, h, 0f, h) }
                else -> {
                    left = FloatArray(input).also { it[0] = 1f; it[2] = h; it[4] = h; it[6] = h }
                    right = FloatArray(input).also { it[1] = 1f; it[2] = h; it[5] = h; it[7] = h }
                }
            }
            val sides = if (output == 2) arrayOf(left, right) else arrayOf(FloatArray(input) { (left[it] + right[it]) / 2 })
            val loudest = sides.maxOf { it.sum() }
            if (loudest > 1f) for (s in sides) for (i in s.indices) s[i] /= loudest
            return sides
        }
    }
}
