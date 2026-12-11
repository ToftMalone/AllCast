package com.allcast.stream

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import java.io.ByteArrayOutputStream

/**
 * MPEG-2 transport stream muxer for H.264 + AAC (ISO/IEC 13818-1), for DLNA live streams, HLS-TS segments and
 * mpegts.js in a browser (docs/research/dlna-browser.md §2.5):
 * - PAT (PID 0) and PMT (PID 0x1000) before every key frame and at least every [psiIntervalMs];
 * - video on PID 0x100 (stream type 0x1B), AUD prepended to each access unit, SPS/PPS before each IDR,
 *   `random_access_indicator` on IDRs, PCR in the video PID's adaptation field on every frame;
 * - audio on PID 0x101 (stream type 0x0F), one ADTS frame per PES; without video the PCR goes on the audio PID;
 * - continuity counters per PID, adaptation-field stuffing, 33-bit 90 kHz timestamps.
 *
 * Timestamps are rebased: the first frame written is time 0, PTS = time + [ptsDelayMs], PCR = time; audio from before
 * time 0 is dropped. [write] returns whole 188-byte packets.
 */
class TsMuxer(
    private var video: VideoFormat?,
    private var audio: AudioFormat?,
    private val psiIntervalMs: Long = 100,
    private val ptsDelayMs: Long = 200,
) {
    init {
        require(audio == null || audio!!.codec == AudioCodec.Aac) { "MPEG-TS carries AAC audio" }
    }

    private var baseUs = Long.MIN_VALUE
    private val cc = IntArray(0x2000)
    private var lastPsi90k = Long.MIN_VALUE
    private var discontinuity = false
    private var aacConfig = audio?.config?.let { Aac.parseConfig(it) }

    private val pcrPid: Int get() = if (video != null) VIDEO_PID else AUDIO_PID

    /**
     * The stream changes format (encoder restart): PSI again before the next frame. The timeline goes on, so this is
     * no discontinuity; the new SPS/PPS come with the next IDR.
     */
    fun reset(video: VideoFormat?, audio: AudioFormat?) {
        this.video = video
        this.audio = audio
        aacConfig = audio?.config?.let { Aac.parseConfig(it) }
        lastPsi90k = Long.MIN_VALUE
    }

    /** Restarts the timeline at the next frame: the PCR jumps, flagged by `discontinuity_indicator`. */
    fun rebase() {
        baseUs = Long.MIN_VALUE
        discontinuity = true
    }

    /** Packets for [frame] (PSI first when due). Frames of a track the muxer was not given are ignored. */
    fun write(frame: EncodedFrame): ByteArray {
        if (frame.track == Track.Video && video == null) return ByteArray(0)
        if (frame.track == Track.Audio && audio == null) return ByteArray(0)
        if (baseUs == Long.MIN_VALUE) baseUs = frame.ptsUs
        // Audio encoded before the first frame (the key frame an HLS segment starts on) but delivered after it: drop it.
        // Clamped to 0 it would put several AAC frames on the same PTS, and a player can wait forever to sync them.
        if (frame.track == Track.Audio && frame.ptsUs < baseUs) return ByteArray(0)
        val t90 = ((frame.ptsUs - baseUs).coerceAtLeast(0) * 9 / 100)
        val pts = (t90 + ptsDelayMs * 90) and MASK_33
        val out = ByteArrayOutputStream(frame.data.size + 1024)
        val key = frame.track == Track.Video && frame.key
        if (key || lastPsi90k == Long.MIN_VALUE || t90 - lastPsi90k >= psiIntervalMs * 90) {
            out.write(psiPacket(PAT_PID, pat()))
            out.write(psiPacket(PMT_PID, pmt()))
            lastPsi90k = t90
        }
        when (frame.track) {
            Track.Video -> {
                val es = videoPayload(frame)
                writePes(out, VIDEO_PID, 0xE0, es, pts, pcr = if (pcrPid == VIDEO_PID) t90 else null, randomAccess = frame.key, bounded = false)
            }
            Track.Audio -> {
                val cfg = aacConfig ?: return out.toByteArray()
                writePes(out, AUDIO_PID, 0xC0, Aac.withAdts(cfg, frame.data), pts, pcr = if (pcrPid == AUDIO_PID) t90 else null, randomAccess = true, bounded = true)
            }
        }
        return out.toByteArray()
    }

    /** AUD first; SPS and PPS before an IDR that lacks them. */
    private fun videoPayload(frame: EncodedFrame): ByteArray {
        val nals = H264.nals(frame.data)
        val body = ArrayList<ByteArray>(nals.size + 3)
        val hasSps = nals.any { H264.type(it) == H264.NAL_SPS }
        if (frame.key && !hasSps) video?.let { body += it.sps; body += it.pps }
        body += nals.filter { H264.type(it) != H264.NAL_AUD }
        return H264.AUD + H264.annexB(body)
    }

    private fun writePes(
        out: ByteArrayOutputStream,
        pid: Int,
        streamId: Int,
        es: ByteArray,
        pts: Long,
        pcr: Long?,
        randomAccess: Boolean,
        bounded: Boolean,
    ) {
        val headerLen = 14
        val pesLength = es.size + 8
        val pes = ByteArray(headerLen + es.size)
        pes[0] = 0; pes[1] = 0; pes[2] = 1
        pes[3] = streamId.toByte()
        // Video may be longer than 65535 bytes: 0 means unbounded (allowed for video in TS).
        val len = if (!bounded && pesLength > 0xFFFF) 0 else pesLength
        pes[4] = (len shr 8).toByte(); pes[5] = len.toByte()
        pes[6] = 0x80.toByte() // '10', not scrambled, no priority, not aligned, no copyright, original
        pes[7] = 0x80.toByte() // PTS only (no B-frames: DTS = PTS)
        pes[8] = 5
        writeTimestamp(pes, 9, 0x2, pts)
        System.arraycopy(es, 0, pes, headerLen, es.size)
        packetize(out, pid, pes, pcr, randomAccess)
    }

    private fun packetize(out: ByteArrayOutputStream, pid: Int, pes: ByteArray, pcr: Long?, randomAccess: Boolean) {
        var pos = 0
        var first = true
        while (pos < pes.size) {
            val packet = ByteArray(PACKET_SIZE)
            val af = ByteArrayOutputStream()
            var flags = 0
            if (first) {
                if (discontinuity && pid == pcrPid) flags = flags or 0x80
                if (randomAccess) flags = flags or 0x40
                if (pcr != null) flags = flags or 0x10
            }
            if (flags != 0) {
                af.write(0) // length, patched below
                af.write(flags)
                if (first && pcr != null) af.write(pcrBytes(pcr))
            }
            var afBytes = af.toByteArray()
            val remaining = pes.size - pos
            var room = PACKET_SIZE - 4 - afBytes.size
            if (remaining < room) {
                // Stuff the adaptation field so the payload ends the packet exactly.
                val stuffing = room - remaining
                afBytes = if (afBytes.isEmpty()) {
                    if (stuffing == 1) byteArrayOf(0) else ByteArray(stuffing).also { it[1] = 0; for (i in 2 until stuffing) it[i] = 0xFF.toByte() }
                } else afBytes + ByteArray(stuffing) { 0xFF.toByte() }
                room = remaining
            }
            if (afBytes.isNotEmpty()) afBytes[0] = (afBytes.size - 1).toByte()
            val afc = if (afBytes.isNotEmpty()) 0x30 else 0x10
            packet[0] = SYNC
            packet[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            packet[2] = pid.toByte()
            packet[3] = (afc or nextCc(pid)).toByte()
            System.arraycopy(afBytes, 0, packet, 4, afBytes.size)
            System.arraycopy(pes, pos, packet, 4 + afBytes.size, room)
            out.write(packet)
            pos += room
            first = false
        }
        if (pid == pcrPid) discontinuity = false
    }

    private fun nextCc(pid: Int): Int {
        val v = cc[pid]
        cc[pid] = (v + 1) and 0xF
        return v
    }

    private fun pcrBytes(pcr90k: Long): ByteArray {
        val base = pcr90k and MASK_33
        val ext = 0
        return byteArrayOf(
            (base shr 25).toByte(),
            (base shr 17).toByte(),
            (base shr 9).toByte(),
            (base shr 1).toByte(),
            (((base and 1) shl 7) or 0x7E or (ext shr 8).toLong()).toByte(),
            ext.toByte(),
        )
    }

    private fun psiPacket(pid: Int, section: ByteArray): ByteArray {
        val p = ByteArray(PACKET_SIZE) { 0xFF.toByte() }
        p[0] = SYNC
        p[1] = (0x40 or (pid shr 8)).toByte()
        p[2] = pid.toByte()
        p[3] = (0x10 or nextCc(pid)).toByte()
        p[4] = 0 // pointer_field
        System.arraycopy(section, 0, p, 5, section.size)
        return p
    }

    private fun pat(): ByteArray = section(
        0x00, 0x0001,
        byteArrayOf(0x00, 0x01, (0xE0 or (PMT_PID shr 8)).toByte(), PMT_PID.toByte()),
    )

    private fun pmt(): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(0xE0 or (pcrPid shr 8)); body.write(pcrPid and 0xFF)
        body.write(0xF0); body.write(0x00) // program_info_length 0
        if (video != null) { body.write(0x1B); body.write(0xE0 or (VIDEO_PID shr 8)); body.write(VIDEO_PID and 0xFF); body.write(0xF0); body.write(0) }
        if (audio != null) { body.write(0x0F); body.write(0xE0 or (AUDIO_PID shr 8)); body.write(AUDIO_PID and 0xFF); body.write(0xF0); body.write(0) }
        return section(0x02, 0x0001, body.toByteArray())
    }

    /** A long-form PSI section (version 0, current, section 0 of 0) with its CRC. */
    private fun section(tableId: Int, idExtension: Int, body: ByteArray): ByteArray {
        val length = 5 + body.size + 4
        val s = ByteArrayOutputStream()
        s.write(tableId)
        s.write(0xB0 or (length shr 8)); s.write(length and 0xFF)
        s.write(idExtension shr 8); s.write(idExtension and 0xFF)
        s.write(0xC1) // reserved, version 0, current_next 1
        s.write(0); s.write(0)
        s.write(body)
        val bytes = s.toByteArray()
        val crc = crc32(bytes)
        return bytes + byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
    }

    companion object {
        const val PACKET_SIZE = 188
        const val SYNC: Byte = 0x47
        const val PAT_PID = 0
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x100
        const val AUDIO_PID = 0x101

        /** The null packet's PID (ISO/IEC 13818-1 §2.4.3.3, Table 2-3): demuxers discard these packets unread. */
        const val NULL_PID = 0x1FFF
        private const val MASK_33 = (1L shl 33) - 1

        /**
         * One null packet: PID 0x1FFF, payload only (`adaptation_field_control` 01), no payload_unit_start, continuity
         * counter 0 (undefined for null packets, §2.4.3.3), 184 bytes of 0xFF. It carries no PCR and no PES, so it may
         * sit between any two packets of the mux without touching another PID's continuity or timing: it pads the
         * byte rate of a live stream (stream/LiveResource.kt, LivePadding).
         */
        fun nullPacket(): ByteArray = ByteArray(PACKET_SIZE) { 0xFF.toByte() }.also {
            it[0] = SYNC
            it[1] = (NULL_PID shr 8).toByte()
            it[2] = NULL_PID.toByte()
            it[3] = 0x10
        }

        /** A 33-bit timestamp in 5 bytes with its 4-bit prefix and marker bits. */
        fun writeTimestamp(b: ByteArray, at: Int, prefix: Int, ts: Long) {
            b[at] = ((prefix shl 4) or (((ts shr 30) and 0x7).toInt() shl 1) or 1).toByte()
            b[at + 1] = (ts shr 22).toByte()
            b[at + 2] = ((((ts shr 15) and 0x7F).toInt() shl 1) or 1).toByte()
            b[at + 3] = (ts shr 7).toByte()
            b[at + 4] = (((ts and 0x7F).toInt() shl 1) or 1).toByte()
        }

        private val CRC_TABLE = IntArray(256) { i ->
            var c = i shl 24
            repeat(8) { c = if (c and 0x80000000.toInt() != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
            c
        }

        /** CRC-32/MPEG-2: polynomial 0x04C11DB7, init 0xFFFFFFFF, not reflected, no final XOR. */
        fun crc32(data: ByteArray, from: Int = 0, to: Int = data.size): Int {
            var crc = -1
            for (i in from until to) crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
            return crc
        }
    }
}
