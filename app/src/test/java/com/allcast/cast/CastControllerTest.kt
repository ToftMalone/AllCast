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
import com.allcast.model.PauseReason
import com.allcast.model.PrivateGuard
import com.allcast.model.TvCard
import com.allcast.model.TvLinkState
import com.allcast.session.MirrorNotice
import com.allcast.model.Protocol
import com.allcast.model.ProtocolOrigin
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import com.allcast.stream.HttpLease
import com.allcast.stream.MuxFixtures
import kotlinx.coroutines.CompletableDeferred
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

/** The casting core with a fake protocol and a fake Android side: the session's state machine, PIN, retries, fallback. */
@OptIn(ExperimentalCoroutinesApi::class)
class CastControllerTest {
    private val tv = Device(
        "tv", "TV du salon", DeviceKind.Tv,
        listOf(Endpoint(Protocol.GoogleCast, "192.168.1.20", 8009, setOf(Capability.Mirror))),
    )

    private class FakeCapture(cards: Boolean = false) : CaptureHandle {
        override val bus = FrameBus()
        /** The GL relay can draw the TV card. */
        var cardsNow = cards
        override val cardsOnTv get() = cardsNow
        /** Everything the controller asked, in order, the connection's pauses included (FakeConnection.trace). */
        val trace = ArrayList<String>()
        /** What showCard answers (the card's key frame time), and a wait before it answers. */
        var cardPts: Long? = 5_000
        var cardGate: CompletableDeferred<Unit>? = null
        override suspend fun showCard(card: TvCard?): Long? {
            trace += "card ${card?.name}"
            if (card == null) return null
            cardGate?.await()
            return cardPts
        }
        override val privateApp = MutableStateFlow<String?>(null)
        override val privateHidden = MutableStateFlow(false)
        override val privateGuard = MutableStateFlow(PrivateGuard.Off)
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
        override fun requestKeyFrame() { keyFrames++; trace += "key" }
        override fun setBitrate(bitsPerSecond: Int) = Unit
        /** setPaused and the heat steps that restart the encoder, in order. */
        val ops = ArrayList<String>()
        override fun setPaused(paused: Boolean) {
            if (paused != pausedNow) {
                ops += if (paused) "pause" else "resume"
                encoding += if (paused) "pause" else "resume"
                trace += if (paused) "pause" else "resume"
            }
            pausedNow = paused
        }
        override fun setSoundOnTv(on: Boolean) { sound = on }
        override fun setQuality(quality: Quality) = Unit
        /** setIdle and setPaused, in order, each time it changes ("idle", "active", "pause", "resume"). */
        val encoding = ArrayList<String>()
        var idleNow = false
        override fun setIdle(idle: Boolean) {
            if (idle != idleNow) {
                encoding += if (idle) "idle" else "active"
                trace += if (idle) "idle" else "active"
            }
            idleNow = idle
        }
        /** Single app: the shared app out of sight. */
        override val contentHidden = MutableStateFlow(false)
        var keyFrames = 0
        /** The heat steps that restarted the encoder (ScreenCapture ignores an unchanged step). */
        val heatSteps = ArrayList<Int>()
        private var heat = 0
        override fun setHeatStep(step: Int) {
            if (step == heat) return
            heat = step
            heatSteps += step
            ops += "heat $step"
        }
        /** Two TVs: the names tapped, the taps taken back, the second TVs' own views. */
        val tapNames = ArrayList<String>()
        val untapped = ArrayList<MirrorSource>()
        val fakeTaps = ArrayList<FakeTap>()
        private var builtInTapped = false
        override fun tap(name: String): MirrorSource {
            tapNames += name
            if (!builtInTapped) { builtInTapped = true; return this }
            return FakeTap(this).also { fakeTaps += it }
        }
        override fun untap(source: MirrorSource) {
            untapped += source
            if (source === this) builtInTapped = false
        }
    }

    /** A second TV's view of [capture]: its own bus, the capture's opens and key frames. */
    private class FakeTap(val capture: FakeCapture) : MirrorSource {
        override val bus = FrameBus()
        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> = capture.open(request)
        override fun requestKeyFrame() = capture.requestKeyFrame()
        override fun setBitrate(bitsPerSecond: Int) = Unit
        override val stats get() = capture.stats
    }

    /** The phone's call, lock and heat, set by the test. */
    private class FakePhone : PhoneSignals {
        override val inCall = MutableStateFlow(false)
        override val locked = MutableStateFlow(false)
        override val thermal = MutableStateFlow(ThermalGovernor.NONE)
        override fun lockedNow() = locked.value
    }

    private class FakeHost(val clock: () -> Long) : CastHost {
        override val android: Context get() = error("no Android here")
        override fun now() = clock()
        override val phone = FakePhone()
        var settings = AppSettings(soundOnTv = false)
        override suspend fun settings() = settings
        override val localAddress = "192.168.1.10"
        override suspend fun lease(peer: String?): CastResult<HttpLease> = CastResult.Err(CastError.NoWifi)
        /** Discovery's list. */
        override val devices = MutableStateFlow<List<Device>>(emptyList())
        var audio = true
        override fun hasAudioPermission() = audio
        var prepared = 0
        var stopped = 0
        val stoppedCaptures = ArrayList<CaptureHandle?>()
        val captures = ArrayList<FakeCapture>()
        var capture: FakeCapture? = null
        /** The captures made can draw the TV card. */
        var cards = false
        override fun prepareCapture() { prepared++ }
        override suspend fun startCapture(grant: ProjectionGrant, source: ScreenSource, soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> =
            CastResult.Ok(FakeCapture(cards).also { capture = it; captures += it; it.sound = soundOnTv })
        override fun stopCapture(capture: CaptureHandle?) { stopped++; stoppedCaptures += capture; (capture as? FakeCapture)?.close() }
    }

    private class FakeConnection(
        caps: ConnectionCapabilities = ConnectionCapabilities(),
        override val protocol: Protocol = Protocol.GoogleCast,
        /** What startMirroring() answers. */
        val mirrorResult: CastResult<Unit> = CastResult.Done,
        /** close() waits for it (a TV slow to answer the teardown). */
        val closeGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null,
        /** Runs once the source is open, before startMirroring answers. */
        val onMirror: (MirrorSource) -> Unit = {},
        /** startMirroring waits for it (a TV slow to take the stream). */
        val mirrorGate: CompletableDeferred<Unit>? = null,
    ) : CastConnection {
        override val capabilities = caps
        override val link = MutableStateFlow<LinkState>(LinkState.Connected)
        override val mirrorStats = MutableStateFlow(MirrorLinkStats())
        val calls = ArrayList<String>()
        var mirroring: MirrorSource? = null
        override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
            val opened = source.open(StreamRequest())
            calls += "mirror"
            if (opened is CastResult.Err) return opened
            onMirror(source)
            mirrorGate?.await()
            if (mirrorResult is CastResult.Ok) mirroring = source
            return mirrorResult
        }
        /** The capture's trace, to see the receiver's pauses among its steps. */
        var trace: MutableList<String>? = null
        /** A pause after the card waits for it (the receiver slow to acknowledge the card). */
        var pauseGate: CompletableDeferred<Unit>? = null
        /** The card's key frame time each pause was told (null for none). */
        val pausedAt = ArrayList<Long?>()
        override suspend fun setMirrorPaused(paused: Boolean, lastPictureUs: Long?): CastResult<Unit> {
            calls += "paused $paused"
            if (paused) pausedAt += lastPictureUs
            trace?.add("receiver $paused" + (lastPictureUs?.let { " $it" } ?: ""))
            if (paused && lastPictureUs != null) pauseGate?.await()
            return CastResult.Done
        }
        override suspend fun stopMirroring() { calls += "stopMirroring" }
        override val tvVolume = MutableStateFlow<TvVolume?>(null)
        /** The levels sent to the TV, and the sync offsets given. */
        val volumes = ArrayList<Double>()
        val syncs = ArrayList<Int>()
        var syncAnswer = com.allcast.model.SyncApply.Live
        /** Holds a volume request until completed (the TV slow to answer), and whether the TV takes it. */
        var volumeGate: CompletableDeferred<Unit>? = null
        var volumeOk = true
        override suspend fun setTvVolume(level: Double): Boolean {
            volumes += level
            volumeGate?.await()
            if (volumeOk) tvVolume.value = TvVolume(level)
            return volumeOk
        }
        override fun setSoundSync(offsetMs: Int): com.allcast.model.SyncApply { syncs += offsetMs; return syncAnswer }
        override suspend fun close() {
            calls += "close"
            closeGate?.await()
            calls += "closed"
        }
    }

    /** A protocol whose connect() runs [behaviour] (default: progress, then a new FakeConnection). */
    private class FakeProtocol(
        override val protocol: Protocol = Protocol.GoogleCast,
        var behaviour: suspend (CastContext) -> CastResult<CastConnection> = { ctx ->
            ctx.progress(ConnectStep.Secured)
            CastResult.Ok(FakeConnection())
        },
    ) : CastProtocol {
        val connections = ArrayList<FakeConnection>()
        val endpoints = ArrayList<Endpoint>()
        var connects = 0
        override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
            connects++
            endpoints += endpoint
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
        assertFalse(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        assertNull(w.cast.requests.value)
        w.done()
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
        // The session's information says Allcast recommended it.
        assertEquals(ProtocolOrigin.Recommended, s.origin)
        assertEquals(false, s.soundOnTv)
        assertNull(w.cast.connect.value)
        assertEquals(listOf("mirror"), w.conn().calls)
        assertTrue(w.conn().mirroring === w.host.capture)
        assertTrue(CastController.Event.ShowConnecting("tv") in w.events)
        assertTrue(CastController.Event.ShowSession in w.events)
        w.done()
    }

    @Test fun aRunningCastHoldsItsDeviceAndJournalsTheAppsReturn() = runTest {
        val w = World(this)
        assertNull(w.cast.castDevice("tv"))
        assertFalse(w.cast.casting)
        w.mirror()
        advanceUntilIdle()
        // Discovery's list may be empty (the app back in the foreground): the session's pages still have the device.
        assertEquals(tv, w.cast.castDevice("tv"))
        assertNull(w.cast.castDevice("other"))
        assertTrue(w.cast.casting)
        w.cast.journalResume(42) { false }
        val line = w.journal.entries.value.first()
        assertEquals(CastJournal.Step.Resume, line.step)
        assertEquals("first frame 42 ms after onStart; device not listed yet by discovery", line.detail)
        w.cast.stopSession()
        advanceUntilIdle()
        assertNull(w.cast.castDevice("tv"))
        assertFalse(w.cast.casting)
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

    @Test fun aStopWhileReconnectingClosesTheNewConnection() = runTest {
        val gate = CompletableDeferred<Unit>()
        var made = 0
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(mirrorGate = if (made++ == 0) null else gate)) }))
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceTimeBy(1_001)
        runCurrent()
        // The second connection is open, its startMirroring waits for the TV: the user stops meanwhile.
        val second = w.proto!!.connections[1]
        assertEquals(listOf("mirror"), second.calls)
        w.cast.stopSession()
        advanceUntilIdle()
        assertTrue(second.calls.toString(), "stopMirroring" in second.calls && "closed" in second.calls)
        assertTrue(w.proto.connections[0].calls.toString(), "closed" in w.proto.connections[0].calls)
        assertNull(w.cast.session.value)
        assertEquals(2, w.proto.connects)
        w.done()
    }

    /** A host whose device list ends at once (CastHost's default, no discovery): each attempt still waits its turn. */
    @Test fun noDiscoveryLeavesTheReconnectionToItsBackoff() = runTest {
        val w = World(this)
        val noDiscovery = object : CastHost by w.host {
            override val devices: kotlinx.coroutines.flow.Flow<List<Device>> = kotlinx.coroutines.flow.flowOf(emptyList())
        }
        val c = CastController(noDiscovery, w.cast.registry, w.scope, journal = w.journal)
        assertTrue(c.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        c.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, c.session.value?.status)
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceTimeBy(999)
        runCurrent()
        assertEquals(SessionStatus.Lost, c.session.value?.status)
        assertEquals(1, w.proto!!.connects)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(2, w.proto.connects)
        assertEquals(SessionStatus.Live, c.session.value?.status)
        c.stopSession()
        advanceUntilIdle()
        w.done()
    }

    @Test fun aTvBackAtAnotherAddressIsReachedThere() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        // The TV restarted and got another address: discovery hears it again before the first wait is over.
        advanceTimeBy(300)
        val moved = tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "192.168.1.42", 8009, setOf(Capability.Mirror))))
        w.host.devices.value = listOf(moved)
        runCurrent()
        assertEquals(2, w.proto!!.connects)
        assertEquals("192.168.1.42", w.proto.endpoints.last().host)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals("192.168.1.42", w.cast.castDevice("tv")?.address)
        assertTrue(w.journal.entries.value.any { it.detail == "the TV is back at another address: 192.168.1.20:8009 → 192.168.1.42:8009 (discovery)" })
        // Lost again: the list unchanged, the next attempt waits its turn and goes to the new address.
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceTimeBy(999)
        runCurrent()
        assertEquals(2, w.proto.connects)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(3, w.proto.connects)
        assertEquals("192.168.1.42", w.proto.endpoints.last().host)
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

    // Fallback: a device's next protocol when the best one will not work with it (docs/cast-core.md §3).

    /** A Philips TV that speaks Google Cast and AirPlay (with a code). */
    private val philips = Device(
        "philips", "Philips TV", DeviceKind.Tv,
        listOf(
            Endpoint(Protocol.GoogleCast, "192.168.1.30", 8009, setOf(Capability.Mirror)),
            Endpoint(Protocol.AirPlay, "192.168.1.30", 7000, setOf(Capability.MirrorDelayed), needsPin = true),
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
        // « Utilisé parce que Google Cast a échoué avec cette TV ».
        assertEquals(ProtocolOrigin.Fallback(Protocol.GoogleCast), w.cast.session.value?.origin)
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

    /** Starts mirroring [device] with the protocol the user picked on the home screen, and answers the consent. */
    private fun World.mirrorWith(device: Device, preferred: Protocol) {
        assertTrue(cast.startMirroring(device, ScreenSource.WholeScreen, preferred))
        test.runCurrent()
        cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        test.runCurrent()
    }

    @Test fun theUsersPickGoesFirst() = runTest {
        val cast = working(Protocol.GoogleCast)
        val airplay = working(Protocol.AirPlay)
        val w = World(this, cast, listOf(airplay))
        w.mirrorWith(philips, Protocol.AirPlay)
        advanceUntilIdle()
        // AirPlay, picked although Google Cast is recommended, mirrors; Google Cast is never tried.
        assertEquals(Protocol.AirPlay, w.cast.session.value?.protocol)
        assertEquals(ProtocolOrigin.Picked, w.cast.session.value?.origin)
        assertEquals(1, airplay.connects)
        assertEquals(0, cast.connects)
        val note = w.journal.entries.value.single { it.step == CastJournal.Step.Begin && it.protocol == Protocol.AirPlay }
        assertEquals("preferred by the user (recommended: GoogleCast)", note.detail)
        w.done()
    }

    @Test fun theUsersPickFallsBackToTheRestOfTheRanking() = runTest {
        val cast = working(Protocol.GoogleCast)
        val airplay = refusing(Protocol.AirPlay, CastError.NotSupported("no live screen"))
        val w = World(this, cast, listOf(airplay))
        w.mirrorWith(philips, Protocol.AirPlay)
        advanceUntilIdle()
        assertEquals(1, airplay.connects)
        assertEquals(1, cast.connects)
        assertEquals(Protocol.GoogleCast, w.cast.session.value?.protocol)
        // The user's pick failed: the session says so, not « recommended ».
        assertEquals(ProtocolOrigin.Fallback(Protocol.AirPlay), w.cast.session.value?.origin)
        assertTrue(w.journal.entries.value.any { it.step == CastJournal.Step.Fallback && it.protocol == Protocol.GoogleCast })
        assertTrue(w.notices().isEmpty())
        w.done()
    }

    @Test fun theRecommendedPickIsNotJournalledAsPreferred() = runTest {
        val cast = working(Protocol.GoogleCast)
        val w = World(this, cast, listOf(working(Protocol.AirPlay)))
        // The recommended protocol, or one the device cannot mirror with: the ranking as usual.
        w.mirrorWith(philips, Protocol.GoogleCast)
        advanceUntilIdle()
        assertEquals(Protocol.GoogleCast, w.cast.session.value?.protocol)
        assertEquals(ProtocolOrigin.Recommended, w.cast.session.value?.origin)
        assertTrue(w.journal.entries.value.none { it.detail?.startsWith("preferred") == true })
        w.done()
    }

    @Test fun everyProtocolFailsOneMessage() = runTest {
        val cast = refusing(Protocol.GoogleCast)
        val airplay = refusing(Protocol.AirPlay, CastError.NotSupported("no mirroring"))
        val w = World(this, cast, listOf(airplay))
        w.mirror(philips)
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertNull(w.cast.connect.value)
        // Each protocol once.
        assertEquals(1, cast.connects)
        assertEquals(1, airplay.connects)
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
            CastError.Refused(), CastError.NotSupported(), CastError.StreamNotSupported(), CastError.Failed(),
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
        val w = World(this, cast, listOf(airplay))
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

    // The capture across a fallback and from one session to the next (field report: Philips 55OLED760, the next
    // protocol got a closed capture after another timed out, while the session before was still being torn down).

    /** A TV whose two protocols both mirror. */
    private val tv3 = Device(
        "tv3", "TV 3", DeviceKind.Tv,
        listOf(
            Endpoint(Protocol.GoogleCast, "192.168.1.40", 8009, setOf(Capability.Mirror)),
            Endpoint(Protocol.AirPlay, "192.168.1.40", 7000, setOf(Capability.MirrorDelayed)),
        ),
    )

    @Test fun theCaptureSurvivesAFallback() = runTest {
        // Google Cast connects, opens the capture, then refuses to mirror; AirPlay mirrors.
        val cast = FakeProtocol(protocol = Protocol.GoogleCast, behaviour = {
            CastResult.Ok(FakeConnection(protocol = Protocol.GoogleCast, mirrorResult = CastResult.Err(CastError.NotSupported("APP_UNAVAILABLE"))))
        })
        val airplay = working(Protocol.AirPlay)
        val w = World(this, cast, listOf(airplay))
        w.mirror(tv3)
        advanceUntilIdle()
        assertEquals(Protocol.AirPlay, w.cast.session.value?.protocol)
        val capture = w.host.captures.single()
        assertFalse(capture.closed)
        assertNull(capture.ended.value)
        assertEquals(0, w.host.stopped)
        assertTrue(airplay.connections.single().mirroring === capture)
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

    /**
     * The phone's volume keys drive the TV only while the session sends it the phone's sound, through a connection that
     * can set its volume; key presses that come together go as one request, and the journal gets one line per burst.
     */
    @Test fun volumeKeysDriveTheTvWhileItGetsTheSound() = runTest {
        val w = World(this)
        w.host.settings = AppSettings(soundOnTv = true)
        w.mirror()
        advanceUntilIdle()
        assertNull(w.cast.tvVolume.value)
        w.conn().tvVolume.value = TvVolume(0.5)
        advanceUntilIdle()
        assertEquals(TvVolume(0.5), w.cast.tvVolume.value)
        assertTrue(w.journal.text().contains("the phone's volume keys drive the TV's volume (now 50 %)"))
        repeat(3) { w.cast.adjustTvVolume(1) }
        runCurrent()
        assertEquals(listOf(0.65), w.conn().volumes.map { Math.round(it * 100) / 100.0 })
        assertEquals(13, w.cast.tvVolume.value!!.steps)
        w.cast.adjustTvVolume(-1)
        runCurrent()
        assertEquals(12, w.cast.tvVolume.value!!.steps)
        advanceTimeBy(CastController.VOLUME_SETTLE_MS + 1)
        val lines = w.journal.entries.value.filter { it.detail?.startsWith("TV volume ") == true }
        assertEquals(1, lines.size)
        assertEquals("TV volume 50 % → 60 % by the phone's volume keys (4 requests)", lines.single().detail)
        // The panel's slider.
        w.cast.setTvVolumeSteps(4)
        runCurrent()
        assertEquals(0.2, w.conn().volumes.last(), 1e-9)
        // Sound off on the TV: the keys go back to the phone.
        w.cast.setSoundOnTv(false)
        advanceUntilIdle()
        assertNull(w.cast.tvVolume.value)
        w.cast.adjustTvVolume(1)
        runCurrent()
        assertEquals(3, w.conn().volumes.size)
        w.cast.setSoundOnTv(true)
        advanceUntilIdle()
        assertNotNull(w.cast.tvVolume.value)
        w.cast.stopSession()
        advanceUntilIdle()
        assertNull(w.cast.tvVolume.value)
        w.done()
    }

    /** While the cast is paused (by the user or a call), the volume keys are the phone's own, never the TV's. */
    @Test fun aPauseGivesTheVolumeKeysBackToThePhone() = runTest {
        val w = World(this)
        w.host.settings = AppSettings(soundOnTv = true)
        w.mirror()
        advanceUntilIdle()
        w.conn().tvVolume.value = TvVolume(0.5)
        advanceUntilIdle()
        assertNotNull(w.cast.tvVolume.value)
        // The user's pause.
        w.cast.togglePause()
        advanceUntilIdle()
        assertNull(w.cast.tvVolume.value)
        w.cast.adjustTvVolume(1)
        runCurrent()
        assertTrue(w.conn().volumes.isEmpty())
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals(TvVolume(0.5), w.cast.tvVolume.value)
        // A call.
        w.host.phone.inCall.value = true
        runCurrent()
        assertNull(w.cast.tvVolume.value)
        w.cast.adjustTvVolume(1)
        runCurrent()
        assertTrue(w.conn().volumes.isEmpty())
        w.host.phone.inCall.value = false
        advanceTimeBy(CastController.CALL_END_GRACE_MS + 1)
        runCurrent()
        assertNotNull(w.cast.tvVolume.value)
        w.done()
    }

    /** A volume request still waiting for the TV when the session ends leaves the keys on the phone. */
    @Test fun volumeAnswerAfterTheEndLeavesTheKeysOnThePhone() = runTest {
        // The TV takes its time to answer the teardown: the session's coroutines live on meanwhile.
        val teardown = CompletableDeferred<Unit>()
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(closeGate = teardown)) }))
        w.host.settings = AppSettings(soundOnTv = true)
        w.mirror()
        advanceUntilIdle()
        w.conn().tvVolume.value = TvVolume(0.5)
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        w.conn().volumeGate = gate
        w.conn().volumeOk = false
        w.cast.adjustTvVolume(1)
        runCurrent()
        assertEquals(1, w.conn().volumes.size)
        w.cast.stopSession()
        runCurrent()
        assertNull(w.cast.tvVolume.value)
        // The TV refuses it now: the volume shown before the request must not come back.
        gate.complete(Unit)
        runCurrent()
        assertNull(w.cast.tvVolume.value)
        teardown.complete(Unit)
        advanceUntilIdle()
        assertNull(w.cast.tvVolume.value)
        w.done()
    }

    @Test fun keysStayOnThePhoneWithoutTheSoundOnTheTv() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.conn().tvVolume.value = TvVolume(0.5)
        advanceUntilIdle()
        assertNull(w.cast.tvVolume.value)
        w.cast.adjustTvVolume(1)
        runCurrent()
        assertTrue(w.conn().volumes.isEmpty())
        w.done()
    }

    /** « Synchro du son »: the stream starts with the setting; a change goes to it live and the page says how it took it. */
    @Test fun soundSyncGoesToTheStream() = runTest {
        val w = World(this)
        w.host.settings = AppSettings(soundOnTv = true, soundSyncMs = -100)
        w.mirror()
        advanceUntilIdle()
        assertEquals(listOf(-100, -100), w.conn().syncs)
        assertEquals(com.allcast.model.SyncApply.Live, w.cast.session.value!!.soundSync)
        w.conn().syncAnswer = com.allcast.model.SyncApply.NextConnection
        w.cast.setSoundSync(-200)
        assertEquals(-200, w.conn().syncs.last())
        assertEquals(com.allcast.model.SyncApply.NextConnection, w.cast.session.value!!.soundSync)
        w.cast.setSoundSync(-220)
        advanceTimeBy(CastController.VOLUME_SETTLE_MS + 1)
        val lines = w.journal.entries.value.filter { it.detail?.startsWith("sound sync") == true }
        assertEquals(listOf("sound sync \u2212220 ms: applied as far as this stream allows, fully at the next connection"), lines.map { it.detail })
        w.done()
    }

    // A call, the lock screen, a lost TV and the heat (SessionGuards.kt).

    private fun World.pauses() = journal.entries.value.filter { it.step == CastJournal.Step.Pause }.map { "${it.outcome} ${it.detail}" }

    @Test fun aCallPausesThePictureAndItsEndResumesIt() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        advanceTimeBy(10_000)
        w.host.phone.inCall.value = true
        runCurrent()
        var s = w.cast.session.value!!
        assertEquals(SessionStatus.Paused, s.status)
        assertEquals(PauseReason.Call, s.pauseReason)
        assertTrue(capture.pausedNow)
        assertTrue("paused true" in w.conn().calls)
        assertTrue(w.pauses().toString(), w.pauses().any { it.startsWith("Started Call") })
        advanceTimeBy(5_000)
        w.host.phone.inCall.value = false
        runCurrent()
        // The dialer's « Call ended » screen still shows the caller: not yet.
        assertEquals(PauseReason.Call, w.cast.session.value?.pauseReason)
        assertTrue(capture.pausedNow)
        advanceTimeBy(CastController.CALL_END_GRACE_MS)
        runCurrent()
        s = w.cast.session.value!!
        assertEquals(SessionStatus.Live, s.status)
        assertNull(s.pauseReason)
        assertFalse(capture.pausedNow)
        assertEquals(5_000 + CastController.CALL_END_GRACE_MS, s.pausedTotalMs)
        assertEquals(listOf("mirror", "paused true", "paused false"), w.conn().calls)
        assertTrue(w.pauses().any { it.startsWith("Ended Call") })
        w.done()
    }

    @Test fun theUsersPauseOutlastsACall() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.cast.togglePause()
        w.host.phone.inCall.value = true
        runCurrent()
        assertEquals(PauseReason.Call, w.cast.session.value?.pauseReason)
        w.host.phone.inCall.value = false
        advanceTimeBy(CastController.CALL_END_GRACE_MS + 1)
        runCurrent()
        assertEquals(SessionStatus.Paused, w.cast.session.value?.status)
        assertEquals(PauseReason.User, w.cast.session.value?.pauseReason)
        assertTrue(w.host.capture!!.pausedNow)
        // The receiver was told once, not again for the call.
        assertEquals(listOf("mirror", "paused true"), w.conn().calls)
        w.done()
    }

    @Test fun resumingDuringACallLastsUntilTheNextCall() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.host.phone.inCall.value = true
        runCurrent()
        w.cast.togglePause()
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(w.host.capture!!.pausedNow)
        w.host.phone.inCall.value = false
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.host.phone.inCall.value = true
        runCurrent()
        assertEquals(PauseReason.Call, w.cast.session.value?.pauseReason)
        w.done()
    }

    @Test fun theLockScreenPausesAndALockThatStopsTheCaptureSaysSo() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.host.phone.locked.value = true
        runCurrent()
        assertEquals(PauseReason.Locked, w.cast.session.value?.pauseReason)
        assertTrue(w.host.capture!!.pausedNow)
        // Reprendre does not lift it: the lock screen would show on the TV.
        w.cast.togglePause()
        runCurrent()
        assertEquals(PauseReason.Locked, w.cast.session.value?.pauseReason)
        w.host.phone.locked.value = false
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // Android 15 QPR1+: the projection stops as the phone locks.
        w.host.phone.locked.value = true
        w.host.capture!!.ended.value = CastError.CaptureFailed("projection stopped")
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(listOf(R.string.cast_stopped_locked), w.notices())
        w.done()
    }

    @Test fun aLostTvStopsEncodingUntilItIsBack() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        assertTrue(capture.pausedNow)
        assertTrue(w.pauses().any { it.startsWith("Started Lost") })
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(capture.pausedNow)
        assertTrue(w.pauses().any { it.startsWith("Ended Lost") })
        // The new link was not told to pause.
        assertEquals(listOf("mirror"), w.conn().calls)
        w.done()
    }

    @Test fun aLostTvGivenUpStaysQuietThenReconnectsByHandStillPaused() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.cast.togglePause()
        runCurrent()
        proto.behaviour = { CastResult.Err(CastError.Unreachable()) }
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        assertEquals(0, w.cast.session.value?.retry)
        assertTrue(capture.pausedNow)
        // Pause does nothing while lost.
        w.cast.togglePause()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        proto.behaviour = { CastResult.Ok(FakeConnection()) }
        w.cast.reconnect()
        advanceUntilIdle()
        val s = w.cast.session.value!!
        assertEquals(SessionStatus.Paused, s.status)
        assertEquals(PauseReason.User, s.pauseReason)
        assertTrue(capture.pausedNow)
        // The new receiver is told the session is paused.
        assertEquals(listOf("mirror", "paused true"), w.conn().calls)
        w.done()
    }

    @Test fun heatStepsTheQualityDownPausesAndStepsBackUp() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        val heat = w.host.phone.thermal
        heat.value = ThermalGovernor.SEVERE
        runCurrent()
        assertEquals(listOf(1), capture.heatSteps)
        assertEquals(1, w.cast.session.value?.heatStep)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(listOf(1, 2), capture.heatSteps)
        heat.value = ThermalGovernor.CRITICAL
        runCurrent()
        assertEquals(PauseReason.Heat, w.cast.session.value?.pauseReason)
        assertTrue(capture.pausedNow)
        // Reprendre does not lift the heat's pause.
        w.cast.togglePause()
        runCurrent()
        assertEquals(PauseReason.Heat, w.cast.session.value?.pauseReason)
        heat.value = ThermalGovernor.SEVERE
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(capture.pausedNow)
        assertEquals(2, w.cast.session.value?.heatStep)
        // Cooler: one step back up a minute later, the next one a minute after.
        heat.value = ThermalGovernor.MODERATE
        runCurrent()
        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(listOf(1, 2), capture.heatSteps)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(listOf(1, 2, 1), capture.heatSteps)
        advanceUntilIdle()
        assertEquals(listOf(1, 2, 1, 0), capture.heatSteps)
        assertEquals(0, w.cast.session.value?.heatStep)
        val thermal = w.journal.entries.value.filter { it.step == CastJournal.Step.Thermal }
        assertEquals(4, thermal.size)
        assertTrue(w.pauses().any { it.startsWith("Started Heat") } && w.pauses().any { it.startsWith("Ended Heat") })
        w.done()
    }

    @Test fun aCallModeThatFlickersDoesNotShowTheCall() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.host.phone.inCall.value = true
        runCurrent()
        // Ringing, then the normal mode for a moment, then the call: the picture never resumes in between.
        w.host.phone.inCall.value = false
        runCurrent()
        advanceTimeBy(500)
        w.host.phone.inCall.value = true
        runCurrent()
        advanceTimeBy(CastController.CALL_END_GRACE_MS * 2)
        runCurrent()
        assertEquals(PauseReason.Call, w.cast.session.value?.pauseReason)
        assertEquals(listOf("pause"), capture.ops)
        assertEquals(listOf("mirror", "paused true"), w.conn().calls)
        w.done()
    }

    @Test fun aHeatStepWaitsForThePictureToRunAgain() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.cast.togglePause()
        runCurrent()
        // Paused: a new encoder would get no frame, so the step is not taken on the capture yet.
        w.host.phone.thermal.value = ThermalGovernor.SEVERE
        runCurrent()
        assertEquals(1, w.cast.session.value?.heatStep)
        assertEquals(listOf("pause"), capture.ops)
        // Resumed: the step first, then the frames.
        w.cast.togglePause()
        runCurrent()
        assertEquals(listOf("pause", "heat 1", "resume"), capture.ops)
        // Straight to CRITICAL: paused before the encoder restarts, which waits for the resume.
        w.host.phone.thermal.value = ThermalGovernor.CRITICAL
        runCurrent()
        assertEquals(PauseReason.Heat, w.cast.session.value?.pauseReason)
        assertEquals(listOf("pause", "heat 1", "resume", "pause"), capture.ops)
        w.host.phone.thermal.value = ThermalGovernor.SEVERE
        runCurrent()
        assertEquals(listOf("pause", "heat 1", "resume", "pause", "heat 2", "resume"), capture.ops)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    @Test fun aReceiverThatTakesNothingWhilePausedGetsNothingEncoded() = runTest {
        // Google Cast: nothing is sent while paused, so nothing is encoded.
        val proto = FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(ConnectionCapabilities(framesWhilePaused = false))) })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.cast.togglePause()
        runCurrent()
        // Paused first, then idle; on resume, encoding first, then the pictures, from a key frame.
        assertEquals(listOf("pause", "idle"), capture.encoding)
        val keys = capture.keyFrames
        w.cast.togglePause()
        runCurrent()
        assertEquals(listOf("pause", "idle", "active", "resume"), capture.encoding)
        assertTrue(capture.keyFrames > keys)
        w.done()
    }

    @Test fun aReceiverThatTakesRepeatsWhilePausedKeepsThemButNotWhenLostOrHot() = runTest {
        // AirPlay: the stream goes on while paused (the last picture repeated, silence).
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.cast.togglePause()
        runCurrent()
        assertEquals(listOf("pause"), capture.encoding)
        assertFalse(capture.idleNow)
        // Too hot: nothing at all, even for that receiver.
        w.host.phone.thermal.value = ThermalGovernor.CRITICAL
        runCurrent()
        assertTrue(capture.idleNow)
        w.host.phone.thermal.value = ThermalGovernor.NONE
        runCurrent()
        // Still paused by the user: the repeats again.
        assertFalse(capture.idleNow)
        assertTrue(capture.pausedNow)
        w.cast.togglePause()
        runCurrent()
        // Lost: nothing is encoded until the TV is back; it starts again for the new link.
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        assertTrue(capture.idleNow && capture.pausedNow)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(capture.idleNow || capture.pausedNow)
        assertEquals(listOf("pause", "idle", "active", "resume", "pause", "idle", "active", "resume"), capture.encoding)
        w.done()
    }

    @Test fun aLostTvReconnectsWithTheEncoderRunningWhileAPauseHolds() = runTest {
        // Google Cast, paused by the user, then lost: the new link waits for a first frame, so the encoder runs while
        // it starts; once it is up, the pause holds again and nothing is encoded.
        val proto = FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(ConnectionCapabilities(framesWhilePaused = false))) })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.cast.togglePause()
        runCurrent()
        var idleWhileStarting: Boolean? = null
        proto.behaviour = { CastResult.Ok(FakeConnection(ConnectionCapabilities(framesWhilePaused = false), onMirror = { idleWhileStarting = capture.idleNow })) }
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertEquals(false, idleWhileStarting)
        assertEquals(SessionStatus.Paused, w.cast.session.value?.status)
        assertTrue(capture.idleNow && capture.pausedNow)
        assertEquals(listOf("mirror", "paused true"), w.conn().calls)
        w.done()
    }

    @Test fun aHiddenSharedAppPausesUntilItIsBack() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        capture.contentHidden.value = true
        runCurrent()
        val s = w.cast.session.value!!
        assertEquals(SessionStatus.Paused, s.status)
        assertEquals(PauseReason.Hidden, s.pauseReason)
        assertTrue(capture.pausedNow)
        assertEquals(listOf("mirror", "paused true"), w.conn().calls)
        assertTrue(w.pauses().any { it.startsWith("Started Hidden") })
        // The lock screen says more than the hidden app.
        w.host.phone.locked.value = true
        runCurrent()
        assertEquals(PauseReason.Locked, w.cast.session.value?.pauseReason)
        w.host.phone.locked.value = false
        runCurrent()
        assertEquals(PauseReason.Hidden, w.cast.session.value?.pauseReason)
        val keys = capture.keyFrames
        capture.contentHidden.value = false
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(capture.pausedNow)
        assertTrue(capture.keyFrames > keys)
        assertEquals(listOf("mirror", "paused true", "paused false"), w.conn().calls)
        w.done()
    }

    @Test fun thePreviewIsFollowedOnlyWhileShown() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        assertEquals(0, capture.preview.subscriptionCount.value)
        val page = w.scope.launch { w.cast.preview.collect {} }
        runCurrent()
        assertEquals(1, capture.preview.subscriptionCount.value)
        page.cancel()
        runCurrent()
        assertEquals(0, capture.preview.subscriptionCount.value)
        w.done()
    }

    // The TV card (features 5 and 10).

    private val castLike = ConnectionCapabilities(framesWhilePaused = false)

    /** A session through [caps] whose capture draws the TV card; its connection's pauses go into the capture's trace. */
    private fun TestScope.cardWorld(caps: ConnectionCapabilities): Pair<World, FakeCapture> {
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(caps)) }))
        w.host.cards = true
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.conn().trace = capture.trace
        capture.trace.clear()
        return w to capture
    }

    @Test fun aPauseOnACastLinkShowsTheCardThenStopsEncoding() = runTest {
        val (w, capture) = cardWorld(castLike)
        assertEquals(true, w.cast.session.value?.tvCard)
        w.cast.togglePause()
        advanceUntilIdle()
        // The screen stops, the card is drawn and encoded, the receiver has it, then nothing is encoded.
        assertEquals(listOf("pause", "card Paused", "receiver true 5000", "idle"), capture.trace)
        capture.trace.clear()
        w.cast.togglePause()
        advanceUntilIdle()
        // Encoding first, the card off, the screen, a key frame, the receiver.
        assertEquals(listOf("active", "card null", "resume", "key", "receiver false"), capture.trace)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    @Test fun aResumeWhileTheReceiverTakesTheCardCancelsThePause() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.conn().pauseGate = CompletableDeferred()
        w.cast.togglePause()
        runCurrent()
        assertEquals(listOf("pause", "card Paused", "receiver true 5000"), capture.trace)
        w.cast.togglePause()
        advanceUntilIdle()
        // Never idle: the card's job was cancelled, the receiver told to resume.
        assertFalse("idle" in capture.trace)
        assertFalse(capture.idleNow || capture.pausedNow)
        assertEquals(listOf("card null", "resume", "key", "receiver false"), capture.trace.drop(3))
        w.done()
    }

    @Test fun aReceiverThatTakesRepeatsKeepsTheCardComing() = runTest {
        // AirPlay: the card, and the stream goes on (the relay repeats it).
        val (w, capture) = cardWorld(ConnectionCapabilities())
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals(listOf("pause", "card Paused", "receiver true 5000"), capture.trace)
        assertFalse(capture.idleNow)
        w.done()
    }

    @Test fun theHeatShowsItsCardThenStopsEncodingOnBothKinds() = runTest {
        for (caps in listOf(castLike, ConnectionCapabilities())) {
            val (w, capture) = cardWorld(caps)
            w.host.phone.thermal.value = ThermalGovernor.CRITICAL
            advanceUntilIdle()
            val card = capture.trace.indexOf("card Heat")
            assertTrue(capture.trace.toString(), card >= 0 && capture.trace.indexOf("idle") > card)
            assertTrue(capture.idleNow)
            w.done()
        }
    }

    @Test fun aLostTvGetsNoCardAndTheNewLinkGetsItAgain() = runTest {
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(castLike)) }))
        w.host.cards = true
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        // Lost while live: no card.
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        assertFalse(capture.trace.any { it.startsWith("card") })
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // Paused, then lost: the new link gets the card, then its pause.
        w.cast.togglePause()
        advanceUntilIdle()
        val first = w.conn()
        w.proto!!.behaviour = { CastResult.Ok(FakeConnection(castLike).also { it.trace = capture.trace }) }
        capture.trace.clear()
        first.link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertTrue(w.conn() !== first)
        assertEquals(SessionStatus.Paused, w.cast.session.value?.status)
        assertEquals(listOf("mirror", "paused true"), w.conn().calls)
        val card = capture.trace.lastIndexOf("card Paused")
        assertTrue(capture.trace.toString(), card >= 0 && capture.trace.lastIndexOf("receiver true 5000") > card)
        assertTrue(capture.idleNow && capture.pausedNow)
        w.done()
    }

    @Test fun anotherReasonChangesTheCard() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.cast.togglePause()
        advanceUntilIdle()
        capture.trace.clear()
        w.host.phone.locked.value = true
        advanceUntilIdle()
        // The receiver takes the new card's key frame (unpaused for it), then pauses again; nothing encoded after.
        assertEquals(listOf("active", "receiver false", "card Locked", "receiver true 5000", "idle"), capture.trace)
        w.done()
    }

    @Test fun withoutACardThePauseIsAsBefore() = runTest {
        val proto = FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(castLike)) })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        assertEquals(false, w.cast.session.value?.tvCard)
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals(listOf("pause", "idle"), capture.encoding)
        assertFalse(capture.trace.any { it.startsWith("card") })
        w.done()
    }

    @Test fun aPrivateAppHoldsThePauseWithoutNamingItInTheJournal() = runTest {
        val (w, capture) = cardWorld(castLike)
        capture.privateGuard.value = PrivateGuard.Watching
        runCurrent()
        assertEquals(PrivateGuard.Watching, w.cast.session.value?.privateGuard)
        capture.privateApp.value = "Ma Banque"
        capture.privateHidden.value = true
        advanceUntilIdle()
        val s = w.cast.session.value!!
        assertEquals(SessionStatus.Paused, s.status)
        assertEquals(PauseReason.Private, s.pauseReason)
        assertEquals("Ma Banque", s.privateApp)
        assertTrue("card Private" in capture.trace)
        assertTrue(w.pauses().any { it == "Started Private: a private app is in front (whole screen)" })
        assertFalse(w.journal.entries.value.any { (it.detail ?: "").contains("Banque") })
        // No Pause / Resume for it, and the user cannot lift it.
        assertFalse(MirrorNotice.of(s, "TV").canToggle)
        w.cast.togglePause()
        runCurrent()
        assertEquals(PauseReason.Private, w.cast.session.value?.pauseReason)
        capture.privateApp.value = null
        advanceUntilIdle()
        // The name goes at once; the pause holds while the TV still shows the card.
        assertNull(w.cast.session.value?.privateApp)
        assertEquals(PauseReason.Private, w.cast.session.value?.pauseReason)
        capture.privateHidden.value = false
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertTrue(w.pauses().any { it == "Ended Private: no private app in front any more" })
        w.done()
    }

    @Test fun theUsersPauseGetsItsCardOnlyOnceThePrivateCardIsGone() = runTest {
        // Paused by the user, then a private app (the Private card), then the app left: while the capture keeps the
        // Private card (its release time), the user's card is not asked for, else its key frame would be the Private
        // card's and a Cast receiver would stay on « Private app hidden » for the whole pause.
        val (w, capture) = cardWorld(castLike)
        w.cast.togglePause()
        advanceUntilIdle()
        capture.privateApp.value = "Ma Banque"
        capture.privateHidden.value = true
        advanceUntilIdle()
        assertEquals(PauseReason.Private, w.cast.session.value?.pauseReason)
        capture.trace.clear()
        capture.privateApp.value = null
        advanceUntilIdle()
        assertFalse(capture.trace.toString(), "card Paused" in capture.trace)
        assertEquals(PauseReason.Private, w.cast.session.value?.pauseReason)
        capture.privateHidden.value = false
        advanceUntilIdle()
        assertEquals(PauseReason.User, w.cast.session.value?.pauseReason)
        val card = capture.trace.indexOf("card Paused")
        assertTrue(capture.trace.toString(), card >= 0 && capture.trace.lastIndexOf("receiver true 5000") > card)
        assertTrue(capture.idleNow)
        w.done()
    }

    @Test fun theSessionLearnsTheCardOnceTheCaptureRuns() = runTest {
        // A capture whose relay comes after the session started (cardsOnTv false at first): the page follows.
        val (w, capture) = cardWorld(castLike)
        capture.cardsNow = false
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals(false, w.cast.session.value?.tvCard)
        w.cast.togglePause()
        advanceUntilIdle()
        capture.cardsNow = true
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals(true, w.cast.session.value?.tvCard)
        w.done()
    }

    @Test fun aCardNotEncodedInTimeIsJournalledAndThePauseStillHolds() = runTest {
        val (w, capture) = cardWorld(castLike)
        capture.cardPts = null
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals(listOf("pause", "card Paused", "receiver true", "idle"), capture.trace)
        assertTrue(w.journal.entries.value.any {
            it.step == CastJournal.Step.Pause && it.outcome == CastJournal.Outcome.Failed && it.detail!!.contains("not encoded in time")
        })
        w.done()
    }

    // Two TVs at once (feature 23).

    private val kitchen = Device(
        "kitchen", "TV de la cuisine", DeviceKind.Tv,
        listOf(Endpoint(Protocol.GoogleCast, "192.168.1.21", 8009, setOf(Capability.Mirror))),
    )
    private val third = Device(
        "office", "Bureau", DeviceKind.Tv,
        listOf(Endpoint(Protocol.GoogleCast, "192.168.1.22", 8009, setOf(Capability.Mirror))),
    )

    /** A session on [tv] then [kitchen] added, both live. */
    private fun TestScope.twoTvs(w: World, second: Device = kitchen): FakeCapture {
        w.mirror()
        advanceUntilIdle()
        assertEquals(CastController.AddResult.Started, w.cast.addTv(second, null))
        advanceUntilIdle()
        assertEquals(listOf(TvLinkState.Live, TvLinkState.Live), w.cast.session.value!!.tvs.map { it.link })
        return w.host.capture!!
    }

    @Test fun aSecondTvConnectsWithoutConsentNorTheConnectingPage() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        assertEquals(CastController.AddResult.Started, w.cast.addTv(kitchen, null))
        runCurrent()
        val s = w.cast.session.value!!
        assertEquals(listOf("tv", "kitchen"), s.tvs.map { it.deviceId })
        advanceUntilIdle()
        val tvs = w.cast.session.value!!.tvs
        assertEquals(TvLinkState.Live, tvs[1].link)
        assertEquals(Protocol.GoogleCast, tvs[1].protocol)
        assertEquals(ProtocolOrigin.Recommended, tvs[1].origin)
        // One consent, one capture, no « Connexion en cours » for it.
        assertEquals(1, w.host.prepared)
        assertEquals(1, w.host.captures.size)
        assertNull(w.cast.requests.value)
        assertFalse(CastController.Event.ShowConnecting("kitchen") in w.events)
        assertNull(w.cast.connect.value)
        val capture = w.host.capture!!
        assertEquals(listOf("tv", "kitchen"), capture.tapNames)
        // The second TV mirrors its own view of the capture.
        assertTrue(w.proto!!.connections[1].mirroring === capture.fakeTaps.single())
        assertEquals("tv", w.cast.session.value!!.deviceId)
        assertTrue(w.journal.entries.value.any { it.detail?.startsWith("second TV: ") == true })
        w.done()
    }

    @Test fun theSecondTvTriesThePickedProtocolThenTheRanking() = runTest {
        val airplay = FakeProtocol(Protocol.AirPlay, behaviour = { CastResult.Err(CastError.Refused("busy")) })
        val w = World(this, FakeProtocol(), others = listOf(airplay))
        val both = kitchen.copy(endpoints = kitchen.endpoints + Endpoint(Protocol.AirPlay, "192.168.1.21", 7000, setOf(Capability.Mirror)))
        w.mirror()
        advanceUntilIdle()
        assertEquals(CastController.AddResult.Started, w.cast.addTv(both, Protocol.AirPlay))
        // Its row names the protocol tried first.
        assertEquals(Protocol.AirPlay, w.cast.session.value!!.tvs[1].protocol)
        advanceUntilIdle()
        val tv = w.cast.session.value!!.tvs[1]
        assertEquals(TvLinkState.Live, tv.link)
        assertEquals(Protocol.GoogleCast, tv.protocol)
        assertEquals(ProtocolOrigin.Fallback(Protocol.AirPlay), tv.origin)
        assertEquals(1, airplay.connects)
        val lines = w.journal.entries.value.filter { it.device == "TV de la cuisine" }.mapNotNull { it.detail }
        assertTrue(lines.toString(), lines.any { it.startsWith("preferred by the user (recommended: GoogleCast)") })
        assertTrue(w.journal.entries.value.any { it.step == CastJournal.Step.Fallback && it.device == "TV de la cuisine" })
        w.done()
    }

    @Test fun aSecondTvThatCannotBeReachedLeavesTheFirstAlone() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        proto.behaviour = { CastResult.Err(CastError.Unreachable("no answer")) }
        assertEquals(CastController.AddResult.Started, w.cast.addTv(kitchen, null))
        advanceUntilIdle()
        val s = w.cast.session.value!!
        assertEquals(listOf("tv"), s.tvs.map { it.deviceId })
        assertEquals(SessionStatus.Live, s.status)
        val n = w.events.filterIsInstance<CastController.Event.Notice>().last()
        assertEquals(CastController.Event.Notice(R.string.session_add_failed, listOf("TV de la cuisine"), R.string.cast_error_unreachable), n)
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertEquals(1, w.host.capture!!.untapped.size)
        assertFalse("close" in w.proto!!.connections[0].calls)
        w.done()
    }

    @Test fun addingIsRefusedWhenItCannotWork() = runTest {
        val w = World(this)
        assertEquals(CastController.AddResult.NoSession, w.cast.addTv(kitchen, null))
        twoTvs(w)
        assertEquals(CastController.AddResult.Full, w.cast.addTv(third, null))
        w.cast.removeTv("kitchen")
        advanceUntilIdle()
        assertEquals(CastController.AddResult.AlreadyOn, w.cast.addTv(tv, null))
        val miracast = Device("mc", "Écran Miracast", DeviceKind.Tv, listOf(Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror))))
        assertEquals(CastController.AddResult.NotReceivable, w.cast.addTv(miracast, null))
        // Paused, and this capture cannot draw the card: the new TV would get no picture.
        w.cast.togglePause()
        runCurrent()
        assertEquals(CastController.AddResult.Paused, w.cast.addTv(kitchen, null))
        w.cast.togglePause()
        runCurrent()
        w.host.phone.thermal.value = ThermalGovernor.CRITICAL
        runCurrent()
        assertEquals(CastController.AddResult.TooHot, w.cast.addTv(kitchen, null))
        assertEquals(1, w.cast.session.value!!.tvs.size)
        w.done()
    }

    @Test fun aTvAddedDuringAHiddenSingleAppPauseGetsTheCard() = runTest {
        val (w, capture) = cardWorld(castLike)
        capture.contentHidden.value = true
        advanceUntilIdle()
        assertTrue(capture.idleNow)
        capture.encoding.clear()
        assertEquals(CastController.AddResult.Started, w.cast.addTv(kitchen, null))
        advanceUntilIdle()
        // The encoder ran again for the new TV's first pictures (the card), then stopped once both had it.
        assertEquals(listOf("active", "idle"), capture.encoding)
        val added = w.proto!!.connections[1]
        assertEquals(listOf("mirror", "paused true"), added.calls)
        assertEquals(listOf<Long?>(5_000), added.pausedAt)
        assertTrue(capture.trace.toString(), capture.trace.lastIndexOf("card Hidden") > capture.trace.indexOf("card Hidden"))
        // Both have the card and take nothing while paused: nothing is encoded again.
        assertTrue(capture.idleNow)
        assertEquals(SessionStatus.Paused, w.cast.session.value?.status)
        w.done()
    }

    @Test fun aPauseReachesBothTvs() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.cast.addTv(kitchen, null)
        advanceUntilIdle()
        val (a, b) = w.proto!!.connections
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals(listOf<Long?>(5_000), a.pausedAt)
        assertEquals(listOf<Long?>(5_000), b.pausedAt)
        assertEquals(1, capture.trace.count { it == "card Paused" })
        w.cast.togglePause()
        advanceUntilIdle()
        assertEquals("paused false", a.calls.last())
        assertEquals("paused false", b.calls.last())
        assertFalse(capture.idleNow || capture.pausedNow)
        w.done()
    }

    @Test fun idleOnlyOnceEveryTvTakesNothingAndHasTheCard() = runTest {
        // Google Cast and an AirPlay-like TV: the AirPlay one takes the card's repeats, so encoding goes on.
        val airplay = FakeProtocol(Protocol.AirPlay, behaviour = { CastResult.Ok(FakeConnection(ConnectionCapabilities(), Protocol.AirPlay)) })
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(castLike)) }), others = listOf(airplay))
        w.host.cards = true
        w.mirror()
        advanceUntilIdle()
        val ap = Device("ap", "Philips", DeviceKind.Tv, listOf(Endpoint(Protocol.AirPlay, "192.168.1.30", 7000, setOf(Capability.Mirror))))
        w.cast.addTv(ap, null)
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.cast.togglePause()
        advanceUntilIdle()
        assertTrue(capture.pausedNow)
        assertFalse(capture.idleNow)
        w.cast.togglePause()
        advanceUntilIdle()
        // Two Cast-like TVs: idle only once both acknowledged the card.
        w.cast.removeTv("ap")
        advanceUntilIdle()
        w.cast.addTv(kitchen, null)
        advanceUntilIdle()
        val slow = w.proto!!.connections.last()
        slow.pauseGate = CompletableDeferred()
        w.cast.togglePause()
        advanceUntilIdle()
        assertFalse(capture.idleNow)
        slow.pauseGate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(capture.idleNow)
        w.done()
    }

    @Test fun oneLostTvLeavesTheOtherStreaming() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        val capture = twoTvs(w)
        val (a, b) = proto.connections.toList()
        proto.behaviour = { CastResult.Err(CastError.Unreachable()) }
        a.link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        var s = w.cast.session.value!!
        assertEquals(SessionStatus.Live, s.status)
        assertEquals(TvLinkState.Lost, s.tvs[0].link)
        assertEquals(1, s.tvs[0].retry)
        assertEquals(TvLinkState.Live, s.tvs[1].link)
        assertFalse(capture.pausedNow || capture.idleNow)
        advanceUntilIdle()
        s = w.cast.session.value!!
        assertEquals(0, s.tvs[0].retry)
        assertEquals(SessionStatus.Live, s.status)
        // Both lost: the session is, and nothing is encoded.
        b.link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        assertTrue(capture.idleNow && capture.pausedNow)
        w.done()
    }

    @Test fun aTvBackDuringAPauseAloneGetsTheCardAgain() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.cast.addTv(kitchen, null)
        advanceUntilIdle()
        w.cast.togglePause()
        advanceUntilIdle()
        val (a, b) = w.proto!!.connections.toList()
        val bCalls = b.calls.toList()
        a.link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        val back = w.proto.connections.last()
        assertTrue(back !== a)
        assertEquals(listOf("mirror", "paused true"), back.calls)
        assertEquals(listOf<Long?>(5_000), back.pausedAt)
        // The other TV was not told anything again.
        assertEquals(bCalls, b.calls)
        assertEquals(SessionStatus.Paused, w.cast.session.value?.status)
        assertTrue(capture.idleNow)
        w.done()
    }

    @Test fun reconnectingOneTvOrEveryLostOne() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        twoTvs(w)
        val (a, b) = proto.connections.toList()
        proto.behaviour = { CastResult.Err(CastError.Unreachable()) }
        a.link.value = LinkState.Lost(CastError.LinkLost())
        b.link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        proto.behaviour = { CastResult.Ok(FakeConnection()) }
        w.cast.reconnectTv("kitchen")
        advanceUntilIdle()
        var s = w.cast.session.value!!
        assertEquals(listOf(TvLinkState.Lost, TvLinkState.Live), s.tvs.map { it.link })
        assertEquals(SessionStatus.Live, s.status)
        w.cast.reconnect()
        advanceUntilIdle()
        s = w.cast.session.value!!
        assertEquals(listOf(TvLinkState.Live, TvLinkState.Live), s.tvs.map { it.link })
        w.done()
    }

    @Test fun removingTheFirstTvPromotesTheSecond() = runTest {
        val airplay = FakeProtocol(Protocol.AirPlay, behaviour = { CastResult.Ok(FakeConnection(ConnectionCapabilities(), Protocol.AirPlay)) })
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(castLike)) }), others = listOf(airplay))
        w.host.cards = true
        val ap = Device("ap", "Philips", DeviceKind.Tv, listOf(Endpoint(Protocol.AirPlay, "192.168.1.30", 7000, setOf(Capability.Mirror))))
        w.mirror(ap)
        advanceUntilIdle()
        w.cast.addTv(kitchen, null)
        advanceUntilIdle()
        val capture = w.host.capture!!
        w.cast.togglePause()
        advanceUntilIdle()
        assertFalse(capture.idleNow)
        w.cast.removeTv("ap")
        advanceUntilIdle()
        val s = w.cast.session.value!!
        assertEquals(listOf("kitchen"), s.tvs.map { it.deviceId })
        assertEquals("kitchen", s.deviceId)
        assertEquals(Protocol.GoogleCast, s.protocol)
        assertTrue(capture in capture.untapped)
        assertTrue("close" in airplay.connections.single().calls)
        assertFalse("close" in w.proto!!.connections.single().calls)
        // The Cast TV left alone has the card and takes nothing while paused: nothing is encoded now.
        assertTrue(capture.idleNow)
        assertTrue(w.journal.entries.value.any { it.detail?.startsWith("removed by the user") == true })
        w.done()
    }

    @Test fun removingTheLastTvEndsTheSession() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        w.cast.removeTv("tv")
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(1, w.host.stopped)
        w.done()
    }

    @Test fun aTvThatEndsTheCastOnItsSideLeavesAlone() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        twoTvs(w)
        proto.connections[1].link.value = LinkState.Closed
        advanceUntilIdle()
        val s = w.cast.session.value!!
        assertEquals(listOf("tv"), s.tvs.map { it.deviceId })
        assertEquals(CastController.Event.Notice(R.string.session_tv_ended_by_tv, listOf("TV de la cuisine")), w.events.filterIsInstance<CastController.Event.Notice>().last())
        // The last one ends the session as before.
        proto.connections[0].link.value = LinkState.Closed
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(R.string.cast_ended_by_tv, w.notices().last())
        w.done()
    }

    @Test fun theVolumeKeysMoveBothTvsFromTheirOwnLevels() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        w.host.settings = AppSettings(soundOnTv = true)
        twoTvs(w)
        val (a, b) = proto.connections.toList()
        a.tvVolume.value = TvVolume(0.5)
        b.tvVolume.value = TvVolume(0.2)
        advanceUntilIdle()
        // The panel shows the first TV's.
        assertEquals(TvVolume(0.5), w.cast.tvVolume.value)
        w.cast.adjustTvVolume(1)
        runCurrent()
        assertEquals(0.55, a.volumes.last(), 1e-9)
        assertEquals(0.25, b.volumes.last(), 1e-9)
        // The slider: the first to 15 steps (from 11), the other by as many (5 + 4), within its range.
        w.cast.setTvVolumeSteps(15)
        runCurrent()
        assertEquals(0.75, a.volumes.last(), 1e-9)
        assertEquals(0.45, b.volumes.last(), 1e-9)
        w.cast.setTvVolumeSteps(20)
        runCurrent()
        assertEquals(1.0, a.volumes.last(), 1e-9)
        assertEquals(0.7, b.volumes.last(), 1e-9)
        advanceTimeBy(CastController.VOLUME_SETTLE_MS + 1)
        assertEquals(2, w.journal.entries.value.count { it.detail?.startsWith("TV volume ") == true })
        // Paused: the keys are the phone's.
        w.cast.togglePause()
        advanceUntilIdle()
        assertNull(w.cast.tvVolume.value)
        w.done()
    }

    @Test fun cancellingTheSecondTvsCodeCancelsOnlyTheAddition() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        proto.behaviour = { ctx ->
            val code = ctx.requestPin(1)
            if (code == null) CastResult.Err(CastError.PairingCancelled) else CastResult.Ok(FakeConnection())
        }
        w.cast.addTv(kitchen, null)
        runCurrent()
        assertTrue(CastController.Event.ShowPin("kitchen") in w.events)
        assertEquals("kitchen", w.cast.pin.value?.deviceId)
        w.events.clear()
        w.cast.cancelConnect()
        advanceUntilIdle()
        val s = w.cast.session.value!!
        assertEquals(listOf("tv"), s.tvs.map { it.deviceId })
        assertEquals(SessionStatus.Live, s.status)
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertFalse(CastController.Event.SessionEnded in w.events)
        assertTrue(w.notices().isEmpty())
        assertNull(w.cast.pin.value)
        w.done()
    }

    @Test fun stopEndsBothTvsAndTheCaptureOnce() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        twoTvs(w)
        w.cast.stopSession()
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertEquals(1, w.host.stopped)
        proto.connections.forEach { assertTrue(it.calls.toString(), "stopMirroring" in it.calls && "close" in it.calls) }
        w.done()
    }

    @Test fun theSoundSyncGoesToBothTvs() = runTest {
        val proto = FakeProtocol()
        val w = World(this, proto)
        twoTvs(w)
        val (a, b) = proto.connections.toList()
        b.syncAnswer = com.allcast.model.SyncApply.Unsupported
        w.cast.setSoundSync(40)
        runCurrent()
        assertEquals(40, a.syncs.last())
        assertEquals(40, b.syncs.last())
        val tvs = w.cast.session.value!!.tvs
        assertEquals(com.allcast.model.SyncApply.Live, tvs[0].soundSync)
        assertEquals(com.allcast.model.SyncApply.Unsupported, tvs[1].soundSync)
        w.done()
    }

    @Test fun theCastHoldsBothDevices() = runTest {
        val w = World(this)
        twoTvs(w)
        assertEquals(kitchen, w.cast.castDevice("kitchen"))
        assertEquals(tv, w.cast.castDevice("tv"))
        w.done()
    }

    @Test fun aPrivateAppHidesTheScreenOnBothTvs() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.cast.addTv(kitchen, null)
        advanceUntilIdle()
        capture.privateApp.value = "Ma Banque"
        capture.privateHidden.value = true
        advanceUntilIdle()
        assertEquals(PauseReason.Private, w.cast.session.value?.pauseReason)
        w.proto!!.connections.forEach { assertEquals(listOf<Long?>(5_000), it.pausedAt) }
        assertTrue(capture.idleNow)
        w.done()
    }


    // Review of the two TVs.

    @Test fun nothingIdlesWhileASecondTvIsBeingAdded() = runTest {
        val gate = CompletableDeferred<Unit>()
        var connects = 0
        val w = World(this, FakeProtocol(behaviour = {
            if (++connects == 2) gate.await()
            CastResult.Ok(FakeConnection(castLike))
        }))
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        assertEquals(CastController.AddResult.Started, w.cast.addTv(kitchen, null))
        runCurrent()
        // Paused while the second TV connects: the first takes nothing while paused, but the new one needs pictures.
        w.cast.togglePause()
        runCurrent()
        assertTrue(capture.pausedNow)
        assertFalse(capture.idleNow)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(TvLinkState.Live, TvLinkState.Live), w.cast.session.value!!.tvs.map { it.link })
        // Both in and both take nothing while paused: nothing is encoded now.
        assertTrue(capture.idleNow)
        w.done()
    }

    @Test fun anAdditionCancelledBeforeItRunsStillLeaves() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        assertEquals(CastController.AddResult.Started, w.cast.addTv(kitchen, null))
        // × at once, before the addition's coroutine ran.
        w.cast.removeTv("kitchen")
        advanceUntilIdle()
        val s = w.cast.session.value!!
        assertEquals(listOf("tv"), s.tvs.map { it.deviceId })
        assertEquals(SessionStatus.Live, s.status)
        assertEquals(CastController.AddResult.Started, w.cast.addTv(kitchen, null))
        advanceUntilIdle()
        assertEquals(listOf(TvLinkState.Live, TvLinkState.Live), w.cast.session.value!!.tvs.map { it.link })
        w.done()
    }

    @Test fun anAdditionEndedWithItsSessionSaysNothingAfterIt() = runTest {
        val gate = CompletableDeferred<Unit>()
        var connects = 0
        val w = World(this, FakeProtocol(behaviour = {
            if (++connects == 2) gate.await()
            CastResult.Ok(FakeConnection())
        }))
        w.mirror()
        advanceUntilIdle()
        w.cast.addTv(kitchen, null)
        runCurrent()
        w.events.clear()
        w.cast.stopSession()
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        val after = w.events.dropWhile { it != CastController.Event.SessionEnded }.drop(1)
        // A next cast's « Connexion en cours » or code screen would be closed by a late LeaveCastFlow.
        assertFalse(after.toString(), CastController.Event.LeaveCastFlow in after)
        assertTrue(w.notices().isEmpty())
        w.done()
    }
}
