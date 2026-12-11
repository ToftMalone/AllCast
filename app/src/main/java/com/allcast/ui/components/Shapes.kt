package com.allcast.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.allcast.model.Protocol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The mockup's cookies: a pure sinusoidal radius modulation around the centre, `r(θ) = mid + amp · cos(n · (θ + 90°))`,
 * with one bump pointing straight up. Radius 1 = half the size.
 */
class CookieShape(private val n: Int, private val mid: Float, private val amp: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val path = Path()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val half = size.minDimension / 2f
        val steps = 270
        for (i in 0..steps) {
            // θ measured clockwise from 3 o'clock (screen coordinates); the bump of the cos term sits at θ = -90°, i.e. up.
            val theta = 2.0 * PI * i / steps
            val r = (mid + amp * cos(n * (theta + PI / 2))).toFloat() * half
            val x = cx + r * cos(theta).toFloat()
            val y = cy + r * sin(theta).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        return Outline.Generic(path)
    }

    companion object {
        val C9 = CookieShape(9, 0.912f, 0.087f)
        val C12 = CookieShape(12, 0.926f, 0.074f)
        val C7 = CookieShape(7, 0.881f, 0.118f)
    }
}

/** Union of four circles of radius 0.3 · size centred at (0.3 | 0.7, 0.3 | 0.7): the lobes sit on the diagonals. */
object Clover4Shape : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val s = size.minDimension
        val ox = (size.width - s) / 2f
        val oy = (size.height - s) / 2f
        val r = 0.3f * s
        val path = Path().apply { fillType = PathFillType.NonZero }
        for (cx in floatArrayOf(0.3f, 0.7f)) for (cy in floatArrayOf(0.3f, 0.7f)) {
            path.addOval(Rect(ox + cx * s - r, oy + cy * s - r, ox + cx * s + r, oy + cy * s + r))
        }
        return Outline.Generic(path)
    }
}

/** The expressive shapes of the Fondations board, with the rotation each one has on Main. */
enum class ShapeKind(val periodMs: Int, val reverse: Boolean) {
    Cookie9(30_000, false),
    Clover4(40_000, true),
    Cookie12(36_000, false),
    Cookie7(24_000, true),
    /** Square of 0.857 × size with r ≈ 0.355 × side, spinning, with a pulse ring behind it. */
    RoundedSquare(30_000, false),
    /** Static disc of 0.786 × size and a dashed ring spinning every 8 s. */
    Orbit(8_000, false),
}

/** Shape of a protocol on the board. */
val Protocol.shape: ShapeKind
    get() = when (this) {
        Protocol.GoogleCast -> ShapeKind.Cookie9
        Protocol.AirPlay -> ShapeKind.Clover4
        Protocol.Dlna -> ShapeKind.Cookie12
        Protocol.Miracast -> ShapeKind.Cookie7
        Protocol.Browser -> ShapeKind.Orbit
    }

/** Glyph of a protocol (FILL 1 except `language`, which is fill-agnostic). */
val Protocol.glyph: String
    get() = when (this) {
        Protocol.GoogleCast -> Sym.Cast
        Protocol.AirPlay -> Sym.Airplay
        Protocol.Dlna -> Sym.LiveTv
        Protocol.Miracast -> Sym.ConnectedTv
        Protocol.Browser -> Sym.Language
    }

/**
 * An expressive shape filled with [color], with [content] (usually a glyph) upright on top. Only the shape layer
 * rotates, by [periodMs] (and counter-clockwise when [reverse]); [animated] = false keeps it still.
 */
@Composable
fun ExpressiveShape(
    kind: ShapeKind,
    size: Dp,
    color: Color,
    modifier: Modifier = Modifier,
    animated: Boolean = true,
    periodMs: Int = kind.periodMs,
    reverse: Boolean = kind.reverse,
    content: @Composable BoxScope.() -> Unit = {},
) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        when (kind) {
            ShapeKind.Cookie9, ShapeKind.Cookie12, ShapeKind.Cookie7, ShapeKind.Clover4 -> {
                val shape: Shape = when (kind) {
                    ShapeKind.Cookie9 -> CookieShape.C9
                    ShapeKind.Cookie12 -> CookieShape.C12
                    ShapeKind.Cookie7 -> CookieShape.C7
                    else -> Clover4Shape
                }
                val layer = Modifier.size(size)
                Box(
                    (if (animated) layer.spinning(rememberSpin(periodMs, reverse)) else layer)
                        .clip(shape)
                        .background(color),
                )
            }
            ShapeKind.RoundedSquare -> {
                if (animated) PulseRing(color, size * (40f / 56f), periodMs = 2400)
                val side = size * 0.857f
                val layer = Modifier.size(side)
                Box(
                    (if (animated) layer.spinning(rememberSpin(periodMs, reverse)) else layer)
                        .clip(RoundedCornerShape(side * 0.355f))
                        .background(color),
                )
            }
            ShapeKind.Orbit -> {
                Box(Modifier.size(size * 0.786f).clip(RoundedCornerShape(50)).background(color))
                val ring = Modifier.size(size)
                Canvas(if (animated) ring.spinning(rememberSpin(periodMs, reverse)) else ring) {
                    val unit = this.size.minDimension / 56f
                    drawCircle(
                        color = color,
                        radius = 27f * unit,
                        style = Stroke(
                            width = 2f * unit,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f * unit, 4f * unit)),
                        ),
                    )
                }
            }
        }
        content()
    }
}

/** Default glyph size for a shape: 28 in 56, 32 in 72, 52 in 120. */
fun glyphSizeFor(size: Dp): Dp = if (size <= 60.dp) size * 0.5f else size * 0.44f

/**
 * A protocol's expressive shape in its accent, with [glyph] in on-accent. [kind] defaults to the protocol's shape.
 */
@Composable
fun ProtocolShape(
    protocol: Protocol,
    modifier: Modifier = Modifier,
    size: Dp = 56.dp,
    glyph: String = protocol.glyph,
    kind: ShapeKind = protocol.shape,
    glyphSize: Dp = if (kind == ShapeKind.Orbit && size <= 60.dp) size * (26f / 56f) else glyphSizeFor(size),
    animated: Boolean = true,
    periodMs: Int = kind.periodMs,
    reverse: Boolean = kind.reverse,
    color: Color = AllcastTheme.protocols[protocol].accent,
    glyphColor: Color = AllcastTheme.protocols[protocol].onAccent,
) {
    ExpressiveShape(kind, size, color, modifier, animated, periodMs, reverse) {
        Symbol(glyph, size = glyphSize, filled = glyph != Sym.Language, tint = glyphColor, description = null)
    }
}
