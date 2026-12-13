package com.allcast.protocol.googlecast

import com.allcast.cast.VideoMode
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The video a Cast Streaming receiver takes, from its ANSWER, close to how Open Screen's sender reads it
 * (`cast/streaming/public/capture_recommendations.cc`, `GetRecommendations`):
 * - `display.dimensions` (the TV's screen) bounds the size and the rate: « we should never exceed the display's
 *   resolution »;
 * - `constraints.video.maxDimensions` (the decoder's limit for the chosen codec) bounds them too. One difference:
 *   Open Screen's `ApplyConstraints` only lowers its maximum with it (a 4K `maxDimensions` without a `display` stays
 *   at 1080p there), and applies its rate only when the size is lowered; here a stated decoder limit with no display
 *   is taken as the most the receiver takes (it can raise the size above 1080p), and its rate always bounds;
 * - with neither size, Open Screen's default maximum is 1920 × 1080 (`kDefaultMaxResolution`): no more is sent;
 * - `constraints.video.maxPixelsPerSecond` bounds width × height × fps: the rate goes down to 30 first, then the size.
 * A rate the receiver does not state is the one offered: accepting the OFFER's `maxFrameRate` is taking it.
 * Never more than [offered] (what the OFFER promised).
 */
object CastVideoLimits {
    /** Open Screen `capture_recommendations::kDefaultMaxResolution`. */
    val DEFAULT_MAX = VideoMode(1920, 1080, 30)

    data class Result(val mode: VideoMode, val why: String)

    fun of(answer: CastStreaming.Answer, offered: VideoMode): Result {
        val c = answer.constraints
        val d = answer.display
        var w = offered.width
        var h = offered.height
        var fps = offered.fps.toDouble()
        val why = ArrayList<String>()
        val sized = (d?.width != null && d.height != null) || (c?.maxWidth != null && c.maxHeight != null)
        d?.let {
            if (it.width != null && it.height != null) { w = minOf(w, it.width); h = minOf(h, it.height) }
            it.fps?.let { f -> fps = minOf(fps, f) }
            why += "display ${it.width ?: "?"}×${it.height ?: "?"}@${it.fps?.let(::rate) ?: "?"}"
        }
        c?.let {
            if (it.maxWidth != null && it.maxHeight != null) { w = minOf(w, it.maxWidth); h = minOf(h, it.maxHeight) }
            it.maxFps?.let { f -> fps = minOf(fps, f) }
            if (it.maxWidth != null || it.maxFps != null) why += "maxDimensions ${it.maxWidth ?: "?"}×${it.maxHeight ?: "?"}@${it.maxFps?.let(::rate) ?: "?"}"
        }
        if (!sized) {
            w = minOf(w, DEFAULT_MAX.width); h = minOf(h, DEFAULT_MAX.height)
            why += "no size stated: Open Screen's default ${DEFAULT_MAX.width}×${DEFAULT_MAX.height}"
        }
        var f = fps.toInt().coerceAtLeast(1)
        c?.maxPixelsPerSecond?.let { pps ->
            why += "maxPixelsPerSecond ${pps.roundToInt()}"
            if (w.toDouble() * h * f > pps && f > 30) f = maxOf(30, (pps / (w.toDouble() * h)).toInt())
            if (w.toDouble() * h * f > pps) {
                val k = sqrt(pps / (w.toDouble() * h * f))
                w = (w * k).toInt() / 16 * 16
                h = (h * k).toInt() / 8 * 8
            }
        }
        return Result(VideoMode(w.coerceAtLeast(16), h.coerceAtLeast(8), f), if (why.isEmpty()) "no limit stated" else why.joinToString(", "))
    }

    private fun rate(f: Double) = if (f == Math.rint(f)) f.toInt().toString() else "%.2f".format(java.util.Locale.ROOT, f)
}
