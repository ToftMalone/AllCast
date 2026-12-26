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
        /** [detail]: its sizes, for the journal. [width] × [height]: the photo's own size, upright. */
        class Ok(val frame: Bitmap, val detail: String, val width: Int, val height: Int) : Result
        data class Failed(val why: MediaFailure, val detail: String) : Result
    }

    /** The photo at [uri] in a [frameW] × [frameH] picture (ARGB_8888, sRGB, opaque: the GL relay's texture). Blocking. */
    fun load(uri: Uri, frameW: Int, frameH: Int): Result = load(uri) { _, _ -> frameW to frameH }

    /**
     * As above, in the frame that [frame] gives for the photo's own size, known before it is decoded (null: given up).
     * [wanted]: read in advance, for a photo nobody chose yet. It is given up as soon as [wanted] says no, and has no
     * second try when the memory runs short: it is read again once chosen. Either way a failure that nobody is told of.
     */
    fun load(uri: Uri, wanted: (() -> Boolean)? = null, frame: (width: Int, height: Int) -> Pair<Int, Int>?): Result = try {
        try {
            read(uri, frame, wanted, averaged = true)
        } catch (e: OutOfMemoryError) {
            if (wanted != null) throw e
            read(uri, frame, wanted, averaged = false)
        } catch (e: ImageDecoder.DecodeException) {
            // The memory that could not be had may come out as this too: tried smaller. A damaged file fails again.
            if (wanted != null || e.error == ImageDecoder.DecodeException.SOURCE_EXCEPTION) throw e
            read(uri, frame, wanted, averaged = false)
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

    /**
     * [averaged]: every pixel of the photo counts in the picture. ImageDecoder's own resizing (setTargetSize) keeps one
     * pixel out of N and drops the others for most formats and sizes, which turns fine detail and the sensor's noise
     * into grain on the TV: the photo is decoded larger, then [areaShrink] makes it the size shown. Not [averaged]: that
     * resizing, which takes less memory.
     */
    private fun read(uri: Uri, frameFor: (Int, Int) -> Pair<Int, Int>?, wanted: (() -> Boolean)?, averaged: Boolean): Result {
        fun goOn() { if (wanted?.invoke() == false) throw GivenUp() }
        var size = 0 to 0
        var frameW = 0
        var frameH = 0
        var how = ""
        val photo = ImageDecoder.decodeBitmap(source(uri)) { decoder, info, _ ->
            goOn()
            size = info.size.width to info.size.height
            val into = frameFor(size.first, size.second) ?: throw GivenUp()
            frameW = into.first
            frameH = into.second
            // A texture needs a software bitmap.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val (w, h) = photoTarget(size.first, size.second, frameW, frameH)
            // Decoded smaller at once: a 200-megapixel photo never takes its full size in memory.
            val type = info.mimeType.substringAfter('/')
            if (!averaged || type == "webp") {
                // WebP's decoder averages by itself, whatever the size.
                decoder.setTargetSize(w, h)
                how = "$type resized by its decoder"
            } else {
                val sample = photoSample(size.first, size.second, w, h, averagedByDecoder = type == "jpeg")
                if (sample > 1) decoder.setTargetSampleSize(sample)
                how = "$type, 1 in $sample"
            }
        }
        try {
            goOn()
            val frame = Bitmap.createBitmap(frameW, frameH, Bitmap.Config.ARGB_8888)
            val place = QualityPolicy.fit(size.first, size.second, frameW, frameH)
            // A strip's short side never rounds to nothing.
            val pw = place.width.coerceAtLeast(1)
            val ph = place.height.coerceAtLeast(1)
            val canvas = Canvas(frame).apply { drawColor(Color.BLACK) }
            if (photo.width >= pw && photo.height >= ph && (photo.width > pw || photo.height > ph)) {
                val small = areaShrink(photo.width, photo.height, pw, ph) { y, into -> photo.getPixels(into, 0, photo.width, 0, y, photo.width, 1) }
                frame.setPixels(small, 0, pw, place.x.coerceAtMost(frameW - pw), place.y.coerceAtMost(frameH - ph), pw, ph)
            } else {
                // The only step that enlarges a small photo, and only up to the frame.
                canvas.drawBitmap(
                    photo, null,
                    RectF(place.x.toFloat(), place.y.toFloat(), (place.x + place.width).toFloat(), (place.y + place.height).toFloat()),
                    Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
                )
            }
            return Result.Ok(frame, "${size.first}×${size.second} ($how), ${place.width}×${place.height} in the ${frameW}×$frameH frame", size.first, size.second)
        } finally {
            photo.recycle()
        }
    }

    /** A photo read in advance that is no longer worth it. */
    private class GivenUp : RuntimeException()

    /** The error's class only: its message may hold the file's path. */
    private fun name(e: Throwable) = e.javaClass.simpleName
}

/** The size a [srcW] × [srcH] photo needs: what it takes in the frame, never more than its own. */
internal fun photoTarget(srcW: Int, srcH: Int, frameW: Int, frameH: Int): Pair<Int, Int> {
    val fit = QualityPolicy.fit(srcW, srcH, frameW, frameH)
    return if (fit.width >= srcW || fit.height >= srcH) srcW to srcH
    // A side of a very long panorama may round down to nothing.
    else fit.width.coerceAtLeast(1) to fit.height.coerceAtLeast(1)
}

/**
 * The most pixels decoded where the decoder does not average: 67 MB, twice that while an EXIF turn is applied. More
 * only for a large frame, up to four times the pixels of the size shown (130 MB in a 4K one).
 */
private const val MAX_DECODED = 16_800_000L

/**
 * The power of two a [srcW] × [srcH] photo is decoded at, never under [w] × [h]. A JPEG's decoder averages at 2, 4 and 8
 * ([averagedByDecoder]): the most of them. The others drop pixels: only as much as [MAX_DECODED] asks for.
 */
internal fun photoSample(srcW: Int, srcH: Int, w: Int, h: Int, averagedByDecoder: Boolean): Int {
    var s = 1
    while (srcW / (s * 2) >= w && srcH / (s * 2) >= h &&
        (if (averagedByDecoder) s < 8 else srcW.toLong() * srcH / (s.toLong() * s) > MAX_DECODED)
    ) s *= 2
    return s
}
