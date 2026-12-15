package com.allcast.stream

import com.allcast.stream.MuxFixtures.PPS_HIGH_320
import com.allcast.stream.MuxFixtures.SPS_BASE_720
import com.allcast.stream.MuxFixtures.SPS_HIGH_320
import com.allcast.stream.MuxFixtures.SPS_MAIN_1080
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The SPS rewritten so that the TV's decoder shows each frame at once (VUI bitstream_restriction, no reordering): every
 * other field kept, with or without a VUI before; checked by our own parser, then by ffmpeg (which decodes the same
 * pictures with it and reads back the fields), when it is installed.
 */
class LowLatencySpsTest {
    private val fixtures = listOf(SPS_HIGH_320, SPS_BASE_720, SPS_MAIN_1080)

    /** Each fixture without a VUI, with a VUI and no restriction, as encoders write them. */
    private fun variants(sps: ByteArray) = listOf(
        H264.withRestriction(sps, null, keepVui = false)!!,
        H264.withRestriction(sps, null)!!,
    )

    @Test fun addsTheRestrictionAndKeepsEverythingElse() {
        for (f in fixtures) for (v in variants(f)) {
            assertNull(H264.restriction(v))
            val out = H264.lowLatencySps(v)
            val refs = H264.spsLayout(v)!!.maxNumRefFrames
            assertEquals(H264.Restriction(0, maxOf(1, refs)), H264.restriction(out))
            assertEquals(H264.parseSps(v), H264.parseSps(out))
            // Its header byte, profile, constraints and level as they were: the codec string does not change.
            assertEquals(H264.codecString(v), H264.codecString(out))
            assertEquals(v[0], out[0])
            // Once is enough: an SPS that states a restriction is kept as it is.
            assertSame(out, H264.lowLatencySps(out))
        }
    }

    @Test fun anSpsThatStatesARestrictionOrCannotBeReadIsKept() {
        val stated = H264.withRestriction(SPS_HIGH_320, H264.Restriction(2, 4))!!
        assertEquals(H264.Restriction(2, 4), H264.restriction(stated))
        assertSame(stated, H264.lowLatencySps(stated))
        val cut = SPS_MAIN_1080.copyOf(6)
        assertSame(cut, H264.lowLatencySps(cut))
        assertSame(PPS_HIGH_320, H264.lowLatencySps(PPS_HIGH_320))
    }

    @Test fun escapingIsTheInverseOfUnescaping() {
        val raw = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 2, 0, 0, 3, 5, 0, 0, 4, 0, 0)
        val escaped = H264.escape(raw)
        for (i in 0 until escaped.size - 2) {
            assertTrue("no start code at $i", !(escaped[i].toInt() == 0 && escaped[i + 1].toInt() == 0 && escaped[i + 2].toInt() in 0..2))
        }
        assertArrayEquals(raw, H264.unescape(escaped))
    }

    @Test fun theKeyFramesOwnSpsIsReplacedInPlace() {
        val sps = variants(SPS_HIGH_320)[0]
        val slice = byteArrayOf(0x65, 1, 2, 3)
        val au = H264.AUD + H264.annexB(listOf(sps, PPS_HIGH_320, slice))
        val out = H264.replaceLeadingSps(au) { H264.lowLatencySps(it) }
        val nals = H264.nals(out)
        assertEquals(4, nals.size)
        assertArrayEquals(H264.lowLatencySps(sps), nals[1])
        assertArrayEquals(PPS_HIGH_320, nals[2])
        assertArrayEquals(slice, nals[3])
        // Unchanged: the same array.
        assertSame(au, H264.replaceLeadingSps(au) { it })
        val noSps = H264.annexB(listOf(slice))
        assertSame(noSps, H264.replaceLeadingSps(noSps) { H264.lowLatencySps(it) })
    }

    private fun run(dir: File, vararg cmd: String): Pair<Int, String> {
        val p = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    /** x264's stream (B-frames off, with HRD in its VUI), its SPS rewritten each way: ffmpeg decodes the same pictures. */
    @Test fun ffmpegDecodesTheSamePicturesAndReadsTheRestriction() {
        val dir = Files.createTempDirectory("allcast-sps").toFile()
        try {
            val available = runCatching { run(dir, "ffmpeg", "-version").first == 0 }.getOrDefault(false)
            assumeTrue("ffmpeg not installed", available)
            val made = run(
                dir, "ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30", "-t", "1",
                "-c:v", "libx264", "-bf", "0", "-g", "15", "-b:v", "2M", "-maxrate", "2M", "-bufsize", "1M",
                "-x264-params", "nal-hrd=cbr", "-pix_fmt", "yuv420p", "-f", "h264", "in.h264",
            )
            assumeTrue("libx264 unavailable: ${made.second}", made.first == 0)
            val original = File(dir, "in.h264").readBytes()
            val sps = H264.nals(original).first { H264.type(it) == H264.NAL_SPS }
            assertNotNull("x264 writes a VUI", H264.spsLayout(sps)?.takeIf { it.restrictionFlagBit >= 0 })
            fun framemd5(name: String): String {
                val r = run(dir, "ffmpeg", "-loglevel", "error", "-i", name, "-f", "framemd5", "-")
                assertEquals(r.second, 0, r.first)
                return r.second.lines().filter { it.isNotBlank() && !it.startsWith("#") }.joinToString("\n")
            }
            val pictures = framemd5("in.h264")
            assertEquals(30, pictures.lines().size)
            for ((i, v) in variants(sps).withIndex()) {
                val rewritten = H264.lowLatencySps(v)
                for ((tag, s) in listOf("variant" to v, "rewritten" to rewritten)) {
                    val name = "$tag$i.h264"
                    val stream = H264.annexB(H264.nals(original).map { if (H264.type(it) == H264.NAL_SPS) s else it })
                    File(dir, name).writeBytes(stream)
                    assertEquals("$name decodes the same pictures", pictures, framemd5(name))
                    val trace = run(dir, "ffmpeg", "-loglevel", "info", "-i", name, "-c", "copy", "-bsf:v", "trace_headers", "-f", "null", "-").second
                    fun field(n: String) = Regex("""\b$n\s+\S+\s*=\s*(\d+)""").find(trace)?.groupValues?.get(1)?.toInt()
                    if (tag == "rewritten") {
                        assertEquals(trace.take(4000), 0, field("max_num_reorder_frames"))
                        assertEquals(H264.restriction(rewritten)!!.maxDecFrameBuffering, field("max_dec_frame_buffering"))
                        assertEquals(1, field("bitstream_restriction_flag"))
                    } else {
                        assertNull(field("max_num_reorder_frames"))
                        assertEquals(if (i == 0) 0 else 1, field("vui_parameters_present_flag"))
                    }
                    if (i == 1) assertEquals("the HRD kept", 1, field("nal_hrd_parameters_present_flag"))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
