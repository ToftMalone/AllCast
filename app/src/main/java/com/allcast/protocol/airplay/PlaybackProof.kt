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
 * The only proof is a position that moves forward by [POSITION_STEP_S] or more between two reports (`/playback-info`,
 * or the play queue's reports): that is the player rendering. What a stalled, spinning player reports too is not
 * proof: `readyToPlay` only says the item loaded and `rate` is the requested rate (it stays 1 on an empty buffer), a
 * play queue may say `playing` while it waits, and a player that cannot render (bad timestamps, a decoder that
 * refuses the stream) can keep reloading the live playlist, fetching new segments and growing its loaded ranges.
 * Those are signs of life ([alive]): they only decide whether the wait goes on past [STALL_MS], and go to the journal.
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
        /**
         * The receiver asked Allcast to fetch the URL for it (`unhandledURLRequest`, see [UnhandledUrl]) instead of
         * fetching it: it will not play this item. [what] names what it asked for.
         */
        data class Unhandled(val what: String) : Verdict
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
    @Volatile private var playlist = false

    /** The receiver fetched the playlist (at least once, uncut) since this proof was made. */
    val playlistFetched: Boolean get() = playlist
    @Volatile private var life: String? = null

    /** The first sign of life the receiver gave (see the class), or null: none yet. */
    val alive: String? get() = life

    private fun settle(v: Verdict) {
        _verdict.compareAndSet(null, v)
    }

    private fun sign(why: String) {
        if (life == null) life = why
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
        // Not stalled by its own flags: a buffer that is not empty and a player not expected to run dry.
        val stalled = info["playbackBufferEmpty"] == true || info["playbackLikelyToKeepUp"] == false
        if (info["readyToPlay"] == true && rate > 0 && !stalled) sign("playback-info readyToPlay, rate ${num(rate)}")
        advanced(PlaybackParser.seconds(info["position"]), loadedEnd(info["loadedTimeRanges"]))
    }

    /** A play-queue message from the event channel. */
    @Synchronized
    fun queueMessage(m: Map<String, Any?>) {
        if (UnhandledUrl.isRequest(m)) return
        val report = when (val q = PlaybackParser.queueMessage(m)) {
            is PlaybackParser.QueueMessage.Report -> q.report
            is PlaybackParser.QueueMessage.Response -> q.report
            PlaybackParser.QueueMessage.Other -> null
        } ?: return
        lastReport = "queue ${report.state}" + (report.positionMs?.let { " pos=${num(it / 1000.0)}" } ?: "")
        report.error?.let { settle(Verdict.Failed("queue ${it.detail ?: it}")); return }
        if (report.state == PlaybackState.Playing) sign("play queue reports playing")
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
            else if (loaded - first >= segmentS) sign("loaded ${num(first)} -> ${num(loaded)} s")
        }
    }

    /** The receiver asked for [what] by `unhandledURLRequest` (see [Verdict.Unhandled]). */
    @Synchronized
    fun unhandled(what: String) {
        lastReport = "queue unhandledURLRequest for $what"
        settle(Verdict.Unhandled(what))
    }

    /** A request the receiver made for the stream. */
    @Synchronized
    fun fetch(f: HlsFetch) {
        if (f.error == null && f.name.endsWith(".m3u8")) playlist = true
        val seq = segmentSequence(f.name) ?: return
        if (f.error != null) { failedFetches++; return }
        segmentFetches++
        newestFetched = maxOf(newestFetched ?: seq, seq)
        // Past the start window: the player reloads the live playlist and follows it.
        if (seq > baseSequence) sign("fetched ${f.name}, past the hand-off's seg$baseSequence")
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
        append("; life: ").append(life ?: "none")
    }

    companion object {
        /**
         * How long after `/play` the receiver has to show it plays. At hand-off the playlist holds a legal live start
         * (at least three 4-second segments, 12 s of media) already served from the phone on the LAN: a player that
         * works fetches the playlist and its first segments in a second or two and starts. 20 s is five target
         * durations: room for a slow player to reload the playlist on its own schedule (once per target duration,
         * RFC 8216 §6.3.4), buffer three segments and start, while « Connexion en cours » never waits more than that
         * before the next protocol.
         */
        const val DEADLINE_MS = 20_000L

        /**
         * How long a receiver that gives no sign of life (see the class) is waited for, rather than [DEADLINE_MS]: in
         * 10 s (two and a half target durations) a live player has reloaded the playlist at least twice and fetched a
         * segment made after the hand-off, so one that did not and reports no ready player is stalled.
         */
        const val STALL_MS = 10_000L

        /** How far the position must move to count as playing (a live player may report small jitter first). */
        const val POSITION_STEP_S = 1.0

        /**
         * How long a receiver has to fetch the playlist it was handed, in the play queue of a receiver that also has
         * `/play`, and in `/play` after the queue: a player that works asks for it within a second (the Philips
         * 55OLED760's DLNA renderer did in 2 s). Such a queue then goes on with `/play`, and `/play` after the queue
         * gives up, rather than waiting [STALL_MS] each. A queue-only receiver (tvOS 18 and later) has no `/play` to
         * go to: it keeps [STALL_MS] and [DEADLINE_MS], however long its first fetch takes.
         */
        const val FETCH_MS = 5_000L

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
