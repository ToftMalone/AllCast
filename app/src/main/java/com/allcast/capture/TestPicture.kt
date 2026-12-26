package com.allcast.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.core.graphics.createBitmap
import com.allcast.R
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * The picture of « Tester ma TV »: made by Allcast, nothing of the phone in it, and as heavy for the encoder and the link
 * as real content. Two grainy layers slide over one another at different speeds (no single motion predicts the picture,
 * so it costs its whole bitrate, as a film or a game does), discs cross it, and a plate says that Allcast runs a test. Its
 * light never jumps: no flash.
 *
 * Drawn on a hardware canvas in a cast (three textured fills and a few shapes) and on a bitmap in the tests.
 */
internal class TestPicture(context: Context, private val width: Int, private val height: Int) {
    private val u = height / 1080f
    private val words = context.getString(R.string.tv_test_picture)

    private val back = layer(FAR, seed = 7, alpha = 255)
    private val front = layer(NEAR, seed = 11, alpha = 150)
    private val shift = Matrix()

    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val plate = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PLATE }
    private val title = text(context, R.font.google_sans_flex, 72 * u, 0xFFFFFFFF.toInt())
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    /** The picture [t] ms after the test began. */
    fun draw(canvas: Canvas, t: Long) {
        slide(canvas, back, t * 0.11f * u, t * 0.035f * u, 1.6f)
        slide(canvas, front, -t * 0.19f * u, t * 0.06f * u, 1f)
        for (i in 0 until DISCS) {
            val phase = i / DISCS.toFloat()
            disc.color = COLOURS[i % COLOURS.size]
            canvas.drawCircle(
                width * (0.5f + 0.46f * wave(t, 5_300L + 700 * i, phase)),
                height * (0.5f + 0.42f * wave(t, 4_100L + 900 * i, phase * 2)),
                (54 + 14 * (i % 4)) * u,
                disc,
            )
        }
        val cx = width / 2f
        val cy = height / 2f
        val half = maxOf(520 * u, title.measureText(words) / 2 + 90 * u)
        box.set(cx - half, cy - 150 * u, cx + half, cy + 150 * u)
        canvas.drawRoundRect(box, 56 * u, 56 * u, plate)
        canvas.drawText(words, cx, cy + 14 * u, title)
        // A mark that goes back and forth: a frozen or jerky picture shows at once.
        bar.color = TRACK
        val left = cx - half + 90 * u
        val right = cx + half - 90 * u
        canvas.drawRoundRect(left, cy + 84 * u, right, cy + 94 * u, 5 * u, 5 * u, bar)
        bar.color = COLOURS[0]
        canvas.drawCircle(left + (right - left) * (0.5f + 0.5f * wave(t, 2_400, 0f)), cy + 89 * u, 14 * u, bar)
    }

    private fun slide(canvas: Canvas, paint: Paint, dx: Float, dy: Float, scale: Float) {
        shift.setScale(scale * u, scale * u)
        shift.postTranslate(dx, dy)
        paint.shader.setLocalMatrix(shift)
        // Set again: a hardware canvas reads the shader's matrix when the paint takes it.
        paint.shader = paint.shader
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }

    /** A tile of soft patches of the palette [colours] with grain on them, the same at each test. */
    private fun layer(colours: IntArray, seed: Int, alpha: Int): Paint {
        val random = Random(seed)
        val cells = IntArray(CELLS * CELLS) { colours[random.nextInt(colours.size)] }
        val pixels = IntArray(TILE * TILE)
        for (y in 0 until TILE) for (x in 0 until TILE) {
            // Between the four patches around it, wrapping: the tile repeats with no seam.
            val fx = x * CELLS / TILE.toFloat()
            val fy = y * CELLS / TILE.toFloat()
            val x0 = fx.toInt(); val y0 = fy.toInt()
            val ax = smooth(fx - x0); val ay = smooth(fy - y0)
            val a = cells[y0 * CELLS + x0]
            val b = cells[y0 * CELLS + (x0 + 1) % CELLS]
            val c = cells[(y0 + 1) % CELLS * CELLS + x0]
            val d = cells[(y0 + 1) % CELLS * CELLS + (x0 + 1) % CELLS]
            val grain = random.nextInt(-GRAIN, GRAIN + 1)
            var out = 0xFF shl 24
            for (s in intArrayOf(16, 8, 0)) {
                fun ch(v: Int) = (v ushr s and 0xFF).toFloat()
                val v = (ch(a) * (1 - ax) + ch(b) * ax) * (1 - ay) + (ch(c) * (1 - ax) + ch(d) * ax) * ay
                out = out or ((v.roundToInt() + grain).coerceIn(0, 255) shl s)
            }
            pixels[y * TILE + x] = out
        }
        val tile = createBitmap(TILE, TILE)
        tile.setPixels(pixels, 0, TILE, 0, 0, TILE, TILE)
        return Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            this.alpha = alpha
        }
    }

    private fun smooth(v: Float) = v * v * (3 - 2 * v)

    private fun wave(t: Long, periodMs: Long, phase: Float): Float = sin(2 * PI * ((t % periodMs) / periodMs.toDouble() + phase)).toFloat()

    private fun text(context: Context, font: Int, size: Float, argb: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = runCatching { context.resources.getFont(font) }.getOrDefault(Typeface.DEFAULT)
        fontVariationSettings = "'wght' 500"
        textSize = size
        textAlign = Paint.Align.CENTER
        color = argb
    }

    companion object {
        private const val TILE = 512
        private const val CELLS = 8
        /** How far the grain goes from the patch's colour (of 255). */
        private const val GRAIN = 34
        private const val DISCS = 9
        // The TV's picture, the same in every theme: Allcast's protocol colours on a dark ground.
        private val FAR = intArrayOf(0xFF1B2A4E.toInt(), 0xFF33265C.toInt(), 0xFF0F4848.toInt(), 0xFF4A2A3C.toInt())
        private val NEAR = intArrayOf(0xFF5B78C4.toInt(), 0xFF7A66CC.toInt(), 0xFF2E8C8C.toInt(), 0xFFB06A80.toInt(), 0xFF20304F.toInt())
        private val COLOURS = intArrayOf(0xFFB1C5FF.toInt(), 0xFFCBBEFF.toInt(), 0xFF80D5D4.toInt(), 0xFFFFB1C1.toInt(), 0xFFF8BD49.toInt())
        private const val PLATE = 0xF0120E1C.toInt()
        private const val TRACK = 0xFF3A3350.toInt()
    }
}
