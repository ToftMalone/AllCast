package com.allcast.stream

import com.allcast.capture.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsTest {
    @Test fun segmenterCutsOnKeyFramesAroundTarget() {
        val asked = ArrayList<Boolean>()
        val s = HlsSegmenter(HlsContainer.Ts, MuxFixtures.video, MuxFixtures.audio, 2, clock = { 1_700_000_000_000 }, onKeyFrameNeeded = { asked += it })
        val segs = MuxFixtures.frames(9.0, gop = 60).flatMap { s.write(it) } + listOfNotNull(s.flush())
        assertTrue(segs.size >= 4)
        segs.dropLast(1).forEach { assertEquals(2.0, it.durationS, 0.05) }
        segs.forEach { seg ->
            assertEquals(0, seg.bytes.size % 188)
            // Each segment starts with PAT, PMT, then a key frame.
            assertEquals(0, ((seg.bytes[1].toInt() and 0x1F) shl 8) or (seg.bytes[2].toInt() and 0xFF))
        }
        assertEquals(listOf(0L, 1L, 2L, 3L), segs.take(4).map { it.sequence })
        // Key frames on time: at most one early request per segment, never a forced one.
        assertTrue(asked.toString(), asked.size <= segs.size && asked.none { it })
    }

    /**
     * A still screen: the encoder repeats a frame every 100 ms and counts frames for its key-frame interval, so its own
     * key frames come seconds late; it makes one only when asked. Every segment still starts on a key frame with SPS
     * and PPS, and no EXTINF rounds above the target (RFC 8216 §4.3.3.1).
     */
    @Test fun stillScreenSegmentsStayWithinTarget() {
        var pending = false
        val s = HlsSegmenter(HlsContainer.Ts, MuxFixtures.video, null, 4, onKeyFrameNeeded = { pending = true })
        val segs = ArrayList<HlsSegment>()
        val rnd = kotlin.random.Random(5)
        for (i in 0 until 300) {
            // Its own key frame every 30 frames = every 3 s at 10 fps... counted at 30 fps: every 12 s.
            val key = i == 0 || pending || i % 120 == 0
            pending = false
            val slice = byteArrayOf(if (key) 0x65 else 0x41) + rnd.nextBytes(200)
            val nals = if (key) listOf(MuxFixtures.SPS_HIGH_320, MuxFixtures.PPS_HIGH_320, slice) else listOf(slice)
            segs += s.write(com.allcast.capture.EncodedFrame(Track.Video, H264.annexB(nals), 1_000_000_000L + i * 100_000L, key))
        }
        assertTrue(segs.size >= 6)
        segs.forEach { seg ->
            assertTrue("EXTINF ${seg.durationS}", Math.round(seg.durationS) <= 4)
            assertTrue("EXTINF ${seg.durationS}", seg.durationS >= 3.8)
            val es = videoEs(seg.bytes)
            val types = H264.nals(es).map { H264.type(it) }
            assertTrue(types.toString(), types.indexOf(H264.NAL_SPS) in 0 until types.indexOf(5))
        }
    }

    /** The playlist a receiver is given once [HlsLiveStream.awaitLiveStart] is true: RFC 8216's rules for a live start. */
    @Test fun liveStartPlaylistFollowsRfc8216() {
        val server = HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        try {
            val bus = com.allcast.capture.FrameBus()
            bus.setVideoFormat(MuxFixtures.video); bus.setAudioFormat(MuxFixtures.audio)
            val fetches = ArrayList<HlsFetch>()
            // The server reports a fetch after the body is flushed, so the client can read it all before the report:
            // wait for both (the playlist and a segment) before looking at them. Each connection has its own server
            // thread, so the two reports may come in either order.
            val reported = java.util.concurrent.CountDownLatch(2)
            val hls = HlsLiveStream(server.lease(), bus, targetDurationS = 4, onFetch = {
                synchronized(fetches) { fetches += it }
                reported.countDown()
            })
            val frames = MuxFixtures.frames(30.0, gop = 120)
            var i = 0
            // One segment, then two: there is media, but no legal start point yet.
            while (hls.stats().segments < 2) hls.write(frames[i++])
            assertTrue(hls.ready)
            assertTrue(!hls.liveStartReady)
            assertTrue(!kotlinx.coroutines.runBlocking { hls.awaitLiveStart(10) })
            assertTrue(PlaylistRules.liveStartViolations(hls.playlistText!!).isNotEmpty())
            while (!hls.liveStartReady) hls.write(frames[i++])
            assertTrue(kotlinx.coroutines.runBlocking { hls.awaitLiveStart(10) })
            val (code, body) = get(hls.playlistUrl)
            assertEquals(200, code)
            val text = String(body)
            assertEquals(emptyList<String>(), PlaylistRules.liveStartViolations(text))
            assertTrue(text, text.contains("#EXT-X-TARGETDURATION:4\n"))
            assertTrue(text.contains("#EXT-X-VERSION:3\n"))
            assertTrue(text.contains("#EXT-X-INDEPENDENT-SEGMENTS\n"))
            // The target never changes, whatever comes next.
            while (i < frames.size) hls.write(frames[i++])
            val later = PlaylistRules.parse(hls.playlistText!!)
            assertEquals(4, later.target)
            assertTrue(hls.stats().overTarget == 0)
            assertTrue(hls.stats().hasAudio)
            // Requests are seen, with their user agent.
            val seg = get(hls.playlistUrl.replace("index.m3u8", later.uris.last()))
            assertEquals(200, seg.first)
            assertTrue("both fetches reported", reported.await(5, java.util.concurrent.TimeUnit.SECONDS))
            synchronized(fetches) {
                assertEquals(listOf("index.m3u8", later.uris.last()).sorted(), fetches.map { it.name }.sorted())
                assertTrue(fetches.all { it.client == "127.0.0.1" && it.error == null })
            }
            assertEquals(1, hls.stats().playlistFetches)
            assertEquals(1, hls.stats().segmentFetches)
            hls.close()
        } finally {
            server.close()
        }
    }

    /** The video ES of the first PES of a segment's video PID. */
    private fun videoEs(ts: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var started = false
        for (off in 0 until ts.size step 188) {
            val pid = ((ts[off + 1].toInt() and 0x1F) shl 8) or (ts[off + 2].toInt() and 0xFF)
            if (pid != TsMuxer.VIDEO_PID) continue
            val pusi = ts[off + 1].toInt() and 0x40 != 0
            if (pusi && started) break
            val afc = (ts[off + 3].toInt() shr 4) and 3
            var p = off + 4
            if (afc and 2 != 0) p += 1 + (ts[p].toInt() and 0xFF)
            if (pusi) { started = true; p += 9 + (ts[p + 8].toInt() and 0xFF) }
            if (started) out.write(ts, p, off + 188 - p)
        }
        return out.toByteArray()
    }

    @Test fun segmenterAsksForKeyFrameWhenLate() {
        var asked = 0
        val s = HlsSegmenter(HlsContainer.Ts, MuxFixtures.video, null, 2, onKeyFrameNeeded = { asked++ })
        MuxFixtures.frames(5.0, gop = 1000).filter { it.track == Track.Video }.forEach { s.write(it) }
        assertTrue(asked > 0)
    }

    @Test fun formatChangeStartsDiscontinuity() {
        val s = HlsSegmenter(HlsContainer.Ts, MuxFixtures.video, MuxFixtures.audio, 2)
        val a = MuxFixtures.frames(4.0, gop = 60).flatMap { s.write(it) }
        val b = MuxFixtures.frames(4.0, gop = 60, startUs = 1_010_000_000L, generation = 1).flatMap { s.write(it) }
        assertTrue(a.isNotEmpty() && b.isNotEmpty())
        // The segment the format change closes is the old one's; the first of the new format follows, marked.
        assertTrue(a.none { it.discontinuity })
        assertEquals(1, b.count { it.discontinuity })
        assertTrue(b.indexOfFirst { it.discontinuity } >= 1)
        val text = HlsPlaylist.render(a + b, 2, 0, ended = true, container = HlsContainer.Ts)
        assertTrue(text, text.contains("#EXT-X-DISCONTINUITY\n"))
        assertTrue(text, !text.contains("#EXT-X-MAP"))
        assertTrue(text.endsWith("#EXT-X-ENDLIST\n"))
        assertTrue(text.contains("#EXT-X-VERSION:3\n"))
    }

    @Test fun playlistShape() {
        val segs = (5L..10L).map { HlsSegment(it, "seg$it.ts", 2.002, ByteArray(0), 1_700_000_000_000 + it * 2000, false) }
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
