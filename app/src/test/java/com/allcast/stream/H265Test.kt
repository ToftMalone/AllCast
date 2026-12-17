package com.allcast.stream

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * HEVC helpers against a real encoder's parameter sets: x265 (ffmpeg's libx265, ultrafast, no B-frames) on a 1920 ×
 * 1080 test picture at 30 fps; its SPS codes 1920 × 1088 with an 8-line conformance window, as phone encoders do.
 */
class H265Test {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private val vps = hex("40010c01ffff016000000300900000030000030078ba0240")
    private val sps = hex("420101016000000300900000030000030078a003c0801107cb96e92930bc05a020000003002000000303c1")
    private val pps = hex("4401c073c189")
    private val sc = byteArrayOf(0, 0, 0, 1)

    @Test fun nalTypes() {
        assertEquals(H265.NAL_VPS, H265.type(vps))
        assertEquals(H265.NAL_SPS, H265.type(sps))
        assertEquals(H265.NAL_PPS, H265.type(pps))
        assertEquals(H265.NAL_IDR_N_LP, H265.type(byteArrayOf(0x28, 0x01)))
        assertTrue(H265.isKey(H265.NAL_IDR_W_RADL) && H265.isKey(H265.NAL_IDR_N_LP) && H265.isKey(H265.NAL_CRA))
        assertTrue(!H265.isKey(1) && !H265.isKey(0))
    }

    @Test fun readsTheSps() {
        val p = H265.parseSps(sps)!!
        assertEquals(1920, p.width)
        assertEquals(1080, p.height)
        assertEquals(1, p.profileIdc) // Main
        assertEquals(120, p.levelIdc) // 4.0
        assertEquals(false, p.highTier)
        assertEquals(0x60000000, p.compatibility)
        assertEquals(1, p.chromaFormatIdc)
        assertEquals(0, p.bitDepthLumaMinus8)
        assertEquals(0, p.maxNumReorderPics) // No B-frames.
        assertNull(H265.parseSps(pps))
        assertNull(H265.parseSps(byteArrayOf(0x42, 0x01)))
    }

    @Test fun codecStrings() {
        // RFC 6381 / ISO 14496-15 Annex E: Main, compatibility 0x6 reversed, Main tier level 4.0, constraints 0x90.
        assertEquals("hev1.1.6.L120.90", H265.codecString(sps))
        // The Cast OFFER's codecParameter, as Chrome writes it (encoding_support.cc).
        assertEquals("hev1.1.6.L120.B0", H265.offerCodecParameter(1920, 1080, 30))
        assertEquals("hev1.1.6.L153.B0", H265.offerCodecParameter(3840, 2160, 60))
    }

    @Test fun levelsOfTableA8() {
        assertEquals(120, H265.levelIdc(1920, 1080, 30))
        assertEquals(123, H265.levelIdc(1920, 1080, 60))
        assertEquals(150, H265.levelIdc(3840, 2160, 30))
        assertEquals(150, H265.levelIdc(2560, 1440, 60))
        assertEquals(153, H265.levelIdc(3840, 2160, 60))
        assertEquals(93, H265.levelIdc(1280, 720, 30))
        assertEquals(123, H265.levelIdc(1280, 720, 120))
    }

    @Test fun keyFramesAndParameterSetsAreReadInPlace() {
        val idr = byteArrayOf(0x28, 0x01, 0x11, 0x22) // IDR_N_LP
        val cra = byteArrayOf(0x2A, 0x01, 0x33) // CRA
        val trail = byteArrayOf(0x02, 0x01, 0x44) // TRAIL_R
        val au = sc + vps + sc + sps + sc + pps + sc + idr
        val head = H265.head(ByteBuffer.wrap(au), 0, au.size)
        assertEquals(H265.HEAD_KEY or H265.HEAD_PARAMETERS, head)
        assertEquals(H265.HEAD_KEY, H265.head(ByteBuffer.wrap(sc + cra), 0, 4 + cra.size))
        assertEquals(0, H265.head(ByteBuffer.wrap(sc + trail), 0, 4 + trail.size))
        val ps = H265.leadingParameterSets(au)
        assertArrayEquals(vps, ps.vps); assertArrayEquals(sps, ps.sps); assertArrayEquals(pps, ps.pps)
        val none = H265.leadingParameterSets(sc + trail)
        assertNull(none.vps); assertNull(none.sps)
        // Parameter sets put in front of a key frame, then left out of AirPlay's length-prefixed picture.
        val out = ByteArray(12 + vps.size + sps.size + pps.size + 4 + idr.size)
        val at = H265.putParameterSets(vps, sps, pps, out)
        (sc + idr).copyInto(out, at)
        assertArrayEquals(au, out)
        val aud = byteArrayOf(0x46, 0x01, 0x50)
        val withAud = sc + aud + au
        assertEquals(4 + idr.size, H265.lengthPrefixedSize(withAud))
        val lp = ByteArray(H265.lengthPrefixedSize(withAud))
        assertEquals(lp.size, H265.writeLengthPrefixed(withAud, lp, 0))
        assertArrayEquals(byteArrayOf(0, 0, 0, 4) + idr, lp)
    }

    @Test fun hvc1SampleEntryAsAirPlayReceiversReadIt() {
        val e = H265.sampleEntry(vps, sps, pps)!!
        assertEquals(e.size, ByteBuffer.wrap(e).int)
        assertEquals("hvc1", String(e, 4, 4, Charsets.US_ASCII))
        assertEquals(1, ByteBuffer.wrap(e, 14, 2).short.toInt())
        assertEquals(1920, ByteBuffer.wrap(e, 32, 2).short.toInt())
        assertEquals(1080, ByteBuffer.wrap(e, 34, 2).short.toInt())
        assertEquals("hvcC", String(e, 90, 4, Charsets.US_ASCII))
        assertEquals(e.size - 86, ByteBuffer.wrap(e, 86, 4).int)
        val c = e.copyOfRange(94, e.size)
        assertEquals(1, c[0].toInt()) // configurationVersion
        assertEquals(1, c[1].toInt()) // Main, Main tier, profile space 0
        assertEquals(120, c[12].toInt() and 0xFF)
        assertEquals(0xFD, c[16].toInt() and 0xFF) // 4:2:0
        assertEquals(3, c[21].toInt() and 3) // 4-byte NAL lengths
        assertEquals(3, c[22].toInt())
        // UxPlay raop_rtp_mirror.c: the VPS array at 0x75 of the payload.
        assertEquals(0x80 or H265.NAL_VPS, e[0x75].toInt() and 0xFF)
        assertEquals(vps.size, ((e[0x75 + 3].toInt() and 0xFF) shl 8) or (e[0x75 + 4].toInt() and 0xFF))
        assertArrayEquals(vps, e.copyOfRange(0x75 + 5, 0x75 + 5 + vps.size))
        val spsAt = 0x75 + 5 + vps.size
        assertEquals(0x80 or H265.NAL_SPS, e[spsAt].toInt() and 0xFF)
        assertArrayEquals(sps, e.copyOfRange(spsAt + 5, spsAt + 5 + sps.size))
        assertNotNull(H265.hvcC(vps, sps, pps))
        assertNull(H265.sampleEntry(sps, sps, pps))
    }
}
