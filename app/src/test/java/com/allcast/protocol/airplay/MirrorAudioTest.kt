package com.allcast.protocol.airplay

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.FrameBus
import com.allcast.protocol.airplay.crypto.ChaCha20Poly1305
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * The live screen's sound, piece by piece: the uncompressed ALAC frame (fixed bytes, and decoded by ffmpeg when it is
 * installed), the RTP packet and its sealing (a vector made with Python's `cryptography`, RFC 8439 ChaCha20-Poly1305),
 * the sync and resend packets, the capture timeline, and the cutting of the capture's blocks in packets.
 */
class MirrorAudioTest {
    /** Two samples, (0x1234, -1) and (1, -32768), written bit by bit by hand from ALACDecoder.cpp's reading order. */
    @Test fun alacVerbatimFrame() {
        val pcm = byteArrayOf(0x34, 0x12, 0xFF.toByte(), 0xFF.toByte(), 0x01, 0x00, 0x00, 0x80.toByte())
        assertEquals("200012000000042469fffe00030001c0", hex(AlacVerbatim.frame(pcm, 0, 2)))
        // 55 header bits, 352 × 32 sample bits, the end tag: 1416 bytes, as doubletake's verbatim frames.
        assertEquals(1416, AlacVerbatim.size(352))
        assertEquals(1416, AlacVerbatim.frame(ByteArray(352 * 4), 0, 352).size)
    }

    /**
     * ffmpeg's ALAC decoder reads the frames back to the same PCM (in a CAF file: the `kuki` is ALACSpecificConfig,
     * 352 samples a frame, 16-bit stereo at 44.1 kHz). Skipped without ffmpeg.
     */
    @Test fun alacFramesDecodeWithFfmpeg() {
        assumeTrue(runCatching { ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0 }.getOrDefault(false))
        val rnd = Random(3)
        val frames = 20
        val pcm = ByteArray(frames * 352 * 4)
        // A sine on the left, noise on the right, both near full scale.
        for (i in 0 until frames * 352) {
            val l = (32000 * kotlin.math.sin(i * 2 * Math.PI * 440 / 44_100)).toInt()
            val r = rnd.nextInt(-32768, 32768)
            pcm[i * 4] = l.toByte(); pcm[i * 4 + 1] = (l shr 8).toByte()
            pcm[i * 4 + 2] = r.toByte(); pcm[i * 4 + 3] = (r shr 8).toByte()
        }
        val packets = (0 until frames).map { AlacVerbatim.frame(pcm, it * 352 * 4, 352) }
        val dir = Files.createTempDirectory("allcast-alac").toFile()
        try {
            val caf = File(dir, "a.caf").also { it.writeBytes(caf(packets)) }
            val raw = File(dir, "a.raw")
            val p = ProcessBuilder("ffmpeg", "-v", "error", "-y", "-i", caf.path, "-f", "s16le", "-acodec", "pcm_s16le", raw.path)
                .redirectErrorStream(true).start()
            val out = p.inputStream.readBytes().decodeToString()
            assertTrue(p.waitFor(30, TimeUnit.SECONDS))
            assertEquals(out, 0, p.exitValue())
            assertArrayEquals(pcm, raw.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** One data packet, against the same packet sealed by Python's `cryptography` (ChaCha20Poly1305, IETF nonce). */
    @Test fun dataPacketVector() {
        val key = ByteArray(32) { it.toByte() }
        val payload = ByteArray(20) { it.toByte() }
        val p = AudioFraming.packet(key, seq = 1, rtp = 352, counter = 5, payload = payload)
        assertEquals(
            "806000010000016000000000230994094120413983a3334329b83eac8e2f91569f2ba8bcf05393fb24354755d57295230500000000000000",
            hex(p),
        )
        // Read as shairport-sync does: nonce = 4 zero bytes + the last 8, AAD = bytes 4-11, ciphertext and tag between.
        val nonce = ByteArray(12).also { System.arraycopy(p, p.size - 8, it, 4, 8) }
        assertArrayEquals(payload, ChaCha20Poly1305.open(key, nonce, p.copyOfRange(12, p.size - 8), p.copyOfRange(4, 12)))
        assertArrayEquals(ChaCha20Poly1305.counterNonce(5), nonce)
        // Another timestamp in the header does not authenticate.
        val other = p.copyOf().also { it[7] = 0x61 }
        assertNull(ChaCha20Poly1305.open(key, nonce, other.copyOfRange(12, other.size - 8), other.copyOfRange(4, 12)))
        // A full packet fits one datagram without IP fragmentation (doubletake's 1472-byte bound).
        assertEquals(12 + 1416 + 16 + 8, AudioFraming.packet(key, 2, 704, 6, ByteArray(1416)).size)
        assertTrue(12 + 1416 + 16 + 8 <= 1472)
    }

    @Test fun syncAndResendPackets() {
        val ntp = (3_000_000_000L shl 32) or 0x80000000L
        assertEquals("90d40004ffffe417b2d05e008000000000000160", hex(AudioFraming.sync(true, 352, 7497, ntp)))
        assertEquals(0x80.toByte(), AudioFraming.sync(false, 352, 7497, ntp)[0])
        val ask = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0, 9, 0x01, 0x02, 0, 3)
        assertEquals(Triple(9, 0x0102, 3), AudioFraming.resendRequest(ask, 8))
        assertNull(AudioFraming.resendRequest(ask, 7))
        assertNull(AudioFraming.resendRequest(ask.copyOf().also { it[7] = 0 }, 8))
        assertEquals("80d6000901020304", hex(AudioFraming.resend(9, byteArrayOf(1, 2, 3, 4))))
        assertEquals("80d600090102" + "0000", hex(AudioFraming.resendExpired(9, 0x0102)))
    }

    /** Times follow the samples, not their delivery; a block far off its time starts the timeline again. */
    @Test fun timelineFollowsTheSamples() {
        val t = AudioTimeline()
        assertFalse(t.feed(1_000_000, 1024, 1_030_000))
        // Delivered with 10 ms of jitter: the times stay on the samples.
        assertFalse(t.feed(1_000_000 + 23_220, 1024, 1_063_000))
        assertEquals(1_000_000L, t.timeUs(0))
        assertEquals(1_000_000L + 44_100 * 1_000_000L / 44_100, t.timeUs(44_100))
        // The capture's clock jumped 120 ms (re-anchored): a new timeline from that block.
        assertTrue(t.feed(1_000_000 + 46_440 + 120_000, 1024, 1_200_000))
        assertEquals(1_000_000L + 46_440 + 120_000, t.timeUs(2048))
        assertEquals(1, t.resets)
    }

    /**
     * The sound card runs 200 ppm fast against the monotonic clock: blocks arrive ever earlier than their sample count
     * says; after a few 2-second windows the timeline moves its times back by about the drift, within the dead band.
     */
    @Test fun timelineFollowsClockDrift() {
        val t = AudioTimeline()
        val block = 1024
        var arrival = 10_000_000.0
        val realPeriodUs = block * 1_000_000.0 / 44_100 / 1.0002
        var i = 0L
        while (arrival < 10_000_000 + 20_000_000) {
            val pts = 10_000_000L - 20_000 + i * 1_000_000L / 44_100
            // Delivery jitter of 0 to 8 ms, with the smallest delay reached in every window.
            val jitter = if (i % 50 == 0L) 0 else ((i * 7919) % 8000)
            t.feed(pts, block, arrival.toLong() + jitter)
            i += block
            arrival += realPeriodUs
        }
        // 200 ppm over ~18 s of windows after the first: about -3.6 ms by the last window, followed in steps of the dead band (2 ms).
        assertTrue("offset ${t.offsetUs}", t.offsetUs in -4_500L..-1_500L)
        assertEquals(0, t.resets)
    }

    /**
     * The capture's blocks (1024 samples) cut in packets of 352 with no sample lost: the receiver side of a loopback
     * socket gets consecutive sequence numbers and timestamps, a first sync before the first packet, and the samples
     * in order; the timeline starting again drops the partial packet and sends a first sync again.
     */
    @Test fun blocksBecomePackets() {
        val rx = DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { soTimeout = 2000 }
        val rxControl = DatagramSocket(0, InetAddress.getLoopbackAddress()).apply { soTimeout = 2000 }
        val key = ByteArray(32) { 3 }
        val bus = FrameBus().apply { setAudioFormat(AudioFormat(44_100, 2, AudioCodec.Pcm16)) }
        val a = MirrorAudio(
            DatagramSocket(0, InetAddress.getLoopbackAddress()), DatagramSocket(0, InetAddress.getLoopbackAddress()),
            InetSocketAddress(InetAddress.getLoopbackAddress(), rx.localPort),
            InetSocketAddress(InetAddress.getLoopbackAddress(), rxControl.localPort),
            key, bus, 7497,
        )
        try {
            val now = System.nanoTime() / 1000
            var v = 0
            fun block(): ByteArray = ByteArray(1024 * 4).also { b ->
                for (k in 0 until 1024) { b[k * 4] = v.toByte(); b[k * 4 + 1] = (v ushr 8).toByte(); v++ }
            }
            for (n in 0 until 3) a.feed(block(), now + n * 1024 * 1_000_000L / 44_100, now + 5_000)
            // 3072 samples: 8 packets (2816), 256 waiting.
            assertEquals(8L, a.packets.get())
            val firstSync = receive(rxControl)
            assertEquals(0x90.toByte(), firstSync[0])
            assertEquals(352L, AudioFraming.u32(firstSync, 16))
            var expected = 0
            // Each packet is followed by the two before it (redundantAudio 2): [1], [2, 1], [3, 2, 1]…
            val seen = HashSet<Int>()
            var copies = 0
            fun next(): ByteArray {
                while (true) {
                    val p = receive(rx)
                    if (seen.add(AudioFraming.u16(p, 2))) return p
                    copies++
                }
            }
            for (n in 0 until 8) {
                val p = next()
                assertEquals(1 + n, AudioFraming.u16(p, 2))
                assertEquals(352L * (n + 1), AudioFraming.u32(p, 4))
                val nonce = ByteArray(12).also { System.arraycopy(p, p.size - 8, it, 4, 8) }
                val frame = ChaCha20Poly1305.open(key, nonce, p.copyOfRange(12, p.size - 8), p.copyOfRange(4, 12))!!
                assertEquals(n.toLong(), MirrorFraming.long(nonce.copyOfRange(4, 12), 0))
                // The left channel counts up across packets (bit 55 is where the samples start).
                assertEquals(expected and 0xFFFF, sampleAt(frame, 0))
                assertEquals((expected + 351) and 0xFFFF, sampleAt(frame, 351 * 2))
                expected += 352
            }
            // A block 200 ms later than its samples say: a new timeline, the 256 waiting samples dropped.
            a.feed(block(), now + 3 * 1024 * 1_000_000L / 44_100 + 200_000, now + 300_000)
            assertEquals(10L, a.packets.get())
            assertEquals(0x90.toByte(), receive(rxControl)[0])
            assertEquals(1 + 2 * 5, copies)
            val p = next()
            assertEquals(9, AudioFraming.u16(p, 2))
            assertEquals(352L * 9, AudioFraming.u32(p, 4))
            val nonce = ByteArray(12).also { System.arraycopy(p, p.size - 8, it, 4, 8) }
            val frame = ChaCha20Poly1305.open(key, nonce, p.copyOfRange(12, p.size - 8), p.copyOfRange(4, 12))!!
            assertEquals(3072, sampleAt(frame, 0))
            assertTrue(a.describe(), a.describe().startsWith("sound 10 ALAC packets (0 s, ") && a.describe().contains("kB, each with the 2 before it), real sound in ") && a.describe().contains("timeline restarts ×1"))
        } finally {
            a.close()
            rx.close()
            rxControl.close()
        }
    }

    private fun receive(s: DatagramSocket): ByteArray {
        val buf = ByteArray(2048)
        val p = DatagramPacket(buf, buf.size)
        s.receive(p)
        return buf.copyOf(p.length)
    }

    /** The 16 bits of sample [index] (interleaved, left first) of an uncompressed ALAC frame. */
    private fun sampleAt(frame: ByteArray, index: Int): Int {
        var v = 0
        val start = 55 + index * 16
        for (b in start until start + 16) v = (v shl 1) or ((frame[b ushr 3].toInt() ushr (7 - (b and 7))) and 1)
        return v
    }

    /** A CAF file of ALAC [packets] (Apple's Core Audio Format: desc, kuki, pakt, data). */
    private fun caf(packets: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        val d = DataOutputStream(out)
        fun chunk(type: String, body: ByteArray) { d.writeBytes(type); d.writeLong(body.size.toLong()); d.write(body) }
        fun body(block: DataOutputStream.() -> Unit) = ByteArrayOutputStream().also { DataOutputStream(it).block() }.toByteArray()
        d.writeBytes("caff"); d.writeShort(1); d.writeShort(0)
        chunk("desc", body {
            writeDouble(44_100.0); writeBytes("alac"); writeInt(1); writeInt(0); writeInt(352); writeInt(2); writeInt(0)
        })
        chunk("kuki", body {
            writeInt(352); writeByte(0); writeByte(16); writeByte(40); writeByte(10); writeByte(14); writeByte(2)
            writeShort(255); writeInt(1416); writeInt(0); writeInt(44_100)
        })
        chunk("pakt", body {
            writeLong(packets.size.toLong()); writeLong(packets.size * 352L); writeInt(0); writeInt(0)
            for (p in packets) {
                val n = p.size
                if (n >= 128) writeByte(0x80 or (n ushr 7))
                writeByte(n and 0x7F)
            }
        })
        chunk("data", body { writeInt(0); packets.forEach { write(it) } })
        return out.toByteArray()
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}
