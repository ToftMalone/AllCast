package com.allcast.capture.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin

/** The videos' sound turned into the protocol's: the arithmetic, on real samples. */
class PcmConverterTest {
    private fun bytes(samples: ShortArray): ByteBuffer =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach(::putShort); flip() }

    /** [seconds] of a [hz] tone at [level] (1: full scale), the same on each channel. */
    private fun tone(hz: Double, rate: Int, channels: Int, level: Double, seconds: Double = 0.5) =
        ShortArray((rate * seconds).toInt() * channels) { (32767 * level * sin(2 * PI * hz * (it / channels) / rate)).toInt().toShort() }

    private fun convert(c: PcmConverter, samples: ShortArray): ShortArray = c.convert(bytes(samples)) + c.flush()

    private fun lane(pcm: ShortArray, channels: Int, c: Int) = DoubleArray(pcm.size / channels) { pcm[it * channels + c].toDouble() }

    /** The level (1: full scale) and phase of [hz] in [x], away from its ends. */
    private fun measure(x: DoubleArray, hz: Double, rate: Int): Pair<Double, Double> {
        // Whole periods only.
        val from = rate / 20
        val n = ((x.size - 2 * from) * hz / rate).toInt() * rate / hz
        var re = 0.0
        var im = 0.0
        for (i in 0 until n.toInt()) {
            val a = 2 * PI * hz * (from + i) / rate
            re += x[from + i] * sin(a)
            im += x[from + i] * cos(a)
        }
        return hypot(re, im) * 2 / n / 32767 to kotlin.math.atan2(im, re)
    }

    /** What is left of [x] (dB, against the tone) once a [hz] tone of that [level] and in phase with the input's is taken away. */
    private fun errorDb(x: DoubleArray, hz: Double, rate: Int, level: Double): Double {
        var e = 0.0
        val from = rate / 20
        val n = x.size - 2 * from
        for (i in from until from + n) {
            val d = x[i] / 32767 - level * sin(2 * PI * hz * i / rate)
            e += d * d
        }
        return 10 * log10(e / n / (level * level / 2))
    }

    @Test fun theSameFormatGoesThroughUntouched() {
        val pcm = ShortArray(2_000) { (it * 7919).toShort() }
        val c = PcmConverter(PcmFormat(48_000, 2), 48_000, 2)
        assertEquals(0L, c.leadUs())
        assertArrayEquals(pcm, convert(c, pcm))
    }

    @Test fun aToneKeepsItsPitchLevelAndTime() {
        // Compared sample by sample with the tone computed at the other rate: a wrong pitch, level or delay shows.
        for ((from, to) in listOf(44_100 to 48_000, 48_000 to 44_100, 32_000 to 48_000, 96_000 to 44_100, 22_050 to 48_000, 8_000 to 44_100)) {
            for (hz in listOf(440.0, 1_000.0, 3_000.0)) {
                val out = convert(PcmConverter(PcmFormat(from, 2), to, 2), tone(hz, from, 2, 0.5))
                val expected = to / 2
                assertTrue("$from → $to: ${out.size / 2} samples", abs(out.size / 2 - expected) <= 1)
                for (side in 0..1) {
                    val x = lane(out, 2, side)
                    val db = errorDb(x, hz, to, 0.5)
                    assertTrue("$from → $to, $hz Hz: error $db dB", db < -60)
                }
            }
        }
    }

    @Test fun highTonesPassAndWhatDoesNotFitIsCut() {
        // 15 kHz is still there both ways.
        for ((from, to) in listOf(44_100 to 48_000, 48_000 to 44_100)) {
            val (level, _) = measure(lane(convert(PcmConverter(PcmFormat(from, 1), to, 1), tone(15_000.0, from, 1, 0.5)), 1, 0), 15_000.0, to)
            assertEquals(0.5, level, 0.005)
        }
        // 30 kHz of a 96 kHz sound would fold back to 14.1 kHz at 44.1 kHz: it is gone instead.
        val out = lane(convert(PcmConverter(PcmFormat(96_000, 1), 44_100, 1), tone(30_000.0, 96_000, 1, 0.9)), 1, 0)
        val left = out.drop(2_000).dropLast(2_000).maxOf { abs(it) } / 32767
        assertTrue("$left of full scale left", left < 0.001)
    }

    @Test fun theSameSoundWhateverTheBlocks() {
        val pcm = tone(997.0, 44_100, 2, 0.8, 0.2)
        val whole = convert(PcmConverter(PcmFormat(44_100, 2), 48_000, 2), pcm)
        val c = PcmConverter(PcmFormat(44_100, 2), 48_000, 2)
        val parts = ArrayList<Short>()
        var at = 0
        var n = 1
        while (at < pcm.size / 2) {
            val size = minOf(n, pcm.size / 2 - at)
            parts += c.convert(bytes(pcm.copyOfRange(at * 2, (at + size) * 2))).toList()
            at += size
            n = n * 37 % 1021 + 1
        }
        parts += c.flush().toList()
        assertArrayEquals(whole, parts.toShortArray())
    }

    @Test fun eachBlockSaysWhenItsSoundIsHeard() {
        // 44.1 → 48 kHz, 1024 samples at a time as an AAC decoder gives them: put where [leadUs] says, the blocks follow
        // one another without a gap, and the first sound is at its first sample.
        val c = PcmConverter(PcmFormat(44_100, 2), 48_000, 2)
        val pcm = tone(440.0, 44_100, 2, 0.5, 2.0)
        var out = 0L
        for (b in 0 until pcm.size / 2048) {
            val at = b * 1024 * 1_000_000L / 44_100 + c.leadUs()
            assertEquals(out * 1_000_000.0 / 48_000, at.toDouble(), 2.0)
            out += c.convert(bytes(pcm.copyOfRange(b * 2048, (b + 1) * 2048))).size / 2
        }
        c.reset()
        assertEquals(0L, c.leadUs())
        assertArrayEquals(convert(PcmConverter(PcmFormat(44_100, 2), 48_000, 2), pcm), convert(c, pcm))
    }

    @Test fun monoGoesToBothSides() {
        assertArrayEquals(shortArrayOf(5, 5, -7, -7), PcmConverter(PcmFormat(48_000, 1), 48_000, 2).convert(bytes(shortArrayOf(5, -7))))
        assertArrayEquals(shortArrayOf(150), PcmConverter(PcmFormat(48_000, 2), 48_000, 1).convert(bytes(shortArrayOf(100, 200))))
    }

    @Test fun surroundIsMixedDownWithoutClipping() {
        fun mix(vararg s: Int) = PcmConverter(PcmFormat(48_000, s.size), 48_000, 2).convert(bytes(ShortArray(s.size) { s[it].toShort() })).toList().map { it.toInt() }
        val sum = 1 + 2 * 0.70710678
        // Left, right, centre, low frequencies, back left, back right.
        assertEquals(listOf((10_000 / sum).toInt(), 0), mix(10_000, 0, 0, 0, 0, 0))
        assertEquals(listOf(2929, 2929), mix(0, 0, 10_000, 0, 0, 0))
        assertEquals("no low frequencies", listOf(0, 0), mix(0, 0, 0, 10_000, 0, 0))
        assertEquals(listOf(2929, 0), mix(0, 0, 0, 0, 10_000, 0))
        assertEquals(listOf(0, 2929), mix(0, 0, 0, 0, 0, 10_000))
        // Everything at full scale: full scale, not beyond.
        assertEquals(listOf(32_767, 32_767), mix(32_767, 32_767, 32_767, 32_767, 32_767, 32_767))
        assertEquals(listOf(-32_768, -32_768), mix(-32_768, -32_768, -32_768, 0, -32_768, -32_768, -32_768, -32_768))
        for (n in 3..12) assertEquals(2, mix(*IntArray(n)).size)
    }

    @Test fun peaksAreCutNeverFolded() {
        // A full-scale square wave rings past full scale through any filter.
        val square = ShortArray(4_410) { if (it / 22 % 2 == 0) 32_767 else -32_768 }
        val out = convert(PcmConverter(PcmFormat(44_100, 1), 48_000, 1), square)
        for (i in 100 until out.size - 100) {
            val phase = (i * 44_100.0 / 48_000) % 44
            // Away from its edges, the sign is the wave's.
            if (phase in 3.0..19.0) assertTrue("sample $i: ${out[i]}", out[i] > 20_000)
            if (phase in 25.0..41.0) assertTrue("sample $i: ${out[i]}", out[i] < -20_000)
        }
        val loud = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(1.5f).putFloat(-3f).putFloat(Float.NaN).apply { flip() }
        assertArrayEquals(shortArrayOf(32_767, -32_768, 0), PcmConverter(PcmFormat(48_000, 1, PcmEncoding.Float), 48_000, 1).convert(loud))
    }

    @Test fun everyWayToWriteASample() {
        fun one(e: PcmEncoding, put: ByteBuffer.() -> Unit) =
            PcmConverter(PcmFormat(48_000, 1, e), 48_000, 1).convert(ByteBuffer.allocate(e.bytes).order(ByteOrder.LITTLE_ENDIAN).apply { put(); flip() }).single().toInt()
        assertEquals(-16_384, one(PcmEncoding.Float) { putFloat(-0.5f) })
        assertEquals(-16_384, one(PcmEncoding.Pcm32) { putInt(-0x40000000) })
        assertEquals(-16_384, one(PcmEncoding.Pcm24) { put(0).put(0).put(0xC0.toByte()) })
        assertEquals(0x1234, one(PcmEncoding.Pcm24) { put(0).put(0x34).put(0x12) })
        assertEquals(-16_384, one(PcmEncoding.Pcm8) { put(64) })
        assertEquals(0, one(PcmEncoding.Pcm8) { put(128.toByte()) })
    }

    @Test fun oddRatesToo() {
        val out = convert(PcmConverter(PcmFormat(47_997, 1), 48_000, 1), tone(1_000.0, 47_997, 1, 0.5))
        assertTrue(errorDb(lane(out, 1, 0), 1_000.0, 48_000, 0.5) < -55)
    }
}
