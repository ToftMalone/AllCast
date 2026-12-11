package com.allcast.protocol.googlecast

/**
 * Cast Streaming's RTP and RTCP wire formats, as Open Screen writes and reads them (`cast/streaming/impl/
 * rtp_defines.h`, `rtp_packetizer.cc`, `sender_report_builder.cc`, `compound_rtcp_parser.cc`, `rtcp_common.cc`).
 *
 * Cast does NOT use RFC 6184 (H.264 FU-A) nor any codec-specific payload format: a whole encoded (then encrypted)
 * frame is cut into equal chunks, each behind a 12-byte RTP header and a Cast header that names the frame (8-bit
 * frame id), the packet within it and the last packet id. Frame ids are 64-bit counters truncated to 8 bits on the
 * wire and expanded back with [FrameIds].
 */
object CastRtp {
    /** Ethernet MTU minus IPv4 and UDP headers (`kMaxRtpPacketSizeForIpv4UdpOnEthernet`). */
    const val MAX_PACKET_SIZE = 1500 - 20 - 8

    /** 12 bytes of RTP, 7 of Cast header, 1 of reference frame id (`RtpPacketizer::kBaseRtpHeaderSize`). */
    const val BASE_HEADER_SIZE = 19

    /** Room kept for the Adaptive Latency extension (`kMaxRtpHeaderSize`). */
    const val MAX_HEADER_SIZE = BASE_HEADER_SIZE + 4

    /** Payload bytes per packet: every packet but the last carries exactly this many. */
    const val MAX_PAYLOAD = MAX_PACKET_SIZE - MAX_HEADER_SIZE

    const val ALL_PACKETS_LOST = 0xFFFF
    const val MAX_PACKET_ID = ALL_PACKETS_LOST - 1

    // Payload types (`RtpPayloadType`), and the values legacy Chrome senders always use because some Android TV
    // receivers require them whatever the codec (`kAudioHackForAndroidTV`, `kVideoHackForAndroidTV`).
    const val PT_AUDIO_OPUS = 96
    const val PT_AUDIO_AAC = 97
    const val PT_VIDEO_VP8 = 100
    const val PT_VIDEO_H264 = 101
    const val PT_AUDIO_ANDROID_TV = 127
    const val PT_VIDEO_ANDROID_TV = 96

    /** Packets for a frame of [size] bytes (at least one, even for an empty frame); -1 when it is too big. */
    fun packetCount(size: Int): Int {
        val n = maxOf(1, (size + MAX_PAYLOAD - 1) / MAX_PAYLOAD)
        return if (n <= MAX_PACKET_ID) n else -1
    }

    /**
     * One packet of an encrypted frame (`RtpPacketizer::GeneratePacket`). [newPlayoutDelayMs] > 0 adds the Adaptive
     * Latency extension, on packet 0 only.
     */
    fun packet(
        payloadType: Int,
        sequence: Int,
        rtpTimestamp: Long,
        ssrc: Long,
        keyFrame: Boolean,
        frameId: Long,
        referencedFrameId: Long,
        packetId: Int,
        packetCount: Int,
        data: ByteArray,
        newPlayoutDelayMs: Int = 0,
    ): ByteArray {
        val last = packetId == packetCount - 1
        val withLatency = packetId == 0 && newPlayoutDelayMs > 0
        val start = MAX_PAYLOAD * packetId
        val chunk = if (last) data.size - start else MAX_PAYLOAD
        val out = ByteArray(BASE_HEADER_SIZE + (if (withLatency) 4 else 0) + chunk)
        var i = 0
        fun u8(v: Int) { out[i++] = v.toByte() }
        fun u16(v: Int) { u8(v ushr 8); u8(v) }
        fun u32(v: Long) { u16((v ushr 16).toInt() and 0xFFFF); u16(v.toInt() and 0xFFFF) }
        u8(0x80)
        u8((if (last) 0x80 else 0) or (payloadType and 0x7F))
        u16(sequence and 0xFFFF)
        u32(rtpTimestamp and 0xFFFFFFFFL)
        u32(ssrc and 0xFFFFFFFFL)
        u8((if (keyFrame) 0x80 else 0) or 0x40 or (if (withLatency) 1 else 0))
        u8(frameId.toInt() and 0xFF)
        u16(packetId)
        u16(packetCount - 1)
        u8(referencedFrameId.toInt() and 0xFF)
        if (withLatency) {
            u16((1 shl 10) or 2)
            u16(newPlayoutDelayMs)
        }
        System.arraycopy(data, start, out, i, chunk)
        return out
    }

    /** The header fields of a Cast RTP packet (`RtpPacketParser`), for tests and fake receivers. */
    data class Parsed(
        val marker: Boolean,
        val payloadType: Int,
        val sequence: Int,
        val rtpTimestamp: Long,
        val ssrc: Long,
        val keyFrame: Boolean,
        val frameIdLow8: Int,
        val packetId: Int,
        val maxPacketId: Int,
        val referencedFrameIdLow8: Int?,
        val newPlayoutDelayMs: Int,
        val payload: ByteArray,
    )

    fun parse(p: ByteArray): Parsed? {
        if (p.size < 18 || (p[0].toInt() and 0xFF) != 0x80) return null
        fun u8(i: Int) = p[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun u32(i: Int) = (u16(i).toLong() shl 16) or u16(i + 2).toLong()
        val b12 = u8(12)
        var i = 18
        val hasRef = b12 and 0x40 != 0
        val ref = if (hasRef) { if (p.size < 19) return null; u8(i++) } else null
        var delay = 0
        repeat(b12 and 0x3F) {
            if (p.size < i + 2) return null
            val typeAndSize = u16(i)
            i += 2
            val size = typeAndSize and 0x3FF
            if (p.size < i + size) return null
            if (typeAndSize ushr 10 == 1 && size >= 2) delay = u16(i)
            i += size
        }
        return Parsed(
            marker = u8(1) and 0x80 != 0,
            payloadType = u8(1) and 0x7F,
            sequence = u16(2),
            rtpTimestamp = u32(4),
            ssrc = u32(8),
            keyFrame = b12 and 0x80 != 0,
            frameIdLow8 = u8(13),
            packetId = u16(14),
            maxPacketId = u16(16),
            referencedFrameIdLow8 = ref,
            newPlayoutDelayMs = delay,
            payload = p.copyOfRange(i, p.size),
        )
    }
}

/** Expansion of truncated 8-bit frame ids (Open Screen `ExpandedValueBase`). */
object FrameIds {
    /** The id ≤ [max] whose lower 8 bits are [low8]. */
    fun expandLessThanOrEqual(max: Long, low8: Int): Long {
        val c = (max and 0xFF.toLong().inv()) or (low8 and 0xFF).toLong()
        return if (c > max) c - 256 else c
    }

    /** The id > [ref] whose lower 8 bits are [low8]. */
    fun expandGreaterThan(ref: Long, low8: Int): Long {
        val c = (ref and 0xFF.toLong().inv()) or (low8 and 0xFF).toLong()
        return if (c <= ref) c + 256 else c
    }
}

/** NTP timestamps (64-bit: seconds since 1900 in the upper half, fraction in the lower), from a µs clock. */
class NtpClock(
    /** Wall-clock µs since 1970 at [monoBaseUs]. */
    private val wallBaseUs: Long = System.currentTimeMillis() * 1000,
    /** The monotonic µs (System.nanoTime / 1000, the frames' clock) when [wallBaseUs] was read. */
    private val monoBaseUs: Long = System.nanoTime() / 1000,
) {
    fun ntp(monoUs: Long): Long {
        val unixUs = wallBaseUs + (monoUs - monoBaseUs)
        val seconds = Math.floorDiv(unixUs, 1_000_000L) + NTP_UNIX_OFFSET_S
        val frac = Math.floorMod(unixUs, 1_000_000L)
        return (seconds shl 32) or ((frac shl 32) / 1_000_000L)
    }

    companion object {
        const val NTP_UNIX_OFFSET_S = 2_208_988_800L

        /** The report id a receiver echoes: the middle 32 bits of the NTP timestamp (`ToStatusReportId`). */
        fun reportId(ntp: Long): Long = (ntp ushr 16) and 0xFFFFFFFFL
    }
}

/** RTCP as a Cast Streaming sender writes and reads it. */
object CastRtcp {
    const val SENDER_REPORT = 200
    const val RECEIVER_REPORT = 201
    const val APPLICATION_DEFINED = 204
    const val PAYLOAD_SPECIFIC = 206
    const val EXTENDED_REPORTS = 207
    const val SUBTYPE_PLI = 1
    const val SUBTYPE_FEEDBACK = 15
    private const val CAST = 0x43415354L // 'C' 'A' 'S' 'T'
    private const val CST2 = 0x43535432L // 'C' 'S' 'T' '2'

    /** A Sender Report with no report block (`SenderReportBuilder::BuildPacket`). */
    fun senderReport(ssrc: Long, ntp: Long, rtpTimestamp: Long, packetCount: Long, octetCount: Long): ByteArray {
        val out = ByteArray(28)
        out[0] = 0x80.toByte()
        out[1] = SENDER_REPORT.toByte()
        out[2] = 0
        out[3] = 6
        put32(out, 4, ssrc)
        put32(out, 8, ntp ushr 32)
        put32(out, 12, ntp)
        put32(out, 16, rtpTimestamp)
        put32(out, 20, packetCount)
        put32(out, 24, octetCount)
        return out
    }

    private fun put32(b: ByteArray, at: Int, v: Long) {
        b[at] = (v ushr 24).toByte(); b[at + 1] = (v ushr 16).toByte(); b[at + 2] = (v ushr 8).toByte(); b[at + 3] = v.toByte()
    }

    /** `RtcpReportBlock` from a receiver report about our stream. */
    data class ReportBlock(
        val fractionLost: Int,
        val cumulativeLost: Int,
        val highestSequence: Long,
        val jitter: Long,
        /** Middle 32 bits of the NTP time of our last sender report, 0 when none was received. */
        val lastReportId: Long,
        /** In 1/65536 s. */
        val delaySinceLastReport: Long,
    )

    /** What one compound RTCP packet from the receiver says to this stream (null fields: not in it). */
    data class Report(
        val receiverReferenceNtp: Long? = null,
        val reportBlock: ReportBlock? = null,
        val checkpointFrameId: Long? = null,
        val playoutDelayMs: Int? = null,
        /** Frames received beyond the checkpoint (CST2 ACK bit vector), sorted. */
        val acks: List<Long> = emptyList(),
        /** (frame id, packet id or [CastRtp.ALL_PACKETS_LOST]), sorted and de-duplicated as Open Screen does. */
        val nacks: List<Pair<Long, Int>> = emptyList(),
        val pictureLost: Boolean = false,
    )

    /**
     * Parses a compound RTCP packet for the stream from [senderSsrc] to [receiverSsrc] (`CompoundRtcpParser::Parse`).
     * Parts addressed to other SSRCs are ignored. Null when the packet is malformed.
     */
    fun parse(buf: ByteArray, senderSsrc: Long, receiverSsrc: Long, maxFeedbackFrameId: Long): Report? {
        var refNtp: Long? = null
        var block: ReportBlock? = null
        var checkpoint: Long? = null
        var delay: Int? = null
        var acks = ArrayList<Long>()
        var nacks = ArrayList<Pair<Long, Int>>()
        var pli = false
        var pos = 0
        fun u8(i: Int) = buf[i].toInt() and 0xFF
        fun u16(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun u32(i: Int) = (u16(i).toLong() shl 16) or u16(i + 2).toLong()
        while (pos < buf.size) {
            if (buf.size - pos < 4) return null
            val b0 = u8(pos)
            if (b0 ushr 5 != 0b100) return null
            val countOrSubtype = b0 and 0x1F
            val type = u8(pos + 1)
            if (type !in 200..207 || type == 203 || type == 205) return null
            val len = u16(pos + 2) * 4
            val p = pos + 4
            if (buf.size - p < len) return null
            val end = p + len
            pos = end
            when (type) {
                RECEIVER_REPORT -> {
                    if (len < 4) return null
                    if (u32(p) != receiverSsrc) continue
                    if (len < 4 + 24 * countOrSubtype) return null
                    for (k in 0 until countOrSubtype) {
                        val q = p + 4 + 24 * k
                        if (u32(q) != senderSsrc) continue
                        val lost = u32(q + 4)
                        block = ReportBlock(
                            fractionLost = (lost ushr 24).toInt(),
                            cumulativeLost = (lost and 0xFFFFFF).toInt(),
                            highestSequence = u32(q + 8),
                            jitter = u32(q + 12),
                            lastReportId = u32(q + 16),
                            delaySinceLastReport = u32(q + 20),
                        )
                        break
                    }
                }
                APPLICATION_DEFINED -> if (len < 8) return null // Receiver logs: not used by this sender.
                PAYLOAD_SPECIFIC -> when (countOrSubtype) {
                    SUBTYPE_PLI -> {
                        if (len < 8) return null
                        if (u32(p) == receiverSsrc && u32(p + 4) == senderSsrc) pli = true
                    }
                    SUBTYPE_FEEDBACK -> {
                        if (len < 16) return null
                        if (u32(p) != receiverSsrc || u32(p + 4) != senderSsrc) continue
                        if (u32(p + 8) != CAST) return null
                        val fid = FrameIds.expandLessThanOrEqual(maxFeedbackFrameId, u8(p + 12))
                        val lossFields = u8(p + 13)
                        val pd = u16(p + 14)
                        if (checkpoint != null && checkpoint > fid) continue
                        checkpoint = fid
                        delay = pd
                        acks = ArrayList()
                        nacks = ArrayList()
                        var q = p + 16
                        if (end - q < 4 * lossFields) return null
                        repeat(lossFields) {
                            val frame = FrameIds.expandGreaterThan(fid, u8(q))
                            var packet = u16(q + 1)
                            var bits = u8(q + 3)
                            q += 4
                            nacks += frame to packet
                            if (packet != CastRtp.ALL_PACKETS_LOST) {
                                while (bits != 0) {
                                    packet++
                                    if (bits and 1 != 0) nacks += frame to packet
                                    bits = bits ushr 1
                                }
                            }
                        }
                        if (end - q >= 6 && u32(q) == CST2) {
                            val octets = u8(q + 5)
                            q += 6
                            if (end - q < octets) return null
                            var first = fid + 2
                            repeat(octets) { k ->
                                var bits = u8(q + k)
                                var f = first
                                while (bits != 0) {
                                    if (bits and 1 != 0) acks += f
                                    f++
                                    bits = bits ushr 1
                                }
                                first += 8
                            }
                        }
                    }
                    else -> Unit
                }
                EXTENDED_REPORTS -> {
                    if (len < 4) return null
                    if (u32(p) != receiverSsrc) continue
                    var q = p + 4
                    while (q < end) {
                        if (end - q < 4) return null
                        val blockType = u8(q)
                        val size = u16(q + 2) * 4
                        q += 4
                        if (end - q < size) return null
                        if (blockType == 4) {
                            if (size != 8) return null
                            refNtp = (u32(q) shl 32) or u32(q + 4)
                        }
                        q += size
                    }
                }
                else -> Unit
            }
        }
        return Report(refNtp, block, checkpoint, delay, acks, canonical(nacks), pli)
    }

    /** Sorted with « all packets » first in each frame, duplicates and packets covered by « all » removed. */
    private fun canonical(n: List<Pair<Long, Int>>): List<Pair<Long, Int>> {
        val sorted = n.sortedWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { (it.second + 1) and 0xFFFF })
        val out = ArrayList<Pair<Long, Int>>()
        for (x in sorted) {
            val k = out.lastOrNull()
            if (k == null || x.first != k.first || (k.second != CastRtp.ALL_PACKETS_LOST && x.second != k.second)) out += x
        }
        return out
    }
}
