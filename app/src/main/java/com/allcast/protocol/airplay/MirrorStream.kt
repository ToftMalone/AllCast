package com.allcast.protocol.airplay

import com.allcast.cast.LinkHealth
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.FrameSubscription
import com.allcast.capture.Track
import com.allcast.protocol.airplay.crypto.ChaCha20Poly1305
import com.allcast.protocol.airplay.crypto.ChaChaPoly
import com.allcast.protocol.airplay.crypto.Hkdf
import com.allcast.model.VideoCodec
import com.allcast.stream.H264
import com.allcast.stream.H265
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The clock of the live screen: the monotonic clock (System.nanoTime, the base of the capture's `ptsUs`). Frame
 * headers carry it as NTP 32.32 seconds with no epoch; the timing port answers with the same clock plus the NTP epoch,
 * which the receiver takes off again, so both land on one time base (doubletake `internal/airplay/mirror.go`
 * `ntpBootTimestamp` lines 3053-3059 and `respondToNTPTiming` lines 2723-2784, commit 3c768321).
 */
internal object MirrorClock {
    /** [ns] of the monotonic clock as NTP 32.32 seconds, without the epoch (frame headers). */
    fun ntp(ns: Long): Long {
        val t = maxOf(ns, 0L)
        val sec = t / 1_000_000_000L
        val frac = ((t % 1_000_000_000L) shl 32) / 1_000_000_000L
        return (sec shl 32) or frac
    }

    /** Now, for the timing port: [ntp] of the same clock plus the NTP epoch. */
    fun timingNow(): Long = ntp(System.nanoTime()) + (TimingResponder.NTP_EPOCH_OFFSET shl 32)
}

/**
 * The live screen's wire format on the data connection (`dataPort` of the type-110 stream SETUP), as Apple's senders
 * write it (the 128-byte `APScreenProtocolHeader`): doubletake `internal/airplay/mirror.go` `sendCodecFrame` lines
 * 2211-2250, `sendFrame` lines 2263-2330, `dataHeartbeatLoop` lines 2410-2440; UxPlay `lib/raop_rtp_mirror.c` reads the
 * same header (size LE at 0, type at 4, NTP time LE at 8).
 *
 * - Codec packet, in the clear: size, type 1, option 0x16 0x01 (H.264 `avcC`), the NTP time, the picture size as
 *   little-endian floats at 16, 40 and 56; the payload is the `avcC` record.
 * - Picture: size (with the 16-byte tag), type 0, 0x10 at byte 5 for an IDR, the NTP time; the payload is the access
 *   unit in AVCC (4-byte lengths, no SPS/PPS/AUD), sealed with ChaCha20-Poly1305, the 128-byte header as AAD, the
 *   nonce 4 zero bytes then a 64-bit little-endian counter from 0 ([ChaCha20Poly1305.counterNonce]).
 * - Heartbeat: a bare header, type 2, 0x1E at byte 6, about once a second after the first picture.
 * - HEVC (receivers with features bit 42, ScreenMultiCodec, only): the codec packet's option byte is 0x1E instead of
 *   0x16 and its payload an ISO `hvc1` sample entry holding the `hvcC` record ([H265.sampleEntry]); pictures are the
 *   HEVC units with 4-byte lengths, without VPS, SPS, PPS and AUD (doubletake `mirror.go` `sendCodecFrame` lines
 *   2208-2223 and `mirror_hevc.go`; UxPlay `raop_rtp_mirror.c` reads it the same way: `hvc1` at 4, the VPS at 0x75).
 *
 * The key ([key]) is HKDF-SHA512 of the pair-verify X25519 secret, salt `DataStream-Salt` + the stream's
 * `streamConnectionID` in unsigned decimal, info `DataStream-Output-Encryption-Key` (doubletake `mirror.go`
 * `deriveChaChaKey` lines 2395-2408, used for receivers with CoreUtils pairing, lines 1488-1508). FairPlay's AES-CTR key
 * holder (UxPlay `lib/mirror_buffer.c` lines 52-63) is for receivers with feature bit 14: not used here.
 */
object MirrorFraming {
    const val HEADER = 128
    const val TYPE_PICTURE = 0
    const val TYPE_CODEC = 1
    const val TYPE_HEARTBEAT = 2

    const val SALT = "DataStream-Salt"
    const val INFO = "DataStream-Output-Encryption-Key"

    fun key(shared: ByteArray, streamConnectionId: Long): ByteArray =
        Hkdf.sha512(shared, SALT + java.lang.Long.toUnsignedString(streamConnectionId), INFO)

    /** Byte 6 of a codec packet: H.264's `avcC`, HEVC's `hvc1` sample entry. */
    const val OPTION_H264 = 0x16
    const val OPTION_HEVC = 0x1E

    fun codecHeader(payloadSize: Int, ntp: Long, width: Int, height: Int, codec: VideoCodec = VideoCodec.H264): ByteArray {
        val h = ByteArray(HEADER)
        putInt(h, 0, payloadSize)
        h[4] = TYPE_CODEC.toByte()
        h[6] = (if (codec == VideoCodec.Hevc) OPTION_HEVC else OPTION_H264).toByte()
        h[7] = 0x01
        putLong(h, 8, ntp)
        for (off in intArrayOf(16, 40, 56)) {
            putInt(h, off, java.lang.Float.floatToIntBits(width.toFloat()))
            putInt(h, off + 4, java.lang.Float.floatToIntBits(height.toFloat()))
        }
        return h
    }

    /** The header of a picture whose sealed payload (AVCC + tag) is [sealedSize] bytes. */
    fun pictureHeader(sealedSize: Int, idr: Boolean, ntp: Long): ByteArray =
        ByteArray(HEADER).also { pictureHeader(it, sealedSize, idr, ntp) }

    /** [pictureHeader] written at the start of [frame] (zeros elsewhere in its first [HEADER] bytes). */
    fun pictureHeader(frame: ByteArray, sealedSize: Int, idr: Boolean, ntp: Long) {
        putInt(frame, 0, sealedSize)
        frame[4] = TYPE_PICTURE.toByte()
        frame[5] = if (idr) 0x10 else 0
        putLong(frame, 8, ntp)
    }

    /**
     * A whole picture packet in one array: the header, then the access unit [annexB] as AVCC ([avccSize] bytes, its
     * SPS, PPS and AUD left out) sealed in place by [cipher] for frame [counter], the header as additional data, then
     * the tag. Nothing copied but the units themselves, once.
     */
    fun picture(
        cipher: ChaChaPoly, counter: Long, annexB: ByteArray, avccSize: Int, idr: Boolean, ntp: Long,
        codec: VideoCodec = VideoCodec.H264,
    ): ByteArray {
        val frame = ByteArray(HEADER + avccSize + ChaCha20Poly1305.TAG_BYTES)
        pictureHeader(frame, avccSize + ChaCha20Poly1305.TAG_BYTES, idr, ntp)
        if (codec == VideoCodec.Hevc) H265.writeLengthPrefixed(annexB, frame, HEADER)
        else H264.writeAvcc(annexB, H264.SKIP_PARAMETERS, frame, HEADER)
        cipher.seal(counter, frame, 0, HEADER, frame, HEADER, avccSize, HEADER + avccSize)
        return frame
    }

    fun heartbeat(): ByteArray = ByteArray(HEADER).also { it[4] = TYPE_HEARTBEAT.toByte(); it[6] = 0x1E }

    /** The picture [avcc] sealed for frame [counter]: ciphertext then tag. */
    fun seal(key: ByteArray, counter: Long, header: ByteArray, avcc: ByteArray): ByteArray =
        ChaCha20Poly1305.seal(key, ChaCha20Poly1305.counterNonce(counter), avcc, header)

    /**
     * The `avcC` record of [sps] and [pps] (ISO 14496-15 §5.2.4.1, 4-byte lengths), followed by the 4-byte trailer
     * doubletake sends (`buildAVCCConfig`, `mirror.go` lines 2173-2191).
     */
    fun avcC(sps: ByteArray, pps: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(1)
        write(sps[1].toInt() and 0xFF); write(sps[2].toInt() and 0xFF); write(sps[3].toInt() and 0xFF)
        write(0xFF)
        write(0xE1); write(sps.size ushr 8); write(sps.size and 0xFF); write(sps)
        write(1); write(pps.size ushr 8); write(pps.size and 0xFF); write(pps)
        write(byteArrayOf(2, 0, 0, 0))
    }.toByteArray()

    fun int(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    fun long(b: ByteArray, off: Int): Long =
        (int(b, off).toLong() and 0xFFFFFFFFL) or (int(b, off + 4).toLong() shl 32)

    private fun putInt(b: ByteArray, off: Int, v: Int) {
        for (i in 0 until 4) b[off + i] = (v ushr (8 * i)).toByte()
    }

    private fun putLong(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = (v ushr (8 * i)).toByte()
    }
}

/**
 * The data connection of the live screen: H.264 from the capture ([FrameBus], one subscription, video only) to the
 * receiver, framed and sealed by [MirrorFraming]. One thread writes the pictures, one the heartbeat, one watches the
 * connection: the receiver closing it ends the stream ([onClosed], null for a plain close, else the error). A
 * consumer that falls [MAX_LAG_MS] behind restarts at the next key frame (the bus asks the encoder for one), which
 * keeps the picture live rather than late.
 *
 * Timestamps: each picture is stamped with its capture time ([EncodedFrame.ptsUs], monotonic) plus [leadNs], the
 * playout lead announced as `latencyMs` (doubletake `frameTimeAtNow`, `mirror.go` lines 2898-2940).
 */
class MirrorStream(
    private val socket: Socket,
    private val key: ByteArray,
    private val bus: FrameBus,
    private val leadNs: Long,
    /** The capture's codec: H.264, or HEVC for a receiver with features bit 42. */
    private val codec: VideoCodec = VideoCodec.H264,
    /** How the link fares, once a second while pictures flow (adaptive « Auto »: MirrorSource.reportLinkHealth). */
    private val onHealth: ((LinkHealth) -> Unit)? = null,
    private val onClosed: (IOException?) -> Unit,
) : Closeable {
    private val out = socket.getOutputStream()
    private val writeLock = Any()
    @Volatile private var closed = false
    private var sub: FrameSubscription? = null

    /** The pictures' cipher: one ChaCha20 state for the stream (the pump's thread only). */
    private val cipher = ChaChaPoly(key)
    private var counter = 0L
    private var lastNtp = 0L
    private var sentSps: ByteArray? = null
    private var sentPps: ByteArray? = null
    private var sentVps: ByteArray? = null

    val pictures = AtomicLong()
    val keyFrames = AtomicLong()
    val codecPackets = AtomicLong()
    val bytes = AtomicLong()
    val heartbeats = AtomicLong()
    /** System.nanoTime of the first picture written, 0 until then. */
    @Volatile var firstPictureAtNs = 0L
        private set
    /**
     * System.nanoTime of the last codec packet with new parameter sets (a new encoder: its first, or another size or
     * level as « Auto » climbs), 0 until then.
     */
    @Volatile var codecAtNs = 0L
        private set
    /** The picture size of the last codec packet. */
    @Volatile var size: Pair<Int, Int>? = null
        private set
    /** Capture-to-send age of the first [AGE_PICTURES] pictures, in ms: the largest and the sum. */
    @Volatile private var ageMax = 0L
    @Volatile private var ageSum = 0L
    /**
     * Time spent writing to the receiver since the last [health] (ns): TCP's back-pressure. With [writingSinceNs]
     * (when the write under way started, 0 when none: a write that hangs counts as it hangs) and [lastHealthNs], under
     * [healthLock]: a write ending while [health] reads is counted in one sample only.
     */
    private val healthLock = Any()
    private var blockedNs = 0L
    private var writingSinceNs = 0L
    private var lastHealthNs = System.nanoTime()
    /** Capture-to-send ages since the last [health] (ms): sum, most, count. Under [ageLock]. */
    private val ageLock = Any()
    private var windowAgeSum = 0L
    private var windowAgeMax = 0L
    private var windowAgeCount = 0
    /** Bytes the receiver sent back on the data connection (none expected). */
    val received = AtomicLong()

    fun start(): MirrorStream {
        val s = bus.subscribe("airplay-live", setOf(Track.Video), maxLatencyMs = MAX_LAG_MS)
        sub = s
        thread(name = "allcast-airplay-live", isDaemon = true) { pump(s) }
        thread(name = "allcast-airplay-live-heartbeat", isDaemon = true) { heartbeat() }
        thread(name = "allcast-airplay-live-read", isDaemon = true) { watch() }
        // Its own thread: a receiver that stops reading holds the pump and the heartbeat in their writes.
        if (onHealth != null) thread(name = "allcast-airplay-live-health", isDaemon = true) { reportHealth(onHealth) }
        return this
    }

    /**
     * Writes the capture's pictures until the stream closes. The capture ending, or a picture it cannot write (an
     * I/O error, or a malformed SPS), ends the whole stream: the socket and the heartbeat with it, and [onClosed]
     * says why, so a dead pump never looks like a live stream kept open by its heartbeats.
     */
    private fun pump(s: FrameSubscription) {
        try {
            while (!closed) {
                val f = s.poll(500) ?: if (s.isClosed) break else continue
                if (f.track == Track.Video) send(f)
            }
            if (!closed) fail(LocalEnd("capture ended"))
        } catch (e: IOException) {
            fail(e)
        } catch (e: Exception) {
            fail(LocalEnd("picture not sent: ${e.javaClass.simpleName} ${e.message ?: ""}".trim(), e))
        } finally {
            s.close()
        }
    }

    /** Writes one access unit: the codec packet first when its SPS/PPS are new, then the sealed picture. */
    internal fun send(f: EncodedFrame) {
        if (codec == VideoCodec.Hevc) return sendHevc(f)
        val data = f.data
        // Read in place: only an SPS or a PPS in the unit (key frames) is copied out.
        var spsAt = -1; var spsEnd = 0; var ppsAt = -1; var ppsEnd = 0
        H264.forEachNal(data) { st, e ->
            when (data[st].toInt() and 0x1F) {
                H264.NAL_SPS -> { spsAt = st; spsEnd = e }
                H264.NAL_PPS -> { ppsAt = st; ppsEnd = e }
            }
        }
        val format = bus.video.value
        val sps = (if (spsAt >= 0) data.copyOfRange(spsAt, spsEnd) else null) ?: format?.sps?.takeIf { f.key }
        val pps = (if (ppsAt >= 0) data.copyOfRange(ppsAt, ppsEnd) else null) ?: format?.pps?.takeIf { f.key }
        val ntp = stamp(f.ptsUs)
        if (f.key && sps != null && pps != null && (!sps.contentEquals(sentSps) || !pps.contentEquals(sentPps))) {
            val parsed = H264.parseSps(sps)
            val w = parsed?.width ?: format?.width ?: 0
            val h = parsed?.height ?: format?.height ?: 0
            val config = MirrorFraming.avcC(sps, pps)
            write(MirrorFraming.codecHeader(config.size, ntp, w, h) + config)
            sentSps = sps
            sentPps = pps
            size = w to h
            codecAtNs = System.nanoTime()
            codecPackets.incrementAndGet()
        }
        // Nothing decodable before the first codec packet.
        if (sentSps == null) return
        val avccSize = H264.avccSize(data, H264.SKIP_PARAMETERS)
        if (avccSize == 0) return
        write(MirrorFraming.picture(cipher, counter++, data, avccSize, f.key, ntp))
        val ageMs = (System.nanoTime() / 1000 - f.ptsUs) / 1000
        if (pictures.get() < AGE_PICTURES) {
            ageMax = maxOf(ageMax, ageMs)
            ageSum += ageMs
        }
        synchronized(ageLock) {
            windowAgeSum += ageMs
            windowAgeMax = maxOf(windowAgeMax, ageMs)
            windowAgeCount++
        }
        pictures.incrementAndGet()
        if (f.key) keyFrames.incrementAndGet()
        if (firstPictureAtNs == 0L) firstPictureAtNs = System.nanoTime()
    }

    /** [send] for HEVC: the `hvc1` codec packet when VPS, SPS or PPS are new, then the picture without them. */
    private fun sendHevc(f: EncodedFrame) {
        val data = f.data
        // Read up to the first slice: only parameter sets in front of it (key frames) are copied out.
        val ps = H265.leadingParameterSets(data)
        val format = bus.video.value?.takeIf { it.codec == VideoCodec.Hevc }
        val vps = ps.vps ?: format?.vps?.takeIf { f.key }
        val sps = ps.sps ?: format?.sps?.takeIf { f.key }
        val pps = ps.pps ?: format?.pps?.takeIf { f.key }
        val ntp = stamp(f.ptsUs)
        if (f.key && vps != null && sps != null && pps != null &&
            (!vps.contentEquals(sentVps) || !sps.contentEquals(sentSps) || !pps.contentEquals(sentPps))
        ) {
            val entry = H265.sampleEntry(vps, sps, pps) ?: throw LocalEnd("HEVC parameter sets not readable")
            val parsed = H265.parseSps(sps)
            val w = parsed?.width ?: format?.width ?: 0
            val h = parsed?.height ?: format?.height ?: 0
            write(MirrorFraming.codecHeader(entry.size, ntp, w, h, VideoCodec.Hevc) + entry)
            sentVps = vps
            sentSps = sps
            sentPps = pps
            size = w to h
            codecAtNs = System.nanoTime()
            codecPackets.incrementAndGet()
        }
        if (sentSps == null) return
        val units = H265.lengthPrefixedSize(data)
        if (units == 0) return
        write(MirrorFraming.picture(cipher, counter++, data, units, f.key, ntp, VideoCodec.Hevc))
        val ageMs = (System.nanoTime() / 1000 - f.ptsUs) / 1000
        if (pictures.get() < AGE_PICTURES) {
            ageMax = maxOf(ageMax, ageMs)
            ageSum += ageMs
        }
        synchronized(ageLock) {
            windowAgeSum += ageMs
            windowAgeMax = maxOf(windowAgeMax, ageMs)
            windowAgeCount++
        }
        pictures.incrementAndGet()
        if (f.key) keyFrames.incrementAndGet()
        if (firstPictureAtNs == 0L) firstPictureAtNs = System.nanoTime()
    }

    /** The capture time plus the lead, never going back (a receiver orders pictures by it). */
    private fun stamp(ptsUs: Long): Long {
        var ntp = MirrorClock.ntp(ptsUs * 1000 + leadNs)
        if (ntp <= lastNtp) ntp = lastNtp + 1
        lastNtp = ntp
        return ntp
    }

    private fun write(buf: ByteArray) {
        synchronized(writeLock) {
            if (closed) throw IOException("closed")
            val t0 = System.nanoTime()
            synchronized(healthLock) { writingSinceNs = t0 }
            try {
                out.write(buf)
                out.flush()
            } finally {
                synchronized(healthLock) {
                    writingSinceNs = 0L
                    // Only what [health] has not counted yet: since its last read, at the latest.
                    blockedNs += (System.nanoTime() - maxOf(t0, lastHealthNs)).coerceAtLeast(0)
                }
            }
        }
        bytes.addAndGet(buf.size.toLong())
    }

    private fun heartbeat() {
        try {
            while (!closed) {
                Thread.sleep(HEARTBEAT_MS)
                if (closed) break
                if (firstPictureAtNs == 0L) continue
                write(MirrorFraming.heartbeat())
                heartbeats.incrementAndGet()
            }
        } catch (e: IOException) {
            fail(e)
        } catch (_: InterruptedException) {
        }
    }

    private fun reportHealth(report: (LinkHealth) -> Unit) {
        try {
            while (!closed) {
                Thread.sleep(HEALTH_MS)
                if (closed) break
                if (firstPictureAtNs == 0L) { health(); continue }
                runCatching { report(health()) }
            }
        } catch (_: InterruptedException) {
        }
    }

    /** The receiver sends nothing on this connection: a read that ends means it closed it. */
    private fun watch() {
        val buf = ByteArray(4096)
        try {
            socket.soTimeout = 0
            val input = socket.getInputStream()
            while (!closed) {
                val n = input.read(buf)
                if (n < 0) { fail(null); return }
                received.addAndGet(n.toLong())
            }
        } catch (e: IOException) {
            fail(e)
        }
    }

    private fun fail(e: IOException?) {
        if (closed) return
        closed = true
        sub?.close()
        runCatching { socket.close() }
        onClosed(e)
    }

    /** For the journal: pictures, key frames, codec packets, bytes, heartbeats, first picture after [sinceNs]. */
    fun describe(sinceNs: Long? = null): String {
        val first = firstPictureAtNs
        val firstText = when {
            first == 0L -> "no picture yet"
            sinceNs != null -> "first picture after ${(first - sinceNs) / 1_000_000} ms"
            else -> "pictures flowing"
        }
        val sz = size?.let { "${it.first}×${it.second}" } ?: "?"
        val n = minOf(pictures.get(), AGE_PICTURES)
        // Against the lead: a picture sent later than leadNs after its capture reaches the TV after its time.
        val age = if (n > 0) ", capture to send ${ageSum / n} ms average, ${ageMax} ms max over the first $n (lead ${leadNs / 1_000_000} ms)" else ""
        return "${pictures.get()} ${if (codec == VideoCodec.Hevc) "HEVC " else ""}pictures ($sz, ${keyFrames.get()} key, codec ×${codecPackets.get()}), " +
            "${bytes.get() / 1024} kB, heartbeats ×${heartbeats.get()}, $firstText$age" +
            if (received.get() > 0) ", ${received.get()} B back" else ""
    }

    /**
     * How the link fared since the last call: the time the phone waited on the receiver's connection, the pictures'
     * capture-to-send age, what waits on the bus, and the bus's resets ([MAX_LAG_MS] queued). TCP says nothing of loss
     * or round trip.
     */
    fun health(): LinkHealth {
        val blocked = synchronized(healthLock) {
            val now = System.nanoTime()
            var b = blockedNs
            blockedNs = 0L
            val since = writingSinceNs
            if (since != 0L) b += (now - maxOf(since, lastHealthNs)).coerceAtLeast(0)
            lastHealthNs = now
            b
        }
        val (avg, max) = synchronized(ageLock) {
            val r = if (windowAgeCount > 0) (windowAgeSum / windowAgeCount).toInt() to windowAgeMax.toInt() else null to null
            windowAgeSum = 0; windowAgeMax = 0; windowAgeCount = 0
            r
        }
        val s = sub
        return LinkHealth(
            busResets = s?.resets ?: 0,
            sendDelayAvgMs = avg,
            sendDelayMaxMs = max,
            writeBlockedMs = (blocked / 1_000_000).toInt(),
            queuedMs = s?.let { (it.queuedUs / 1000).toInt() },
        )
    }

    val isClosed: Boolean get() = closed

    override fun close() {
        if (closed) return
        closed = true
        sub?.close()
        runCatching { socket.close() }
    }

    /** The stream ended on the phone's side (the capture, a picture it could not write), not by the receiver. */
    class LocalEnd(message: String, cause: Throwable? = null) : IOException(message, cause)

    companion object {
        const val HEARTBEAT_MS = 1000L
        /** How often the link's figures go to the capture (adaptive « Auto »). */
        const val HEALTH_MS = 1000L
        /** More than this much video queued for the receiver: drop it and start again at a key frame. */
        const val MAX_LAG_MS = 500L
        /** Pictures whose capture-to-send age the journal gives. */
        const val AGE_PICTURES = 30L
    }
}
