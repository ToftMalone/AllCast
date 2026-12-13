package com.allcast.stream

import com.allcast.stream.MuxFixtures.PPS_HIGH_320
import com.allcast.stream.MuxFixtures.SPS_BASE_720
import com.allcast.stream.MuxFixtures.SPS_HIGH_320
import com.allcast.stream.MuxFixtures.SPS_MAIN_1080
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BitstreamTest {
    @Test fun spsDimensionsAndProfile() {
        H264.parseSps(SPS_HIGH_320)!!.let {
            assertEquals(100, it.profileIdc); assertEquals(13, it.levelIdc)
            assertEquals(320, it.width); assertEquals(240, it.height); assertEquals(1, it.chromaFormatIdc)
        }
        H264.parseSps(SPS_BASE_720)!!.let { assertEquals(66, it.profileIdc); assertEquals(1280, it.width); assertEquals(720, it.height) }
        // 1088 coded lines, cropped to 1080.
        H264.parseSps(SPS_MAIN_1080)!!.let { assertEquals(77, it.profileIdc); assertEquals(40, it.levelIdc); assertEquals(1920, it.width); assertEquals(1080, it.height) }
        assertEquals("avc1.64000D", H264.codecString(SPS_HIGH_320))
        assertEquals("avc1.4D4028", H264.codecString(SPS_MAIN_1080))
    }

    @Test fun annexBSplitsOnBothStartCodes() {
        val stream = byteArrayOf(0, 0, 0, 1) + SPS_HIGH_320 + byteArrayOf(0, 0, 1) + PPS_HIGH_320 + byteArrayOf(0, 0, 0, 1, 0x65, 1, 2, 0, 0)
        val nals = H264.nals(stream)
        assertEquals(3, nals.size)
        assertArrayEquals(SPS_HIGH_320, nals[0])
        assertArrayEquals(PPS_HIGH_320, nals[1])
        // Trailing zeros belong to no NAL.
        assertArrayEquals(byteArrayOf(0x65, 1, 2), nals[2])
        assertTrue(H264.isKeyFrame(stream))
        assertFalse(H264.isKeyFrame(H264.annexB(listOf(byteArrayOf(0x41, 9)))))
    }

    /** The in-place scan finds the same units as [H264.nals], whatever the start codes and the zeros around them. */
    @Test fun inPlaceScanMatchesTheCopies() {
        val cases = listOf(
            ByteArray(0),
            byteArrayOf(0x65, 1, 2),
            byteArrayOf(0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x68, 2, 0, 0, 1, 0x65, 3, 0, 0),
            byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte(), 0, 0, 1, 0x41, 9, 9, 0),
            byteArrayOf(0, 0, 1, 0, 0, 1, 0x65, 7),
            H264.AUD + H264.annexB(listOf(SPS_HIGH_320, PPS_HIGH_320, byteArrayOf(0x06, 5), byteArrayOf(0x65, 7, 7))),
        )
        for (c in cases) {
            val spans = ArrayList<ByteArray>()
            H264.forEachNal(c) { s, e -> spans += c.copyOfRange(s, e) }
            assertEquals(H264.nals(c).map { it.toList() }, spans.map { it.toList() })
            assertEquals(H264.nals(c).any { H264.type(it) == H264.NAL_IDR }, H264.isKeyFrame(c))
            assertArrayEquals(H264.avcc(H264.nals(c).filter { H264.type(it) !in setOf(H264.NAL_AUD, H264.NAL_SPS, H264.NAL_PPS) }), H264.toAvccSample(c))
        }
        val au = H264.annexB(listOf(byteArrayOf(0x65, 1)))
        assertArrayEquals(H264.annexB(listOf(SPS_HIGH_320, PPS_HIGH_320)) + au, H264.withParameterSets(SPS_HIGH_320, PPS_HIGH_320, au))
    }

    /** The encoder's output is told from its first units: key frame or not, parameter sets in front or not. */
    @Test fun headReadsOnlyTheUnitsBeforeTheFirstSlice() {
        fun head(b: ByteArray, pad: Int = 0): Int {
            // At an offset in a larger buffer, as MediaCodec hands it.
            val buf = java.nio.ByteBuffer.allocateDirect(pad + b.size + 5)
            buf.position(pad); buf.put(b)
            return H264.head(buf, pad, b.size)
        }
        val idrWithSets = H264.AUD + H264.annexB(listOf(SPS_HIGH_320, PPS_HIGH_320, byteArrayOf(0x06, 5), byteArrayOf(0x65, 7, 7)))
        assertEquals(H264.HEAD_IDR or H264.HEAD_SPS, head(idrWithSets, 3))
        assertEquals(H264.HEAD_IDR, head(H264.annexB(listOf(byteArrayOf(0x65, 1, 2)))))
        assertEquals(0, head(H264.annexB(listOf(byteArrayOf(0x41, 1, 2)))))
        // A P-frame whose slice data happens to hold an IDR unit's pattern: only the first slice counts.
        assertEquals(0, head(H264.annexB(listOf(byteArrayOf(0x41, 0, 0, 1, 0x65)))))
        assertEquals(0, head(ByteArray(0)))

        val (sps, pps) = H264.leadingParameterSets(idrWithSets)
        assertArrayEquals(SPS_HIGH_320, sps)
        assertArrayEquals(PPS_HIGH_320, pps)
        // The codec config buffer: both, nothing after them.
        H264.leadingParameterSets(H264.annexB(listOf(SPS_HIGH_320, PPS_HIGH_320)) + byteArrayOf(0, 0)).let {
            assertArrayEquals(SPS_HIGH_320, it.first)
            assertArrayEquals(PPS_HIGH_320, it.second)
        }
        // Units after the first slice are not looked at.
        H264.leadingParameterSets(H264.annexB(listOf(byteArrayOf(0x65, 1), SPS_HIGH_320))).let {
            assertEquals(null, it.first)
            assertEquals(null, it.second)
        }
        val idr = H264.annexB(listOf(byteArrayOf(0x65, 1)))
        val out = ByteArray(8 + SPS_HIGH_320.size + PPS_HIGH_320.size + idr.size)
        val at = H264.putParameterSets(SPS_HIGH_320, PPS_HIGH_320, out)
        idr.copyInto(out, at)
        assertArrayEquals(H264.annexB(listOf(SPS_HIGH_320, PPS_HIGH_320, byteArrayOf(0x65, 1))), out)
    }

    @Test fun avccDropsParameterSets() {
        val au = H264.AUD + H264.annexB(listOf(SPS_HIGH_320, PPS_HIGH_320, byteArrayOf(0x06, 5), byteArrayOf(0x65, 7, 7)))
        val avcc = H264.toAvccSample(au)
        // SEI (3 + 4) and the slice (3 + 4): no AUD, SPS or PPS.
        assertEquals(4 + 2 + 4 + 3, avcc.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 2, 0x06, 5, 0, 0, 0, 3, 0x65, 7, 7), avcc)
    }

    @Test fun emulationPrevention() {
        assertArrayEquals(byteArrayOf(0, 0, 1, 0, 0, 0), H264.unescape(byteArrayOf(0, 0, 3, 1, 0, 0, 3, 0)))
    }

    @Test fun aacConfigAndAdts() {
        val asc = Aac.config(48_000, 2)
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), asc)
        val cfg = Aac.parseConfig(asc)
        assertEquals(Aac.Config(2, 48_000, 3, 2), cfg)
        assertEquals(Aac.Config(2, 44_100, 4, 1), Aac.parseConfig(Aac.config(44_100, 1)))
        val raw = ByteArray(300) { it.toByte() }
        val adts = Aac.withAdts(cfg, raw)
        assertEquals(307, adts.size)
        assertEquals(0xFF, adts[0].toInt() and 0xFF)
        assertEquals(0xF1, adts[1].toInt() and 0xFF)
        val (parsed, frames) = Aac.splitAdts(adts + Aac.withAdts(cfg, raw.copyOf(10)))
        assertEquals(cfg, parsed)
        assertEquals(2, frames.size)
        assertArrayEquals(raw, frames[0])
        assertEquals(10, frames[1].size)
    }
}
