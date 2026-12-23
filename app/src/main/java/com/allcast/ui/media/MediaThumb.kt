package com.allcast.ui.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.data.Thumbnails
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.cs

/** Where thumbnails come from (MainViewModel.thumbnails, provided by the gallery). */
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
        // Another item starts afresh: the picture of the one before never stands for it while its own is made.
        val b = key(item.uri, item.modified, thumbnails, sizePx) {
            produceState(thumbnails?.cached(item, sizePx)) {
                value = value ?: thumbnails?.load(item, sizePx)
            }.value
        }
        if (b != null) {
            Image(b.asImageBitmap(), contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Box(Modifier.fillMaxSize().background(cs.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                val glyph = when (item.type) {
                    MediaType.Photo -> Sym.Image
                    MediaType.Video -> Sym.Movie
                }
                Symbol(glyph, size = glyphSize, filled = true, tint = cs.onSurfaceVariant, description = null)
            }
        }
    }
}
