package com.allcast.protocol.googlecast

import java.security.SecureRandom

/**
 * One Cast Streaming RTP stream (audio or video), after Open Screen `cast/streaming/impl/sender_impl.cc`:
 * - each frame gets the next frame id, is encrypted ([FrameCrypto]) and cut into packets ([CastRtp.packet]), all sent
 *   at once;
 * - the frames not yet acknowledged stay in a history, so that the packets the receiver NACKs are sent again (not
 *   before a round trip since they were last sent), and the receiver's checkpoint and CST2 ACKs free them;
 * - a « kickstart » re-sends the last packet of the newest frame when the receiver has not acknowledged it for a
 *   while (it may have lost the frame's tail and not know the frame exists);
 * - a frame is refused when the media already in flight (sent, not acknowledged up to the receiver's checkpoint) spans
 *   more than [maxInFlightUs] plus the round trip and a NACK's turn ([inFlightBudgetUs]; Open Screen's
 *   `MAX_DURATION_IN_FLIGHT`, looser here: our frames are refused after they were encoded, which costs a key frame),
 *   and only once the round trip is measured (a receiver whose acknowledgements are not timed yet is not judged): on a
 *   link that stalls, the picture skips ahead instead of running late;
 * - RTCP: a Sender Report on request ([senderReport]), and one in front of the frames sent while the round trip is not
 *   known yet (the receiver times nothing before it has one: Open Screen's sender does the same); receiver reports give
 *   the round-trip time, Cast feedback the receiver's playout delay, PLI asks for a key frame.
 *
 * Not thread-safe: [MirrorSession] calls it under its own lock.
 */
class StreamSender(
    val ssrc: Long,
    val receiverSsrc: Long,
    private val payloadType: Int,
    private val crypto: FrameCrypto,
    /** RTP ticks per second: 90 000 for video, the sample rate for audio. */
    val timebase: Int,
    /** The playout delay offered (ms). */
    private val targetDelayMs: Int,
    private val ntp: NtpClock,
    private val sendPacket: (ByteArray) -> Unit,
    random: java.util.Random = SecureRandom(),
) {
    private class Pending(
        val frameId: Long,
        val rtpTimestamp: Long,
        val key: Boolean,
        val referencedFrameId: Long,
        val data: ByteArray,
        val count: Int,
    ) {
        /** Monotonic µs each packet was last sent, 0 never. */
        val sentUs = LongArray(count)
        /** How many times each packet was sent again ([MAX_RESENDS_PER_PACKET] at most). */
        val resends = ByteArray(count)
    }

    private val history = HashMap<Long, Pending>()
    /**
     * The media time sent up to each frame (µs since the first, each step between frames at most
     * [MAX_FRAME_STEP_US]: a still screen or a pause does not count), by frame id modulo its size.
     */
    private val mediaUs = LongArray(256)

    /** Frames refused because too much media was in flight ([maxInFlightUs]). */
    var refusedInFlight = 0L
        private set

    /** The most media that may be in flight (µs) on a link with no delay: [IN_FLIGHT_BUDGETS] times the playout delay. */
    val maxInFlightUs: Long get() = maxOf(targetDelayMs * 1000L * IN_FLIGHT_BUDGETS, MIN_IN_FLIGHT_US)

    /**
     * The media allowed in flight now (µs): [maxInFlightUs], plus the round trip (an acknowledgement takes it to come
     * back) and [NACK_TURN_US] (a lost packet's NACK and its retransmission); null while the round trip is not measured.
     */
    val inFlightBudgetUs: Long? get() = if (roundTripUs > 0) maxInFlightUs + roundTripUs + NACK_TURN_US else null

    /** What the first refusal in flight found (for the journal), null before one. */
    var firstRefusal: String? = null
        private set

    /** When the receiver's checkpoint last moved (µs; the first frame's send time before it ever did). */
    private var checkpointMovedUs = 0L
    private var sequence = random.nextInt(0x10000)

    var lastEnqueuedFrameId = -1L
        private set
    private var checkpointFrameId = -1L
    private var latestExpectedFrameId = -1L
    private var lastKeyFrameId = -1L

    // Sender report state.
    private var lastRtpTimestamp = 0L
    private var lastReferenceUs = 0L
    private var hasFrames = false
    private var packetCount = 0L
    private var octetCount = 0L
    /** The NTP time and send time (µs) of recent sender reports, by report id, to measure round trips. */
    private val reportTimes = LinkedHashMap<Long, Long>()

    private var latestReceiverNtp = Long.MIN_VALUE

    /** Smoothed round-trip time, µs (0 until measured). */
    var roundTripUs = 0L
        private set

    /** The receiver's playout delay from its last Cast feedback (ms), null until one came. */
    var receiverPlayoutDelayMs: Int? = null
        private set

    /** Loss fraction (0..255 / 256) from the last receiver report, null until one came. */
    var fractionLost: Int? = null
        private set

    /** Monotonic µs of the last RTCP packet from the receiver that concerned this stream. */
    var lastRtcpUs = 0L
        private set

    var retransmitted = 0L
        private set

    /** Retransmissions refused by their budget (per packet, per second): a receiver asking far more than loss explains. */
    var retransmitsRefused = 0L
        private set
    /** The current second of retransmissions ([MAX_RESENDS_PER_SECOND]): its start (µs) and what went in it. */
    private var resendWindowUs = Long.MIN_VALUE / 2
    private var resendsInWindow = 0

    /** The id of the last frame sent, -1 before the first. */
    val lastFrameId: Long get() = lastEnqueuedFrameId

    /** The receiver's checkpoint: every frame up to it was received (not necessarily decoded); -1 before one. */
    val checkpoint: Long get() = checkpointFrameId

    /** Picture loss indications (PLI) the receiver sent for this stream: it asked for a key frame. */
    var pictureLossRequests = 0L
        private set

    /** Whether the receiver acknowledged frame [frameId] (by its checkpoint or by name). */
    fun isAcked(frameId: Long): Boolean =
        frameId in 0..lastEnqueuedFrameId && (frameId <= checkpointFrameId || frameId !in history)

    /** Packets sent, retransmissions included. */
    val packetsSent: Long get() = packetCount

    /**
     * The media in flight now (µs): from the first frame the receiver has not checked in (its checkpoint's next) to the
     * last one sent, as [enqueue] measures it against its budget; 0 when the receiver has every frame.
     */
    val inFlightMediaUs: Long
        get() {
            val oldest = checkpointFrameId + 1
            if (!hasFrames || oldest > lastEnqueuedFrameId) return 0L
            return mediaUs[(lastEnqueuedFrameId and 0xFF).toInt()] - mediaUs[(oldest and 0xFF).toInt()]
        }

    /** Frames in flight: sent and not acknowledged. */
    val inFlight: Int get() = history.size

    /**
     * Sends a frame. [referenceUs] is its capture time (monotonic µs), [rtpTimestamp] its RTP time. Returns false
     * when it was not sent: too many frames are waiting for acknowledgement (`kMaxUnackedFrames`), too much media is
     * in flight ([maxInFlightUs]), or it is too big. With [reportFirst], a Sender Report goes in front of its packets
     * while the round trip is not known yet (at most every [EARLY_REPORT_INTERVAL_US]).
     */
    fun enqueue(data: ByteArray, rtpTimestamp: Long, referenceUs: Long, key: Boolean, nowUs: Long, reportFirst: Boolean = false): Boolean {
        val frameId = lastEnqueuedFrameId + 1
        if (frameId - checkpointFrameId > MAX_UNACKED_FRAMES) return false
        val count = CastRtp.packetCount(data.size)
        if (count < 0) return false
        val media = if (hasFrames) {
            val stepUs = (rtpTimestamp - lastRtpTimestamp).coerceAtLeast(0) * 1_000_000L / timebase
            mediaUs[(lastEnqueuedFrameId and 0xFF).toInt()] + minOf(stepUs, MAX_FRAME_STEP_US)
        } else 0L
        // In flight: from the first frame the receiver has not checked in (the checkpoint's next) to this one.
        val oldest = checkpointFrameId + 1
        val budget = inFlightBudgetUs
        val span = if (oldest <= lastEnqueuedFrameId) media - mediaUs[(oldest and 0xFF).toInt()] else 0L
        if (budget != null && span > budget) {
            refusedInFlight++
            if (firstRefusal == null) {
                firstRefusal = "${span / 1000} ms of media in flight past the ${budget / 1000} ms allowed " +
                    "(${maxInFlightUs / 1000} + round trip ${roundTripUs / 1000} + ${NACK_TURN_US / 1000}); " +
                    "${lastEnqueuedFrameId - checkpointFrameId} frames not checked in, the receiver's checkpoint last moved " +
                    "${(nowUs - checkpointMovedUs) / 1000} ms ago"
            }
            return false
        }
        if (!hasFrames) checkpointMovedUs = nowUs
        mediaUs[(frameId and 0xFF).toInt()] = media
        val encrypted = crypto.crypt(frameId, data)
        val p = Pending(frameId, rtpTimestamp and 0xFFFFFFFFL, key, if (key) frameId else frameId - 1, encrypted, count)
        history[frameId] = p
        lastEnqueuedFrameId = frameId
        if (key) lastKeyFrameId = frameId
        lastRtpTimestamp = rtpTimestamp
        lastReferenceUs = referenceUs
        hasFrames = true
        if (reportFirst && roundTripUs == 0L && nowUs - lastReportUs >= EARLY_REPORT_INTERVAL_US) senderReport(nowUs)?.let(sendPacket)
        for (i in 0 until count) send(p, i, nowUs)
        return true
    }

    /** When the last Sender Report was made (µs), Long.MIN_VALUE / 2 before the first. */
    private var lastReportUs = Long.MIN_VALUE / 2

    private fun send(p: Pending, packetId: Int, nowUs: Long) {
        val packet = CastRtp.packet(
            payloadType = payloadType,
            sequence = sequence,
            rtpTimestamp = p.rtpTimestamp,
            ssrc = ssrc,
            keyFrame = p.key,
            frameId = p.frameId,
            referencedFrameId = p.referencedFrameId,
            packetId = packetId,
            packetCount = p.count,
            data = p.data,
        )
        sequence = (sequence + 1) and 0xFFFF
        p.sentUs[packetId] = nowUs
        packetCount++
        octetCount += packet.size - CastRtp.BASE_HEADER_SIZE
        sendPacket(packet)
    }

    /** A Sender Report as of [nowUs], or null before the first frame (`GetRtcpPacketForImmediateSend`). */
    fun senderReport(nowUs: Long): ByteArray? {
        if (!hasFrames) return null
        val rtp = lastRtpTimestamp + (nowUs - lastReferenceUs) * timebase / 1_000_000L
        val t = ntp.ntp(nowUs)
        lastReportUs = nowUs
        reportTimes[NtpClock.reportId(t)] = nowUs
        while (reportTimes.size > 16) reportTimes.remove(reportTimes.keys.first())
        return CastRtcp.senderReport(ssrc, t, rtp and 0xFFFFFFFFL, packetCount and 0xFFFFFFFFL, octetCount and 0xFFFFFFFFL)
    }

    /** What the receiver asked of the capture. */
    data class Outcome(val pictureLost: Boolean)

    /** Handles a compound RTCP packet from the receiver; NACKed packets are sent again from here. */
    fun onRtcp(packet: ByteArray, nowUs: Long): Outcome {
        if (lastEnqueuedFrameId < 0) {
            // Nothing sent yet: only a PLI can matter (feedback cannot be expanded without a frame id).
            val r = CastRtcp.parse(packet, ssrc, receiverSsrc, 0) ?: return Outcome(false)
            if (r.reportBlock != null || r.pictureLost || r.receiverReferenceNtp != null) lastRtcpUs = nowUs
            if (r.pictureLost) pictureLossRequests++
            return Outcome(r.pictureLost)
        }
        val r = CastRtcp.parse(packet, ssrc, receiverSsrc, lastEnqueuedFrameId) ?: return Outcome(false)
        val concerned = r.receiverReferenceNtp != null || r.reportBlock != null || r.checkpointFrameId != null || r.pictureLost
        if (!concerned) return Outcome(false)
        lastRtcpUs = nowUs
        if (r.pictureLost) pictureLossRequests++
        r.receiverReferenceNtp?.let {
            // Out-of-order RTCP is stale: drop it (Open Screen does the same).
            if (latestReceiverNtp != Long.MIN_VALUE && java.lang.Long.compareUnsigned(it, latestReceiverNtp) < 0) return Outcome(false)
            latestReceiverNtp = it
        }
        r.reportBlock?.let { b ->
            fractionLost = b.fractionLost
            val sentAt = reportTimes[b.lastReportId]
            if (b.lastReportId != 0L && sentAt != null) {
                val measured = maxOf(nowUs - sentAt - b.delaySinceLastReport * 1_000_000L / 65536L, 75L)
                val clamped = minOf(measured, targetDelayMs * 1000L)
                roundTripUs = when {
                    roundTripUs == 0L -> clamped
                    clamped > roundTripUs -> (roundTripUs + clamped) / 2
                    else -> (7 * roundTripUs + clamped) / 8
                }
            }
        }
        r.checkpointFrameId?.let { cp ->
            if (cp <= lastEnqueuedFrameId) {
                if (cp > checkpointFrameId) checkpointMovedUs = nowUs
                while (checkpointFrameId < cp) {
                    checkpointFrameId++
                    history.remove(checkpointFrameId)
                }
                latestExpectedFrameId = maxOf(latestExpectedFrameId, cp)
            }
            receiverPlayoutDelayMs = r.playoutDelayMs
        }
        if (r.acks.isNotEmpty() && r.acks.last() <= lastEnqueuedFrameId) {
            for (id in r.acks) history.remove(id)
            latestExpectedFrameId = maxOf(latestExpectedFrameId, r.acks.last())
        }
        if (r.nacks.isNotEmpty()) retransmit(r.nacks, nowUs)
        val pictureLost = r.pictureLost && !(checkpointFrameId < lastKeyFrameId) // a key frame already in flight
        return Outcome(pictureLost)
    }

    /**
     * Sends the NACKed packets again, within a budget the receiver does not set: not before a round trip since the
     * packet was last sent, and never less than [MIN_RESEND_INTERVAL_US] (the round trip is the receiver's own figure,
     * 0 before it is measured); [MAX_RESENDS_PER_PACKET] times per packet; [MAX_RESENDS_PER_SECOND] packets a second
     * in all. A real receiver's losses stay far below; a forged NACK storm cannot replay the history without end.
     */
    private fun retransmit(nacks: List<Pair<Long, Int>>, nowUs: Long) {
        val tooRecent = nowUs - maxOf(roundTripUs, MIN_RESEND_INTERVAL_US)
        if (nowUs - resendWindowUs >= 1_000_000L) {
            resendWindowUs = nowUs
            resendsInWindow = 0
        }
        for ((frameId, packetId) in nacks) {
            val p = history[frameId] ?: continue
            latestExpectedFrameId = maxOf(latestExpectedFrameId, frameId)
            val ids = if (packetId == CastRtp.ALL_PACKETS_LOST) 0 until p.count else packetId..packetId
            for (i in ids) {
                if (i >= p.count) continue
                if (p.sentUs[i] <= tooRecent) {
                    if (p.resends[i] >= MAX_RESENDS_PER_PACKET || resendsInWindow >= MAX_RESENDS_PER_SECOND) {
                        retransmitsRefused++
                        continue
                    }
                    p.resends[i]++
                    resendsInWindow++
                    send(p, i, nowUs)
                    retransmitted++
                }
            }
        }
    }

    /** Re-sends the newest frame's last packet when the receiver seems not to know about it (`ChooseKickstartPacket`). */
    fun kickstart(nowUs: Long) {
        val at = nextKickstartUs() ?: return
        if (nowUs >= at) history[lastEnqueuedFrameId]?.let { p -> send(p, p.count - 1, nowUs) }
    }

    /** When [kickstart] would next re-send a packet (µs, [nowUs]'s clock), or null while the receiver has every frame. */
    fun nextKickstartUs(): Long? {
        if (latestExpectedFrameId >= lastEnqueuedFrameId) return null
        val p = history[lastEnqueuedFrameId] ?: return null
        return p.sentUs[p.count - 1] + maxOf(targetDelayMs * 1000L / 20, roundTripUs * 2)
    }

    companion object {
        /** Open Screen `kMaxUnackedFrames`: the 8-bit frame ids on the wire cannot span more. */
        const val MAX_UNACKED_FRAMES = 120
        /** Open Screen `kMaxUnpausedFrameDuration`: a longer step between two frames counts as this much in flight. */
        const val MAX_FRAME_STEP_US = 50_000L
        /**
         * Media in flight allowed, in playout delays (100 ms: 300 ms). Open Screen allows 2/3 of one (at least 81.7
         * ms), but it skips a frame before encoding it; here a refused frame stops the picture until the next key
         * frame, so only a link that really stalls (far past what the receiver could still play on time) refuses.
         */
        const val IN_FLIGHT_BUDGETS = 3
        const val MIN_IN_FLIGHT_US = 250_000L
        /** A lost packet's turn on top of the round trip: the receiver's NACK, then its retransmission (µs). */
        const val NACK_TURN_US = 100_000L
        /** A packet is sent again no sooner than this after it was last sent, whatever round trip the receiver reports. */
        const val MIN_RESEND_INTERVAL_US = 5_000L
        /** A packet is sent again this many times at most. */
        const val MAX_RESENDS_PER_PACKET = 10
        /**
         * Packets sent again per second at most, all frames together: about 2.8 MB/s of 1 400-byte packets, past
         * any real loss of a mirroring stream.
         */
        const val MAX_RESENDS_PER_SECOND = 2_000
        /** While the round trip is unknown, a Sender Report goes in front of a frame at most this often. */
        const val EARLY_REPORT_INTERVAL_US = 50_000L
    }
}
