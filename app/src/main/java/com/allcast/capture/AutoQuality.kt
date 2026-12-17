package com.allcast.capture

import com.allcast.cast.LinkHealth
import com.allcast.capture.QualityPolicy.Rung
import java.util.Locale

/**
 * Adaptive « Auto »: where on its [ladder] (QualityPolicy.autoLadder) the capture sends, from how the link fares
 * ([LinkHealth], once a second). Pure (no Android, no threads, the time is given): ScreenCapture owns it on its thread
 * and applies what it decides.
 *
 * Each sample is SEVERE, BAD, OK or GOOD ([classify]): the receiver far behind or the queue on the phone overflowing
 * is SEVERE; loss, a round trip growing over its least, media in flight past the receiver's playout delay, a slow send
 * on the phone, key frames asked for, retransmissions, congestion control's share cut deep, or TCP's back-pressure
 * are BAD; all quiet is GOOD.
 *
 * - Down, fast: one SEVERE sample, or two BAD in a row, steps down. From a rung above 30 fps the first step is a paced
 *   one ([Move.paced]): the same frame at 30 fps, which the GL relay does without a new encoder; still BAD, the next
 *   step takes the rung below. Then [COOLDOWN_MS] with no climb.
 * - Up, slow: [CLIMB_SAMPLES] healthy samples in a row (OK or GOOD, [CLIMB_GOOD] of them GOOD), congestion control's
 *   whole share, no heat, not in the stream's first [WARMUP_MS], nor sooner than [RESTART_GAP_MS] after the last new
 *   encoder. Then a probe ([Probe]): the encoder sends the next rung's bitrate for [PROBE_MS]; nothing BAD meanwhile
 *   and the encoder really sent near that bitrate, the climb is made ([Move]); BAD, it is not ([ProbeFailed]); the
 *   bitrate never sent (a still screen), the probe proved nothing ([ProbeUnused]).
 * - Only a busy sample counts toward a climb ([Sent.busy]): the encoder sent near its rung's bitrate and frame rate. A
 *   still or quiet screen sends little whatever the link: such samples are neutral, neither healthy nor BAD, and the
 *   ladder is climbed only on what the link was seen to carry.
 * - After a failed probe, [GRACE_MS] with no sample read: the probe's own backlog and its last receiver report are not
 *   read as the rung below failing.
 * - A climb undone within [UNDO_MS] holds that rung back: not tried again before 30 s, then 60, 120, at most 300 s;
 *   forgiven after [FORGIVE_MS] healthy.
 * - Two moves are [MOVE_GAP_MS] apart at least, and two new encoders [RESTART_GAP_MS] for a climb.
 * - Samples are not read for [GRACE_MS] after a new encoder (its key frame, the receiver's PLI) or while the cast is
 *   paused ([hold]).
 */
class AutoQuality(val ladder: List<Rung>, startIndex: Int, nowMs: Long) {
    init {
        require(ladder.isNotEmpty())
    }

    enum class Verdict { Severe, Bad, Ok, Good }

    sealed interface Decision {
        /** Go to [to] ([paced]: [to]'s frame at [BASE_FPS], the GL relay pacing it); [why] for the journal. */
        data class Move(val from: Position, val to: Position, val why: String) : Decision

        /** Send [to]'s bitrate for [PROBE_MS] from now, to see whether the link takes it. */
        data class Probe(val to: Position, val why: String) : Decision

        /** The probe saw a BAD sample: back to the current rung's bitrate; [to] is not tried before [retryInMs]. */
        data class ProbeFailed(val to: Position, val why: String, val retryInMs: Long) : Decision

        /** The encoder never sent near the probe's bitrate (little to send): back to the current rung, nothing learnt. */
        data class ProbeUnused(val to: Position, val why: String) : Decision
    }

    /**
     * What the encoder really sent over its last window: [bitrate] (bit/s) against the [target] it was set to (a
     * probe's, while one runs), [fps] against the [targetFps] it may make. Null figures: not measured yet.
     */
    data class Sent(val bitrate: Int?, val target: Int, val fps: Int?, val targetFps: Int) {
        /** The share of [target] sent, null when not known. */
        val load: Double? get() = bitrate?.takeIf { target > 0 }?.let { it.toDouble() / target }

        /** Near its target in bits and frames: what the link carried is what the rung asks of it. */
        val busy: Boolean get() = (load ?: 0.0) >= BUSY_LOAD && (fps ?: 0) >= targetFps * BUSY_FPS

        override fun toString() =
            "sent ${bitrate?.let { String.format(Locale.ROOT, "%.1f", it / 1e6) } ?: "?"} of ${String.format(Locale.ROOT, "%.1f", target / 1e6)} Mbit/s, " +
                "${fps ?: "?"} of $targetFps fps"
    }

    /** A place on the ladder: rung [index], or its frame paced down to [BASE_FPS] ([paced]). */
    data class Position(val index: Int, val paced: Boolean = false)

    var position = Position(startIndex.coerceIn(0, ladder.lastIndex))
        private set

    /** The rung sent at [position]: [paced] lowers the rate to [BASE_FPS]. */
    fun rung(p: Position = position): Rung = ladder[p.index].let { if (p.paced) it.copy(fps = minOf(it.fps, BASE_FPS)) else it }

    /** The probe running, null when none. */
    var probing: Position? = null
        private set
    private var probeStartMs = 0L
    private var probeWhy = ""
    /** The most of the probe's bitrate the encoder sent while it ran. */
    private var probeLoad = 0.0
    /** The last move, paced ones included: a step down follows another [MOVE_GAP_MS] after it at the soonest. */
    private var lastMoveMs = Long.MIN_VALUE / 2

    private val startMs = nowMs
    private var graceUntilMs = nowMs + GRACE_MS
    private var lastRestartMs = nowMs
    private var cooldownUntilMs = Long.MIN_VALUE / 2
    private var bad = 0
    private var healthy = 0
    private var good = 0
    private var healthySinceMs: Long? = null
    /** The last climb: where it went and when, to see it undone. */
    private var lastClimb: Pair<Position, Long>? = null
    /** Rungs held back after a failed climb: when they may be tried again, and the next wait. */
    private val backoff = HashMap<Position, Pair<Long, Long>>()
    /** Rungs the encoder refused in this session. */
    private val refused = HashSet<Int>()
    private var heat = 0

    private var prev: LinkHealth? = null
    private var minRttMs: Int? = null
    private var lowShareSinceMs: Long? = null

    /**
     * One sample of the link at [nowMs], with congestion control's [share] of the bitrate (1: all of it) and what the
     * encoder really [sent]. Returns what to do, or null.
     */
    fun onSample(h: LinkHealth, share: Double, nowMs: Long, sent: Sent): Decision? {
        val before = prev ?: h
        prev = h
        h.rttMs?.takeIf { it > 0 }?.let { r -> minRttMs = minOf(minRttMs ?: r, r) }
        if (share < LOW_SHARE) { if (lowShareSinceMs == null) lowShareSinceMs = nowMs } else lowShareSinceMs = null
        if (nowMs < graceUntilMs) {
            resetRuns()
            return null
        }
        val lowShareLong = lowShareSinceMs?.let { nowMs - it >= LOW_SHARE_MS } == true
        val (verdict, why) = classify(h, before, minRttMs, share, lowShareLong)
        val figures = describe(h, minRttMs, share) + ", $sent"

        probing?.let { to ->
            if (verdict == Verdict.Bad || verdict == Verdict.Severe) {
                probing = null
                val wait = holdBack(to, nowMs)
                // The probe's own backlog and its last receiver report are not the rung below failing: only fresh,
                // sustained BAD steps down.
                graceUntilMs = maxOf(graceUntilMs, nowMs + GRACE_MS)
                resetRuns()
                return Decision.ProbeFailed(to, "$why ($figures)", wait)
            }
            sent.load?.let { probeLoad = maxOf(probeLoad, it) }
            if (nowMs - probeStartMs >= PROBE_MS) {
                probing = null
                if (probeLoad < PROBE_LOAD) {
                    // Too little to send to tell: the link was not shown to carry it. Counted again from nothing.
                    resetRuns()
                    return Decision.ProbeUnused(to, "the encoder sent at most ${(probeLoad * 100).toInt()} % of the probe's bitrate ($figures)")
                }
                val from = position
                climbTo(to, nowMs)
                return Decision.Move(from, to, "$probeWhy; then its bitrate held ${PROBE_MS / 1000} s ($figures)")
            }
            return null
        }

        when (verdict) {
            Verdict.Severe, Verdict.Bad -> {
                healthySinceMs = null
                healthy = 0
                good = 0
                if (verdict == Verdict.Bad && ++bad < BAD_SAMPLES) return null
                if (nowMs - lastMoveMs < MOVE_GAP_MS) return null
                bad = 0
                val to = below() ?: return null
                val from = position
                // A climb undone soon: that rung is held back.
                lastClimb?.let { (p, at) -> if (p == from && nowMs - at < UNDO_MS) holdBack(p, nowMs) }
                lastClimb = null
                position = to
                lastMoveMs = nowMs
                cooldownUntilMs = nowMs + COOLDOWN_MS
                return Decision.Move(from, to, "$why ($figures)")
            }
            Verdict.Ok, Verdict.Good -> {
                bad = 0
                // A still or quiet screen: the link was not asked for the rung's bitrate, so it says nothing of it.
                if (!sent.busy) return null
                healthy++
                if (verdict == Verdict.Good) good++
                if (healthySinceMs == null) healthySinceMs = nowMs
                // Healthy long enough below a rung held back: it is forgiven.
                if (nowMs - healthySinceMs!! >= FORGIVE_MS) backoff.clear()
                val to = above() ?: return null
                val ready = healthy >= CLIMB_SAMPLES && good >= CLIMB_GOOD && share >= FULL_SHARE && heat == 0 &&
                    nowMs >= cooldownUntilMs && nowMs - startMs >= WARMUP_MS && nowMs - lastRestartMs >= RESTART_GAP_MS &&
                    (backoff[to]?.first ?: Long.MIN_VALUE) <= nowMs
                if (!ready) return null
                probing = to
                probeStartMs = nowMs
                probeLoad = 0.0
                probeWhy = "$healthy s healthy, $good of them quiet"
                return Decision.Probe(to, "$probeWhy ($figures)")
            }
        }
    }

    /** The cast is paused, idle, shows a card or hides a private app: samples mean nothing now, nor just after. */
    fun hold(nowMs: Long) {
        graceUntilMs = maxOf(graceUntilMs, nowMs + GRACE_MS)
        probing = null
        resetRuns()
    }

    /** A new encoder started (a rung, the heat, a rotation): its key frame and the receiver's PLI are not read. */
    fun onRestart(nowMs: Long) {
        lastRestartMs = nowMs
        hold(nowMs)
    }

    /** The phone's heat step: above 0, no climb ([ThermalGovernor] is the cap). */
    fun onHeat(step: Int, nowMs: Long) {
        heat = step
        hold(nowMs)
    }

    /** The encoder refused [index]'s rung: not tried again in this session; [position] goes back to [back]. */
    fun refused(index: Int, back: Position) {
        refused += index
        revert(back)
    }

    /** The move to elsewhere was not made (nothing to apply it to): [position] goes back to [back], nothing held. */
    fun revert(back: Position) {
        position = back
        probing = null
        lastClimb = null
    }

    /** Whether a climb is held back for the heat. */
    val heatFrozen: Boolean get() = heat > 0

    private fun climbTo(to: Position, nowMs: Long) {
        position = to
        lastMoveMs = nowMs
        lastClimb = to to nowMs
        resetRuns()
    }

    private fun resetRuns() {
        bad = 0
        healthy = 0
        good = 0
        healthySinceMs = null
    }

    /** Holds [p] back after a failed climb; returns how long. */
    private fun holdBack(p: Position, nowMs: Long): Long {
        val wait = backoff[p]?.second ?: FIRST_BACKOFF_MS
        backoff[p] = (nowMs + wait) to minOf(wait * 2, MAX_BACKOFF_MS)
        return wait
    }

    /** The next place up: the paced frame at its full rate, else the next rung the encoder did not refuse. */
    private fun above(): Position? {
        if (position.paced) return Position(position.index)
        val i = (position.index + 1..ladder.lastIndex).firstOrNull { it !in refused } ?: return null
        return Position(i)
    }

    /**
     * The next place down: from above 30 fps, the same frame paced to 30; else the heaviest rung lighter than what is
     * sent now (fewer pixels a second).
     */
    private fun below(): Position? {
        val now = rung()
        if (!position.paced && now.fps > BASE_FPS) return Position(position.index, paced = true)
        val load = now.lines.toLong() * now.lines * now.fps
        val i = (position.index - 1 downTo 0).firstOrNull { j ->
            val r = ladder[j]
            j !in refused && r != now && r.lines.toLong() * r.lines * r.fps < load
        } ?: return null
        return Position(i)
    }

    companion object {
        const val BASE_FPS = QualityPolicy.BASE_FPS
        const val GRACE_MS = 3_000L
        const val BAD_SAMPLES = 2
        const val COOLDOWN_MS = 10_000L
        const val WARMUP_MS = 10_000L
        const val CLIMB_SAMPLES = 15
        const val CLIMB_GOOD = 10
        const val PROBE_MS = 5_000L
        const val RESTART_GAP_MS = 8_000L
        const val MOVE_GAP_MS = 2_000L
        const val UNDO_MS = 20_000L
        const val FIRST_BACKOFF_MS = 30_000L
        const val MAX_BACKOFF_MS = 300_000L
        const val FORGIVE_MS = 180_000L
        const val FULL_SHARE = 0.999
        const val LOW_SHARE = 0.6
        const val LOW_SHARE_MS = 2_000L
        /** A sample is busy when the encoder sent this share of its bitrate, and of its frame rate. */
        const val BUSY_LOAD = 0.65
        const val BUSY_FPS = 0.5
        /** A probe counts when the encoder sent this share of the probe's bitrate at least once. */
        const val PROBE_LOAD = 0.8

        // Thresholds: starting values, to tune from the journal.
        /** Loss in 256ths: about 10 % is BAD, under 2 % GOOD (the Cast rate control's own figures). */
        const val LOSS_BAD = 26
        const val LOSS_GOOD = 5
        /** Round trip over the session's least (ms): queueing on the Wi-Fi. */
        const val QUEUE_BAD_MS = 50
        const val QUEUE_GOOD_MS = 15
        /** Capture to send on the phone (ms). */
        const val SEND_AVG_BAD_MS = 60
        const val SEND_MAX_BAD_MS = 120
        const val SEND_AVG_GOOD_MS = 35
        const val SEND_MAX_GOOD_MS = 70
        /** Key frames asked for in one second. */
        const val PLI_BAD = 2
        /** Retransmitted share of the packets sent. */
        const val RETRANSMIT_BAD = 0.03
        /** TCP back-pressure in one second (ms). */
        const val BLOCKED_SEVERE_MS = 300
        const val BLOCKED_BAD_MS = 100
        const val BLOCKED_GOOD_MS = 20
        /** Pictures queued on the phone (ms of media). */
        const val QUEUED_BAD_MS = 200
        const val QUEUED_GOOD_MS = 50

        /**
         * The verdict on sample [h] ([before]: the previous one, for the counters' differences), and why for the
         * journal. [lowShareLong]: congestion control has held its share under [LOW_SHARE] for [LOW_SHARE_MS].
         */
        fun classify(h: LinkHealth, before: LinkHealth, minRttMs: Int?, share: Double, lowShareLong: Boolean): Pair<Verdict, String> {
            val playout = h.playoutDelayMs
            val inFlight = h.inFlightMs
            val queue = if (h.rttMs != null && minRttMs != null) h.rttMs - minRttMs else null
            val pli = h.pictureLossRequests - before.pictureLossRequests
            val resent = h.retransmitted - before.retransmitted
            val sent = h.packetsSent?.let { it - (before.packetsSent ?: it) }
            val severe = listOfNotNull(
                (h.refused - before.refused).takeIf { it > 0 }?.let { "$it pictures refused, the receiver far behind" },
                (h.busResets - before.busResets).takeIf { it > 0 }?.let { "the queue on the phone overflowed" },
                if (inFlight != null && playout != null && inFlight > 2 * playout) "in flight $inFlight ms > twice the playout delay $playout ms" else null,
                h.writeBlockedMs?.takeIf { it > BLOCKED_SEVERE_MS }?.let { "the TV's connection held the phone $it ms" },
            )
            if (severe.isNotEmpty()) return Verdict.Severe to severe.joinToString("; ")
            val bad = listOfNotNull(
                h.lossFraction?.takeIf { it > LOSS_BAD }?.let { "loss ${it * 100 / 256} %" },
                queue?.takeIf { it > QUEUE_BAD_MS }?.let { "round trip ${h.rttMs} ms, $it ms over its least" },
                if (inFlight != null && playout != null && inFlight > playout) "in flight $inFlight ms > playout delay $playout ms" else null,
                if ((h.sendDelayAvgMs ?: 0) > SEND_AVG_BAD_MS || (h.sendDelayMaxMs ?: 0) > SEND_MAX_BAD_MS)
                    "capture to send ${h.sendDelayAvgMs}/${h.sendDelayMaxMs} ms on the phone" else null,
                pli.takeIf { it >= PLI_BAD }?.let { "$it key frames asked" },
                if (sent != null && sent > 0 && resent > sent * RETRANSMIT_BAD) "$resent of $sent packets sent again" else null,
                if (lowShareLong) "congestion control at ${(share * 100).toInt()} % of the bitrate" else null,
                h.writeBlockedMs?.takeIf { it > BLOCKED_BAD_MS }?.let { "the TV's connection held the phone $it ms" },
                h.queuedMs?.takeIf { it > QUEUED_BAD_MS }?.let { "$it ms queued on the phone" },
            )
            if (bad.isNotEmpty()) return Verdict.Bad to bad.joinToString("; ")
            val quiet = (h.lossFraction ?: 0) < LOSS_GOOD && (queue ?: 0) < QUEUE_GOOD_MS &&
                (inFlight == null || playout == null || inFlight < playout / 2) &&
                (h.sendDelayAvgMs ?: 0) < SEND_AVG_GOOD_MS && (h.sendDelayMaxMs ?: 0) < SEND_MAX_GOOD_MS &&
                pli == 0L && h.refused == before.refused && share >= FULL_SHARE &&
                (h.writeBlockedMs ?: 0) < BLOCKED_GOOD_MS && (h.queuedMs ?: 0) < QUEUED_GOOD_MS
            return (if (quiet) Verdict.Good else Verdict.Ok) to ""
        }

        /** The sample's figures, for the journal: only what the protocol measured. */
        fun describe(h: LinkHealth, minRttMs: Int?, share: Double): String = listOfNotNull(
            h.lossFraction?.let { "loss ${it * 100 / 256} %" },
            h.rttMs?.let { r -> "round trip $r ms" + (minRttMs?.takeIf { it != r }?.let { " (least $it)" } ?: "") },
            h.inFlightMs?.let { f -> "in flight $f ms" + (h.playoutDelayMs?.let { " of $it" } ?: "") },
            h.sendDelayAvgMs?.let { "phone $it/${h.sendDelayMaxMs} ms" },
            h.writeBlockedMs?.let { "held $it ms" },
            h.queuedMs?.let { "queued $it ms" },
            share.takeIf { it < FULL_SHARE }?.let { "bitrate share ${String.format(Locale.ROOT, "%.2f", it)}" },
        ).joinToString(", ").ifEmpty { "no figures" }
    }
}
