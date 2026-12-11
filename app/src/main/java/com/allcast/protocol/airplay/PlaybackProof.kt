package com.allcast.protocol.airplay

import com.allcast.cast.PlaybackState
import com.allcast.stream.HlsFetch
import com.allcast.stream.HlsStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/**
 * Whether the receiver really plays the delayed screen it accepted. A TV can answer `/play` (or the play queue) with
 * 200, then spin forever (the Philips 55OLED760's AirPlay receiver did): [AirPlayConnection.startMirroring] waits for
 * proof before it says the picture is on its way, and otherwise lets the core go on with the device's next protocol.
 *
 * Proof is any of:
 * - a `/playback-info` that is `readyToPlay` with a rate above 0, or a play-queue report that the item plays;
 * - a position that moves forward by [POSITION_STEP_S] or more between two reports;
 * - loaded time ranges whose end moves forward by a whole segment or more (the player keeps buffering live media);
 * - the receiver fetching a segment made [NEW_SEGMENTS] or more segments after the hand-off ([baseSequence] is the
 *   last segment of the playlist then): a stalled player fetches the start window, a playing one follows the live
 *   edge.
 *
 * A receiver error (`/playback-info` `error`, `itemFailedToPlayToEnd`) settles it the other way at once.
 */
internal class PlaybackProof(
    private val segmentS: Int,
    private val baseSequence: Long,
) {
    sealed interface Verdict {
        /** The receiver plays: [why] says what showed it. */
        data class Playing(val why: String) : Verdict
        /** The receiver reported an error. */
        data class Failed(val why: String) : Verdict
        /** stopMirroring() or close() during the wait. */
        data object Aborted : Verdict
    }

    private val _verdict = MutableStateFlow<Verdict?>(null)
    val verdict: StateFlow<Verdict?> = _verdict

    private var lastReport = "no report"
    private var firstPosition: Double? = null
    private var firstLoadedEnd: Double? = null
    private var segmentFetches = 0
    private var failedFetches = 0
    private var newestFetched: Long? = null

    private fun settle(v: Verdict) {
        _verdict.compareAndSet(null, v)
    }

    /** A `/playback-info` plist. */
    @Synchronized
    fun playbackInfo(info: Map<String, Any?>) {
        lastReport = "playback-info " + PlaybackDiagnostics.describeInfo(info).second
        (info["error"] as? Map<*, *>)?.let { e ->
            settle(Verdict.Failed("playback-info error ${e["code"]} ${e["domain"]}"))
            return
        }
        val rate = (info["rate"] as? Number)?.toDouble() ?: 0.0
        if (info["readyToPlay"] == true && rate > 0) {
            settle(Verdict.Playing("playback-info readyToPlay, rate ${num(rate)}"))
            return
        }
        advanced(PlaybackParser.seconds(info["position"]), loadedEnd(info["loadedTimeRanges"]))
    }

    /** A play-queue message from the event channel. */
    @Synchronized
    fun queueMessage(m: Map<String, Any?>) {
        val report = when (val q = PlaybackParser.queueMessage(m)) {
            is PlaybackParser.QueueMessage.Report -> q.report
            is PlaybackParser.QueueMessage.Response -> q.report
            PlaybackParser.QueueMessage.Other -> null
        } ?: return
        lastReport = "queue ${report.state}" + (report.positionMs?.let { " pos=${num(it / 1000.0)}" } ?: "")
        report.error?.let { settle(Verdict.Failed("queue ${it.detail ?: it}")); return }
        if (report.state == PlaybackState.Playing) {
            settle(Verdict.Playing("play queue reports playing"))
            return
        }
        @Suppress("UNCHECKED_CAST")
        val params = (m["params"] as? Map<String, Any?>) ?: (m["info"] as? Map<String, Any?>) ?: m
        advanced(report.positionMs?.let { it / 1000.0 }, loadedEnd(params["loadedTimeRanges"]))
    }

    private fun advanced(position: Double?, loaded: Double?) {
        if (position != null) {
            val first = firstPosition
            if (first == null) firstPosition = position
            else if (position - first >= POSITION_STEP_S) {
                settle(Verdict.Playing("position ${num(first)} -> ${num(position)} s"))
                return
            }
        }
        if (loaded != null) {
            val first = firstLoadedEnd
            if (first == null) firstLoadedEnd = loaded
            else if (loaded - first >= segmentS) settle(Verdict.Playing("loaded ${num(first)} -> ${num(loaded)} s"))
        }
    }

    /** A request the receiver made for the stream. */
    @Synchronized
    fun fetch(f: HlsFetch) {
        val seq = segmentSequence(f.name) ?: return
        if (f.error != null) { failedFetches++; return }
        segmentFetches++
        newestFetched = maxOf(newestFetched ?: seq, seq)
        if (seq >= baseSequence + NEW_SEGMENTS) {
            settle(Verdict.Playing("fetched ${f.name}, $NEW_SEGMENTS+ segments after the hand-off (last was seg$baseSequence)"))
        }
    }

    fun abort() = settle(Verdict.Aborted)

    /** Why there was no proof, for the error and the journal: the last report and what the receiver fetched. */
    @Synchronized
    fun describe(stats: HlsStats?): String = buildString {
        append(lastReport)
        append("; fetched playlist x").append(stats?.playlistFetches ?: "?")
        append(", segments x").append(segmentFetches)
        if (failedFetches > 0) append(" (").append(failedFetches).append(" cut)")
        append(", newest ").append(newestFetched?.let { "seg$it" } ?: "none")
        append(" (hand-off at seg").append(baseSequence).append(')')
    }

    companion object {
        /**
         * How long after `/play` the receiver has to show it plays. At hand-off the playlist holds a legal live start
         * (at least three 4-second segments, 12 s of media) already served from the phone on the LAN: a player that
         * works fetches the playlist and its first segments in a second or two and starts. 20 s is five target
         * durations: room for a slow player to reload the playlist on its own schedule (once per target duration,
         * RFC 8216 §6.3.4), buffer three segments and start, and for the [NEW_SEGMENTS] newer segments (8 s of media)
         * to appear and be fetched, while « Connexion en cours » never waits more than that before the next protocol.
         */
        const val DEADLINE_MS = 20_000L

        /** How far the position must move to count as playing (a live player may report small jitter first). */
        const val POSITION_STEP_S = 1.0

        /** How many segments past the hand-off's last segment a fetch must be to count as following the live edge. */
        const val NEW_SEGMENTS = 2

        private val SEGMENT = Regex("""^seg(\d+)\.""")

        /** The sequence number of a segment's name (`seg12.ts` -> 12); null for the playlist and init segments. */
        fun segmentSequence(name: String): Long? = SEGMENT.find(name)?.groupValues?.get(1)?.toLongOrNull()

        /** The end of the furthest loaded range, in seconds. */
        fun loadedEnd(v: Any?): Double? = (v as? List<*>)?.mapNotNull { r ->
            val m = r as? Map<*, *> ?: return@mapNotNull null
            val start = PlaybackParser.seconds(m["start"]) ?: return@mapNotNull null
            val dur = PlaybackParser.seconds(m["duration"]) ?: return@mapNotNull null
            start + dur
        }?.maxOrNull()

        private fun num(v: Double) = String.format(Locale.ROOT, "%.1f", v)
    }
}
