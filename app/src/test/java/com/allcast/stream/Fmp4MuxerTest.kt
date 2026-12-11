package com.allcast.stream

import com.allcast.capture.Track
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** Structural checks of the fMP4 muxer: the box tree an MSE SourceBuffer reads. */
class Fmp4MuxerTest {
    class Box(val type: String, val start: Int, val size: Int, val bytes: ByteArray) {
        val body get() = bytes.copyOfRange(start + 8, start + size)
    }

    private val containers = setOf("moov", "trak", "mdia", "minf", "stbl", "mvex", "moof", "traf", "dinf")

    private fun boxes(b: ByteArray, from: Int = 0, to: Int = b.size): List<Box> {
        val out = ArrayList<Box>()
        var p = from
        while (p < to) {
            val size = ByteBuffer.wrap(b, p, 4).int
            assertTrue("box at $p of size $size", size >= 8 && p + size <= to)
            out += Box(String(b, p + 4, 4, Charsets.US_ASCII), p, size, b)
            p += size
        }
        assertEquals(to, p)
        return out
    }

    /** Every box path in [b], depth first ("moov/trak/mdia"...). */
    private fun tree(b: ByteArray, from: Int = 0, to: Int = b.size, prefix: String = ""): List<Pair<String, Box>> =
        boxes(b, from, to).flatMap { box ->
            val path = prefix + box.type
            listOf(path to box) + if (box.type in containers) tree(b, box.start + 8, box.start + box.size, "$path/") else emptyList()
        }

    @Test fun initSegment() {
        val m = Fmp4Muxer(MuxFixtures.video, MuxFixtures.audio)
        val init = m.initSegment()
        val t = tree(init).associate { it.first to it.second }
        listOf("ftyp", "moov/mvhd", "moov/trak/tkhd", "moov/trak/mdia/mdhd", "moov/trak/mdia/minf/stbl/stsd", "moov/mvex/trex").forEach {
            assertTrue(it, it in t)
        }
        assertEquals(2, tree(init).count { it.first == "moov/trak" })
        // avcC inside avc1 (after the 78-byte visual sample entry).
        val stsd = tree(init).filter { it.first == "moov/trak/mdia/minf/stbl/stsd" }.map { it.second }
        val avc1 = boxes(init, stsd[0].start + 16, stsd[0].start + stsd[0].size).single()
        assertEquals("avc1", avc1.type)
        val avcC = boxes(init, avc1.start + 8 + 78, avc1.start + avc1.size).single()
        assertEquals("avcC", avcC.type)
        val c = avcC.body
        assertEquals(1, c[0].toInt()); assertEquals(100, c[1].toInt()); assertEquals(13, c[3].toInt())
        assertEquals(0xFF, c[4].toInt() and 0xFF)
        assertEquals(0xE1, c[5].toInt() and 0xFF)
        assertArrayEquals(MuxFixtures.SPS_HIGH_320, c.copyOfRange(8, 8 + MuxFixtures.SPS_HIGH_320.size))
        // Width and height from the SPS.
        assertEquals(320, ByteBuffer.wrap(avc1.body, 24, 2).short.toInt())
        assertEquals(240, ByteBuffer.wrap(avc1.body, 26, 2).short.toInt())
        val mp4a = boxes(init, stsd[1].start + 16, stsd[1].start + stsd[1].size).single()
        assertEquals("mp4a", mp4a.type)
        assertEquals("video/mp4; codecs=\"avc1.64000D,mp4a.40.2\"", m.mimeType)
    }

    @Test fun fragmentOffsetsPointIntoMdat() {
        val m = Fmp4Muxer(MuxFixtures.video, null)
        val samples = listOf(
            Fmp4Muxer.Sample(byteArrayOf(0, 0, 0, 2, 0x65, 1), 3000, true),
            Fmp4Muxer.Sample(byteArrayOf(0, 0, 0, 3, 0x41, 2, 3), 3000, false),
        )
        val f = m.fragment(Track.Video, samples, 123_456_789_000L)
        val t = tree(f)
        assertEquals(listOf("moof", "moof/mfhd", "moof/traf", "moof/traf/tfhd", "moof/traf/tfdt", "moof/traf/trun", "mdat"), t.map { it.first })
        val tfdt = t.first { it.first == "moof/traf/tfdt" }.second.body
        assertEquals(1, tfdt[0].toInt())
        assertEquals(123_456_789_000L, ByteBuffer.wrap(tfdt, 4, 8).long)
        val tfhd = t.first { it.first == "moof/traf/tfhd" }.second.body
        assertEquals(0x020000, ByteBuffer.wrap(tfhd, 0, 4).int and 0xFFFFFF) // default-base-is-moof
        val trun = ByteBuffer.wrap(t.first { it.first == "moof/traf/trun" }.second.body)
        assertEquals(0x701, trun.int and 0xFFFFFF)
        assertEquals(2, trun.int)
        val offset = trun.int
        val moof = t.first { it.first == "moof" }.second
        val mdat = t.first { it.first == "mdat" }.second
        assertEquals(mdat.start + 8 - moof.start, offset)
        assertEquals(3000, trun.int); assertEquals(6, trun.int); assertEquals(Fmp4Muxer.SYNC_FLAGS, trun.int)
        assertEquals(3000, trun.int); assertEquals(7, trun.int); assertEquals(Fmp4Muxer.NON_SYNC_FLAGS, trun.int)
        assertArrayEquals(samples[0].data + samples[1].data, mdat.body)
        // Sequence numbers grow.
        val f2 = m.fragment(Track.Video, samples, 0)
        assertEquals(2, ByteBuffer.wrap(tree(f2).first { it.first == "moof/mfhd" }.second.body, 4, 4).int)
    }

    @Test fun fragmenterPerFrameTimesFromTimestamps() {
        val m = Fmp4Muxer(MuxFixtures.video, MuxFixtures.audio)
        val fr = Fmp4Fragmenter(m)
        val frames = MuxFixtures.frames(1.0)
        val out = frames.flatMap { fr.write(it) }
        // Every video frame but the held-back last one, every audio frame.
        assertEquals(frames.count { it.track == Track.Video } - 1 + frames.count { it.track == Track.Audio }, out.size)
        val videoTimes = out.map { tree(it) }.filter { t ->
            ByteBuffer.wrap(t.first { it.first == "moof/traf/tfhd" }.second.body, 4, 4).int == Fmp4Muxer.VIDEO_TRACK
        }.map { t -> ByteBuffer.wrap(t.first { it.first == "moof/traf/tfdt" }.second.body, 4, 8).long }
        assertEquals(0L, videoTimes[0])
        assertEquals(3000L, videoTimes[1])
        assertEquals(29, videoTimes.size)
        // AVCC samples: no start codes, no SPS/PPS in the samples.
        val firstMdat = tree(out.first { tree(it).any { b -> b.first == "moof/traf/tfhd" && ByteBuffer.wrap(b.second.body, 4, 4).int == 1 } })
            .first { it.first == "mdat" }.second.body
        assertEquals(H264.NAL_IDR, firstMdat[4].toInt() and 0x1F)
    }
}
