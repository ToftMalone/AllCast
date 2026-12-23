package com.allcast.ui.media

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.allcast.FakeApp
import com.allcast.data.Thumbnails
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The bar's thumbnail when the item changes under it: never the picture of the one before. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = FakeApp::class)
class MediaThumbTest {
    @get:Rule
    val compose = createComposeRule()

    private fun plain(color: Int) = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun corner() = compose.onRoot().captureToImage().asAndroidBitmap().getPixel(3, 3)

    @Test fun anotherItemNeverShowsThePictureOfTheOneBefore() {
        val red = MediaItem(1, MediaType.Photo, "a", "", uri = "u1")
        val slow = CompletableDeferred<Bitmap?>()
        val thumbnails = object : Thumbnails {
            override fun cached(item: MediaItem, sizePx: Int) = if (item == red) plain(android.graphics.Color.RED) else null
            override suspend fun load(item: MediaItem, sizePx: Int) = slow.await()
        }
        var item by mutableStateOf(red)
        compose.setContent {
            CompositionLocalProvider(LocalThumbnails provides thumbnails) { Box(Modifier.size(48.dp)) { MediaThumb(item) } }
        }
        assertEquals(android.graphics.Color.RED, corner())
        // The same photo, turned in the phone's gallery: another picture as well.
        item = red.copy(modified = 5)
        compose.waitForIdle()
        assertNotEquals(android.graphics.Color.RED, corner())
        slow.complete(plain(android.graphics.Color.BLUE))
        compose.waitForIdle()
        assertEquals(android.graphics.Color.BLUE, corner())
    }
}
