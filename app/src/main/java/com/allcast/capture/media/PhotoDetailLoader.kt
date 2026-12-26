package com.allcast.capture.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import com.allcast.cast.PhotoDetail
import com.allcast.model.FrameArea
import java.io.IOException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Reads a part of a photo from its file with all the detail the TV can show, for a photo zoomed in ([PhotoViewing]).
 *
 * The region decoder gives the file's pixels as they are stored: they are turned as the EXIF orientation says, which some
 * formats (HEIF) have applied already. Nothing says so for sure: what is read is compared with the frame's own picture
 * of that part, and dropped unless it is the same ([unlikeness]). The memory: [MOST_PIXELS] decoded at most (67 MB), and
 * a frame's worth of result.
 */
internal class PhotoDetailLoader(private val open: (Uri) -> File) {
    constructor(resolver: ContentResolver) : this({ uri ->
        val orientation = resolver.openInputStream(uri)?.use(::orientationOf) ?: ExifInterface.ORIENTATION_NORMAL
        val decoder = resolver.openFileDescriptor(uri, "r")?.use(BitmapRegionDecoder::newInstance) ?: throw IOException()
        object : File {
            override val width = decoder.width
            override val height = decoder.height
            override val orientation = orientation
            override fun read(part: Rect, options: BitmapFactory.Options): Bitmap? = decoder.decodeRegion(part, options)
            override fun close() = decoder.recycle()
        }
    })

    /** A photo's file, opened: its pixels as they are stored, and EXIF's [orientation]. */
    interface File : AutoCloseable {
        val width: Int
        val height: Int
        val orientation: Int
        fun read(part: Rect, options: BitmapFactory.Options): Bitmap?
        override fun close()
    }

    /** [why] there is no [detail], for the journal: never a path. Null for both: given up. */
    class Result(val detail: PhotoDetail?, val why: String?)

    /** Blocking. Given up as soon as the job is no longer wanted. */
    fun read(job: PhotoViewing.Job): Result {
        return try {
            open(Uri.parse(job.item.uri)).use { read(job, it) }
        } catch (e: IOException) {
            Result(null, e.javaClass.simpleName)
        } catch (e: RuntimeException) {
            Result(null, e.javaClass.simpleName)
        } catch (e: OutOfMemoryError) {
            Result(null, e.javaClass.simpleName)
        }
    }

    private fun read(job: PhotoViewing.Job, file: File): Result {
        val w = job.photo.width
        val h = job.photo.height
        val part = part(job.area, job.place, w, h)
        val turns = listOf(file.orientation, ExifInterface.ORIENTATION_NORMAL).distinct().filter {
            val (sw, sh) = if (it.swapsSides()) h to w else w to h
            file.width == sw && file.height == sh
        }
        if (turns.isEmpty()) return Result(null, "the file is ${file.width}×${file.height}, the photo $w×$h")
        val frame = job.photo.frame
        // The part's place in the frame, exactly: its sides fall on whole pixels of the photo.
        val area = FrameArea(
            job.place.left + job.place.width * part.left / w, job.place.top + job.place.height * part.top / h,
            job.place.width * part.width() / w, job.place.height * part.height() / h,
        )
        val outW = (area.width * frame.width * job.scale).roundToInt().coerceIn(1, part.width())
        val outH = (area.height * frame.height * job.scale).roundToInt().coerceIn(1, part.height())
        var best: Bitmap? = null
        var off = Int.MAX_VALUE
        for (turn in turns) {
            if (!job.wanted) return GIVEN_UP
            val b = decode(file, part, turn, w, h, outW, outH) { job.wanted } ?: return if (job.wanted) Result(null, "not decoded") else GIVEN_UP
            val d = unlikeness(b, frame, area)
            if (d < off) { best = b; off = d }
        }
        if (!job.wanted) return GIVEN_UP
        return if (best == null || off > UNLIKE) Result(null, "what was read is not what the TV shows (off by $off)") else Result(PhotoDetail(best, area), null)
    }

    private fun decode(file: File, part: Rect, turn: Int, w: Int, h: Int, outW: Int, outH: Int, wanted: () -> Boolean): Bitmap? {
        val stored = stored(part, turn, w, h)
        val sideways = turn.swapsSides()
        var tw = if (sideways) outH else outW
        var th = if (sideways) outW else outH
        var sample = 1
        while (stored.width().toLong() * stored.height() / (sample.toLong() * sample) > MOST_PIXELS) sample *= 2
        val read = file.read(
            stored,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
            },
        ) ?: return null
        if (!wanted()) return null
        tw = minOf(tw, read.width)
        th = minOf(th, read.height)
        val small = if (tw == read.width && th == read.height) read else {
            val px = areaShrink(read.width, read.height, tw, th) { y, into -> read.getPixels(into, 0, read.width, 0, y, read.width, 1) }
            read.recycle()
            Bitmap.createBitmap(px, tw, th, Bitmap.Config.ARGB_8888)
        }
        val m = matrix(turn) ?: return small
        return Bitmap.createBitmap(small, 0, 0, tw, th, m, false)
    }

    internal companion object {
        private val GIVEN_UP = Result(null, null)
        private const val MOST_PIXELS = 16_800_000L
        /** How far apart (0 to 255) the two pictures may be: a wrong turn or another photo is well past it. */
        private const val UNLIKE = 10

        fun orientationOf(file: java.io.InputStream): Int =
            ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                .let { if (it in ExifInterface.ORIENTATION_NORMAL..ExifInterface.ORIENTATION_ROTATE_270) it else ExifInterface.ORIENTATION_NORMAL }

        /** The pixels of the upright photo ([w] × [h]) under [area], whole ones. */
        fun part(area: FrameArea, place: FrameArea, w: Int, h: Int): Rect {
            fun x(v: Float) = (v - place.left) / place.width * w
            fun y(v: Float) = (v - place.top) / place.height * h
            val l = floor(x(area.left)).toInt().coerceIn(0, w - 1)
            val t = floor(y(area.top)).toInt().coerceIn(0, h - 1)
            return Rect(l, t, ceil(x(area.right)).toInt().coerceIn(l + 1, w), ceil(y(area.bottom)).toInt().coerceIn(t + 1, h))
        }

        fun Int.swapsSides() = this >= ExifInterface.ORIENTATION_TRANSPOSE

        /** Where the rectangle [r] of the upright photo ([w] × [h]) is in the file, for the EXIF orientation [turn]. */
        fun stored(r: Rect, turn: Int, w: Int, h: Int): Rect = when (turn) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Rect(w - r.right, r.top, w - r.left, r.bottom)
            ExifInterface.ORIENTATION_ROTATE_180 -> Rect(w - r.right, h - r.bottom, w - r.left, h - r.top)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Rect(r.left, h - r.bottom, r.right, h - r.top)
            ExifInterface.ORIENTATION_TRANSPOSE -> Rect(r.top, r.left, r.bottom, r.right)
            ExifInterface.ORIENTATION_ROTATE_90 -> Rect(r.top, w - r.right, r.bottom, w - r.left)
            ExifInterface.ORIENTATION_TRANSVERSE -> Rect(h - r.bottom, w - r.right, h - r.top, w - r.left)
            ExifInterface.ORIENTATION_ROTATE_270 -> Rect(h - r.bottom, r.left, h - r.top, r.right)
            else -> r
        }

        /** What makes the stored picture upright, null for nothing. */
        private fun matrix(turn: Int): Matrix? = when (turn) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> Matrix().apply { setScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_180 -> Matrix().apply { setRotate(180f) }
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> Matrix().apply { setScale(1f, -1f) }
            ExifInterface.ORIENTATION_TRANSPOSE -> Matrix().apply { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> Matrix().apply { setRotate(90f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> Matrix().apply { setRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> Matrix().apply { setRotate(-90f) }
            else -> null
        }

        /** How far [detail] is from [area] of [frame], both seen from afar: the mean gap of their colours, 0 to 255. */
        fun unlikeness(detail: Bitmap, frame: Bitmap, area: FrameArea): Int {
            val x = (area.left * frame.width).roundToInt().coerceIn(0, frame.width - 1)
            val y = (area.top * frame.height).roundToInt().coerceIn(0, frame.height - 1)
            val w = (area.width * frame.width).roundToInt().coerceIn(1, frame.width - x)
            val h = (area.height * frame.height).roundToInt().coerceIn(1, frame.height - y)
            val tw = minOf(8, w, detail.width)
            val th = minOf(8, h, detail.height)
            val a = areaShrink(w, h, tw, th) { r, into -> frame.getPixels(into, 0, w, x, y + r, w, 1) }
            val b = areaShrink(detail.width, detail.height, tw, th) { r, into -> detail.getPixels(into, 0, detail.width, 0, r, detail.width, 1) }
            var sum = 0L
            for (i in a.indices) for (s in intArrayOf(0, 8, 16)) sum += abs((a[i] shr s and 255) - (b[i] shr s and 255))
            return ceil(sum / (3.0 * a.size)).toInt()
        }
    }
}
