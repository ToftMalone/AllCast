package com.allcast.protocol.googlecast

import com.allcast.cast.VideoMode
import com.allcast.model.VideoCodec
import kotlin.math.roundToInt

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
 * - `constraints.video.maxPixelsPerSecond` bounds width × height × fps; it is not folded into one size and rate here
 *   ([Result.pixelsPerSecond] goes to StreamRequest.maxPixelsPerSecond): the capture splits it as the Qualité wants
 *   (« Fluide » 720p60, « Haute qualité » 1080p30 from the same budget; capture/QualityPolicy.kt);
 * - without it, the pixel rate is bounded by [H264_UNSTATED_PIXELS_PER_SECOND] (4K30, H.264 level 5.1): a display's or
 *   decoder size's 60 Hz describes the panel, and many TV chips decode H.264 only up to 4K30 (4K60 in HEVC or VP9
 *   alone). 1440p60, 1080p60 and 4K30 fit in it; 4K60 needs a receiver that states the rate for it. A receiver that
 *   took the HEVC stream gets [HEVC_UNSTATED_PIXELS_PER_SECOND] instead (4K60, HEVC level 5.1).
 * A rate the receiver does not state is the one offered: accepting the OFFER's `maxFrameRate` is taking it.
 * Never more than [offered] (what the OFFER promised).
 */
object CastVideoLimits {
    /** Open Screen `capture_recommendations::kDefaultMaxResolution`. */
    val DEFAULT_MAX = VideoMode(1920, 1080, 30)

    /** The H.264 pixel rate taken when the receiver states none: 3840 × 2160 at 30 fps (level 5.1's 983 040 macroblocks/s). */
    const val H264_UNSTATED_PIXELS_PER_SECOND = 3840.0 * 2160 * 30

    /** The HEVC pixel rate taken when the receiver states none: 3840 × 2160 at 60 fps (level 5.1, what TVs' HEVC decoders take). */
    const val HEVC_UNSTATED_PIXELS_PER_SECOND = 3840.0 * 2160 * 60

    /** [mode]: the most size and the most rate (each one a bound); [pixelsPerSecond]: their product's bound. */
    data class Result(val mode: VideoMode, val why: String, val pixelsPerSecond: Double? = null)

    fun of(answer: CastStreaming.Answer, offered: VideoMode, codec: VideoCodec = VideoCodec.H264): Result {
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
        val f = fps.toInt().coerceAtLeast(1)
        val stated = c?.maxPixelsPerSecond?.takeIf { it > 0 }
        stated?.let { why += "maxPixelsPerSecond ${it.roundToInt()}" }
        val unstated = if (codec == VideoCodec.Hevc) HEVC_UNSTATED_PIXELS_PER_SECOND else H264_UNSTATED_PIXELS_PER_SECOND
        val pps = stated ?: unstated.also {
            if (w.toDouble() * h * f > it) why += "no maxPixelsPerSecond: at most ${it.roundToInt()} pixels/s " +
                if (codec == VideoCodec.Hevc) "(4K60, HEVC level 5.1)" else "(4K30, H.264 level 5.1)"
        }
        return Result(VideoMode(w.coerceAtLeast(16), h.coerceAtLeast(8), f), if (why.isEmpty()) "no limit stated" else why.joinToString(", "), pps)
    }

    private fun rate(f: Double) = if (f == Math.rint(f)) f.toInt().toString() else "%.2f".format(java.util.Locale.ROOT, f)
}
