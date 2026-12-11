package com.allcast.stream

import com.allcast.capture.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsTest {
    @Test fun segmenterCutsOnKeyFramesAroundTarget() {
        var asked = 0
        val s = HlsSegmenter(HlsContainer.Ts, MuxFixtures.video, MuxFixtures.audio, 2, clock = { 1_700_000_000_000 }, onKeyFrameNeeded = { asked++ })
        val segs = MuxFixtures.frames(9.0, gop = 60).flatMap { s.write(it) } + listOfNotNull(s.flush())
        assertTrue(segs.size >= 4)
        segs.dropLast(1).forEach { assertEquals(2.0, it.durationS, 0.05) }
        segs.forEach { seg ->
            assertEquals(0, seg.bytes.size % 188)
            // Each segment starts with PAT, PMT, then a key frame.
            assertEquals(0, ((seg.bytes[1].toInt() and 0x1F) shl 8) or (seg.bytes[2].toInt() and 0xFF))
        }
        assertEquals(listOf(0L, 1L, 2L, 3L), segs.take(4).map { it.sequence })
        assertEquals(0, asked)
    }

    @Test fun segmenterAsksForKeyFrameWhenLate() {
        var asked = 0
        val s = HlsSegmenter(HlsContainer.Ts, MuxFixtures.video, null, 2, onKeyFrameNeeded = { asked++ })
        MuxFixtures.frames(5.0, gop = 1000).filter { it.track == Track.Video }.forEach { s.write(it) }
        assertTrue(asked > 0)
    }

    @Test fun formatChangeStartsDiscontinuity() {
        val s = HlsSegmenter(HlsContainer.Fmp4, MuxFixtures.video, MuxFixtures.audio, 2)
        val a = MuxFixtures.frames(4.0, gop = 60).flatMap { s.write(it) }
        val b = MuxFixtures.frames(4.0, gop = 60, startUs = 1_010_000_000L, generation = 1).flatMap { s.write(it) }
        assertTrue(a.isNotEmpty() && b.isNotEmpty())
        val firstNew = b.first { it.initName == "init2.mp4" }
        assertTrue(firstNew.discontinuity)
        assertTrue(a.all { !it.discontinuity && it.initName == "init1.mp4" })
        val text = HlsPlaylist.render(a + b, 2, 0, ended = true, container = HlsContainer.Fmp4)
        assertTrue(text, text.contains("#EXT-X-MAP:URI=\"init1.mp4\"\n"))
        assertTrue(text, text.contains("#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"init2.mp4\"\n"))
        assertTrue(text.endsWith("#EXT-X-ENDLIST\n"))
        assertTrue(text.contains("#EXT-X-VERSION:7\n"))
    }

    @Test fun playlistShape() {
        val segs = (5L..10L).map { HlsSegment(it, "seg$it.ts", 2.002, ByteArray(0), 1_700_000_000_000 + it * 2000, false, null) }
        val text = HlsPlaylist.render(segs, 2, 3, ended = false, container = HlsContainer.Ts)
        val lines = text.lines()
        assertEquals("#EXTM3U", lines[0])
        assertTrue("#EXT-X-TARGETDURATION:2" in lines)
        assertTrue("#EXT-X-MEDIA-SEQUENCE:5" in lines)
        assertTrue("#EXT-X-DISCONTINUITY-SEQUENCE:3" in lines)
        assertEquals(6, lines.count { it == "#EXTINF:2.002," })
        assertEquals(6, lines.count { it.startsWith("#EXT-X-PROGRAM-DATE-TIME:2023-11-14T22:") })
        assertTrue(lines.none { it == "#EXT-X-ENDLIST" })
    }

    @Test fun liveStreamServesPlaylistAndSegments() {
        val server = HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        try {
            val lease = server.lease()
            val bus = com.allcast.capture.FrameBus()
            bus.setVideoFormat(MuxFixtures.video); bus.setAudioFormat(MuxFixtures.audio)
            val hls = HlsLiveStream(lease, bus, windowSize = 3, keepAfter = 1)
            assertEquals(404, get(hls.playlistUrl).first)
            MuxFixtures.frames(12.0, gop = 60).forEach { hls.write(it) }
            val (code, body) = get(hls.playlistUrl)
            assertEquals(200, code)
            val text = String(body)
            val names = text.lines().filter { it.endsWith(".ts") }
            assertEquals(3, names.size)
            names.forEach { assertEquals(200, get(hls.playlistUrl.replace("index.m3u8", it)).first) }
            // Long gone segments are no longer served.
            assertEquals(404, get(hls.playlistUrl.replace("index.m3u8", "seg0.ts")).first)
            hls.close()
            assertTrue(String(get(hls.playlistUrl).second).endsWith("#EXT-X-ENDLIST\n"))
        } finally {
            server.close()
        }
    }

    private fun get(url: String): Pair<Int, ByteArray> {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        return try {
            val code = c.responseCode
            code to (if (code < 400) c.inputStream.readBytes() else ByteArray(0))
        } finally { c.disconnect() }
    }
}
