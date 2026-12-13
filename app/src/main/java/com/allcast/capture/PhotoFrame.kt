package com.allcast.capture

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * « Photos en plein écran sur la TV » (Smart View-like): while a gallery app is in front, a photo (or a video) shown
 * between black bars on the phone is cropped out of the screen and fills the TV. Three parts, all plain logic:
 * - [BarDetector] finds the picture's rectangle in a small readback of the screen;
 * - [CropTracker] turns those findings into a crop only once they hold still, and drops it with some delay;
 * - [CropMath] places the cropped picture in the encoder's frame and eases between the full screen and the crop.
 */

/** A rectangle in screen fractions (0 to 1), from the top-left corner. */
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    /** Every edge within [tolerance] (a fraction of the screen) of [other]'s. */
    fun near(other: NormRect, tolerance: Float): Boolean =
        abs(left - other.left) <= tolerance && abs(top - other.top) <= tolerance &&
            abs(right - other.right) <= tolerance && abs(bottom - other.bottom) <= tolerance

    /** For the technical journal: `0.000,0.231–1.000,0.769` with the size in pixels of a [w] × [h] screen. */
    fun describe(w: Int, h: Int): String =
        "%.3f,%.3f–%.3f,%.3f (%d×%d of %d×%d)".format(
            java.util.Locale.ROOT, left, top, right, bottom, (width * w).roundToInt(), (height * h).roundToInt(), w, h,
        )

    companion object {
        val FULL = NormRect(0f, 0f, 1f, 1f)
    }
}

/**
 * Finds a picture surrounded by black bars in an RGBA readback (rows top first). A row (or a column) is dark when at
 * least [darkShare] of its pixels have a luma of at most [darkLuma]. Thin bands of light near the edges are taken as
 * the phone's own UI over the bars (the status bar's icons, the gesture handle, a gallery's toolbars) and ignored: a
 * band at most [thinBand] tall within [edgeZone] of an edge.
 *
 * The picture is what lies between the first and the last remaining light row (and column, within those rows): a dark
 * stripe inside a photo stays in it. It counts only with bars on two opposite sides, each at least [minBar] and about as
 * thick as the other (within [maxSkew]: galleries centre the picture), and at least [minWidth] × [minHeight] of the
 * screen. A picture found anew is mostly light: at most [maxDarkRows] of its rows dark and [maxDarkPixels] of its
 * pixels (a dark photo stays one). A dark-mode screen whose content reaches the edges, sits to one side, or is text on
 * black, is no picture.
 *
 * Once a picture is the crop, [barsHold] keeps it on the bars alone: a fade to black or a dark scene in a video, or a
 * night shot, leaves its bars dark, so the crop stays though the picture itself is not found.
 */
class BarDetector(
    private val darkLuma: Int = 24,
    private val darkShare: Float = 0.94f,
    private val thinBand: Float = 0.07f,
    private val edgeZone: Float = 0.12f,
    private val minBar: Float = 0.04f,
    private val maxSkew: Float = 0.12f,
    private val minWidth: Float = 0.3f,
    private val minHeight: Float = 0.15f,
    private val maxDarkRows: Float = 0.35f,
    private val maxDarkPixels: Float = 0.75f,
) {
    /** The picture's rectangle in [rgba] ([width] × [height], 4 bytes a pixel), or null when there is none. */
    fun detect(rgba: ByteArray, width: Int, height: Int): NormRect? {
        if (width < 8 || height < 8 || rgba.size < width * height * 4) return null
        val dark = darkMap(rgba, width, height)
        val rows = span(rowDark(dark, width, height)) ?: return null
        val cols = span(colDark(dark, width, rows)) ?: return null
        val rect = NormRect(
            cols.first.toFloat() / width, rows.first.toFloat() / height,
            (cols.last + 1).toFloat() / width, (rows.last + 1).toFloat() / height,
        )
        if (rect.width < minWidth || rect.height < minHeight) return null
        val top = rect.top
        val bottom = 1f - rect.bottom
        val left = rect.left
        val right = 1f - rect.right
        val letterbox = top >= minBar && bottom >= minBar && abs(top - bottom) <= maxSkew
        val pillarbox = left >= minBar && right >= minBar && abs(left - right) <= maxSkew
        if (!letterbox && !pillarbox) return null
        // A side without its bar pair must reach the screen's edges (or nearly: the UI bands), else it is a card.
        if (!letterbox && (top > edgeZone || bottom > edgeZone)) return null
        if (!pillarbox && (left > edgeZone || right > edgeZone)) return null
        var darkRows = 0
        var darkPixels = 0
        for (y in rows) {
            var n = 0
            for (x in cols) if (dark[y * width + x]) n++
            darkPixels += n
            if (n >= darkShare * (cols.last - cols.first + 1)) darkRows++
        }
        val rowCount = rows.last - rows.first + 1
        if (darkRows > maxDarkRows * rowCount) return null
        if (darkPixels > maxDarkPixels * rowCount * (cols.last - cols.first + 1)) return null
        return rect
    }

    /**
     * Whether [crop]'s bars are still there in [rgba]: every row above and below it, and every column beside it (within
     * its rows), dark by the same test as [detect]'s bars, the thin UI bands near the edges left out. What lies inside
     * the crop does not count: it may be as dark as the bars.
     */
    fun barsHold(rgba: ByteArray, width: Int, height: Int, crop: NormRect): Boolean {
        if (width < 8 || height < 8 || rgba.size < width * height * 4) return false
        val dark = darkMap(rgba, width, height)
        val top = (crop.top * height).roundToInt().coerceIn(0, height)
        val bottom = (crop.bottom * height).roundToInt().coerceIn(top, height)
        val left = (crop.left * width).roundToInt().coerceIn(0, width)
        val right = (crop.right * width).roundToInt().coerceIn(left, width)
        // The crop's edges, give or take the tracker's tolerance, belong to it.
        val my = maxOf(1, (EDGE_MARGIN * height).toInt())
        val mx = maxOf(1, (EDGE_MARGIN * width).toInt())
        val rows = rowDark(dark, width, height)
        for (y in maxOf(0, top - my) until minOf(height, bottom + my)) rows[y] = true
        if (span(rows) != null) return false
        if (bottom <= top) return true
        val cols = colDark(dark, width, top until bottom)
        for (x in maxOf(0, left - mx) until minOf(width, right + mx)) cols[x] = true
        return span(cols) == null
    }

    /** Each pixel's luma at most [darkLuma]. */
    private fun darkMap(rgba: ByteArray, width: Int, height: Int): BooleanArray {
        val dark = BooleanArray(width * height)
        for (i in 0 until width * height) {
            val o = i * 4
            val r = rgba[o].toInt() and 0xFF
            val g = rgba[o + 1].toInt() and 0xFF
            val b = rgba[o + 2].toInt() and 0xFF
            dark[i] = (r * 77 + g * 150 + b * 29) shr 8 <= darkLuma
        }
        return dark
    }

    private fun rowDark(dark: BooleanArray, width: Int, height: Int) = BooleanArray(height) { y ->
        var n = 0
        for (x in 0 until width) if (dark[y * width + x]) n++
        n >= darkShare * width
    }

    private fun colDark(dark: BooleanArray, width: Int, rows: IntRange) = BooleanArray(width) { x ->
        var n = 0
        for (y in rows) if (dark[y * width + x]) n++
        n >= darkShare * (rows.last - rows.first + 1)
    }

    /** The range from the first to the last light line, thin bands near the ends left out; null when all is dark. */
    private fun span(dark: BooleanArray): IntRange? {
        val n = dark.size
        val bands = ArrayList<IntRange>()
        var start = -1
        for (i in 0..n) {
            val light = i < n && !dark[i]
            if (light && start < 0) start = i
            if (!light && start >= 0) { bands += start until i; start = -1 }
        }
        val thin = maxOf(1, (thinBand * n).toInt())
        val zone = edgeZone * n
        val kept = bands.filterNot { b ->
            val size = b.last - b.first + 1
            size <= thin && (b.last < zone || b.first >= n - zone)
        }
        if (kept.isEmpty()) return null
        return kept.first().first..kept.last().last
    }

    private companion object {
        const val EDGE_MARGIN = 0.02f
    }
}

/**
 * Hysteresis on [BarDetector]'s findings, one per readback: a picture becomes the crop once found at the same place
 * (within [tolerance]) for [enterMs]; another place replaces it the same way (the next photo). Without a picture, the
 * crop holds while its bars do ([BarDetector.barsHold]: a dark scene, a fade to black), for at most [holdMs]; it goes
 * after [leaveMs] of light outside it, or after [driftMs] of pictures elsewhere that never settle.
 */
class CropTracker(
    private val enterMs: Long = 300,
    private val leaveMs: Long = 500,
    private val driftMs: Long = 1_500,
    private val holdMs: Long = 10_000,
    private val tolerance: Float = 0.02f,
) {
    /** The crop now; null for the full screen. */
    var crop: NormRect? = null
        private set

    private var candidate: NormRect? = null
    private var candidateSince = 0L
    private var offSince = -1L
    private var lightSince = -1L

    /**
     * One finding ([rect], null for none) at [now] (ms); [barsHeld]: the crop's bars are still dark in the same readback
     * ([BarDetector.barsHold], only asked while there is a crop). Returns [crop].
     */
    fun offer(rect: NormRect?, now: Long, barsHeld: Boolean = false): NormRect? {
        val current = crop
        if (current != null && rect != null && rect.near(current, tolerance)) {
            candidate = null
            offSince = -1
            lightSince = -1
            return current
        }
        if (current != null) {
            if (offSince < 0) offSince = now
            if (rect == null && !barsHeld) { if (lightSince < 0) lightSince = now } else lightSince = -1
            val gone = when {
                rect != null -> now - offSince >= driftMs
                barsHeld -> now - offSince >= holdMs
                else -> now - lightSince >= leaveMs
            }
            if (gone) {
                crop = null
                offSince = -1
                lightSince = -1
            }
        }
        if (rect == null) {
            candidate = null
            return crop
        }
        val c = candidate
        if (c == null || !rect.near(c, tolerance)) {
            candidate = rect
            candidateSince = now
        } else if (now - candidateSince >= enterMs) {
            crop = rect
            candidate = null
            offSince = -1
            lightSince = -1
        }
        return crop
    }

    fun reset() {
        crop = null
        candidate = null
        offSince = -1
        lightSince = -1
    }
}

/** Where things go in the encoder's frame, and the eased move between the full screen and a crop. */
object CropMath {
    /**
     * Where the [crop] of a [screenWidth] × [screenHeight] screen goes in a [frameWidth] × [frameHeight] frame: as large
     * as the whole frame allows, aspect kept, centred (black only on the sides it does not fill).
     */
    fun destination(crop: NormRect, screenWidth: Int, screenHeight: Int, frameWidth: Int, frameHeight: Int): ContentRect {
        val w = maxOf(2, (crop.width * screenWidth).roundToInt())
        val h = maxOf(2, (crop.height * screenHeight).roundToInt())
        return QualityPolicy.fit(w, h, frameWidth, frameHeight)
    }

    /** Ease in and out (cubic), 0 to 1. */
    fun ease(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) 4 * x * x * x else 1 - (-2 * x + 2).let { it * it * it } / 2
    }

    fun lerp(a: NormRect, b: NormRect, t: Float) = NormRect(
        a.left + (b.left - a.left) * t, a.top + (b.top - a.top) * t,
        a.right + (b.right - a.right) * t, a.bottom + (b.bottom - a.bottom) * t,
    )

    fun lerp(a: ContentRect, b: ContentRect, t: Float): ContentRect {
        fun l(x: Int, y: Int) = (x + (y - x) * t).roundToInt()
        return ContentRect(l(a.x, b.x), l(a.y, b.y), l(a.width, b.width), l(a.height, b.height))
    }

    /**
     * The texture coordinates of [src] for a quad drawn bottom-left, bottom-right, top-left, top-right (GL's texture
     * space has its origin at the bottom: the screen's top is v = 1).
     */
    fun texCoords(src: NormRect): FloatArray = texCoords(src, FloatArray(8))

    /** [texCoords] written into [out] (8 floats), for a frame drawn without allocating; returns [out]. */
    fun texCoords(src: NormRect, out: FloatArray): FloatArray {
        out[0] = src.left; out[1] = 1f - src.bottom
        out[2] = src.right; out[3] = 1f - src.bottom
        out[4] = src.left; out[5] = 1f - src.top
        out[6] = src.right; out[7] = 1f - src.top
        return out
    }
}
