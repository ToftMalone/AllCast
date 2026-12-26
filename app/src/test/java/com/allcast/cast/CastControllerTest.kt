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
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.PauseReason
import com.allcast.model.PhotoScene
import com.allcast.model.PrivateGuard
import com.allcast.model.TvCard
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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

    /** The photos and videos of a cast: what the controller asked, in the capture's own trace. */
    internal class FakeRemote(val trace: MutableList<String>) : MediaRemote {
        override val state = MutableStateFlow(MediaOnTv())
        /** The capture's thread is busy (it closes a video): what is asked waits here instead of showing at once. */
        var late: MutableList<MediaItem>? = null
        override fun show(item: MediaItem) {
            trace += "show ${item.id}"
            late?.let { it += item } ?: run { state.value = state.value.copy(item = item) }
        }
        /** What was to be read in advance last. */
        var prepared: List<MediaItem>? = null
        override fun prepare(items: List<MediaItem>) { prepared = items }
        override fun togglePlay() { trace += "toggle" }
        override fun play() { trace += "play" }
        override fun seekTo(ms: Long) { trace += "seek $ms" }
        override val photo = MutableStateFlow<PhotoOnTv?>(null)
        /** What was asked of the photo on the TV: null is the plain photo. */
        val scenes = ArrayList<PhotoScene?>()
        override fun showPhotoAs(scene: PhotoScene?) { scenes += scene }
        var heldNow = false
        override fun setHeld(held: Boolean) {
            if (held != heldNow) trace += if (held) "held" else "free"
            heldNow = held
        }
    }

    internal class FakeCapture(cards: Boolean = false, withMedia: Boolean = false) : CaptureHandle {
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
        var testRemote: TestRemote? = null
        override val test: TestRemote? get() = testRemote
        val remote = if (withMedia) FakeRemote(trace) else null
        override val media: MediaRemote? get() = remote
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
        override fun setBitrateShare(share: Double) = Unit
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
    }

    /** The steps of « Tester ma TV » over a made-up link: [at] gives a second's figures at a rung. */
    internal class FakeTestRemote(
        override val plan: TestPlan? = TestPlan(
            listOf(com.allcast.capture.QualityPolicy.Rung(720, 30), com.allcast.capture.QualityPolicy.Rung(1080, 30), com.allcast.capture.QualityPolicy.Rung(1080, 60)),
            adaptive = true, agreed = VideoMode(1920, 1080, 60), maxLines = 1080,
        ),
        private val at: (com.allcast.capture.QualityPolicy.Rung) -> TestReading = ::good,
    ) : TestRemote {
        val steps = ArrayList<com.allcast.capture.QualityPolicy.Rung>()
        private var rung = plan!!.ladder.first()
        private var reads = 0
        override suspend fun step(rung: com.allcast.capture.QualityPolicy.Rung): Boolean { steps += rung; this.rung = rung; return true }
        override fun read() = at(rung).let { it.copy(healths = if (it.health == null) 0 else ++reads, rung = rung) }

        companion object {
            fun good(r: com.allcast.capture.QualityPolicy.Rung) =
                TestReading(LinkHealth(lossFraction = 0, rttMs = 8, playoutDelayMs = 400), stats = CaptureStats(fps = r.fps, bitrate = r.lines * r.fps * 130))
        }
    }

    /** The phone's call, lock and heat, set by the test. */
    internal class FakePhone : PhoneSignals {
        override val inCall = MutableStateFlow(false)
        override val locked = MutableStateFlow(false)
        override val thermal = MutableStateFlow(ThermalGovernor.NONE)
        override fun lockedNow() = locked.value
    }

    internal class FakeHost(val clock: () -> Long) : CastHost {
        override val android: Context get() = error("no Android here")
        /** Time the phone spent asleep: the clock counts it, delay() does not. */
        var asleep = 0L
        override fun now() = clock() + asleep
        override val phone = FakePhone()
        /** The phone on its Wi-Fi or not (null: this host cannot tell, as in most tests), and how many follow it now. */
        val wifi = MutableStateFlow<Boolean?>(null)
        var wifiFollowers = 0
        override fun phoneOnLan(peer: String?): Flow<Boolean> =
            if (wifi.value == null) emptyFlow()
            else wifi.filterNotNull().onStart { wifiFollowers++ }.onCompletion { wifiFollowers-- }
        var settings = AppSettings(soundOnTv = false)
        override suspend fun settings() = settings
        override val localAddress = "192.168.1.10"
        /** The Wi-Fi network the connections go through (null: unknown, as in most tests). */
        var net: CastNetwork? = null
        override fun network(peer: String?): CastNetwork? = net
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
        /** Every call, in order: "prepare", "start", "stop <index of the capture, or null>". */
        val calls = ArrayList<String>()
        override fun prepareCapture() { prepared++; calls += "prepare" }
        /** As MirrorService: one projection at a time, the new one closes the one before. */
        override suspend fun startCapture(grant: ProjectionGrant, source: ScreenSource, soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> {
            calls += "start"
            capture?.close()
            return CastResult.Ok(FakeCapture(cards).also { capture = it; captures += it; it.sound = soundOnTv })
        }
        /** What startMedia answers instead of a capture. */
        var mediaError: CastError? = null
        override suspend fun startMedia(soundOnTv: Boolean, quality: Quality): CastResult<CaptureHandle> {
            calls += "media"
            capture?.close()
            mediaError?.let { return CastResult.Err(it) }
            return CastResult.Ok(FakeCapture(cards, withMedia = true).also { capture = it; captures += it; it.sound = soundOnTv })
        }
        /** What « Tester ma TV » finds: a link and a phone that hold everything, unless a test sets it otherwise. */
        var tvTest: () -> TestRemote = { FakeTestRemote() }
        override suspend fun startTest(quality: Quality): CastResult<CaptureHandle> {
            calls += "test"
            capture?.close()
            return CastResult.Ok(FakeCapture().also { it.testRemote = tvTest(); capture = it; captures += it })
        }
        override fun stopCapture(capture: CaptureHandle?) {
            stopped++
            stoppedCaptures += capture
            calls += "stop ${captures.indexOf(capture).takeIf { it >= 0 }}"
            (capture as? FakeCapture)?.close()
        }
    }

    internal class FakeConnection(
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
        /** The receiver's identity (its TLS certificate's hash for Google Cast). */
        override val peerIdentity: String? = null,
        /** The device key the receiver proved (Google Cast's deviceauth). */
        override val deviceIdentity: String? = null,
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
        override suspend fun setMirrorPaused(paused: Boolean, card: PauseCard?): CastResult<Unit> {
            calls += "paused $paused"
            trace?.add("receiver $paused" + (card?.let { " " + (it.keyFrameUs?.toString() ?: "card") } ?: ""))
            if (paused && card != null) pauseGate?.await()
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
    internal class FakeProtocol(
        override val protocol: Protocol = Protocol.GoogleCast,
        var behaviour: suspend (CastContext) -> CastResult<CastConnection> = { ctx ->
            ctx.progress(ConnectStep.Encrypted)
            CastResult.Ok(FakeConnection())
        },
    ) : CastProtocol {
        val connections = ArrayList<FakeConnection>()
        val endpoints = ArrayList<Endpoint>()
        var connects = 0
        /** What the TV answers when asked whether it is in use, and how many times it was. */
        var inUse: suspend () -> TvAnswer = { TvAnswer.Silent }
        var asked = 0
        override suspend fun inUse(endpoint: Endpoint, network: CastNetwork?): TvAnswer { asked++; return inUse() }
        override var asksBeforeTakingOver = false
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

        /** Starts a cast of photos and videos (nothing is asked). */
        fun media(device: Device = tv) {
            assertTrue(cast.startMirroring(device, ScreenSource.Media))
            assertNull(cast.requests.value)
            test.runCurrent()
        }

        fun remote() = host.capture!!.remote!!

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
            ctx.progress(ConnectStep.Encrypted)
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

    /** A TV that starts Google's receiver: a connection cut short stops it, [undo], before it ends. */
    private fun launching(undo: suspend () -> Unit): suspend (CastContext) -> CastResult<CastConnection> = {
        try { awaitCancellation() } finally { withContext(NonCancellable) { undo() } }
    }

    @Test fun aCancelledConnectionIsUndoneOnTheTvBeforeANewCast() = runTest {
        var undone = false
        val proto = FakeProtocol(behaviour = launching { delay(2_000); undone = true })
        val w = World(this, proto)
        w.mirror()
        w.cast.cancelConnect()
        runCurrent()
        // At once for the user and the phone, while the TV is still told.
        assertNull(w.cast.connect.value)
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertTrue(w.host.captures.single().closed)
        assertFalse(undone)
        // Cast again at once: the consent is asked, but the late stop must not reach the new session's receiver.
        proto.behaviour = { CastResult.Ok(FakeConnection()) }
        w.mirror()
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(1, proto.connects)
        advanceTimeBy(1)
        advanceUntilIdle()
        assertTrue(undone)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(2, proto.connects)
        w.done()
    }

    @Test fun aCancelledConnectionThatHangsOnlyDelaysTheNextCastToThatTv() = runTest {
        val gate = CompletableDeferred<Unit>()
        val proto = FakeProtocol(behaviour = launching { gate.await() })
        val w = World(this, proto)
        w.mirror()
        w.cast.cancelConnect()
        runCurrent()
        assertTrue(w.host.captures.single().closed)
        proto.behaviour = { CastResult.Ok(FakeConnection()) }
        w.mirror()
        assertEquals(1, proto.connects)
        advanceTimeBy(CastController.RELEASE_WAIT_MS + 1)
        runCurrent()
        assertEquals(2, proto.connects)
        gate.complete(Unit)
        w.done()
    }

    @Test fun aCancelledConnectionDoesNotDelayACastToAnotherTv() = runTest {
        val gate = CompletableDeferred<Unit>()
        val proto = FakeProtocol(behaviour = launching { gate.await() })
        val w = World(this, proto)
        w.mirror()
        w.cast.cancelConnect()
        runCurrent()
        proto.behaviour = { CastResult.Ok(FakeConnection()) }
        w.mirror(tv.copy(id = "tv-other"))
        assertEquals(2, proto.connects)
        gate.complete(Unit)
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

    @Test fun aReconnectionInTheOtherModeSaysWhetherItIsDelayed() = runTest {
        // AirPlay: live, back delayed (the TV refused the live screen this time), then live again.
        val delayed = ArrayDeque(listOf(false, true, false))
        val w = World(this, FakeProtocol(behaviour = {
            CastResult.Ok(FakeConnection(ConnectionCapabilities(delayedMirror = delayed.removeFirst())))
        }))
        w.mirror()
        assertEquals(false, w.cast.session.value?.delayed)
        for (now in listOf(true, false)) {
            w.conn().link.value = LinkState.Lost(CastError.LinkLost())
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(SessionStatus.Live, w.cast.session.value?.status)
            assertEquals(now, w.cast.session.value?.delayed)
        }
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

    /**
     * AND-1: a reconnection must meet the receiver the cast's first connection met. Another one answering at the TV's
     * address ends the cast at once (no more attempts, no capture sent there), with a notice saying why.
     */
    @Test fun aReconnectionRequiresTheReceiverOfTheFirstConnection() = runTest {
        val expected = ArrayList<String?>()
        val proto = FakeProtocol(behaviour = { ctx ->
            expected += ctx.expectedPeer
            if (ctx.expectedPeer == null) CastResult.Ok(FakeConnection(peerIdentity = "cert-tv"))
            else CastResult.Err(CastError.ReceiverChanged("not the certificate of the cast's first connection"))
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertEquals(listOf(null, "cert-tv"), expected)
        assertEquals(2, proto.connects)
        assertNull(w.cast.session.value)
        assertTrue(R.string.cast_error_receiver_changed in w.notices())
        assertTrue(w.host.capture!!.closed)
        w.done()
    }

    /**
     * A Google Cast TV that restarted (discovery heard it at another address) may come back with a new certificate:
     * the reconnection no longer requires the first one, pins the one it meets, and the cast goes on.
     */
    @Test fun aRestartedCastTvWithANewCertificateIsReconnected() = runTest {
        val expected = ArrayList<String?>()
        val reconnecting = ArrayList<Boolean>()
        val proto = FakeProtocol(behaviour = { ctx ->
            expected += ctx.expectedPeer
            reconnecting += ctx.reconnecting
            when (ctx.expectedPeer) {
                null -> CastResult.Ok(FakeConnection(peerIdentity = if (expected.size == 1) "cert-tv" else "cert-new"))
                "cert-new" -> CastResult.Ok(FakeConnection(peerIdentity = "cert-new"))
                else -> CastResult.Err(CastError.ReceiverChanged("not the certificate of the cast's first connection"))
            }
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        advanceTimeBy(300)
        w.host.devices.value = listOf(tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "192.168.1.42", 8009, setOf(Capability.Mirror)))))
        runCurrent()
        assertEquals(listOf(null, null), expected)
        assertEquals(listOf(false, true), reconnecting)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // Lost again, no sign of a restart this time: the new certificate is the one required.
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(listOf(null, null, "cert-new"), expected)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    /**
     * A TV that restarted with a new certificate must prove the device key its first connection proved (deviceauth):
     * the reconnection asks for it, and another device (ReceiverChanged) ends the cast.
     */
    @Test fun aRestartedCastTvMustProveTheSameDeviceKey() = runTest {
        val expected = ArrayList<Pair<String?, String?>>()
        val proto = FakeProtocol(behaviour = { ctx ->
            expected += ctx.expectedPeer to ctx.expectedDevice
            when (ctx.expectedDevice) {
                null -> CastResult.Ok(FakeConnection(peerIdentity = "cert-tv", deviceIdentity = "key-tv"))
                else -> CastResult.Err(CastError.ReceiverChanged("deviceauth: another device key"))
            }
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        advanceTimeBy(300)
        w.host.devices.value = listOf(tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "192.168.1.42", 8009, setOf(Capability.Mirror)))))
        advanceUntilIdle()
        assertEquals(listOf<Pair<String?, String?>>(null to null, null to "key-tv"), expected)
        assertNull(w.cast.session.value)
        assertTrue(R.string.cast_error_receiver_changed in w.notices())
        assertTrue(w.journal.entries.value.any { it.detail == "the TV may have restarted: its new certificate is taken, if it proves the device key met before" })
        w.done()
    }

    /** The same device back after a restart: its key proved again, the cast goes on and the new certificate is pinned. */
    @Test fun aRestartedCastTvThatProvesItsKeyGoesOn() = runTest {
        val expected = ArrayList<Pair<String?, String?>>()
        val proto = FakeProtocol(behaviour = { ctx ->
            expected += ctx.expectedPeer to ctx.expectedDevice
            CastResult.Ok(FakeConnection(peerIdentity = if (expected.size == 1) "cert-tv" else "cert-new", deviceIdentity = "key-tv"))
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        advanceTimeBy(300)
        w.host.devices.value = listOf(tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "192.168.1.42", 8009, setOf(Capability.Mirror)))))
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceTimeBy(1_001)
        runCurrent()
        // No restart sign this time: the new certificate is required, no device key asked.
        assertEquals(listOf<Pair<String?, String?>>(null to null, null to "key-tv", "cert-new" to null), expected)
        w.done()
    }

    /**
     * A restarted TV that does not answer the device key challenge in time once (deviceauth unverified: a timeout, not a
     * definite failure) is tried again, and the cast goes on once it proves the same key.
     */
    @Test fun aRestartedCastTvUnverifiedOnceIsTriedAgain() = runTest {
        val expected = ArrayList<Pair<String?, String?>>()
        val proto = FakeProtocol(behaviour = { ctx ->
            expected += ctx.expectedPeer to ctx.expectedDevice
            when {
                ctx.expectedDevice == null -> CastResult.Ok(FakeConnection(peerIdentity = "cert-tv", deviceIdentity = "key-tv"))
                expected.size == 2 -> CastResult.Err(CastError.Timeout("deviceauth unverified after a restart: no answer to the challenge in 5000 ms"))
                else -> CastResult.Ok(FakeConnection(peerIdentity = "cert-new", deviceIdentity = "key-tv"))
            }
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        advanceTimeBy(300)
        w.host.devices.value = listOf(tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "192.168.1.42", 8009, setOf(Capability.Mirror)))))
        runCurrent()
        advanceTimeBy(2_001)
        runCurrent()
        assertEquals(listOf<Pair<String?, String?>>(null to null, null to "key-tv", null to "key-tv"), expected)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertTrue(R.string.cast_error_receiver_changed !in w.notices())
        w.done()
    }

    /** A restarted TV that stays unverified on every attempt: nothing is sent to it, and the journal says why. */
    @Test fun aRestartedCastTvAlwaysUnverifiedIsNotSentTo() = runTest {
        val proto = FakeProtocol(behaviour = { ctx ->
            if (ctx.expectedDevice == null) CastResult.Ok(FakeConnection(peerIdentity = "cert-tv", deviceIdentity = "key-tv"))
            else CastResult.Err(CastError.Timeout("deviceauth unverified after a restart: AuthError INTERNAL_ERROR"))
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        advanceTimeBy(300)
        w.host.devices.value = listOf(tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "192.168.1.42", 8009, setOf(Capability.Mirror)))))
        advanceUntilIdle()
        assertEquals(6, proto.connects)
        assertTrue(w.cast.session.value?.status != SessionStatus.Live)
        assertTrue(R.string.cast_error_receiver_changed !in w.notices())
        assertTrue(
            w.journal.entries.value.map { it.detail }.toString(),
            w.journal.entries.value.any { it.detail == "the TV did not prove the device key met before on its last attempt (AuthError INTERNAL_ERROR): nothing is sent to it" },
        )
        w.done()
    }

    /** A receiver that is no genuine Cast device (enforced deviceauth): the cast fails with its own words, no fallback. */
    @Test fun aNotAuthenticReceiverEndsTheAttempt() = runTest {
        val proto = FakeProtocol(behaviour = { _ -> CastResult.Err(CastError.NotAuthentic("bad signature")) })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        assertEquals(1, proto.connects)
        assertNull(w.cast.session.value)
        assertTrue(R.string.cast_error_not_authentic in w.notices())
        assertTrue(w.journal.entries.value.any { it.error == "NotAuthentic" && it.detail == "bad signature" })
        w.done()
    }

    /** A link down for long (a TV that takes its time to restart): the certificate is no longer required either. */
    @Test fun aLongLossNoLongerRequiresTheCertificate() = runTest {
        val expected = ArrayList<String?>()
        val proto = FakeProtocol(behaviour = { ctx ->
            expected += ctx.expectedPeer
            when {
                expected.size == 1 -> CastResult.Ok(FakeConnection(peerIdentity = "cert-tv"))
                ctx.expectedPeer == null -> CastResult.Ok(FakeConnection(peerIdentity = "cert-new"))
                else -> CastResult.Err(CastError.Unreachable("no answer"))
            }
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        // Waits of 1, 2, 4 and 8 s: the certificate required; 30 s down at the fifth attempt: no longer.
        assertEquals(listOf(null, "cert-tv", "cert-tv", "cert-tv", "cert-tv", null), expected)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    /** The same receiver back: the reconnection passes its identity and the cast goes on. */
    @Test fun aReconnectionToTheSameReceiverGoesOn() = runTest {
        val expected = ArrayList<String?>()
        val proto = FakeProtocol(behaviour = { ctx ->
            expected += ctx.expectedPeer
            CastResult.Ok(FakeConnection(peerIdentity = "cert-tv"))
        })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        advanceUntilIdle()
        assertEquals(listOf(null, "cert-tv"), expected)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    /** DISC-01 / CAST-02: an address off the Wi-Fi (Internet, loopback, the phone itself) is never connected to. */
    @Test fun anAddressOffTheLanIsNeverConnected() = runTest {
        for (address in listOf("8.8.8.8", "127.0.0.1", "192.168.1.10", "0.0.0.0", "tv.example.com")) {
            val proto = FakeProtocol()
            val w = World(this, proto)
            val device = tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, address, 8009, setOf(Capability.Mirror))))
            w.mirror(device)
            advanceUntilIdle()
            assertEquals(address, 0, proto.connects)
            assertNull(w.cast.session.value)
            assertTrue(address, R.string.cast_error_not_on_lan in w.notices())
            w.done()
        }
    }

    /**
     * With the Wi-Fi's prefixes known, a public address is off the LAN even when it looks like a TV; the TV's own subnet
     * is not, nor another local subnet (an IoT VLAN behind an mDNS gateway).
     */
    @Test fun theWifiPrefixesDecideWhatIsOnTheLan() = runTest {
        val wifi = object : CastNetwork {
            override fun tcp() = java.net.Socket()
            override fun bind(socket: java.net.DatagramSocket) = Unit
            override val linkAddresses = listOf(java.net.InetAddress.getByName("192.168.1.10") to 24)
        }
        val off = FakeProtocol()
        val w = World(this, off)
        w.host.net = wifi
        w.mirror(tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "203.0.113.5", 8009, setOf(Capability.Mirror)))))
        advanceUntilIdle()
        assertEquals(0, off.connects)
        assertTrue(R.string.cast_error_not_on_lan in w.notices())
        w.done()
        val on = FakeProtocol()
        val w2 = World(this, on)
        w2.host.net = wifi
        w2.mirror()
        advanceUntilIdle()
        assertEquals(1, on.connects)
        assertEquals(SessionStatus.Live, w2.cast.session.value?.status)
        w2.done()
        val vlan = FakeProtocol()
        val w3 = World(this, vlan)
        w3.host.net = wifi
        w3.mirror(tv.copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "10.0.0.5", 8009, setOf(Capability.Mirror)))))
        advanceUntilIdle()
        assertEquals(1, vlan.connects)
        w3.done()
    }

    /** A session in clear (AirPlay 1) says so: « Connexion en cours » leaves out its encryption step. */
    @Test fun aCleartextSessionHasNoEncryptionStep() = runTest {
        val gate = CompletableDeferred<Unit>()
        val w = World(this, FakeProtocol(behaviour = { ctx ->
            ctx.cleartext()
            ctx.progress(ConnectStep.Found)
            gate.await()
            CastResult.Ok(FakeConnection())
        }))
        w.mirror()
        runCurrent()
        assertEquals(true, w.cast.connect.value?.cleartext)
        gate.complete(Unit)
        advanceUntilIdle()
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
        // « Réessayer »: the same capture, no new consent, at once (no backoff before the first attempt).
        proto.behaviour = { CastResult.Ok(FakeConnection()) }
        val t0 = testScheduler.currentTime
        w.cast.reconnect()
        runCurrent()
        assertEquals(t0, testScheduler.currentTime)
        assertEquals(1 + 5 + 1, proto.connects)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(1, w.host.prepared)
        w.done()
    }

    // The phone's Wi-Fi gone and back (CastController.comeBack)

    private val minute = 60_000L

    /** A cast live on a phone on its Wi-Fi, to a TV that shows [certificate] each time (null: it proves nothing). */
    private fun TestScope.castOnWifi(certificate: String? = "cert-tv"): World {
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(peerIdentity = certificate)) }))
        w.host.wifi.value = true
        w.mirror()
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // Followed only once the cast is lost.
        assertEquals(0, w.host.wifiFollowers)
        return w
    }

    private fun World.lose() {
        conn().link.value = LinkState.Lost(CastError.LinkLost())
        test.runCurrent()
    }

    private fun World.wifi(on: Boolean) {
        host.wifi.value = on
        test.runCurrent()
    }

    /** Lost for good: nothing is tried nor waited for, « Se reconnecter » is the way, and the Wi-Fi is not followed. */
    private fun World.assertOver() {
        val s = cast.session.value!!
        assertEquals(SessionStatus.Lost, s.status)
        assertEquals(0, s.retry)
        assertFalse(s.awaitsWifi)
        assertEquals(0, host.wifiFollowers)
    }

    /** What the journal says of the wait and of its end, oldest first. */
    private fun World.lanLines() =
        journal.entries.value.asReversed().mapNotNull { it.detail }.filter { "its network" in it || "still lost" in it }

    @Test fun aCastComesBackByItselfWithTheWifiFiveMinutesLater() = runTest {
        val w = castOnWifi()
        val first = w.conn()
        w.lose()
        assertEquals(1, w.cast.session.value?.retry)
        assertEquals(1, w.host.wifiFollowers)
        // The phone's own Wi-Fi goes during the first wait: no attempt is burnt, the page says what is waited for.
        advanceTimeBy(500)
        w.wifi(false)
        val lost = w.cast.session.value!!
        assertEquals(SessionStatus.Lost, lost.status)
        assertTrue(lost.awaitsWifi)
        assertEquals(0, lost.retry)
        assertTrue("closed" in first.calls)
        assertTrue(w.host.capture!!.pausedNow)
        advanceTimeBy(5 * minute)
        runCurrent()
        assertEquals(1, w.proto!!.connects)
        assertTrue(w.cast.session.value!!.awaitsWifi)
        // Back: at once, with the same capture.
        w.wifi(true)
        assertEquals(2, w.proto.connects)
        val s = w.cast.session.value!!
        assertEquals(SessionStatus.Live, s.status)
        assertFalse(s.awaitsWifi)
        assertEquals(0, s.retry)
        assertFalse(w.host.capture!!.pausedNow)
        assertEquals(1, w.host.prepared)
        assertEquals(0, w.host.wifiFollowers)
        assertEquals(
            listOf(
                "the phone is off its network: waiting for its return, 10 min at most",
                "the phone is back on its network after 300 s: trying again",
            ),
            w.lanLines(),
        )
        w.done()
    }

    @Test fun nothingIsTriedWhileThePhoneHasNoWifi() = runTest {
        val w = castOnWifi()
        // The Wi-Fi went before the link noticed.
        w.host.wifi.value = false
        w.lose()
        assertTrue(w.cast.session.value!!.awaitsWifi)
        assertEquals(0, w.cast.session.value?.retry)
        advanceTimeBy(2 * minute)
        runCurrent()
        assertEquals(1, w.proto!!.connects)
        w.wifi(true)
        assertEquals(2, w.proto.connects)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    /** The box restarted: the phone is back on its Wi-Fi 60 s before the TV. */
    @Test fun aTvSlowerThanThePhoneToComeBackIsTriedAgain() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(2 * minute)
        val tvBack = testScheduler.currentTime + minute
        val attempts = ArrayList<Long>()
        val phoneBack = testScheduler.currentTime
        w.proto!!.behaviour = {
            attempts += testScheduler.currentTime - phoneBack
            if (testScheduler.currentTime < tvBack) CastResult.Err(CastError.Unreachable()) else CastResult.Ok(FakeConnection(peerIdentity = "cert-tv"))
        }
        w.wifi(true)
        advanceTimeBy(45_000)
        // Between two attempts: « Reconnexion… », not « Connexion perdue » left to the user.
        assertTrue(w.cast.session.value!!.retry > 0)
        assertFalse(w.cast.session.value!!.awaitsWifi)
        advanceTimeBy(45_000)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // The quick attempts, the first at once, then one every 30 s.
        assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L, 29_000L, 59_000L, 89_000L), attempts)
        assertEquals(0, w.host.wifiFollowers)
        w.done()
    }

    /** The Wi-Fi stayed: the TV was turned off. Five attempts and no more, whatever the Wi-Fi does next. */
    @Test fun aTvTurnedOffIsNotTriedPastTheQuickAttempts() = runTest {
        val w = castOnWifi()
        w.proto!!.behaviour = { CastResult.Err(CastError.Unreachable()) }
        w.lose()
        advanceTimeBy(30_001)
        runCurrent()
        assertEquals(1 + 5, w.proto.connects)
        w.assertOver()
        w.wifi(false)
        advanceTimeBy(minute)
        w.wifi(true)
        advanceTimeBy(9 * minute)
        assertEquals(1 + 5, w.proto.connects)
        w.assertOver()
        assertEquals(emptyList<String>(), w.lanLines())
        w.done()
    }

    @Test fun tenMinutesAfterTheLossNothingComesBackByItself() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(10 * minute - 1)
        assertTrue(w.cast.session.value!!.awaitsWifi)
        advanceTimeBy(2)
        w.assertOver()
        assertEquals("still lost after 600 s: nothing more is tried without the user", w.lanLines().last())
        // Home in the evening: nothing goes to the TV.
        w.wifi(true)
        advanceTimeBy(60 * minute)
        assertEquals(1, w.proto!!.connects)
        w.assertOver()
        // The user may still ask for it, with the same capture.
        w.cast.reconnect()
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(1, w.host.prepared)
        w.done()
    }

    /** The TV never comes back after the Wi-Fi did: the attempts stop at the same limit, the one under way included. */
    @Test fun theAttemptsStopTenMinutesAfterTheLoss() = runTest {
        val w = castOnWifi()
        w.lose()
        val lostAt = testScheduler.currentTime
        w.wifi(false)
        advanceTimeBy(8 * minute)
        var cancelled = 0
        w.proto!!.behaviour = {
            // Slow to fail from the ninth minute on: one is under way when the time is up.
            if (testScheduler.currentTime - lostAt > 9 * minute) {
                try { awaitCancellation() } finally { cancelled++ }
            }
            CastResult.Err(CastError.Unreachable())
        }
        w.wifi(true)
        advanceTimeBy(2 * minute + 1)
        runCurrent()
        assertEquals(1, cancelled)
        w.assertOver()
        val tried = w.proto.connects
        assertTrue(tried.toString(), tried > 1 + 5)
        advanceTimeBy(30 * minute)
        assertEquals(tried, w.proto.connects)
        assertEquals("still lost after 600 s: nothing more is tried without the user", w.lanLines().last())
        w.done()
    }

    /** The phone slept in a pocket: delay() did not count that time, the limit does. */
    @Test fun aPhoneThatSleptPastTheLimitTriesNothing() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(minute)
        w.host.asleep = 3 * 60 * minute
        w.wifi(true)
        advanceTimeBy(20 * minute)
        assertEquals(1, w.proto!!.connects)
        w.assertOver()
        w.done()
    }

    @Test fun stoppingDuringTheWaitEndsItAtOnce() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(minute)
        w.cast.stopSession()
        runCurrent()
        assertNull(w.cast.session.value)
        assertEquals(0, w.host.wifiFollowers)
        w.wifi(true)
        advanceUntilIdle()
        assertEquals(1, w.proto!!.connects)
        assertTrue(w.host.capture!!.closed)
        w.done()
    }

    /** Android stops the capture meanwhile (Android 15 does when the phone locks): the cast is over, so is the wait. */
    @Test fun aCaptureEndedDuringTheWaitEndsTheCast() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(minute)
        w.host.capture!!.ended.value = CastError.CaptureFailed("projection stopped")
        runCurrent()
        assertNull(w.cast.session.value)
        assertEquals(0, w.host.wifiFollowers)
        w.wifi(true)
        advanceUntilIdle()
        assertEquals(1, w.proto!!.connects)
        w.done()
    }

    @Test fun aNewCastDuringTheWaitReplacesIt() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(minute)
        w.mirror(tv.copy(id = "tv-chambre", name = "TV de la chambre"))
        advanceUntilIdle()
        assertEquals(0, w.host.wifiFollowers)
        assertEquals("tv-chambre", w.cast.session.value?.deviceId)
        assertEquals(2, w.proto!!.connects)
        w.wifi(true)
        advanceUntilIdle()
        assertEquals(2, w.proto.connects)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    /** The Wi-Fi goes and comes back while the fifth quick attempt is still waiting for an answer: not missed. */
    @Test fun aWifiBackDuringTheLastQuickAttemptIsNotMissed() = runTest {
        val w = castOnWifi()
        var cancelled = 0
        w.proto!!.behaviour = {
            if (w.proto.connects == 1 + 5) try { awaitCancellation() } finally { cancelled++ }
            if (w.proto.connects <= 1 + 5) CastResult.Err(CastError.Unreachable()) else CastResult.Ok(FakeConnection(peerIdentity = "cert-tv"))
        }
        w.lose()
        advanceTimeBy(30_001)
        assertEquals(1 + 5, w.proto.connects)
        assertEquals(5, w.cast.session.value?.retry)
        w.wifi(false)
        assertEquals(1, cancelled)
        assertTrue(w.cast.session.value!!.awaitsWifi)
        w.wifi(true)
        assertEquals(1 + 5 + 1, w.proto.connects)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(0, w.host.wifiFollowers)
        w.done()
    }

    /** The box restarts twice, the Wi-Fi comes and goes: each return is tried, and the wait's start is said once. */
    @Test fun eachReturnOfTheWifiIsTried() = runTest {
        val w = castOnWifi()
        w.proto!!.behaviour = { CastResult.Err(CastError.Unreachable()) }
        w.lose()
        w.wifi(false)
        advanceTimeBy(minute)
        w.wifi(true)
        assertEquals(2, w.proto.connects)
        w.wifi(false)
        assertTrue(w.cast.session.value!!.awaitsWifi)
        advanceTimeBy(minute)
        assertEquals(2, w.proto.connects)
        w.proto.behaviour = { CastResult.Ok(FakeConnection(peerIdentity = "cert-tv")) }
        w.wifi(true)
        assertEquals(3, w.proto.connects)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(
            listOf(
                "the phone is off its network: waiting for its return, 10 min at most",
                "the phone is back on its network after 60 s: trying again",
                "the phone is back on its network after 120 s: trying again",
            ),
            w.lanLines(),
        )
        w.done()
    }

    /** « Se reconnecter » with no Wi-Fi: told why nothing is tried, and the wait starts again. */
    @Test fun reconnectingByHandWithoutWifiSaysSoAndWaitsAgain() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(9 * minute)
        assertTrue(R.string.session_lost_body_wifi !in w.notices())
        w.cast.reconnect()
        runCurrent()
        assertEquals(1, w.notices().count { it == R.string.session_lost_body_wifi })
        assertTrue(w.cast.session.value!!.awaitsWifi)
        assertEquals(1, w.host.wifiFollowers)
        assertEquals(1, w.proto!!.connects)
        // The limit counts from the user's tap.
        advanceTimeBy(9 * minute)
        assertTrue(w.cast.session.value!!.awaitsWifi)
        w.wifi(true)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    /**
     * A receiver that proves nothing of what it is (AirPlay without a code): the phone may be back on another network,
     * where its address is somebody else's. The quick attempts as ever, and nothing by itself after them.
     */
    @Test fun aTvThatProvesNothingIsNotWaitedFor() = runTest {
        val w = castOnWifi(certificate = null)
        w.proto!!.behaviour = { CastResult.Err(CastError.Unreachable()) }
        w.lose()
        w.wifi(false)
        assertEquals(0, w.host.wifiFollowers)
        assertFalse(w.cast.session.value!!.awaitsWifi)
        advanceTimeBy(30_001)
        assertEquals(1 + 5, w.proto.connects)
        w.wifi(true)
        advanceTimeBy(9 * minute)
        assertEquals(1 + 5, w.proto.connects)
        w.assertOver()
        w.done()
    }

    /** Minutes later the TV must still be the same: by its device key when it proved one, else by its certificate. */
    @Test fun aReturnRequiresTheReceiverMetBefore() = runTest {
        for ((key, asked) in listOf("key-tv" to (null to "key-tv"), null to ("cert-tv" to null))) {
            val expected = ArrayList<Pair<String?, String?>>()
            val w = World(this, FakeProtocol(behaviour = { ctx ->
                expected += ctx.expectedPeer to ctx.expectedDevice
                if (expected.size == 1) CastResult.Ok(FakeConnection(peerIdentity = "cert-tv", deviceIdentity = key))
                else CastResult.Err(CastError.ReceiverChanged("another device"))
            }))
            w.host.wifi.value = true
            w.mirror()
            advanceUntilIdle()
            w.lose()
            w.wifi(false)
            advanceTimeBy(5 * minute)
            w.wifi(true)
            advanceUntilIdle()
            assertEquals(listOf<Pair<String?, String?>>(null to null, asked), expected)
            // Another device answers there: nothing is sent to it, the cast is over.
            assertNull(w.cast.session.value)
            assertTrue(R.string.cast_error_receiver_changed in w.notices())
            assertEquals(0, w.host.wifiFollowers)
            w.done()
        }
    }

    /** The TV asks for its code again on the return, and the user closes the code screen: it is not asked every 30 s. */
    @Test fun aCodeRefusedOnTheReturnStopsTheAttempts() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        advanceTimeBy(minute)
        w.proto!!.behaviour = { ctx -> ctx.requestPin(1); CastResult.Err(CastError.PairingCancelled) }
        w.wifi(true)
        assertNotNull(w.cast.pin.value)
        w.cast.cancelConnect()
        advanceUntilIdle()
        assertEquals(2, w.proto.connects)
        w.assertOver()
        w.done()
    }

    /** The Wi-Fi goes again while the code screen is up: nobody waits for that code any more, the screen goes. */
    @Test fun aCodeScreenGoesWithTheWifi() = runTest {
        val w = castOnWifi()
        w.lose()
        w.wifi(false)
        w.proto!!.behaviour = { ctx -> ctx.requestPin(1); CastResult.Err(CastError.PairingCancelled) }
        w.wifi(true)
        assertNotNull(w.cast.pin.value)
        w.wifi(false)
        assertNull(w.cast.pin.value)
        assertTrue(CastController.Event.PinDone in w.events)
        assertTrue(w.cast.session.value!!.awaitsWifi)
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
        ctx.progress(ConnectStep.Encrypted)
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
            CastError.CaptureFailed(), CastError.LinkLost(), CastError.NotAuthentic(), CastError.ReceiverChanged(),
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

    /** « Arrêter » while a new mirror waits for its consent: nothing comes up after it. */
    @Test fun stopAlsoEndsTheRunWaitingForItsConsent() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        assertTrue(w.cast.requests.value is CastController.Request.Consent)
        w.cast.stopSession()
        advanceUntilIdle()
        assertNull(w.cast.requests.value)
        assertNull(w.cast.session.value)
        // The consent given late starts nothing.
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertNull(w.cast.connect.value)
        w.done()
    }

    /** « Dupliquer l’écran » while a session runs: the consent declined or cancelled leaves that session alone. */
    @Test fun aNewMirrorEndsTheRunningSessionOnlyOnceConsented() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val first = w.host.captures.single()
        val prepared = w.host.prepared
        // Declined.
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        assertTrue(w.cast.requests.value is CastController.Request.Consent)
        assertEquals(prepared, w.host.prepared)
        w.cast.onConsent(null)
        advanceUntilIdle()
        assertFalse(first.closed)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(listOf("mirror"), w.conn().calls)
        // Cancelled (« Arrêter » of the connection, or the dialog dropped): the same.
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        w.cast.cancelConnect()
        advanceUntilIdle()
        assertNull(w.cast.requests.value)
        assertFalse(first.closed)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(w.events.any { it is CastController.Event.LeaveCastFlow || it is CastController.Event.SessionEnded })
        // A consent that comes too late (the run was cancelled) starts nothing and ends nothing.
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertEquals(1, w.host.captures.size)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // Granted: the running session ends, then the new one starts.
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertTrue(first.closed)
        assertEquals(2, w.host.captures.size)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(w.host.captures.last().closed)
        assertEquals(listOf("mirror", "stopMirroring", "close", "closed"), w.proto!!.connections[0].calls)
        w.done()
    }

    /** Allcast swiped away while the system's dialog shows (MirrorService.onTaskRemoved): nothing asks it again. */
    @Test fun aConsentNobodyAnswersAnyMoreIsDropped() = runTest {
        val gate = CompletableDeferred<Unit>()
        val w = World(this, FakeProtocol(behaviour = { gate.await(); CastResult.Ok(FakeConnection()) }))
        w.mirror()
        // A cast that connects goes on.
        w.cast.onConsent(null)
        runCurrent()
        assertNotNull(w.cast.connect.value)
        assertEquals(0, w.host.stopped)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // So does one that runs, while a new one was asking.
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        assertTrue(w.cast.requests.value is CastController.Request.Consent)
        w.cast.onConsent(null)
        advanceUntilIdle()
        assertNull(w.cast.requests.value)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(w.host.captures.single().closed)
        // The sound's permission, asked during the cast.
        w.host.audio = false
        w.cast.setSoundOnTv(true)
        assertEquals(CastController.Request.AudioPermission, w.cast.requests.value)
        w.cast.onConsent(null)
        assertNull(w.cast.requests.value)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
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
        // A new session replaces the running one, whose TV never answers the teardown. The running one goes on
        // until the consent is given.
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        assertTrue(w.cast.requests.value is CastController.Request.Consent)
        assertFalse(first.closed)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        runCurrent()
        // The old capture goes on (the service stays in the foreground) until the new one replaces it.
        assertFalse(first.closed)
        assertEquals(1, w.host.captures.size)
        advanceTimeBy(CastController.RELEASE_WAIT_MS + 1)
        assertTrue(w.journal.entries.value.any { it.step == CastJournal.Step.Link && it.error == "Timeout" })
        runCurrent()
        val second = w.host.captures.last()
        assertTrue(second !== first)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // The old teardown ends late: it touches nothing of the new session.
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(second.closed)
        assertTrue(first.closed)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertTrue(w.host.stoppedCaptures.isEmpty())
        assertTrue(w.notices().isEmpty())
        w.done()
    }

    /**
     * A running session replaced: its capture is not stopped before the new one starts (the stop would end the
     * foreground service, which a single-app consent could not start again from the background); the new capture
     * replaces it.
     */
    @Test fun aReplacedSessionKeepsTheServiceUntilTheNewCaptureStarts() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val first = w.host.captures.single()
        w.host.calls.clear()
        assertTrue(w.cast.startMirroring(tv, ScreenSource.SingleApp))
        runCurrent()
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertEquals(listOf("start"), w.host.calls)
        assertTrue(first.closed)
        assertFalse(w.host.captures.last().closed)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    /** The replacing run cancelled before its capture starts: the capture it took over is stopped then. */
    @Test fun aReplacementCancelledBeforeItsCaptureStopsTheOldOne() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var n = 0
        val proto = FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(closeGate = if (n++ == 0) gate else null)) })
        val w = World(this, proto)
        w.mirror()
        advanceUntilIdle()
        val first = w.host.captures.single()
        w.host.calls.clear()
        assertTrue(w.cast.startMirroring(tv, ScreenSource.WholeScreen))
        runCurrent()
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        runCurrent()
        // The old TV takes its time to answer the teardown; the user cancels meanwhile.
        assertFalse(first.closed)
        w.cast.cancelConnect()
        runCurrent()
        assertTrue(first.closed)
        assertEquals(listOf("stop 0"), w.host.calls)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, w.host.captures.size)
        assertNull(w.cast.session.value)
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
        advanceTimeBy(CastController.CALL_END_GRACE_MS + 1)
        w.host.phone.inCall.value = true
        runCurrent()
        assertEquals(PauseReason.Call, w.cast.session.value?.pauseReason)
        w.done()
    }

    @Test fun resumingWhileItRingsHoldsThroughAModeThatFlickers() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        val capture = w.host.capture!!
        val call = w.host.phone.inCall
        call.value = true
        runCurrent()
        w.cast.togglePause()
        runCurrent()
        // Answered: the normal mode for a moment, then the call. The picture stays, as the user asked.
        call.value = false
        runCurrent()
        advanceTimeBy(500)
        call.value = true
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertEquals(listOf("pause", "resume"), capture.ops)
        // The next call pauses it again.
        call.value = false
        advanceTimeBy(CastController.CALL_END_GRACE_MS + 1)
        runCurrent()
        call.value = true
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

    @Test fun aPauseOnACastLinkShowsTheCardThenStopsEncodingOnceItWent() = runTest {
        val (w, capture) = cardWorld(castLike)
        assertEquals(true, w.cast.session.value?.tvCard)
        w.cast.togglePause()
        runCurrent()
        // The screen stops, the card is drawn and encoded, the receiver is told: the card's pictures keep going a
        // while (a receiver given one key frame then nothing keeps the last picture of the screen)…
        assertEquals(listOf("pause", "card Paused", "receiver true 5000"), capture.trace)
        assertFalse(capture.idleNow)
        // (and as long as it moves)…
        advanceTimeBy(CastController.CARD_SETTLE_MS + TvCard.Paused.moveMs - 1)
        runCurrent()
        assertFalse(capture.idleNow)
        // …then nothing is encoded for the rest of the pause (a phone locked overnight): the TV keeps the card.
        advanceTimeBy(2)
        runCurrent()
        assertTrue(capture.idleNow)
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(capture.idleNow)
        capture.trace.clear()
        w.cast.togglePause()
        advanceUntilIdle()
        // Encoding again, the card off, the screen, a key frame, the receiver.
        assertEquals(listOf("active", "card null", "resume", "key", "receiver false"), capture.trace)
        assertFalse(capture.idleNow)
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

    @Test fun aHotPhoneStopsEncodingOnlyOnceTheCardWentForAWhile() = runTest {
        // Google Cast: stopping right after the card's key frame would leave the TV on the last picture of the screen.
        val (w, capture) = cardWorld(castLike)
        w.host.phone.thermal.value = ThermalGovernor.CRITICAL
        runCurrent()
        assertTrue(capture.trace.toString(), "receiver true 5000" in capture.trace)
        assertFalse(capture.idleNow)
        advanceTimeBy(CastController.CARD_SETTLE_MS - 1)
        runCurrent()
        assertFalse(capture.idleNow)
        advanceTimeBy(2)
        runCurrent()
        assertTrue(capture.idleNow)
        // Cooler, still paused by nothing else: the screen again, encoding first.
        capture.trace.clear()
        w.host.phone.thermal.value = ThermalGovernor.NONE
        advanceUntilIdle()
        assertFalse(capture.idleNow)
        assertEquals("active", capture.trace.first())
        w.done()
    }

    @Test fun aPhoneTooHotDuringACardThatMovesStopsEncodingSoon() = runTest {
        for (locked in listOf(false, true)) {
            val (w, capture) = cardWorld(castLike)
            // The lock's card, or the user's, which the heat may take the place of or not.
            if (locked) w.host.phone.locked.value = true else w.cast.togglePause()
            advanceTimeBy(20_000)
            runCurrent()
            assertFalse(capture.idleNow)
            w.host.phone.thermal.value = ThermalGovernor.CRITICAL
            advanceTimeBy(CastController.CARD_SETTLE_MS + CastController.CARD_MOVE_CHECK_MS + 1)
            runCurrent()
            assertTrue("locked $locked: ${capture.trace}", capture.idleNow)
            w.done()
        }
    }

    @Test fun theHeatEndingWhileTheUserPausesBringsTheCardBack() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.cast.togglePause()
        advanceUntilIdle()
        w.host.phone.thermal.value = ThermalGovernor.CRITICAL
        advanceUntilIdle()
        assertTrue(capture.idleNow)
        capture.trace.clear()
        w.host.phone.thermal.value = ThermalGovernor.NONE
        advanceUntilIdle()
        // The user's card again, encoded and kept coming a while, then nothing more.
        assertEquals(listOf("active", "receiver false", "card Paused", "receiver true 5000", "idle"), capture.trace)
        assertTrue(capture.idleNow)
        w.done()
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
        // The card went to the new link a while, then nothing more is encoded.
        assertTrue(capture.pausedNow)
        assertTrue(capture.idleNow)
        w.done()
    }

    /** Paused while the TV is lost: the capture gives no picture, so the card goes before the new link waits for one. */
    @Test fun aPauseThatBeginsWhileLostHasItsCardBeforeTheNewLinkStarts() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.proto!!.behaviour = {
            CastResult.Ok(FakeConnection(castLike, onMirror = { capture.trace += "mirror" }).also { it.trace = capture.trace })
        }
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        w.host.phone.inCall.value = true
        runCurrent()
        assertFalse(capture.trace.toString(), capture.trace.any { it.startsWith("card") })
        advanceUntilIdle()
        assertEquals(SessionStatus.Paused, w.cast.session.value?.status)
        val card = capture.trace.indexOfFirst { it.startsWith("card ") && it != "card null" }
        assertTrue(capture.trace.toString(), card >= 0 && card < capture.trace.indexOf("mirror"))
        assertTrue(capture.pausedNow)
        // The call over, the screen is back.
        w.host.phone.inCall.value = false
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(capture.pausedNow)
        assertEquals("card null", capture.trace.last { it.startsWith("card") })
        w.done()
    }

    @Test fun anotherReasonChangesTheCard() = runTest {
        val (w, capture) = cardWorld(castLike)
        w.cast.togglePause()
        advanceUntilIdle()
        capture.trace.clear()
        w.host.phone.locked.value = true
        advanceUntilIdle()
        // Encoding again (the first card had gone for its while), the receiver takes the new card (its key frame, then
        // its pictures a while), as for the first one, then nothing more.
        assertEquals(listOf("active", "receiver false", "card Locked", "receiver true 5000", "idle"), capture.trace)
        assertTrue(capture.idleNow)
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
        assertTrue(capture.trace.lastIndexOf("idle") > card)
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
        runCurrent()
        // The receiver is told the card shows all the same: its pictures keep going (the relay draws it again and again)
        // a while, then nothing more.
        assertEquals(listOf("pause", "card Paused", "receiver true card"), capture.trace)
        assertFalse(capture.idleNow)
        advanceUntilIdle()
        assertTrue(capture.idleNow)
        assertTrue(w.journal.entries.value.any {
            it.step == CastJournal.Step.Pause && it.outcome == CastJournal.Outcome.Failed && it.detail!!.contains("not encoded in time")
        })
        w.done()
    }

    // Photos and videos (ScreenSource.Media).

    private val photo = MediaItem(1, MediaType.Photo, "IMG_1.jpg", "", uri = "content://media/1")
    private val video = MediaItem(2, MediaType.Video, "VID_2.mp4", "", uri = "content://media/2")

    @Test fun photosAndVideosStartWithNothingToAsk() = runTest {
        val w = World(this)
        // Neither the microphone nor the « Son sur la TV » setting matter: a video has its own sound.
        w.host.audio = false
        w.media()
        advanceUntilIdle()
        assertEquals(listOf("media"), w.host.calls)
        assertEquals(0, w.host.prepared)
        assertEquals(true, w.host.capture!!.sound)
        val s = w.cast.session.value!!
        assertTrue(s.isMedia)
        assertEquals(true, s.soundOnTv)
        assertFalse(s.soundNeedsPermission)
        assertEquals(SessionStatus.Live, s.status)
        assertEquals(MediaOnTv(), w.cast.media.value)
        assertTrue(w.notices().isEmpty())
        w.cast.showMedia(photo)
        runCurrent()
        assertEquals(photo, w.cast.media.value?.item)
        w.cast.prepareMedia(listOf(video))
        assertEquals(listOf(video), w.host.capture!!.remote!!.prepared)
        // « Son » off and on for this cast: no permission asked.
        w.cast.setSoundOnTv(false)
        w.cast.setSoundOnTv(true)
        assertNull(w.cast.requests.value)
        assertEquals(true, w.host.capture!!.sound)
        w.cast.stopSession()
        runCurrent()
        assertNull(w.cast.media.value)
        assertNull(w.cast.session.value)
        // Nothing of the photos is written anywhere.
        assertFalse(w.journal.entries.value.any { it.detail.orEmpty().contains("IMG_1") || it.detail.orEmpty().contains("content:") })
        w.done()
    }

    @Test fun aScreenCastHasNoMedia() = runTest {
        val w = World(this)
        w.mirror()
        advanceUntilIdle()
        assertNull(w.cast.media.value)
        w.cast.showMedia(photo)
        w.cast.prepareMedia(listOf(photo))
        w.cast.toggleMediaPlay()
        w.cast.seekMedia(1)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        w.done()
    }

    @Test fun photosAndVideosGoOnWhenThePhoneLocks() = runTest {
        val w = World(this)
        w.host.cards = true
        w.media()
        w.host.phone.locked.value = true
        advanceUntilIdle()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertTrue(w.pauses().isEmpty())
        assertFalse(w.host.capture!!.pausedNow)
        // A capture that dies meanwhile is not the lock's doing.
        w.host.capture!!.ended.value = CastError.CaptureFailed("encoder")
        advanceUntilIdle()
        assertEquals(listOf(R.string.cast_media_stopped), w.notices())
        assertNull(w.cast.media.value)
        w.done()
    }

    @Test fun aVideoWaitsForTheEndOfACall() = runTest {
        val w = World(this)
        w.media()
        val call = w.host.phone.inCall
        w.cast.showMedia(video)
        call.value = true
        runCurrent()
        // The cast itself is not paused: nothing of the phone is on the TV.
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertTrue(w.cast.media.value!!.inCall)
        assertEquals(listOf("show 2", "held"), w.host.capture!!.trace.filter { it != "key" })
        // Moving in the video does not end the wait.
        w.cast.seekMedia(5_000)
        assertTrue(w.remote().heldNow)
        call.value = false
        runCurrent()
        assertTrue(w.remote().heldNow)
        advanceTimeBy(CastController.CALL_END_GRACE_MS + 1)
        runCurrent()
        assertFalse(w.remote().heldNow)
        assertFalse(w.cast.media.value!!.inCall)
        assertTrue(w.pauses().any { it.startsWith("Started Call") } && w.pauses().any { it.startsWith("Ended Call") })
        w.done()
    }

    @Test fun playingOrChoosingDuringACallLastsUntilTheNextOne() = runTest {
        for (choose in listOf(false, true)) {
            val w = World(this)
            w.media()
            w.cast.showMedia(video)
            val call = w.host.phone.inCall
            call.value = true
            runCurrent()
            if (choose) w.cast.showMedia(photo) else w.cast.toggleMediaPlay()
            runCurrent()
            assertFalse(w.remote().heldNow)
            assertFalse(w.cast.media.value!!.inCall)
            if (choose) assertEquals(listOf("show 1", "free"), w.host.capture!!.trace.takeLast(2))
            // Play, never a toggle: the video was playing before the call and would stop.
            else assertEquals(listOf("free", "play"), w.host.capture!!.trace.takeLast(2))
            call.value = false
            advanceUntilIdle()
            call.value = true
            runCurrent()
            assertTrue(w.remote().heldNow)
            w.done()
        }
    }

    @Test fun playingWhileItRingsHoldsThroughAModeThatFlickers() = runTest {
        val w = World(this)
        w.media()
        w.cast.showMedia(video)
        val call = w.host.phone.inCall
        call.value = true
        runCurrent()
        w.cast.toggleMediaPlay()
        call.value = false
        runCurrent()
        advanceTimeBy(500)
        call.value = true
        runCurrent()
        assertFalse(w.remote().heldNow)
        assertFalse(w.cast.media.value!!.inCall)
        w.done()
    }

    @Test fun aCallDoesNotLiftTheUsersPause() = runTest {
        val w = World(this)
        w.host.cards = true
        w.media()
        w.cast.showMedia(video)
        w.cast.togglePause()
        runCurrent()
        assertEquals(PauseReason.User, w.cast.session.value?.pauseReason)
        assertTrue(w.remote().heldNow)
        // Paused: the video's own buttons do nothing.
        val before = w.host.capture!!.trace.toList()
        w.cast.toggleMediaPlay()
        w.cast.seekMedia(3)
        assertEquals(before, w.host.capture!!.trace)
        w.host.phone.inCall.value = true
        runCurrent()
        w.host.phone.inCall.value = false
        advanceUntilIdle()
        assertTrue(w.remote().heldNow)
        assertEquals(PauseReason.User, w.cast.session.value?.pauseReason)
        // The video stops before the card shows, and goes on after the pictures flow again.
        w.cast.togglePause()
        runCurrent()
        val t = w.host.capture!!.trace
        assertTrue(t.indexOf("held") < t.indexOf("card Paused"))
        assertTrue(t.lastIndexOf("resume") < t.lastIndexOf("free"))
        assertFalse(w.remote().heldNow)
        w.done()
    }

    @Test fun choosingLiftsTheUsersPauseNotTheHeats() = runTest {
        val w = World(this)
        w.host.cards = true
        w.media()
        w.cast.showMedia(video)
        w.cast.togglePause()
        runCurrent()
        w.cast.showMedia(photo)
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        // Told what to show before the pause ends: the video before does not start again for a moment.
        val t = w.host.capture!!.trace
        assertTrue(t.lastIndexOf("show 1") < t.lastIndexOf("free"))
        w.host.phone.thermal.value = ThermalGovernor.CRITICAL
        runCurrent()
        assertEquals(PauseReason.Heat, w.cast.session.value?.pauseReason)
        assertTrue("card Heat" in t)
        w.cast.showMedia(video)
        runCurrent()
        assertEquals(PauseReason.Heat, w.cast.session.value?.pauseReason)
        assertTrue(w.remote().heldNow)
        assertEquals(video, w.cast.media.value?.item)
        w.done()
    }

    @Test fun aLostTvComesBackOnTheSamePictureAndTheVideoWaitsForItsReceiver() = runTest {
        var n = 0
        val gate = CompletableDeferred<Unit>()
        val proto = FakeProtocol(behaviour = {
            CastResult.Ok(
                when (n++) {
                    0 -> FakeConnection()
                    // The first attempt connects, and the TV refuses the stream; the second takes it after a while.
                    1 -> FakeConnection(mirrorResult = CastResult.Err(CastError.Failed("no")))
                    else -> FakeConnection(mirrorGate = gate)
                },
            )
        })
        val w = World(this, proto)
        w.media()
        w.cast.showMedia(video)
        runCurrent()
        val capture = w.host.capture!!
        w.conn().link.value = LinkState.Lost(CastError.LinkLost())
        runCurrent()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        assertTrue(w.remote().heldNow)
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(2, proto.connects)
        assertTrue(w.remote().heldNow)
        advanceTimeBy(2_001)
        runCurrent()
        assertEquals(3, proto.connects)
        // The receiver is starting: the pictures flow for it, the video does not run on unseen.
        assertFalse(capture.pausedNow)
        assertTrue(w.remote().heldNow)
        gate.complete(Unit)
        runCurrent()
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertFalse(w.remote().heldNow)
        assertTrue(w.host.capture === capture)
        assertEquals(1, capture.trace.count { it == "free" })
        assertEquals(video, w.cast.media.value?.item)
        w.done()
    }

    @Test fun photosAndVideosReplaceTheScreenCastAtOnce() = runTest {
        val gate = CompletableDeferred<Unit>()
        var n = 0
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(closeGate = if (n++ == 0) gate else null)) }))
        w.mirror()
        advanceUntilIdle()
        val screen = w.host.capture!!
        // A consent asked meanwhile for another screen cast is dropped.
        w.cast.startMirroring(tv, ScreenSource.WholeScreen)
        runCurrent()
        assertTrue(w.cast.requests.value is CastController.Request.Consent)
        w.events.clear()
        assertTrue(w.cast.switchToMedia())
        // In the same turn: « Connexion en cours » is up as the session's page closes.
        assertNull(w.cast.requests.value)
        assertNull(w.cast.session.value)
        assertNotNull(w.cast.connect.value)
        runCurrent()
        assertEquals(listOf(CastController.Event.SessionEnded, CastController.Event.ShowConnecting("tv")), w.events)
        // The screen's capture is the service's until the new one starts, after the TV let the old session go.
        assertFalse(screen.closed)
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(screen.closed)
        assertTrue(w.cast.session.value!!.isMedia)
        assertEquals(ProtocolOrigin.Recommended, w.cast.session.value?.origin)
        assertEquals(1, w.events.count { it is CastController.Event.ShowConnecting })
        assertFalse("already photos and videos", w.cast.switchToMedia())
        // The consent given late starts nothing.
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertTrue(w.cast.session.value!!.isMedia)
        assertEquals(listOf("prepare", "start", "media"), w.host.calls)
        w.done()
    }

    @Test fun switchingKeepsTheProtocolAndWhyItWasPicked() = runTest {
        val both = tv.copy(endpoints = tv.endpoints + Endpoint(Protocol.AirPlay, "192.168.1.20", 7000, setOf(Capability.Mirror)))
        val air = FakeProtocol(Protocol.AirPlay, behaviour = { CastResult.Ok(FakeConnection(protocol = Protocol.AirPlay)) })
        val w = World(this, others = listOf(air))
        val other = CastRegistry(listOf(w.proto!!, air)).mirrorOptions(both).last().protocol
        assertTrue(w.cast.startMirroring(both, ScreenSource.WholeScreen, other))
        runCurrent()
        w.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advanceUntilIdle()
        assertEquals(other, w.cast.session.value?.protocol)
        assertTrue(w.cast.switchToMedia())
        advanceUntilIdle()
        assertEquals(other, w.cast.session.value?.protocol)
        assertEquals(ProtocolOrigin.Picked, w.cast.session.value?.origin)
        w.done()
    }

    @Test fun cancellingWhileTheOldSessionIsTornDownLeavesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val w = World(this, FakeProtocol(behaviour = { CastResult.Ok(FakeConnection(closeGate = gate)) }))
        w.mirror()
        advanceUntilIdle()
        w.cast.switchToMedia()
        runCurrent()
        w.cast.cancelConnect()
        runCurrent()
        assertNull(w.cast.connect.value)
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertTrue(w.host.capture!!.closed)
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertFalse("media" in w.host.calls)
        assertFalse(w.cast.casting)
        w.done()
    }

    @Test fun aDeadMediaCaptureIsRetriedWithoutConsent() = runTest {
        // Lost for good, then its capture died: « Réessayer » starts over, with nothing to ask.
        val proto = FakeProtocol()
        val w = World(this, proto)
        w.media()
        w.conn().link.value = LinkState.Lost(CastError.NotSupported("over"))
        advanceUntilIdle()
        assertEquals(SessionStatus.Lost, w.cast.session.value?.status)
        val dead = w.host.capture!!
        dead.ended.value = CastError.CaptureFailed("encoder")
        w.cast.reconnect()
        assertNull(w.cast.requests.value)
        advanceUntilIdle()
        assertTrue(w.cast.session.value!!.isMedia)
        assertEquals(SessionStatus.Live, w.cast.session.value?.status)
        assertTrue(w.host.capture !== dead)
        assertEquals(MediaOnTv(), w.cast.media.value)
        w.done()
    }

    @Test fun photosAndVideosThatCannotStartSayWhat() = runTest {
        val w = World(this)
        w.host.mediaError = CastError.CaptureFailed("no GL relay")
        w.media()
        advanceUntilIdle()
        assertNull(w.cast.session.value)
        assertNull(w.cast.media.value)
        assertEquals(listOf(R.string.cast_error_media), w.notices())
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        w.done()
    }
}
