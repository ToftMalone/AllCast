package com.allcast.protocol.browser

import com.allcast.cast.Canvas
import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastResult
import com.allcast.cast.LinkState
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.HttpServer
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The browser protocol over a real loopback server and WebSocket: page, viewers, live stream, media, link. */
class BrowserProtocolTest {
    private lateinit var server: HttpServer
    private val device = Device(
        "browser", "Navigateur", DeviceKind.Computer,
        listOf(Endpoint(Protocol.Browser, "127.0.0.1", capabilities = setOf(Capability.Mirror))),
    )
    private val endpoint get() = device.endpoints.first()
    private val clients = ArrayList<WsClient>()

    @Before fun start() {
        server = HttpServer(InetAddress.getLoopbackAddress())
        assertTrue(server.start())
    }

    @After fun stop() {
        clients.forEach { it.close() }
        server.close()
    }

    private fun connect(p: BrowserProtocol, job: CastJob = CastJob.Mirror): BrowserConnection = runBlocking {
        val r = p.connect(device, endpoint, FakeContext(server, job))
        (r as CastResult.Ok).value as BrowserConnection
    }

    private fun viewer(c: BrowserConnection, mse: Boolean = true): WsClient {
        val ws = WsClient(server.port, "/${c.lease.token}/ws", origin = "http://127.0.0.1:${server.port}")
        clients += ws
        assertEquals(101, ws.status)
        ws.awaitText("hello")
        ws.sendText("""{"t":"hello","mse":$mse}""")
        return ws
    }

    private fun get(path: String): HttpURLConnection =
        (URL("http://127.0.0.1:${server.port}$path").openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false }

    @Test fun declaresWhatItDoes() {
        val p = protocol()
        assertEquals(Protocol.Browser, p.protocol)
        assertEquals(setOf(CastJob.Mirror, CastJob.Media), p.jobs)
        assertTrue(p.supports(endpoint, Capability.Mirror))
        assertTrue(p.supports(endpoint, Capability.Photo))
        assertTrue(p.supports(endpoint, Capability.Video))
        assertTrue(!p.supports(endpoint, Capability.MirrorDelayed))
        assertTrue(!p.supports(endpoint.copy(protocol = Protocol.Dlna), Capability.Mirror))
    }

    @Test fun servesThePageAtTheTypedAddress() {
        val c = connect(protocol())
        assertEquals("127.0.0.1:${server.port}", c.viewerAddress)
        assertEquals(LinkState.Waiting, c.link.value)
        val root = get("/")
        assertEquals(302, root.responseCode)
        assertEquals("/${c.lease.token}/", root.getHeaderField("Location"))
        val page = get("/${c.lease.token}/")
        assertEquals(200, page.responseCode)
        assertTrue(page.contentType.startsWith("text/html"))
        val csp = page.getHeaderField("Content-Security-Policy")
        assertTrue(csp, "default-src 'self'" in csp && "connect-src 'self' ws://127.0.0.1:${server.port}" in csp)
        assertEquals("no-store", page.getHeaderField("Cache-Control"))
        val html = page.inputStream.readBytes().toString(Charsets.UTF_8)
        assertTrue("En attente de l’écran…" in html)
        // Self-contained: no address beyond the phone.
        assertTrue(!Regex("""(src|href)\s*=\s*["']?(https?:)?//""").containsMatchIn(html))
        runBlocking { c.close() }
        assertEquals(403, get("/").responseCode)
    }

    @Test fun refusesASocketFromAnotherOrigin() {
        val c = connect(protocol())
        val ws = WsClient(server.port, "/${c.lease.token}/ws", origin = "http://evil.example")
        clients += ws
        assertEquals(403, ws.status)
        val wrongToken = WsClient(server.port, "/0123/ws")
        clients += wrongToken
        assertEquals(403, wrongToken.status)
        runBlocking { c.close() }
    }

    @Test fun liveScreenToAViewer() = runBlocking {
        val c = connect(protocol())
        val ws = viewer(c)
        eventually(what = "Connected") { c.link.value == LinkState.Connected }
        // Connected but nothing to show yet.
        ws.awaitText("wait")
        val src = FakeSource()
        assertEquals(CastResult.Done, c.startMirroring(src))
        assertEquals(Canvas.Native, src.request!!.canvas)
        ws.awaitText("paused")
        eventually(what = "subscriber") { src.bus.subscriberCount == 1 }
        assertTrue("a key frame is asked for when a viewer joins", src.keyRequests > 0)
        val t0 = System.nanoTime() / 1000
        src.bus.publish(TestH264.frame(false, t0)) // before any key frame: dropped
        src.bus.publish(TestH264.frame(true, t0 + 33_333))
        val live = ws.awaitText("live")
        assertEquals("video/mp4; codecs=\"avc1.64001E,mp4a.40.2\"", live["mime"])
        val init = ws.awaitBinary()
        assertEquals("ftyp", String(init, 4, 4))
        src.bus.publish(TestH264.audioFrame(t0 + 40_000))
        src.bus.publish(TestH264.frame(false, t0 + 66_666))
        assertEquals("moof", String(ws.awaitBinary(), 4, 4))
        assertEquals("moof", String(ws.awaitBinary(), 4, 4))

        // The viewer answers pings with what it shows: the phone measures the latency.
        val ping = ws.awaitText("ping", 3000)
        val id = (ping["id"] as Double).toInt()
        ws.sendText("""{"t":"pong","id":$id,"seq":1,"pos":0.0,"buf":0.03,"playing":true}""")
        eventually(3000, "latency") { c.mirrorStats.value.latencyMs != null }
        val latency = c.mirrorStats.value.latencyMs!!
        assertTrue("latency $latency", latency in 0..5000)

        c.setMirrorPaused(true)
        assertEquals(true, ws.awaitText("paused")["on"])

        // The viewer leaves: back to waiting.
        ws.sendClose()
        eventually(what = "Waiting") { c.link.value == LinkState.Waiting }
        eventually(what = "unsubscribed") { src.bus.subscriberCount == 0 }

        c.stopMirroring()
        c.close()
    }

    @Test fun aViewerWithoutMseDoesNotCountForTheLiveScreen() = runBlocking {
        val c = connect(protocol())
        val ws = viewer(c, mse = false)
        ws.awaitText("wait")
        Thread.sleep(100)
        assertEquals(LinkState.Waiting, c.link.value)
        val src = FakeSource()
        c.startMirroring(src)
        ws.awaitText("wait")
        assertEquals(0, src.bus.subscriberCount)
        c.close()
    }

    @Test fun mediaIsPlayedAndDrivenFromThePhone() = runBlocking {
        val p = protocol()
        val c = connect(p, CastJob.Media)
        val ws = viewer(c, mse = false)
        val media = RemoteMedia("http://127.0.0.1:${server.port}/x/media/1.mp4", "video/mp4", MediaType.Video, "Plage", durationMs = 60_000)
        assertEquals(CastResult.Done, c.load(media))
        assertEquals(PlaybackState.Buffering, c.status.value.state)
        val m = ws.awaitText("media")
        assertEquals(media.url, m["url"])
        assertEquals(true, m["play"])
        // A photo or a file counts even without MSE.
        eventually(what = "Connected") { c.link.value == LinkState.Connected }

        ws.sendText("""{"t":"status","url":"${media.url}","state":"playing","pos":2000,"dur":60000,"vol":1,"muted":false}""")
        eventually(what = "Playing") { c.status.value.state == PlaybackState.Playing }
        assertEquals(2000L, c.status.value.positionMs)
        assertEquals(60_000L, c.status.value.durationMs)
        assertEquals(media.url, c.status.value.url)
        assertTrue(c.status.value.at > 0)
        // A status for another file is not ours.
        ws.sendText("""{"t":"status","url":"http://elsewhere","state":"paused","pos":1}""")

        c.pause()
        assertEquals("pause", ws.awaitText("cmd")["op"])
        c.seek(30_000)
        assertEquals(30_000.0, ws.awaitText("cmd")["ms"])
        c.setVolume(0.4f)
        assertEquals(0.4, ws.awaitText("cmd")["level"] as Double, 0.001)
        c.play()
        assertEquals("play", ws.awaitText("cmd")["op"])
        assertEquals(PlaybackState.Playing, c.status.value.state)

        // A second page joining later gets the media where it is.
        val late = viewer(c, mse = false)
        val m2 = late.awaitText("media")
        assertEquals(30_000.0, m2["start"])
        assertEquals(0.4, m2["vol"] as Double, 0.001)

        ws.sendText("""{"t":"status","url":"${media.url}","state":"idle","err":"unsupported"}""")
        eventually(what = "error") { c.status.value.error != null }
        assertTrue(c.status.value.error is CastError.MediaNotSupported)

        c.stop()
        ws.awaitText("stop")
        ws.awaitText("wait")
        assertEquals(PlaybackState.Idle, c.status.value.state)
        assertTrue(c.play() is CastResult.Err)
        c.close()
    }

    @Test fun mirrorAndMediaShareTheViewers() = runBlocking {
        val p = protocol()
        val mirror = connect(p)
        val ws = viewer(mirror)
        val src = FakeSource()
        mirror.startMirroring(src)
        eventually(what = "subscriber") { src.bus.subscriberCount == 1 }

        // A photo during the mirroring: same page, the live stream stops for it.
        val media = connect(p, CastJob.Media)
        assertEquals(LinkState.Connected, media.link.value)
        val photo = RemoteMedia("http://127.0.0.1:${server.port}/x/media/2.jpg", "image/jpeg", MediaType.Photo, "Photo")
        media.load(photo)
        assertEquals("photo", ws.awaitText("media")["kind"])
        eventually(what = "live stopped") { src.bus.subscriberCount == 0 }
        // The newest connection holds the typed address.
        assertEquals("/${media.lease.token}/", get("/").getHeaderField("Location"))

        // The media connection closes: back to the screen, and the address to the mirroring's lease.
        media.close()
        ws.awaitText("stop")
        ws.awaitText("paused")
        eventually(what = "live again") { src.bus.subscriberCount == 1 }
        assertEquals("/${mirror.lease.token}/", get("/").getHeaderField("Location"))

        // The last connection closes: the page is told, and its socket closes (it will look for a new session).
        mirror.close()
        ws.awaitText("end")
        var closed: WsClient.Msg? = null
        eventually(what = "close frame") { ws.read(200).also { if (it is WsClient.Msg.Close) closed = it } is WsClient.Msg.Close }
        assertEquals(1001, (closed as WsClient.Msg.Close).code)
        assertEquals(LinkState.Closed, mirror.link.value)

        // A new session makes a new hub.
        val next = connect(p)
        assertEquals(LinkState.Waiting, next.link.value)
        assertNotNull(next.viewerAddress)
        next.close()
    }

    @Test fun aClosedConnectionRefusesCommands() = runBlocking {
        val c: CastConnection = connect(protocol())
        c.close()
        c.close() // idempotent
        assertTrue(c.startMirroring(FakeSource()) is CastResult.Err)
        assertTrue(c.load(RemoteMedia("u", "image/jpeg", MediaType.Photo, "p")) is CastResult.Err)
    }
}
