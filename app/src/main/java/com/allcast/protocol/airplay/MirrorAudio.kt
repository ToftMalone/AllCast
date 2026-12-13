package com.allcast.protocol.airplay

import com.allcast.capture.AudioCodec
import com.allcast.capture.FrameBus
import com.allcast.capture.FrameSubscription
import com.allcast.capture.Track
import com.allcast.protocol.airplay.crypto.ChaCha20Poly1305
import com.allcast.protocol.airplay.crypto.ChaChaPoly
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReferenceArray
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * One ALAC frame of 16-bit stereo PCM, uncompressed (ALAC's « escape » element): any ALAC decoder reads it, and it
 * needs no encoder. Layout (Apple's ALAC decoder, `ALACDecoder.cpp`, open source under Apache 2.0; doubletake
 * `encodeALACVerbatim`, `internal/airplay/audio.go`, which sent only these frames from April to September 2026), bits
 * MSB first: the element tag (1, a channel pair), its instance (4 bits, 0), 12 unused bits, then `partialFrame` = 1
 * (the frame says its sample count), `bytesShifted` = 0 (2 bits), `escape` = 1 (verbatim), the sample count (32
 * bits), every sample as 16 big-endian bits, left then right, and the end tag (7, 3 bits), padded to a byte.
 */
object AlacVerbatim {
    /** The size of a frame of [samples] stereo samples: 55 header bits, the samples, the end tag, padded. */
    fun size(samples: Int): Int = (55 + samples * 32 + 3 + 7) / 8

    /** [samples] stereo samples of signed 16-bit little-endian PCM from [pcm] at [off], as one ALAC frame. */
    fun frame(pcm: ByteArray, off: Int, samples: Int): ByteArray {
        val out = ByteArray(size(samples))
        val w = BitWriter(out, 0)
        w.write(1, 3) // a channel pair element
        w.write(0, 4) // its instance tag
        w.write(0, 12) // unused
        w.write(1, 1) // partialFrame: the sample count follows
        w.write(0, 2) // bytesShifted
        w.write(1, 1) // escape: verbatim samples
        w.write(samples.toLong() and 0xFFFFFFFFL, 32)
        for (i in 0 until samples * 2) {
            val p = off + i * 2
            val v = (pcm[p].toInt() and 0xFF) or ((pcm[p + 1].toInt() and 0xFF) shl 8)
            w.write(v.toLong(), 16)
        }
        w.write(7, 3)
        return out
    }

    private class BitWriter(private val out: ByteArray, private var bit: Int) {
        fun write(value: Long, bits: Int) {
            for (i in bits - 1 downTo 0) {
                if ((value ushr i) and 1L != 0L) out[bit ushr 3] = (out[bit ushr 3].toInt() or (0x80 ushr (bit and 7))).toByte()
                bit++
            }
        }
    }
}

/**
 * The screen audio stream's packets (stream type 96 of a mirroring session, receivers with CoreUtils pairing, no
 * FairPlay), as doubletake writes them (`internal/airplay/audio.go` `buildAudioPacketWithClearPrefixLocked`,
 * `sendSyncPacketAt`, `handleAudioControlPacket`, commit 3c768321) and shairport-sync reads them (`rtp.c`
 * `decipher_player_put_packet`, the AirPlay 2 realtime path):
 *
 * - Data, to the receiver's `dataPort`: the 12-byte RTP header (0x80, payload type 0x60 with no marker, the sequence
 *   number, the timestamp at 44 100 Hz, SSRC 0, all big-endian), then the ALAC frame sealed with ChaCha20-Poly1305
 *   under the stream's `shk` (32 bytes), the header's bytes 4 to 11 (timestamp and SSRC) as AAD, then the 16-byte tag,
 *   then the 8-byte nonce: a little-endian counter from 0, one per packet; the receiver pads it with 4 zero bytes in
 *   front (RFC 8439's 12-byte nonce, as [ChaCha20Poly1305.counterNonce]).
 * - Sync, from our control port to the receiver's `controlPort`: 20 bytes, 0x90 for the first (and after a reset of
 *   the timeline) else 0x80, 0xD4, flags 0x0004 (screen mirroring), the timestamp minus the latency, the NTP time
 *   (64-bit, with the 1900 epoch, our timing port's clock) at which the timestamp was captured, the timestamp: the
 *   receiver plays sample `rtp` at that time plus the latency (UxPlay `lib/raop_rtp.c` reads the same fields).
 * - Resend: the receiver asks on the control port (0x80 0xD5, its request number, the first sequence number, the
 *   count); the answer is 0x80 0xD6, the request number, then the original packet byte for byte, or 8 bytes (0x80 0xD6,
 *   the request number, the sequence number) when it is no longer kept.
 */
object AudioFraming {
    const val RATE = 44_100
    const val CHANNELS = 2
    /** Samples per packet: the `spf` of the SETUP. */
    const val SPF = 352
    const val HEADER = 12
    const val NONCE = 8
    const val PT_AUDIO = 0x60
    const val PT_SYNC = 0xD4
    const val PT_RESEND_REQUEST = 0xD5
    const val PT_RESEND = 0xD6
    /** The sync packets' flags for screen mirroring (doubletake `sendSyncPacketAt`; UxPlay sees 0x0004). */
    const val SYNC_FLAGS = 4

    fun header(seq: Int, rtp: Int): ByteArray = ByteArray(HEADER).also { header(it, seq, rtp) }

    /** [header] written at the start of [h] (its SSRC bytes left as they are: zero in a new array). */
    fun header(h: ByteArray, seq: Int, rtp: Int) {
        h[0] = 0x80.toByte()
        h[1] = PT_AUDIO.toByte()
        h[2] = (seq ushr 8).toByte(); h[3] = seq.toByte()
        putInt(h, 4, rtp)
        // SSRC 0 (bytes 8 to 11).
    }

    /** A data packet: the header, [payload] sealed with [key] (AAD: header bytes 4-11), the tag, the 8-byte nonce. */
    fun packet(key: ByteArray, seq: Int, rtp: Int, counter: Long, payload: ByteArray): ByteArray =
        packet(ChaChaPoly(key), seq, rtp, counter, payload)

    /** [packet] with the stream's [cipher] (one ChaCha20 state per stream), built and sealed in one array. */
    fun packet(cipher: ChaChaPoly, seq: Int, rtp: Int, counter: Long, payload: ByteArray): ByteArray {
        val tagAt = HEADER + payload.size
        val out = ByteArray(tagAt + ChaCha20Poly1305.TAG_BYTES + NONCE)
        header(out, seq, rtp)
        System.arraycopy(payload, 0, out, HEADER, payload.size)
        cipher.seal(counter, out, 4, 8, out, HEADER, payload.size, tagAt)
        val nonceAt = tagAt + ChaCha20Poly1305.TAG_BYTES
        for (i in 0 until 8) out[nonceAt + i] = (counter ushr (8 * i)).toByte()
        return out
    }

    /** A sync packet: sample [rtp] was captured at [ntp] (NTP 32.32 with the epoch) and plays [latency] samples later. */
    fun sync(first: Boolean, rtp: Int, latency: Int, ntp: Long): ByteArray = ByteArray(20).also { p ->
        p[0] = (if (first) 0x90 else 0x80).toByte()
        p[1] = PT_SYNC.toByte()
        p[2] = 0; p[3] = SYNC_FLAGS.toByte()
        putInt(p, 4, rtp - latency)
        putInt(p, 8, (ntp ushr 32).toInt())
        putInt(p, 12, ntp.toInt())
        putInt(p, 16, rtp)
    }

    /** A resend request: (request number, first sequence number, count), or null when [p] is not one. */
    fun resendRequest(p: ByteArray, n: Int): Triple<Int, Int, Int>? {
        if (n != 8 || p[0] != 0x80.toByte() || (p[1].toInt() and 0xFF) != PT_RESEND_REQUEST) return null
        val count = u16(p, 6)
        return if (count == 0) null else Triple(u16(p, 2), u16(p, 4), count)
    }

    fun resend(request: Int, original: ByteArray): ByteArray = ByteArray(4 + original.size).also { r ->
        r[0] = 0x80.toByte(); r[1] = PT_RESEND.toByte()
        r[2] = (request ushr 8).toByte(); r[3] = request.toByte()
        System.arraycopy(original, 0, r, 4, original.size)
    }

    fun resendExpired(request: Int, seq: Int): ByteArray = ByteArray(8).also { r ->
        r[0] = 0x80.toByte(); r[1] = PT_RESEND.toByte()
        r[2] = (request ushr 8).toByte(); r[3] = request.toByte()
        r[4] = (seq ushr 8).toByte(); r[5] = seq.toByte()
    }

    /** 16-bit little-endian PCM as big-endian (the PCM codec's samples). */
    fun bigEndian(pcm: ByteArray): ByteArray = ByteArray(pcm.size).also { out ->
        var i = 0
        while (i + 1 < pcm.size) {
            out[i] = pcm[i + 1]; out[i + 1] = pcm[i]
            i += 2
        }
    }

    fun u16(b: ByteArray, off: Int) = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    private fun putInt(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte(); b[off + 1] = (v ushr 16).toByte(); b[off + 2] = (v ushr 8).toByte(); b[off + 3] = v.toByte()
    }
}

/**
 * When each sample of the sound was captured, on the monotonic clock (µs, the base of the capture's `ptsUs` and of
 * the pictures' times): the first block's time, then one sample every 1/44 100 s, so that the times follow the samples
 * and not the jitter of their delivery. Two corrections:
 * - a block whose own time is more than [RESET_US] off (the capture re-anchored its clock: the sound was cut, the
 *   capture switched between silence and the phone's sound) starts the timeline again from it ([feed] says so: the
 *   receiver then gets a new first sync);
 * - the sound card's clock and the monotonic one drift apart (some ppm, tens of ms an hour): over each [WINDOW_US],
 *   the smallest delay between a block's last sample and its arrival is compared with the first window's, and the
 *   times move by the difference ([offsetUs]) once it exceeds [DEADBAND_US].
 */
class AudioTimeline(private val rate: Int = AudioFraming.RATE) {
    private var anchorUs = 0L
    private var anchorSample = 0L
    /** Samples fed so far. */
    var samples = 0L
        private set
    var offsetUs = 0L
        private set
    var resets = 0
        private set
    private var started = false
    private var windowOpen = false
    private var windowStartUs = 0L
    private var windowMinLag = Long.MAX_VALUE
    private var baseLag: Long? = null

    /** The block of [n] samples captured from [ptsUs], here at [arrivalUs]: true when the timeline started again. */
    fun feed(ptsUs: Long, n: Int, arrivalUs: Long): Boolean {
        var reset = false
        if (!started) {
            started = true
            anchor(ptsUs)
        } else if (abs(ptsUs - modelUs(samples)) > RESET_US) {
            anchor(ptsUs)
            resets++
            reset = true
        }
        val lag = arrivalUs - modelUs(samples + n)
        if (lag < windowMinLag) windowMinLag = lag
        if (!windowOpen) {
            windowOpen = true
            windowStartUs = arrivalUs
        } else if (arrivalUs - windowStartUs >= WINDOW_US) {
            val base = baseLag
            if (base == null) baseLag = windowMinLag
            else {
                val drift = windowMinLag - base
                if (abs(drift - offsetUs) > DEADBAND_US) offsetUs = drift.coerceIn(-RESET_US, RESET_US)
            }
            windowStartUs = arrivalUs
            windowMinLag = Long.MAX_VALUE
        }
        samples += n
        return reset
    }

    /** When sample [index] was captured (µs, monotonic). */
    fun timeUs(index: Long): Long = modelUs(index) + offsetUs

    private fun modelUs(index: Long): Long = anchorUs + (index - anchorSample) * 1_000_000L / rate

    private fun anchor(ptsUs: Long) {
        anchorUs = ptsUs
        anchorSample = samples
        offsetUs = 0
        baseLag = null
        windowOpen = false
        windowMinLag = Long.MAX_VALUE
    }

    companion object {
        const val RESET_US = 50_000L
        const val WINDOW_US = 2_000_000L
        const val DEADBAND_US = 2_000L
    }
}

/**
 * The phone's sound on the live screen: the capture's PCM (16-bit stereo at 44.1 kHz, [AudioCodec.Pcm16] on the
 * [FrameBus]) cut in packets of [AudioFraming.SPF] samples, each an uncompressed ALAC frame ([AlacVerbatim]), sealed
 * and sent by UDP from [data] to the receiver's [to]; sync packets each second (and at a new timeline) from [control]
 * to [syncTo], which also answers the receiver's resend requests from the last [HISTORY] packets.
 *
 * Timing: the samples' capture times ([AudioTimeline]) on the clock of the pictures and of our timing port, played
 * [latencySamples] later (the `latencyMax` of the SETUP): doubletake's Wi-Fi profile, 100 ms for the pictures and
 * 170 ms for the sound (`latency.go`), 7497 samples as Apple's senders announce (UxPlay `raop_rtp.c`).
 *
 * One thread sends (the bus's frames as they come: no extra buffering), one reads the control port. Nothing here
 * ends the live screen: a sound that cannot be sent is counted and the pictures go on.
 */
class MirrorAudio(
    private val data: DatagramSocket,
    private val control: DatagramSocket,
    private val to: SocketAddress,
    private val syncTo: SocketAddress,
    private val key: ByteArray,
    private val bus: FrameBus,
    val latencySamples: Int,
    val codec: ScreenAudioCodec = ScreenAudioCodec.Alac,
) : Closeable {
    @Volatile private var closed = false
    @Volatile private var sub: FrameSubscription? = null
    private val timeline = AudioTimeline()
    private val history = AtomicReferenceArray<ByteArray?>(HISTORY)
    private val pending = ByteArray(AudioFraming.SPF * 4)
    private var pendingBytes = 0
    /** The sample index of [pending]'s first byte. */
    private var pendingSample = 0L
    private var seq = 1
    private var rtp = AudioFraming.SPF
    private var counter = 0L
    /** The packets' cipher: one ChaCha20 state for the stream (the sending thread only). */
    private val cipher = ChaChaPoly(key)
    @Volatile private var lastSyncNs = 0L
    private var resync = true
    /** « Synchro du son »: the sound's play times moved this much later (µs, never negative): [setShiftUs]. */
    @Volatile private var shiftUs = 0L

    val packets = AtomicLong()
    val bytes = AtomicLong()
    val syncs = AtomicLong()
    val resent = AtomicLong()
    val resendRequests = AtomicLong()
    val errors = AtomicLong()
    /** Packets sent after their play time (capture time plus the latency). */
    val late = AtomicLong()
    /** Other packets the receiver sent on the control port, and their types (the first few). */
    val otherControl = AtomicLong()
    private val otherTypes = java.util.concurrent.ConcurrentSkipListSet<Int>()
    /** Packets whose samples are not all silence, and the loudest sample sent (0 to 32767). */
    val soundPackets = AtomicLong()
    @Volatile var peak = 0
        private set
    /** Blocks skipped because the bus did not carry 16-bit stereo 44.1 kHz PCM. */
    val wrongFormat = AtomicLong()
    @Volatile var lastError: String? = null
        private set
    /** System.nanoTime of the first packet sent, 0 until then. */
    @Volatile var firstPacketAtNs = 0L
        private set

    /**
     * Plays the sound [us] later than its capture time plus the latency, from the next sync packet on (sent at once):
     * the receiver maps the samples to their new times, as for a drifting clock.
     */
    fun setShiftUs(us: Long) {
        val v = maxOf(0L, us)
        if (v == shiftUs) return
        shiftUs = v
        lastSyncNs = 0
    }

    fun start(): MirrorAudio {
        val s = bus.subscribe("airplay-live-sound", setOf(Track.Audio), maxBytes = MAX_QUEUED_BYTES)
        sub = s
        if (closed) s.close()
        thread(name = "allcast-airplay-sound", isDaemon = true) { pump(s) }
        thread(name = "allcast-airplay-sound-control", isDaemon = true) { listen() }
        return this
    }

    private fun pump(s: FrameSubscription) {
        try {
            while (!closed) {
                val f = s.poll(500) ?: if (s.isClosed) break else continue
                if (f.track != Track.Audio) continue
                val format = bus.audio.value
                if (format == null || format.codec != AudioCodec.Pcm16 || format.sampleRate != AudioFraming.RATE ||
                    format.channels != AudioFraming.CHANNELS
                ) {
                    wrongFormat.incrementAndGet()
                    continue
                }
                feed(f.data, f.ptsUs, System.nanoTime() / 1000)
            }
        } catch (e: Exception) {
            if (!closed) { errors.incrementAndGet(); lastError = "${e.javaClass.simpleName} ${e.message ?: ""}".trim() }
        } finally {
            s.close()
        }
    }

    /** One block of PCM captured from [ptsUs]: cut in packets, sent; what is left waits for the next block. */
    internal fun feed(pcm: ByteArray, ptsUs: Long, arrivalUs: Long) {
        val n = pcm.size / 4
        if (n == 0) return
        // The part of a packet still waiting belongs to the old timeline: a new one starts with a whole packet.
        if (timeline.feed(ptsUs, n, arrivalUs)) {
            pendingBytes = 0
            resync = true
        }
        if (pendingBytes == 0) pendingSample = timeline.samples - n
        var off = 0
        while (off < n * 4) {
            val take = minOf(pending.size - pendingBytes, n * 4 - off)
            System.arraycopy(pcm, off, pending, pendingBytes, take)
            pendingBytes += take
            off += take
            if (pendingBytes == pending.size) {
                send(pending, pendingSample)
                pendingSample += AudioFraming.SPF
                pendingBytes = 0
            }
        }
    }

    private fun send(pcm: ByteArray, sample: Long) {
        val captured = timeline.timeUs(sample) + shiftUs
        val nowNs = System.nanoTime()
        if (resync || nowNs - lastSyncNs >= SYNC_INTERVAL_NS) {
            val ntp = MirrorClock.ntp(captured * 1000) + (TimingResponder.NTP_EPOCH_OFFSET shl 32)
            out(control, AudioFraming.sync(resync, rtp, latencySamples, ntp), syncTo)
            syncs.incrementAndGet()
            resync = false
            lastSyncNs = nowNs
        }
        val p = com.allcast.capture.SoundLevelLog.peak(pcm)
        if (p >= com.allcast.capture.PhoneMute.SIGNAL_PEAK) soundPackets.incrementAndGet()
        if (p > peak) peak = p
        val payload = when (codec) {
            ScreenAudioCodec.Alac -> AlacVerbatim.frame(pcm, 0, AudioFraming.SPF)
            ScreenAudioCodec.Pcm -> AudioFraming.bigEndian(pcm)
        }
        val packet = AudioFraming.packet(cipher, seq, rtp, counter++, payload)
        history.set(seq % HISTORY, packet)
        if (out(data, packet, to)) {
            packets.incrementAndGet()
            bytes.addAndGet(packet.size.toLong())
            if (firstPacketAtNs == 0L) firstPacketAtNs = nowNs
        }
        // The previous packets again, byte for byte, after the new one (Apple's burst order, doubletake `play`).
        for (age in 1..REDUNDANT_COPIES) {
            val s = (seq - age) and 0xFFFF
            val old = history.get(s % HISTORY)?.takeIf { AudioFraming.u16(it, 2) == s } ?: break
            if (out(data, old, to)) bytes.addAndGet(old.size.toLong())
        }
        if (nowNs / 1000 > captured + latencySamples * 1_000_000L / AudioFraming.RATE) late.incrementAndGet()
        seq = (seq + 1) and 0xFFFF
        rtp += AudioFraming.SPF
    }

    /** Sends [p]; a failure is counted, not thrown (the pictures go on), unless the socket is closed. */
    private fun out(socket: DatagramSocket, p: ByteArray, where: SocketAddress): Boolean = try {
        socket.send(DatagramPacket(p, p.size, where))
        true
    } catch (e: IOException) {
        if (closed || socket.isClosed) throw e
        errors.incrementAndGet()
        lastError = "${e.javaClass.simpleName} ${e.message ?: ""}".trim()
        false
    }

    /** The control port: resend requests, answered from [history]. */
    private fun listen() {
        val buf = ByteArray(2048)
        try {
            while (!closed) {
                val p = DatagramPacket(buf, buf.size)
                control.receive(p)
                // Only the receiver's own packets (doubletake `audioControlPacketFromReceiver`).
                if ((syncTo as? InetSocketAddress)?.address?.let { it != p.address } == true) continue
                val (request, first, count) = AudioFraming.resendRequest(buf, p.length) ?: run {
                    // Anything else the receiver says there, for the journal: how many and of which types.
                    if (otherControl.incrementAndGet() <= 20 && p.length >= 2) otherTypes += buf[1].toInt() and 0xFF
                    null
                } ?: continue
                resendRequests.incrementAndGet()
                for (i in 0 until minOf(count, HISTORY)) {
                    val s = (first + i) and 0xFFFF
                    val original = history.get(s % HISTORY)?.takeIf { AudioFraming.u16(it, 2) == s }
                    if (original == null) {
                        control.send(DatagramPacket(AudioFraming.resendExpired(request, s), 8, p.socketAddress))
                        break
                    }
                    val r = AudioFraming.resend(request, original)
                    control.send(DatagramPacket(r, r.size, p.socketAddress))
                    resent.incrementAndGet()
                }
            }
        } catch (_: IOException) {
            // Closed.
        }
    }

    /** For the journal: packets, kB, syncs, resends, late and lost ones. */
    fun describe(): String {
        val kb = bytes.get() / 1024
        val sec = packets.get() * AudioFraming.SPF / AudioFraming.RATE
        return buildString {
            append("sound ${packets.get()} ${codec.label} packets (${sec} s, $kb kB")
            if (REDUNDANT_COPIES > 0) append(", each with the $REDUNDANT_COPIES before it")
            append(")")
            val n = packets.get()
            append(
                when {
                    n == 0L -> ""
                    soundPackets.get() == 0L -> ", all silence"
                    else -> ", real sound in ${soundPackets.get() * 100 / n}% (peak ${com.allcast.capture.SoundLevelLog.dbfs(peak)})"
                },
            )
            append(", syncs ×${syncs.get()}")
            if (resendRequests.get() > 0) append(", resend requests ×${resendRequests.get()} (${resent.get()} resent)")
            if (late.get() > 0) append(", late ×${late.get()}")
            if (timeline.resets > 0) append(", timeline restarts ×${timeline.resets}")
            if (timeline.offsetUs != 0L) append(", clock drift ${timeline.offsetUs / 1000} ms")
            if (otherControl.get() > 0) append(", other control packets ×${otherControl.get()} (types ${otherTypes.joinToString { "0x" + Integer.toHexString(it).uppercase() }})")
            if (wrongFormat.get() > 0) append(", blocks not 44.1 kHz PCM ×${wrongFormat.get()}")
            if (errors.get() > 0) append(", send errors ×${errors.get()} (${lastError ?: "?"})")
        }
    }

    val isClosed: Boolean get() = closed

    override fun close() {
        if (closed) return
        closed = true
        sub?.close()
        data.close()
        control.close()
    }

    companion object {
        const val HISTORY = 512
        /**
         * Earlier packets sent again with each new one, byte for byte: the `redundantAudio` 2 the SETUP announces, as
         * Apple's senders and doubletake (`useAudioRedundancy`, [N, N−1, N−2]) send them. A receiver told to expect
         * them may count on them rather than on resend requests. Uncompressed, that is about 4.4 Mbit/s.
         */
        const val REDUNDANT_COPIES = 2
        const val SYNC_INTERVAL_NS = 1_000_000_000L
        /** About 0.7 s of PCM: a sender that falls further behind starts again from what is new. */
        const val MAX_QUEUED_BYTES = 128 * 1024
    }
}
