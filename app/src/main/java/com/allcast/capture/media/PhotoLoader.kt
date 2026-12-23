package com.allcast.capture.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import com.allcast.capture.QualityPolicy
import com.allcast.model.MediaFailure
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Reads a chosen photo for the TV: whole, upright (its EXIF orientation), centred on black in the encoder's frame. An
 * animated image gives its first picture. Its [Result] details carry sizes and error names only, never a path.
 */
internal class PhotoLoader(private val source: (Uri) -> ImageDecoder.Source) {
    constructor(resolver: ContentResolver) : this({ ImageDecoder.createSource(resolver, it) })

    sealed interface Result {
        /** [detail]: its sizes, for the journal. */
        class Ok(val frame: Bitmap, val detail: String) : Result
        data class Failed(val why: MediaFailure, val detail: String) : Result
    }

    /** The photo at [uri] in a [frameW] × [frameH] picture (ARGB_8888, sRGB, opaque: the GL relay's texture). Blocking. */
    fun load(uri: Uri, frameW: Int, frameH: Int): Result = try {
        var size = 0 to 0
        val photo = ImageDecoder.decodeBitmap(source(uri)) { decoder, info, _ ->
            size = info.size.width to info.size.height
            // A texture needs a software bitmap.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val (w, h) = photoTarget(info.size.width, info.size.height, frameW, frameH)
            // Decoded smaller at once: a 200-megapixel photo never takes its full size in memory.
            decoder.setTargetSize(w, h)
        }
        try {
            val frame = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
            val place = QualityPolicy.fit(size.first, size.second, frameW, frameH)
            Canvas(frame).apply {
                drawColor(Color.BLACK)
                // The only step that enlarges a small photo, and only up to the frame.
                drawBitmap(
                    photo, null,
                    RectF(place.x.toFloat(), place.y.toFloat(), (place.x + place.width).toFloat(), (place.y + place.height).toFloat()),
                    Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
                )
            }
            Result.Ok(frame, "${size.first}×${size.second}, ${place.width}×${place.height} in the ${frameW}×$frameH frame")
        } finally {
            photo.recycle()
        }
    } catch (e: FileNotFoundException) {
        Result.Failed(MediaFailure.Gone, name(e))
    } catch (e: SecurityException) {
        Result.Failed(MediaFailure.Gone, name(e))
    } catch (e: ImageDecoder.DecodeException) {
        // The file itself could not be read: gone meanwhile rather than damaged.
        val gone = e.error == ImageDecoder.DecodeException.SOURCE_EXCEPTION && (e.cause is FileNotFoundException || e.cause is SecurityException)
        Result.Failed(if (gone) MediaFailure.Gone else MediaFailure.Unreadable, "${name(e)} ${e.error}")
    } catch (e: IOException) {
        Result.Failed(MediaFailure.Unreadable, name(e))
    } catch (e: RuntimeException) {
        // A provider or a codec that throws something else (a size it cannot handle…).
        Result.Failed(MediaFailure.Unreadable, name(e))
    } catch (e: OutOfMemoryError) {
        Result.Failed(MediaFailure.Unreadable, name(e))
    }

    /** The error's class only: its message may hold the file's path. */
    private fun name(e: Throwable) = e.javaClass.simpleName
}

/** The size to decode a [srcW] × [srcH] photo at: what it takes in the frame, never more than its own. */
internal fun photoTarget(srcW: Int, srcH: Int, frameW: Int, frameH: Int): Pair<Int, Int> {
    val fit = QualityPolicy.fit(srcW, srcH, frameW, frameH)
    return if (fit.width >= srcW || fit.height >= srcH) srcW to srcH
    // A side of a very long panorama may round down to nothing.
    else fit.width.coerceAtLeast(1) to fit.height.coerceAtLeast(1)
}
