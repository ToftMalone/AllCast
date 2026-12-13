package com.allcast.capture

import com.allcast.cast.Canvas
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.data.Quality
import kotlin.math.roundToInt

/** Where the phone's picture sits in the encoded frame (the rest is black: pillar or letter boxes). */
data class ContentRect(val x: Int, val y: Int, val width: Int, val height: Int)

/** What the video encoder is set to. */
data class EncoderConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    /** bit/s */
    val bitrate: Int,
    val keyFrameIntervalS: Int,
    /** The phone's picture inside the frame. */
    val content: ContentRect,
    /** The encoder drops frames beyond [fps] (KEY_MAX_FPS_TO_ENCODER): set when the phone's heat lowers the rate. */
    val capFps: Boolean = false,
) {
    /** The same, smaller (the encoder refused the size): [factor] of each side, aligned. */
    fun scaled(factor: Double, screenWidth: Int, screenHeight: Int): EncoderConfig {
        val w = align(width * factor, 16)
        val h = align(height * factor, 8)
        return copy(width = w, height = h, bitrate = (bitrate * factor * factor).roundToInt().coerceAtLeast(QualityPolicy.MIN_BITRATE),
            content = QualityPolicy.fit(screenWidth, screenHeight, w, h))
    }
}

internal fun align(v: Double, to: Int): Int = ((v / to).roundToInt() * to).coerceAtLeast(to)

/** What the phone's H.264 encoder takes (capture/VideoEncoder.kt reads it from MediaCodecInfo). */
fun interface EncoderCaps {
    fun supports(width: Int, height: Int, fps: Int): Boolean

    companion object {
        /** No limit known: the encoder's own refusal, at configure time, is the only check. */
        val Any = EncoderCaps { _, _, _ -> true }
    }
}

/**
 * The encoder's settings from the Qualité setting, the receiver's limits ([StreamRequest]), the screen and the encoder:
 * - « Fluide » ([Quality.Smooth]): 720 lines at 60 fps when the receiver allows it (else the receiver's rate, 30 on
 *   most), for motion.
 * - « Haute qualité » ([Quality.High]): up to the « Résolution maximale » setting (and the receiver), 30 fps, more bits.
 * - « Auto »: 1080 lines (or less if the setting or the receiver says so) at 30 fps; the protocol may lower the
 *   bitrate as the Wi-Fi allows (MirrorSource.setBitrate).
 * Above 1080 lines, a frame is never taller than the screen's long side (the portrait picture's height in a landscape
 * frame): more lines would only upscale. The encoder's limits ([EncoderCaps]) come last: the rate drops to 30 first
 * (but for « Fluide », which keeps its rate and loses lines), then the lines, by steps (1440, 1080, 720, 540).
 * Landscape canvas: a 16:9 frame with the phone's picture fitted inside (a portrait phone is pillar-boxed); native
 * canvas: the phone's own aspect. Sides are aligned (width to 16, height to 8) as hardware encoders want.
 *
 * [heat] (ThermalGovernor's step) lightens it for a hot phone: 1 halves the frame rate (15 fps at least, enforced by
 * the encoder), 2 also takes a third of the lines off. The bitrate follows from the smaller figures.
 */
object QualityPolicy {
    const val MIN_BITRATE = 1_000_000
    const val HD_LINES = 1080
    const val SMOOTH_FPS = 60
    const val BASE_FPS = 30
    /** The lowest frame rate the heat steps down to. */
    const val HEAT_MIN_FPS = 15
    private val STEPS = intArrayOf(1440, 1080, 720, 540)

    fun config(
        screenWidth: Int,
        screenHeight: Int,
        request: StreamRequest,
        quality: Quality,
        maxLines: Int,
        caps: EncoderCaps = EncoderCaps.Any,
        heat: Int = 0,
    ): EncoderConfig {
        val (qualityLines, qualityFps, bitsPerPixel) = when (quality) {
            Quality.Smooth -> Triple(720, SMOOTH_FPS, 0.08)
            Quality.High -> Triple(maxLines, BASE_FPS, 0.16)
            Quality.Auto -> Triple(HD_LINES, BASE_FPS, 0.10)
        }
        var lines = minOf(qualityLines, maxLines, usefulLines(screenWidth, screenHeight))
        var fps = minOf(qualityFps, request.maxFps).coerceAtLeast(1)
        fun fits(l: Int, f: Int) = frame(screenWidth, screenHeight, request, l).let { (w, h) -> caps.supports(w, h, f) }
        fun smaller(l: Int) = STEPS.filter { it < l }
        if (fps > BASE_FPS && !fits(lines, fps)) {
            // « Fluide » keeps its rate with fewer lines (down to 540); else, and the others at once, 30 fps.
            val kept = if (quality == Quality.Smooth) smaller(lines).firstOrNull { fits(it, fps) } else null
            if (kept != null) lines = kept else fps = BASE_FPS
        }
        // Then the lines, by steps; when none fits, the encoder's own refusal decides (VideoEncoder.create scales down).
        if (!fits(lines, fps)) lines = smaller(lines).firstOrNull { fits(it, fps) } ?: lines
        var size = frame(screenWidth, screenHeight, request, lines)
        // The heat steps lighten what was negotiated (quality, ceiling, receiver, encoder), never replace it: the rate
        // is halved from the negotiated one, and a third of the lines the frame really has (its short side) goes.
        if (heat >= 1) fps = minOf(fps, maxOf(HEAT_MIN_FPS, fps / 2))
        if (heat >= 2) size = frame(screenWidth, screenHeight, request, minOf(size.first, size.second) * 2 / 3)
        val (w, h) = size
        val bitrate = (w.toDouble() * h * fps * bitsPerPixel).roundToInt().coerceIn(MIN_BITRATE, maxOf(MIN_BITRATE, request.maxBitrate))
        return EncoderConfig(w, h, fps, bitrate, request.keyFrameIntervalS.coerceAtLeast(1), fit(screenWidth, screenHeight, w, h), capFps = heat >= 1)
    }

    /**
     * The landscape frame and rate the capture could reach for a receiver with no limit, whatever the quality: what a
     * protocol offers ([com.allcast.cast.MirrorSource.ceiling]).
     */
    fun ceiling(screenWidth: Int, screenHeight: Int, maxLines: Int, caps: EncoderCaps = EncoderCaps.Any): VideoMode {
        val open = StreamRequest(maxWidth = 7680, maxHeight = 4320, maxFps = SMOOTH_FPS)
        val high = config(screenWidth, screenHeight, open, Quality.High, maxLines, caps)
        val smooth = config(screenWidth, screenHeight, open, Quality.Smooth, maxLines, caps)
        val auto = config(screenWidth, screenHeight, open, Quality.Auto, maxLines, caps)
        val biggest = listOf(high, auto, smooth).maxBy { it.height }
        return VideoMode(biggest.width, biggest.height, maxOf(high.fps, auto.fps, smooth.fps))
    }

    /** The most lines worth sending: 1080, or the screen's long side when it is longer (never an upscale above 1080). */
    fun usefulLines(screenWidth: Int, screenHeight: Int): Int = maxOf(HD_LINES, maxOf(screenWidth, screenHeight))

    /** 4K (3840 × 2160 at 30 fps) can be made: the encoder takes it and the screen has the lines for it. */
    fun canMake4k(screenWidth: Int, screenHeight: Int, caps: EncoderCaps): Boolean =
        usefulLines(screenWidth, screenHeight) >= 2160 && caps.supports(3840, 2160, BASE_FPS)

    private fun frame(screenWidth: Int, screenHeight: Int, request: StreamRequest, lines: Int): Pair<Int, Int> =
        when (request.canvas) {
            Canvas.Landscape -> {
                var hh = minOf(lines, request.maxHeight)
                var ww = hh * 16.0 / 9
                if (ww > request.maxWidth) { ww = request.maxWidth.toDouble(); hh = (ww * 9 / 16).roundToInt() }
                align(ww, 16) to align(hh.toDouble(), 8)
            }
            Canvas.Native -> {
                val short = minOf(screenWidth, screenHeight).toDouble()
                val long = maxOf(screenWidth, screenHeight).toDouble()
                val maxLong = maxOf(request.maxWidth, request.maxHeight).toDouble()
                val maxShort = minOf(request.maxWidth, request.maxHeight).toDouble()
                val scale = minOf(1.0, lines / short, maxShort / short, maxLong / long)
                val sw = screenWidth * scale
                val sh = screenHeight * scale
                align(sw, 16) to align(sh, 8)
            }
        }

    /** The screen's picture fitted (aspect kept, centred) in a [frameWidth] × [frameHeight] frame. */
    fun fit(screenWidth: Int, screenHeight: Int, frameWidth: Int, frameHeight: Int): ContentRect {
        val scale = minOf(frameWidth.toDouble() / screenWidth, frameHeight.toDouble() / screenHeight)
        // Even sizes, so that the picture's edges fall on whole chroma samples.
        val w = ((screenWidth * scale / 2).roundToInt() * 2).coerceAtMost(frameWidth)
        val h = ((screenHeight * scale / 2).roundToInt() * 2).coerceAtMost(frameHeight)
        return ContentRect((frameWidth - w) / 2, (frameHeight - h) / 2, w, h)
    }
}
