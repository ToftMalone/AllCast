package com.allcast.model

import kotlin.math.hypot

/*
 * What the user does with the photo on the TV: which part of it shows, a pointer, a drawing. Without Android.
 *
 * Everything is placed in the TV's frame as it is with the whole photo in it: 0 to 1 from its left and from its top,
 * whatever the encoder's size (its shape, 16:9, never changes in a cast of photos). A place there is a place of the
 * photo: the drawing sticks to it.
 */

/** The width of the TV's frame for a height of 1. */
const val TV_ASPECT = 16f / 9f

/** A rectangle of the frame. */
data class FrameArea(val left: Float, val top: Float, val width: Float, val height: Float) {
    val right get() = left + width
    val bottom get() = top + height

    /** What this one and [o] share, null when nothing. */
    fun with(o: FrameArea): FrameArea? {
        val l = maxOf(left, o.left); val t = maxOf(top, o.top)
        val r = minOf(right, o.right); val b = minOf(bottom, o.bottom)
        return if (r > l && b > t) FrameArea(l, t, r - l, b - t) else null
    }

    /** Whether [o] is inside, a hair apart. */
    fun covers(o: FrameArea): Boolean =
        o.left >= left - HAIR && o.top >= top - HAIR && o.right <= right + HAIR && o.bottom <= bottom + HAIR

    companion object {
        private const val HAIR = 0.002f
        val FULL = FrameArea(0f, 0f, 1f, 1f)
    }
}

data class PhotoPoint(val x: Float, val y: Float)

/** The part of the frame the TV shows: [zoom] times larger, [x] and [y] in its middle. The default is the whole photo. */
data class PhotoView(val zoom: Float = 1f, val x: Float = 0.5f, val y: Float = 0.5f) {
    val whole: Boolean get() = zoom <= 1f
    val left: Float get() = x - 0.5f / zoom
    val top: Float get() = y - 0.5f / zoom
    val area: FrameArea get() = FrameArea(left, top, 1f / zoom, 1f / zoom)

    /** What is at ([sx], [sy]) of the screen (0 to 1). */
    fun at(sx: Float, sy: Float) = PhotoPoint(left + sx / zoom, top + sy / zoom)

    /** What was at ([fromX], [fromY]) of the screen goes to ([toX], [toY]), [factor] times larger, as far as [photo]'s edges allow. */
    fun moved(photo: FrameArea, fromX: Float, fromY: Float, toX: Float, toY: Float, factor: Float = 1f): PhotoView {
        val z = (zoom * factor).coerceIn(1f, MAX_ZOOM)
        val p = at(fromX, fromY)
        return PhotoView(z, p.x + (0.5f - toX) / z, p.y + (0.5f - toY) / z).within(photo)
    }

    /** Zoomed to [zoom], what is at ([sx], [sy]) of the screen staying there. */
    fun zoomedTo(photo: FrameArea, zoom: Float, sx: Float = 0.5f, sy: Float = 0.5f): PhotoView =
        moved(photo, sx, sy, sx, sy, zoom / this.zoom)

    /** Never past the photo's edges: a side smaller than the screen stays in its middle. */
    private fun within(photo: FrameArea): PhotoView {
        val half = 0.5f / zoom
        fun side(c: Float, from: Float, size: Float) =
            if (size <= 2 * half) from + size / 2 else c.coerceIn(from + half, maxOf(from + half, from + size - half))
        return PhotoView(zoom, side(x, photo.left, photo.width), side(y, photo.top, photo.height))
    }

    companion object {
        /** Eight times the whole photo: past it, the pixels of most photos would show. */
        const val MAX_ZOOM = 8f
    }
}

/** The drawing's colours: each stroke has a thin dark edge ([EDGE]), so that they are told on any photo. */
enum class PhotoColor(val argb: Int) {
    Red(0xFFFF3B30.toInt()), Yellow(0xFFFFD60A.toInt()), Green(0xFF30D158.toInt()), Blue(0xFF339CFF.toInt()), White(0xFFFFFFFF.toInt());

    companion object {
        const val EDGE = 0xFF202020.toInt()
    }
}

/**
 * A stroke: its points only add up, one thread writing ([add]) and any other reading, so that nothing is copied for each
 * of them. [radius]: half its width, for a frame 1 high.
 */
class PhotoStroke(val color: PhotoColor, val radius: Float) {
    @Volatile private var xy = FloatArray(64)

    /** How many points it has; read it before the points. */
    @Volatile var size = 0
        private set

    fun x(i: Int) = xy[2 * i]
    fun y(i: Int) = xy[2 * i + 1]

    fun add(x: Float, y: Float) {
        val n = size
        if (2 * n + 2 > xy.size) xy = xy.copyOf(xy.size * 2)
        xy[2 * n] = x
        xy[2 * n + 1] = y
        size = n + 1
    }

    /** How far ([x], [y]) is from its last point, for a frame 1 high. */
    fun gapTo(x: Float, y: Float): Float = if (size == 0) Float.MAX_VALUE else hypot((x - x(size - 1)) * TV_ASPECT, y - y(size - 1))

    companion object {
        /** The dark edge around it, against its radius. */
        const val EDGE_SHARE = 0.35f
    }
}

/** What the TV shows of the photo [item]: a part of it, the [strokes] on it, and the pointer while the finger is there. */
class PhotoScene(
    val item: MediaItem,
    val view: PhotoView = PhotoView(),
    val strokes: List<PhotoStroke> = emptyList(),
    val pointer: PhotoPoint? = null,
) {
    companion object {
        /** The pointer: a red dot in a white ring; its radii on the screen, for a frame 1 high. */
        const val POINTER_RADIUS = 0.014f
        const val POINTER_RING = 0.020f
        const val POINTER_EDGE = 0.0225f
    }
}
