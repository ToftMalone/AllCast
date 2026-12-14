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
 * - RTCP: a Sender Report on request ([senderReport]); receiver reports give the round-trip time, Cast feedback the
 *   receiver's playout delay, PLI asks for a key frame.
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
    }

    private val history = HashMap<Long, Pending>()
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

    /** The id of the last frame sent, -1 before the first. */
    val lastFrameId: Long get() = lastEnqueuedFrameId

    /** Whether the receiver acknowledged frame [frameId] (by its checkpoint or by name). */
    fun isAcked(frameId: Long): Boolean =
        frameId in 0..lastEnqueuedFrameId && (frameId <= checkpointFrameId || frameId !in history)

    /** Frames in flight: sent and not acknowledged. */
    val inFlight: Int get() = history.size

    /**
     * Sends a frame. [referenceUs] is its capture time (monotonic µs), [rtpTimestamp] its RTP time. Returns false
     * when it was not sent: too many frames are waiting for acknowledgement (`kMaxUnackedFrames`), or it is too big.
     */
    fun enqueue(data: ByteArray, rtpTimestamp: Long, referenceUs: Long, key: Boolean, nowUs: Long): Boolean {
        val frameId = lastEnqueuedFrameId + 1
        if (frameId - checkpointFrameId > MAX_UNACKED_FRAMES) return false
        val count = CastRtp.packetCount(data.size)
        if (count < 0) return false
        val encrypted = crypto.crypt(frameId, data)
        val p = Pending(frameId, rtpTimestamp and 0xFFFFFFFFL, key, if (key) frameId else frameId - 1, encrypted, count)
        history[frameId] = p
        lastEnqueuedFrameId = frameId
        if (key) lastKeyFrameId = frameId
        lastRtpTimestamp = rtpTimestamp
        lastReferenceUs = referenceUs
        hasFrames = true
        for (i in 0 until count) send(p, i, nowUs)
        return true
    }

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
            return Outcome(r.pictureLost)
        }
        val r = CastRtcp.parse(packet, ssrc, receiverSsrc, lastEnqueuedFrameId) ?: return Outcome(false)
        val concerned = r.receiverReferenceNtp != null || r.reportBlock != null || r.checkpointFrameId != null || r.pictureLost
        if (!concerned) return Outcome(false)
        lastRtcpUs = nowUs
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

    private fun retransmit(nacks: List<Pair<Long, Int>>, nowUs: Long) {
        val tooRecent = nowUs - roundTripUs
        for ((frameId, packetId) in nacks) {
            val p = history[frameId] ?: continue
            latestExpectedFrameId = maxOf(latestExpectedFrameId, frameId)
            val ids = if (packetId == CastRtp.ALL_PACKETS_LOST) 0 until p.count else packetId..packetId
            for (i in ids) {
                if (i >= p.count) continue
                if (p.sentUs[i] <= tooRecent) {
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
    }
}
