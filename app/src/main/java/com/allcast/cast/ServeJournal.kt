package com.allcast.cast

import com.allcast.stream.HttpLease
import com.allcast.stream.HttpLog
import com.allcast.stream.journalSafe
import java.util.Locale

/**
 * What a cast's TV fetches from the phone's HTTP server, in the technical journal (Step.Serve): whether it fetched the
 * playlist and the segments, with which player (User-Agent), and what it got.
 *
 * A live stream asks for a playlist every few seconds and a segment as often: the first request of each kind (method,
 * path with its numbers folded, status) is written in full, the later ones are counted and summed up in one line every
 * [summaryEveryMs] (and when the lease closes). A request no lease answered (HttpLog.stray: wrong or missing token, `/`,
 * another address than the TV's, an unreadable request) is a kind per client and status, its path, Range and
 * User-Agent left out. Past [MAX_KINDS] kinds, new ones are only counted (as `other requests`): a host that varies
 * its requests cannot flood the journal nor fill the memory. A client's own text (User-Agent, Range, path) is written
 * as printable ASCII, cut short ([journalSafe]). The URLs handed out ([published]) are
 * folded the same way: a live stream publishes a segment every few seconds, only the first of each kind is written.
 *
 * Every full line of a body says how much of what was declared went out (`2.1 MB of 4.0 MB`: the TV left early) and,
 * past [RATE_MIN_BYTES], the average throughput of the request (`9.4 MB/s`, from its first byte read to its last
 * written: a TV that stalls the connection lowers it).
 * Local addresses only: nothing here leaves the phone unless the user
 * copies the journal.
 */
internal class ServeJournal(
    private val write: (outcome: CastJournal.Outcome, detail: String) -> Unit,
    /** elapsedRealtime-like clock, in ms. */
    private val clock: () -> Long,
    private val summaryEveryMs: Long = SUMMARY_EVERY_MS,
) {
    private class Tally(var count: Int = 0, var bytes: Long = 0, var lastName: String = "", var maxMs: Long = 0)

    private val seen = HashSet<String>()
    private val seenUrls = HashSet<String>()
    private val tallies = LinkedHashMap<String, Tally>()
    private var windowStart = -1L

    fun offer(r: HttpLog) {
        val lines = ArrayList<Pair<CastJournal.Outcome, String>>()
        synchronized(this) {
            val now = clock()
            if (windowStart < 0) windowStart = now
            var kind = kind(r)
            val key = "$kind${if (r.open) " open" else ""}"
            val outcome = if (r.status >= 400 || r.status == 0) CastJournal.Outcome.Failed else CastJournal.Outcome.Ok
            val known = key in seen
            if (!known && seen.size >= MAX_KINDS) kind = OTHER_KINDS
            if (!known && kind != OTHER_KINDS && seen.add(key)) {
                lines += outcome to full(r)
            } else if (!r.open || kind == OTHER_KINDS) {
                val t = tallies.getOrPut(kind) { Tally() }
                t.count++
                t.bytes += r.bytes
                t.lastName = journalSafe(r.name, 120)
                t.maxMs = maxOf(t.maxMs, r.durationMs)
            }
            if (now - windowStart >= summaryEveryMs) summary(now)?.let { lines += CastJournal.Outcome.Ok to it }
        }
        lines.forEach { (o, d) -> write(o, d) }
    }

    /** A URL handed out ([name] in the lease): written for the first of its kind only (`airplay/seg#.ts`). */
    fun published(name: String, url: String) {
        if (synchronized(this) { seenUrls.add(fold(name)) }) write(CastJournal.Outcome.Started, "url $url")
    }

    private fun kind(r: HttpLog): String =
        if (r.stray) "${r.client.hostAddress} (no path of this cast) ${r.status}"
        else "${r.method} ${journalSafe(fold(r.name), 120)} ${r.status}"

    /** Writes what was counted since the last summary (the lease closes). */
    fun flush() {
        val line = synchronized(this) { summary(clock()) } ?: return
        write(CastJournal.Outcome.Ok, line)
    }

    private fun summary(now: Long): String? {
        val since = now - windowStart
        windowStart = now
        if (tallies.isEmpty()) return null
        val s = tallies.entries.joinToString("; ") { (k, t) ->
            "$k ×${t.count} ${size(t.bytes)} max ${t.maxMs} ms, last ${t.lastName}"
        }
        tallies.clear()
        return "then in ${(since + 500) / 1000} s: $s"
    }

    private fun full(r: HttpLog): String = buildString {
        append(r.client.hostAddress).append(' ').append(r.method).append(' ')
        append(if (r.stray) "(no path of this cast)" else journalSafe(r.name.ifEmpty { "/" }, 120))
        if (!r.stray) r.range?.let { append(" Range ").append(journalSafe(it)) }
        append(" · ").append(if (r.status == 0) "no answer" else r.status.toString())
        if (r.open) {
            append(" · streaming")
        } else {
            append(" · ").append(size(r.bytes))
            if (r.length >= 0 && r.bytes < r.length && r.method != "HEAD") append(" of ").append(size(r.length))
            else if (r.method == "HEAD" && r.length >= 0) append(" (").append(size(r.length)).append(" declared)")
            append(" · ").append(r.durationMs).append(" ms")
            if (r.bytes >= RATE_MIN_BYTES) append(" · ").append(rate(r.bytes, r.durationMs))
        }
        if (r.version != "?") append(" · ").append(journalSafe(r.version, 10))
        // A stray request's User-Agent is a stranger's text: left out.
        if (!r.stray) append(" · ").append(r.userAgent?.let { journalSafe(it) } ?: "no User-Agent")
    }

    companion object {
        const val SUMMARY_EVERY_MS = 10_000L

        /** Kinds written in full at most; past them, requests are counted under [OTHER_KINDS]. */
        const val MAX_KINDS = 64
        const val OTHER_KINDS = "other requests"

        /** Bodies below this have no throughput in their line (their time is mostly latency). */
        const val RATE_MIN_BYTES = 256_000L

        /** `9.4 MB/s`: [bytes] over [ms] (at least 1 ms). */
        fun rate(bytes: Long, ms: Long): String = size(bytes * 1000 / ms.coerceAtLeast(1)) + "/s"

        /** `airplay/seg12.ts` → `airplay/seg#.ts`: one kind for every segment. */
        fun fold(name: String): String = name.replace(Regex("\\d+"), "#")

        fun size(bytes: Long): String = when {
            bytes < 1_000 -> "$bytes B"
            bytes < 1_000_000 -> String.format(Locale.ROOT, "%.1f kB", bytes / 1_000.0)
            else -> String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0)
        }

        /** [url] without the lease's token (`http://192.168.1.10:8080/…/airplay/index.m3u8`). */
        fun redact(url: String, lease: HttpLease): String = url.replace("/${lease.token}/", "/…/")
    }
}
