package com.allcast.ui.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.Sym

/** The mockup's illustrations of Recherche's demo results (DemoData.searchMedia), drawn in a 100 × 100 box. */
private enum class DemoArt { Flowers, Cake, Vinyl }

private fun demoArt(item: MediaItem): DemoArt? = when (item.id) {
    300L -> DemoArt.Flowers
    301L -> DemoArt.Cake
    302L -> DemoArt.Vinyl
    else -> null
}

/**
 * Thumbnail of a media in a search result (44 dp, r14): the mockup's illustration for its demo items, otherwise the
 * item's two demo colours with the glyph of its type.
 */
@Composable
fun MediaThumb(item: MediaItem, modifier: Modifier = Modifier, size: Dp = 44.dp, radius: Dp = 14.dp) {
    val art = demoArt(item)
    val shape = RoundedCornerShape(radius)
    if (art != null) {
        Canvas(modifier.size(size).clip(shape)) {
            val u = this.size.minDimension / 100f
            withTransform({ scale(u, u, Offset.Zero) }) {
                when (art) {
                    DemoArt.Flowers -> flowers()
                    DemoArt.Cake -> cake()
                    DemoArt.Vinyl -> vinyl()
                }
            }
        }
    } else {
        val (a, b) = item.palette
        Box(
            modifier.size(size).clip(shape).background(Brush.linearGradient(listOf(Color(a), Color(b)))),
            contentAlignment = Alignment.Center,
        ) {
            val glyph = when (item.type) {
                MediaType.Photo -> Sym.Image
                MediaType.Video -> Sym.Movie
                MediaType.Audio -> Sym.MusicNote
            }
            Symbol(glyph, size = size / 2, filled = true, tint = Color.White.copy(alpha = 0.9f), description = null)
        }
    }
}

private fun path(d: String): Path = PathParser().parsePathString(d).toPath()

private val CakeDrip = path("M24 56q6 6 13 0t13 0 13 0 13 0v-4a4 4 0 0 0-4-4H28a4 4 0 0 0-4 4z")
private val CakeFlames = path("M38 27q-3 4 0 6 3-2 0-6zm12-2q-3 4 0 6 3-2 0-6zm12 2q-3 4 0 6 3-2 0-6z")

private fun DrawScope.flowers() {
    drawRect(Color(0xFFFDE7EE), size = Size(100f, 100f))
    val stem = Color(0xFF5E8C5A)
    for ((x, top) in listOf(30f to 58f, 52f to 46f, 72f to 62f)) drawLine(stem, Offset(x, 100f), Offset(x, top), strokeWidth = 3f)
    fun flower(cx: Float, cy: Float, petals: Color) {
        for ((dx, dy) in listOf(0f to -6f, -6f to 0f, 6f to 0f, 0f to 6f)) drawCircle(petals, 6f, Offset(cx + dx, cy + dy))
        drawCircle(Color(0xFFFFD166), 4f, Offset(cx, cy))
    }
    flower(30f, 56f, Color(0xFFF48FB1))
    flower(52f, 44f, Color(0xFFB39DDB))
    flower(72f, 60f, Color(0xFFFFB074))
}

private fun DrawScope.cake() {
    drawRect(Color(0xFFF7D6E0), size = Size(100f, 100f))
    drawRect(Color(0xFFE8B4C4), Offset(0f, 74f), Size(100f, 26f))
    drawRoundRect(Color(0xFFFFF3E6), Offset(24f, 50f), Size(52f, 28f), CornerRadius(4f))
    drawPath(CakeDrip, Color(0xFFF29CB6))
    for ((x, y, h, c) in listOf(
        Candle(36f, 34f, 14f, Color(0xFF7FB3E8)),
        Candle(48f, 32f, 16f, Color(0xFF9ED3A0)),
        Candle(60f, 34f, 14f, Color(0xFF7FB3E8)),
    )) drawRoundRect(c, Offset(x, y), Size(4f, h), CornerRadius(1.5f))
    drawPath(CakeFlames, Color(0xFFFFC24D))
}

private data class Candle(val x: Float, val y: Float, val h: Float, val color: Color)

private fun DrawScope.vinyl() {
    val bg = Color(0xFF2B2320)
    drawRect(bg, size = Size(100f, 100f))
    val c = Offset(50f, 50f)
    drawCircle(Color(0xFFE3A75B), 34f, c, style = Stroke(10f))
    drawCircle(Color(0xFFF6E1C3), 14f, c)
    drawCircle(bg, 4f, c)
}
