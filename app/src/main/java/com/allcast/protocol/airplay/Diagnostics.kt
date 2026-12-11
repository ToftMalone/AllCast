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
 * Kept short, since the journal holds 50 lines: the first [FETCH_LINES] requests one by one; a report the first
 * time and on every change of its kind (one signature per kind of message, so the play queue's poll answers and its
 * events do not log each other in turn), [STATUS_LINES] at most per stream, failures aside; and while the item is
 * not playing, [STILL_LINES] summaries at most, [STILL_MS] apart then twice as far each time (what the TV said, the
 * playlist, what it fetched). Memory only, like the journal; local addresses, and only named fields of the TV's
 * messages, never a URL (whose path holds the lease's token).
 */
internal class PlaybackDiagnostics(
    private val log: AirPlayLog,
    private val stats: () -> HlsStats?,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val signatures = HashMap<String, String>()
    private var lastDetail: String = "no report yet"
    private var playing = false
    private var lastStill = clock()
    private var stillGap = STILL_MS
    private var stillLines = 0
    private var statusLines = 0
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
        report("playback-info", signature, if (info == null) detail else "playback-info: $detail",
            playingNow = info?.let { isPlaying(it) }, failed = info?.get("error") != null)
    }

    /** A play-queue message from the event channel (`playbackState`, a notification, a `playbackInfo` answer). */
    @Synchronized
    fun queueMessage(m: Map<String, Any?>) {
        val type = m["type"]?.toString() ?: m["kind"]?.toString() ?: "?"
        val name = m["name"]?.toString()
        @Suppress("UNCHECKED_CAST")
        val params = (m["params"] as? Map<String, Any?>) ?: (m["info"] as? Map<String, Any?>) ?: m
        val state = (params["playbackState"] ?: m["playbackState"])?.toString()
        val rate = ((params["rate"] ?: m["rate"]) as? Number)?.toDouble()
        val error = (params["error"] ?: m["error"])?.let { e ->
            (e as? Map<*, *>)?.let { "${it["code"]} ${it["domain"]}" } ?: e.toString().take(80)
        }
        val failed = name == "itemFailedToPlayToEnd" || error != null
        val signature = "state=$state rate=$rate error=$error"
        // Named fields only: the TV's messages can carry the item (and its URL, with the lease's token).
        val detail = buildString {
            append("queue: ").append(type)
            name?.let { append(' ').append(it) }
            state?.let { append(" state=").append(it) }
            rate?.let { append(" rate=").append(num(it)) }
            error?.let { append(" error ").append(it) }
            PlaybackParser.seconds(params["duration"])?.let { append(" duration=").append(num(it)) }
            PlaybackParser.seconds(params["position"])?.let { append(" pos=").append(num(it)) }
            if (params["loadedTimeRanges"] != null) append(" loaded=").append(ranges(params["loadedTimeRanges"]))
            if (params["seekableTimeRanges"] != null) append(" seekable=").append(ranges(params["seekableTimeRanges"]))
        }
        // Only a message that says how it plays moves « playing »: a notification without state leaves it alone.
        val playingNow = if (state == null && rate == null) null else state == "playing" || (rate ?: 0.0) > 0
        report("queue $type ${name ?: ""}", signature, detail, playingNow, failed)
    }

    /** Called on every poll tick: while the item is not playing, a few summaries, further and further apart. */
    @Synchronized
    fun tick() {
        val now = clock()
        if (playing || stillLines >= STILL_LINES || now - lastStill < stillGap) return
        lastStill = now
        stillGap *= 2
        stillLines++
        val st = stats()
        val fetched = st?.let { "fetched playlist x${it.playlistFetches}, segments x${it.segmentFetches}, last ${it.lastSegmentFetched ?: "none"}" }
        log.line(
            CastJournal.Step.Status, CastJournal.Outcome.Started,
            "not playing yet: $lastDetail; ${st?.describe() ?: "no stream"}; ${fetched ?: ""}".trimEnd(' ', ';'),
        )
    }

    /** [playingNow] null: the report does not say whether the item plays. */
    private fun report(kind: String, signature: String, detail: String, playingNow: Boolean?, failed: Boolean) {
        lastDetail = detail
        if (playingNow != null) playing = playingNow
        if (signatures[kind] == signature) return
        signatures[kind] = signature
        if (!failed && statusLines >= STATUS_LINES) return
        statusLines++
        val outcome = when {
            failed -> CastJournal.Outcome.Failed
            playingNow == true -> CastJournal.Outcome.Ok
            else -> CastJournal.Outcome.Started
        }
        log.line(CastJournal.Step.Status, outcome, if (statusLines == STATUS_LINES) "$detail (further reports left out)" else detail)
    }

    companion object {
        const val FETCH_LINES = 6
        const val STATUS_LINES = 12
        const val STILL_LINES = 4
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
    }
}
