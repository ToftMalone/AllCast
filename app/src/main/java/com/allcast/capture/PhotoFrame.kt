package com.allcast.capture

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * « Photos en plein écran sur la TV » (Smart View-like): while a gallery app is in front, a photo (or a video) shown
 * between black bars on the phone is cropped out of the screen and fills the TV. Three parts, all plain logic:
 * - [BarDetector] finds the picture's frame in a small readback of the screen;
 * - [CropTracker] turns those findings into a crop that black inside the picture never eats into;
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

    /** [other] lies inside, give or take [tolerance] on each edge. */
    fun contains(other: NormRect, tolerance: Float): Boolean =
        other.left >= left - tolerance && other.top >= top - tolerance &&
            other.right <= right + tolerance && other.bottom <= bottom + tolerance

    /** The smallest rectangle around both. */
    fun union(other: NormRect) = NormRect(
        minOf(left, other.left), minOf(top, other.top), maxOf(right, other.right), maxOf(bottom, other.bottom),
    )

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
 * What [BarDetector] found in one readback. [rect]: the picture's frame, never less than what is lit. [sharp]: both its
 * edges are straight lines across the picture, evenly placed (a real frame's edges, not a scene's lit part). [light]:
 * enough of it is not black for a picture found anew (a dark-mode list is not).
 */
data class Finding(val rect: NormRect, val sharp: Boolean = true, val light: Boolean = true)

/**
 * Finds the frame of a picture a gallery shows on black, in an RGBA readback (rows top first). Black inside the picture
 * is not taken for its surroundings, as far as one readback can tell:
 * - the bars are the gallery's own background: one flat dark colour (luma at most [darkLuma]), read at the screen's
 *   edges, not anything dark. A night sky or a dark scene (noise, gradients) is picture. A line is a bar when at least
 *   [barShare] of its pixels are that colour, within [flat] per channel;
 * - galleries centre the picture and fit it to the screen: a side whose edge is lost in black gets the other side's
 *   bar, and a picture with black on all four sides takes the screen's whole short side;
 * - when even the outermost edge is no clear line (lit on less than [edgeShare] of it: a spotlight, a black
 *   studio), the frame is taken out to the next usual aspect ratio ([ASPECTS]). Too much black is harmless, a cut is not.
 *
 * Thin bands of light near the edges are the phone's own UI over the bars (the status bar's icons, the gesture handle,
 * a gallery's toolbars) and ignored: at most [thinBand] tall within [edgeZone] of an edge. It counts only with bars on
 * two opposite sides, each at least [minBar] and about as thick as the other (within [maxSkew]), and at least
 * [minWidth] × [minHeight] of the screen lit. [Finding.light]: at most [maxDarkRows] of its rows and [maxDarkPixels] of
 * its pixels in the bars' colour.
 *
 * Video black is often exactly the bars' black: what one readback cannot tell, [CropTracker] gets from time, with
 * [barsHold] (nothing lit outside the crop) and [still].
 */
class BarDetector(
    private val darkLuma: Int = 24,
    private val flat: Int = 2,
    private val barShare: Float = 0.985f,
    private val edgeShare: Float = 0.6f,
    private val thinBand: Float = 0.07f,
    private val edgeZone: Float = 0.12f,
    private val minBar: Float = 0.04f,
    private val maxSkew: Float = 0.12f,
    private val sharpSkew: Float = 0.03f,
    private val minWidth: Float = 0.3f,
    private val minHeight: Float = 0.15f,
    private val maxDarkRows: Float = 0.35f,
    private val maxDarkPixels: Float = 0.75f,
) {
    private var lastLuma = ByteArray(0)

    /** The picture's frame in [rgba] ([width] × [height], 4 bytes a pixel), or null when there is none. */
    fun detect(rgba: ByteArray, width: Int, height: Int): Finding? {
        if (width < 8 || height < 8 || rgba.size < width * height * 4) return null
        val dark = barMap(rgba, width, height) ?: return null
        val rows = span(rowDark(dark, width, height)) ?: return null
        val cols = span(colDark(dark, width, rows)) ?: return null
        val lit = NormRect(
            cols.first.toFloat() / width, rows.first.toFloat() / height,
            (cols.last + 1).toFloat() / width, (rows.last + 1).toFloat() / height,
        )
        if (lit.width < minWidth || lit.height < minHeight) return null
        val top = lit.top
        val bottom = 1f - lit.bottom
        val left = lit.left
        val right = 1f - lit.right
        val letterbox = top >= minBar && bottom >= minBar && abs(top - bottom) <= maxSkew
        val pillarbox = left >= minBar && right >= minBar && abs(left - right) <= maxSkew
        if (!letterbox && !pillarbox) return null
        // A side without its bar pair must reach the screen's edges (or nearly: the UI bands), else it is a card.
        if (!letterbox && (top > edgeZone || bottom > edgeZone)) return null
        if (!pillarbox && (left > edgeZone || right > edgeZone)) return null

        // Black on all four sides: the picture fills the screen's short side, the bars are along the long one.
        val portrait = height >= width
        val vertical = if (letterbox && pillarbox) portrait else letterbox
        val before = if (vertical) top else left
        val after = if (vertical) bottom else right
        val a = if (vertical) rowShare(dark, width, rows, cols, fromStart = true) else colShare(dark, width, rows, cols, fromStart = true)
        val b = if (vertical) rowShare(dark, width, rows, cols, fromStart = false) else colShare(dark, width, rows, cols, fromStart = false)
        var bar = minOf(before, after)
        // The outermost edge decides; both when they are as far out.
        val pixel = 1.5f / (if (vertical) height else width)
        val outer = maxOf(if (before <= bar + pixel) a else 0f, if (after <= bar + pixel) b else 0f)
        if (outer < edgeShare) {
            // Its frame is lost in black. Bars along the short side belong to rare shapes: no guess, the whole screen.
            if (vertical != portrait) return null
            val across = if (vertical) width else height
            val along = if (vertical) height else width
            val lit2 = (1f - 2 * bar) * along / across
            val aspect = ASPECTS.firstOrNull { it >= lit2 * 0.99f }
            if (aspect != null) bar = minOf(bar, ((1f - aspect * across / along) / 2).coerceAtLeast(0f))
        }
        val rect = if (vertical) NormRect(0f, bar, 1f, 1f - bar) else NormRect(bar, 0f, 1f - bar, 1f)
        return Finding(
            rect,
            sharp = a >= edgeShare && b >= edgeShare && abs(before - after) <= sharpSkew,
            light = isLight(dark, width, rows, cols),
        )
    }

    /**
     * Whether nothing is lit outside [crop] in [rgba]: every row above and below it, and every column beside it (within
     * its rows), a bar by the same test as [detect]'s, the thin UI bands near the edges left out. What lies inside
     * the crop does not count: it may be as black as the bars.
     */
    fun barsHold(rgba: ByteArray, width: Int, height: Int, crop: NormRect): Boolean {
        if (width < 8 || height < 8 || rgba.size < width * height * 4) return false
        val dark = barMap(rgba, width, height) ?: return false
        val top = (crop.top * height).roundToInt().coerceIn(0, height)
        val bottom = (crop.bottom * height).roundToInt().coerceIn(top, height)
        val left = (crop.left * width).roundToInt().coerceIn(0, width)
        val right = (crop.right * width).roundToInt().coerceIn(left, width)
        // The crop's edges, give or take what the tracker lets pass, belong to it.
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

    /** Whether [rgba] shows the same as the readback of the call before: a photo, not a playing video. */
    fun still(rgba: ByteArray, width: Int, height: Int): Boolean {
        val n = width * height
        if (rgba.size < n * 4) return false
        val known = lastLuma.size == n
        if (!known) lastLuma = ByteArray(n)
        var changed = 0
        for (i in 0 until n) {
            val l = luma(rgba, i * 4)
            if (abs(l - (lastLuma[i].toInt() and 0xFF)) > STILL_LUMA) changed++
            lastLuma[i] = l.toByte()
        }
        return known && changed <= n * STILL_SHARE
    }

    private fun luma(rgba: ByteArray, o: Int): Int =
        ((rgba[o].toInt() and 0xFF) * 77 + (rgba[o + 1].toInt() and 0xFF) * 150 + (rgba[o + 2].toInt() and 0xFF) * 29) shr 8

    /**
     * Which pixels have the bars' colour: the dark colour seen most along the screen's edges ([minBar] deep). Null when
     * nothing there is dark.
     */
    private fun barMap(rgba: ByteArray, width: Int, height: Int): BooleanArray? {
        val dy = maxOf(1, (minBar * height).toInt())
        val dx = maxOf(1, (minBar * width).toInt())
        val seen = HashMap<Int, Int>()
        for (y in 0 until height) for (x in 0 until width) {
            if (y in dy until height - dy && x in dx until width - dx) continue
            val o = (y * width + x) * 4
            if (luma(rgba, o) > darkLuma) continue
            val c = (rgba[o].toInt() and 0xFF shl 16) or (rgba[o + 1].toInt() and 0xFF shl 8) or (rgba[o + 2].toInt() and 0xFF)
            seen[c] = (seen[c] ?: 0) + 1
        }
        val bar = seen.maxByOrNull { it.value }?.key ?: return null
        val r = bar shr 16
        val g = bar shr 8 and 0xFF
        val b = bar and 0xFF
        return BooleanArray(width * height) { i ->
            val o = i * 4
            abs((rgba[o].toInt() and 0xFF) - r) <= flat && abs((rgba[o + 1].toInt() and 0xFF) - g) <= flat &&
                abs((rgba[o + 2].toInt() and 0xFF) - b) <= flat
        }
    }

    private fun rowDark(dark: BooleanArray, width: Int, height: Int) = BooleanArray(height) { y ->
        var n = 0
        for (x in 0 until width) if (dark[y * width + x]) n++
        n >= barShare * width
    }

    private fun colDark(dark: BooleanArray, width: Int, rows: IntRange) = BooleanArray(width) { x ->
        var n = 0
        for (y in rows) if (dark[y * width + x]) n++
        n >= barShare * (rows.last - rows.first + 1)
    }

    /** How much of the lit area's first (or last) row is lit: the better of the two outermost (one may be blended). */
    private fun rowShare(dark: BooleanArray, width: Int, rows: IntRange, cols: IntRange, fromStart: Boolean): Float =
        (0..1).maxOf { d ->
            val y = if (fromStart) rows.first + d else rows.last - d
            cols.count { !dark[y * width + it] }.toFloat() / (cols.last - cols.first + 1)
        }

    private fun colShare(dark: BooleanArray, width: Int, rows: IntRange, cols: IntRange, fromStart: Boolean): Float =
        (0..1).maxOf { d ->
            val x = if (fromStart) cols.first + d else cols.last - d
            rows.count { !dark[it * width + x] }.toFloat() / (rows.last - rows.first + 1)
        }

    private fun isLight(dark: BooleanArray, width: Int, rows: IntRange, cols: IntRange): Boolean {
        val colCount = cols.last - cols.first + 1
        val rowCount = rows.last - rows.first + 1
        var darkRows = 0
        var darkPixels = 0
        for (y in rows) {
            val n = cols.count { dark[y * width + it] }
            darkPixels += n
            if (n >= DARK_ROW * colCount) darkRows++
        }
        return darkRows <= maxDarkRows * rowCount && darkPixels <= maxDarkPixels * rowCount * colCount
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
        const val EDGE_MARGIN = 0.01f
        const val DARK_ROW = 0.94f
        const val STILL_LUMA = 6
        const val STILL_SHARE = 0.005f
        /** Usual pictures, along the screen's long side over its short side: 16:9, 3:2, 4:3, square, then upright. */
        val ASPECTS = floatArrayOf(9f / 16, 2f / 3, 3f / 4, 1f, 4f / 3, 3f / 2, 16f / 9)
    }
}

/**
 * The crop over time, from [BarDetector]'s findings, one per readback. A video's frame never changes while it plays, so
 * what was once seen of it bounds it: the crop takes in anything lit outside it, and black never takes any of it
 * back.
 * - No crop: a light picture found at the same place (within [tolerance]) for [enterMs] becomes it. One whose edges are
 *   lost in black takes the place of the crop that left last, when it lies inside (the toolbars came and went).
 * - Light outside the crop: a larger finding for [growMs] (two readbacks) grows it (by all that was seen meanwhile); no finding (the
 *   gallery's grid, its toolbars) for [leaveMs] ends it. A black picture between black bars keeps it for as long as it
 *   lasts.
 * - A smaller picture (the next photo) takes its place only with sharp edges at the same place: for [photoMs] when the
 *   screen is still, for [videoMs] when it moves or a video has been playing in the crop ([playingMs] of movement). A
 *   crop that had to grow again after such a change was one video's: the wait doubles, up to [maxVideoMs].
 */
class CropTracker(
    private val enterMs: Long = 300,
    private val growMs: Long = 200,
    private val leaveMs: Long = 500,
    private val photoMs: Long = 500,
    private val videoMs: Long = 4_000,
    private val maxVideoMs: Long = 64_000,
    private val playingMs: Long = 2_000,
    private val tolerance: Float = 0.02f,
    private val growTolerance: Float = 0.006f,
) {
    /** The crop now; null for the full screen. */
    var crop: NormRect? = null
        private set

    private var left: NormRect? = null
    private var candidate: NormRect? = null
    private var candidateSince = 0L
    private var stillSince = -1L
    private var movingSince = -1L
    private var lightSince = -1L
    private var growing = false
    /** A video plays in the crop (or did). */
    private var video = false
    private var videoWait = videoMs
    /** The crop is a video's smaller part, taken after [videoWait]. */
    private var shrunk = false

    /**
     * One finding (null for none) at [now] (ms). [barsHeld]: nothing is lit outside the crop in the same readback
     * ([BarDetector.barsHold], only asked while there is a crop). [still]: it shows the same as the one before
     * ([BarDetector.still]). Returns [crop].
     */
    fun offer(found: Finding?, now: Long, barsHeld: Boolean = false, still: Boolean = true): NormRect? {
        if (still) {
            movingSince = -1
            if (stillSince < 0) stillSince = now
        } else {
            stillSince = -1
            if (movingSince < 0) movingSince = now
            if (now - movingSince >= playingMs) video = true
        }
        val current = crop
        if (current == null) enter(found, now) else follow(current, found, now, barsHeld)
        return crop
    }

    private fun enter(found: Finding?, now: Long) {
        val rect = found?.takeIf { it.light }?.rect
        val c = candidate
        if (rect == null) candidate = null
        else if (c == null || !rect.near(c, tolerance)) propose(rect, now)
        else if (now - candidateSince >= enterMs) {
            val before = left
            // The largest seen while it settled.
            val all = rect.union(c)
            take(if (!found.sharp && before != null && before.contains(rect, tolerance)) before.union(all) else all)
        }
        else candidate = c.union(rect)
    }

    private fun follow(current: NormRect, found: Finding?, now: Long, barsHeld: Boolean) {
        if (found == null) {
            candidate = null
            if (barsHeld) { lightSince = -1; return }
            if (lightSince < 0) lightSince = now
            if (now - lightSince >= leaveMs) {
                left = current
                crop = null
                lightSince = -1
                video = false
                shrunk = false
            }
            return
        }
        lightSince = -1
        val rect = found.rect
        val c = candidate
        when {
            !current.contains(rect, growTolerance) -> {
                if (c == null || !growing) propose(rect, now, grow = true)
                else {
                    candidate = c.union(rect)
                    if (now - candidateSince >= growMs) {
                        if (shrunk) videoWait = (videoWait * 2).coerceAtMost(maxVideoMs)
                        val playing = video
                        take(current.union(rect).union(c))
                        video = playing
                    }
                }
            }
            rect.near(current, tolerance) || !found.sharp || !found.light -> candidate = null
            c == null || growing || !rect.near(c, tolerance) -> propose(rect, now)
            else -> {
                candidate = c.union(rect)
                val photo = !video && stillSince >= 0
                val since = if (photo) maxOf(candidateSince, stillSince) else candidateSince
                if (now - since >= (if (photo) photoMs else videoWait)) {
                    take(c.union(rect))
                    shrunk = !photo
                }
            }
        }
    }

    private fun propose(rect: NormRect, now: Long, grow: Boolean = false) {
        candidate = rect
        candidateSince = now
        growing = grow
    }

    private fun take(rect: NormRect) {
        crop = rect
        candidate = null
        lightSince = -1
        video = false
        shrunk = false
    }

    fun reset() {
        crop = null
        left = null
        candidate = null
        stillSince = -1
        movingSince = -1
        lightSince = -1
        growing = false
        video = false
        videoWait = videoMs
        shrunk = false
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
