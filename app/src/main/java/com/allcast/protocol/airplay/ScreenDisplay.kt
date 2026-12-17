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
 * - At most 1080 lines in H.264: Apple's senders send more only as HEVC, to receivers with ScreenMultiCodec (features
 *   bit 42; UxPlay's `-h265`: « h265 (4K/HEVC) video in addition to h264 video (1080p) »). Allcast does the same: HEVC,
 *   up to the display's lines (2160 at most), only for a receiver with bit 42 whose display is above 1080 lines, in
 *   « Max », with the phone's hardware HEVC encoder ([hevc]); H.264 and 1080 lines for every other receiver.
 * - The rate: `maxFPS` (an advisory limit: UxPlay's `-fps`), never above the screen's refresh rate, at most 60; 30 when
 *   the receiver does not say (UxPlay's default, and what Allcast always sent before).
 */
object AirPlayVideoLimits {
    const val H264_MAX_LINES = 1080
    const val HEVC_MAX_LINES = 2160
    /** Features bit 42, `SupportsScreenMultiCodec`: the receiver takes HEVC on the live screen. */
    const val SCREEN_MULTI_CODEC = 42

    fun multiCodec(features: Long): Boolean = features and (1L shl SCREEN_MULTI_CODEC) != 0L

    /**
     * Whether the live screen goes as HEVC, and why (for the journal): the receiver advertises bit 42 (never without:
     * UxPlay stops decoding non-H.264 then), its display is above 1080 lines (else H.264 carries it, as Apple's senders
     * do), the quality is « Max » ([max]), the phone has a hardware HEVC encoder reaching above 1080 lines
     * ([hevcCeiling], [hevcNote]), and HEVC did not fail with this receiver earlier in this run ([receiverFailure]).
     * While HEVC is switched off in this build ([enabled], [com.allcast.cast.HevcMemory.ENABLE]): H.264 at 1080 lines, but
     * the journal says whether HEVC would have been sent.
     */
    fun hevc(
        display: ScreenDisplay?, features: Long, max: Boolean, hevcCeiling: VideoMode?, hevcNote: String, receiverFailure: String?,
        enabled: Boolean = com.allcast.cast.HevcMemory.enabled,
    ): Pair<Boolean, String> {
        val (want, why) = hevcIfEnabled(display, features, max, hevcCeiling, hevcNote, receiverFailure)
        return if (!want || enabled) want to why
        else false to "${why.substringBefore("; HEVC")}; H.264 (HEVC switched off in this build until tried on a real TV; it would be sent: display ${display?.heightPixels ?: 0} lines; $hevcNote)"
    }

    private fun hevcIfEnabled(
        display: ScreenDisplay?, features: Long, max: Boolean, hevcCeiling: VideoMode?, hevcNote: String, receiverFailure: String?,
    ): Pair<Boolean, String> {
        val bit = "features bit 42 (ScreenMultiCodec): ${if (multiCodec(features)) "yes" else "no"}"
        val lines = display?.heightPixels ?: 0
        val why = when {
            !multiCodec(features) -> "H.264 (the receiver does not advertise HEVC)"
            lines <= H264_MAX_LINES -> "H.264 (display ${if (lines > 0) "$lines lines" else "size not given"}: no more than 1080 lines)"
            !max -> "H.264 (the quality is not Max)"
            hevcCeiling == null -> "H.264 ($hevcNote)"
            hevcCeiling.lines <= H264_MAX_LINES -> "H.264 (the phone's HEVC reaches $hevcCeiling only)"
            receiverFailure != null -> "H.264 (HEVC failed with this receiver earlier in this run: $receiverFailure)"
            else -> return true to "$bit; HEVC, display $lines lines; $hevcNote"
        }
        return false to "$bit; $why"
    }
    const val MAX_FPS = 60
    const val DEFAULT_FPS = 30

    data class Result(val mode: VideoMode, val why: String)

    fun of(display: ScreenDisplay?, features: Long, hevc: Boolean = false): Result {
        val why = ArrayList<String>()
        why += display?.describe()?.takeIf { it.isNotEmpty() } ?: "no display advertised"
        val cap = if (hevc) HEVC_MAX_LINES else H264_MAX_LINES
        var h = minOf(display?.heightPixels ?: H264_MAX_LINES, cap)
        var w = minOf(display?.widthPixels ?: 1920, h * 16 / 9)
        if (hevc) {
            if ((display?.heightPixels ?: 0) > HEVC_MAX_LINES) why += "HEVC: 2160 lines at most"
        } else if ((display?.heightPixels ?: 0) > H264_MAX_LINES) {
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
