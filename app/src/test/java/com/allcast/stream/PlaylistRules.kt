package com.allcast.stream

import kotlin.math.roundToInt

/**
 * The rules of RFC 8216 a live media playlist must follow for a player to start on it, as a test checks them. Returns
 * what is wrong, empty when the playlist is valid.
 */
object PlaylistRules {
    data class Parsed(val target: Int?, val durations: List<Double>, val uris: List<String>, val ended: Boolean, val lines: List<String>)

    fun parse(text: String): Parsed {
        val lines = text.lines().filter { it.isNotEmpty() }
        val target = lines.firstOrNull { it.startsWith("#EXT-X-TARGETDURATION:") }?.substringAfter(':')?.toIntOrNull()
        val durations = lines.filter { it.startsWith("#EXTINF:") }.map { it.substringAfter(':').substringBefore(',').toDouble() }
        val uris = lines.filter { !it.startsWith("#") }
        return Parsed(target, durations, uris, "#EXT-X-ENDLIST" in lines, lines)
    }

    /** A live playlist a client may start on (no ENDLIST, a start point three target durations from the end). */
    fun liveStartViolations(text: String): List<String> {
        val p = parse(text)
        val out = ArrayList<String>()
        if (p.lines.firstOrNull() != "#EXTM3U") out += "§4.3.1.1: first line is not #EXTM3U"
        val target = p.target
        if (target == null) out += "§4.3.3.1: no EXT-X-TARGETDURATION"
        if (p.lines.count { it.startsWith("#EXT-X-TARGETDURATION:") } > 1) out += "§4.3.3.1: TARGETDURATION twice"
        if (p.lines.none { it.startsWith("#EXT-X-MEDIA-SEQUENCE:") }) out += "§4.3.3.2: no EXT-X-MEDIA-SEQUENCE (live)"
        if (p.ended) out += "live playlist has EXT-X-ENDLIST"
        if (p.durations.size != p.uris.size) out += "§4.3.2.1: ${p.durations.size} EXTINF for ${p.uris.size} URIs"
        if (target != null) {
            p.durations.forEachIndexed { i, d ->
                if (d.roundToInt() > target) out += "§4.3.3.1: EXTINF $d of segment $i rounds above the target $target"
            }
            if (p.durations.sum() < 3.0 * target) {
                out += "§6.3.3: ${"%.2f".format(p.durations.sum())} s of media, under three target durations (${3 * target} s): no live start point"
            }
        }
        if (p.durations.size < HlsLiveStart.MIN_START_SEGMENTS) out += "fewer than ${HlsLiveStart.MIN_START_SEGMENTS} segments"
        return out
    }
}
