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

    // Padding with null packets (DLNA's live floor, LivePadding).

    /**
     * A demuxer as a renderer runs it: packets by PID, PES reassembled on payload_unit_start, continuity checked per
     * PID (skipping PID 0x1FFF, whose counter is undefined), null packets dropped unread.
     */
    private class Demuxed(val pes: Map<Int, List<ByteArray>>, val pcrs: List<Long>, val dropped: Int)

    private fun demux(ts: ByteArray): Demuxed {
        val ps = packets(ts)
        val pes = HashMap<Int, MutableList<ByteArrayOutputStream>>()
        val lastCc = HashMap<Int, Int>()
        var dropped = 0
        val pcrs = ArrayList<Long>()
        for (p in ps) {
            if (p.pid == TsMuxer.NULL_PID) { dropped++; continue }
            if (p.hasPayload) {
                lastCc[p.pid]?.let { assertEquals("continuity of pid ${p.pid}", (it + 1) and 0xF, p.cc) }
                lastCc[p.pid] = p.cc
            }
            p.pcr?.let { pcrs += it }
            if (p.pid == TsMuxer.VIDEO_PID || p.pid == TsMuxer.AUDIO_PID) {
                val l = pes.getOrPut(p.pid) { ArrayList() }
                if (p.start) l += ByteArrayOutputStream()
                l.last().write(p.payload)
            }
        }
        return Demuxed(pes.mapValues { (_, v) -> v.map { it.toByteArray() } }, pcrs, dropped)
    }

    @Test fun nullPacketIsAValidNullPacket() {
        val n = TsMuxer.nullPacket()
        assertEquals(188, n.size)
        val p = Packet(n)
        assertEquals(0x47, n[0].toInt())
        assertEquals(0x1FFF, p.pid)
        assertEquals(false, p.start)
        assertEquals(0, (n[1].toInt() and 0x80)) // transport_error_indicator
        assertEquals(0, (n[3].toInt() and 0xC0)) // not scrambled
        assertEquals(1, p.afc) // payload only, no adaptation field: no PCR
        assertEquals(null, p.pcr)
        assertTrue(p.payload.all { it == 0xFF.toByte() })
        assertEquals(184, p.payload.size)
    }

    /** Null packets between the frames (where LiveResource puts them): the same ES, PCRs and continuity, all dropped. */
    @Test fun nullPacketsBetweenFramesAreDroppedAndKeepThePcr() {
        val m = TsMuxer(MuxFixtures.video, MuxFixtures.audio)
        val plain = ByteArrayOutputStream()
        val padded = ByteArrayOutputStream()
        val rnd = kotlin.random.Random(5)
        var nulls = 0
        padded.write(m.write(MuxFixtures.frames(2.0).first()).also { plain.write(it) })
        for (f in MuxFixtures.frames(2.0).drop(1)) {
            // The pacer's top-ups: 0 to 80 null packets in each gap, like a still screen at the floor.
            repeat(rnd.nextInt(0, 80)) { padded.write(TsMuxer.nullPacket()); nulls++ }
            padded.write(m.write(f).also { plain.write(it) })
        }
        assertTrue(nulls > 1000)
        val a = demux(plain.toByteArray())
        val b = demux(padded.toByteArray())
        assertEquals(0, a.dropped)
        assertEquals(nulls, b.dropped)
        assertEquals(a.pes.keys, b.pes.keys)
        for (pid in a.pes.keys) {
            assertEquals(a.pes[pid]!!.size, b.pes[pid]!!.size)
            a.pes[pid]!!.zip(b.pes[pid]!!).forEach { (x, y) -> assertArrayEquals(x, y) }
        }
        // PCRs: the same values, strictly increasing, one per video frame (33 ms apart: under the 100 ms rule).
        assertEquals(a.pcrs, b.pcrs)
        b.pcrs.zipWithNext().forEach { (x, y) -> assertTrue(y > x); assertTrue(y - x <= 100 * 90) }
        // No PCR on a null packet: the PCR PID's packets carry them all.
        assertTrue(packets(padded.toByteArray()).filter { it.pid == TsMuxer.NULL_PID }.none { it.pcr != null })
    }

    // The drain: the media clock slowed down (DlnaConnection's catch-up).

    /** (pid, PTS, PCR of the same packet or null) of each PES start, in stream order. */
    private fun timestamps(ts: ByteArray): List<Triple<Int, Long, Long?>> =
        packets(ts).filter { it.start && (it.pid == TsMuxer.VIDEO_PID || it.pid == TsMuxer.AUDIO_PID) }
            .map { Triple(it.pid, ts90k(it.payload, 9), it.pcr) }

    @Test fun aDrainSlowsPtsAndPcrTogetherAndMutesTheSound() {
        val m = TsMuxer(MuxFixtures.video, MuxFixtures.audio)
        val frames = MuxFixtures.frames(12.0, startUs = 0)
        val out = ByteArrayOutputStream()
        for (f in frames) {
            // From 3 s of capture: 0.5×, at most 2 s gained (reached at 3 + 4 = 7 s).
            if (f.track == Track.Video && f.ptsUs >= 3_000_000 && !m.draining && m.drainedUs == 0L) m.drain(0.5, 2_000_000)
            out.write(m.write(f))
        }
        assertEquals(2_000_000, m.drainedUs)
        assertTrue(!m.draining)
        val ts = timestamps(out.toByteArray())
        val video = ts.filter { it.first == TsMuxer.VIDEO_PID }
        // Every video frame has a PCR; PTS − PCR stays the 200 ms delay; both strictly increase.
        video.forEach { (_, pts, pcr) -> assertEquals(200L * 90, pts - pcr!!) }
        video.zipWithNext().forEach { (a, b) -> assertTrue(b.second > a.second) }
        // Frame steps: 33 ms before, ~16.7 ms while draining, 33 ms after; never backwards, never a jump.
        val steps = video.zipWithNext { a, b -> b.second - a.second }
        assertTrue(steps.first() in 2999L..3000L)
        assertTrue(steps.last() in 2999L..3000L)
        assertTrue(steps.count { it in 1400L..1600L } >= 115)
        assertTrue(steps.all { it in 1400L..3100L })
        // The last frame (11.967 s of capture) is 2 s earlier in media time.
        assertTrue(kotlin.math.abs((11_966_666L - 2_000_000) * 9 / 100 + 200L * 90 - video.last().second) <= 2)
        // No sound while the clock ran slow (3 s to 7 s of capture), then it resumes on the drained timeline.
        val audio = ts.filter { it.first == TsMuxer.AUDIO_PID }.map { it.second - 200L * 90 }
        val heard = frames.filter { it.track == Track.Audio && (it.ptsUs < 3_000_000 || it.ptsUs >= 7_000_000) }.size
        assertEquals(heard, audio.size)
        audio.zipWithNext().forEach { (a, b) -> assertTrue(b > a) }
        assertTrue(audio.none { it in 3_000_000L * 9 / 100 until 5_000_000L * 9 / 100 })
        assertTrue(audio.any { it >= 5_000_000L * 9 / 100 })
    }

    @Test fun aStoppedDrainKeepsWhatItGainedAndTheSoundComesBack() {
        val m = TsMuxer(MuxFixtures.video, MuxFixtures.audio)
        val frames = MuxFixtures.frames(8.0, startUs = 0)
        val out = ByteArrayOutputStream()
        var stoppedAt = 0L
        var started = false
        for (f in frames) {
            if (f.track == Track.Video && f.ptsUs >= 2_000_000 && !started) { m.drain(0.5, 5_000_000); started = true }
            if (f.track == Track.Video && f.ptsUs >= 4_000_000 && m.draining && stoppedAt == 0L) { m.stopDrain(); stoppedAt = f.ptsUs }
            out.write(m.write(f))
        }
        // 2 s at 0.5×: 1 s gained, kept.
        assertEquals(1_000_000.0, m.drainedUs.toDouble(), 20_000.0)
        assertTrue(!m.draining)
        val ts = timestamps(out.toByteArray())
        val video = ts.filter { it.first == TsMuxer.VIDEO_PID }.map { it.second }
        video.zipWithNext().forEach { (a, b) -> assertTrue(b > a) }
        val audio = ts.filter { it.first == TsMuxer.AUDIO_PID }.map { it.second }
        audio.zipWithNext().forEach { (a, b) -> assertTrue(b > a) }
        val after = frames.count { it.track == Track.Audio && it.ptsUs >= stoppedAt }
        val before = frames.count { it.track == Track.Audio && it.ptsUs < 2_000_000 }
        assertEquals(before + after, audio.size)
    }

    @Test fun aDrainCalledAgainMidSegmentBuildsOnWhatWasGainedNeverBackwards() {
        for (stopFirst in listOf(false, true)) {
            val m = TsMuxer(MuxFixtures.video, MuxFixtures.audio)
            val frames = MuxFixtures.frames(10.0, startUs = 0)
            val out = ByteArrayOutputStream()
            var first = false
            var second = false
            for (f in frames) {
                if (f.track == Track.Video && f.ptsUs >= 2_000_000 && !first) { m.drain(0.5, 6_000_000); first = true }
                // 1 s into a 12 s segment: 0.5 s gained, far from its 6 s cap. A new segment starts on top of that.
                if (f.track == Track.Video && f.ptsUs >= 3_000_000 && !second) {
                    if (stopFirst) m.stopDrain()
                    m.drain(0.5, 1_000_000); second = true
                }
                out.write(m.write(f))
            }
            // 0.5 s from the first segment, then the second's 1 s cap (reached at 3 + 2 = 5 s of capture).
            assertEquals(1_500_000.0, m.drainedUs.toDouble(), 20_000.0)
            assertTrue(!m.draining)
            val ts = timestamps(out.toByteArray())
            val video = ts.filter { it.first == TsMuxer.VIDEO_PID }
            video.forEach { (_, pts, pcr) -> assertEquals(200L * 90, pts - pcr!!) }
            video.zipWithNext().forEach { (a, b) -> assertTrue(b.second > a.second); assertTrue(b.third!! > a.third!!) }
            assertTrue(video.zipWithNext { a, b -> b.second - a.second }.all { it in 1400L..3100L })
            val audio = ts.filter { it.first == TsMuxer.AUDIO_PID }.map { it.second }
            audio.zipWithNext().forEach { (a, b) -> assertTrue(b > a) }
        }
    }
}
