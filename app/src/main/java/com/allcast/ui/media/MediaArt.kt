package com.allcast.ui.media

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.Sym
import com.allcast.util.S
import kotlin.math.max

/**
 * The mockup's placeholder pictures (design/maquette/Medias.dc.html, Recherche.dc.html): flat drawings in a 100 × 100
 * box, the same colours in light and dark, drawn cropped to fill like a photo (`xMidYMid slice`). They stand in for
 * the demo items' thumbnails until the gallery reads the phone's own media.
 */
class MediaArt private constructor(private val parts: List<Part>) {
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
        private fun art(bg: Long, block: Builder.() -> Unit) = MediaArt(Builder(bg).apply(block).parts)

        private val Tree = art(0xFF22394A) {
            rect(0, 84, 100, 16, 0xFF1B2E3B)
            path("M50 18L30 46h8L24 66h10L18 86h64L66 66h10L62 46h8z", 0xFF2F7A4E)
            rect(46, 84, 8, 8, 0xFF6B4A2F)
            path("M50 10l2.4 5 5.4.6-4 3.7 1.1 5.4L50 22l-4.9 2.7 1.1-5.4-4-3.7 5.4-.6z", 0xFFFFD166)
            circle(44, 40, 2.6, 0xFFE0565B); circle(56, 54, 2.6, 0xFFFFD166); circle(40, 62, 2.6, 0xFFFFD166)
            circle(60, 72, 2.6, 0xFFE0565B); circle(34, 78, 2.6, 0xFF7FB3E8)
            rect(70, 76, 14, 10, 0xFFE0565B); rect(76, 76, 2, 10, 0xFFFFD166)
        }

        private val Cat = art(0xFFE9DCCB) {
            rect(0, 80, 100, 20, 0xFFD6C2AA)
            ellipse(54, 74, 24, 14, 0xFF4A3F3A); circle(40, 52, 15, 0xFF4A3F3A)
            path("M28 46l-2-16 12 9zm24 0l2-16-12 9z", 0xFF4A3F3A)
            circle(35, 52, 2.4, 0xFFF2C94C); circle(45, 52, 2.4, 0xFFF2C94C)
            line("M76 78q14-2 12-16", 0xFF4A3F3A, 5, round = true)
        }

        private val Cake = art(0xFFF7D6E0) {
            rect(0, 74, 100, 26, 0xFFE8B4C4)
            rect(24, 50, 52, 28, 0xFFFFF3E6, r = 4)
            path("M24 56q6 6 13 0t13 0 13 0 13 0v-4a4 4 0 0 0-4-4H28a4 4 0 0 0-4 4z", 0xFFF29CB6)
            rect(36, 34, 4, 14, 0xFF7FB3E8, r = 1.5); rect(48, 32, 4, 16, 0xFF9ED3A0, r = 1.5); rect(60, 34, 4, 14, 0xFF7FB3E8, r = 1.5)
            path("M38 27q-3 4 0 6 3-2 0-6zm12-2q-3 4 0 6 3-2 0-6zm12 2q-3 4 0 6 3-2 0-6z", 0xFFFFC24D)
        }

        private val City = art(0xFF23284A) {
            circle(78, 20, 8, 0xFFF4E3A1); circle(82, 17, 7, 0xFF23284A)
            rect(4, 46, 18, 54, 0xFF3A4170); rect(24, 30, 16, 70, 0xFF2E3560)
            rect(42, 52, 20, 48, 0xFF3A4170); rect(64, 38, 14, 62, 0xFF2E3560); rect(80, 58, 18, 42, 0xFF3A4170)
            path(
                "M8 52h3v3H8zm6 0h3v3h-3zM8 60h3v3H8zm20-24h3v3h-3zm6 0h3v3h-3zm-6 8h3v3h-3zm6 8h3v3h-3zM46 58h3v3h-3zm7 0h3v3h-3zm-7 8h3v3h-3zm22-24h3v3h-3zm0 8h3v3h-3zm16 22h3v3h-3zm6 0h3v3h-3zM28 60h3v3h-3zm6 8h3v3h-3z",
                0xFFF6C94C,
            )
        }

        private val Sunset = art(0xFFF9B27A) {
            rect(0, 24, 100, 16, 0xFFF48C6A); rect(0, 40, 100, 16, 0xFFC85C74)
            circle(50, 58, 16, 0xFFFFD08A)
            rect(0, 58, 100, 42, 0xFF5A4B7A)
            line("M34 66h32M40 74h20M45 82h10", 0xFFF4A27A, 2, round = true)
        }

        private val Hills = art(0xFFF6E7C8) {
            circle(26, 30, 9, 0xFFF7B267)
            path("M0 62q25-16 50-6t50-8v52H0z", 0xFF7FB36B)
            path("M0 76q30-12 60-2t40-6v32H0z", 0xFF4E8A4A)
            path("M62 70l8-22 8 22zm12 4l7-18 7 18zm-58 6l7-20 7 20zm10 2l6-16 6 16z", 0xFF2F5D36)
        }

        private val Flowers = art(0xFFFDE7EE) {
            line("M30 100V58M52 100V46M72 100V62", 0xFF5E8C5A, 3)
            fun flower(cx: Int, cy: Int, c: Long) {
                circle(cx, cy - 6, 6, c); circle(cx - 6, cy, 6, c); circle(cx + 6, cy, 6, c); circle(cx, cy + 6, 6, c)
                circle(cx, cy, 4, 0xFFFFD166)
            }
            flower(30, 56, 0xFFF48FB1); flower(52, 44, 0xFFB39DDB); flower(72, 60, 0xFFFFB074)
        }

        private val Puppy = art(0xFFCFE8D8) {
            rect(0, 78, 100, 22, 0xFF9CC9A8)
            ellipse(50, 76, 22, 14, 0xFFC9935F); circle(50, 50, 16, 0xFFC9935F)
            ellipse(35, 52, 6, 12, 0xFF8A5A3B); ellipse(65, 52, 6, 12, 0xFF8A5A3B)
            ellipse(50, 58, 8, 6, 0xFFF1D3B0)
            circle(50, 55, 2.6, 0xFF3A2A20); circle(44, 47, 2, 0xFF3A2A20); circle(56, 47, 2, 0xFF3A2A20)
        }

        private val Lake = art(0xFFCFE3F5) {
            path("M-5 70L30 26 52 54 66 36 105 70z", 0xFF8EA7C9)
            path("M30 26l-8 10 5-2 3 4 4-5 4 3z", 0xFFFFFFFF); path("M66 36l-6 8 4-1 2 3 3-4 4 2z", 0xFFFFFFFF)
            path("M-5 78L22 50l20 22 18-14 45 20z", 0xFF5B6F9A)
            rect(0, 76, 100, 24, 0xFF7FB0D9)
            line("M8 84h22M50 90h30", 0xFFB5D4EE, 2, round = true)
        }

        private val Beach = art(0xFF9ED3F0) {
            circle(74, 26, 11, 0xFFFFD36E)
            rect(0, 50, 100, 22, 0xFF3A86C8)
            line("M0 56h100", 0xFF6FB0E3, 2)
            path("M0 70q12-5 25 0t25 0 25 0 25 0v30H0z", 0xFFF2D6A2)
            line("M28 72l2-24", 0xFF7A5A3A, 1.6)
            path("M14 49a17 12 0 0 1 32 0z", 0xFFE0565B)
            path("M22 49a9 12 0 0 1 16 0", 0xFFF6F1E7)
        }

        private val Vinyl = art(0xFF2B2320) {
            ring(50, 50, 34, 10, 0xFFE3A75B)
            circle(50, 50, 14, 0xFFF6E1C3)
            circle(50, 50, 4, 0xFF2B2320)
        }

        private val byKey = mapOf(
            "tree" to Tree, "cat" to Cat, "cake" to Cake, "city" to City, "sunset" to Sunset, "hills" to Hills,
            "flowers" to Flowers, "puppy" to Puppy, "lake" to Lake, "beach" to Beach, "vinyl" to Vinyl,
        )

        /** Pictures of the demo videos (DemoData), whose titles are real titles rather than picture keys. */
        private val demoVideos = mapOf(100L to Beach, 101L to Cake, 102L to Lake)

        /** The placeholder picture of a demo item, or null for a real item (or one without a picture). */
        fun of(item: MediaItem): MediaArt? =
            if (item.uri != null) null
            else byKey[item.title] ?: demoVideos[item.id] ?: if (item.type == MediaType.Audio) Vinyl else null
    }
}

/**
 * Thumbnail of a media item, filling its bounds (clip it with the tile's shape): the mockup's picture for the demo
 * items, otherwise a gradient of the item's two colours with its type's glyph.
 */
@Composable
fun MediaThumb(item: MediaItem, modifier: Modifier = Modifier, glyphSize: Dp = 24.dp) {
    val art = MediaArt.of(item)
    if (art != null) {
        Canvas(modifier.fillMaxSize()) { art.draw(this) }
    } else {
        val (a, b) = item.palette
        Box(
            modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(a), Color(b)))),
            contentAlignment = Alignment.Center,
        ) {
            val glyph = when (item.type) {
                MediaType.Photo -> Sym.Image
                MediaType.Video -> Sym.Movie
                MediaType.Audio -> Sym.MusicNote
            }
            Symbol(glyph, size = glyphSize, filled = true, tint = Color.White.copy(alpha = 0.9f), description = null)
        }
    }
}

/** What to call an item on screen: demo photos have a picture key for a title, so they are just « Photo ». */
fun MediaItem.displayTitle(): String =
    if (type == MediaType.Photo && uri == null) S(R.string.media_photo_title) else title

/** « TV du salon » for « TV du salon – Philips »: the device's name without its brand. */
fun Device.shortName(): String = name.substringBefore(" – ").trim().ifEmpty { name }

/**
 * The style with the whole line box kept, half the leading above and half below, as CSS lays a line out (Compose
 * trims the first line's top and the last line's bottom by default), so stacked texts take the mockup's heights.
 */
internal val TextStyle.box: TextStyle
    get() = copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
