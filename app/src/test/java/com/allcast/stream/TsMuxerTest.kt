package com.allcast.stream

import com.allcast.capture.Track
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Structural checks of the MPEG-TS muxer: what a demuxer reads, packet by packet. */
class TsMuxerTest {
    private class Packet(val b: ByteArray) {
        val pid = ((b[1].toInt() and 0x1F) shl 8) or (b[2].toInt() and 0xFF)
        val start = b[1].toInt() and 0x40 != 0
        val afc = (b[3].toInt() ushr 4) and 3
        val cc = b[3].toInt() and 0x0F
        val hasPayload = afc and 1 != 0
        val adaptation = if (afc and 2 != 0) b.copyOfRange(5, 5 + (b[4].toInt() and 0xFF)) else ByteArray(0)
        val payload = if (!hasPayload) ByteArray(0) else b.copyOfRange(if (afc and 2 != 0) 5 + (b[4].toInt() and 0xFF) else 4, 188)
        val pcr: Long? = if (adaptation.isNotEmpty() && adaptation[0].toInt() and 0x10 != 0) {
            var v = 0L
            for (i in 1..5) v = (v shl 8) or (adaptation[i].toLong() and 0xFF)
            v ushr 7 // the 33-bit base (90 kHz) in the top bits of the 6 bytes
        } else null
        val discontinuity = adaptation.isNotEmpty() && adaptation[0].toInt() and 0x80 != 0
    }

    private fun packets(ts: ByteArray): List<Packet> {
        assertEquals(0, ts.size % 188)
        return (0 until ts.size / 188).map { Packet(ts.copyOfRange(it * 188, it * 188 + 188)) }.onEach { assertEquals(0x47, it.b[0].toInt()) }
    }

    private fun mux(): ByteArray {
        val m = TsMuxer(MuxFixtures.video, MuxFixtures.audio)
        val out = ByteArrayOutputStream()
        MuxFixtures.frames(2.0).forEach { out.write(m.write(it)) }
        return out.toByteArray()
    }

    private fun section(p: Packet): ByteArray {
        val pointer = p.payload[0].toInt() and 0xFF
        val s = p.payload.copyOfRange(1 + pointer, p.payload.size)
        val len = ((s[1].toInt() and 0x0F) shl 8) or (s[2].toInt() and 0xFF)
        return s.copyOfRange(0, 3 + len)
    }

    private fun ts90k(b: ByteArray, at: Int): Long =
        ((b[at].toLong() and 0x0E) shl 29) or ((b[at + 1].toLong() and 0xFF) shl 22) or ((b[at + 2].toLong() and 0xFE) shl 14) or
            ((b[at + 3].toLong() and 0xFF) shl 7) or ((b[at + 4].toLong() and 0xFE) ushr 1)

    /** AAC encoded before the key frame the stream starts on, delivered after it: dropped, not clamped to PTS 0. */
    @Test fun audioBeforeTheFirstFrameIsDropped() {
        val m = TsMuxer(MuxFixtures.video, MuxFixtures.audio)
        val frames = MuxFixtures.frames(1.0, gop = 30, startUs = 1_000_000_000L)
        val key = frames.first { it.track == Track.Video && it.key }
        assertTrue(m.write(key).isNotEmpty())
        val early = com.allcast.capture.EncodedFrame(Track.Audio, ByteArray(200), key.ptsUs - 40_000, true)
        assertEquals(0, m.write(early).size)
        val late = com.allcast.capture.EncodedFrame(Track.Audio, ByteArray(200), key.ptsUs + 20_000, true)
        assertTrue(m.write(late).isNotEmpty())
    }

    @Test fun psiTablesAndCrc() {
        val ps = packets(mux())
        assertEquals(0, ps[0].pid)
        assertEquals(TsMuxer.PMT_PID, ps[1].pid)
        val pat = section(ps[0])
        assertEquals(0x00, pat[0].toInt())
        assertEquals(0, TsMuxer.crc32(pat)) // CRC over the section including its CRC is 0
        assertEquals(TsMuxer.PMT_PID, ((pat[10].toInt() and 0x1F) shl 8) or (pat[11].toInt() and 0xFF))
        val pmt = section(ps[1])
        assertEquals(0x02, pmt[0].toInt())
        assertEquals(0, TsMuxer.crc32(pmt))
        assertEquals(TsMuxer.VIDEO_PID, ((pmt[8].toInt() and 0x1F) shl 8) or (pmt[9].toInt() and 0xFF)) // PCR PID
        val infoLen = ((pmt[10].toInt() and 0x0F) shl 8) or (pmt[11].toInt() and 0xFF)
        var i = 12 + infoLen
        val streams = ArrayList<Pair<Int, Int>>()
        while (i < pmt.size - 4) {
            streams += (pmt[i].toInt() and 0xFF) to (((pmt[i + 1].toInt() and 0x1F) shl 8) or (pmt[i + 2].toInt() and 0xFF))
            i += 5 + (((pmt[i + 3].toInt() and 0x0F) shl 8) or (pmt[i + 4].toInt() and 0xFF))
        }
        assertEquals(listOf(0x1B to TsMuxer.VIDEO_PID, 0x0F to TsMuxer.AUDIO_PID), streams)
        // PSI repeats (every 100 ms): over 2 s, at least 15 PATs.
        assertTrue(ps.count { it.pid == 0 } >= 15)
    }

    @Test fun continuityCountersAndPcr() {
        val ps = packets(mux())
        for ((pid, list) in ps.groupBy { it.pid }) {
            list.filter { it.hasPayload }.zipWithNext().forEach { (a, b) -> assertEquals("pid $pid", (a.cc + 1) and 0xF, b.cc) }
        }
        val pcrs = ps.mapNotNull { it.pcr }
        assertEquals(60, pcrs.size) // one per video frame
        pcrs.zipWithNext().forEach { (a, b) -> assertTrue(b > a) }
        assertTrue(ps.none { it.discontinuity })
    }

    @Test fun pesHeadersTimestampsAndPayloads() {
        val ps = packets(mux())
        // Reassemble PES per PID.
        val pes = HashMap<Int, MutableList<ByteArrayOutputStream>>()
        for (p in ps.filter { it.pid == TsMuxer.VIDEO_PID || it.pid == TsMuxer.AUDIO_PID }) {
            val l = pes.getOrPut(p.pid) { ArrayList() }
            if (p.start) l += ByteArrayOutputStream()
            l.last().write(p.payload)
        }
        val video = pes[TsMuxer.VIDEO_PID]!!.map { it.toByteArray() }
        val audio = pes[TsMuxer.AUDIO_PID]!!.map { it.toByteArray() }
        val frames = MuxFixtures.frames(2.0)
        assertEquals(frames.count { it.track == Track.Video }, video.size)
        assertEquals(frames.count { it.track == Track.Audio }, audio.size)
        var lastPts = -1L
        for ((n, v) in video.withIndex()) {
            assertArrayEquals(byteArrayOf(0, 0, 1, 0xE0.toByte()), v.copyOf(4))
            assertEquals(0x80, v[7].toInt() and 0xC0) // PTS only
            val pts = ts90k(v, 9)
            assertTrue(pts > lastPts); lastPts = pts
            val es = v.copyOfRange(9 + (v[8].toInt() and 0xFF), v.size)
            val nals = H264.nals(es)
            assertEquals(H264.NAL_AUD, H264.type(nals[0]))
            if (n % 30 == 0) assertEquals(listOf(H264.NAL_AUD, H264.NAL_SPS, H264.NAL_PPS, H264.NAL_IDR), nals.map { H264.type(it) })
        }
        // The first video PTS is delayed (ptsDelayMs = 200) from the first frame.
        assertEquals(18_000L, ts90k(video[0], 9))
        for (a in audio) {
            assertArrayEquals(byteArrayOf(0, 0, 1, 0xC0.toByte()), a.copyOf(4))
            val es = a.copyOfRange(9 + (a[8].toInt() and 0xFF), a.size)
            val (cfg, raws) = Aac.splitAdts(es)
            assertEquals(48_000, cfg!!.sampleRate)
            assertEquals(1, raws.size)
        }
    }

    @Test fun spsInjectedWhenMissingAndRebaseFlagsDiscontinuity() {
        val m = TsMuxer(MuxFixtures.video, null)
        val idrOnly = com.allcast.capture.EncodedFrame(Track.Video, H264.annexB(listOf(byteArrayOf(0x65, 1, 2, 3))), 5_000_000, true)
        val first = packets(m.write(idrOnly)).filter { it.pid == TsMuxer.VIDEO_PID }
        val es = first.first().payload.let { it.copyOfRange(9 + (it[8].toInt() and 0xFF), it.size) }
        assertEquals(listOf(H264.NAL_AUD, H264.NAL_SPS, H264.NAL_PPS, H264.NAL_IDR), H264.nals(es).take(4).map { H264.type(it) })
        m.rebase()
        val after = packets(m.write(com.allcast.capture.EncodedFrame(Track.Video, idrOnly.data, 99_000_000, true)))
        assertTrue(after.first { it.pid == TsMuxer.VIDEO_PID }.discontinuity)
        assertTrue(after.filter { it.pid != TsMuxer.VIDEO_PID }.none { it.discontinuity })
    }
}
