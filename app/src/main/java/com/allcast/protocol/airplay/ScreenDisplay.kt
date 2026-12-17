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
 * What the live screen (type 110) sends to a receiver: its display's size and `maxFPS`, within what the codec can carry
 * to an AirPlay receiver.
 * - HEVC for every receiver with ScreenMultiCodec (features bit 42; UxPlay's `-h265`: « h265 (4K/HEVC) video in addition
 *   to h264 video (1080p) »), in every quality and size, with the phone's hardware HEVC encoder ([hevc]): up to the
 *   display's lines (2160 at most). H.264 for every other receiver, at most 1080 lines, as Apple's senders do (they send
 *   more only as HEVC, to receivers with bit 42).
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
     * UxPlay stops decoding non-H.264 then), the phone has a hardware HEVC encoder ([hevcCeiling], [hevcNote]) that
     * reaches at least the lines H.264 would send (the display's, 1080 at most, and no more than the H.264 capture's own
     * ceiling under the same quality and « Résolution maximale », [h264Ceiling]), and HEVC did not fail with this receiver
     * earlier in this run ([receiverFailure]). Any quality, any display size. With HEVC turned off ([enabled],
     * [com.allcast.cast.HevcMemory.ENABLE]): H.264 at 1080 lines, but the journal says whether HEVC would have been sent.
     */
    fun hevc(
        display: ScreenDisplay?, features: Long, hevcCeiling: VideoMode?, hevcNote: String, receiverFailure: String?,
        enabled: Boolean = com.allcast.cast.HevcMemory.enabled, h264Ceiling: VideoMode? = null,
    ): Pair<Boolean, String> {
        val (want, why) = hevcIfEnabled(display, features, hevcCeiling, hevcNote, receiverFailure, h264Ceiling)
        return if (!want || enabled) want to why
        else false to "${why.substringBefore("; HEVC")}; H.264 (HEVC turned off in Allcast, HevcMemory.ENABLE; it would be sent: $hevcNote)"
    }

    private fun hevcIfEnabled(
        display: ScreenDisplay?, features: Long, hevcCeiling: VideoMode?, hevcNote: String, receiverFailure: String?,
        h264Ceiling: VideoMode?,
    ): Pair<Boolean, String> {
        val bit = "features bit 42 (ScreenMultiCodec): ${if (multiCodec(features)) "yes" else "no"}"
        val lines = display?.heightPixels ?: 0
        // What H.264 would send: the display's lines, 1080 at most (1080 when it does not say), and no more than the
        // capture's H.264 ceiling (a « Résolution maximale » of 720p sends 720 lines in either codec).
        val h264Lines = minOf(if (lines > 0) minOf(lines, H264_MAX_LINES) else H264_MAX_LINES, h264Ceiling?.lines ?: Int.MAX_VALUE)
        val why = when {
            !multiCodec(features) -> "H.264 (the receiver does not advertise HEVC)"
            hevcCeiling == null -> "H.264 ($hevcNote)"
            hevcCeiling.lines < h264Lines -> "H.264 (the phone's HEVC reaches $hevcCeiling only, H.264 $h264Lines lines)"
            receiverFailure != null -> "H.264 (HEVC failed with this receiver earlier in this run: $receiverFailure)"
            else -> return true to "$bit; HEVC, display ${if (lines > 0) "$lines lines" else "size not given"}; $hevcNote"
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
