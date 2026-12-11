package com.allcast.stream

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Muxes real x264/AAC elementary streams (made by ffmpeg at test time) and has ffprobe decode the result. Skipped
 * when ffmpeg/ffprobe are not installed.
 */
class FfprobeValidationTest {
    companion object {
        private lateinit var dir: File
        private lateinit var frames: List<EncodedFrame>
        private lateinit var video: VideoFormat
        private lateinit var audio: AudioFormat
        private var videoCount = 0
        private var audioCount = 0
        private var available = false

        private fun run(vararg cmd: String): Pair<Int, String> {
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            return p.waitFor() to out
        }

        @BeforeClass @JvmStatic fun generate() {
            available = runCatching { run("ffmpeg", "-version").first == 0 && run("ffprobe", "-version").first == 0 }.getOrDefault(false)
            if (!available) return
            dir = Files.createTempDirectory("allcast-ffprobe").toFile()
            val h264 = File(dir, "in.h264")
            val aac = File(dir, "in.aac")
            check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=640x360:rate=30", "-t", "5",
                "-c:v", "libx264", "-profile:v", "high", "-pix_fmt", "yuv420p", "-bf", "0", "-g", "30",
                "-x264-params", "aud=1", "-f", "h264", h264.path).first == 0)
            check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "5",
                "-ac", "2", "-c:a", "aac", "-b:a", "128k", "-f", "adts", aac.path).first == 0)
            val t0 = 7_000_000_000L
            // Access units: split before each AUD.
            val nals = H264.nals(h264.readBytes())
            val aus = ArrayList<MutableList<ByteArray>>()
            for (n in nals) {
                if (H264.type(n) == H264.NAL_AUD || aus.isEmpty()) aus.add(ArrayList())
                aus.last() += n
            }
            val sps = nals.first { H264.type(it) == H264.NAL_SPS }
            val pps = nals.first { H264.type(it) == H264.NAL_PPS }
            video = VideoFormat(640, 360, 30, 1_000_000, sps, pps)
            val vf = aus.mapIndexed { i, au ->
                val data = H264.annexB(au)
                EncodedFrame(Track.Video, data, t0 + i * 1_000_000L / 30, H264.isKeyFrame(data))
            }
            val (cfg, raws) = Aac.splitAdts(aac.readBytes())
            audio = AudioFormat(cfg!!.sampleRate, cfg.channels, AudioCodec.Aac, Aac.config(cfg.sampleRate, cfg.channels), 128_000)
            val af = raws.mapIndexed { j, r -> EncodedFrame(Track.Audio, r, t0 + j * 1024L * 1_000_000 / cfg.sampleRate, true) }
            videoCount = vf.size
            audioCount = af.size
            frames = (vf + af).sortedBy { it.ptsUs }
        }
    }

    /** Decoded frame count per codec, as ffprobe counts them. */
    private fun probe(path: String): Map<String, Int> {
        val (code, out) = run("ffprobe", "-v", "error", *hlsOptions(path), "-count_frames",
            "-show_entries", "stream=codec_name,nb_read_frames", "-of", "csv=p=0", path)
        assertEquals(out, 0, code)
        return out.lines().filter { it.isNotBlank() }.associate { line -> line.split(',').let { it[0] to it.last().trim().toInt() } }
    }

    private fun hlsOptions(path: String) = if (path.endsWith(".m3u8")) arrayOf("-allowed_extensions", "ALL") else emptyArray()

    private fun decodeErrors(path: String): String {
        val (_, out) = run("ffmpeg", "-v", "error", *hlsOptions(path), "-i", path, "-f", "null", "-")
        return out.trim()
    }

    @Test fun mpegTs() {
        assumeTrue(available)
        val m = TsMuxer(video, audio)
        val f = File(dir, "out.ts")
        f.outputStream().use { o -> frames.forEach { o.write(m.write(it)) } }
        assertEquals("", decodeErrors(f.path))
        val counts = probe(f.path)
        assertEquals(videoCount, counts["h264"])
        assertEquals(audioCount, counts["aac"])
    }

    /** The DLNA live stream's padding: null packets between frames, as LiveResource sends them; ffmpeg drops them. */
    @Test fun mpegTsPaddedWithNullPackets() {
        assumeTrue(available)
        val m = TsMuxer(video, audio)
        val f = File(dir, "padded.ts")
        val filler = TsMuxer.nullPacket()
        f.outputStream().use { o ->
            frames.forEachIndexed { i, fr ->
                o.write(m.write(fr))
                if (i == 0) repeat(8000) { o.write(filler) } // the burst after the first IDR
                repeat(40) { o.write(filler) }
            }
        }
        assertEquals("", decodeErrors(f.path))
        val counts = probe(f.path)
        assertEquals(videoCount, counts["h264"])
        assertEquals(audioCount, counts["aac"])
    }

    @Test fun fragmentedMp4PerFrame() {
        assumeTrue(available)
        val m = Fmp4Muxer(video, audio)
        val fr = Fmp4Fragmenter(m)
        val f = File(dir, "out.mp4")
        f.outputStream().use { o ->
            o.write(m.initSegment())
            frames.forEach { fr.write(it).forEach(o::write) }
        }
        assertEquals("", decodeErrors(f.path))
        val counts = probe(f.path)
        assertEquals(videoCount - 1, counts["h264"]) // the last frame is held back until its successor comes
        assertEquals(audioCount, counts["aac"])
    }

    private fun hls(container: HlsContainer) {
        assumeTrue(available)
        val sub = File(dir, "hls-${container.extension}").apply { mkdirs() }
        val s = HlsSegmenter(container, video, audio, 2)
        val segs = frames.flatMap { s.write(it) } + listOfNotNull(s.flush())
        s.init?.let { File(sub, it.first).writeBytes(it.second) }
        segs.forEach { File(sub, it.name).writeBytes(it.bytes) }
        File(sub, "index.m3u8").writeText(HlsPlaylist.render(segs, 2, 0, true, container))
        assertTrue(segs.size >= 2)
        val path = File(sub, "index.m3u8").path
        assertEquals("", decodeErrors(path))
        val counts = probe(path)
        assertEquals(videoCount, counts["h264"])
        assertEquals(audioCount, counts["aac"])
    }

    @Test fun hlsTs() = hls(HlsContainer.Ts)

    @Test fun hlsFmp4() = hls(HlsContainer.Fmp4)
}
