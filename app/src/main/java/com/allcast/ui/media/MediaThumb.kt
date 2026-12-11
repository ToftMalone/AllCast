package com.allcast.ui.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.data.Thumbnails
import com.allcast.model.Device
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.cs
import com.allcast.util.S

/** Where thumbnails come from (MainViewModel.thumbnails, provided by the shell). */
val LocalThumbnails = staticCompositionLocalOf<Thumbnails?> { null }

/**
 * Thumbnail of a media item, filling its bounds (clip it with the tile's shape), cropped to fill: the picture
 * MediaStore makes for it, loaded off the main thread, and meanwhile (or without one) its type's glyph on
 * `surfaceContainerHigh`.
 */
@Composable
fun MediaThumb(item: MediaItem, modifier: Modifier = Modifier, glyphSize: Dp = 24.dp) {
    val thumbnails = LocalThumbnails.current
    BoxWithConstraints(modifier.fillMaxSize()) {
        val sizePx = with(LocalDensity.current) { maxOf(maxWidth, maxHeight).roundToPx() }.coerceIn(96, 512)
        val bitmap by produceState(thumbnails?.cached(item, sizePx), item.id, item.uri, thumbnails, sizePx) {
            value = thumbnails?.cached(item, sizePx) ?: thumbnails?.load(item, sizePx)
        }
        val b = bitmap
        if (b != null) {
            Image(b.asImageBitmap(), contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Box(Modifier.fillMaxSize().background(cs.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                val glyph = when (item.type) {
                    MediaType.Photo -> Sym.Image
                    MediaType.Video -> Sym.Movie
                    MediaType.Audio -> Sym.MusicNote
                }
                Symbol(glyph, size = glyphSize, filled = true, tint = cs.onSurfaceVariant, description = null)
            }
        }
    }
}

/** What to call an item on screen: a photo's file name says little, so it is just « Photo ». */
fun MediaItem.displayTitle(): String =
    if (type == MediaType.Photo) S(R.string.media_photo_title) else title

/** « TV du salon » for « TV du salon – Philips »: the device's name without its brand. */
fun Device.shortName(): String = name.substringBefore(" – ").trim().ifEmpty { name }

/**
 * The style with the whole line box kept, half the leading above and half below, as CSS lays a line out (Compose
 * trims the first line's top and the last line's bottom by default), so stacked texts take the mockup's heights.
 */
internal val TextStyle.box: TextStyle
    get() = copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))
