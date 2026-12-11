package com.allcast.protocol.airplay

import com.allcast.cast.CastJournal
import com.allcast.stream.HlsFetch
import com.allcast.stream.HlsStats
import java.util.Locale

/**
 * What the receiver does with the delayed screen, for the technical journal (a TV that « accepts, then spins »
 * says nothing otherwise): the requests it makes for the HLS stream, and its playback reports (`GET /playback-info`
 * in the `/play` modes, as pyatv polls it, and the play queue's messages).
 *
 * Kept short, since the journal holds 50 lines: the first [FETCH_LINES] requests one by one, a report the first time
 * and on every change, and while the item is not playing a summary every [STILL_MS] (what the TV said, the playlist,
 * what it fetched). Memory only, like the journal; local addresses, never the URL's token.
 */
internal class PlaybackDiagnostics(
    private val log: AirPlayLog,
    private val stats: () -> HlsStats?,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var lastSignature: String? = null
    private var lastDetail: String = "no report yet"
    private var playing = false
    private var lastStill = clock()
    private var fetchLines = 0

    /** A request the receiver made for the stream. */
    @Synchronized
    fun fetch(f: HlsFetch) {
        if (fetchLines >= FETCH_LINES) return
        fetchLines++
        val detail = buildString {
            append(f.method).append(' ').append(f.name).append(" from ").append(f.client)
            append(' ').append(f.httpVersion)
            f.range?.let { append(" range ").append(it) }
            append(" UA ").append(f.userAgent ?: "none")
            append(" (").append(f.ms).append(" ms)")
            f.error?.let { append(" cut: ").append(it) }
        }
        log.line(CastJournal.Step.Serve, if (f.error == null) CastJournal.Outcome.Ok else CastJournal.Outcome.Failed, detail)
    }

    /** A `GET /playback-info` answer ([status] its HTTP status, [info] its plist when there is one). */
    @Synchronized
    fun playbackInfo(status: Int, info: Map<String, Any?>?) {
        val (signature, detail) = if (info == null) "status $status" to "playback-info: status $status, no plist" else describeInfo(info)
        report(signature, "playback-info: $detail", playingNow = info != null && isPlaying(info), failed = info?.get("error") != null)
    }

    /** A play-queue message from the event channel (`playbackState`, a notification, a `playbackInfo` answer). */
    @Synchronized
    fun queueMessage(m: Map<String, Any?>) {
        val type = m["type"]?.toString() ?: m["kind"]?.toString() ?: "?"
        val name = m["name"]?.toString()
        @Suppress("UNCHECKED_CAST")
        val params = (m["params"] as? Map<String, Any?>) ?: (m["info"] as? Map<String, Any?>)
        val state = (params?.get("playbackState") ?: m["playbackState"] ?: name)?.toString()
        val rate = (params?.get("rate") ?: m["rate"]) as? Number
        val failed = name == "itemFailedToPlayToEnd"
        val signature = "$type $name state=$state rate=${rate?.toDouble()}"
        val detail = "queue: $type ${name ?: ""} ${compact(params ?: m.filterKeys { it != "type" && it != "name" })}"
        report(signature, detail, playingNow = state == "playing" || (rate?.toDouble() ?: 0.0) > 0, failed = failed)
    }

    /** Called on every poll tick: while the item is not playing, a summary every [STILL_MS]. */
    @Synchronized
    fun tick() {
        val now = clock()
        if (playing || now - lastStill < STILL_MS) return
        lastStill = now
        val st = stats()
        val fetched = st?.let { "fetched playlist x${it.playlistFetches}, segments x${it.segmentFetches}, last ${it.lastSegmentFetched ?: "none"}" }
        log.line(
            CastJournal.Step.Status, CastJournal.Outcome.Started,
            "not playing yet: $lastDetail; ${st?.describe() ?: "no stream"}; ${fetched ?: ""}".trimEnd(' ', ';'),
        )
    }

    private fun report(signature: String, detail: String, playingNow: Boolean, failed: Boolean) {
        lastDetail = detail
        playing = playingNow
        if (signature == lastSignature) return
        lastSignature = signature
        val outcome = when {
            failed -> CastJournal.Outcome.Failed
            playingNow -> CastJournal.Outcome.Ok
            else -> CastJournal.Outcome.Started
        }
        log.line(CastJournal.Step.Status, outcome, detail)
    }

    companion object {
        const val FETCH_LINES = 6
        const val STILL_MS = 10_000L

        private fun isPlaying(info: Map<String, Any?>): Boolean =
            ((info["rate"] as? Number)?.toDouble() ?: 0.0) > 0 && info["readyToPlay"] != false

        /**
         * What a `/playback-info` says: a signature of its states (logged when it changes) and the full detail
         * (positions and the loaded and seekable ranges, which move at every poll).
         */
        fun describeInfo(info: Map<String, Any?>): Pair<String, String> {
            val error = (info["error"] as? Map<*, *>)?.let { "error ${it["code"]} ${it["domain"]}" }
            val signature = buildString {
                error?.let { append(it).append(", ") }
                append("ready=").append(info["readyToPlay"])
                append(" empty=").append(info["playbackBufferEmpty"])
                append(" full=").append(info["playbackBufferFull"])
                append(" keepUp=").append(info["playbackLikelyToKeepUp"])
                append(" rate=").append((info["rate"] as? Number)?.toDouble())
                append(" duration=").append(if (PlaybackParser.seconds(info["duration"]) != null) "yes" else "no")
            }
            val detail = buildString {
                append(signature)
                PlaybackParser.seconds(info["duration"])?.let { append(" (").append(num(it)).append(" s)") }
                PlaybackParser.seconds(info["position"])?.let { append(" pos=").append(num(it)) }
                append(" loaded=").append(ranges(info["loadedTimeRanges"]))
                append(" seekable=").append(ranges(info["seekableTimeRanges"]))
                if (info.isEmpty()) append(" (empty)")
            }
            return signature to detail
        }

        private fun ranges(v: Any?): String {
            val list = v as? List<*> ?: return "none"
            if (list.isEmpty()) return "[]"
            return list.joinToString(",", "[", "]") { r ->
                val m = r as? Map<*, *>
                val start = PlaybackParser.seconds(m?.get("start"))
                val dur = PlaybackParser.seconds(m?.get("duration"))
                if (start == null || dur == null) "?" else "${num(start)}+${num(dur)}"
            }
        }

        private fun num(v: Double) = String.format(Locale.ROOT, "%.1f", v)

        /** A plist value on one line, byte strings as their length. */
        fun compact(v: Any?): String = when (v) {
            null -> "null"
            is Map<*, *> -> v.entries.joinToString(", ", "{", "}") { "${it.key}=${compact(it.value)}" }
            is List<*> -> v.joinToString(", ", "[", "]") { compact(it) }
            is ByteArray -> "<${v.size} bytes>"
            is Double -> num(v)
            else -> v.toString()
        }
    }
}
