package com.allcast.capture

import com.allcast.cast.Canvas
import com.allcast.cast.StreamRequest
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

/**
 * The encoder's settings from the Qualité setting, the receiver's limits ([StreamRequest]) and the screen:
 * - « Fluide » ([Quality.Smooth]): 720 lines at up to 60 fps, for motion.
 * - « Haute qualité » ([Quality.High]): up to the « Résolution maximale » setting (and the receiver), 30 fps, more bits.
 * - « Auto »: 1080 lines (or less if the setting or the receiver says so) at 30 fps; the protocol may lower the
 *   bitrate as the Wi-Fi allows (MirrorSource.setBitrate).
 * Landscape canvas: a 16:9 frame with the phone's picture fitted inside (a portrait phone is pillar-boxed); native
 * canvas: the phone's own aspect. Sides are aligned (width to 16, height to 8) as hardware encoders want.
 */
object QualityPolicy {
    const val MIN_BITRATE = 1_000_000

    fun config(screenWidth: Int, screenHeight: Int, request: StreamRequest, quality: Quality, maxLines: Int): EncoderConfig {
        val (qualityLines, qualityFps, bitsPerPixel) = when (quality) {
            Quality.Smooth -> Triple(720, 60, 0.08)
            Quality.High -> Triple(maxLines, 30, 0.16)
            Quality.Auto -> Triple(1080, 30, 0.10)
        }
        val lines = minOf(qualityLines, maxLines)
        val fps = minOf(qualityFps, request.maxFps).coerceAtLeast(1)
        val (w, h) = when (request.canvas) {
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
        val bitrate = (w.toDouble() * h * fps * bitsPerPixel).roundToInt().coerceIn(MIN_BITRATE, maxOf(MIN_BITRATE, request.maxBitrate))
        return EncoderConfig(w, h, fps, bitrate, request.keyFrameIntervalS.coerceAtLeast(1), fit(screenWidth, screenHeight, w, h))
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
