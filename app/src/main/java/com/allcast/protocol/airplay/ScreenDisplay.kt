package com.allcast.protocol.airplay

import com.allcast.cast.VideoMode
import java.util.Locale

/**
 * The receiver's screen as its `/info` describes it (`displays[0]`), here from the `info` dictionary of the mirroring
 * session's control SETUP answer (`combinedGetInfoWithControlSetup`: the same dictionary as `GET /info`). UxPlay
 * writes it so (`lib/raop_handlers.h`): `widthPixels`, `heightPixels`, `maxFPS` (its `-fps`, 30 by default),
 * `refreshRate` as a period (1/60 for 60 Hz). Each null when absent.
 */
data class ScreenDisplay(val widthPixels: Int?, val heightPixels: Int?, val maxFps: Int?, val refreshHz: Double?) {
    fun describe(): String = buildList {
        if (widthPixels != null || heightPixels != null) add("display ${widthPixels ?: "?"}×${heightPixels ?: "?"}")
        maxFps?.let { add("maxFPS $it") }
        refreshHz?.let { add("refresh ${"%.0f".format(Locale.ROOT, it)} Hz") }
    }.joinToString(" ")

    companion object {
        /** `displays[0]` of an `/info` dictionary; null when there is none. */
        fun of(info: Map<*, *>?): ScreenDisplay? {
            val m = (info?.get("displays") as? List<*>)?.firstOrNull() as? Map<*, *> ?: return null
            val w = ((m["widthPixels"] ?: m["width"]) as? Number)?.toInt()?.takeIf { it > 0 }
            val h = ((m["heightPixels"] ?: m["height"]) as? Number)?.toInt()?.takeIf { it > 0 }
            val fps = (m["maxFPS"] as? Number)?.toInt()?.takeIf { it > 0 }
            // A period (1/60) or, from some receivers, a rate (60).
            val refresh = (m["refreshRate"] as? Number)?.toDouble()?.takeIf { it > 0 }?.let { if (it < 1) 1 / it else it }
            return ScreenDisplay(w, h, fps, refresh)
        }
    }
}

/**
 * What the live screen (type 110) sends to a receiver: its display's size and `maxFPS`, within what an H.264 stream can
 * carry to an AirPlay receiver.
 * - At most 1080 lines: Apple's senders send more only as HEVC, to receivers with ScreenMultiCodec (features bit 42;
 *   UxPlay's `-h265`: « h265 (4K/HEVC) video in addition to h264 video (1080p) »). Allcast's live screen is H.264.
 * - The rate: `maxFPS` (an advisory limit: UxPlay's `-fps`), never above the screen's refresh rate, at most 60; 30 when
 *   the receiver does not say (UxPlay's default, and what Allcast always sent before).
 */
object AirPlayVideoLimits {
    const val H264_MAX_LINES = 1080
    const val MAX_FPS = 60
    const val DEFAULT_FPS = 30

    data class Result(val mode: VideoMode, val why: String)

    fun of(display: ScreenDisplay?, features: Long): Result {
        val why = ArrayList<String>()
        why += display?.describe()?.takeIf { it.isNotEmpty() } ?: "no display advertised"
        var h = minOf(display?.heightPixels ?: H264_MAX_LINES, H264_MAX_LINES)
        var w = minOf(display?.widthPixels ?: 1920, h * 16 / 9)
        if ((display?.heightPixels ?: 0) > H264_MAX_LINES) {
            why += "H.264: 1080 lines at most" + if (features and (1L shl 42) != 0L) " (more only as HEVC, bit 42)" else ""
        }
        var fps = display?.maxFps ?: DEFAULT_FPS
        display?.refreshHz?.let { fps = minOf(fps, Math.round(it).toInt()) }
        fps = fps.coerceIn(1, MAX_FPS)
        if (w <= 0) w = 1920
        if (h <= 0) h = H264_MAX_LINES
        return Result(VideoMode(w, h, fps), why.joinToString("; "))
    }
}
