package com.allcast.protocol.dlna

import android.content.Context
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import com.allcast.cast.CaptureStats
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastJournal
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.cast.errorOrNull
import com.allcast.data.AppSettings
import com.allcast.discovery.MiniXml
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.ByteArraySource
import com.allcast.stream.BytesResource
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpServer
import com.allcast.stream.MuxFixtures
import com.allcast.stream.SeekableResource
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The DLNA protocol against [FakeRenderer] over loopback: connect, load → play → position → pause → seek → stop,
 * volume, Sink filtering, refusals, takeover, loss, and the live screen (accepted and refused).
 */
class DlnaConnectionTest {
    private lateinit var tv: FakeRenderer
    private lateinit var phone: HttpServer
    private lateinit var core: HttpLease
    private lateinit var scope: CoroutineScope
    private val video = Random(11).nextBytes(300_000)
    private val photo = Random(12).nextBytes(40_000)
    private val timing = DlnaTiming(
        pollMs = 50, idlePollMs = 50, slowEvery = 3, failuresBeforeLost = 3, stoppedPollsBeforeRefused = 4,
        liveProbeMs = 4000, liveConfirmMs = 300, liveProbePollMs = 50, livePollMs = 50,
    )

    @Before fun setUp() {
        tv = FakeRenderer()
        phone = HttpServer(InetAddress.getLoopbackAddress())
        assertTrue(phone.start())
        core = phone.lease()
        core.publish("media/7.mp4", SeekableResource(ByteArraySource(video), "video/mp4"))
        core.publish("media/8.jpg", BytesResource(photo, "image/jpeg"))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After fun tearDown() {
        scope.cancel()
        tv.close()
        phone.close()
    }

    private inner class Ctx(override val job: CastJob) : CastContext {
        val steps = mutableListOf<ConnectStep>()
        override val android: Context get() = error("no Android here")
        override val scope: CoroutineScope get() = this@DlnaConnectionTest.scope
        override val settings = AppSettings()
        override val localAddress: String = "127.0.0.1"
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? = null
        override suspend fun http(): CastResult<HttpLease> = CastResult.Ok(phone.lease())
        val journal = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) {
            journal += "${step.name} · ${outcome.name} · $detail"
        }
    }

    private fun protocol(t: DlnaTiming = timing) = DlnaProtocol(socketFactory = { Socket() }, clock = { System.nanoTime() / 1_000_000 }, timing = t, screenTitle = { "Écran du téléphone" })

    private fun device() = Device(
        "tv", "Samsung Q60", DeviceKind.Tv,
        listOf(Endpoint(Protocol.Dlna, "127.0.0.1", tv.server.port, setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo), attributes = tv.attributes())),
    )

    private fun connect(job: CastJob = CastJob.Media, ctx: Ctx = Ctx(job), t: DlnaTiming = timing): CastResult<CastConnection> = runBlocking {
        val d = device()
        protocol(t).connect(d, d.endpoints.first(), ctx)
    }

    private fun connected(job: CastJob = CastJob.Media): DlnaConnection =
        (connect(job) as CastResult.Ok).value as DlnaConnection

    /** The journal of the test running, told when an await times out. */
    @Volatile private var journalOnFailure: List<String>? = null

    private fun await(what: String, timeoutMs: Long = 5000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(20)
        }
        throw AssertionError("timed out waiting for $what${journalOnFailure?.let { "; journal: $it" } ?: ""}")
    }

    private fun media(type: MediaType = MediaType.Video, name: String = "media/7.mp4", mime: String = "video/mp4") = RemoteMedia(
        url = core.url(name), mimeType = mime, type = type, title = "Vacances & plage",
        artworkUrl = core.url("art/7.jpg"), durationMs = 100_000, sizeBytes = if (type == MediaType.Photo) photo.size.toLong() else video.size.toLong(),
    )

    private fun didlOf(call: FakeRenderer.Call) = MiniXml.parse(call.args.getValue("CurrentURIMetaData"))!!

    @Test fun connectsAndReadsWhatTheRendererCanDo() {
        val ctx = Ctx(CastJob.Media)
        val c = (connect(ctx = ctx) as CastResult.Ok).value
        assertEquals(listOf(ConnectStep.Secured), ctx.steps)
        assertEquals(LinkState.Connected, c.link.value)
        assertTrue(c.capabilities.pause)
        assertTrue(c.capabilities.seek)
        assertTrue(c.capabilities.volume)
        assertTrue(c.capabilities.delayedMirror)
        assertTrue(c.capabilities.mirror)
        assertEquals(MediaType.entries.toSet(), c.capabilities.media)
        assertEquals("REL_TIME", (c as DlnaConnection).seekUnit)
        assertEquals(listOf("GetTransportInfo", "GetProtocolInfo"), tv.actions())
        // Exact SOAPACTION and Content-Type on the wire.
        assertEquals("\"${FakeRenderer.AV}#GetTransportInfo\"", tv.calls[0].soapAction)
        assertEquals("\"${FakeRenderer.CM}#GetProtocolInfo\"", tv.calls[1].soapAction)
        assertEquals("text/xml; charset=\"utf-8\"", tv.calls[0].contentType)
        runBlocking { c.close() }
    }

    @Test fun playsAVideoFromLoadToStop() = runBlocking {
        val c = connected()
        assertEquals(CastResult.Done, c.load(media()))
        val set = tv.calls.first { it.action == "SetAVTransportURI" }
        val url = set.args.getValue("CurrentURI")
        assertTrue("served under the connection's own lease: $url", url.contains("/m/") && !url.contains(core.token))
        val didl = didlOf(set)
        assertEquals("Vacances & plage", didl.descendants().first { it.name == "title" }.text)
        assertEquals("object.item.videoItem", didl.descendants().first { it.name == "class" }.text)
        assertEquals(core.url("art/7.jpg"), didl.descendants().first { it.name == "albumArtURI" }.text)
        val res = didl.descendants().first { it.name == "res" }
        assertEquals("http-get:*:video/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", res.attributes["protocolInfo"])
        assertEquals(video.size.toString(), res.attributes["size"])
        assertEquals("0:01:40.000", res.attributes["duration"])
        assertEquals(url, res.text.trim())
        assertEquals("Play", tv.actions()[tv.actions().indexOf("SetAVTransportURI") + 1])
        assertEquals("1", tv.calls.first { it.action == "Play" }.args["Speed"])

        // The TV fetched the file through the DLNA headers, whole.
        await("the TV's GET") { tv.fetches.any { it.method == "GET" && it.bytes == video.size.toLong() } }
        val head = tv.fetches.first { it.method == "HEAD" }
        assertEquals(video.size.toString(), head.headers["content-length"])
        val get = tv.fetches.first { it.method == "GET" }
        assertEquals(200, get.status)
        assertEquals("video/mp4", get.headers["content-type"])
        assertEquals("Streaming", get.headers["transfermode.dlna.org"])
        assertEquals("DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", get.headers["contentfeatures.dlna.org"])
        assertEquals("bytes", get.headers["accept-ranges"])
        assertArrayEquals(video.copyOf(4096), get.firstBytes)

        await("playing") { c.status.value.state == PlaybackState.Playing }
        tv.positionMs = 83_000
        await("position") { c.status.value.positionMs == 83_000L }
        assertEquals(100_000L, c.status.value.durationMs)
        assertEquals(core.url("media/7.mp4"), c.status.value.url)

        assertEquals(CastResult.Done, c.pause())
        await("paused") { c.status.value.state == PlaybackState.Paused }

        assertEquals(CastResult.Done, c.seek(30_500))
        val seek = tv.calls.last { it.action == "Seek" }
        assertEquals("REL_TIME", seek.args["Unit"])
        assertEquals("00:00:30", seek.args["Target"])
        assertEquals("0", seek.args["InstanceID"])
        await("seek position") { c.status.value.positionMs == 30_000L }

        assertEquals(CastResult.Done, c.play())
        await("playing again") { tv.state == "PLAYING" && c.status.value.state == PlaybackState.Playing }

        assertEquals(CastResult.Done, c.stop())
        assertEquals("STOPPED", tv.state)
        assertNull(c.status.value.error)
        c.close()
    }

    @Test fun volumeOnTheRenderersScale() = runBlocking {
        val c = connected()
        c.load(media())
        // GetVolume 20 of 0..40, muted.
        await("volume read") { c.status.value.volume == 0.5f && c.status.value.muted == true }
        assertEquals(CastResult.Done, c.setVolume(0.75f))
        val set = tv.calls.last { it.action == "SetVolume" }
        assertEquals(mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "30"), set.args)
        // Raising the volume of a muted TV unmutes it.
        assertEquals(mapOf("InstanceID" to "0", "Channel" to "Master", "DesiredMute" to "0"), tv.calls.last { it.action == "SetMute" }.args)
        assertEquals(30, tv.volume)
        assertFalse(tv.muted)
        await("volume shown") { c.status.value.volume == 0.75f && c.status.value.muted == false }
        c.close()
    }

    @Test fun aPhotoIsInteractiveAndStaysShownWhenTheTvSaysStopped() = runBlocking {
        val c = connected()
        c.load(media(MediaType.Photo, "media/8.jpg", "image/jpeg"))
        val res = didlOf(tv.calls.first { it.action == "SetAVTransportURI" }).descendants().first { it.name == "res" }
        assertEquals("http-get:*:image/jpeg:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000", res.attributes["protocolInfo"])
        assertEquals("object.item.imageItem.photo", didlOf(tv.calls.first { it.action == "SetAVTransportURI" }).descendants().first { it.name == "class" }.text)
        await("photo fetched") { tv.fetches.any { it.method == "GET" && it.bytes == photo.size.toLong() } }
        tv.state = "STOPPED"
        Thread.sleep(400)
        assertEquals(PlaybackState.Playing, c.status.value.state)
        assertNull(c.status.value.error)
        // No position polling for a picture.
        assertFalse(tv.actions().contains("GetPositionInfo"))
        c.close()
    }

    @Test fun theProxyAnswersRangesAndHeadWithDlnaHeaders() {
        val lease = phone.lease()
        val r = DlnaMediaResource(core.url("media/8.jpg"), "image/jpeg", DlnaFeatures.forFile("image/jpeg", MediaType.Photo), "Interactive", lease)
        val url = java.net.URI(lease.publish("p.jpg", r))
        fun ask(method: String, extra: String): Pair<String, ByteArray> = Socket("127.0.0.1", url.port).use { s ->
            s.getOutputStream().write("$method ${url.rawPath} HTTP/1.1\r\nHost: x\r\n${extra}Connection: close\r\n\r\n".toByteArray())
            val bytes = s.getInputStream().readBytes()
            val split = String(bytes, Charsets.ISO_8859_1).indexOf("\r\n\r\n") + 4
            String(bytes, 0, split, Charsets.ISO_8859_1) to bytes.copyOfRange(split, bytes.size)
        }
        val (head, body) = ask("GET", "Range: bytes=10-19\r\n")
        assertTrue(head, head.startsWith("HTTP/1.1 206"))
        assertTrue(head, head.contains("Content-Range: bytes 10-19/${photo.size}\r\n"))
        assertTrue(head, head.contains("Content-Length: 10\r\n"))
        assertTrue(head, head.contains("transferMode.dlna.org: Interactive\r\n"))
        assertTrue(head, head.contains("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000\r\n"))
        assertArrayEquals(photo.copyOfRange(10, 20), body)
        val (h2, b2) = ask("HEAD", "transferMode.dlna.org: background\r\n")
        assertTrue(h2, h2.startsWith("HTTP/1.1 200"))
        assertTrue(h2, h2.contains("Content-Length: ${photo.size}\r\n"))
        assertTrue(h2, h2.contains("transferMode.dlna.org: Background\r\n"))
        assertEquals(0, b2.size)
        val (h3, _) = ask("GET", "Range: bytes=999999-\r\n")
        assertTrue(h3, h3.startsWith("HTTP/1.1 416"))
        val (h4, _) = ask("POST", "")
        assertTrue(h4, h4.startsWith("HTTP/1.1 405"))
    }

    @Test fun theSinkListDecidesWhatIsSent() = runBlocking {
        tv.sink = "http-get:*:audio/mpeg:DLNA.ORG_PN=MP3,http-get:*:audio/x-m4a:*"
        val c = connected()
        assertEquals(setOf(MediaType.Audio), c.capabilities.media)
        assertFalse(c.capabilities.mirror)
        val refused = c.load(media())
        assertTrue(refused.errorOrNull() is CastError.MediaNotSupported)
        assertFalse(tv.actions().contains("SetAVTransportURI"))
        // audio/mp4 goes in the renderer's own spelling, in the DIDL and in Content-Type.
        core.publish("media/9.m4a", BytesResource(video.copyOf(5000), "audio/mp4"))
        assertEquals(CastResult.Done, c.load(media(MediaType.Audio, "media/9.m4a", "audio/mp4").copy(subtitle = "Artiste")))
        val didl = didlOf(tv.calls.first { it.action == "SetAVTransportURI" })
        assertTrue(didl.descendants().first { it.name == "res" }.attributes["protocolInfo"]!!.startsWith("http-get:*:audio/x-m4a:DLNA.ORG_OP=01"))
        assertEquals("Artiste", didl.descendants().first { it.name == "artist" }.text)
        assertEquals("object.item.audioItem.musicTrack", didl.descendants().first { it.name == "class" }.text)
        await("m4a fetched") { tv.fetches.any { it.method == "GET" && it.bytes == 5000L } }
        assertEquals("audio/x-m4a", tv.fetches.first { it.method == "GET" }.headers["content-type"])
        c.close()
    }

    @Test fun theRenderersSpellingKeepsTheFileExtension() = runBlocking {
        tv.sink = "http-get:*:audio/x-flac:*,http-get:*:image/jpg:*"
        val c = connected()
        core.publish("media/8.flac", BytesResource(video.copyOf(4000), "audio/flac"))
        assertEquals(CastResult.Done, c.load(media(MediaType.Audio, "media/8.flac", "audio/flac")))
        core.publish("media/6.jpg", BytesResource(photo, "image/jpeg"))
        assertEquals(CastResult.Done, c.load(media(MediaType.Photo, "media/6.jpg", "image/jpeg")))
        val uris = tv.calls.filter { it.action == "SetAVTransportURI" }.map { it.args.getValue("CurrentURI") }
        assertTrue(uris[0], uris[0].endsWith(".flac"))
        assertTrue(uris[1], uris[1].endsWith(".jpg"))
        val res = tv.calls.filter { it.action == "SetAVTransportURI" }.map { didlOf(it).descendants().first { e -> e.name == "res" }.attributes["protocolInfo"]!! }
        assertTrue(res[0], res[0].startsWith("http-get:*:audio/x-flac:"))
        assertTrue(res[1], res[1].startsWith("http-get:*:image/jpg:"))
        c.close()
    }

    @Test fun aRefusedDlnaFieldIsRetriedWithAWildcard() = runBlocking {
        tv.refuseDlnaFields = true
        val c = connected()
        assertEquals(CastResult.Done, c.load(media()))
        val sets = tv.calls.filter { it.action == "SetAVTransportURI" }
        assertEquals(2, sets.size)
        assertTrue(didlOf(sets[1]).descendants().first { it.name == "res" }.attributes["protocolInfo"]!!.endsWith("video/mp4:*"))
        c.close()
    }

    @Test fun aFileTheTvCannotPlayEndsInAnError() = runBlocking {
        tv.failToPlay = true
        val c = connected()
        assertEquals(CastResult.Done, c.load(media()))
        await("refusal") { c.status.value.error is CastError.MediaNotSupported }
        c.close()
    }

    @Test fun errorOccurredIsAnError() = runBlocking {
        val c = connected()
        c.load(media())
        await("playing") { c.status.value.state == PlaybackState.Playing }
        tv.state = "STOPPED"
        tv.status = "ERROR_OCCURRED"
        await("error") { c.status.value.error is CastError.MediaNotSupported }
        c.close()
    }

    @Test fun theEndOfAFileIsEnded() = runBlocking {
        val c = connected()
        c.load(media())
        await("playing") { c.status.value.state == PlaybackState.Playing }
        tv.state = "STOPPED"
        await("ended") { c.status.value.state == PlaybackState.Ended }
        assertEquals(100_000L, c.status.value.positionMs)
        assertEquals(LinkState.Connected, c.link.value)
        c.close()
    }

    @Test fun anotherControllerTakingTheTvClosesTheSession() = runBlocking {
        val c = connected()
        c.load(media())
        await("playing") { c.status.value.state == PlaybackState.Playing }
        tv.uri = "http://192.168.1.77:9000/other.mp4"
        await("closed") { c.link.value == LinkState.Closed }
        c.close()
    }

    @Test fun aTvThatStopsAnsweringIsLost() = runBlocking {
        val c = connected()
        c.load(media())
        await("playing") { c.status.value.state == PlaybackState.Playing }
        tv.close()
        await("lost") { c.link.value is LinkState.Lost }
        val e = (c.link.value as LinkState.Lost).error
        assertTrue(e.toString(), e.retryable)
        c.close()
    }

    @Test fun aTvThatIsOffIsUnreachable() {
        tv.close()
        val r = connect()
        assertTrue(r.errorOrNull().toString(), r.errorOrNull()?.retryable == true)
    }

    @Test fun withoutPauseOrRelTime() = runBlocking {
        tv.close()
        tv = FakeRenderer(withPause = false, seekModes = listOf("ABS_TIME"))
        val c = connected()
        assertFalse(c.capabilities.pause)
        assertEquals("ABS_TIME", c.seekUnit)
        assertTrue(c.pause().errorOrNull() is CastError.NotSupported)
        assertFalse(tv.actions().contains("Pause"))
        c.load(media())
        c.seek(5000)
        assertEquals("ABS_TIME", tv.calls.last { it.action == "Seek" }.args["Unit"])
        c.close()
    }

    @Test fun aRendererWithoutRelTimeOrAbsTimeCannotSeek() = runBlocking {
        tv.close()
        tv = FakeRenderer(seekModes = listOf("TRACK_NR"))
        val c = connected()
        assertFalse(c.capabilities.seek)
        assertTrue(c.seek(1000).errorOrNull() is CastError.NotSupported)
        c.close()
    }

    // The screen, a few seconds late.

    private class FakeSource : MirrorSource {
        override val bus = FrameBus()
        @Volatile var running = true
        var request: StreamRequest? = null
        override val stats: StateFlow<CaptureStats> = MutableStateFlow(CaptureStats())
        override fun requestKeyFrame() {}
        override fun setBitrate(bitsPerSecond: Int) {}

        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            this.request = request
            bus.setVideoFormat(MuxFixtures.video)
            bus.setAudioFormat(MuxFixtures.audio)
            thread(isDaemon = true) {
                var base = 1_000_000_000L
                while (running) {
                    for (f in MuxFixtures.frames(1.0, startUs = base)) {
                        if (!running) break
                        bus.publish(f)
                        if (f.track == Track.Video) Thread.sleep(5)
                    }
                    base += 1_000_000
                }
            }
            return CastResult.Ok(StreamFormat(MuxFixtures.video, MuxFixtures.audio))
        }
    }

    @Test fun theScreenGoesAsALiveMpegTs() = runBlocking {
        val ctx = Ctx(CastJob.Mirror)
        val c = (connect(CastJob.Mirror, ctx) as CastResult.Ok).value
        val source = FakeSource()
        try {
            assertEquals(CastResult.Done, c.startMirroring(source))
            val req = source.request!!
            assertEquals(1, req.keyFrameIntervalS)
            assertEquals(1080, req.maxHeight)
            assertEquals(com.allcast.capture.AudioCodec.Aac, req.audio)
            val set = tv.calls.first { it.action == "SetAVTransportURI" }
            val didl = didlOf(set)
            assertEquals("Écran du téléphone", didl.descendants().first { it.name == "title" }.text)
            val res = didl.descendants().first { it.name == "res" }
            assertEquals("http-get:*:video/mpeg:DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000", res.attributes["protocolInfo"])
            assertNull(res.attributes["size"])
            assertNull(res.attributes["duration"])
            val get = tv.fetches.first { it.method == "GET" }
            assertEquals("video/mpeg", get.headers["content-type"])
            assertEquals("Streaming", get.headers["transfermode.dlna.org"])
            assertEquals(DlnaFeatures.LIVE, get.headers["contentfeatures.dlna.org"])
            assertEquals("DLNA.ORG_TLAG=*", get.headers["realtimeinfo.dlna.org"])
            // First attempt: no length, no chunks, the body ends when the connection closes.
            assertNull(get.headers["content-length"])
            assertNull(get.headers["transfer-encoding"])
            assertEquals("close", get.headers["connection"])
            await("TS bytes") { tv.fetches.first { it.method == "GET" }.bytes > 188 * 50 }
            val first = tv.fetches.first { it.method == "GET" }.firstBytes
            assertEquals(0x47, first[0].toInt() and 0xFF)
            assertEquals(0x47, first[188].toInt() and 0xFF)
            assertNull(c.mirrorStats.value.latencyMs)
            assertEquals(CastResult.Done, c.setMirrorPaused(true))
            // The watchdog's proof, in the journal: the time from the TV's GET to PLAYING, the byte rates.
            val ok = ctx.journal.single { it.startsWith("Status · Ok · playing: TV's GET → PLAYING ") }
            assertTrue(ok, "proof: read steadily" in ok)
            assertTrue(ok, Regex("stream [0-9.]+ [kM]?B/s over [0-9.]+ s").containsMatchIn(ok))
            // Once per connection: the renderer's whole Sink list and the DLNA fields Allcast sends.
            assertEquals(
                listOf(
                    "Connect · Ok · renderer's Sink (GetProtocolInfo), 5 entries (http-get ×5), in 1 line",
                    "Connect · Ok · Allcast sends, live screen: " +
                        "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000 with transferMode.dlna.org: Streaming, " +
                        "contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000, " +
                        "realTimeInfo.dlna.org: DLNA.ORG_TLAG=*",
                    "Connect · Ok · Allcast sends, files: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000; " +
                        "photos: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000",
                    "Connect · Ok · Sink 1/1: http-get:*:image/jpeg:*,http-get:*:video/mp4:*," +
                        "http-get:*:audio/x-m4a:*,http-get:*:audio/mpeg:*,http-get:*:video/mpeg:*",
                ),
                ctx.journal.take(4),
            )
            assertEquals(4, ctx.journal.count { it.startsWith("Connect · ") })
            // The variant that runs, in the journal: no padding, the catch-up.
            val sent = ctx.journal.first { it.startsWith("Status · ") }
            assertTrue(sent, sent.startsWith("Status · Started · Play sent (close-delimited body)"))
            assertTrue(sent, sent.endsWith("no padding; catch-up: media clock at 0.5× after PLAYING, closed loop on RelTime, if GET → PLAYING ≥ 5.0 s"))
            // No null packet: the TV gets the stream's own bytes only.
            val head = tv.fetches.first { it.method == "GET" }.firstBytes
            for (i in 0 until head.size / 188) assertTrue(((head[i * 188 + 1].toInt() and 0x1F) shl 8 or (head[i * 188 + 2].toInt() and 0xFF)) != 0x1FFF)
            // A TV that plays at once has no long buffer to catch up on.
            await("no catch-up") { ctx.journal.any { it.startsWith("Status · Ended · no catch-up: TV's GET → PLAYING ") && it.endsWith("under 5.0 s (not playbin3's long buffer)") } }

            // The TV's remote stops it: the session ends.
            tv.state = "STOPPED"
            await("closed by the TV") { c.link.value == LinkState.Closed }
            c.stopMirroring()
            assertEquals("Stop", tv.actions().last())
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Status · Ended · live stream: stream ") })
        } finally {
            source.running = false
            c.close()
        }
    }

    @Test fun aTvThatNeverFetchesTheStreamIsLeftForTheNextProtocol() = runBlocking {
        tv.fetchOnPlay = false
        val c = (connect(CastJob.Mirror) as CastResult.Ok).value
        val source = FakeSource()
        try {
            val r = c.startMirroring(source)
            val e = r.errorOrNull()
            assertTrue(r.toString(), e is CastError.NotSupported)
            assertTrue(e!!.detail!!, "the renderer never fetched the stream" in e.detail!!)
            // No GET: another framing would not help. One attempt, the TV stopped after it.
            assertEquals(1, tv.calls.count { it.action == "SetAVTransportURI" })
            assertEquals(1, tv.calls.count { it.action == "Stop" })
        } finally {
            source.running = false
            c.close()
        }
    }

    @Test fun aTvThatReadsButNeverPlaysIsLeftForTheNextProtocol() = runBlocking {
        tv.livePlays = false
        val ctx = Ctx(CastJob.Mirror)
        val c = (connect(CastJob.Mirror, ctx) as CastResult.Ok).value
        val source = FakeSource()
        try {
            val r = c.startMirroring(source)
            val e = r.errorOrNull()
            assertTrue(r.toString(), e is CastError.NotSupported)
            assertTrue(e!!.detail!!, "fetched the stream but never said PLAYING" in e.detail!!)
            assertTrue(e.detail!!, "state TRANSITIONING" in e.detail!!)
            assertTrue(e.detail!!, Regex("; stream [0-9.]+ [kM]?B/s over ").containsMatchIn(e.detail!!))
            // Both framings were tried, each on its own URL, and the TV was stopped after each.
            val uris = tv.calls.filter { it.action == "SetAVTransportURI" }.map { it.args["CurrentURI"] }
            assertEquals(2, uris.toSet().size)
            assertEquals(2, tv.calls.count { it.action == "Stop" })
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Status · Failed · no proof of playback") && it.endsWith("trying a chunked body") })
        } finally {
            source.running = false
            c.close()
        }
    }

    @Test fun aMovingRelTimeIsProofToo() = runBlocking {
        tv.liveAdvances = true
        val ctx = Ctx(CastJob.Mirror)
        val c = (connect(CastJob.Mirror, ctx) as CastResult.Ok).value
        val source = FakeSource()
        try {
            assertEquals(CastResult.Done, c.startMirroring(source))
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Status · Ok · playing:") && "proof: RelTime moving" in it })
        } finally {
            source.running = false
            c.stopMirroring()
            c.close()
        }
    }

    /** Leaving « Connexion en cours » while the watchdog waits: the TV is stopped, the stream unpublished. */
    @Test fun cancellingDuringTheWatchdogStopsTheTv() = runBlocking {
        tv.livePlays = false
        val c = (connect(CastJob.Mirror) as CastResult.Ok).value
        val source = FakeSource()
        try {
            val job = scope.launch { c.startMirroring(source) }
            await("the TV's GET") { tv.fetches.any { it.method == "GET" && it.bytes > 0 } }
            val url = tv.calls.last { it.action == "SetAVTransportURI" }.args.getValue("CurrentURI")
            job.cancelAndJoin()
            assertEquals("Stop", tv.actions().last())
            assertEquals(1, tv.calls.count { it.action == "SetAVTransportURI" })
            await("the stream unpublished") { !tv.liveReading && runCatching { java.net.URL(url).openConnection().apply { connectTimeout = 1000; readTimeout = 1000 }.let { (it as java.net.HttpURLConnection).responseCode } }.getOrNull() == 404 }
        } finally {
            source.running = false
            c.close()
        }
    }

    @Test fun aTvWithoutMpegTsIsRefusedForTheScreen() {
        tv.sink = "http-get:*:video/mp4:*,http-get:*:image/jpeg:*"
        val r = connect(CastJob.Mirror)
        assertTrue(r.errorOrNull() is CastError.MediaNotSupported)
    }

    // The catch-up: the media clock slowed down until the TV's latency is low.

    /** Frames at the capture's own pace, on nanoTime's base as a real capture: a TV's latency can be measured. */
    private class PacedSource : MirrorSource {
        override val bus = FrameBus()
        @Volatile var running = true
        override val stats: StateFlow<CaptureStats> = MutableStateFlow(CaptureStats())
        override fun requestKeyFrame() {}
        override fun setBitrate(bitsPerSecond: Int) {}

        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            bus.setVideoFormat(MuxFixtures.video)
            bus.setAudioFormat(MuxFixtures.audio)
            thread(isDaemon = true) {
                var base = System.nanoTime() / 1000
                while (running) {
                    for (f in MuxFixtures.frames(1.0, startUs = base)) {
                        if (!running) break
                        val wait = f.ptsUs - System.nanoTime() / 1000
                        if (wait > 0) Thread.sleep(wait / 1000, ((wait % 1000) * 1000).toInt())
                        bus.publish(f)
                    }
                    base += 1_000_000
                }
            }
            return CastResult.Ok(StreamFormat(MuxFixtures.video, MuxFixtures.audio))
        }
    }

    private val catchUpTiming = timing.copy(
        liveProbeMs = 6000,
        liveCatchUp = LiveCatchUp(
            rate = 0.5, minPrerollMs = 1000, startAboveMs = 800, targetMs = 600, prerollMarginMs = 300, maxMs = 3000,
            stallMs = 600, agreementMs = 1500, estimateWaitMs = 2000, pollMs = 50,
        ),
    )

    /** A TV that buffers 1.5 s before it plays, then plays at the clock's pace: its latency is drained to the target. */
    @Test fun aLongBufferIsDrainedOnTheRelTime() = runBlocking {
        tv.liveAdvances = true
        tv.livePrerollMs = 1500
        val ctx = Ctx(CastJob.Mirror)
        journalOnFailure = ctx.journal
        val c = (connect(CastJob.Mirror, ctx, catchUpTiming) as CastResult.Ok).value
        val source = PacedSource()
        try {
            assertEquals(CastResult.Done, c.startMirroring(source))
            await("the drain") { ctx.journal.any { it.startsWith("Status · Started · drain started: latency ≈ ") } }
            val started = ctx.journal.first { it.startsWith("Status · Started · drain started") }
            assertTrue(started, Regex("latency ≈ [12]\\.[0-9] s \\(RelTime 0:00:0[0-9]\\.[0-9]{3}, start frame's media time [0-9.]+ s\\), target 0\\.6 s, at most [0-9.]+ s, rate 0\\.5×").containsMatchIn(started))
            await("the drain done", timeoutMs = 10_000) { ctx.journal.any { it.startsWith("Status · Ok · drain done: ") } }
            val done = ctx.journal.first { it.startsWith("Status · Ok · drain done: ") }
            // Gained what was asked, and the TV's latency (measured on its RelTime) went down to about the target.
            val m = Regex("drain done: ([0-9.]+) s drained, latency ≈ ([0-9.]+) s").find(done)
            assertTrue(done, m != null)
            assertTrue(done, m!!.groupValues[1].toDouble() in 0.5..1.5)
            assertTrue(done, m.groupValues[2].toDouble() <= 0.9)
            assertTrue(ctx.journal.toString(), ctx.journal.none { it.startsWith("Status · Failed · drain stopped") })
        } finally {
            source.running = false
            c.stopMirroring()
            c.close()
        }
    }

    /** RelTime stops while the clock runs slow: a rebuffer. The drain stops at once, and for good on this connection. */
    @Test fun aRebufferStopsTheDrainForGood() = runBlocking {
        tv.liveAdvances = true
        tv.livePrerollMs = 1500
        val ctx = Ctx(CastJob.Mirror)
        journalOnFailure = ctx.journal
        val c = (connect(CastJob.Mirror, ctx, catchUpTiming) as CastResult.Ok).value
        val source = PacedSource()
        try {
            assertEquals(CastResult.Done, c.startMirroring(source))
            await("the drain") { ctx.journal.any { it.startsWith("Status · Started · drain started") } }
            tv.liveFrozen = true
            await("the drain stopped") { ctx.journal.any { it.startsWith("Status · Failed · drain stopped: RelTime stalled (rebuffer?) at ") } }
            assertTrue(ctx.journal.none { it.startsWith("Status · Ok · drain done") })
            // The next live stream on this connection is not drained.
            c.stopMirroring()
            tv.liveFrozen = false
            assertEquals(CastResult.Done, c.startMirroring(source))
            await("no catch-up again") { ctx.journal.any { it == "Status · Ended · no catch-up: a drain was stopped by a rebuffer earlier on this connection" } }
        } finally {
            source.running = false
            c.stopMirroring()
            c.close()
        }
    }

    /** The TV leaves PLAYING while Allcast still waits for a latency estimate: the journal says why nothing was drained. */
    @Test fun aStateChangeBeforeTheDrainIsJournaled() = runBlocking {
        tv.livePrerollMs = 1500 // RelTime stays at 0: no estimate before estimateWaitMs, so no drain yet
        val ctx = Ctx(CastJob.Mirror)
        journalOnFailure = ctx.journal
        val t = catchUpTiming.copy(liveCatchUp = catchUpTiming.liveCatchUp!!.copy(estimateWaitMs = 60_000))
        val c = (connect(CastJob.Mirror, ctx, t) as CastResult.Ok).value
        val source = PacedSource()
        try {
            assertEquals(CastResult.Done, c.startMirroring(source))
            tv.state = "PAUSED_PLAYBACK"
            await("no catch-up") { ctx.journal.any { it == "Status · Ended · no catch-up: state PAUSED_PLAYBACK before the drain" } }
            assertTrue(ctx.journal.toString(), ctx.journal.none { it.contains("drain started") })
        } finally {
            source.running = false
            c.stopMirroring()
            c.close()
        }
    }

    @Test fun relTimeInWholeSecondsCountsAtItsEdges() {
        // Frames captured 7 s before they are shown: media time m was captured at 1 000 s + m.
        val captured = { media: Long -> 1_000_000_000L + media }
        val start = 2_000_000L // the start frame's media time
        val est = RelTimeLatency(start, stallMs = 2000, capturedAtUs = captured)
        val shownAt = { rel: Long -> 1_000_000_000L + start + rel * 1000 + 7_000_000 } // when the TV shows RelTime rel
        assertNull(est.poll(shownAt(3000) + 100_000, 3000)) // first poll, whole seconds: no edge yet
        assertNull(est.poll(shownAt(3000) + 600_000, 3000)) // unchanged
        // The edge to 4 s came between the last poll (3.6 s) and this one (4.1 s): placed at 3.85 s, ±0.25 s.
        val l = est.poll(shownAt(4000) + 100_000, 4000)!!
        assertEquals(7000.0, l.toDouble(), 250.0)
        assertTrue(!est.stalled(shownAt(4000) + 1_900_000))
        assertTrue(est.stalled(shownAt(4000) + 2_200_000))
        assertTrue(est.moved)
        // RelTime with milliseconds: every poll counts, exactly.
        val precise = RelTimeLatency(start, 2000, captured)
        assertEquals(7000L, precise.poll(shownAt(3250), 3250))
        assertEquals(7000L, precise.poll(shownAt(3750), 3750))
        // Backwards: flagged.
        assertNull(precise.poll(shownAt(3800), 1000))
        assertTrue(precise.wentBack)
    }
}
