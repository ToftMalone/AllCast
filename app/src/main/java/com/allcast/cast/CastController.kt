package com.allcast.cast

import com.allcast.capture.QualityPolicy.Rung
import com.allcast.discovery.sameDevice
import com.allcast.model.WifiLink
import com.allcast.model.SyncApply
import android.graphics.Bitmap
import androidx.annotation.StringRes
import com.allcast.R
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Capability
import com.allcast.model.ConnectState
import com.allcast.model.Device
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.PhotoScene
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.ProtocolOrigin
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import com.allcast.model.TvCard
import com.allcast.stream.HttpLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The casting core (docs/cast-core.md §3), one per process (AllcastApplication.cast): it picks the protocol for a
 * device, connects through it, runs the mirroring session, and reconnects after a loss, also when the phone's Wi-Fi
 * takes minutes to come back. The view model reads its flows and calls its actions; the protocols only see CastContext
 * and CastConnection.
 *
 * Every state change happens on [scope]'s dispatcher (the main thread in the app).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CastController(
    private val host: CastHost,
    val registry: CastRegistry,
    private val scope: CoroutineScope,
    /** Waits before each reconnection attempt after a loss (« Reconnexion… »). */
    private val backoffMs: List<Long> = listOf(1_000, 2_000, 4_000, 8_000, 15_000),
    /** The technical journal (Réglages, « Journal technique »): in memory only. */
    val journal: CastJournal = CastJournal(),
) {
    /** One-off things the pages do (navigation, a snackbar). */
    sealed interface Event {
        data class ShowConnecting(val deviceId: String) : Event
        data class ShowPin(val deviceId: String) : Event
        /** The code was sent: back from the code screen to « Connexion en cours ». */
        data object PinDone : Event
        data object ShowSession : Event
        /** The connection failed or was cancelled: leave « Connexion en cours » and the code screen. */
        data object LeaveCastFlow : Event
        /** The mirroring session is over. */
        data object SessionEnded : Event
        data class Notice(@StringRes val message: Int) : Event
    }

    /** What the activity must ask the user (MainActivity answers with [onConsent] / [onAudioPermission]). */
    sealed interface Request {
        /** RECORD_AUDIO first when [audio] and it is not granted, then the MediaProjection consent for [source]. */
        data class Consent(val source: ScreenSource, val audio: Boolean) : Request
        /** RECORD_AUDIO, for « Son sur la TV » turned on during a session. */
        data object AudioPermission : Request
    }

    data class PinRequest(val deviceId: String, val protocol: Protocol, val attempt: Int)

    private val _connect = MutableStateFlow<ConnectState?>(null)
    val connect: StateFlow<ConnectState?> = _connect.asStateFlow()

    private val _session = MutableStateFlow<ScreenSession?>(null)
    val session: StateFlow<ScreenSession?> = _session.asStateFlow()

    private val _preview = MutableStateFlow<Bitmap?>(null)
    val preview: StateFlow<Bitmap?> = _preview.asStateFlow()

    private val _media = MutableStateFlow<MediaOnTv?>(null)

    /**
     * What the TV shows in a cast of photos and videos (ScreenSource.Media), set before [session] is and gone with it;
     * null in any other session. Drive it with [showMedia], [toggleMediaPlay] and [seekMedia].
     */
    val media: StateFlow<MediaOnTv?> = _media.asStateFlow()

    private val _photo = MutableStateFlow<PhotoOnTv?>(null)

    /** The photo on the TV, for the page that zooms in it and draws on it ([showPhotoAs]); null while something else is. */
    val photo: StateFlow<PhotoOnTv?> = _photo.asStateFlow()

    private val _tvTest = MutableStateFlow<TvTest?>(null)

    /**
     * « Tester ma TV »: the test that runs, then what it ended on, until the next one or its page closes ([closeTest]).
     * Never a [session] nor a [connect]: nothing that shows a cast shows a test.
     */
    val tvTest: StateFlow<TvTest?> = _tvTest.asStateFlow()

    private val _pin = MutableStateFlow<PinRequest?>(null)
    val pin: StateFlow<PinRequest?> = _pin.asStateFlow()

    private val _busyQuestion = MutableStateFlow<BusyQuestion?>(null)

    /** Something runs on the TV for somebody: the user replaces it or not ([answerBusy]). Null: nothing is asked. */
    val busyQuestion: StateFlow<BusyQuestion?> = _busyQuestion.asStateFlow()

    private val _tvVolume = MutableStateFlow<TvVolume?>(null)

    /**
     * The TV's volume while the phone's volume keys drive it: a mirroring session whose sound goes to the TV, through
     * a connection that can set its volume. Null otherwise (the keys then stay on the phone).
     */
    val tvVolume: StateFlow<TvVolume?> = _tvVolume.asStateFlow()

    private val _requests = MutableStateFlow<Request?>(null)
    val requests: StateFlow<Request?> = _requests.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 32)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private fun emit(e: Event) { _events.tryEmit(e) }

    /** The controller's dispatcher, without its job (a protocol's coroutine keeps its own). */
    private val main = scope.coroutineContext.minusKey(Job)

    /** Whether a cast runs (or is being connected): the activity then measures its return to the foreground. */
    val casting: Boolean get() = mirror != null || pending != null

    /**
     * The activity came back to the foreground during a cast and drew its first frame [ms] after its onStart: one line
     * of the journal, about the running cast, so that the owner's log tells how long the app took to show again.
     */
    fun journalResume(ms: Long, listed: (String) -> Boolean) {
        val run = mirror ?: return
        val detail = "first frame ${ms} ms after onStart; device ${if (listed(run.device.id)) "listed" else "not listed yet"} by discovery"
        log(run.device, run.impl.protocol, CastJournal.Step.Resume, CastJournal.Outcome.Ok, detail = detail)
    }

    /**
     * The device [id] of a cast in progress (the mirroring session or its connection), as it was when
     * the cast started: the cast's pages draw from it while discovery's list does not have it (the app back in the
     * foreground, its network answering again). In memory only, gone with the cast.
     */
    fun castDevice(id: String?): Device? {
        if (id == null) return null
        return listOfNotNull(mirror?.device, pending?.device).firstOrNull { it.id == id }
    }

    // A connection with its scope and the HTTP leases it took.

    private inner class Link(val connection: CastConnection, val scope: CoroutineScope, val leases: List<HttpLease>) {
        suspend fun close() {
            withContext(NonCancellable) {
                runCatching { connection.close() }
                scope.cancel()
                leases.forEach { runCatching { it.close() } }
            }
        }
    }

    private inner class Ctx(
        override val settings: AppSettings,
        override val scope: CoroutineScope,
        private val device: Device,
        private val protocol: Protocol,
        private val showProgress: Boolean,
        /** The address the device is reached at: the HTTP server binds to the phone's address on its subnet. */
        private val peer: String,
        /** The Wi-Fi network that reaches [peer]: the connection's sockets go through it. */
        override val network: CastNetwork?,
        override val expectedPeer: String? = null,
        override val reconnecting: Boolean = false,
        override val expectedDevice: String? = null,
        /** The cast that takes the TV: what runs there is asked about first. Null for a reconnection, which never asks. */
        private val starting: MirrorRun? = null,
    ) : CastContext {
        private val deviceId = device.id
        val leases = ArrayList<HttpLease>()
        override val android get() = host.android
        override val localAddress: String? get() = network?.localAddress?.hostAddress ?: host.localAddress

        override fun progress(step: ConnectStep) {
            if (!showProgress) return
            this@CastController.scope.launch {
                _connect.update { c -> if (c != null && c.deviceId == deviceId) c.copy(step = maxOf(c.step, step.ordinal)) else c }
            }
        }

        override fun cleartext() {
            if (!showProgress) return
            this@CastController.scope.launch {
                _connect.update { c -> if (c != null && c.deviceId == deviceId) c.copy(cleartext = true) else c }
            }
        }

        override suspend fun requestPin(attempt: Int): String? = withContext(main) {
            val answer = CompletableDeferred<String?>()
            pinAnswer?.complete(null)
            pinAnswer = answer
            _pin.value = PinRequest(deviceId, protocol, attempt)
            if (attempt > 1) emit(Event.Notice(R.string.cast_pin_wrong))
            emit(Event.ShowPin(deviceId))
            try {
                answer.await()
            } finally {
                if (pinAnswer === answer) { pinAnswer = null; _pin.value = null }
            }
        }

        override suspend fun replacing(app: RunningApp?): CastError? =
            if (starting == null) null else withContext(main) { this@CastController.replacing(starting, app) }

        override fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) =
            this@CastController.journal.record(device.name, protocol, step, outcome, null, detail)

        override suspend fun http(): CastResult<HttpLease> {
            val r = host.lease(peer)
            when (r) {
                is CastResult.Ok -> {
                    synchronized(leases) { leases += r.value }
                    journalLease(r.value, device, protocol, peer)
                }
                is CastResult.Err -> log(device, protocol, CastJournal.Step.Serve, CastJournal.Outcome.Failed, r.error)
            }
            return r
        }
    }

    private var pinAnswer: CompletableDeferred<String?>? = null

    /** Writes a line of the technical journal about [device]. */
    private fun log(
        device: Device,
        protocol: Protocol?,
        step: CastJournal.Step,
        outcome: CastJournal.Outcome,
        error: CastError? = null,
        detail: String? = null,
    ) = journal.record(device.name, protocol, step, outcome, error, detail)

    /**
     * Writes what is served on [lease] to the journal, as [device]'s cast through [protocol]: the server's address,
     * the first URL handed out of each kind (its token left out), and what the device fetches.
     */
    private fun journalLease(lease: HttpLease, device: Device, protocol: Protocol, peer: String?) {
        val origin = "http://${lease.address.hostAddress}:${lease.port}"
        log(device, protocol, CastJournal.Step.Serve, CastJournal.Outcome.Ok, detail = "server $origin${peer?.let { " for $it" }.orEmpty()}")
        val serve = ServeJournal({ o, d -> log(device, protocol, CastJournal.Step.Serve, o, detail = d) }, host::now)
        lease.publishListener = { name, url -> serve.published(name, ServeJournal.redact(url, lease)) }
        lease.requestListener = serve::offer
        lease.onClose { serve.flush() }
    }

    /**
     * Opens a connection to [device] through [impl]; its scope is a child of [parent]. [expectedPeer]: the receiver's
     * identity a reconnection must find ([CastContext.expectedPeer]). The device's address is checked first
     * ([LanExit]): every socket of a connection (TLS, UDP, HTTP, the live screen's) goes to that address only.
     */
    private suspend fun open(
        device: Device,
        impl: CastProtocol,
        parent: CoroutineScope,
        showProgress: Boolean,
        expectedPeer: String? = null,
        reconnecting: Boolean = false,
        expectedDevice: String? = null,
        starting: MirrorRun? = null,
    ): CastResult<Link> {
        val p = impl.protocol
        val endpoint = device.endpoint(p) ?: return CastResult.Err(CastError.NotSupported("no endpoint"))
            .also { log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Failed, it.error) }
        val network = host.network(endpoint.host)
        LanExit.refusal(endpoint.host, network, host.localAddress)?.let { refused ->
            log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Failed, refused)
            return CastResult.Err(refused)
        }
        log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Started, detail = "${endpoint.host}:${endpoint.port}${network?.let { " via $it" }.orEmpty()}")
        val connScope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        val ctx = Ctx(host.settings(), connScope, device, p, showProgress, endpoint.host, network, expectedPeer, reconnecting, expectedDevice, starting)
        val r = try {
            impl.connect(device, endpoint, ctx)
        } catch (c: CancellationException) {
            log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Cancelled)
            connScope.cancel()
            withContext(NonCancellable) { ctx.leases.forEach { runCatching { it.close() } } }
            throw c
        } catch (t: Throwable) {
            CastResult.Err(CastError.Failed(t.toString()))
        }
        return when (r) {
            is CastResult.Ok -> {
                log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Ok)
                CastResult.Ok(Link(r.value, connScope, synchronized(ctx.leases) { ctx.leases.toList() }))
            }
            is CastResult.Err -> {
                log(device, p, CastJournal.Step.Connect, if (r.error is CastError.NotReplaced) CastJournal.Outcome.Cancelled else CastJournal.Outcome.Failed, r.error)
                connScope.cancel()
                ctx.leases.forEach { runCatching { it.close() } }
                r
            }
        }
    }

    /**
     * The next protocol to try on [device] for [need] after [error] with the protocols in [tried], or null: then the
     * error is final. The same fixed ranking (Device.Ranking), each protocol once per cast (docs/cast-core.md §3).
     */
    private fun fallback(device: Device, need: Capability, error: CastError, tried: Set<Protocol>): CastProtocol? {
        if (!error.fallsBack) return null
        val next = registry.best(device, need, tried) ?: return null
        log(device, next.protocol, CastJournal.Step.Fallback, CastJournal.Outcome.Started, error, "after ${tried.joinToString { it.name }}")
        return next
    }

    // Mirroring.

    /** [impl]: the protocol tried now, then the one that mirrors (it changes when a protocol fails to connect). */
    private inner class MirrorRun(
        /** The device as discovery listed it, updated when a reconnection finds it at another address. */
        var device: Device,
        var impl: CastProtocol,
        val source: ScreenSource,
        /** Why [impl] goes first when it is not the recommended protocol (for the journal), else null. */
        val preferred: String? = null,
        /** Why [impl] goes first, for the session page (a fallback after it replaces it). */
        val origin: ProtocolOrigin = ProtocolOrigin.Recommended,
    ) {
        val scope = CoroutineScope(this@CastController.scope.coroutineContext + SupervisorJob(this@CastController.scope.coroutineContext[Job]))
        var capture: CaptureHandle? = null
        val links = MutableStateFlow<Link?>(null)
        var link: Link?
            get() = links.value
            set(v) { links.value = v }
        /** The coroutine that starts it ([runMirror]), over once it is live. */
        var startJob: Job? = null
        var linkJob: Job? = null
        /** « Synchro du son » (ms) for this run's streams: the setting when it started, then what the user sets. */
        var syncMs = 0
        /** The volume keys' requests ([VolumeAsk]), sent in order by one coroutine ([followVolume]). */
        val volumeAsks = Channel<VolumeAsk>(Channel.UNLIMITED)
        /** Monotonic ms of the last volume request handled, and the journal lines written about the volume. */
        var volumeAt = Long.MIN_VALUE / 2
        var volumeLines = 0
        /** Journal lines about the keys moving between the TV and the phone. */
        var keyLines = 0
        var volumeLog: Job? = null
        /** The burst of volume keys not noted yet: the volume it started from, its requests, whether one failed. */
        var volumeFrom: TvVolume? = null
        var volumePresses = 0
        var volumeFailed = false
        var syncLog: Job? = null
        /** Why the picture is paused (several may hold at once); empty when it runs. */
        val holds = HashSet<PauseReason>()
        /** The user resumed during the call that runs: it does not pause again until the next one. */
        var callOverridden = false
        /** A cast of photos and videos (ScreenSource.Media). */
        val isMedia get() = source == ScreenSource.Media
        /** « Tester ma TV » ([runTest]). */
        val isTest get() = source == ScreenSource.Test
        /** The test's picture is on its way: its start is over. */
        var testLive = false
        /** What was known of the TVs and of the phone's encoder before the test loaded them ([release] puts it back). */
        var memories: RunMemories? = null
        /** A cast of photos and videos during a call: the video waits (the cast itself does not pause: nothing of the phone is sent). */
        val mediaCall = MutableStateFlow(false)
        /** The phone is locked or its screen off, as last heard. */
        var locked = false
        /** The TV is lost (SessionStatus.Lost): nothing is encoded until it is back. */
        var lost = false
        /** What the capture and the receiver were last told (paused or not, encoding nothing at all or not). */
        var captureOff = false
        var receiverPaused = false
        var idle = false
        /** The card the TV shows for the pause that holds (null: none, or none wanted), and the job that puts it up. */
        var card: TvCard? = null
        var cardJob: Job? = null
        /** The capture was asked for a card and not told to drop it yet. */
        var cardOnCapture = false
        val heat = ThermalGovernor()
        var heatStep = 0
        /** Its teardown started ([release]); [released] once it is over (the TV told, the sockets closed). */
        var releasing = false
        /** Cut short while it was starting ([cancelStarting]): only a new cast to the same TV waits for its teardown. */
        var cancelled = false
        val released = CompletableDeferred<Unit>()
        /**
         * The capture of the session this run replaces, still running until this run's own capture starts (the
         * service closes it then: one projection at a time). It keeps the service in the foreground meanwhile: a
         * single-app consent leaves Allcast in the background, where the service could not start again. Stopped by
         * this run's teardown when it ends without a capture of its own.
         */
        var handover: CaptureHandle? = null
        /** Its capture went to the run that replaces it ([handover]): its teardown leaves the capture alone. */
        var handedOver = false
        /**
         * The receiver's identity its first connection met ([CastConnection.peerIdentity]): every reconnection must
         * find it again ([reconnect]). Null when the receiver proves nothing: no attempt is then made on its own once
         * the phone left its network ([comeBack]). Memory only, dropped with the run.
         */
        var peer: String? = null
        /**
         * The device key the cast's receiver proved ([CastConnection.deviceIdentity], Google Cast's device
         * authentication), null when it proved none: a reconnection after signs of a restart, which no longer requires
         * [peer], must prove it again ([reconnect]). Memory only, dropped with the run.
         */
        var deviceKey: String? = null
        /** It goes on with Allcast's own cast on the same TV: nothing there is somebody else's, nothing is asked. */
        var continues = false
        /** What the user agreed to replace on the TV. */
        var agreed: RunningApp? = null
        /** What the TV announced without confirming it: asked before a protocol that does not read it itself takes the TV. */
        var unconfirmed: RunningApp? = null
        /** Before its consent: the TV, then the user, are asked whether it is in use ([askFirst]). */
        var asking = false
    }

    private var pending: MirrorRun? = null
    private var mirror: MirrorRun? = null

    /** Runs whose teardown is still going on (a TV that does not answer its TEARDOWN holds it for seconds). */
    private val releasing = LinkedHashSet<MirrorRun>()

    /**
     * « Dupliquer l’écran » on [device]: asks for the consent (and the microphone-free audio capture permission when
     * the sound goes to the TV), then connects ([onConsent]). [preferred]: the protocol the user picked on the home
     * screen, tried first; when it fails, the rest of the ranking follows (CastRegistry.mirrorOptions). Null, or a
     * protocol that cannot mirror [device]: the recommended one. False when no implemented protocol can mirror to it:
     * the caller says why (the device left, or none of its protocols receives a screen).
     *
     * [ScreenSource.Media]: the photos and videos chosen in Allcast. Nothing is asked: it replaces the running session
     * and connects at once ([Event.ShowConnecting] comes before this returns).
     */
    fun startMirroring(device: Device, source: ScreenSource, preferred: Protocol? = null): Boolean =
        start(device, source, preferred, "preferred by the user", ProtocolOrigin.Picked)

    /** [picked]: what the session says of [preferred] when it is not the recommended protocol. */
    private fun start(device: Device, source: ScreenSource, preferred: Protocol?, why: String, picked: ProtocolOrigin): Boolean {
        val options = registry.mirrorOptions(device)
        val recommended = options.firstOrNull() ?: return false
        val first = options.firstOrNull { it.protocol == preferred } ?: recommended
        val note = if (first !== recommended) "$why (recommended: ${recommended.protocol.name})" else null
        begin(MirrorRun(device, first.impl, source, note, if (first === recommended) ProtocolOrigin.Recommended else picked))
        return true
    }

    private fun begin(run: MirrorRun) {
        // Tapped again while the TV is asked: the same start goes on.
        pending?.takeIf { it.asking && it.device.id == run.device.id && it.source == run.source && it.impl === run.impl }?.let {
            run.scope.cancel()
            return
        }
        pending?.scope?.cancel()
        if (!askFirst(run)) proceed(run)
    }

    /** [run] starts for good: the consent, or for photos and videos the connection. */
    private fun proceed(run: MirrorRun) {
        if (run.isMedia || run.isTest) {
            // No consent to ask; one still asked for another run has nobody left to answer to.
            pending = null
            if (_requests.value is Request.Consent) _requests.value = null
            takeOver(run, null, audioGranted = true)
            return
        }
        pending = run
        scope.launch {
            // A session being torn down: the consent waits for its network teardown (a TV may serve one sender at a
            // time), a few seconds at most. A session that runs goes on until the consent is given ([onConsent]): a
            // consent declined or cancelled leaves it untouched. A start just cancelled is waited for after the
            // consent ([takeOver]): the dialog comes at once.
            awaitReleases { !it.cancelled }
            if (pending !== run) return@launch
            // A session whose capture runs keeps the service in the foreground (with its own notification): no
            // preparing then.
            if (mirror?.capture?.takeIf { it.ended.value == null } == null) host.prepareCapture()
            _requests.value = Request.Consent(run.source, host.settings().soundOnTv)
        }
    }

    // The TV already plays something for somebody (TvInUse).

    /**
     * When the TV announced that it is in use, asks it again, then the user, before the consent and before anything
     * reaches the TV that would interrupt it: [run] goes on by itself after that ([proceed]), or is dropped. False when
     * there is nothing to ask: the TV announced nothing, or this goes on with Allcast's own cast there.
     */
    private fun askFirst(run: MirrorRun): Boolean {
        val here = mirror?.takeIf { sameDevice(it.device, run.device) }
        run.continues = here != null && (_session.value != null || here.link != null)
        run.agreed = here?.agreed
        if (run.continues || TvInUse.announced(run.device).isEmpty()) return false
        pending = run
        run.asking = true
        // The consent of a start this one replaces has nobody left to answer to, nor has the service readied for it.
        if (_requests.value is Request.Consent) {
            _requests.value = null
            if (mirror?.capture?.takeIf { it.ended.value == null } == null) host.stopCapture(null)
        }
        run.scope.launch {
            // Allcast's own last session on this TV may still be closing: what runs there would be its own.
            awaitReleases { sameDevice(it.device, run.device) }
            val error = when (val d = decide(run)) {
                TvInUse.Decision.Start -> null
                is TvInUse.Decision.LetConnectionAsk -> { run.unconfirmed = d.app; null }
                is TvInUse.Decision.Ask -> replacing(run, d.app)
            }
            if (pending !== run) return@launch
            run.asking = false
            if (error == null) return@launch proceed(run)
            pending = null
            if (error is CastError.NotReplaced && error.unanswered) emit(Event.Notice(error.message))
            run.scope.cancel()
        }
        return true
    }

    /** What to do about what [run]'s TV announced, each protocol asked again at the same time, [IN_USE_WAIT_MS] at most. */
    private suspend fun decide(run: MirrorRun): TvInUse.Decision = coroutineScope {
        val ownEcho = run.device.endpoint(Protocol.AirPlay)?.host?.let { ownAirPlay[it] }?.let { host.now() - it < OWN_ECHO_MS } == true
        val announced = TvInUse.announced(run.device, withoutAirPlay = ownEcho)
        if (announced.isEmpty()) return@coroutineScope TvInUse.Decision.Start
        val answers = announced.keys.map { p ->
            async {
                val endpoint = run.device.endpoint(p)!!
                val network = host.network(endpoint.host)
                p to if (LanExit.refusal(endpoint.host, network, host.localAddress) != null) TvAnswer.Silent
                else try {
                    withTimeoutOrNull(IN_USE_WAIT_MS) { registry[p]?.inUse(endpoint, network) } ?: TvAnswer.Silent
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    TvAnswer.Silent
                }
            }
        }.awaitAll().toMap()
        val d = TvInUse.decide(announced, answers, run.impl.protocol.takeIf { run.impl.asksBeforeTakingOver })
        log(
            run.device, null, CastJournal.Step.Begin, CastJournal.Outcome.Ok,
            detail = "the TV announced it is in use; asked again: " + answers.entries.joinToString { (p, a) ->
                "${p.name} " + when (a) {
                    TvAnswer.Free -> "free now"
                    is TvAnswer.Runs -> "in use"
                    TvAnswer.Silent -> "no answer"
                }
            },
        )
        d
    }

    /**
     * Before [run] takes the TV: [app] is what runs there for somebody else, null when nothing does. Null when it may go
     * on (nothing runs, the user agreed already, or agrees now), else why not: the user keeps it, or did not answer in
     * [BUSY_LIMIT_MS] (nothing may wait longer with the phone's screen captured and a service in the foreground).
     */
    private suspend fun replacing(run: MirrorRun, app: RunningApp?): CastError? {
        run.unconfirmed = null
        if (app == null || run.continues || run.agreed?.let { TvInUse.covers(it, app) } == true) return null
        val answer = CompletableDeferred<Boolean>()
        busyAnswer?.complete(false)
        busyAnswer = answer
        _busyQuestion.value = BusyQuestion(run.device.id, run.device.name, app.name, run.isTest)
        val yes = try {
            withTimeoutOrNull(BUSY_LIMIT_MS) { answer.await() }
        } finally {
            if (busyAnswer === answer) { busyAnswer = null; _busyQuestion.value = null }
        }
        // Never the app's name: it may be what somebody watches.
        log(
            run.device, null, CastJournal.Step.Begin, if (yes == true) CastJournal.Outcome.Ok else CastJournal.Outcome.Cancelled,
            detail = "the TV is in use: " + when (yes) {
                true -> "the user replaces what runs"
                false -> "the user keeps what runs"
                null -> "no answer from the user in ${BUSY_LIMIT_MS / 1000} s"
            },
        )
        if (yes != true) return CastError.NotReplaced(unanswered = yes == null)
        run.agreed = app
        return null
    }

    private var busyAnswer: CompletableDeferred<Boolean>? = null

    /**
     * Gives up a cast that is not past [askFirst] yet, with its question: nothing of it reached the TV. [mediaOnly]: only
     * one of photos and videos. A test has its own end ([cancelTest]).
     */
    fun cancelAsked(mediaOnly: Boolean = false) {
        val run = pending?.takeIf { it.asking && !it.isTest && (it.isMedia || !mediaOnly) } ?: return
        pending = null
        run.scope.cancel()
    }

    /** The answer to [busyQuestion]: replace what runs on the TV, or keep it (the cast then does not start). */
    fun answerBusy(replace: Boolean) {
        busyAnswer?.complete(replace)
    }

    /**
     * When Allcast's last AirPlay session on each TV (its address) ended: the TV may still say that one is active.
     * In memory only.
     */
    private val ownAirPlay = HashMap<String, Long>()

    private fun noteOwnAirPlay(run: MirrorRun) {
        if (run.impl.protocol == Protocol.AirPlay) run.device.endpoint(Protocol.AirPlay)?.let { ownAirPlay[it.host] = host.now() }
    }

    /**
     * Waits until the sessions being torn down that [which] picks are, [RELEASE_WAIT_MS] at most (then they finish on
     * their own). [also]: one whose teardown is starting.
     */
    private suspend fun awaitReleases(also: MirrorRun? = null, which: (MirrorRun) -> Boolean) {
        val runs = (releasing.toList() + listOfNotNull(also)).distinct().filter { !it.released.isCompleted && which(it) }
        if (runs.isEmpty()) return
        val done = withTimeoutOrNull(RELEASE_WAIT_MS) { runs.forEach { it.released.await() } }
        if (done == null) runs.filter { !it.released.isCompleted }.forEach { r ->
            log(r.device, r.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, CastError.Timeout("teardown still going after ${RELEASE_WAIT_MS} ms"))
        }
    }

    /**
     * The consent dialog's answer: [grant] null when the user declined, or when it went with the app swiped away
     * (nothing happens then, and a session that runs or connects goes on). [audioGranted]: whether
     * RECORD_AUDIO is granted (when refused, the session runs without the phone's sound).
     */
    fun onConsent(grant: ProjectionGrant?, audioGranted: Boolean = host.hasAudioPermission()) {
        _requests.value = null
        // A start that is not at its consent yet (askFirst) is not what this answers to.
        val run = pending?.takeIf { !it.asking } ?: return
        pending = null
        if (grant == null) {
            host.stopCapture(null)
            run.scope.cancel()
            return
        }
        takeOver(run, grant, audioGranted)
    }

    /** [run] starts, with the consent it needs ([grant], null for photos and videos). */
    private fun takeOver(run: MirrorRun, grant: ProjectionGrant?, audioGranted: Boolean) {
        // One session at a time: the new one replaces the running one, now that nothing is left to ask. Its capture
        // stops at once; the new session waits for its network teardown, a few seconds at most.
        val old = mirror
        // The cast it went on with ended while the consent was open: what runs there now may be somebody else's.
        if (old == null || !sameDevice(old.device, run.device)) run.continues = false
        if (old != null) {
            run.handover = (old.capture ?: old.handover)?.takeIf { it.ended.value == null }
            old.handedOver = run.handover != null
            scope.launch(start = CoroutineStart.UNDISPATCHED) { end(old, null) }
        }
        mirror = run
        // The old session's pages close in this same turn: straight to « Connexion en cours », never home in between.
        if (run.isMedia) showConnecting(run)
        if (run.isTest) _tvTest.value = TvTest(run.device.id, run.impl.protocol, TvTest.Phase.Connecting)
        run.startJob = run.scope.launch {
            // The session replaced, one stopped just before (photos and videos have no consent to wait for it, [begin]),
            // and a start cancelled just before on this TV, which may still be undone there. On another TV that does not
            // matter: a TV that does not answer holds nobody else.
            awaitReleases(old) { !it.cancelled || it.device.id == run.device.id }
            if (mirror !== run) return@launch
            runMirror(run, grant, audioGranted)
        }
    }

    private fun showConnecting(run: MirrorRun) {
        _connect.value = ConnectState(run.device.id, run.impl.protocol, 0)
        emit(Event.ShowConnecting(run.device.id))
    }

    private suspend fun runMirror(run: MirrorRun, grant: ProjectionGrant?, audioGranted: Boolean) {
        if (run.isTest) return runTest(run)
        val id = run.device.id
        val settings = host.settings()
        // The « Son sur la TV » setting is about the phone's sound: a video chosen for the TV has its own.
        val soundOnTv = settings.soundOnTv || run.isMedia
        val sound = soundOnTv && audioGranted
        run.syncMs = SoundSync.clamp(settings.soundSyncMs)
        if (soundOnTv && !audioGranted) emit(Event.Notice(R.string.cast_sound_needs_permission))
        log(run.device, null, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = CastJournal.endpoints(run.device))
        run.preferred?.let { log(run.device, run.impl.protocol, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = it) }
        if (run.isMedia) {
            log(run.device, run.impl.protocol, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = "photos and videos chosen in Allcast: no screen capture")
        } else showConnecting(run)
        val started = if (grant == null) host.startMedia(sound, settings.quality) else host.startCapture(grant, run.source, sound, settings.quality)
        val capture = when (val r = started) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> {
                log(run.device, null, CastJournal.Step.Capture, CastJournal.Outcome.Failed, r.error)
                return failMirror(run, r.error)
            }
        }
        run.capture = capture
        // The capture's own lines (the sound's capture, the phone's mute) from the start, not only once it is live.
        run.scope.launch {
            capture.notes.collect { log(run.device, run.impl.protocol, CastJournal.Step.Capture, CastJournal.Outcome.Ok, detail = it) }
        }
        // The protocol picked (or recommended) first, then the rest of the fixed ranking, each once, until one mirrors:
        // « Connexion en cours » stays up and names the protocol being tried. Only the last failure is shown.
        val tried = HashSet<Protocol>()
        val firstTried = run.impl.protocol
        while (true) {
            val error = attemptMirror(run, capture) ?: break
            tried += run.impl.protocol
            // The capture itself died (the system stopped the projection, the encoder failed): no protocol can get
            // past it, say so rather than starting the next one on a dead capture.
            capture.ended.value?.let { dead ->
                log(run.device, run.impl.protocol, CastJournal.Step.Capture, CastJournal.Outcome.Ended, dead)
                return failMirror(run, dead)
            }
            val next = fallback(run.device, Capability.Mirror, error, tried)
            if (next == null || mirror !== run) return failMirror(run, error)
            run.impl = next
            _connect.value = ConnectState(id, next.protocol, 0)
        }
        _connect.update { c -> c?.copy(step = 3) }
        _connect.value = null
        _media.value = capture.media?.state?.value
        _session.value = ScreenSession(
            id, run.impl.protocol, run.source, host.now(), soundOnTv = soundOnTv,
            soundNeedsPermission = soundOnTv && !audioGranted, soundCarried = capture.soundCarried?.value,
            soundSync = run.link?.connection?.setSoundSync(run.syncMs),
            delayed = run.link?.connection?.capabilities?.delayedMirror == true,
            origin = if (tried.isEmpty()) run.origin else ProtocolOrigin.Fallback(firstTried),
        )
        emit(Event.ShowSession)
        watch(run, capture)
    }

    /**
     * « Tester ma TV » on [device] (cast/TvTest.kt): a cast like any other, of a test picture, through the protocol chosen
     * ([preferred], else the recommended one) and that one only: another one after it would not answer the question.
     * [tvTest] follows it. [wifi] reads the phone's Wi-Fi. False when a cast or a test runs or starts, or no protocol
     * mirrors to [device].
     */
    fun startTest(device: Device, preferred: Protocol?, wifi: suspend () -> WifiLink?): Boolean {
        // Tapped again while the TV is asked whether it is in use: the same test goes on.
        if (pending?.let { it.isTest && it.asking && it.device.id == device.id } == true) return true
        if (casting) return false
        testWifi = wifi
        if (!start(device, ScreenSource.Test, preferred, "for the TV test", ProtocolOrigin.Picked)) return false
        return true
    }

    private var testWifi: suspend () -> WifiLink? = { null }

    /** The test that runs ends here, for [why]; nothing without one. */
    fun cancelTest(why: TvTestStop = TvTestStop.User) {
        // Not started yet: the TV, or the user, is still asked whether it is in use ([askFirst]).
        pending?.takeIf { it.isTest }?.let { pending = null; it.scope.cancel() }
        mirror?.takeIf { it.isTest }?.let { endTest(it, TvTest.Phase.Stopped(why)) }
    }

    /** The test's page closed: a test that runs ends, and what it said is forgotten. */
    fun closeTest() {
        cancelTest()
        _tvTest.value = null
    }

    /** The test of [run], from its start to its end: every way out is [endTest]. */
    private suspend fun runTest(run: MirrorRun) {
        val phone = host.phone
        val protocol = run.impl.protocol
        val began = host.now()
        log(run.device, protocol, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = "TV test: a test picture made by Allcast, nothing of the phone")
        run.scope.launch { phone.inCall.first { it }; endTest(run, TvTest.Phase.Stopped(TvTestStop.Call)) }
        run.scope.launch { phone.locked.first { it }; endTest(run, TvTest.Phase.Stopped(TvTestStop.Locked)) }
        // The phone says its status at once; a phone that does not is not waited for.
        var heat = withTimeoutOrNull(THERMAL_WAIT_MS) { phone.thermal.first() } ?: ThermalGovernor.NONE
        if (heat >= ThermalGovernor.SEVERE) return endTest(run, TvTest.Phase.Stopped(TvTestStop.Hot))
        run.scope.launch { phone.thermal.collect { heat = maxOf(heat, it) } }
        // The time the user takes, to type the TV's code or to say whether to replace what it plays, is not the TV's.
        var userAsked = false
        run.scope.launch { combine(_pin, _busyQuestion) { pin, busy -> pin != null || busy != null }.first { it }; userAsked = true }

        val settings = host.settings()
        val capture = when (val r = host.startTest(settings.quality)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> {
                log(run.device, null, CastJournal.Step.Capture, CastJournal.Outcome.Failed, r.error)
                return endTest(run, TvTest.Phase.Stopped(TvTestStop.Capture))
            }
        }
        run.capture = capture
        run.scope.launch {
            capture.notes.collect { log(run.device, protocol, CastJournal.Step.Capture, CastJournal.Outcome.Ok, detail = it) }
        }
        attemptMirror(run, capture)?.let { error ->
            return endTest(run, when {
                capture.ended.value != null -> TvTest.Phase.Stopped(TvTestStop.Capture)
                error == CastError.PairingCancelled || error == CastError.NotReplaced(unanswered = false) -> TvTest.Phase.Stopped(TvTestStop.User)
                else -> TvTest.Phase.Failed(error)
            })
        }
        if (mirror !== run) return
        run.testLive = true
        run.memories = RunMemories.now()
        val connectMs = (host.now() - began).takeIf { !userAsked }
        val connection = run.link?.connection
        val remote = capture.test
        val plan = remote?.plan
        if (connection == null || plan == null) return endTest(run, TvTest.Phase.Stopped(TvTestStop.Capture))
        val steps = TvTestSteps.of(plan.ladder)

        var rung: Rung? = null
        var progress = 0f
        fun show() {
            if (mirror === run) _tvTest.value = TvTest(run.device.id, protocol, TvTest.Phase.Running(rung, progress))
        }
        show()
        var wifi: WifiLink? = null
        val reading = run.scope.launch { quietly { wifi = testWifi() } }
        val tester = TvTester(remote, { heat >= ThermalGovernor.SEVERE }, { rung = it; show() }, { progress = it; show() })
        fun conclude(lost: Boolean) {
            val report = TvTestReport(
                protocol, delayed = connection.capabilities.delayedMirror || !plan.adaptive, planned = steps, steps = tester.measures.toList(),
                connectMs = connectMs, agreed = plan.agreed, maxLines = plan.maxLines, thermal = heat,
                stoppedByHeat = tester.stoppedByHeat, lost = lost, wifi = wifi,
            )
            val result = TvTestJudge.judge(report, TvTestSetup(settings.quality, settings.maxResolution))
            report.steps.forEach { log(run.device, protocol, CastJournal.Step.Link, CastJournal.Outcome.Ok, detail = "TV test ${TvTestJudge.describe(it)}") }
            log(
                run.device, protocol, CastJournal.Step.Link, CastJournal.Outcome.Ok,
                detail = "TV test: ${result.verdict}, best ${result.best ?: "none"}, limit ${result.limit ?: "none"}, advice ${result.advice.kind}, thermal status $heat",
            )
            endTest(run, TvTest.Phase.Done(result))
        }
        run.scope.launch {
            when (val st = connection.link.first { it is LinkState.Lost || it is LinkState.Closed }) {
                is LinkState.Lost -> {
                    log(run.device, protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, st.error)
                    if (mirror === run) conclude(lost = true)
                }
                else -> endTest(run, TvTest.Phase.Stopped(TvTestStop.ByTv))
            }
        }
        run.scope.launch {
            capture.ended.first { it != null }
            endTest(run, TvTest.Phase.Stopped(TvTestStop.Capture))
        }
        tester.run(plan)
        reading.cancel()
        if (mirror === run) conclude(lost = false)
    }

    /** The one end of a test: [phase] is what its page shows, then the teardown of any cast. */
    private fun endTest(run: MirrorRun, phase: TvTest.Phase) {
        if (mirror !== run) return
        mirror = null
        _tvTest.value = TvTest(run.device.id, run.impl.protocol, phase)
        if (phase is TvTest.Phase.Stopped) log(run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, detail = "TV test stopped: ${phase.why}")
        if (phase is TvTest.Phase.Failed) log(run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, detail = "TV test: not reached")
        // The code screen over the test's page has nothing to wait for any more.
        if (_pin.value != null) {
            pinAnswer?.complete(null)
            _pin.value = null
            emit(Event.LeaveCastFlow)
        }
        if (!run.testLive) {
            run.scope.cancel()
            run.cancelled = true
        }
        scope.launch { release(run) }
    }

    /** [run] is torn down by another way (a new cast): its test is over. */
    private fun testCut(run: MirrorRun) {
        if (mirror?.isTest == true) return
        _tvTest.update { t -> if (t?.running == true) t.copy(phase = TvTest.Phase.Stopped(TvTestStop.User)) else t }
    }

    /** Connects through [MirrorRun.impl] and starts mirroring: null once the picture is on its way, else why not. */
    private suspend fun attemptMirror(run: MirrorRun, capture: CaptureHandle): CastError? {
        run.unconfirmed?.takeIf { !run.impl.asksBeforeTakingOver }?.let { app -> replacing(run, app)?.let { return it } }
        val link = when (val r = open(run.device, run.impl, run.scope, showProgress = true, starting = run)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r.error
        }
        run.link = link
        run.peer = link.connection.peerIdentity
        run.deviceKey = link.connection.deviceIdentity
        _connect.update { c -> c?.copy(step = maxOf(c.step, ConnectStep.Sending.ordinal)) }
        // The stream starts with the sound sync the user set (the picture's share of it is fixed for its life).
        link.connection.setSoundSync(run.syncMs)
        return when (val r = link.connection.startMirroring(capture)) {
            is CastResult.Ok -> {
                log(run.device, run.impl.protocol, CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok)
                null
            }
            is CastResult.Err -> {
                log(run.device, run.impl.protocol, CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, r.error)
                run.link = null
                withContext(NonCancellable) {
                    quietly { link.connection.stopMirroring() }
                    link.close()
                }
                // Turned down for somebody else's session: the one the TV says is active is theirs.
                if ((r.error as? CastError.Refused)?.why != CastError.Why.Busy) noteOwnAirPlay(run)
                r.error
            }
        }
    }

    private suspend fun failMirror(run: MirrorRun, error: CastError) {
        if (mirror !== run) return
        mirror = null
        _tvVolume.value = null
        _media.value = null
        _connect.value = null
        _pin.value = null
        release(run)
        emit(Event.LeaveCastFlow)
        if (error != CastError.PairingCancelled && error != CastError.NotReplaced(unanswered = false)) {
            emit(Event.Notice(if (run.isMedia && error is CastError.CaptureFailed) R.string.cast_error_media else error.message))
        }
    }

    /**
     * Ends [run]: its own capture first (local and instant: the next session never finds it running, and no later
     * step of this teardown can touch the next session's capture), then the connection (the TV told, which can take
     * seconds), then its coroutines.
     *
     * Cut short while it was starting ([MirrorRun.cancelled], never from within its own coroutines, which would wait for
     * themselves), it is released only once its start has ended, [RELEASE_WAIT_MS] at most: the
     * protocol may still have to undo it on the TV (Google Cast stops the app it was launching), which must come before
     * a new cast to that TV, or it would end that one.
     */
    private suspend fun release(run: MirrorRun) {
        if (run.releasing) return
        run.releasing = true
        if (run.isTest) testCut(run)
        releasing += run
        withContext(NonCancellable) {
            try {
                // A capture handed over to the next run is its to stop; a handover this run never replaced is stopped.
                if (!run.handedOver) host.stopCapture(run.capture ?: run.handover)
                run.linkJob?.cancel()
                run.link?.let { l ->
                    val t0 = host.now()
                    // Ended by the TV, maybe for another sender: a session it then says is active is not Allcast's.
                    val ours = l.connection.link.value != LinkState.Closed
                    quietly { l.connection.stopMirroring() }
                    l.close()
                    if (ours) noteOwnAirPlay(run)
                    log(run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, detail = "closed by Allcast in ${host.now() - t0} ms")
                }
                run.link = null
                run.scope.cancel()
                if (run.cancelled) withTimeoutOrNull(RELEASE_WAIT_MS) { run.startJob?.join() }
            } finally {
                run.memories?.restore()
                releasing -= run
                run.released.complete(Unit)
            }
        }
    }

    /** Follows a live session: stats, preview, protected content, the end of the capture, the link. */
    private fun watch(run: MirrorRun, capture: CaptureHandle) {
        run.scope.launch {
            // Only while the session page shows it: the capture makes no preview picture that nobody looks at.
            _preview.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { watched ->
                if (watched) capture.preview.collect { _preview.value = it }
            }
        }
        capture.media?.let { media ->
            run.scope.launch {
                combine(media.state, run.mediaCall) { s, call -> s.copy(inCall = call) }.collect { if (mirror === run) _media.value = it }
            }
            run.scope.launch {
                var own: PhotoOnTv? = null
                try {
                    media.photo.collect { if (mirror === run) { own = it; _photo.value = it } }
                } finally {
                    // Its picture goes with the cast; not the next one's.
                    own?.let { _photo.compareAndSet(it, null) }
                }
            }
        }
        capture.contentHidden?.let { hidden ->
            run.scope.launch {
                hidden.collect { h ->
                    hold(run, PauseReason.Hidden, h, if (h) "the shared app went out of sight (single app)" else "the shared app is in sight again")
                }
            }
        }
        // « Private apps »: a private app in sight is held as a pause; the phone's texts name it, the journal does not.
        // The hold lasts as long as the TV is hidden (privateHidden: a little longer than the name), so that a pause
        // still holding afterwards (the user's) gets its own card once the Private card is gone, not before.
        val hidden = capture.privateHidden
        capture.privateApp?.let { app ->
            run.scope.launch {
                app.collect { label ->
                    _session.update { it?.copy(privateApp = label) }
                    if (hidden == null || label != null) {
                        hold(run, PauseReason.Private, label != null, if (label != null) "a private app is in front (whole screen)" else "no private app in front any more")
                    }
                }
            }
        }
        hidden?.let { h ->
            run.scope.launch {
                h.collect { on -> hold(run, PauseReason.Private, on, if (on) "a private app is in front (whole screen)" else "no private app in front any more") }
            }
        }
        capture.privateGuard?.let { guard ->
            run.scope.launch { guard.collect { g -> _session.update { it?.copy(privateGuard = g) } } }
        }
        _session.update { it?.copy(tvCard = capture.cardsOnTv) }
        capture.soundCarried?.let { carried ->
            run.scope.launch { carried.collect { c -> _session.update { it?.copy(soundCarried = c) } } }
        }
        capture.reach?.let { reach ->
            run.scope.launch { reach.collect { r -> _session.update { it?.copy(reach = r) } } }
        }
        capture.autoLevel?.let { level ->
            run.scope.launch { level.collect { a -> _session.update { it?.copy(auto = a) } } }
        }
        run.scope.launch {
            capture.protectedContent.collect { prot ->
                _session.update { s ->
                    when {
                        s == null -> null
                        prot && s.status == SessionStatus.Live -> s.copy(status = SessionStatus.Protected)
                        !prot && s.status == SessionStatus.Protected -> s.copy(status = SessionStatus.Live)
                        else -> s
                    }
                }
            }
        }
        run.scope.launch {
            val e = capture.ended.first { it != null }
            // Closed by this run's own teardown: not news.
            if (mirror !== run) return@launch
            // Android 15 QPR1 and later stop the projection when the phone locks: say so, rather than a bare « stopped ».
            // Photos and videos go on when it locks: the lock is no reason there.
            val locked = !run.isMedia && (run.locked || host.phone.lockedNow())
            log(run.device, run.impl.protocol, CastJournal.Step.Capture, CastJournal.Outcome.Ended, e, if (locked) "the phone locked (${e?.detail})" else null)
            end(
                run,
                when {
                    run.isMedia -> R.string.cast_media_stopped
                    locked -> R.string.cast_stopped_locked
                    else -> R.string.cast_capture_stopped
                },
            )
        }
        run.scope.launch {
            // The connection changes on reconnection: follow the current one's figures.
            val linkStats = run.links.flatMapLatest { it?.connection?.mirrorStats ?: flowOf(MirrorLinkStats()) }
            combine(capture.stats, linkStats) { c, l -> stats(c, l) }.collect { st -> _session.update { it?.copy(stats = st) } }
        }
        run.linkJob = run.scope.launch { followLink(run, capture, retryFirst = false) }
        run.scope.launch {
            // The keys drive the TV only while its sound is the phone's: a session live, its sound sent. Never while
            // paused (by the user, a call, the lock screen or heat) or lost: the keys are then the phone's own.
            val volume = run.links.flatMapLatest { it?.connection?.tvVolume ?: flowOf(null) }
            val keysOnTv = _session.map { s ->
                s != null && s.status != SessionStatus.Lost && s.status != SessionStatus.Paused && s.soundToTv(true)
            }.distinctUntilChanged()
            combine(volume, keysOnTv) { v, on ->
                if (on) v else null
            }.collect { v ->
                if (mirror !== run) return@collect
                val was = _tvVolume.value
                _tvVolume.value = v
                if ((was == null) != (v == null) && run.keyLines++ < MAX_KEY_LINES) {
                    log(
                        run.device, run.impl.protocol, CastJournal.Step.Status, CastJournal.Outcome.Ok,
                        detail = if (v != null) "the phone's volume keys drive the TV's volume (now ${v.describe()}); the phone's own volume is left as it is"
                        else "the phone's volume keys are back on the phone (cast paused or TV lost, the TV's volume cannot be driven, or its sound is not the phone's now)",
                    )
                }
            }
        }
        run.scope.launch { followVolume(run) }
        guard(run, capture)
    }

    // What pauses or lightens a live session besides the user: a call, the lock screen, the heat, a lost TV.

    /**
     * Follows the phone's call, lock and heat for [run] (host.phone), as long as it runs. A cast of photos and videos
     * sends nothing of the phone: the lock screen and a call pause nothing, but a video waits for the end of the call.
     */
    private fun guard(run: MirrorRun, capture: CaptureHandle) {
        val phone = host.phone
        run.scope.launch {
            phone.inCall.collectLatest { inCall ->
                if (run.isMedia) {
                    if (inCall) {
                        if (!run.callOverridden) mediaCall(run, true, "a call rings or runs")
                    } else {
                        if (run.mediaCall.value || run.callOverridden) delay(CALL_END_GRACE_MS)
                        run.callOverridden = false
                        mediaCall(run, false, "the call ended")
                    }
                } else if (inCall) {
                    if (!run.callOverridden) hold(run, PauseReason.Call, true, "a call rings or runs")
                } else {
                    // The dialer still shows « Call ended » and the caller's name for a moment after the hang-up (and
                    // some phones pass through the normal mode between ringing and the call): resume a little later. The
                    // user's own resume is forgotten no sooner: it holds through that passage.
                    if (PauseReason.Call in run.holds || run.callOverridden) delay(CALL_END_GRACE_MS)
                    run.callOverridden = false
                    hold(run, PauseReason.Call, false, "the call ended")
                }
            }
        }
        run.scope.launch {
            phone.locked.collect { locked ->
                run.locked = locked
                if (run.isMedia) return@collect
                hold(run, PauseReason.Locked, locked, if (locked) "the phone locked or its screen went off" else "the phone was unlocked")
            }
        }
        run.scope.launch {
            phone.thermal.collectLatest { status ->
                run.heat.onStatus(status, host.now())
                heat(run, capture)
                while (true) {
                    val at = run.heat.nextCheckAt() ?: break
                    delay((at - host.now()).coerceAtLeast(0))
                    run.heat.onTick(host.now())
                    heat(run, capture)
                }
            }
        }
    }

    /** Follows [run]'s ThermalGovernor: the encoder's step, and the pause at CRITICAL. */
    private fun heat(run: MirrorRun, capture: CaptureHandle) {
        if (mirror !== run) return
        val g = run.heat
        // Paused first, resumed last: the encoder is not restarted while it runs into a pause (see below).
        if (g.critical) hold(run, PauseReason.Heat, true, "thermal status ${g.status}")
        if (g.step != run.heatStep) {
            val what = when (g.step) {
                0 -> "back to the Quality setting"
                1 -> "fewer frames per second"
                else -> "fewer frames per second and fewer lines"
            }
            log(run.device, run.impl.protocol, CastJournal.Step.Thermal, CastJournal.Outcome.Ok, detail = "thermal status ${g.status}: quality step ${run.heatStep} → ${g.step} ($what)")
            run.heatStep = g.step
            // A new encoder started while the capture is off would get no frame at all (the paused picture is not
            // drawn again) and the TV nothing to repeat: the step waits for the capture to run (applyHolds). With the
            // TV card, the card is drawn into the new encoder at once: the step goes now.
            if (!run.captureOff || capture.cardsOnTv) capture.setHeatStep(g.step)
            _session.update { it?.copy(heatStep = g.step) }
        }
        if (!g.critical) hold(run, PauseReason.Heat, false, "thermal status ${g.status}")
    }

    /** A cast of photos and videos: a call begins or ends ([on]), and its video, if one plays, waits or goes on. */
    private fun mediaCall(run: MirrorRun, on: Boolean, why: String) {
        if (mirror !== run || run.mediaCall.value == on) return
        run.mediaCall.value = on
        log(run.device, run.impl.protocol, CastJournal.Step.Pause, if (on) CastJournal.Outcome.Started else CastJournal.Outcome.Ended,
            detail = "${PauseReason.Call.name}: $why (a video waits; photos stay)")
        holdMedia(run)
    }

    /** Tells [run]'s video to stand still, or to go on: a pause, a lost TV until its receiver runs again, a call. */
    private fun holdMedia(run: MirrorRun) {
        run.capture?.media?.setHeld(run.holds.isNotEmpty() || run.lost || run.mediaCall.value)
    }

    /** Adds or lifts the pause [reason] of [run] (journalled when it changes). */
    private fun hold(run: MirrorRun, reason: PauseReason, on: Boolean, why: String) {
        if (mirror !== run || (reason in run.holds) == on) return
        if (on) run.holds += reason else run.holds -= reason
        log(run.device, run.impl.protocol, CastJournal.Step.Pause, if (on) CastJournal.Outcome.Started else CastJournal.Outcome.Ended, detail = "${reason.name}: $why")
        applyHolds(run)
    }

    /**
     * Puts the capture, the receiver and the session in step with [run]'s pauses and its loss: the capture stops
     * encoding the screen while any pause holds or the TV is lost; the receiver is told about pauses (not about a loss,
     * it is gone); the session says the first reason (PauseReason.shown) and counts the paused time out of its clock.
     *
     * With the TV card (CaptureHandle.cardsOnTv), a pause shows its card ([TvCard.forPause]) instead of the frozen
     * screen: the capture stops drawing the screen, draws the card (again and again while it shows) and waits for its
     * key frame, then the receiver is told (PauseCard): the card's pictures and the silence keep going to it, whatever
     * the protocol, so that it shows the card. Once the card went for [CARD_SETTLE_MS] and
     * finished moving ([TvCard.moveMs]: minutes, none on a hot phone), a hot phone, or a receiver that
     * takes nothing while paused (Google Cast: it keeps the card it shows), stops encoding until the pause ends. A lost
     * TV gets no card (it is gone).
     */
    private fun applyHolds(run: MirrorRun) {
        if (mirror !== run) return
        val capture = run.capture
        val reason = PauseReason.shown(run.holds)
        // The video stops before the card shows, and goes on once the pictures flow again (below).
        val off = run.holds.isNotEmpty() || run.lost
        if (off) holdMedia(run)
        if (capture != null && capture.cardsOnTv && !run.lost) {
            val want = reason?.let(TvCard::forPause)
            when {
                want != null && want != run.card -> showCard(run, capture, want)
                want == null && run.card != null -> {
                    run.cardJob?.cancel()
                    run.cardJob = null
                    run.card = null
                    holdsWithoutCard(run)
                }
                want == null -> holdsWithoutCard(run)
            }
        } else {
            // No card (no GL relay), or lost: the TV keeps the last picture, or is gone.
            run.cardJob?.cancel()
            run.cardJob = null
            run.card = null
            holdsWithoutCard(run)
        }
        if (!off) holdMedia(run)
        val now = host.now()
        _session.update { s ->
            if (s == null) return@update null
            val since = s.pausedSince
            s.copy(
                status = when {
                    run.lost -> SessionStatus.Lost
                    reason != null -> SessionStatus.Paused
                    run.capture?.protectedContent?.value == true -> SessionStatus.Protected
                    else -> SessionStatus.Live
                },
                pauseReason = reason,
                // Known once the capture's encoder started (the GL relay or not): kept up to date at each change.
                tvCard = run.capture?.cardsOnTv ?: s.tvCard,
                pausedSince = if (reason == null) null else since ?: now,
                pausedTotalMs = if (reason == null && since != null) s.pausedTotalMs + now - since else s.pausedTotalMs,
            )
        }
    }

    /**
     * Nothing at all is encoded when nobody takes the paused stream: the TV lost, the phone too hot, or a receiver that
     * takes nothing while paused. With a card, only once it went for [CARD_SETTLE_MS] and finished moving ([showCard]).
     */
    private fun idleWanted(run: MirrorRun): Boolean =
        (run.holds.isNotEmpty() || run.lost) && (run.lost || PauseReason.Heat in run.holds ||
            run.link?.connection?.capabilities?.framesWhilePaused == false)

    /**
     * Shows [card] on the TV for the pause that holds (entering a pause, or its reason changed): the idle lifted, the
     * screen stopped, the card drawn and its key frame awaited, the receiver told after it (the card's pictures keep
     * going), then idle if wanted (a hot phone, a receiver that takes nothing while paused), once the card went for
     * [CARD_SETTLE_MS] and as long as it moves, unchanged: the encoder does not run for the whole pause (a locked phone overnight).
     */
    private fun showCard(run: MirrorRun, capture: CaptureHandle, card: TvCard) {
        run.cardJob?.cancel()
        run.card = card
        setIdle(run, false)
        if (!run.captureOff) {
            run.captureOff = true
            capture.setPaused(true)
        }
        run.cardOnCapture = true
        run.cardJob = run.scope.launch {
            val conn = run.link?.connection
            // A receiver already paused (the reason changed) takes the new card's key frame: unpaused for it first.
            if (run.receiverPaused && conn?.capabilities?.framesWhilePaused == false) {
                run.receiverPaused = false
                conn.setMirrorPaused(false)
            }
            val pts = capture.showCard(card)
            if (pts == null) {
                log(run.device, run.impl.protocol, CastJournal.Step.Pause, CastJournal.Outcome.Failed,
                    detail = "the « Paused » card was not encoded in time: it is drawn again and keeps going, the TV may show it late")
            }
            if (!run.lost) {
                run.receiverPaused = true
                run.link?.connection?.setMirrorPaused(true, PauseCard(pts))
            }
            if (idleWanted(run)) {
                // The card's pictures go on a while first: a receiver shows a frame once later ones pushed it through
                // its decoder and its clock (the sound's) reached it. Stopped at once, the TV would keep the screen.
                delay(CARD_SETTLE_MS)
                // A card that moves goes on as long as it does, unless the phone is too hot: the TV then keeps it as it is.
                var left = card.moveMs
                while (left > 0 && PauseReason.Heat !in run.holds) {
                    delay(CARD_MOVE_CHECK_MS)
                    left -= CARD_MOVE_CHECK_MS
                }
                if (mirror === run && run.card == card && idleWanted(run)) setIdle(run, true)
            }
        }
    }

    /** Today's steps without a card: the capture paused or resumed, idle, the receiver told. */
    private fun holdsWithoutCard(run: MirrorRun) {
        val captureOff = run.holds.isNotEmpty() || run.lost
        // Nothing at all is encoded when nobody takes the paused stream: the TV is lost or the phone too hot, or the
        // receiver takes nothing while paused. Lifted before the pictures flow again, set once they stopped.
        val idle = idleWanted(run)
        if (!idle) setIdle(run, false)
        // The card goes before the screen comes back (a resume, or a TV back with nothing holding).
        if (!captureOff && run.cardOnCapture) {
            run.cardOnCapture = false
            run.capture?.let { c -> run.scope.launch(start = CoroutineStart.UNDISPATCHED) { c.showCard(null) } }
        }
        if (captureOff != run.captureOff) {
            run.captureOff = captureOff
            // A heat step taken while it was off, before the frames flow again (a no-op when unchanged).
            if (!captureOff) run.capture?.setHeatStep(run.heatStep)
            run.capture?.setPaused(captureOff)
            if (!captureOff) run.capture?.requestKeyFrame()
        }
        if (idle) setIdle(run, true)
        val receiverPaused = run.holds.isNotEmpty()
        if (!run.lost && receiverPaused != run.receiverPaused) {
            run.receiverPaused = receiverPaused
            run.link?.connection?.let { c -> run.scope.launch { c.setMirrorPaused(receiverPaused) } }
        }
    }

    /** Tells [run]'s capture to encode nothing at all ([idle]) or to encode again, when that changes. */
    private fun setIdle(run: MirrorRun, idle: Boolean) {
        if (run.idle == idle) return
        run.idle = idle
        run.capture?.setIdle(idle)
    }

    /**
     * The TV is lost ([lost]) or back: encoding stops while it is lost, and starts again once it is back. [retry]: the
     * attempt under way, 0 when there is none; [awaitsWifi]: none until the phone is back on its network ([awaitLan]).
     */
    private fun setLost(run: MirrorRun, lost: Boolean, retry: Int, awaitsWifi: Boolean = false) {
        if (run.lost != lost) {
            run.lost = lost
            // A new link starts unpaused: tell it again (and show it the card again).
            if (!lost) {
                run.receiverPaused = false
                run.card = null
            }
            log(run.device, run.impl.protocol, CastJournal.Step.Pause, if (lost) CastJournal.Outcome.Started else CastJournal.Outcome.Ended,
                detail = if (lost) "Lost: encoding stopped until the TV is back" else "Lost: the TV is back, encoding again")
        }
        applyHolds(run)
        _session.update { it?.copy(retry = retry, awaitsWifi = awaitsWifi) }
    }

    // The TV's volume, from the phone's volume keys (capture/TvVolumeKeys.kt).

    /** A volume key's request: one step up or down ([Step]), or a step the volume panel's slider was dragged to ([To]). */
    sealed interface VolumeAsk {
        data class Step(val direction: Int) : VolumeAsk
        data class To(val steps: Int) : VolumeAsk
    }

    /** A volume key pressed while the keys drive the TV ([direction] −1 or 1); ignored otherwise. */
    fun adjustTvVolume(direction: Int) {
        if (direction == 0 || _tvVolume.value == null) return
        mirror?.volumeAsks?.trySend(VolumeAsk.Step(direction))
    }

    /** The volume panel's TV slider moved to [steps] (of [RemoteVolume.STEPS]). */
    fun setTvVolumeSteps(steps: Int) {
        if (_tvVolume.value == null) return
        mirror?.volumeAsks?.trySend(VolumeAsk.To(steps))
    }

    /**
     * Sends the volume keys' requests to the TV, one at a time: the requests that came meanwhile are merged into one
     * target, shown at once ([tvVolume]) and sent. The first of a burst re-reads the TV's volume when the protocol has
     * to ask for it (its own remote may have moved it since). The journal gets one line per burst, once it settles.
     */
    private suspend fun followVolume(run: MirrorRun) {
        for (first in run.volumeAsks) {
            val conn = run.link?.connection ?: continue
            if (host.now() - run.volumeAt > VOLUME_REFRESH_MS) conn.refreshTvVolume()
            if (mirror !== run) continue
            // What the TV said last (a refresh just read it); what the keys show otherwise.
            val before = conn.tvVolume.value?.takeIf { _tvVolume.value != null } ?: _tvVolume.value ?: continue
            var target = before.steps
            var presses = 0
            var ask: VolumeAsk? = first
            while (ask != null) {
                target = when (ask) {
                    is VolumeAsk.Step -> RemoteVolume.step(target, ask.direction)
                    is VolumeAsk.To -> ask.steps.coerceIn(0, RemoteVolume.STEPS)
                }
                presses++
                ask = run.volumeAsks.tryReceive().getOrNull()
            }
            run.volumeAt = host.now()
            if (target == before.steps && !before.muted) continue
            // The session may have ended meanwhile (its teardown takes seconds): the keys are the phone's again.
            if (mirror !== run || _tvVolume.value == null) continue
            val level = RemoteVolume.fromSteps(target)
            _tvVolume.value = TvVolume(level, muted = before.muted && target == 0)
            val ok = conn.setTvVolume(level)
            if (mirror !== run) continue
            if (!ok && _tvVolume.value != null) _tvVolume.value = before
            noteVolume(run, before, target, presses, ok)
        }
    }

    /** One journal line per burst of volume keys, [VOLUME_SETTLE_MS] after the last, [MAX_VOLUME_LINES] per session. */
    private fun noteVolume(run: MirrorRun, before: TvVolume, target: Int, presses: Int, ok: Boolean) {
        if (run.volumeFrom == null) run.volumeFrom = before
        run.volumePresses += presses
        if (!ok) run.volumeFailed = true
        run.volumeLog?.cancel()
        run.volumeLog = run.scope.launch {
            delay(VOLUME_SETTLE_MS)
            val start = run.volumeFrom ?: before
            val n = run.volumePresses
            val failed = run.volumeFailed
            run.volumeFrom = null
            run.volumePresses = 0
            run.volumeFailed = false
            run.volumeLog = null
            run.volumeLines++
            if (run.volumeLines > MAX_VOLUME_LINES + 1) return@launch
            val now = (_tvVolume.value ?: TvVolume(RemoteVolume.fromSteps(target))).describe()
            log(
                run.device, run.impl.protocol, CastJournal.Step.Status,
                if (failed) CastJournal.Outcome.Failed else CastJournal.Outcome.Ok,
                detail = if (run.volumeLines > MAX_VOLUME_LINES) "TV volume: further changes are not noted"
                else "TV volume ${start.describe()} → $now by the phone's volume keys ($n ${if (n == 1) "request" else "requests"})" +
                    if (failed) "; the TV did not take one of them" else "",
            )
        }
    }

    /**
     * « Synchro du son » changed during a session ([ms], already stored as the app's setting): the running stream
     * takes it live, or at its next (re)connection, or cannot ([SyncApply]); the page says which.
     */
    fun setSoundSync(ms: Int) {
        val run = mirror ?: return
        run.syncMs = SoundSync.clamp(ms)
        val conn = run.link?.connection ?: return
        val applied = conn.setSoundSync(run.syncMs)
        _session.update { it?.copy(soundSync = applied) }
        run.syncLog?.cancel()
        run.syncLog = run.scope.launch {
            delay(VOLUME_SETTLE_MS)
            log(
                run.device, run.impl.protocol, CastJournal.Step.Status, CastJournal.Outcome.Ok,
                detail = "sound sync ${SoundSync.label(run.syncMs)}: " + when (applied) {
                    SyncApply.Live -> "applied live"
                    SyncApply.NextConnection -> "applied as far as this stream allows, fully at the next connection"
                    SyncApply.Unsupported -> "not on this stream (the TV's own player times it)"
                },
            )
        }
    }

    private fun stats(c: CaptureStats, l: MirrorLinkStats): SessionStats? {
        val lines = if (c.width != null && c.height != null) minOf(c.width, c.height) else null
        val s = SessionStats(lines, c.fps, c.bitrate?.let { Math.round(it / 100_000.0) / 10.0 }, l.latencyMs, c.codec)
        return if (s == SessionStats()) null else s
    }

    private suspend fun followLink(run: MirrorRun, capture: CaptureHandle, retryFirst: Boolean) {
        var retry = retryFirst
        while (true) {
            if (!retry) {
                val link = run.link ?: return
                val st = link.connection.link.first { it is LinkState.Lost || it is LinkState.Closed }
                log(run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, (st as? LinkState.Lost)?.error)
                when (st) {
                    LinkState.Closed -> { end(run, R.string.cast_ended_by_tv); return }
                    is LinkState.Lost -> {
                        setLost(run, true, 0)
                        if (!st.error.retryable) return
                    }
                    else -> return
                }
            }
            // The user's own « Réessayer » tries at once; a loss the link reports waits for the first backoff.
            val byUser = retry
            retry = false
            if (!comeBack(run, capture, byUser)) {
                if (mirror === run) setLost(run, true, 0)
                return
            }
        }
    }

    /**
     * The phone on its own network or not, as followed while a cast is lost ([here], null: not known), and how many
     * times it came back to it since.
     */
    private data class Lan(val here: Boolean? = null, val returns: Int = 0) {
        fun then(now: Boolean) = Lan(now, if (now && here == false) returns + 1 else returns)
    }

    /**
     * From a loss (or the user's « Se reconnecter », [byUser]) until the cast runs again: true; false once nothing more
     * is tried without the user (« Connexion perdue » stays, with its button).
     *
     * The quick attempts first ([backoffMs]), for as long as the phone is on its network ([CastHost.phoneOnLan]). Off
     * it they could only fail: they stop, and the cast waits for the network ([awaitLan]). Once the phone is back on
     * it, the quick attempts again, the first one at once, then one every [RETURN_RETRY_MS]: after the box restarted,
     * a TV is often slower than the phone to come back. All of this stops [RETURN_LIMIT_MS] after the loss (or the
     * user's « Se reconnecter »), an attempt under way included: a phone that comes home in the evening never puts its
     * screen on the TV by surprise.
     *
     * A network that stayed there during the quick attempts is not why the TV was lost: it was turned off or unplugged.
     * Nothing more is tried then, and the network is no longer followed: a Google Cast connection could turn on a TV
     * that somebody just switched off.
     *
     * The phone may come back to another network, where the TV's address is somebody else's. Only a receiver that can
     * prove it is this cast's ([MirrorRun.peer]) is waited for; any other one gets the quick attempts alone.
     */
    private suspend fun comeBack(run: MirrorRun, capture: CaptureHandle, byUser: Boolean): Boolean = coroutineScope {
        val lostAt = host.now()
        val limit = lostAt + RETURN_LIMIT_MS
        val lan = MutableStateFlow<Lan?>(null)
        // From the loss on, and only until this is over: a return during the last quick attempt is not missed.
        val follower = launch {
            if (run.peer != null) {
                host.phoneOnLan(run.device.endpoint(run.impl.protocol)?.host).collect { here -> lan.update { (it ?: Lan()).then(here) } }
            }
            lan.compareAndSet(null, Lan())
        }
        try {
            var at = lan.filterNotNull().first()
            // Asked by the user, who would otherwise see nothing move: why nothing is tried now.
            if (byUser && at.here == false) emit(Event.Notice(R.string.session_lost_body_wifi))
            var waits = 0
            while (true) {
                if (at.here == false) {
                    if (waits++ == 0) {
                        log(
                            run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Started,
                            detail = "the phone is off its network: waiting for its return, ${RETURN_LIMIT_MS / 60_000} min at most",
                        )
                    }
                    if (!awaitLan(run, lan, limit)) break
                    at = lan.value ?: at
                    continue
                }
                val back = if (at.returns == 0) null else LanReturn(host.now() - lostAt, limit)
                if (back != null) {
                    log(
                        run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Started,
                        detail = "the phone is back on its network after ${back.downMs / 1000} s: trying again",
                    )
                }
                val attempts = launch { reconnect(run, capture, byUser, back) }
                val cut = launch {
                    if (back == null) lan.first { it != at } else withTimeoutOrNull(limit - host.now()) { lan.first { it != at } }
                }
                select { attempts.onJoin {}; cut.onJoin {} }
                cut.cancel()
                val cutShort = attempts.isActive
                if (cutShort) {
                    val asked = _pin.value != null
                    attempts.cancelAndJoin()
                    // Nobody waits for the TV's code any more.
                    if (asked) emit(Event.PinDone)
                }
                if (!run.lost) return@coroutineScope true
                if (mirror !== run) return@coroutineScope false
                val now = lan.value ?: at
                if (now == at) {
                    // The time is up, during an attempt or between two.
                    if (cutShort || (back != null && host.now() >= limit)) break
                    return@coroutineScope false
                }
                at = now
            }
            log(
                run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended,
                detail = "still lost after ${(host.now() - lostAt) / 1000} s: nothing more is tried without the user",
            )
            false
        } finally {
            follower.cancel()
        }
    }

    /**
     * Waits for the phone to be back on its network: true once it is, before [limit]. No attempt and no connection
     * meanwhile; the phone is kept awake as during a cast (MirrorNotice.sending). Should it sleep all the same, delay()
     * does not count that sleep, [CastHost.now] does: the clock is read again every [LAN_CHECK_MS] and at the return, so
     * that a phone that slept past [limit] tries nothing.
     */
    private suspend fun awaitLan(run: MirrorRun, lan: StateFlow<Lan?>, limit: Long): Boolean {
        if (host.now() >= limit) return false
        setLost(run, true, 0, awaitsWifi = true)
        dropLink(run)
        while (true) {
            val left = limit - host.now()
            if (left <= 0) return false
            val back = withTimeoutOrNull(minOf(left, LAN_CHECK_MS)) { lan.first { it?.here == true } } != null
            if (back) return host.now() < limit
        }
    }

    /** Closes what is left of [run]'s lost connection. */
    private suspend fun dropLink(run: MirrorRun) {
        val l = run.link ?: return
        run.link = null
        try {
            quietly { l.connection.stopMirroring() }
        } finally {
            l.close()
        }
    }

    /** The attempts of [reconnect] once the phone is back on its network, [downMs] after the loss; none from [until] on. */
    private class LanReturn(val downMs: Long, val until: Long)

    /**
     * « Reconnexion… »: up to [backoffMs].size attempts, and with [back] one more every [RETURN_RETRY_MS] until
     * [comeBack] stops them; true once mirroring again. Each attempt goes to the TV's address as discovery lists it now
     * (a TV restarted with another address keeps its id), and the wait before one is cut short when discovery hears the
     * TV at another address. A cancelled attempt (the session stopped while it connects) closes the connection it
     * opened. [immediate] (asked by the user): the first attempt waits for nothing. Each attempt requires the receiver
     * the cast's first connection met ([MirrorRun.peer]): another one answering ends the cast
     * ([CastError.ReceiverChanged]), the user starts a new one deliberately. Google Cast's identity is the TV's TLS
     * certificate, which it may make anew when it restarts: once there are signs of a restart (discovery lost the TV
     * and heard it again, or moved it to another address, or the link has been down for [REBOOT_HINT_MS]), that
     * certificate is no longer required and the one met next is pinned instead; the device key the receiver proved
     * earlier ([MirrorRun.deviceKey], Google Cast's device authentication) is required then
     * ([CastContext.expectedDevice]): a TV that restarted proves it again with a new certificate, another device cannot
     * (refused only where the protocol enforces it).
     *
     * With [back], the phone may be on another network: the first attempt waits for nothing either, and the certificate
     * is given up only for a device key met before. A receiver that proved none must show that same certificate.
     */
    private suspend fun reconnect(run: MirrorRun, capture: CaptureHandle, immediate: Boolean, back: LanReturn?): Boolean {
        val waits = backoffMs.asSequence() + if (back != null) generateSequence { RETURN_RETRY_MS } else emptySequence()
        var waited = back?.downMs ?: 0L
        var listed = false
        var vanished = false
        var restarted = false
        var unverified: CastError? = null
        var said = false
        for ((i, wait) in waits.withIndex()) {
            setLost(run, true, i + 1)
            if (i > 0 || !(immediate || back != null)) {
                withTimeoutOrNull(wait) {
                    // A list that ends without the TV elsewhere (no discovery) leaves the wait to its full length.
                    val found = host.devices.firstOrNull { list ->
                        val here = list.any { it.id == run.device.id }
                        if (here && vanished) restarted = true
                        if (here) listed = true else if (listed) vanished = true
                        moved(run, list) != null
                    }
                    if (found == null) awaitCancellation()
                }
                waited += wait
            }
            dropLink(run)
            if (back != null && host.now() >= back.until) return false
            if (followAddress(run) || waited >= REBOOT_HINT_MS) restarted = true
            val expected = run.peer?.takeUnless {
                restarted && run.impl.protocol == Protocol.GoogleCast && (back == null || run.deviceKey != null)
            }
            val expectedDevice = run.deviceKey.takeIf { expected == null && run.peer != null }
            if (expected == null && run.peer != null && !said) {
                said = true
                log(
                    run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Started,
                    detail = "the TV may have restarted: its new certificate is taken" +
                        if (expectedDevice != null) ", if it proves the device key met before" else " (no device key proved earlier in this cast)",
                )
            }
            val link = when (val r = open(run.device, run.impl, run.scope, showProgress = false, expectedPeer = expected, reconnecting = true, expectedDevice = expectedDevice)) {
                is CastResult.Ok -> r.value.also { l ->
                    unverified = null
                    if (expected == null) l.connection.peerIdentity?.let { run.peer = it }
                    l.connection.deviceIdentity?.let { run.deviceKey = it }
                }
                is CastResult.Err -> {
                    // Another device answers in the TV's place (or one that is no genuine Cast device): the capture is
                    // not sent there, the cast ends and the user starts a new one deliberately.
                    if (r.error is CastError.ReceiverChanged || r.error is CastError.NotAuthentic) {
                        end(run, R.string.cast_error_receiver_changed)
                        return false
                    }
                    // The user closed the code screen: a TV back after minutes does not ask for its code again and again.
                    if (back != null && r.error == CastError.PairingCancelled) return false
                    // A restarted TV that did not prove its device key this time (no answer, an AuthError, its
                    // clock): nothing definite, the next attempt challenges again.
                    unverified = r.error.takeIf { expectedDevice != null && it.detail?.startsWith("deviceauth unverified") == true }
                    continue
                }
            }
            try {
                link.connection.setSoundSync(run.syncMs)
                // The receiver starts from a fresh picture: encoding resumes for it (unless a pause holds). The
                // encoder runs while it starts, whatever holds: it waits for a first frame.
                setIdle(run, false)
                if (run.captureOff && run.holds.isEmpty()) {
                    run.captureOff = false
                    if (run.cardOnCapture) {
                        run.cardOnCapture = false
                        capture.showCard(null)
                    }
                    capture.setHeatStep(run.heatStep)
                    capture.setPaused(false)
                }
                // A pause that began while the TV was lost has no card yet, and a paused screen gives no picture at all:
                // the card is the first one the receiver waits for.
                val card = if (run.cardOnCapture || !capture.cardsOnTv) null else PauseReason.shown(run.holds)?.let(TvCard::forPause)
                if (card != null) {
                    run.cardOnCapture = true
                    capture.showCard(card)
                }
                if (link.connection.startMirroring(capture) is CastResult.Ok) {
                    run.link = link
                    val sync = link.connection.setSoundSync(run.syncMs)
                    // AirPlay may be back in its other mode, live or delayed.
                    _session.update { it?.copy(soundSync = sync, delayed = link.connection.capabilities.delayedMirror) }
                    // The new link is told about a pause that holds (applyHolds), and the session leaves Lost.
                    setLost(run, false, 0)
                    capture.requestKeyFrame()
                    return true
                }
            } catch (c: CancellationException) {
                if (run.link !== link) {
                    withContext(NonCancellable) {
                        quietly { link.connection.stopMirroring() }
                        link.close()
                    }
                }
                throw c
            }
            link.close()
            // Still lost: encoding stops again.
            applyHolds(run)
        }
        unverified?.let {
            log(
                run.device, run.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Failed, it,
                "the TV did not prove the device key met before on its last attempt (${it.detail?.removePrefix("deviceauth unverified after a restart: ")}): nothing is sent to it",
            )
        }
        return false
    }

    /**
     * The device discovery lists now under [run]'s device id when it reaches [run]'s protocol at another address than
     * the one [run] knows, else null.
     */
    private fun moved(run: MirrorRun, devices: List<Device>): Device? {
        val p = run.impl.protocol
        val now = devices.firstOrNull { it.id == run.device.id } ?: return null
        val at = now.endpoint(p) ?: return null
        val was = run.device.endpoint(p)
        return now.takeIf { was == null || was.host != at.host || was.port != at.port }
    }

    /** Moves [run] to the TV's new address when discovery lists it at another one (journalled); true when moved. */
    private suspend fun followAddress(run: MirrorRun): Boolean {
        val now = moved(run, host.devices.firstOrNull().orEmpty()) ?: return false
        val p = run.impl.protocol
        val was = run.device.endpoint(p)?.let { "${it.host}:${it.port}" } ?: "none"
        val at = now.endpoint(p)?.let { "${it.host}:${it.port}" }
        log(run.device, p, CastJournal.Step.Link, CastJournal.Outcome.Started, detail = "the TV is back at another address: $was → $at (discovery)")
        run.device = now
        return true
    }

    private suspend fun end(run: MirrorRun, @StringRes notice: Int?) {
        if (mirror !== run) return
        mirror = null
        _tvVolume.value = null
        // The pages first: the teardown can take seconds, and a new session may start meanwhile (its state is not
        // this one's to clear).
        _session.value = null
        _media.value = null
        _preview.value = null
        _connect.value = null
        if (!run.isTest) emit(Event.SessionEnded)
        notice?.let { emit(Event.Notice(it)) }
        release(run)
    }

    /** « Annuler » on « Connexion en cours », or the code screen closed. */
    fun cancelConnect() {
        if (cancelStarting() && _session.value == null) emit(Event.LeaveCastFlow)
    }

    /**
     * Cancels what has not started yet: the run waiting for its consent (also the new one [reconnect] asks for while a
     * lost session waits), the one connecting, and their requests (consent, code). A session that runs goes on.
     * True when a run was cancelled.
     */
    private fun cancelStarting(): Boolean {
        // A test has its own end: once its picture is on its way, the TV is told before its coroutines are cut.
        cancelTest()
        pinAnswer?.complete(null)
        _busyQuestion.value = null
        if (_requests.value is Request.Consent) _requests.value = null
        _connect.value = null
        _pin.value = null
        // The run waiting for its consent, and the one connecting (a session that runs is not cancelled here: it
        // goes on, « Arrêter » ends it).
        val asked = pending
        pending = null
        val connecting = mirror?.takeIf { _session.value == null }
        if (connecting != null) mirror = null
        val runs = listOfNotNull(asked, connecting)
        runs.forEach { run ->
            run.scope.cancel()
            run.cancelled = true
            scope.launch { release(run) }
        }
        return runs.isNotEmpty()
    }

    /** The code typed on the code screen; false when no protocol is waiting for one. */
    fun submitPin(code: String): Boolean {
        val answer = pinAnswer ?: return false
        if (code.length != 4 || !code.all { it.isDigit() }) return false
        answer.complete(code)
        emit(Event.PinDone)
        return true
    }

    /**
     * Pause / Reprendre. Resuming lifts the user's own pause and a call's (the user chose to show the call on the TV:
     * it does not pause again until the next call); the lock screen's and the heat's hold until they end.
     */
    fun togglePause() {
        val run = mirror ?: return
        if (_session.value == null || run.lost) return
        if (run.holds.isEmpty()) {
            hold(run, PauseReason.User, true, "by the user")
            return
        }
        if (PauseReason.Call in run.holds) run.callOverridden = true
        hold(run, PauseReason.Call, false, "resumed by the user during the call")
        hold(run, PauseReason.User, false, "resumed by the user")
    }

    /**
     * « Arrêter », the one stop (the notification, the tile and the page all call this): the session ends, and so does
     * whatever was starting, a new consent asked by [reconnect] included, so nothing comes up after the user stopped.
     * Stopped while connecting, the pages leave the cast flow, as « Annuler » does.
     */
    fun stopSession() {
        val run = mirror?.takeIf { _session.value != null }
        val cancelled = cancelStarting()
        if (run == null) {
            _session.value = null
            _media.value = null
            _preview.value = null
            if (cancelled) emit(Event.LeaveCastFlow)
            return
        }
        scope.launch { end(run, null) }
    }

    /**
     * « Réessayer » after a loss: tries again at once with the same capture, in place of whatever was tried or waited
     * for ([comeBack]); when the capture is gone, starts over (a new consent; none for photos and videos, which start
     * again on the « Choosing » card).
     */
    fun reconnect() {
        val run = mirror
        val capture = run?.capture
        if (run == null || capture == null || capture.ended.value != null) {
            val s = _session.value ?: return
            val device = run?.device ?: return
            // The old session ends once the new one can start (takeOver). The protocol that mirrored goes first again.
            start(device, s.source, s.protocol, "the protocol of the lost session", s.origin)
            return
        }
        // Back by itself just before the tap.
        if (!run.lost) return
        run.linkJob?.cancel()
        run.linkJob = run.scope.launch { followLink(run, capture, retryFirst = true) }
    }

    // The photos and videos of a cast (ScreenSource.Media).

    /**
     * From a session that runs, the same TV takes the photos and videos chosen in Allcast instead (« Choosing » first),
     * through the protocol that mirrors now. The running session ends and a new one starts ([startMirroring]). False
     * when there is none, or it is one of photos and videos already.
     */
    fun switchToMedia(): Boolean {
        val s = _session.value ?: return false
        val device = mirror?.device ?: return false
        if (s.isMedia) return false
        return start(device, ScreenSource.Media, s.protocol, "the protocol of the running session", s.origin)
    }

    /**
     * Puts [item] on the TV (what comes of it: [media]). It ends the user's own pause and a call's wait (the user wants
     * it seen now), not a pause for the heat, nor a loss: it then shows after them. False when no such cast takes it.
     */
    fun showMedia(item: MediaItem): Boolean {
        val run = mirror ?: return false
        val remote = run.capture?.media ?: return false
        if (_session.value == null) return false
        // First: the pause that ends next would start the video before it again.
        remote.show(item)
        overrideCall(run, "a photo or video was chosen during the call")
        hold(run, PauseReason.User, false, "a photo or video was chosen")
        return true
    }

    /** The photos that may be asked for next, for the capture to have them ready ([MediaRemote.prepare]). */
    fun prepareMedia(items: List<MediaItem>) {
        if (_session.value != null) mirror?.capture?.media?.prepare(items)
    }

    /** Play or pause the video on the TV; nothing while the cast is paused or the TV lost. During a call, plays it. */
    fun toggleMediaPlay() {
        val run = mirror ?: return
        val remote = run.capture?.media ?: return
        if (_session.value == null || run.holds.isNotEmpty() || run.lost) return
        if (run.mediaCall.value) {
            overrideCall(run, "played by the user during the call")
            remote.play()
        } else {
            remote.togglePlay()
        }
    }

    /** Moves the video on the TV to [ms]; nothing while the cast is paused or the TV lost. A call's wait goes on. */
    fun seekMedia(ms: Long) {
        val run = mirror ?: return
        if (_session.value == null || run.holds.isNotEmpty() || run.lost) return
        run.capture?.media?.seekTo(ms)
    }

    /** What the user does with the photo on the TV ([MediaRemote.showPhotoAs]). */
    fun showPhotoAs(scene: PhotoScene?) { mirror?.capture?.media?.showPhotoAs(scene) }

    /** The video no longer waits for the call that runs, nor for what is left of it. */
    private fun overrideCall(run: MirrorRun, why: String) {
        if (!run.mediaCall.value) return
        run.callOverridden = true
        mediaCall(run, false, why)
    }

    fun setQuality(q: Quality) { mirror?.capture?.setQuality(q) }

    /** « Son sur la TV » during a session: RECORD_AUDIO is asked first if needed (never for the videos' own sound). */
    fun setSoundOnTv(on: Boolean) {
        val run = mirror ?: return
        if (on && !run.isMedia && !host.hasAudioPermission()) {
            _requests.value = Request.AudioPermission
            return
        }
        run.capture?.setSoundOnTv(on)
        _session.update { it?.copy(soundOnTv = on, soundNeedsPermission = false) }
    }

    fun onAudioPermission(granted: Boolean) {
        if (_requests.value == Request.AudioPermission) _requests.value = null
        if (granted) setSoundOnTv(true) else emit(Event.Notice(R.string.cast_sound_needs_permission))
    }

    // Test seam: the screenshot tests put the core in the mockups' states. No screen calls them.

    internal fun seedConnection(state: ConnectState?) { _connect.value = state }

    internal fun seedSession(session: ScreenSession?, preview: Bitmap?) {
        _session.value = session
        _preview.value = preview
    }

    internal fun seedTvTest(test: TvTest?) { _tvTest.value = test }

    internal fun seedMedia(media: MediaOnTv?) { _media.value = media }

    internal fun seedPhoto(photo: PhotoOnTv?) { _photo.value = photo }

    internal fun seedJournal(entries: List<CastJournal.Entry>) = journal.seed(entries)

    internal fun seedPin(request: PinRequest?) {
        _pin.value = request
    }

    /**
     * Runs [block] and ignores its failure, but not this coroutine's cancellation: that goes on to the caller (a
     * timeout inside [block], or a cancellation in a NonCancellable teardown, is one more failure).
     */
    private suspend inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (c: CancellationException) {
            if (!currentCoroutineContext().isActive) throw c
        } catch (_: Throwable) {
        }
    }

    companion object {
        /**
         * A link down this long (the waits of [reconnect]) hints that the TV restarted: Google Cast's certificate, which
         * a TV may make anew at boot, is then no longer required of the reconnection.
         */
        const val REBOOT_HINT_MS = 20_000L

        /**
         * How long after a loss Allcast may still try again by itself once the phone is back on its network
         * ([comeBack]): time for a box to restart, never long enough for a phone that went out and comes home later.
         */
        const val RETURN_LIMIT_MS = 10 * 60_000L

        /** Between two attempts once the quick ones after such a return failed: the TV may be slower to come back. */
        const val RETURN_RETRY_MS = 30_000L

        /** How often the wait for the phone's network reads the clock ([awaitLan]). */
        const val LAN_CHECK_MS = 10_000L

        /**
         * How long a new mirroring session waits for the previous one's teardown, and a cancelled one for its start to
         * end ([release]).
         */
        const val RELEASE_WAIT_MS = 5_000L

        /** How long a TV that announced it is in use has to confirm it ([decide]), before the user waits for nothing. */
        const val IN_USE_WAIT_MS = 2_000L

        /** How long « Remplacer ce qui passe ? » waits for its answer ([replacing]). */
        const val BUSY_LIMIT_MS = 60_000L

        /** How long after Allcast's own AirPlay session a TV that still says one is active is taken at its word for that one. */
        const val OWN_ECHO_MS = 30_000L

        /** How long a TV test waits for the phone's heat before it starts ([runTest]). */
        const val THERMAL_WAIT_MS = 300L
        /** A volume key after this long re-reads the TV's volume first. */
        const val VOLUME_REFRESH_MS = 10_000L
        /** The journal notes a burst of volume keys (or of sync steps) this long after the last one. */
        const val VOLUME_SETTLE_MS = 2_000L
        const val MAX_VOLUME_LINES = 12
        const val MAX_KEY_LINES = 6
        /** How long after a call ends the picture resumes (the dialer's « Call ended » screen, a mode that flickers). */
        const val CALL_END_GRACE_MS = 3_000L
        /**
         * How long the TV card's pictures and silence keep going before the phone stops encoding (a hot phone, a
         * receiver that takes nothing while paused): well past a real receiver's own delay (about a second on an
         * Android TV box), so that it shows the card and keeps it.
         */
        const val CARD_SETTLE_MS = 5_000L

        /** How often a card that moves looks whether the phone became too hot for it. */
        const val CARD_MOVE_CHECK_MS = 1_000L
    }
}

/**
 * Whether the controller tries the device's next protocol after this error at connection time: this protocol will
 * not work with this device now (it refused, cannot do it, failed, or did not answer on its port). Not for what the
 * user did (a code screen closed), nor for what no protocol can get past (no Wi-Fi, no local network access, the
 * capture).
 */
val CastError.fallsBack: Boolean
    get() = when (this) {
        is CastError.Refused, is CastError.NotSupported, is CastError.StreamNotSupported, is CastError.Failed,
        is CastError.Unreachable, is CastError.Timeout, is CastError.NotOnLan -> true
        else -> false
    }

/** What the snackbar says for an error, back on the TV's page: what happened, then what to do next. */
@get:StringRes
val CastError.message: Int
    get() = when (why) {
        // What the device said of it, when that helps more than the error alone.
        CastError.Why.Busy -> R.string.cast_error_busy
        CastError.Why.Unanswered -> R.string.cast_error_unanswered
        CastError.Why.WrongCodes -> R.string.cast_error_wrong_codes
        CastError.Why.TooManyTries -> R.string.cast_error_too_many_tries
        null -> when (this) {
            is CastError.Unreachable, is CastError.Timeout -> R.string.cast_error_unreachable
            is CastError.Refused -> R.string.cast_error_refused
            CastError.PairingCancelled, is CastError.PairingFailed -> R.string.cast_error_pairing
            is CastError.NotSupported -> R.string.cast_error_not_supported
            is CastError.StreamNotSupported -> R.string.cast_error_stream
            is CastError.LinkLost -> R.string.cast_error_lost
            CastError.LocalNetworkDenied -> R.string.cast_error_local_network
            CastError.NoWifi -> R.string.cast_error_no_wifi
            is CastError.CaptureFailed -> R.string.cast_error_capture
            is CastError.Failed -> R.string.cast_error_failed
            is CastError.ReceiverChanged -> R.string.cast_error_receiver_changed
            is CastError.NotAuthentic -> R.string.cast_error_not_authentic
            is CastError.NotOnLan -> R.string.cast_error_not_on_lan
            is CastError.NotReplaced -> R.string.busy_unanswered
        }
    }
