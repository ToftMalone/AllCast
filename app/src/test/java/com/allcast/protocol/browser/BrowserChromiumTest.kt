package com.allcast.protocol.browser

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import com.allcast.cast.CaptureStats
import com.allcast.cast.CastJob
import com.allcast.cast.CastResult
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.Aac
import com.allcast.stream.BytesResource
import com.allcast.stream.H264
import com.allcast.stream.HttpServer
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * End to end in a real browser: real H.264 + AAC (x264 and ffmpeg's AAC, made at test time) published on the frame
 * bus in real time, muxed and sent by the browser protocol over the real server and WebSocket, to the real page
 * (assets/browser/index.html) in headless Chromium (Playwright). Checks that the `<video>` plays (its time advances
 * and frames are decoded), that the page follows a new session by itself, and that media are played and driven from
 * the phone. Skipped when ffmpeg, Node or Playwright is missing.
 */
class BrowserChromiumTest {
    private fun run(vararg cmd: String): Pair<Int, String> {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    private fun available(): Boolean = runCatching {
        run("ffmpeg", "-version").first == 0 && run("node", "-e", "require('playwright')").first == 0
    }.getOrDefault(false)

    /** A real stream as the capture would give it: access units split at each AUD, AAC frames out of ADTS. */
    private class Stream(val frames: List<EncodedFrame>, val video: VideoFormat, val audio: AudioFormat, val loopUs: Long)

    private fun stream(h264: File, aac: File, width: Int, height: Int): Stream {
        val nals = H264.nals(h264.readBytes())
        val aus = ArrayList<MutableList<ByteArray>>()
        for (n in nals) {
            if (H264.type(n) == H264.NAL_AUD || aus.isEmpty()) aus.add(ArrayList())
            aus.last() += n
        }
        val sps = nals.first { H264.type(it) == H264.NAL_SPS }
        val pps = nals.first { H264.type(it) == H264.NAL_PPS }
        val video = VideoFormat(width, height, 30, 1_000_000, sps, pps)
        val vf = aus.mapIndexed { i, au -> H264.annexB(au).let { EncodedFrame(Track.Video, it, i * 1_000_000L / 30, H264.isKeyFrame(it)) } }
        val (cfg, raws) = Aac.splitAdts(aac.readBytes())
        val audio = AudioFormat(cfg!!.sampleRate, cfg.channels, AudioCodec.Aac, Aac.config(cfg.sampleRate, cfg.channels), 128_000)
        val loopUs = vf.size * 1_000_000L / 30
        val af = raws.mapIndexed { j, r -> EncodedFrame(Track.Audio, r, j * 1024L * 1_000_000 / cfg.sampleRate, true) }
            .filter { it.ptsUs < loopUs }
        return Stream((vf + af).sortedBy { it.ptsUs }, video, audio, loopUs)
    }

    /**
     * Frames of a real stream published on the bus at the pace they were captured, in a loop, with fresh timestamps
     * on the bus's clock. [switchTo] is the encoder restarting with another format (a rotation): a new generation.
     */
    private class RealtimeSource(private var stream: Stream) : MirrorSource {
        override val bus = FrameBus()
        override val stats: StateFlow<CaptureStats> = MutableStateFlow(CaptureStats())
        @Volatile var running = true
        @Volatile private var next: Stream? = null
        private var thread: Thread? = null
        private var generation = 0

        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            bus.setVideoFormat(stream.video)
            bus.setAudioFormat(stream.audio)
            if (thread == null) thread = Thread(::pump, "test-capture").apply { isDaemon = true; start() }
            return CastResult.Ok(StreamFormat(stream.video, stream.audio))
        }

        fun switchTo(s: Stream) { next = s }

        private fun now() = System.nanoTime() / 1000

        private fun pump() {
            var loopStart = now() + 20_000
            var i = 0
            while (running) {
                next?.let { s ->
                    next = null
                    stream = s
                    generation++
                    bus.setVideoFormat(s.video.copy(generation = generation))
                    i = 0
                    loopStart = now() + 10_000
                }
                val frames = stream.frames
                if (i == frames.size) { i = 0; loopStart += stream.loopUs }
                val f = frames[i++]
                val pts = loopStart + (f.ptsUs - frames.first().ptsUs)
                val waitUs = pts - now()
                if (waitUs > 0) Thread.sleep(waitUs / 1000, ((waitUs % 1000) * 1000).toInt())
                bus.publish(EncodedFrame(f.track, f.data, pts, f.key, generation))
            }
        }

        override fun requestKeyFrame() {}
        override fun setBitrate(bitsPerSecond: Int) {}
    }

    @Test fun livePageInChromium() {
        assumeTrue("ffmpeg, node and playwright are needed", available())
        val dir = Files.createTempDirectory("allcast-browser-e2e").toFile()
        val h264 = File(dir, "in.h264")
        val aac = File(dir, "in.aac")
        val clip = File(dir, "clip.mp4")
        val jpeg = File(dir, "photo.jpg")
        check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30", "-t", "4",
            "-c:v", "libx264", "-profile:v", "high", "-pix_fmt", "yuv420p", "-bf", "0", "-g", "30",
            "-x264-params", "aud=1", "-f", "h264", h264.path).first == 0)
        check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "4",
            "-ac", "2", "-c:a", "aac", "-b:a", "128k", "-f", "adts", aac.path).first == 0)
        check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=25", "-f", "lavfi",
            "-i", "sine=frequency=220:sample_rate=44100", "-t", "8", "-c:v", "libx264", "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-movflags", "+faststart", clip.path).first == 0)
        check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=800x600", "-frames:v", "1", jpeg.path).first == 0)

        val h264Portrait = File(dir, "portrait.h264")
        check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=360x640:rate=30", "-t", "2",
            "-c:v", "libx264", "-profile:v", "high", "-pix_fmt", "yuv420p", "-bf", "0", "-g", "30",
            "-x264-params", "aud=1", "-f", "h264", h264Portrait.path).first == 0)
        val h264Hd = File(dir, "hd.h264")
        check(run("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30", "-t", "2",
            "-c:v", "libx264", "-profile:v", "high", "-pix_fmt", "yuv420p", "-bf", "0", "-g", "30",
            "-x264-params", "aud=1", "-f", "h264", h264Hd.path).first == 0)
        val landscape = stream(h264, aac, 640, 360)
        val hd = stream(h264Hd, aac, 1280, 720)
        val portrait = stream(h264Portrait, aac, 360, 640)
        val source = RealtimeSource(landscape)

        val server = HttpServer(InetAddress.getLoopbackAddress())
        check(server.start())
        val device = Device("browser", "Navigateur", DeviceKind.Computer,
            listOf(Endpoint(Protocol.Browser, "127.0.0.1", capabilities = setOf(Capability.Mirror))))
        val p = protocol()
        fun connect(job: CastJob) = runBlocking { (p.connect(device, device.endpoints.first(), FakeContext(server, job)) as CastResult.Ok).value as BrowserConnection }

        val script = File(dir, "e2e.js").apply { writeText(NODE_SCRIPT) }
        val first = connect(CastJob.Mirror)
        val node = ProcessBuilder("node", script.path, "http://${first.viewerAddress}/").redirectErrorStream(true).start()
        val lines = LinkedBlockingQueue<String>()
        val transcript = StringBuffer()
        Thread {
            node.inputStream.bufferedReader().forEachLine { transcript.appendLine(it); lines.put(it) }
            lines.put("EXIT")
        }.apply { isDaemon = true }.start()
        val toNode = node.outputStream.bufferedWriter()
        fun tell(s: String) { toNode.write(s + "\n"); toNode.flush() }
        fun await(tag: String, timeoutS: Long = 40): Map<String, Any?> {
            val deadline = System.nanoTime() + timeoutS * 1_000_000_000
            while (true) {
                val left = deadline - System.nanoTime()
                val l = lines.poll(left.coerceAtLeast(0), TimeUnit.NANOSECONDS)
                    ?: throw AssertionError("no $tag from the browser:\n$transcript")
                if (l == "EXIT" || l.startsWith("FAIL")) throw AssertionError("browser: $l\n$transcript")
                if (l.startsWith("$tag ")) return BrowserJson.read(l.substringAfter(' '))!!
            }
        }
        fun d(m: Map<String, Any?>, k: String) = (m[k] as? Double) ?: Double.NaN

        try {
            // 1. The page waits, in French for a French browser.
            val page = await("PAGE")
            assertEquals("En attente de l’écran…", page["waitText"])
            eventually(15_000, "a viewer") { first.link.value == LinkState.Connected }
            runBlocking { assertEquals(CastResult.Done, first.startMirroring(source)) }

            // 2. The live screen plays: time advances, frames are decoded, close to the live edge.
            val live = await("LIVE")
            println("BrowserChromiumTest live: $live")
            assertTrue("time advances: $live", d(live, "advanced") > 2.0)
            assertTrue("frames decoded: $live", d(live, "decoded") > 50)
            assertEquals(640.0, d(live, "w"), 0.0)
            assertTrue("buffered ahead ≤ 0.5 s: $live", d(live, "ahead") <= 0.6)
            eventually(10_000, "a latency measure") { first.mirrorStats.value.latencyMs != null }
            val latency = first.mirrorStats.value.latencyMs!!
            println("BrowserChromiumTest measured latency (capture clock to shown frame): $latency ms")
            assertTrue("latency $latency", latency in 0..1500)

            // 3. The session ends and a new one starts: the page follows to the new address by itself.
            runBlocking { first.stopMirroring(); first.close() }
            val second = connect(CastJob.Mirror)
            tell("NEXT")
            eventually(20_000, "the page back") { second.link.value == LinkState.Connected }
            runBlocking { second.startMirroring(source) }
            val again = await("RECONNECTED")
            println("BrowserChromiumTest after a new session: $again")
            assertTrue((again["url"] as String).contains(second.lease.token))
            assertTrue("time advances again: $again", d(again, "advanced") > 1.0)

            // 4. A video from the phone (Range requests on the core's resource), driven from the phone.
            val mediaLease = server.lease()
            val clipUrl = mediaLease.publish("media/1.mp4", BytesResource(clip.readBytes(), "video/mp4"))
            val photoUrl = mediaLease.publish("media/2.jpg", BytesResource(jpeg.readBytes(), "image/jpeg"))
            val media = connect(CastJob.Media)
            runBlocking { media.load(RemoteMedia(clipUrl, "video/mp4", MediaType.Video, "Clip", durationMs = 8000)) }
            tell("MEDIA")
            val played = await("MEDIA")
            println("BrowserChromiumTest media: $played")
            assertTrue("the video plays: $played", d(played, "t") > 1.0)
            eventually(5000, "Playing reported") { media.status.value.state == PlaybackState.Playing && (media.status.value.positionMs ?: 0) > 500 }
            assertEquals(8000.0, (media.status.value.durationMs ?: 0).toDouble(), 100.0)
            runBlocking { media.pause(); media.seek(5000) }
            eventually(5000, "Paused at 5 s reported") {
                media.status.value.state == PlaybackState.Paused && (media.status.value.positionMs ?: 0) in 4900..5100
            }
            runBlocking { media.setVolume(0.3f) }
            eventually(5000, "volume reported") { media.status.value.volume?.let { it in 0.29f..0.31f } == true }
            runBlocking { media.play() }
            eventually(5000, "Playing again") { media.status.value.state == PlaybackState.Playing && (media.status.value.positionMs ?: 0) > 5000 }

            // 5. A photo.
            runBlocking { media.load(RemoteMedia(photoUrl, "image/jpeg", MediaType.Photo, "Photo")) }
            tell("PHOTO")
            val photo = await("PHOTO")
            assertEquals(800.0, d(photo, "w"), 0.0)
            eventually(5000, "photo shown") { media.status.value.url == photoUrl && media.status.value.state == PlaybackState.Playing }

            // 6. Back to the screen when the media stops.
            runBlocking { media.stop(); media.close() }
            tell("BACK")
            val back = await("BACK")
            assertTrue("live again: $back", d(back, "advanced") > 1.0)

            // 7. The encoder restarts with another size (the phone turned): the page follows without a new page.
            source.switchTo(portrait)
            tell("ROTATE")
            val turned = await("ROTATE")
            println("BrowserChromiumTest after a format change: $turned")
            assertEquals(360.0, d(turned, "w"), 0.0)
            assertEquals(640.0, d(turned, "h"), 0.0)
            assertTrue("plays after the change: $turned", d(turned, "advanced") > 1.0)
            assertEquals("same codecs: the same MediaSource goes on", true, turned["sameMediaSource"])

            // 8. Another codec string (a higher H.264 level): the page builds a new MediaSource.
            assertTrue(hd.video.codecString != portrait.video.codecString)
            source.switchTo(hd)
            tell("LEVEL")
            val level = await("ROTATE")
            println("BrowserChromiumTest after a codec change: $level")
            assertEquals(1280.0, d(level, "w"), 0.0)
            assertTrue("plays after the codec change: $level", d(level, "advanced") > 1.0)
            assertEquals(false, level["sameMediaSource"])
            tell("DONE")
            await("BYE")
            runBlocking { second.close() }
            mediaLease.close()
        } finally {
            source.running = false
            node.destroy()
            server.close()
            dir.deleteRecursively()
        }
    }

    private companion object {
        /** Drives the page in headless Chromium; talks with the test over stdin/stdout. */
        const val NODE_SCRIPT = """
const { chromium } = require('playwright');
const readline = require('readline');
const rl = readline.createInterface({ input: process.stdin });
const pending = []; let waiter = null;
rl.on('line', (l) => { if (waiter) { const w = waiter; waiter = null; w(l); } else pending.push(l); });
const next = () => pending.length ? Promise.resolve(pending.shift()) : new Promise((r) => { waiter = r; });
const out = (tag, o) => console.log(tag + ' ' + JSON.stringify(o || {}));

(async () => {
  const browser = await chromium.launch();
  const ctx = await browser.newContext({ locale: 'fr-FR' });
  const page = await ctx.newPage();
  page.on('pageerror', (e) => console.log('PAGEERROR ' + e.message));
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const state = async (id) => {
    try {
      return await page.evaluate((id) => {
        const v = document.getElementById(id);
        const q = v.getVideoPlaybackQuality ? v.getVideoPlaybackQuality() : { totalVideoFrames: 0, droppedVideoFrames: 0 };
        const b = v.buffered;
        return { t: v.currentTime, frames: q.totalVideoFrames, dropped: q.droppedVideoFrames, hidden: v.hidden,
          paused: v.paused, w: v.videoWidth, h: v.videoHeight, ahead: b.length ? b.end(b.length - 1) - v.currentTime : null,
          url: location.href, src: v.src, err: v.error ? v.error.code : null };
      }, id);
    } catch (e) { return null; }  // navigating
  };
  const until = async (fn, ms, what) => {
    const end = Date.now() + ms;
    while (Date.now() < end) { const s = await fn(); if (s) return s; await sleep(200); }
    throw new Error('timeout: ' + what);
  };
  const playing = async (id, what) => {
    const a = await until(async () => { const s = await state(id); return s && !s.hidden && s.t > 0.5 && s.frames > 10 ? s : null; }, 30000, what);
    await sleep(3000);
    const b = await state(id);
    return { a, b, advanced: b.t - a.t, decoded: b.frames - a.frames, dropped: b.dropped, ahead: b.ahead, w: b.w, h: b.h, url: b.url };
  };
  try {
    await page.goto(process.argv[2]);
    await until(async () => (await page.textContent('#msg')).includes('…') || null, 5000, 'text');
    out('PAGE', { waitText: await until(async () => { const t = await page.textContent('#msg'); return t.startsWith('En attente') ? t : null; }, 15000, 'waiting text') });
    out('LIVE', await playing('live', 'live'));
    await next();  // NEXT: a new session
    const first = page.url();
    await until(async () => page.url() !== first || null, 30000, 'new address');
    out('RECONNECTED', await playing('live', 'live after reconnect'));
    await next();  // MEDIA
    const m = await until(async () => { const s = await state('mv'); return s && !s.hidden && s.t > 1.2 ? s : null; }, 20000, 'media video');
    out('MEDIA', m);
    await next();  // PHOTO
    out('PHOTO', await until(async () => page.evaluate(() => {
      const p = document.getElementById('photo');
      return !p.hidden && p.naturalWidth > 0 ? { w: p.naturalWidth } : null;
    }), 10000, 'photo'));
    await next();  // BACK
    out('BACK', await playing('live', 'live after media'));
    await next();  // ROTATE
    const before = (await state('live')).src;
    await until(async () => { const s = await state('live'); return s && s.w === 360 && s.h === 640 ? s : null; }, 15000, 'portrait');
    out('ROTATE', Object.assign(await playing('live', 'live after rotation'), { sameMediaSource: before === (await state('live')).src }));
    await next();  // LEVEL
    const before2 = (await state('live')).src;
    await until(async () => { const s = await state('live'); return s && s.w === 1280 ? s : null; }, 15000, 'hd');
    out('ROTATE', Object.assign(await playing('live', 'live after codec change'), { sameMediaSource: before2 === (await state('live')).src }));
    await next();  // DONE
    out('BYE');
  } catch (e) {
    console.log('FAIL ' + e.message);
  }
  await browser.close();
  process.exit(0);
})();
"""
    }
}
