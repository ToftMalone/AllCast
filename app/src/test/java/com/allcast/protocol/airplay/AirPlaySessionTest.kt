package com.allcast.protocol.airplay

import android.content.Context
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.LinkState
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.data.AppSettings
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.cast.CastJournal
import com.allcast.cast.CaptureStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.capture.FrameBus
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpServer
import com.allcast.stream.MuxFixtures
import com.allcast.stream.PlaylistRules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The whole sender path against [FakeReceiver] over real sockets: pairing (code, wrong code, memory, transient and
 * its fallback, cancel), the encrypted session, the play queue and `/play`, status from the event channel, volume,
 * the TV hanging up.
 */
class AirPlaySessionTest {
    private val receivers = ArrayList<FakeReceiver>()
    private val scopes = ArrayList<CoroutineScope>()

    @After fun tearDown() {
        receivers.forEach { it.close() }
        scopes.forEach { it.cancel() }
    }

    private class Ctx(override val scope: CoroutineScope, val pins: MutableList<String?>) : CastContext {
        val asked = CopyOnWriteArrayList<Int>()
        val steps = CopyOnWriteArrayList<ConnectStep>()
        val journal = CopyOnWriteArrayList<String>()
        var server: HttpServer? = null
        override fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) {
            journal += "${step.name} ${outcome.name} $detail"
        }
        override val android: Context get() = throw UnsupportedOperationException()
        override val job = CastJob.Media
        override val settings = AppSettings()
        override val localAddress: String? = null
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? {
            asked += attempt
            return if (pins.isEmpty()) error("no PIN expected (attempt $attempt)") else pins.removeAt(0)
        }
        override suspend fun http(): CastResult<HttpLease> = server?.let { CastResult.Ok(it.lease()) } ?: CastResult.Err(CastError.NoWifi)
    }

    private fun receiver(acc: FakeAccessory = FakeAccessory()) = FakeReceiver(acc).start().also { receivers += it }

    private fun ctx(vararg pins: String?) = Ctx(CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }, pins.toMutableList())

    /** Apple TV 4K (tvOS 14.7) features from pyatv's docs: bits 0, 4, 9, 33, 38, 48… */
    private val appleTv = "0x4A7FDFD5,0x3C155FDE"
    /** An LG webOS TV (pyatv PR #2942): no bit 0, bits 33, 38, 48, 49. */
    private val lg = "0x7F8AD0,0xB8BCF46"

    private fun device(r: FakeReceiver, features: String, flags: String, extra: Map<String, String> = emptyMap()): Pair<Device, Endpoint> {
        val e = Endpoint(
            protocol = Protocol.AirPlay,
            host = "127.0.0.1",
            port = r.port,
            capabilities = setOf(Capability.Video, Capability.Audio, Capability.MirrorDelayed),
            attributes = mapOf(
                "features" to "0x" + java.lang.Long.toHexString(com.allcast.discovery.AirPlayTxt.parseFeatures(features)!!),
                "flags" to flags,
                "deviceId" to UUID.randomUUID().toString(),
                "airplayPort" to r.port.toString(),
            ) + extra,
        )
        return Device("d-" + UUID.randomUUID(), "TV", DeviceKind.Tv, listOf(e)) to e
    }

    private suspend fun connect(d: Pair<Device, Endpoint>, ctx: Ctx): CastResult<CastConnection> =
        AirPlayProtocol(clock = { 1L }).connect(d.first, d.second, ctx)

    private fun media(url: String = "http://127.0.0.1:9/t/media/1.mp4") =
        RemoteMedia(url = url, mimeType = "video/mp4", type = MediaType.Video, title = "clip", durationMs = 120_000)

    private suspend fun <T> eventually(what: String, block: () -> T?): T {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            block()?.let { return it }
            kotlinx.coroutines.delay(20)
        }
        throw AssertionError("timed out waiting for $what")
    }

    @Test fun pinPairingThenPlayQueue() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        val d = device(r, appleTv, "0x244")
        val c = ctx("0000", "1234")
        val conn = (connect(d, c) as CastResult.Ok).value
        // Wrong code first, then the right one; the TV showed a code for each attempt.
        assertEquals(listOf(1, 2), c.asked)
        assertEquals(2, r.acc.pinStarts)
        assertEquals(listOf(ConnectStep.Found, ConnectStep.Secured), c.steps)
        assertTrue(conn.capabilities.volume)
        assertEquals(0.5f, conn.status.value.volume!!, 0.001f)
        for (m in listOf("POST /pair-verify", "RECORD ", "GET_PARAMETER ")) assertTrue(m, r.requests.any { it.startsWith(m) })
        assertEquals(2, r.requests.count { it.startsWith("SETUP ") })

        assertTrue(conn.load(media()) is CastResult.Ok)
        val insert = r.commands.first { it["type"] == "insertPlayQueueItem" }
        @Suppress("UNCHECKED_CAST")
        val item = insert["item"] as Map<String, Any?>
        assertEquals("http://127.0.0.1:9/t/media/1.mp4", item["Content-Location"])
        assertEquals("file", item["mediaType"])
        assertEquals(1.0, r.commands.last { it["type"] == "setRate" }["rate"])
        // The receiver's playbackState events become the status.
        val playing = withTimeout(5000) { conn.status.first { it.state == PlaybackState.Playing && it.durationMs != null } }
        assertEquals(120_000L, playing.durationMs)
        assertTrue(r.eventReplies.all { it == 200 })

        assertTrue(conn.pause() is CastResult.Ok)
        assertEquals(0.0, r.commands.last { it["type"] == "setRate" }["rate"])
        assertTrue(conn.seek(30_000) is CastResult.Ok)
        val seek = r.commands.last { it["type"] == "seek" }
        assertEquals(30_000_000_000L, (seek["time"] as Map<*, *>)["value"])
        assertTrue(conn.setVolume(0.5f) is CastResult.Ok)
        val vol = r.bodies.last { it.first.startsWith("SET_PARAMETER") }.second
        assertEquals("volume: -15.000000\r\n", String(vol))

        // The status poll asks playbackInfo and reads the answer from the event channel.
        eventually("playbackInfo") { r.commands.firstOrNull { it["type"] == "playbackInfo" } }

        // A second file: a fresh session, verified from memory, no code asked.
        assertTrue(conn.load(media("http://127.0.0.1:9/t/media/2.mp4")) is CastResult.Ok)
        assertEquals(listOf(1, 2), c.asked)
        assertEquals(2, r.commands.count { it["type"] == "insertPlayQueueItem" })
        assertTrue(r.requests.any { it.startsWith("TEARDOWN") })

        conn.close()
        eventually("teardown") { r.requests.count { it.startsWith("TEARDOWN") }.takeIf { it >= 2 } }

        // Same app run, another connection: the pairing in memory is verified, no code.
        val c2 = ctx()
        val again = connect(d, c2)
        assertTrue(again is CastResult.Ok)
        assertTrue(c2.asked.isEmpty())
        (again as CastResult.Ok).value.close()
    }

    @Test fun transientWhenNoCodeIsAsked() = runBlocking {
        val r = receiver()
        val c = ctx()
        val conn = (connect(device(r, lg, "0x4"), c) as CastResult.Ok).value
        assertTrue(c.asked.isEmpty())
        assertEquals(0, r.acc.pinStarts)
        assertFalse(r.requests.contains("POST /pair-verify"))
        assertTrue(conn.load(media()) is CastResult.Ok)
        assertTrue(r.commands.any { it["type"] == "insertPlayQueueItem" })
        conn.close()
    }

    @Test fun transientRefusedFallsBackToCode() = runBlocking {
        val r = receiver()
        r.transientStatus = 470
        val c = ctx("1234")
        val result = connect(device(r, lg, "0x4"), c)
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(listOf(1), c.asked)
        assertEquals(1, r.acc.pinStarts)
        (result as CastResult.Ok).value.close()
    }

    @Test fun leavingTheCodeScreenCancels() = runBlocking {
        val r = receiver()
        val result = connect(device(r, appleTv, "0x244"), ctx(null))
        assertEquals(CastError.PairingCancelled, (result as CastResult.Err).error)
    }

    @Test fun tooManyWrongCodes() = runBlocking {
        val r = receiver(FakeAccessory(pin = "9999"))
        val result = connect(device(r, appleTv, "0x244"), ctx("1", "2", "3", "4", "5"))
        assertTrue((result as CastResult.Err).error is CastError.PairingFailed)
    }

    @Test fun homeOnlyIsRefusedWithoutConnecting() = runBlocking {
        val r = receiver()
        val result = connect(device(r, appleTv, "0x244", mapOf("homeOnly" to "true")), ctx())
        assertTrue((result as CastResult.Err).error is CastError.Refused)
        assertTrue(r.requests.isEmpty())
        assertFalse(AirPlayProtocol().supports(device(r, appleTv, "0x244", mapOf("homeOnly" to "true")).second, Capability.Video))
    }

    @Test fun unreachable() = runBlocking {
        val r = receiver()
        val d = device(r, appleTv, "0x244")
        r.close()
        val result = connect(d, ctx())
        val e = (result as CastResult.Err).error
        assertTrue(e.toString(), e is CastError.Unreachable && e.retryable)
    }

    @Test fun tvHangsUp() = runBlocking {
        val r = receiver()
        val conn = (connect(device(r, lg, "0x4"), ctx()) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        r.hangUp()
        val end = withTimeout(8000) { conn.link.first { it !is LinkState.Connected } }
        assertEquals(LinkState.Closed, end)
        conn.close()
    }

    /** A receiver with `/play` and no play queue (bit 0 and 38 only): POST /play, /rate, /playback-info. */
    @Test fun playInsideAnEncryptedSession() = runBlocking {
        val r = receiver()
        val features = "0x" + java.lang.Long.toHexString((1L shl 0) or (1L shl 4) or (1L shl 9)) + ",0x" + java.lang.Long.toHexString(1L shl (38 - 32))
        val c = ctx("1234")
        val conn = (connect(device(r, features, "0x200"), c) as CastResult.Ok).value
        assertEquals(1, r.requests.count { it.startsWith("SETUP ") })
        assertTrue(conn.load(media()) is CastResult.Ok)
        val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<*, *>
        assertEquals("http://127.0.0.1:9/t/media/1.mp4", play["Content-Location"])
        assertTrue(r.requests.contains("POST /rate?value=1.000000"))
        val st = withTimeout(5000) { conn.status.first { it.positionMs == 5000L } }
        assertEquals(PlaybackState.Playing, st.state)
        assertEquals(120_000L, st.durationMs)
        assertTrue(conn.seek(10_000) is CastResult.Ok)
        assertTrue(r.requests.contains("POST /scrub?position=10.000000"))
        conn.close()
    }

    /** A queue receiver that refuses the type-130 stream but has `/play`: the session falls back to `/play`. */
    @Test fun queueRefusedFallsBackToPlay() = runBlocking {
        val r = receiver()
        r.streamSetupStatus = 501
        val conn = (connect(device(r, appleTv, "0x244"), ctx("1234")) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        assertTrue(r.requests.contains("POST /play"))
        conn.close()
    }

    /** bits 0, 4, 9 and 38: `/play` inside an encrypted session, no play queue. */
    private val playOnly = "0x" + java.lang.Long.toHexString((1L shl 0) or (1L shl 4) or (1L shl 9)) + ",0x" + java.lang.Long.toHexString(1L shl (38 - 32))

    /** The `/play` request as pyatv sends it (AirPlayV2.play_url): body, headers, then the properties and the rate. */
    @Test fun playRequestMatchesPyatv() = runBlocking {
        val r = receiver()
        val conn = (connect(device(r, playOnly, "0x200"), ctx("1234")) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        @Suppress("UNCHECKED_CAST")
        val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<String, Any?>
        assertEquals(
            setOf(
                "Content-Location", "Start-Position-Seconds", "uuid", "streamType", "mediaType", "playbackRestrictions",
                "referenceRestrictions", "clientBundleID", "clientProcName", "volume", "rate",
            ),
            play.keys,
        )
        assertEquals("http://127.0.0.1:9/t/media/1.mp4", play["Content-Location"])
        assertEquals(0.0, play["Start-Position-Seconds"])
        assertEquals(1L, (play["streamType"] as Number).toLong())
        assertEquals("file", play["mediaType"])
        assertEquals(1.0, play["rate"])
        assertEquals(3L, (play["referenceRestrictions"] as Number).toLong())
        // Nothing borrowed from an Apple device.
        assertFalse(play.keys.any { it in setOf("model", "osBuildVersion", "SenderMACAddress") })
        val h = r.headers.first { it.first == "POST /play" }.second
        assertEquals(ControlChannel.BPLIST, h["Content-Type"])
        assertEquals("1", h["X-Apple-ProtocolVersion"])
        assertEquals("1", h["X-Apple-Stream-ID"])
        assertTrue(h["X-Apple-Session-ID"]!!.matches(Regex("[0-9A-F-]{36}")))
        // Then, in pyatv's order: the properties, the rate (without it the item starts paused), the end times.
        val after = r.requests.dropWhile { it != "POST /play" }.drop(1).take(5)
        assertEquals(
            listOf(
                "PUT /setProperty?isInterestedInDateRange", "PUT /setProperty?actionAtItemEnd", "POST /rate?value=1.000000",
                "PUT /setProperty?forwardEndTime", "PUT /setProperty?reverseEndTime",
            ),
            after,
        )
        conn.close()
    }

    /** The end of a session stops the receiver's player (POST /stop), then TEARDOWN, then closes every socket. */
    @Test fun teardownSendsStopThenTeardown() = runBlocking {
        val r = receiver()
        val c = ctx("1234")
        val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        conn.close()
        val tail = r.requests.filter { it == "POST /stop" || it.startsWith("TEARDOWN") }
        assertEquals(listOf("POST /stop", "TEARDOWN"), tail.map { it.substringBefore(" rtsp") }.map { it.trim() })
        val stop = r.headers.first { it.first == "POST /stop" }.second
        assertTrue(stop["X-Apple-Session-ID"] != null)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Link Ended teardown: stop 200, TEARDOWN 200") })
        // Nothing played: no /stop, TEARDOWN only.
        val r2 = receiver()
        val conn2 = (connect(device(r2, playOnly, "0x200"), ctx("1234")) as CastResult.Ok).value
        conn2.close()
        assertFalse(r2.requests.contains("POST /stop"))
        assertTrue(r2.requests.any { it.startsWith("TEARDOWN") })
    }

    /** The play queue's item is stopped with the queue's own `stop` before TEARDOWN. */
    @Test fun queueTeardownStopsTheItem() = runBlocking {
        val r = receiver()
        val conn = (connect(device(r, lg, "0x4"), ctx()) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        conn.close()
        assertTrue(r.commands.any { it["type"] == "stop" })
        assertTrue(r.requests.indexOfFirst { it.startsWith("TEARDOWN") } > r.requests.lastIndexOf("POST /command"))
    }

    /** A receiver that never answers TEARDOWN: the session is closed on time anyway, and the journal says so. */
    @Test fun teardownIsBoundedWhenTheReceiverHangs() = runBlocking {
        val r = receiver()
        r.silentTeardown = true
        val c = ctx("1234")
        val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        val t0 = System.nanoTime()
        conn.close()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("closed in $ms ms", ms < AirPlaySession.TEARDOWN_STEP_MS * 2 + 1000)
        assertTrue(c.journal.toString(), c.journal.any { it.contains("teardown: stop 200, TEARDOWN timeout") })
    }

    /**
     * A pair-verify reset right after a previous session (the TV still busy closing it) is tried once more, on a new
     * connection after a short pause, with the keys of this app run: no code asked again.
     */
    @Test fun pairVerifyResetIsRetriedOnce() = runBlocking {
        val r = receiver()
        val d = device(r, appleTv, "0x244")
        (connect(d, ctx("1234")) as CastResult.Ok).value.close()
        r.resetVerifies = 1
        val c = ctx()
        val before = r.requests.count { it == "POST /pair-verify" }
        val again = connect(d, c)
        assertTrue(again.toString(), again is CastResult.Ok)
        assertTrue(c.asked.isEmpty())
        // The reset M1, then M1 and M3 of the retry.
        assertEquals(3, r.requests.count { it == "POST /pair-verify" } - before)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Failed pair-verify:") && it.contains("again in") })
        (again as CastResult.Ok).value.close()

        // Twice in a row: the second failure is final, and the pairing is kept (it was the link, not the keys).
        r.resetVerifies = 2
        val third = connect(d, ctx())
        val e = (third as CastResult.Err).error
        assertTrue(e.toString(), e is CastError.LinkLost || e is CastError.Timeout)
        assertTrue(PairingMemory[d.second.attributes["deviceId"]!!] != null)
    }

    /** A new session with a receiver waits for the previous one's teardown (capped). */
    @Test fun newSessionWaitsForTeardown() = runBlocking {
        val done = Teardowns.begin("tv-x")
        val waited = launch(Dispatchers.IO) {
            val t0 = System.nanoTime()
            assertTrue(Teardowns.await("tv-x", 5000))
            assertTrue((System.nanoTime() - t0) / 1_000_000 >= 150)
        }
        kotlinx.coroutines.delay(200)
        Teardowns.end("tv-x", done)
        withTimeout(2000) { waited.join() }
        assertFalse(Teardowns.await("tv-x", 5000))
    }

    /** The phone's screen, faked: 30 s of encoded frames published faster than real time once the stream subscribed. */
    private class FakeSource : MirrorSource {
        override val bus = FrameBus()
        var request: StreamRequest? = null
        override val stats = MutableStateFlow(CaptureStats())
        override fun requestKeyFrame() {}
        override fun setBitrate(bitsPerSecond: Int) {}
        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            this.request = request
            bus.setVideoFormat(MuxFixtures.video)
            bus.setAudioFormat(MuxFixtures.audio)
            kotlin.concurrent.thread(isDaemon = true, name = "fake-capture") {
                while (bus.subscriberCount == 0) Thread.sleep(10)
                MuxFixtures.frames(30.0, gop = 120).forEach { bus.publish(it); Thread.sleep(0, 500_000) }
            }
            return CastResult.Ok(StreamFormat(MuxFixtures.video, MuxFixtures.audio))
        }
    }

    /**
     * The delayed screen on a `/play` TV that is not an Apple TV: 4-second segments, the URL sent only once the
     * playlist has a legal live start point (what the TV then fetches follows RFC 8216), the TV's requests and its
     * `/playback-info` reports in the journal, Ok only once the TV reports it plays, then `/stop` and TEARDOWN.
     */
    @Test fun delayedScreenOnAPlayTv() = runBlocking {
        val r = receiver()
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = conn.playProofMs
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok session PlayEncrypted · features 0x") })
            val source = FakeSource()
            val mirroring = async { conn.startMirroring(source) }
            val playlist = eventually("the TV's fetch") { r.fetched.firstOrNull() }
            assertEquals(emptyList<String>(), PlaylistRules.liveStartViolations(playlist))
            assertTrue(playlist, playlist.contains("#EXT-X-TARGETDURATION:4\n"))
            eventually("journal") { c.journal.firstOrNull { it.startsWith("Serve Ok GET index.m3u8 from 127.0.0.1") } }
            eventually("status") { c.journal.firstOrNull { it.startsWith("Status Started playback-info: ready=false empty=true") } }
            // Still on « Connexion en cours » while the TV only buffers.
            assertFalse(mirroring.isCompleted)
            // Ready with a rate is not enough: only the position moving is.
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
            kotlinx.coroutines.delay(2500)
            assertFalse(mirroring.isCompleted)
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 11.5)
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            assertTrue(c.journal.toString(), c.journal.any { it == "Status Ok receiver plays: position 10.0 -> 11.5 s" })
            assertEquals(AirPlayConnection.SEGMENT_S, source.request!!.keyFrameIntervalS)
            @Suppress("UNCHECKED_CAST")
            val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<String, Any?>
            assertEquals("streaming", play["mediaType"])
            val started = c.journal.first { it.startsWith("StartMirroring Started HLS 127.0.0.1:") }
            assertTrue(started, started.contains("PlayEncrypted · target 4 s") && started.contains("audio yes"))
            assertFalse(started, started.contains("airplay/"))
            assertFalse(r.requests.contains("POST /stop"))
            conn.stopMirroring()
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
            assertEquals(1, r.requests.count { it == "POST /stop" })
            assertTrue(r.requests.any { it.startsWith("TEARDOWN") })
        }
    }

    /**
     * A TV that accepts the delayed screen and spins (the Philips 55OLED760): past the deadline the item is stopped on
     * the TV and the answer is NotSupported, which the core takes to the next protocol on the same capture.
     */
    @Test fun delayedScreenNeverPlayedFallsBack() = runBlocking {
        val r = receiver()
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.playProofMs = 2500
            val t0 = System.nanoTime()
            val result = conn.startMirroring(FakeSource())
            val error = (result as CastResult.Err).error
            assertTrue(error.toString(), error is CastError.NotSupported)
            // Short: the core journals it again; the evidence is in the connection's own line.
            assertEquals("AirPlay receiver accepted the stream but never played it: no sign of life in 2.5 s", error.detail)
            val playAt = r.requests.indexOf("POST /play")
            val stopAt = r.requests.indexOf("POST /stop")
            assertTrue(r.requests.toString(), playAt >= 0 && stopAt > playAt)
            assertTrue((System.nanoTime() - t0) / 1_000_000 >= 2500)
            val failed = c.journal.single { it.startsWith("StartMirroring Failed receiver accepted the stream but never played it") }
            assertTrue(failed, failed.contains("(no sign of life in 2.5 s): playback-info ready=false") && failed.contains("fetched playlist x1, segments x0"))
            assertTrue(failed, failed.contains("life: none") && failed.endsWith("stop: 200") && !failed.contains("airplay/"))
            // What the core does next: stopMirroring() then close(); the item is not stopped twice.
            conn.stopMirroring()
            conn.close()
            assertEquals(1, r.requests.count { it == "POST /stop" })
        }
    }

    /** A TV that gives no sign of life is given up on at the stall deadline, not the full one. */
    @Test fun noSignOfLifeGivesUpEarly() = runBlocking {
        val r = receiver()
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 1500
            conn.playProofMs = 30_000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: no sign of life in 1.5 s"), error)
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 20_000)
            conn.close()
        }
    }

    /** A TV that looks alive (ready, rate 1, buffer fine) but whose position never moves: the full deadline, then fallback. */
    @Test fun aliveButStillFallsBackAtTheDeadline() = runBlocking {
        val r = receiver()
        r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 5.0)
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 2500
            conn.playProofMs = 4000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: no moving position in 4 s"), error)
            assertTrue((System.nanoTime() - t0) / 1_000_000 >= 4000)
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed") && it.contains("life: playback-info readyToPlay, rate 1.0") })
            conn.close()
        }
    }

    /** A receiver error ends the wait at once, as a stream error (the stream notice if no protocol is left). */
    @Test fun receiverErrorWhileWaiting() = runBlocking {
        val r = receiver()
        r.playbackInfo = mapOf("error" to mapOf("code" to -12938L, "domain" to "CoreMediaErrorDomain"))
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(
                CastError.MediaNotSupported("AirPlay receiver accepted the stream but never played it: reported playback-info error -12938 CoreMediaErrorDomain"),
                error,
            )
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
        }
    }

    /** Leaving « Connexion en cours » while the TV has not played yet: the item is stopped and the stream closed. */
    @Test fun cancelWhileWaitingForPlayback() = runBlocking {
        val r = receiver()
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
            val mirroring = launch(Dispatchers.IO) { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("a report") { c.journal.firstOrNull { it.startsWith("Status Started playback-info:") } }
            withTimeout(3000) { mirroring.cancelAndJoin() }
            assertTrue(r.requests.toString(), r.requests.contains("POST /stop"))
            assertTrue(c.journal.toString(), c.journal.any { it == "StartMirroring Cancelled cancelled while waiting for playback; stop: 200" })
            conn.close()
            assertEquals(1, r.requests.count { it == "POST /stop" })
        }
    }

    /** stopMirroring() during the wait ends it at once (no deadline to sit out). */
    @Test fun stopWhileWaitingForPlayback() = runBlocking {
        val r = receiver()
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
            val mirroring = async(Dispatchers.IO) { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            conn.stopMirroring()
            val result = withTimeout(3000) { mirroring.await() }
            assertEquals(CastResult.Err(CastError.Failed("stopped before playback")), result)
            assertEquals(1, r.requests.count { it == "POST /stop" })
            conn.close()
        }
    }

    /** The Philips 55OLED760's features (journal of 2026-12): play queue (33, 49), HAP pairing, HLS, no `/play` bit. */
    private val philips = "0x7F8AD0,0x18BCF46"
    /** The same with bit 0 (`/play`) too: a queue receiver that `/play` can stand in for. */
    private val queueAndPlay = "0x7F8AD1,0x18BCF46"

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    /**
     * The Philips 55OLED760: the play queue's item is answered with `unhandledURLRequest` and the playlist is never
     * fetched. The same stream goes by `/play` in the same session, and the usual proof judges it.
     */
    @Test fun queueUnhandledUrlGoesOnByPlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok session Queue") })
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
            kotlinx.coroutines.delay(1500)
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 11.5)
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            // The queue's item was removed before /play, and /play carries the same playlist.
            val insert = r.commands.first { it["type"] == "insertPlayQueueItem" }
            assertTrue(r.commands.toString(), r.commands.any { it["type"] == "stop" })
            @Suppress("UNCHECKED_CAST")
            val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<String, Any?>
            assertEquals((insert["item"] as Map<*, *>)["Content-Location"], play["Content-Location"])
            assertEquals("streaming", play["mediaType"])
            val switched = c.journal.single { it.contains("-> /play") }
            assertTrue(switched, switched.startsWith("StartMirroring Started queue unhandledURL (asked for http:…/index.m3u8 (Allcast's)) -> /play; queue stop: 200"))
            assertFalse(switched, switched.contains("airplay/"))
            assertTrue(c.journal.toString(), c.journal.any { it == "Status Ok receiver plays: position 10.0 -> 11.5 s" })
            // Stopping now takes the /play path.
            conn.stopMirroring()
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
        }
    }

    /** The queue says unhandledURL and so does /play: NotSupported at once, no stall deadline sat out. */
    @Test fun unhandledUrlTwiceFailsFast() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.unhandledOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(
                CastError.NotSupported("AirPlay receiver accepted the stream but never played it: asked Allcast to fetch http:…/index.m3u8 (Allcast's) (unhandledURLRequest)"),
                error,
            )
            assertTrue(ms(t0).toString(), ms(t0) < 10_000)
            assertTrue(r.requests.contains("POST /play") && r.requests.contains("POST /stop"))
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started queue unhandledURL") && it.contains("-> /play") })
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed") && it.contains("fetched playlist x0") })
            conn.close()
        }
    }

    /** The queue says unhandledURL, /play is accepted but the playlist is never fetched: NotSupported at the fetch deadline. */
    @Test fun unhandledUrlThenPlayNeverFetched() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1500
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: playlist not fetched in 1.5 s"), error)
            assertTrue(ms(t0).toString(), ms(t0) < 10_000)
            assertEquals(1, r.requests.count { it == "POST /play" })
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
        }
    }

    /**
     * A queue receiver that also has `/play` (bit 0) and never fetches the playlist (no unhandledURL either) is tried
     * by /play after the fetch deadline; that alone does not send the connection's later items to /play.
     */
    @Test fun queueNeverFetchedGoesOnByPlay() = runBlocking {
        val r = receiver()
        r.fetchOnPlay = true
        r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
        withServer { c ->
            val conn = (connect(device(r, queueAndPlay, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1000
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            kotlinx.coroutines.delay(1200)
            r.playbackInfo = r.playbackInfo + ("position" to 12.0)
            assertTrue(withTimeout(5000) { mirroring.await() } is CastResult.Ok)
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started queue playlist not fetched in 1 s -> /play") })
            conn.stopMirroring()
            // The queue never said unhandledURL: the next file goes to the queue again.
            assertTrue(conn.load(media()) is CastResult.Ok)
            assertEquals(2, r.commands.count { it["type"] == "insertPlayQueueItem" })
            assertEquals(1, r.requests.count { it == "POST /play" })
            conn.close()
        }
    }

    /**
     * A queue-only receiver (no `/play`, as tvOS 18) whose first playlist fetch comes after the fetch deadline still
     * plays in the queue: it keeps the usual waits, and no /play is sent.
     */
    @Test fun queueOnlySlowFetchStillPlays() = runBlocking {
        val r = receiver()
        r.queuePosition = null
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1000
            val t0 = System.nanoTime()
            val mirroring = async { conn.startMirroring(FakeSource()) }
            val insert = eventually("the queue item") { r.commands.firstOrNull { it["type"] == "insertPlayQueueItem" } }
            kotlinx.coroutines.delay(1500)
            assertFalse(mirroring.isCompleted)
            val url = (insert["item"] as Map<*, *>)["Content-Location"].toString()
            val playlist = kotlinx.coroutines.withContext(Dispatchers.IO) { String(java.net.URL(url).readBytes()) }
            assertTrue(playlist, playlist.startsWith("#EXTM3U"))
            r.queuePosition = 10.0
            kotlinx.coroutines.delay(1500)
            r.queuePosition = 11.5
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            assertTrue(ms(t0).toString(), ms(t0) > 1500)
            assertFalse(r.requests.toString(), r.requests.contains("POST /play"))
            assertFalse(c.journal.toString(), c.journal.any { it.contains("-> /play") })
            conn.close()
        }
    }

    /**
     * The receiver sends the queue's unhandledURLRequest again (same request ID), during the switch and after /play
     * is answered: repeats do not judge /play, which then plays.
     */
    @Test fun queueUnhandledUrlRepeatsDoNotJudgePlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.unhandledSends = 2
        r.unhandledLateOnPlay = true
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
            kotlinx.coroutines.delay(1500)
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 11.5)
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            assertEquals(1, r.requests.count { it == "POST /play" })
            // The second send and the late one after /play: a repeat, or sent before /play was answered.
            eventually("the repeats") { c.journal.filter { it.contains("index.m3u8 (Allcast's) ignored: ") }.takeIf { it.size >= 2 } }
            conn.close()
        }
    }

    /** The queue's request as a bare `{type: unhandledURL}`: /play all the same, and the journal names its keys. */
    @Test fun queueBareUnhandledUrlGoesOnByPlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.unhandledBare = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1000
            val error = (withTimeout(10_000) { conn.startMirroring(FakeSource()) } as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: playlist not fetched in 1 s"), error)
            assertTrue(r.requests.contains("POST /play"))
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started queue unhandledURL (asked for no URL (keys: type)) -> /play") })
            conn.close()
        }
    }

    /** An unhandledURLRequest for a URL that is not the file being played sends nothing by /play. */
    @Test fun unhandledUrlForAnotherUrlIsIgnored() = runBlocking {
        val r = receiver()
        val c = ctx("1234")
        val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        r.sendEvent(r.unhandledUrlRequest("http://127.0.0.1:9/t/media/other.mp4", id = 7))
        eventually("journal") { c.journal.firstOrNull { it == "Status Ok unhandledURL for http:…/other.mp4 (Allcast's) ignored: nothing of Allcast's waits for it" } }
        assertFalse(r.requests.contains("POST /play"))
        conn.close()
    }

    /** The queue says unhandledURL and the TV has no /play: NotSupported at once. */
    @Test fun unhandledUrlAndNoPlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.playStatus = 404
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertTrue(error.toString(), error is CastError.NotSupported && error.detail!!.contains("neither in the play queue (unhandledURL"))
            assertTrue(ms(t0).toString(), ms(t0) < 10_000)
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed /play after the queue's unhandledURL") && it.contains("404") })
            conn.close()
        }
    }

    /** A file the play queue answers with unhandledURL goes by /play; the next file goes by /play straight away. */
    @Test fun mediaQueueUnhandledUrlGoesOnByPlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        val c = ctx("1234")
        val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
        @Suppress("UNCHECKED_CAST")
        val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<String, Any?>
        assertEquals("http://127.0.0.1:9/t/media/1.mp4", play["Content-Location"])
        assertEquals("file", play["mediaType"])
        assertTrue(r.commands.toString(), r.commands.any { it["type"] == "stop" })
        eventually("journal") { c.journal.firstOrNull { it == "Load Started queue unhandledURL -> /play (asked for http:…/1.mp4 (Allcast's); queue stop: 200)" } }
        eventually("journal") { c.journal.firstOrNull { it == "Load Ok /play accepted after the queue's unhandledURL" } }
        // /playback-info now: the receiver's position.
        val st = withTimeout(5000) { conn.status.first { it.positionMs == 5000L } }
        assertEquals(PlaybackState.Playing, st.state)
        assertTrue(conn.pause() is CastResult.Ok)
        assertTrue(r.requests.contains("POST /rate?value=0.000000"))
        // The second file: a fresh session, /play at once.
        assertTrue(conn.load(media("http://127.0.0.1:9/t/media/2.mp4")) is CastResult.Ok)
        assertEquals(1, r.commands.count { it["type"] == "insertPlayQueueItem" })
        assertEquals(2, r.requests.count { it == "POST /play" })
        conn.close()
    }

    /** What a TV that accepted the stream and spins says. */
    private val spinning = mapOf(
        "readyToPlay" to false, "playbackBufferEmpty" to true, "playbackLikelyToKeepUp" to false,
        "loadedTimeRanges" to emptyList<Any>(),
    )

    private suspend fun withServer(block: suspend (Ctx) -> Unit) {
        val server = HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        try {
            val c = ctx("1234")
            c.server = server
            block(c)
        } finally {
            server.close()
        }
    }

    @Test fun photosOnlyWithThePhotoBit() = runBlocking {
        val r = receiver()
        val conn = (connect(device(r, lg, "0x4"), ctx()) as CastResult.Ok).value
        assertFalse(MediaType.Photo in conn.capabilities.media)
        val res = conn.load(RemoteMedia("http://127.0.0.1:9/p.jpg", "image/jpeg", MediaType.Photo, "p"))
        assertTrue((res as CastResult.Err).error is CastError.NotSupported)
        conn.close()
    }
}
