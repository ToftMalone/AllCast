package com.allcast.protocol.googlecast

/**
 * What the technical journal says of a mirroring session's delay, from [MirrorSession.Stats] once a second:
 * - the playout delay the receiver reports in its Cast feedback, once, next to the one offered (a receiver that ignored
 *   the OFFER's targetDelay shows here), and the sound's when it differs from the picture's;
 * - after [FIGURES_AT_S] seconds, the phone's share: from capture to the frame's first packet sent (average, most), and
 *   the round trip;
 * - the first picture frame refused in flight, with what was found then (the media in flight, the receiver's checkpoint
 *   and how long ago it last moved: a receiver that acknowledges slowly shows here);
 * - frames skipped because the receiver fell far behind (refused in flight, or dropped by the bus), at most once every
 *   [PROBLEM_EVERY_S] seconds.
 * - for an HEVC stream ([hevc]), at [FIGURES_AT_S] and [HEVC_AGAIN_AT_S] seconds, what the receiver itself reported of
 *   it: frames sent and acknowledged (received, which is not decoded), key frames it asked for (PLI) and its playout
 *   delay. The phone cannot see the TV's screen: a black or garbled HEVC picture is not detected; these lines, next to
 *   an H.264 cast's, are what tells them apart (many PLIs, a playout delay far above H.264's).
 * Pure: the lines it gives are journaled by [GoogleCastConnection].
 */
internal class LatencyNotes(private val offeredDelayMs: Int, private val hevc: Boolean = false) {
    /** One line for the journal; [ok] false for a problem. */
    data class Line(val ok: Boolean, val text: String)

    private var videoDelaySaid = false
    private var audioDelaySaid = false
    private var figuresSaid = false
    private var refusalSaid = false
    private var skippedSaid = 0L
    private var lastProblemAt = Int.MIN_VALUE / 2
    private var hevcSaid = 0

    /** The lines for the figures [s], [elapsedMs] after the session started. */
    fun next(s: MirrorSession.Stats, elapsedMs: Long): List<Line> {
        val seconds = (elapsedMs / 1000).toInt()
        val out = ArrayList<Line>(2)
        val v = s.playoutDelayMs
        if (!videoDelaySaid && v != null) {
            videoDelaySaid = true
            out += if (v == offeredDelayMs) {
                Line(true, "receiver: playout delay $v ms, as offered (each picture is due on the TV $v ms after its capture; its decoder and the TV's picture processing come on top)")
            } else {
                Line(false, "receiver: playout delay $v ms, not the $offeredDelayMs ms offered (it ignored the OFFER's targetDelay)")
            }
        }
        val a = s.audioPlayoutDelayMs
        if (!audioDelaySaid && a != null && v != null) {
            audioDelaySaid = true
            if (a != v) out += Line(false, "receiver: the sound's playout delay is $a ms, the picture's $v ms")
        }
        if (!figuresSaid && seconds >= FIGURES_AT_S && s.sendDelayAvgMs != null) {
            figuresSaid = true
            out += Line(
                true,
                "delay on the phone: capture to send ${s.sendDelayAvgMs} ms on average, ${s.sendDelayMaxMs} ms at most over the last second" +
                    (s.roundTripMs?.let { "; round trip $it ms" } ?: "") + (v?.let { "; receiver playout delay $it ms" } ?: ""),
            )
        }
        if (hevc && hevcSaid < HEVC_AT_S.size && seconds >= HEVC_AT_S[hevcSaid]) {
            hevcSaid++
            val acked = s.videoCheckpoint + 1
            out += Line(
                acked > 0 && s.pictureLossRequests <= HEVC_PLI_WARN,
                "HEVC after $seconds s: ${s.videoFramesSent} frames sent, $acked acknowledged by the receiver (received, not " +
                    "necessarily decoded), ${s.pictureLossRequests} key frames asked (PLI), playout delay ${v?.let { "$it ms" } ?: "not reported"}; " +
                    "the phone cannot see a black or garbled picture",
            )
        }
        val r = s.firstRefusal
        if (!refusalSaid && r != null) {
            refusalSaid = true
            out += Line(false, "first picture frame refused: $r")
        }
        val skipped = s.videoRefused + s.audioRefused + s.busResets
        if (skipped > skippedSaid && seconds - lastProblemAt >= PROBLEM_EVERY_S) {
            out += Line(
                false,
                "link behind: ${s.videoRefused} picture and ${s.audioRefused} sound frames refused (too much in flight), " +
                    "${s.busResets} skips to a key frame on the phone, since the start: the picture skips ahead rather than running late",
            )
            skippedSaid = skipped
            lastProblemAt = seconds
        }
        return out
    }

    companion object {
        const val FIGURES_AT_S = 5
        const val HEVC_AGAIN_AT_S = 30
        private val HEVC_AT_S = intArrayOf(FIGURES_AT_S, HEVC_AGAIN_AT_S)
        /** More key frames asked than this in an HEVC stream's first seconds: written as a problem (its decoder may fail). */
        const val HEVC_PLI_WARN = 3L
        const val PROBLEM_EVERY_S = 10
    }
}
