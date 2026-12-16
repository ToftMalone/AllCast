package com.allcast.protocol.googlecast

import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sender side of one stream: history, retransmission, checkpoint, kickstart, PLI, Sender Reports. */
class StreamSenderTest {
    private val key = ByteArray(16) { it.toByte() }
    private val mask = ByteArray(16) { (it * 3).toByte() }
    private val sent = ArrayList<ByteArray>()
    private val ntp = NtpClock(wallBaseUs = 1_700_000_000_000_000, monoBaseUs = 0)
    private fun sender() = StreamSender(
        ssrc = 1, receiverSsrc = 2, payloadType = 96, crypto = FrameCrypto(key, mask), timebase = 90_000,
        targetDelayMs = 100, ntp = ntp, sendPacket = { sent += it }, random = Random(1),
    )

    private fun feedback(checkpointLow8: Int, nacks: List<Triple<Int, Int, Int>> = emptyList(), delayMs: Int = 100): ByteArray {
        val words = 4 + nacks.size
        val b = ArrayList<Int>()
        b += listOf(0x80 or 15, 206, 0, words, 0, 0, 0, 2, 0, 0, 0, 1, 'C'.code, 'A'.code, 'S'.code, 'T'.code)
        b += listOf(checkpointLow8, nacks.size, delayMs ushr 8, delayMs and 0xFF)
        for ((f, p, bits) in nacks) b += listOf(f, p ushr 8, p and 0xFF, bits)
        return ByteArray(b.size) { b[it].toByte() }
    }

    @Test fun sendsEveryPacketOfAFrameEncryptedAndInOrder() {
        val s = sender()
        val frame = ByteArray(5000) { (it * 31).toByte() }
        assertTrue(s.enqueue(frame, rtpTimestamp = 3000, referenceUs = 1_000, key = true, nowUs = 1_000))
        assertEquals(4, sent.size)
        val parsed = sent.map { CastRtp.parse(it)!! }
        assertEquals(listOf(0, 1, 2, 3), parsed.map { it.packetId })
        assertTrue(parsed.all { it.maxPacketId == 3 && it.frameIdLow8 == 0 && it.keyFrame && it.referencedFrameIdLow8 == 0 })
        assertEquals(listOf(false, false, false, true), parsed.map { it.marker })
        val seq = parsed.map { it.sequence }
        assertEquals((0..3).map { (seq[0] + it) and 0xFFFF }, seq)
        val joined = parsed.fold(ByteArray(0)) { a, p -> a + p.payload }
        assertArrayEquals(frame, FrameCrypto(key, mask).crypt(0, joined))
        // A delta frame references the previous one.
        s.enqueue(ByteArray(10), 6000, 34_000, false, 34_000)
        val delta = CastRtp.parse(sent.last())!!
        assertEquals(1, delta.frameIdLow8); assertEquals(0, delta.referencedFrameIdLow8); assertFalse(delta.keyFrame)
    }

    @Test fun retransmitsNackedPacketsAndForgetsCheckpointedFrames() {
        val s = sender()
        s.enqueue(ByteArray(4000), 0, 0, true, 0)
        s.enqueue(ByteArray(100), 3000, 33_000, false, 33_000)
        assertEquals(2, s.inFlight)
        sent.clear()
        // Packet 1 of frame 0, and all of frame 1.
        s.onRtcp(feedback(0xFF, listOf(Triple(0, 1, 0), Triple(1, 0xFFFF, 0))), 50_000)
        val re = sent.map { CastRtp.parse(it)!! }
        assertEquals(listOf(0 to 1, 1 to 0), re.map { it.frameIdLow8 to it.packetId })
        assertEquals(2L, s.retransmitted)
        assertEquals(100, s.receiverPlayoutDelayMs)
        // The checkpoint moves to frame 1: the history is empty, a NACK for it is ignored.
        sent.clear()
        s.onRtcp(feedback(1), 60_000)
        assertEquals(0, s.inFlight)
        s.onRtcp(feedback(1, listOf(Triple(2, 0, 0))), 70_000)
        assertTrue(sent.isEmpty())
    }

    /**
     * CAST-03: NACKs that ask for everything again and again (before any round trip is measured, so the receiver's
     * own figure is 0) are bounded: not within [StreamSender.MIN_RESEND_INTERVAL_US] of the last send, at most
     * [StreamSender.MAX_RESENDS_PER_PACKET] times a packet, at most [StreamSender.MAX_RESENDS_PER_SECOND] a second.
     */
    @Test fun aNackStormIsBounded() {
        val s = sender()
        // 10 frames of 100 packets each (about 140 KB).
        repeat(10) { i -> assertTrue(s.enqueue(ByteArray(140_000), i * 3000L, i * 33_000L, i == 0, 0)) }
        val packets = sent.size
        sent.clear()
        val all = (0 until 10).map { Triple(it, 0xFFFF, 0) }
        // At once: nothing is sent again (sent less than the floor ago).
        s.onRtcp(feedback(0xFF, all), 1_000)
        assertTrue(sent.isEmpty())
        // A storm, every 6 ms for 2 s: each packet goes again 10 times at most, 2000 a second at most.
        var t = 10_000L
        while (t < 2_010_000L) {
            s.onRtcp(feedback(0xFF, all), t)
            t += 6_000
        }
        assertTrue("${sent.size}", sent.size <= 2 * StreamSender.MAX_RESENDS_PER_SECOND + StreamSender.MAX_RESENDS_PER_SECOND)
        assertTrue("${sent.size}", sent.size <= packets * StreamSender.MAX_RESENDS_PER_PACKET)
        assertTrue(s.retransmitsRefused > 0)
        // After 20 s more the per-packet budget alone stops it: no more than 10 resends a packet in all.
        while (t < 22_000_000L) {
            s.onRtcp(feedback(0xFF, all), t)
            t += 6_000
        }
        assertEquals(packets.toLong() * StreamSender.MAX_RESENDS_PER_PACKET, s.retransmitted)
    }

    /** A real loss: a NACK a round trip after the send gets its packet again at once, and again on the next NACK. */
    @Test fun aRealLossIsStillRetransmitted() {
        val s = sender()
        s.enqueue(ByteArray(4000), 0, 0, true, 0)
        sent.clear()
        s.onRtcp(feedback(0xFF, listOf(Triple(0, 2, 0))), 20_000)
        s.onRtcp(feedback(0xFF, listOf(Triple(0, 2, 0))), 40_000)
        assertEquals(2L, s.retransmitted)
        assertEquals(listOf(2, 2), sent.map { CastRtp.parse(it)!!.packetId })
    }

    @Test fun kickstartsTheNewestFrameWhenTheReceiverIsSilent() {
        val s = sender()
        s.enqueue(ByteArray(3000), 0, 0, true, 0)
        sent.clear()
        s.kickstart(1_000) // Too early: 100 ms / 20 = 5 ms.
        assertTrue(sent.isEmpty())
        s.kickstart(6_000)
        val k = CastRtp.parse(sent.single())!!
        assertEquals(2, k.packetId) // The last packet.
        sent.clear()
        s.onRtcp(feedback(0), 7_000)
        s.kickstart(100_000)
        assertTrue(sent.isEmpty())
    }

    @Test fun pictureLossWhileAKeyFrameIsInFlightIsIgnored() {
        val s = sender()
        val pli = byteArrayOf(0x81.toByte(), 206.toByte(), 0, 2, 0, 0, 0, 2, 0, 0, 0, 1)
        s.enqueue(ByteArray(10), 0, 0, true, 0)
        assertFalse(s.onRtcp(pli, 1_000).pictureLost) // Frame 0 (key) not acknowledged yet.
        s.onRtcp(feedback(0), 2_000)
        assertTrue(s.onRtcp(pli, 3_000).pictureLost)
    }

    @Test fun refusesFramesBeyondTheUnackedSpan() {
        val s = sender()
        repeat(StreamSender.MAX_UNACKED_FRAMES) { i -> assertTrue(s.enqueue(ByteArray(1), i * 10L, i * 100L, i == 0, i * 100L)) }
        assertFalse(s.enqueue(ByteArray(1), 99_999, 99_999, false, 99_999))
        s.onRtcp(feedback(10), 100_000)
        assertTrue(s.enqueue(ByteArray(1), 100_000, 100_000, false, 100_000))
    }

    @Test fun senderReportsCarryTheExtrapolatedRtpTimeAndMeasureTheRoundTrip() {
        val s = sender()
        assertNull(s.senderReport(0))
        s.enqueue(ByteArray(2000), rtpTimestamp = 9_000, referenceUs = 100_000, key = true, nowUs = 100_000)
        val sr = s.senderReport(200_000)!!
        assertEquals(28, sr.size)
        assertEquals(200, sr[1].toInt() and 0xFF)
        fun u32(i: Int) = ((sr[i].toLong() and 0xFF) shl 24) or ((sr[i + 1].toLong() and 0xFF) shl 16) or ((sr[i + 2].toLong() and 0xFF) shl 8) or (sr[i + 3].toLong() and 0xFF)
        assertEquals(9_000L + 9_000L, u32(16)) // 100 ms later at 90 kHz.
        assertEquals(2L, u32(20)) // 2 packets.
        assertEquals(2000L, u32(24)) // Payload octets.
        val ntpMiddle = NtpClock.reportId(ntp.ntp(200_000))
        // The receiver answers 30 ms later, having held the report 10 ms: 20 ms round trip.
        val rr = ArrayList<Int>()
        rr += listOf(0x81, 201, 0, 7, 0, 0, 0, 2, 0, 0, 0, 1, 0x00, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0)
        for (shift in listOf(24, 16, 8, 0)) rr += ((ntpMiddle ushr shift) and 0xFF).toInt()
        val dlsr = 10 * 65536 / 1000
        for (shift in listOf(24, 16, 8, 0)) rr += (dlsr ushr shift) and 0xFF
        s.onRtcp(ByteArray(rr.size) { rr[it].toByte() }, 230_000)
        assertNotNull(s.fractionLost)
        assertTrue("rtt ${s.roundTripUs}", s.roundTripUs in 19_000..21_000)
    }

    /** A Sender Report made at [atUs], answered by the receiver [rttUs] later at once: the round trip is [rttUs]. */
    private fun measureRoundTrip(s: StreamSender, atUs: Long, rttUs: Long) {
        s.senderReport(atUs)!!
        val id = NtpClock.reportId(ntp.ntp(atUs))
        val rr = ArrayList<Int>()
        rr += listOf(0x81, 201, 0, 7, 0, 0, 0, 2, 0, 0, 0, 1, 0x00, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0)
        for (shift in listOf(24, 16, 8, 0)) rr += ((id ushr shift) and 0xFF).toInt()
        rr += listOf(0, 0, 0, 0)
        s.onRtcp(ByteArray(rr.size) { rr[it].toByte() }, atUs + rttUs)
    }

    @Test fun refusesFramesOnceTheReceiverIsFarBehind() {
        val s = sender()
        assertEquals(300_000L, s.maxInFlightUs)
        assertNull(s.inFlightBudgetUs)
        assertTrue(s.enqueue(ByteArray(100), 0, 0, true, 0))
        measureRoundTrip(s, 1_000, 20_000)
        // 300 ms, the 20 ms round trip and a NACK's 100 ms.
        assertEquals(420_000L, s.inFlightBudgetUs)
        // 30 fps, nothing acknowledged: 400 ms in flight are taken, the next frame (433 ms) is refused.
        for (i in 1..12) assertTrue("frame $i", s.enqueue(ByteArray(100), i * 3000L, i * 33_333L, false, i * 33_333L))
        assertNull(s.firstRefusal)
        assertFalse(s.enqueue(ByteArray(100), 39_000, 433_333, false, 433_333))
        assertEquals(1, s.refusedInFlight)
        assertEquals(12, s.lastFrameId)
        assertTrue(s.firstRefusal!!, s.firstRefusal!!.startsWith("433 ms of media in flight past the 420 ms allowed") &&
            s.firstRefusal!!.contains("13 frames not checked in") && s.firstRefusal!!.contains("last moved 433 ms ago"))
        // The receiver checks frames 0 to 5 in: room again.
        s.onRtcp(feedback(5), 440_000)
        assertTrue(s.enqueue(ByteArray(100), 39_000, 433_333, true, 440_000))
    }

    @Test fun nothingIsRefusedInFlightBeforeTheRoundTripIsKnown() {
        val s = sender()
        // A receiver that has not answered a Sender Report yet: 30 frames (a second) unacknowledged all go.
        for (i in 0..29) assertTrue("frame $i", s.enqueue(ByteArray(100), i * 3000L, i * 33_333L, i == 0, i * 33_333L))
        assertEquals(0, s.refusedInFlight)
    }

    @Test fun aStillScreenCountsAtMost50MsPerFrameInFlight() {
        val s = sender()
        assertTrue(s.enqueue(ByteArray(10), 0, 0, true, 0))
        measureRoundTrip(s, 1_000, 20_000)
        // A frame a second (the screen does not move): each counts 50 ms, eight fit in 420 ms.
        for (i in 1..8) assertTrue("frame $i", s.enqueue(ByteArray(10), i * 90_000L, i * 1_000_000L, false, i * 1_000_000L))
        assertFalse(s.enqueue(ByteArray(10), 9 * 90_000L, 9_000_000, false, 9_000_000))
    }

    @Test fun aSenderReportGoesBeforeTheFirstFramesWhileTheRoundTripIsUnknown() {
        val s = sender()
        assertTrue(s.enqueue(ByteArray(100), 0, 1_000, true, 1_000, reportFirst = true))
        assertEquals(2, sent.size)
        assertEquals(200, sent[0][1].toInt() and 0xFF) // RTCP SR first
        assertNotNull(CastRtp.parse(sent[1]))
        // Not more often than every 50 ms.
        sent.clear()
        s.enqueue(ByteArray(100), 3000, 34_333, false, 34_333, reportFirst = true)
        assertEquals(1, sent.size)
        sent.clear()
        s.enqueue(ByteArray(100), 6000, 67_666, false, 67_666, reportFirst = true)
        assertEquals(200, sent[0][1].toInt() and 0xFF)
        // Without reportFirst (the tests above), frames only.
        sent.clear()
        s.enqueue(ByteArray(100), 9000, 200_000, false, 200_000)
        assertEquals(1, sent.size)
    }
}
