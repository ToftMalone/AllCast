package com.allcast.cast

import android.content.Context
import android.graphics.Bitmap
import com.allcast.R
import com.allcast.capture.FrameBus
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import com.allcast.stream.HttpLease
import com.allcast.stream.MuxFixtures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The casting core with a fake protocol and a fake Android side: the session's state machine, PIN, retries, media. */
@OptIn(ExperimentalCoroutinesApi::class)
class CastControllerTest {
    private val tv = Device(
        "tv", "TV du salon", DeviceKind.Tv,
        listOf(Endpoint(Protocol.GoogleCast, "192.168.1.20", 8009, setOf(Capability.Mirror, Capability.Video, Capability.Audio, Capability.Photo))),
    )
    private val song = MediaItem(7, MediaType.Audio, "Chanson", "Artiste", durationMs = 180_000, uri = "content://media/7")

    private class FakeCapture : CaptureHandle {
        override val bus = FrameBus()
        override val preview = MutableStateFlow<Bitmap?>(null)
        override val protectedContent = MutableStateFlow(false)
        override val ended = MutableStateFlow<CastError?>(null)
        override val stats = MutableStateFlow(CaptureStats())
        var pausedNow = false
        var sound: Boolean? = null
        var opened = 0
        var closed = false
        /** What ScreenCapture.close() does: the capture is over, a later open() fails. */
        fun close() {
            closed = true
            if (ended.value == null) ended.value = CastError.CaptureFailed("closed")
        }
        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            opened++
            ended.value?.let { return CastResult.Err(it) }
            return CastResult.Ok(StreamFormat(MuxFixtures.video, MuxFixtures.audio))
        }
        override fun requestKeyFrame() = Unit
        override fun setBitrate(bitsPerSecond: Int) = Unit
        override fun setPaused(paused: Boolean) { pausedNow = paused }
        override fun setSoundOnTv(on: Boolean) { sound = on }
        override fun setQuality(quality: Quality) = Unit
    }

    private class FakeHost(val clock: () -> Long) : CastHost {
        override val android: Context get() = error("no Android here")
        override fun now() = clock()
        var settings = AppSettings(soundOnTv = false)
        override suspend fun settings() = settings
        override val localAddress = "192.168.1.10"
        override suspend fun lease(peer: String?): CastResult<HttpLease> = CastResult.Err(CastError.NoWifi)
        var audio = true
        override fun hasAudioPermission() = audio
        var prepared = 0
        var stopped = 0
        val stoppedCaptures = ArrayList<CaptureHandle?>()
        val captures = ArrayList<FakeCapture>()
        var capture: FakeCapture? = null
        override fun prepareCapture() { prepared++ }
        override suspend fun startCapture(grant: ProjectionGrant, source: ScreenSource, soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> =
            CastResult.Ok(FakeCapture().also { capture = it; captures += it; it.sound = soundOnTv })
        override fun stopCapture(capture: CaptureHandle?) { stopped++; stoppedCaptures += capture; (capture as? FakeCapture)?.close() }
        var served = 0
        override suspend fun serveMedia(lease: HttpLease, item: MediaItem): CastResult<RemoteMedia> {
            served++
            return CastResult.Ok(RemoteMedia("http://192.168.1.10:8080/t/media/${item.id}.mp3", "audio/mpeg", item.type, item.title))
        }
        var mediaOn = false
        override fun setMediaActive(active: Boolean) { mediaOn = active }
    }

    private class FakeConnection(
        caps: ConnectionCapabilities = ConnectionCapabilities(media = MediaType.entries.toSet(), mirror = true),
        override val protocol: Protocol = Protocol.GoogleCast,
        /** What load() and startMirroring() answer. */
        var loadResult: CastResult<Unit> = CastResult.Done,
        val mirrorResult: CastResult<Unit> = CastResult.Done,
        /** close() waits for it (a TV slow to answer the teardown). */
        val closeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        /** Runs once the source is open, before startMirroring answers. */
        val onMirror: (MirrorSource) -> Unit = {},
    ) : CastConnection {
        override val capabilities = caps
        override val link = MutableStateFlow<LinkState>(LinkState.Connected)
        override val status = MutableStateFlow(RemoteStatus())
        override val mirrorStats = MutableStateFlow(MirrorLinkStats())
        val calls = ArrayList<String>()
        var mirroring: MirrorSource? = null
        override suspend fun load(media: RemoteMedia): CastResult<Unit> { calls += "load ${media.url} ${media.startMs}"; return loadResult }
        override suspend fun play(): CastResult<Unit> { calls += "play"; return CastResult.Done }
        override suspend fun pause(): CastResult<Unit> { calls += "pause"; return CastResult.Done }
        override suspend fun seek(positionMs: Long): CastResult<Unit> { calls += "seek $positionMs"; return CastResult.Done }
        override suspend fun stop(): CastResult<Unit> { calls += "stop"; return CastResult.Done }
        override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
            val opened = source.open(StreamRequest())
            calls += "mirror"
            if (opened is CastResult.Err) return opened
            onMirror(source)
            if (mirrorResult is CastResult.Ok) mirroring = source
            return mirrorResult
        }
        override suspend fun setMirrorPaused(paused: Boolean): CastResult<Unit> { calls += "paused $paused"; return CastResult.Done }
        override suspend fun stopMirroring() { calls += "stopMirroring" }
        override suspend fun close() {
            calls += "close"
            closeGate?.await()
            calls += "closed"
        }
    }

    /** A protocol whose connect() runs [behaviour] (default: progress, then a new FakeConnection). */
    private class FakeProtocol(
        override val jobs: Set<CastJob> = setOf(CastJob.Mirror, CastJob.Media),
        override val protocol: Protocol = Protocol.GoogleCast,
        var behaviour: suspend (CastContext) -> CastResult<CastConnection> = { ctx ->
            ctx.progress(ConnectStep.Secured)
            CastResult.Ok(FakeConnection())
        },
    ) : CastProtocol {
        val connections = ArrayList<FakeConnection>()
        var connects = 0
        override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
            connects++
            val r = behaviour(context)
            (r as? CastResult.Ok)?.value?.let { if (it is FakeConnection) connections += it }
            return r
        }
    }

    private inner class World(val test: TestScope, protocol: FakeProtocol? = FakeProtocol(), others: List<FakeProtocol> = emptyList()) {
        val proto = protocol
        val host = FakeHost { test.testScheduler.currentTime }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val journal = CastJournal(clock = { test.testScheduler.currentTime })
        val cast = CastController(host, CastRegistry(listOfNotNull(protocol) + others), scope, journal = journal)
        val events = ArrayList<CastController.Event>()

        // In the controller's scope (not backgroundScope, whose tasks advanceUntilIdle leaves alone).
        init { scope.launch { cast.events.collect { events += it } } }

        fun notices() = events.filterIsInstance<CastController.Event.Notice>().map { it.message }

        /** Starts mirroring and answers the consent. */
        fun mirror(device: Device = tv) {
            assertTrue(cast.startMirroring(device, ScreenSource.WholeScreen))
            test.runCurrent()
            assertTrue(cast.requests.value is CastController.Request.Consent)
            cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
            test.runCurrent()
        }

        fun conn() = proto!!.connections.last()

        fun done() = scope.cancel()
    }

    @Test fun nothingRegisteredKeepsTheHonestMessages() = runTest {
        val w = World(this, protocol = null)
        assertFalse(w.cast.canMirror(tv))
        assertFalse(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        assertFalse(w.cast.play(song, tv))
        assertFalse(w.cast.openBrowser())
        assertNull(w.cast.requests.value)
        // A protocol that only plays media does not mirror.
        val media = World(this, FakeProtocol(jobs = setOf(CastJob.Media)))
        assertFalse(media.cast.startMirroring(tv, ScreenSource.WholeScreen))
        assertTrue(media.cast.canPlay(tv, MediaType.Video))
        w.done(); media.done()
    }

    @Test fun mirroringGoesLive() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        assertEquals(1, w.host.prepared)
        val s = w.cast.session.value!!
        assertEquals(SessionStatus.Live, s.status)
        assertEquals("tv", s.deviceId)
        assertEquals(Protocol.GoogleCast, s.protocol)
        assertEquals(false, s.soundOnTv)
        assertNull(w.cast.connect.value)
        assertEquals(listOf("mirror"), w.conn().calls)
        assertTrue(w.conn().mirroring === w.host.capture)
        assertTrue(CastController.Event.ShowConnecting("tv") in w.events)
        assertTrue(CastController.Event.ShowSession in w.events)
        w.done()
    }

    @Test fun connectingShowsTheProtocolsSteps() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val w = World(this, FakeProtocol(behaviour = { ctx ->
            ctx.progress(ConnectStep.Secured)
            gate.await()
            CastResult.Ok(FakeConnection())
        }))
        w.mirror()
        runCurrent()
        assertEquals(1, w.cast.connect.value?.step)
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(w.cast.connect.value)
        assertNotNull(w.cast.session.value)
        w.done()
    }

    @Test fun declinedConsentDoesNothing() = runTest {
        val w = World(this)
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        w.cast.onConsent(null)
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertNull(w.cast.connect.value)
        assertEquals(1, w.host.stopped)
        assertEquals(0, w.proto!!.connects)
        w.done()
    }

    @Test fun pinIsAskedAndChecked() = runTest {
        val codes = ArrayList<String?>()
        val w = World(this, FakeProtocol(behaviour = pin@{ ctx ->
            var attempt = 1
            while (true) {
                val code = ctx.requestPin(attempt)
                codes += code
                if (code == null) return@pin CastResult.Err(CastError.PairingCancelled)
                if (code == "4321") break
                attempt++
            }
            CastResult.Ok(FakeConnection())
        }))
        assertFalse(w.cast.submitPin("1234")) // nobody asks yet
        w.mirror()
        runCurrent()
        assertEquals(CastController.PinRequest("tv", Protocol.GoogleCast, 1), w.cast.pin.value)
        assertTrue(CastController.Event.ShowPin("tv") in w.events)
        assertFalse(w.cast.submitPin("12"))
        assertTrue(w.cast.submitPin("1234"))
        runCurrent()
        assertEquals(2, w.cast.pin.value?.attempt)
        assertTrue(R.string.cast_pin_wrong in w.notices())
        assertTrue(w.cast.submitPin("4321"))
        advanceUntilIdle()
        assertEquals(listOf<String?>("1234", "4321"), codes)
        assertNull(w.cast.pin.value)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    @Test fun closingTheCodeScreenCancels() = runTest {
        val w = World(this, FakeProtocol(behaviour = { ctx ->
            if (ctx.requestPin(1) == null) CastResult.Err(CastError.PairingCancelled) else CastResult.Ok(FakeConnection())
        }))
        w.mirror()
        runCurrent()
        w.cast.cancelConnect()
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertNull(w.cast.pin.value)
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertTrue(w.notices().isEmpty())
        assertEquals(1, w.host.stopped)
        w.done()
    }

    @Test fun cancelWhileConnecting() = runTest {
        var cancelled = false
        val w = World(this, FakeProtocol(behaviour = {
            try { awaitCancellation() } finally { cancelled = true }
        }))
        w.mirror()
        runCurrent()
        assertNotNull(w.cast.connect.value)
        w.cast.cancelConnect()
        advanceUntilIdle()
        assertTrue(cancelled)
        assertNull(w.cast.connect.value)
        assertNull(w.cast.session.value)
        assertEquals(1, w.host.stopped)
        assertTrue(w.events.toString(), CastController.Event.LeaveCastFlow in w.events)
        w.done()
    }

    @Test fun failedConnectionSaysWhy() = runTest {
        val w = World(this, FakeProtocol(behaviour = { CastResult.Err(CastError.Unreachable("timeout")) }))
        w.mirror()
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertNull(w.cast.connect.value)
        assertEquals(listOf(R.string.cast_error_unreachable), w.notices())
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertEquals(1, w.host.stopped)
        w.done()
    }

    @Test fun lostLinkIsRetriedWithBackoff() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val first = w.conn()
        first.link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        assertEquals(1, w.cast.session.value?.retry)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(2, w.proto!!.connects)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(0, w.cast.session.value?.retry)
        assertTrue("close" in first.calls)
        assertEquals(listOf("mirror"), w.conn().calls)
        // Lost again later: followed again.
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        w.done()
    }

    @Test fun retriesGiveUpThenRetryByHand() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        proto.behaviour = { CastResult.Err(CastError.Unreachable()) }
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertEquals(1 + 5, proto.connects)
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        assertEquals(0, w.cast.session.value?.retry)
        // « Réessayer »: the same capture, no new consent.
        proto.behaviour = { CastResult.Ok(FakeConnection()) }
        w.cast.reconnect()
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(1, w.host.prepared)
        w.done()
    }

    @Test fun theTvEndsTheSession() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Closed
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(listOf(R.string.cast_ended_by_tv), w.notices())
        assertEquals(1, w.host.stopped)
        assertTrue("stopMirroring" in w.conn().calls && "close" in w.conn().calls)
        w.done()
    }

    @Test fun theSystemStopsTheCapture() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.host.capture!!.ended.value = CastError.CaptureFailed("projection stopped")
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(listOf(R.string.cast_capture_stopped), w.notices())
        w.done()
    }

    @Test fun pauseResumeAndElapsedTime() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val start = w.cast.session.value!!.startedAt
        advanceTimeBy(10_000)
        w.cast.togglePause()
        runCurrent()
        assertEquals(SessionStatus.Paused, w.cast.session.value?.status)
        assertTrue(w.host.capture!!.pausedNow)
        advanceTimeBy(5_000)
        w.cast.togglePause()
        runCurrent()
        val s = w.cast.session.value!!
        assertEquals(SessionStatus.Live, s.status)
        assertFalse(w.host.capture!!.pausedNow)
        assertEquals(5_000, s.pausedTotalMs)
        assertEquals(10_000, s.elapsed(start + 15_000))
        assertTrue("paused true" in w.conn().calls && "paused false" in w.conn().calls)
        w.done()
    }

    @Test fun protectedContentAndMeasuredStats() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        assertNull(w.cast.session.value?.stats)
        val cap = w.host.capture!!
        cap.protectedContent.value = true
        runCurrent()
        assertEquals(SessionStatus.Protected, w.cast.session.value?.status)
        cap.protectedContent.value = false
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        cap.stats.value = CaptureStats(1920, 1080, 30, 8_400_000)
        runCurrent()
        assertEquals(SessionStats(1080, 30, 8.4, null), w.cast.session.value?.stats)
        w.conn().mirrorStats.value = MirrorLinkStats(latencyMs = 120)
        runCurrent()
        assertEquals(SessionStats(1080, 30, 8.4, 120), w.cast.session.value?.stats)
        w.done()
    }

    @Test fun soundOnTvAsksForThePermission() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.host.audio = false
        w.cast.setSoundOnTv(true)
        assertEquals(CastController.Request.AudioPermission, w.cast.requests.value)
        w.host.audio = true
        w.cast.onAudioPermission(true)
        assertNull(w.cast.requests.value)
        assertEquals(true, w.host.capture!!.sound)
        assertEquals(true, w.cast.session.value?.soundOnTv)
        w.done()
    }

    @Test fun stopEndsEverything() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.cast.stopSession()
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(1, w.host.stopped)
        assertTrue(w.notices().isEmpty())
        w.done()
    }

    @Test fun mediaPlaysAndFollowsTheTv() = runTest {
        val w = World(this)
        // Media needs a lease: give one through a host that has Wi-Fi.
        val server = com.allcast.stream.HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        val host = object : CastHost by w.host {
            override suspend fun lease(peer: String?): CastResult<HttpLease> = CastResult.Ok(server.lease())
        }
        val cast = CastController(host, CastRegistry(listOf(w.proto!!)), w.scope)
        assertTrue(cast.play(song, tv))
        val p0 = cast.player.value!!
        assertTrue(p0.buffering)
        assertFalse(p0.playing)
        advanceUntilIdle()
        val conn = w.conn()
        assertEquals(listOf("load http://192.168.1.10:8080/t/media/7.mp3 0"), conn.calls)
        assertTrue(w.host.mediaOn)
        conn.status.value = RemoteStatus(PlaybackState.Playing, positionMs = 5_000, durationMs = 181_000, volume = 0.3f, at = testScheduler.currentTime)
        runCurrent()
        val p = cast.player.value!!
        assertTrue(p.playing)
        assertFalse(p.buffering)
        assertEquals(181_000, p.durationMs)
        assertEquals(0.3f, p.volume)
        assertEquals(7_000, p.position(testScheduler.currentTime + 2_000))
        cast.togglePlay()
        runCurrent()
        assertFalse(cast.player.value!!.playing)
        cast.seekTo(60_000)
        cast.setVolume(0.9f) // no volume capability: unchanged
        runCurrent()
        assertEquals(0.3f, cast.player.value!!.volume)
        assertEquals(listOf("pause", "seek 60000"), conn.calls.drop(1))
        // Next item: the same connection.
        cast.play(song.copy(id = 8), tv)
        advanceUntilIdle()
        assertEquals(1, w.proto.connects)
        assertTrue(conn.calls.last().startsWith("load") && conn.calls.last().contains("/8.mp3"))
        cast.stopPlayback()
        advanceUntilIdle()
        assertNull(cast.player.value)
        assertTrue("stop" in conn.calls && "close" in conn.calls)
        assertFalse(w.host.mediaOn)
        server.close()
        w.done()
    }

    @Test fun mediaTheTvCannotPlay() = runTest {
        val w = World(this)
        val server = com.allcast.stream.HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        val host = object : CastHost by w.host {
            override suspend fun lease(peer: String?): CastResult<HttpLease> = CastResult.Ok(server.lease())
        }
        val cast = CastController(host, CastRegistry(listOf(w.proto!!)), w.scope)
        val events = ArrayList<CastController.Event>()
        w.scope.launch { cast.events.collect { events += it } }
        cast.play(song, tv)
        advanceUntilIdle()
        w.conn().status.value = RemoteStatus(PlaybackState.Idle, error = CastError.MediaNotSupported("codec"))
        advanceUntilIdle()
        assertNull(cast.player.value)
        assertTrue(CastController.Event.Notice(R.string.cast_error_media) in events)
        server.close()
        w.done()
    }

    @Test fun mediaWithoutWifi() = runTest {
        val w = World(this)
        w.cast.play(song, tv)
        advanceUntilIdle()
        assertNull(w.cast.player.value)
        assertEquals(w.events.toString(), listOf(R.string.cast_error_no_wifi), w.notices())
        w.done()
    }

    // Fallback: a device's next protocol when the best one will not work with it (docs/cast-core.md §3).

    /** A Philips TV that speaks Google Cast, AirPlay (with a code) and DLNA (files only). */
    private val philips = Device(
        "philips", "Philips TV", DeviceKind.Tv,
        listOf(
            Endpoint(Protocol.GoogleCast, "192.168.1.30", 8009, setOf(Capability.Mirror, Capability.Video, Capability.Audio, Capability.Photo)),
            Endpoint(Protocol.AirPlay, "192.168.1.30", 7000, setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo), needsPin = true),
            Endpoint(Protocol.Dlna, "192.168.1.30", 49152, setOf(Capability.Video, Capability.Audio, Capability.Photo)),
        ),
    )

    private fun refusing(p: Protocol, error: CastError = CastError.Refused("LAUNCH_ERROR")) =
        FakeProtocol(protocol = p, behaviour = { CastResult.Err(error) })

    private fun working(p: Protocol) = FakeProtocol(protocol = p, behaviour = { ctx ->
        ctx.progress(ConnectStep.Secured)
        CastResult.Ok(FakeConnection(protocol = p))
    })

    @Test fun castRefusedThenAirPlayMirrors() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val cast = refusing(Protocol.GoogleCast)
        val airplay = FakeProtocol(protocol = Protocol.AirPlay, behaviour = {
            gate.await()
            CastResult.Ok(FakeConnection(protocol = Protocol.AirPlay))
        })
        val w = World(this, cast, listOf(airplay))
        w.mirror(philips)
        runCurrent()
        // « Connexion en cours » stays up and names the protocol tried now.
        assertEquals(com.allcast.model.ConnectState("philips", Protocol.AirPlay, 0), w.cast.connect.value)
        assertFalse(CastController.Event.LeaveCastFlow in w.events)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(Protocol.AirPlay, w.cast.session.value?.protocol)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(1, cast.connects)
        assertEquals(1, airplay.connects)
        assertTrue(w.notices().isEmpty())
        assertEquals(1, w.events.count { it is CastController.Event.ShowConnecting })
        // The journal keeps the reason Google Cast gave, and the move to AirPlay.
        val refused = w.journal.entries.value.single { it.error == "Refused" && it.step == CastJournal.Step.Connect }
        assertEquals(Protocol.GoogleCast, refused.protocol)
        assertEquals("LAUNCH_ERROR", refused.detail)
        assertTrue(w.journal.entries.value.any { it.step == CastJournal.Step.Fallback && it.protocol == Protocol.AirPlay })
        // A loss later reconnects through AirPlay, not Google Cast.
        airplay.connections.last().link.value = LinkState.Lost(CastError.LinkLost())
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(2, airplay.connects)
        assertEquals(1, cast.connects)
        w.done()
    }

    @Test fun everyProtocolFailsOneMessage() = runTest {
        val cast = refusing(Protocol.GoogleCast)
        val airplay = refusing(Protocol.AirPlay, CastError.NotSupported("no mirroring"))
        val dlna = working(Protocol.Dlna)
        val w = World(this, cast, listOf(airplay, dlna))
        w.mirror(philips)
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertNull(w.cast.connect.value)
        // Each protocol once; DLNA does not mirror to this TV (its endpoint plays files only).
        assertEquals(1, cast.connects)
        assertEquals(1, airplay.connects)
        assertEquals(0, dlna.connects)
        assertEquals(listOf(R.string.cast_error_not_supported), w.notices())
        assertEquals(1, w.events.count { it == CastController.Event.LeaveCastFlow })
        assertEquals(1, w.host.stopped)
        w.done()
    }

    @Test fun unreachableTriesTheNextOnceWithoutLooping() = runTest {
        val cast = refusing(Protocol.GoogleCast, CastError.Unreachable("connect timed out"))
        val airplay = refusing(Protocol.AirPlay, CastError.Timeout("no answer"))
        val w = World(this, cast, listOf(airplay))
        w.mirror(philips)
        advanceUntilIdle()
        assertEquals(1, cast.connects)
        assertEquals(1, airplay.connects)
        assertEquals(listOf(R.string.cast_error_unreachable), w.notices())
        w.done()
    }

    @Test fun startMirroringRefusedFallsBackToo() = runTest {
        val cast = FakeProtocol(protocol = Protocol.GoogleCast, behaviour = {
            CastResult.Ok(FakeConnection(mirrorResult = CastResult.Err(CastError.Refused("ANSWER error"))))
        })
        val airplay = working(Protocol.AirPlay)
        val w = World(this, cast, listOf(airplay))
        w.mirror(philips)
        advanceUntilIdle()
        assertEquals(Protocol.AirPlay, w.cast.session.value?.protocol)
        val first = cast.connections.single()
        assertTrue("stopMirroring" in first.calls && "close" in first.calls)
        assertTrue(airplay.connections.single().mirroring === w.host.capture)
        w.done()
    }

    @Test fun noFallbackWhenTheUserLeavesTheCodeScreen() = runTest {
        val castFirst = FakeProtocol(protocol = Protocol.GoogleCast, behaviour = { ctx ->
            if (ctx.requestPin(1) == null) CastResult.Err(CastError.PairingCancelled) else CastResult.Ok(FakeConnection())
        })
        val other = working(Protocol.AirPlay)
        val w = World(this, castFirst, listOf(other))
        w.mirror(philips)
        runCurrent()
        w.cast.cancelConnect()
        advanceUntilIdle()
        assertEquals(0, other.connects)
        assertNull(w.cast.session.value)
        assertTrue(w.notices().isEmpty())
        w.done()
    }

    @Test fun aFailedPairingDoesNotFallBack() = runTest {
        // A wrong code (or a pairing the protocol itself calls off), without cancelConnect(): no other protocol.
        for (error in listOf(CastError.PairingFailed("wrong code"), CastError.PairingCancelled)) {
            val castFirst = FakeProtocol(protocol = Protocol.GoogleCast, behaviour = { ctx ->
                ctx.requestPin(1)
                CastResult.Err(error)
            })
            val other = working(Protocol.AirPlay)
            val w = World(this, castFirst, listOf(other))
            w.mirror(philips)
            runCurrent()
            assertTrue(w.cast.submitPin("1234"))
            advanceUntilIdle()
            assertEquals(1, castFirst.connects)
            assertEquals(0, other.connects)
            assertNull(w.cast.session.value)
            // A failed pairing says so; a cancelled one is the user's own doing and says nothing.
            val expected = if (error is CastError.PairingFailed) listOf(R.string.cast_error_pairing) else emptyList()
            assertEquals(expected, w.notices())
            w.done()
        }
    }

    @Test fun whichErrorsFallBack() {
        val yes = listOf(
            CastError.Refused(), CastError.NotSupported(), CastError.MediaNotSupported(), CastError.Failed(),
            CastError.Unreachable(), CastError.Timeout(),
        )
        val no = listOf(
            CastError.PairingCancelled, CastError.PairingFailed(), CastError.NoWifi, CastError.LocalNetworkDenied,
            CastError.CaptureFailed(), CastError.LinkLost(),
        )
        for (e in yes) assertTrue(e.toString(), e.fallsBack)
        for (e in no) assertFalse(e.toString(), e.fallsBack)
    }

    @Test fun cancelWhileTheNextProtocolConnects() = runTest {
        var cancelled = false
        val cast = refusing(Protocol.GoogleCast)
        val airplay = FakeProtocol(protocol = Protocol.AirPlay, behaviour = {
            try { awaitCancellation() } finally { cancelled = true }
        })
        val dlna = working(Protocol.Dlna)
        val w = World(this, cast, listOf(airplay, dlna))
        w.mirror(philips)
        runCurrent()
        assertEquals(Protocol.AirPlay, w.cast.connect.value?.protocol)
        w.cast.cancelConnect()
        advanceUntilIdle()
        assertTrue(cancelled)
        assertNull(w.cast.connect.value)
        assertNull(w.cast.session.value)
        assertTrue(w.notices().isEmpty())
        assertEquals(1, w.host.stopped)
        assertEquals(0, dlna.connects)
        assertTrue(w.journal.entries.value.any { it.protocol == Protocol.AirPlay && it.outcome == CastJournal.Outcome.Cancelled })
        w.done()
    }

    @Test fun pinOnTheNextProtocol() = runTest {
        val cast = refusing(Protocol.GoogleCast)
        val airplay = FakeProtocol(protocol = Protocol.AirPlay, behaviour = pin@{ ctx ->
            val code = ctx.requestPin(1) ?: return@pin CastResult.Err(CastError.PairingCancelled)
            if (code != "4321") CastResult.Err(CastError.PairingFailed()) else CastResult.Ok(FakeConnection(protocol = Protocol.AirPlay))
        })
        val w = World(this, cast, listOf(airplay))
        w.mirror(philips)
        runCurrent()
        assertEquals(CastController.PinRequest("philips", Protocol.AirPlay, 1), w.cast.pin.value)
        assertTrue(CastController.Event.ShowPin("philips") in w.events)
        assertTrue(w.cast.submitPin("4321"))
        advanceUntilIdle()
        assertNull(w.cast.pin.value)
        assertEquals(Protocol.AirPlay, w.cast.session.value?.protocol)
        assertTrue(w.notices().isEmpty())
        w.done()
    }

    /** A controller like [World]'s whose host has Wi-Fi (a lease on a loopback server), for media. */
    private fun World.withWifi(server: com.allcast.stream.HttpServer): CastController {
        val wifi = object : CastHost by host {
            override suspend fun lease(peer: String?): CastResult<HttpLease> = CastResult.Ok(server.lease())
        }
        val c = CastController(wifi, cast.registry, scope, journal = journal)
        scope.launch { c.events.collect { events += it } }
        return c
    }

    @Test fun mediaFallsBackToDlna() = runTest {
        val server = com.allcast.stream.HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        val cast = refusing(Protocol.GoogleCast)
        val dlna = working(Protocol.Dlna)
        val airplay = working(Protocol.AirPlay)
        val w = World(this, cast, listOf(airplay, dlna))
        val c = w.withWifi(server)
        assertTrue(c.play(song, philips))
        assertEquals(Protocol.GoogleCast, c.player.value?.protocol)
        advanceUntilIdle()
        // Media ranks DLNA before AirPlay.
        assertEquals(Protocol.Dlna, c.player.value?.protocol)
        assertEquals(1, dlna.connections.single().calls.count { it.startsWith("load") })
        assertEquals(0, airplay.connects)
        assertTrue(w.notices().isEmpty())
        // The next item skips Google Cast, which refused this TV: the same DLNA connection.
        assertTrue(c.play(song.copy(id = 8), philips))
        assertEquals(Protocol.Dlna, c.player.value?.protocol)
        advanceUntilIdle()
        assertEquals(1, cast.connects)
        assertEquals(1, dlna.connects)
        assertTrue(dlna.connections.single().calls.last().contains("/8.mp3"))
        c.stopPlayback()
        advanceUntilIdle()
        server.close()
        w.done()
    }

    @Test fun mediaDoesNotRetryAProtocolThatCouldNotConnect() = runTest {
        val server = com.allcast.stream.HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        val cast = refusing(Protocol.GoogleCast, CastError.Timeout("no answer"))
        val dlna = working(Protocol.Dlna)
        val airplay = working(Protocol.AirPlay)
        val w = World(this, cast, listOf(dlna, airplay))
        val c = w.withWifi(server)
        c.play(song, philips)
        advanceUntilIdle()
        assertEquals(Protocol.Dlna, c.player.value?.protocol)
        // DLNA cannot play the next file: AirPlay, not Google Cast again (it could not connect in this run).
        dlna.connections.single().loadResult = CastResult.Err(CastError.MediaNotSupported("714"))
        c.play(song.copy(id = 8), philips)
        advanceUntilIdle()
        assertEquals(Protocol.AirPlay, c.player.value?.protocol)
        assertEquals(1, cast.connects)
        assertEquals(1, airplay.connects)
        assertTrue(w.notices().isEmpty())
        c.stopPlayback()
        advanceUntilIdle()
        server.close()
        w.done()
    }

    @Test fun mediaTheBestProtocolCannotPlay() = runTest {
        val server = com.allcast.stream.HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        val cast = FakeProtocol(protocol = Protocol.GoogleCast, behaviour = {
            CastResult.Ok(FakeConnection(loadResult = CastResult.Err(CastError.MediaNotSupported("LOAD_FAILED"))))
        })
        val dlna = FakeProtocol(protocol = Protocol.Dlna, behaviour = {
            CastResult.Ok(FakeConnection(protocol = Protocol.Dlna, loadResult = CastResult.Err(CastError.MediaNotSupported("714"))))
        })
        val airplay = working(Protocol.AirPlay)
        val w = World(this, cast, listOf(dlna, airplay))
        val c = w.withWifi(server)
        c.play(song, philips)
        advanceUntilIdle()
        assertEquals(Protocol.AirPlay, c.player.value?.protocol)
        assertTrue("close" in cast.connections.single().calls)
        assertTrue("close" in dlna.connections.single().calls)
        // A file one protocol could not play does not rule it out for the next file.
        cast.behaviour = { CastResult.Ok(FakeConnection()) }
        c.play(song.copy(id = 8), philips)
        advanceUntilIdle()
        assertEquals(Protocol.GoogleCast, c.player.value?.protocol)
        assertEquals(2, cast.connects)
        // Every protocol refuses the file: one message, the last.
        cast.connections.last().loadResult = CastResult.Err(CastError.MediaNotSupported())
        airplay.behaviour = { CastResult.Err(CastError.Refused()) }
        c.play(song.copy(id = 9), philips)
        advanceUntilIdle()
        assertNull(c.player.value)
        assertEquals(listOf(R.string.cast_error_refused), w.notices())
        server.close()
        w.done()
    }

    // The capture across a fallback and from one session to the next (field report: Philips 55OLED760, DLNA got a
    // closed capture after AirPlay timed out, while the session before was still being torn down).

    /** A TV whose three protocols all mirror. */
    private val tv3 = Device(
        "tv3", "TV 3", DeviceKind.Tv,
        listOf(
            Endpoint(Protocol.GoogleCast, "192.168.1.40", 8009, setOf(Capability.Mirror)),
            Endpoint(Protocol.AirPlay, "192.168.1.40", 7000, setOf(Capability.MirrorDelayed)),
            Endpoint(Protocol.Dlna, "192.168.1.40", 49153, setOf(Capability.MirrorDelayed)),
        ),
    )

    @Test fun theCaptureSurvivesAFallback() = runTest {
        // Google Cast connects, opens the capture, then refuses to mirror; AirPlay times out; DLNA mirrors.
        val cast = FakeProtocol(protocol = Protocol.GoogleCast, behaviour = {
            CastResult.Ok(FakeConnection(protocol = Protocol.GoogleCast, mirrorResult = CastResult.Err(CastError.NotSupported("APP_UNAVAILABLE"))))
        })
        val airplay = refusing(Protocol.AirPlay, CastError.Timeout("pair-verify: Read timed out"))
        val dlna = working(Protocol.Dlna)
        val w = World(this, cast, listOf(airplay, dlna))
        w.mirror(tv3)
        advanceUntilIdle()
        assertEquals(Protocol.Dlna, w.cast.session.value?.protocol)
        val capture = w.host.captures.single()
        assertFalse(capture.closed)
        assertNull(capture.ended.value)
        assertEquals(0, w.host.stopped)
        assertTrue(dlna.connections.single().mirroring === capture)
        // The failed protocol was torn down without the capture.
        assertTrue("stopMirroring" in cast.connections.single().calls && "closed" in cast.connections.single().calls)
        assertTrue(w.notices().isEmpty())
        w.cast.stopSession()
        advanceUntilIdle()
        assertEquals(listOf<CaptureHandle?>(capture), w.host.stoppedCaptures)
        w.done()
    }

    @Test fun aDeadCaptureIsSaidRatherThanFallenBackFrom() = runTest {
        // The projection stops while Google Cast starts: AirPlay is not tried on a dead capture.
        val cast = FakeProtocol(protocol = Protocol.GoogleCast, behaviour = {
            CastResult.Ok(
                FakeConnection(
                    protocol = Protocol.GoogleCast,
                    mirrorResult = CastResult.Err(CastError.Refused("stream")),
                    onMirror = { (it as FakeCapture).ended.value = CastError.CaptureFailed("projection stopped") },
                ),
            )
        })
        val airplay = working(Protocol.AirPlay)
        val w = World(this, cast, listOf(airplay))
        w.mirror(tv3)
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(0, airplay.connects)
        assertEquals(listOf(R.string.cast_error_capture), w.notices())
        val line = w.journal.entries.value.first { it.step == CastJournal.Step.Capture }
        assertEquals("CaptureFailed", line.error)
        assertEquals("projection stopped", line.detail)
        w.done()
    }

    @Test fun anOldTeardownNeverStopsTheNewSession() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var n = 0
        val proto = FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(closeGate = if (n++ == 0) gate else null)) })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        val first = w.host.captures.single()
        // « Arrêter »: the capture stops at once, the TV takes its time to answer the teardown.
        w.cast.stopSession()
        runCurrent()
        assertTrue(first.closed)
        assertEquals(listOf<CaptureHandle?>(first), w.host.stoppedCaptures)
        assertEquals(listOf("mirror", "stopMirroring", "close"), proto.connections[0].calls)
        // The user casts again at once: the consent waits for the teardown.
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        assertNull(w.cast.requests.value)
        advanceTimeBy(1_000)
        gate.complete(Unit)
        runCurrent()
        assertTrue(w.cast.requests.value is CastController.Request.Consent)
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        val second = w.host.captures.last()
        assertTrue(second !== first)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(second.closed)
        assertEquals(listOf<CaptureHandle?>(first), w.host.stoppedCaptures)
        assertTrue(proto.connections[1].mirroring === second)
        w.done()
    }

    @Test fun aTeardownThatHangsOnlyDelaysTheNextSession() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var n = 0
        val proto = FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(closeGate = if (n++ == 0) gate else null)) })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        val first = w.host.captures.single()
        // A new session replaces the running one, whose TV never answers the teardown.
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        assertTrue(first.closed)
        assertNull(w.cast.requests.value)
        advanceTimeBy(CastController.RELEASE_WAIT_MS + 1)
        assertTrue(w.cast.requests.value is CastController.Request.Consent)
        assertTrue(w.journal.entries.value.any { it.step == CastJournal.Step.Link && it.error == "Timeout" })
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        runCurrent()
        val second = w.host.captures.last()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // The old teardown ends late: it touches nothing of the new session.
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(second.closed)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(listOf<CaptureHandle?>(first), w.host.stoppedCaptures)
        assertTrue(w.notices().isEmpty())
        w.done()
    }

    @Test fun whatTheTvFetchesGoesToTheJournal() = runTest {
        val server = com.allcast.stream.HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        val leaseProto = FakeProtocol(behaviour = { ctx ->
            val lease = (ctx.http() as CastResult.Ok).value
            lease.publish("airplay/index.m3u8", com.allcast.stream.BytesResource("#EXTM3U\n".toByteArray(), "application/vnd.apple.mpegurl"))
            CastResult.Ok(FakeConnection())
        })
        val w = World(this, leaseProto)
        var seen: String? = null
        val wifi = object : CastHost by w.host {
            override suspend fun lease(peer: String?): CastResult<HttpLease> {
                seen = peer
                return CastResult.Ok(server.lease())
            }
        }
        val c = CastController(wifi, w.cast.registry, w.scope, journal = w.journal)
        assertTrue(c.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        c.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertEquals("192.168.1.20", seen)
        val lines = w.journal.entries.value.filter { it.step == CastJournal.Step.Serve }.map { it.detail.orEmpty() }
        assertTrue(lines.toString(), lines.any { it.startsWith("server http://127.0.0.1:${server.port} for 192.168.1.20") })
        assertTrue(lines.toString(), lines.any { it == "url http://127.0.0.1:${server.port}/…/airplay/index.m3u8" })
        c.stopSession()
        advanceUntilIdle()
        server.close()
        w.done()
    }
}
