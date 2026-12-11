package com.allcast.stream

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import kotlin.random.Random

/** Parameter sets made by x264 (ffmpeg's testsrc), and synthetic frames around them. */
object MuxFixtures {
    fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** High profile, level 1.3, 320 × 240. */
    val SPS_HIGH_320 = hex("6764000dacb20283f60220000003002000000781e28549")
    val PPS_HIGH_320 = hex("68ebc3cb22c0")

    /** Baseline (constrained), level 3.1, 1280 × 720. */
    val SPS_BASE_720 = hex("6742c01fd9005005bb0110000003001000000303c0f1832480")

    /** Main, level 4.0, 1920 × 1080 (1088 coded, cropped). */
    val SPS_MAIN_1080 = hex("674d4028eca03c0113f2e022000003000200000300781e30632c")

    val video = VideoFormat(320, 240, 30, 1_000_000, SPS_HIGH_320, PPS_HIGH_320)
    val asc = Aac.config(48_000, 2)
    val audio = AudioFormat(48_000, 2, AudioCodec.Aac, asc, 128_000)

    /** [seconds] of 30 fps video (a key frame every [gop] frames) and 48 kHz AAC frames, interleaved by time. */
    fun frames(seconds: Double, gop: Int = 30, startUs: Long = 1_000_000_000L, rnd: Random = Random(3), generation: Int = 0): List<EncodedFrame> {
        val out = ArrayList<EncodedFrame>()
        val nVideo = (seconds * 30).toInt()
        for (i in 0 until nVideo) {
            val key = i % gop == 0
            val slice = byteArrayOf(if (key) 0x65 else 0x41) + rnd.nextBytes(if (key) 3000 else 400)
            val nals = if (key) listOf(SPS_HIGH_320, PPS_HIGH_320, slice) else listOf(slice)
            out += EncodedFrame(Track.Video, H264.annexB(nals), startUs + i * 1_000_000L / 30, key, generation)
        }
        val nAudio = (seconds * 48_000 / 1024).toInt()
        for (j in 0 until nAudio) {
            out += EncodedFrame(Track.Audio, rnd.nextBytes(180 + j % 40), startUs + j * 1024L * 1_000_000 / 48_000, true, generation)
        }
        return out.sortedBy { it.ptsUs }
    }
}
