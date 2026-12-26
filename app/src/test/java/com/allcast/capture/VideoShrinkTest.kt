package com.allcast.capture

import com.allcast.capture.media.areaShrink
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A video's picture shrunk by the relay: what the phone's GPU does with the shader's own lines, done here on grey
 * pictures and compared with the photos' exact average (areaShrink).
 */
class VideoShrinkTest {
    /** A grey picture, its rows top first. */
    private class Grey(val w: Int, val h: Int, val px: FloatArray = FloatArray(w * h)) {
        constructor(w: Int, h: Int, at: (Int, Int) -> Int) : this(w, h, FloatArray(w * h) { at(it % w, it / w).toFloat() })

        /** GL_LINEAR at ([u], [v]), clamped to the edge; v goes down the rows, as in a decoder's buffer. */
        fun linear(u: Float, v: Float): Float {
            val x = u * w - .5f; val y = v * h - .5f
            val x0 = floor(x).toInt(); val y0 = floor(y).toInt()
            fun at(x: Int, y: Int) = px[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
            val top = at(x0, y0) * (1 - (x - x0)) + at(x0 + 1, y0) * (x - x0)
            val low = at(x0, y0 + 1) * (1 - (x - x0)) + at(x0 + 1, y0 + 1) * (x - x0)
            return top * (1 - (y - y0)) + low * (y - y0)
        }

        fun mean() = px.average()
        /** How far from their mean its pixels are: 0 for a flat grey. */
        fun grain() = mean().let { m -> sqrt(px.sumOf { (it - m) * (it - m) } / px.size) }
        fun off(o: Grey): Double = sqrt(px.indices.sumOf { ((px[it] - o.px[it]) * (px[it] - o.px[it])).toDouble() } / px.size)

        /** The mean of all that each pixel covers, as a photo is shrunk. */
        fun exact(tw: Int, th: Int): Grey {
            val out = areaShrink(w, h, tw, th) { y, into -> for (x in 0 until w) into[x] = 0xFF000000.toInt() or (px[y * w + x].toInt() * 0x010101) }
            return Grey(tw, th, FloatArray(tw * th) { (out[it] and 0xFF).toFloat() })
        }
    }

    /** The places the shader for [n] reads (parts of the footprint along the width and the height) and what it multiplies their sum by. */
    private fun shader(n: Int): Pair<List<Pair<Float, Float>>, Float> {
        // The plain one: the middle, as it is.
        if (n == 1) return listOf(0f to 0f) to 1f
        val src = VideoShrink.fragment(n)
        val reads = Regex("""texture2D\(sTex, vTex \+ \((\S+)\) \* uAcross \+ \((\S+)\) \* uUp\)""").findAll(src)
            .map { it.groupValues[1].toFloat() to it.groupValues[2].toFloat() }.toList()
        return reads to Regex("""gl_FragColor = sum \* (\S+);""").find(src)!!.groupValues[1].toFloat()
    }

    /** [crop] of the picture in [buffer], [w] × [h] once upright, drawn [tw] × [th] with [n] places each way. */
    private fun drawn(buffer: Grey, matrix: FloatArray, w: Int, h: Int, tw: Int, th: Int, n: Int = places(w, h, tw, th), crop: NormRect = NormRect.FULL): Grey {
        val (reads, share) = shader(n)
        val f = VideoShrink.footprint(matrix, crop, tw, th, FloatArray(4))
        val quad = CropMath.texCoords(crop)
        return Grey(tw, th, FloatArray(tw * th) { i ->
            // The middle of the pixel in the quad (GL counts the rows from the bottom), then in the texture.
            val x = quad[0] + (quad[2] - quad[0]) * (i % tw + .5f) / tw
            val y = quad[1] + (quad[5] - quad[1]) * (th - 1 - i / tw + .5f) / th
            val u = matrix[0] * x + matrix[4] * y + matrix[12]
            val v = matrix[1] * x + matrix[5] * y + matrix[13]
            var sum = 0f
            for ((a, b) in reads) sum += buffer.linear(u + a * f[0] + b * f[2], v + a * f[1] + b * f[3])
            sum * share
        })
    }

    private fun places(w: Int, h: Int, tw: Int, th: Int) = VideoShrink.places(w.toFloat(), h.toFloat(), tw, th)

    /** How many places each way a [w] × [h] video takes in a [fw] × [fh] frame. */
    private fun inFrame(w: Int, h: Int, fw: Int, fh: Int) = QualityPolicy.fit(w, h, fw, fh).let { places(w, h, it.width, it.height) }

    /** A decoder's buffer that holds the picture and nothing else: its first row on top. */
    private val upright = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)

    private fun noise(w: Int, h: Int) = Random(3).let { r -> Grey(w, h) { _, _ -> r.nextInt(256) } }
    private fun checkerboard(w: Int, h: Int) = Grey(w, h) { x, y -> if ((x + y) % 2 == 0) 255 else 0 }

    @Test fun aVideoIsReadAtOnePlaceUpToTwoToOneAndAtMorePastIt() {
        // As today: 4K in 1080 lines, 1080p in 720 or filmed upright in 1080, and what is not shrunk.
        assertEquals(1, inFrame(3840, 2160, 1920, 1080))
        assertEquals(1, inFrame(1920, 1080, 1280, 720))
        assertEquals(1, inFrame(1080, 1920, 1920, 1080))
        assertEquals(1, inFrame(3840, 2160, 3840, 2160))
        assertEquals(1, inFrame(640, 480, 1920, 1080))
        // Rounded to an even height: 2.002:1.
        assertEquals(1, inFrame(3840, 1606, 1920, 1080))
        // 4K: « Fluide » (3:1), upright in 1080 lines (3.56:1), upright in « Fluide » (5.33:1).
        assertEquals(2, inFrame(3840, 2160, 1280, 720))
        assertEquals(3, inFrame(2160, 3840, 1920, 1080))
        assertEquals(4, inFrame(2160, 3840, 1280, 720))
        // The preview read back (16:1), an 8K upright in 720 lines: no more than that.
        assertEquals(VideoShrink.MOST, places(3840, 2160, 240, 135))
        assertEquals(VideoShrink.MOST, inFrame(4320, 7680, 1280, 720))
        // Nothing to draw on.
        assertEquals(1, places(3840, 2160, 0, 0))
    }

    @Test fun thePlacesReadAreNeverMoreThanThePicturesOwnPixels() {
        for (lines in listOf(540, 720, 1080, 1440, 2160)) for (long in 1280..8192 step 32) for ((a, b) in listOf(16 to 9, 9 to 16, 4 to 3, 3 to 4, 1 to 1, 21 to 9)) {
            val w = if (a >= b) long else long * a / b
            val h = if (a >= b) long * b / a else long
            val r = QualityPolicy.fit(w, h, lines * 16 / 9, lines)
            val n = places(w, h, r.width, r.height)
            // But for the rounding of the frame's sides.
            if (n > 1) assertTrue("$w×$h in $r: $n", n * n * r.width.toLong() * r.height <= 1.02 * w * h)
        }
    }

    @Test fun theShaderReadsEachPlaceOnceSpreadEvenlyAndGivesTheirMean() {
        for (n in 2..VideoShrink.MOST) {
            val (reads, share) = shader(n)
            assertEquals(n * n, reads.toSet().size)
            assertEquals(1f, share * reads.size, 1e-6f)
            // Around the middle, one step apart, half a step inside what the pixel covers: none of its neighbour's.
            val along = reads.map { it.first }.distinct().sorted()
            assertArrayEquals(FloatArray(n) { (2 * it + 1 - n) / (2f * n) }, along.toFloatArray(), 1e-6f)
            assertEquals(along, reads.map { it.second }.distinct().sorted())
            // Its numbers are written as GLSL takes them.
            assertFalse(VideoShrink.fragment(n).contains(Regex("NaN|Inf|[0-9]E|[0-9],[0-9]")))
        }
    }

    /** What the relay draws of [src] at [tw] × [th] against the exact average, and against one place read for each pixel (as before). */
    private fun check(name: String, src: Grey, tw: Int, th: Int, grain: Double) {
        val exact = src.exact(tw, th)
        val now = drawn(src, upright, src.w, src.h, tw, th)
        val before = drawn(src, upright, src.w, src.h, tw, th, n = 1)
        assertEquals("$name: mean", exact.mean(), now.mean(), 0.5)
        assertTrue("$name: grain ${now.grain()}, ${exact.grain()} for the exact average", now.grain() <= exact.grain() * grain + 1)
        assertTrue("$name: off by ${now.off(exact)}, ${before.off(exact)} before", now.off(exact) * 5 < before.off(exact))
    }

    @Test fun aPictureShrunkPastTwoToOneHasNoMoreGrainThanItsExactAverage() {
        // A 4K video filmed upright in 1080 lines, at a quarter of its size.
        assertEquals(ContentRect(164, 0, 152, 270), QualityPolicy.fit(540, 960, 480, 270))
        check("noise at 3.56:1", noise(540, 960), 152, 270, 1.05)
        check("checkerboard at 3.56:1", checkerboard(540, 960), 152, 270, 1.05)
        // A 4K video in « Fluide »: three pixels of a checkerboard never even out, two places leave a little more.
        check("noise at 3:1", noise(960, 540), 320, 180, 1.05)
        check("checkerboard at 3:1", checkerboard(960, 540), 320, 180, 2.3)
        // Upright in « Fluide ».
        check("noise at 5.33:1", noise(540, 960), 102, 180, 1.1)
        check("checkerboard at 5.33:1", checkerboard(540, 960), 102, 180, 1.6)
    }

    @Test fun upToTwoToOneOnePlaceDoes() {
        for (src in listOf(noise(960, 540), checkerboard(960, 540))) {
            // Two pixels in two: the exact average already.
            val half = drawn(src, upright, 960, 540, 480, 270)
            assertTrue(half.off(src.exact(480, 270)) < 0.6)
            val exact = src.exact(640, 360)
            val now = drawn(src, upright, 960, 540, 640, 360)
            assertArrayEquals(drawn(src, upright, 960, 540, 640, 360, n = 1).px, now.px, 0f)
            assertEquals(exact.mean(), now.mean(), 0.5)
        }
        // At 1.5:1, a grain near the average's (a fifth more).
        val src = noise(960, 540)
        assertEquals(1.0, drawn(src, upright, 960, 540, 640, 360).grain() / src.exact(640, 360).grain(), 0.25)
    }

    @Test fun placesNearlyTwoPixelsApartWouldKeepAFinePattern() {
        val src = checkerboard(540, 960)
        val before = drawn(src, upright, 540, 960, 152, 270, n = 1).grain()
        assertTrue(drawn(src, upright, 540, 960, 152, 270, n = 2).grain() > before * 0.8)
        assertTrue(drawn(src, upright, 540, 960, 152, 270).grain() < before * 0.1)
    }

    @Test fun aVideoTurnedInItsBufferIsShrunkTheSameWay() {
        val src = noise(540, 960)
        val straight = drawn(src, upright, 540, 960, 152, 270)
        // Filmed upright: the buffer lies on its side (90° clockwise to stand), with rows added by the decoder, white.
        val turned = Grey(960, 544) { x, y -> if (y < 540) src.px[x * 540 + (539 - y)].toInt() else 255 }
        val v = 540f / 544
        val matrix = floatArrayOf(0f, -v, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, v, 0f, 1f)
        assertArrayEquals(straight.px, drawn(turned, matrix, 540, 960, 152, 270).px, 0.05f)
    }

    @Test fun aPartOfThePictureIsShrunkAsThatPartAlone() {
        val src = noise(960, 540)
        val part = Grey(480, 270) { x, y -> src.px[(y + 135) * 960 + x + 240].toInt() }
        val crop = NormRect(.25f, .25f, .75f, .75f)
        assertArrayEquals(drawn(part, upright, 480, 270, 160, 90).px, drawn(src, upright, 480, 270, 160, 90, crop = crop).px, 0.05f)
    }
}
