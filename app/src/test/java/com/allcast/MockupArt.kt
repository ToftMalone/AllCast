package com.allcast

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import kotlin.math.max

/**
 * The mockup's placeholder picture: a flat drawing in a 100 × 100 box (the mountain lake of design/maquette), drawn
 * cropped to fill like a photo (`xMidYMid slice`). It stands in for the phone's screen in the session page's preview
 * in the screenshot tests ([MockupData.screenPicture]).
 */
class MockupArt private constructor(private val parts: List<Part>) {
    private sealed interface Part
    private class RectPart(val x: Float, val y: Float, val w: Float, val h: Float, val color: Color, val r: Float = 0f) : Part
    private class OvalPart(val cx: Float, val cy: Float, val rx: Float, val ry: Float, val color: Color) : Part
    private class RingPart(val cx: Float, val cy: Float, val r: Float, val width: Float, val color: Color) : Part
    private class PathPart(d: String, val color: Color, val stroke: Float = 0f, val round: Boolean = false) : Part {
        val path: Path by lazy { PathParser().parsePathString(d).toPath() }
    }

    private class Builder(bg: Long) {
        val parts = mutableListOf<Part>(RectPart(0f, 0f, 100f, 100f, Color(bg)))
        fun rect(x: Number, y: Number, w: Number, h: Number, c: Long, r: Number = 0) {
            parts += RectPart(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), Color(c), r.toFloat())
        }
        fun circle(cx: Number, cy: Number, r: Number, c: Long) = ellipse(cx, cy, r, r, c)
        fun ellipse(cx: Number, cy: Number, rx: Number, ry: Number, c: Long) {
            parts += OvalPart(cx.toFloat(), cy.toFloat(), rx.toFloat(), ry.toFloat(), Color(c))
        }
        fun ring(cx: Number, cy: Number, r: Number, width: Number, c: Long) {
            parts += RingPart(cx.toFloat(), cy.toFloat(), r.toFloat(), width.toFloat(), Color(c))
        }
        fun path(d: String, c: Long) { parts += PathPart(d, Color(c)) }
        fun line(d: String, c: Long, width: Number, round: Boolean = false) { parts += PathPart(d, Color(c), width.toFloat(), round) }
    }

    /** Draws the picture over the whole of [size], cropped to fill and centred. */
    fun draw(scope: DrawScope) = with(scope) {
        val s = max(size.width, size.height) / 100f
        clipRect {
            translate((size.width - 100f * s) / 2f, (size.height - 100f * s) / 2f) {
                scale(s, s, pivot = Offset.Zero) {
                    parts.forEach { p ->
                        when (p) {
                            is RectPart -> drawRoundRect(p.color, Offset(p.x, p.y), Size(p.w, p.h), CornerRadius(p.r))
                            is OvalPart -> drawOval(p.color, Offset(p.cx - p.rx, p.cy - p.ry), Size(2 * p.rx, 2 * p.ry))
                            is RingPart -> drawCircle(p.color, p.r, Offset(p.cx, p.cy), style = Stroke(p.width))
                            is PathPart ->
                                if (p.stroke > 0f) drawPath(p.path, p.color, style = Stroke(p.stroke, cap = if (p.round) StrokeCap.Round else StrokeCap.Butt))
                                else drawPath(p.path, p.color)
                        }
                    }
                }
            }
        }
    }

    companion object {
        private fun art(bg: Long, block: Builder.() -> Unit) = MockupArt(Builder(bg).apply(block).parts)

        val Lake = art(0xFFCFE3F5) {
            path("M-5 70L30 26 52 54 66 36 105 70z", 0xFF8EA7C9)
            path("M30 26l-8 10 5-2 3 4 4-5 4 3z", 0xFFFFFFFF); path("M66 36l-6 8 4-1 2 3 3-4 4 2z", 0xFFFFFFFF)
            path("M-5 78L22 50l20 22 18-14 45 20z", 0xFF5B6F9A)
            rect(0, 76, 100, 24, 0xFF7FB0D9)
            line("M8 84h22M50 90h30", 0xFFB5D4EE, 2, round = true)
        }
    }
}

/** The picture drawn into a [px] square bitmap (a thumbnail, or the session's preview). */
fun MockupArt.toBitmap(px: Int = 512): android.graphics.Bitmap {
    val image = androidx.compose.ui.graphics.ImageBitmap(px, px)
    androidx.compose.ui.graphics.drawscope.CanvasDrawScope().draw(
        androidx.compose.ui.unit.Density(1f),
        androidx.compose.ui.unit.LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(image),
        Size(px.toFloat(), px.toFloat()),
    ) { draw(this) }
    return image.asAndroidBitmap()
}
