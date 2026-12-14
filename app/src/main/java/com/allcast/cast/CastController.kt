package com.allcast.cast

import com.allcast.model.SyncApply
import android.graphics.Bitmap
import androidx.annotation.StringRes
import com.allcast.R
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Capability
import com.allcast.model.ConnectState
import com.allcast.model.Device
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.ProtocolOrigin
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import com.allcast.model.SessionTv
import com.allcast.model.TvCard
import com.allcast.model.TvLinkState
import com.allcast.stream.HttpLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The casting core (docs/cast-core.md §3), one per process (AllcastApplication.cast): it picks the protocol for a
 * device, connects through it, runs the mirroring session, and reconnects after a loss. The
 * view model reads its flows and calls its actions; the protocols only see CastContext and CastConnection.
 *
 * Every state change happens on [scope]'s dispatcher (the main thread in the app).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CastController(
    private val host: CastHost,
    val registry: CastRegistry,
    private val scope: CoroutineScope,
    /** Waits before each reconnection attempt after a loss («  Nouvelle tentative… »). */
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
        /** A snackbar: [message], formatted with the TVs' [names] (in a sentence), then [detail] after it when set. */
        data class Notice(
            @StringRes val message: Int,
            val names: List<String> = emptyList(),
            @StringRes val detail: Int? = null,
        ) : Event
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

    private val _pin = MutableStateFlow<PinRequest?>(null)
    val pin: StateFlow<PinRequest?> = _pin.asStateFlow()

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
        return listOfNotNull(mirror, pending).flatMap { r -> r.targets.map { it.device } }.firstOrNull { it.id == id }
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
        /** Where its steps show (« Connexion en cours », an added TV's row), null for none (a reconnection). */
        private val onProgress: ((ConnectStep) -> Unit)?,
        /** The address the device is reached at: the HTTP server binds to the phone's address on its subnet. */
        private val peer: String,
        /** The Wi-Fi network that reaches [peer]: the connection's sockets go through it. */
        override val network: CastNetwork?,
    ) : CastContext {
        private val deviceId = device.id
        val leases = ArrayList<HttpLease>()
        override val android get() = host.android
        override val localAddress: String? get() = host.localAddress

        override fun progress(step: ConnectStep) {
            val f = onProgress ?: return
            this@CastController.scope.launch { f(step) }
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

    /** Opens a connection to [device] through [impl]; its scope is a child of [parent]. */
    private suspend fun open(device: Device, impl: CastProtocol, parent: CoroutineScope, onProgress: ((ConnectStep) -> Unit)?): CastResult<Link> {
        val p = impl.protocol
        val endpoint = device.endpoint(p) ?: return CastResult.Err(CastError.NotSupported("no endpoint"))
            .also { log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Failed, it.error) }
        val network = host.network(endpoint.host)
        log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Started, detail = "${endpoint.host}:${endpoint.port}${network?.let { " via $it" }.orEmpty()}")
        val connScope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        val ctx = Ctx(host.settings(), connScope, device, p, onProgress, endpoint.host, network)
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
                log(device, p, CastJournal.Step.Connect, CastJournal.Outcome.Failed, r.error)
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

    /**
     * One TV of a mirroring session: its device, its protocol (the one tried now, then the one that mirrors), its
     * connection and its own state. A session has one, or two at once ([MAX_TVS]); the first is [MirrorRun.primary].
     */
    private inner class Target(
        /** The device as discovery listed it, updated when a reconnection finds it at another address. */
        var device: Device,
        var impl: CastProtocol,
        /** Why [impl] goes first when it is not the recommended protocol (for the journal), else null. */
        val preferred: String?,
        /** Why [impl] goes first, for the session page (a fallback after it replaces it). */
        val origin: ProtocolOrigin,
        parent: CoroutineScope,
        /** Added to a running session (the second TV): no « Connexion en cours », no consent. */
        val added: Boolean = false,
    ) {
        /** Its connection and coroutines: cancelled when it is removed. */
        val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        /** Its view of the capture (CaptureHandle.tap), once the capture runs. */
        var source: MirrorSource? = null
        val links = MutableStateFlow<Link?>(null)
        var link: Link?
            get() = links.value
            set(v) { links.value = v }
        var linkJob: Job? = null
        /** Being connected (an added TV): not counted in the session's pauses and losses until it mirrors. */
        var connecting = added
        /** The addition's job ([addTv]): cancelled by « Annuler » on its code screen. */
        var job: Job? = null
        /** Lost (its link dropped): nothing is sent to it until it is back. */
        var lost = false
        /** Told it is paused ([CastConnection.setMirrorPaused]), and that call returned (it has the card). */
        var receiverPaused = false
        var pauseAcked = false
        /** Its own wait for the card's key frame (a TV added or back during a pause). */
        var pauseJob: Job? = null
        /** The protocols tried on it, each once (the fallback), and the first one. */
        val tried = HashSet<Protocol>()
        val firstTried = impl.protocol
        /** The burst of volume keys not noted yet: the volume it started from, its requests, whether one failed. */
        var volumeFrom: TvVolume? = null
        var volumePresses = 0
        var volumeFailed = false
        var volumeLog: Job? = null
        var volumeLines = 0
        val id: String get() = device.id
    }

    /** A mirroring session: one capture for one TV or two ([targets]). */
    private inner class MirrorRun(val source: ScreenSource) {
        val scope = CoroutineScope(this@CastController.scope.coroutineContext + SupervisorJob(this@CastController.scope.coroutineContext[Job]))
        /** Its TVs, the first one first ([MAX_TVS] at most); never empty while it runs. */
        val targets = ArrayList<Target>()
        /** [targets] as it changes, for the flows that follow the first TV. */
        val targetsFlow = MutableStateFlow<List<Target>>(emptyList())
        val primary: Target get() = targets.firstOrNull()?.also { lastPrimary = it } ?: lastPrimary!!
        /** The first TV last seen: the journal still names it once every TV has left (a teardown under way). */
        private var lastPrimary: Target? = null
        /** The first TV's device and protocol, for the journal. */
        val device: Device get() = primary.device
        val impl: CastProtocol get() = primary.impl
        var capture: CaptureHandle? = null
        /** « Synchro du son » (ms) for this run's streams: the setting when it started, then what the user sets. */
        var syncMs = 0
        /** The volume keys' requests ([VolumeAsk]), sent in order by one coroutine ([followVolume]). */
        val volumeAsks = Channel<VolumeAsk>(Channel.UNLIMITED)
        /** Monotonic ms of the last volume request handled. */
        var volumeAt = Long.MIN_VALUE / 2
        /** Journal lines about the keys moving between the TV and the phone. */
        var keyLines = 0
        var syncLog: Job? = null
        /** Why the picture is paused (several may hold at once); empty when it runs. */
        val holds = HashSet<PauseReason>()
        /** The user resumed during the call that runs: it does not pause again until the next one. */
        var callOverridden = false
        /** The phone is locked or its screen off, as last heard. */
        var locked = false
        /** What the capture was last told (paused or not, encoding nothing at all or not). */
        var captureOff = false
        var idle = false
        /** The card the TV shows for the pause that holds (null: none, or none wanted), and the job that puts it up. */
        var card: TvCard? = null
        var cardJob: Job? = null
        /** The capture was asked for a card and not told to drop it yet. */
        var cardOnCapture = false
        val heat = ThermalGovernor()
        var heatStep = 0
        /** Its teardown started ([release]); [released] once it is over (the TVs told, the sockets closed). */
        var releasing = false
        val released = CompletableDeferred<Unit>()

        /** The TVs that count for the pause and the loss: not one being added. */
        val active: List<Target> get() = targets.filter { !it.connecting }

        /** Every TV is lost (the session's Lost); not while a TV is only being added. */
        val allLost: Boolean get() = active.let { a -> a.isNotEmpty() && a.all { it.lost } }

        fun publishTargets() { targetsFlow.value = targets.toList() }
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
     * the caller says why (the device left, or none of its protocols receives a screen). A session running on other
     * TVs (one or two) is replaced.
     */
    fun startMirroring(device: Device, source: ScreenSource, preferred: Protocol? = null): Boolean =
        start(device, source, preferred, "preferred by the user", ProtocolOrigin.Picked)

    /** [picked]: what the session says of [preferred] when it is not the recommended protocol. */
    private fun start(device: Device, source: ScreenSource, preferred: Protocol?, why: String, picked: ProtocolOrigin): Boolean {
        val options = registry.mirrorOptions(device)
        val recommended = options.firstOrNull() ?: return false
        val first = options.firstOrNull { it.protocol == preferred } ?: recommended
        val note = if (first !== recommended) "$why (recommended: ${recommended.protocol.name})" else null
        val run = MirrorRun(source)
        run.targets += Target(device, first.impl, note, if (first === recommended) ProtocolOrigin.Recommended else picked, run.scope)
        run.publishTargets()
        begin(run)
        return true
    }

    private fun begin(run: MirrorRun) {
        val old = mirror
        pending?.scope?.cancel()
        pending = run
        scope.launch {
            // One session at a time: a new one replaces the running one. Its capture stops at once; the new session
            // waits for its network teardown (a TV may serve one sender at a time), a few seconds at most.
            if (old != null) scope.launch(start = CoroutineStart.UNDISPATCHED) { end(old, null) }
            awaitReleases()
            if (pending !== run) return@launch
            host.prepareCapture()
            _requests.value = Request.Consent(run.source, host.settings().soundOnTv)
        }
    }

    /** Waits until the sessions being torn down are, [RELEASE_WAIT_MS] at most (then they finish on their own). */
    private suspend fun awaitReleases() {
        val runs = releasing.toList()
        if (runs.isEmpty()) return
        val done = withTimeoutOrNull(RELEASE_WAIT_MS) { runs.forEach { it.released.await() } }
        if (done == null) runs.filter { !it.released.isCompleted }.forEach { r ->
            log(r.device, r.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, CastError.Timeout("teardown still going after ${RELEASE_WAIT_MS} ms"))
        }
    }

    /**
     * The consent dialog's answer: [grant] null when the user declined (nothing happens then). [audioGranted]: whether
     * RECORD_AUDIO is granted (when refused, the session runs without the phone's sound).
     */
    fun onConsent(grant: ProjectionGrant?, audioGranted: Boolean = host.hasAudioPermission()) {
        _requests.value = null
        val run = pending ?: return
        pending = null
        if (grant == null) {
            host.stopCapture(null)
            run.scope.cancel()
            return
        }
        mirror = run
        run.scope.launch { runMirror(run, grant, audioGranted) }
    }

    /** « Connexion en cours »'s steps, for the first TV. */
    private fun showSteps(id: String): (ConnectStep) -> Unit = { step ->
        _connect.update { c -> if (c != null && c.deviceId == id) c.copy(step = maxOf(c.step, step.ordinal)) else c }
    }

    /** An added TV's steps, on its row of the session page (« Connexion en cours » is not shown for it). */
    private fun addSteps(id: String): (ConnectStep) -> Unit = { step ->
        _session.update { s -> s?.updateTv(id) { it.copy(step = maxOf(it.step, step.ordinal)) } }
    }

    private suspend fun runMirror(run: MirrorRun, grant: ProjectionGrant, audioGranted: Boolean) {
        val t = run.primary
        val id = t.id
        val settings = host.settings()
        val sound = settings.soundOnTv && audioGranted
        run.syncMs = SoundSync.clamp(settings.soundSyncMs)
        if (settings.soundOnTv && !audioGranted) emit(Event.Notice(R.string.cast_sound_needs_permission))
        log(t.device, null, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = CastJournal.endpoints(t.device))
        t.preferred?.let { log(t.device, t.impl.protocol, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = it) }
        _connect.value = ConnectState(id, t.impl.protocol, 0)
        emit(Event.ShowConnecting(id))
        val capture = when (val r = host.startCapture(grant, run.source, sound, settings.quality)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> {
                log(t.device, null, CastJournal.Step.Capture, CastJournal.Outcome.Failed, r.error)
                return failMirror(run, r.error)
            }
        }
        run.capture = capture
        t.source = capture.tap(id)
        // The capture's own lines (the sound's capture, the phone's mute) from the start, not only once it is live.
        run.scope.launch {
            capture.notes.collect { log(run.device, run.impl.protocol, CastJournal.Step.Capture, CastJournal.Outcome.Ok, detail = it) }
        }
        // The protocol picked (or recommended) first, then the rest of the fixed ranking, each once, until one mirrors:
        // « Connexion en cours » stays up and names the protocol being tried. Only the last failure is shown.
        while (true) {
            val error = attemptMirror(run, t, showSteps(id)) ?: break
            t.tried += t.impl.protocol
            // The capture itself died (the system stopped the projection, the encoder failed): no protocol can get
            // past it, say so rather than starting the next one on a dead capture.
            capture.ended.value?.let { dead ->
                log(t.device, t.impl.protocol, CastJournal.Step.Capture, CastJournal.Outcome.Ended, dead)
                return failMirror(run, dead)
            }
            val next = fallback(t.device, Capability.Mirror, error, t.tried)
            if (next == null || mirror !== run) return failMirror(run, error)
            t.impl = next
            _connect.value = ConnectState(id, next.protocol, 0)
        }
        _connect.update { c -> c?.copy(step = 3) }
        _connect.value = null
        val conn = t.link?.connection
        _session.value = ScreenSession(
            listOf(
                SessionTv(
                    id, t.impl.protocol,
                    origin = if (t.tried.isEmpty()) t.origin else ProtocolOrigin.Fallback(t.firstTried),
                    delayed = conn?.capabilities?.delayedMirror == true,
                    soundCarried = capture.soundCarriedBy(t.source ?: capture)?.value,
                    soundSync = conn?.setSoundSync(run.syncMs),
                ),
            ),
            run.source, host.now(), soundOnTv = settings.soundOnTv,
            soundNeedsPermission = settings.soundOnTv && !audioGranted, soundCarried = capture.soundCarried?.value,
        )
        emit(Event.ShowSession)
        watch(run, capture)
    }

    /**
     * Connects [t] through its protocol and starts mirroring its view of the capture: null once the picture is on its
     * way, else why not. [steps]: where its connection's steps show.
     */
    private suspend fun attemptMirror(run: MirrorRun, t: Target, steps: (ConnectStep) -> Unit): CastError? {
        val link = when (val r = open(t.device, t.impl, t.scope, steps)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r.error
        }
        t.link = link
        steps(ConnectStep.Sending)
        // The stream starts with the sound sync the user set (the picture's share of it is fixed for its life).
        link.connection.setSoundSync(run.syncMs)
        val source = t.source ?: return CastError.CaptureFailed("no capture")
        return when (val r = link.connection.startMirroring(source)) {
            is CastResult.Ok -> {
                log(t.device, t.impl.protocol, CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok)
                null
            }
            is CastResult.Err -> {
                log(t.device, t.impl.protocol, CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, r.error)
                t.link = null
                withContext(NonCancellable) {
                    quietly { link.connection.stopMirroring() }
                    link.close()
                }
                r.error
            }
        }
    }

    private suspend fun failMirror(run: MirrorRun, error: CastError) {
        if (mirror !== run) return
        mirror = null
        _tvVolume.value = null
        _connect.value = null
        _pin.value = null
        release(run)
        emit(Event.LeaveCastFlow)
        if (error != CastError.PairingCancelled) {
            emit(Event.Notice(error.message))
        }
    }

    /**
     * Ends [run]: its own capture first (local and instant: the next session never finds it running, and no later
     * step of this teardown can touch the next session's capture), then each TV's connection (the TV told, which can
     * take seconds), then its coroutines.
     */
    private suspend fun release(run: MirrorRun) {
        if (run.releasing) return
        run.releasing = true
        releasing += run
        withContext(NonCancellable) {
            try {
                host.stopCapture(run.capture)
                // Every TV at once, on the run's own dispatcher, out of reach of the run's cancellation (below).
                val on = run.scope.coroutineContext.minusKey(Job)
                supervisorScope { run.targets.toList().map { t -> launch(on) { releaseLink(t, "closed by Allcast") } }.forEach { it.join() } }
                run.scope.cancel()
            } finally {
                releasing -= run
                run.released.complete(Unit)
            }
        }
    }

    /** Tells [t]'s TV the cast is over and closes its connection ([why] for the journal), then its coroutines. */
    private suspend fun releaseLink(t: Target, why: String) {
        withContext(NonCancellable) {
            t.linkJob?.cancel()
            t.pauseJob?.cancel()
            t.link?.let { l ->
                val t0 = host.now()
                quietly { l.connection.stopMirroring() }
                l.close()
                log(t.device, t.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, detail = "$why in ${host.now() - t0} ms")
            }
            t.link = null
            t.scope.cancel()
        }
    }

    /** Follows a live session: stats, preview, protected content, the end of the capture, each TV's link. */
    private fun watch(run: MirrorRun, capture: CaptureHandle) {
        run.scope.launch {
            // Only while the session page shows it: the capture makes no preview picture that nobody looks at.
            _preview.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { watched ->
                if (watched) capture.preview.collect { _preview.value = it }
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
        run.scope.launch {
            // The weaker TV, by its device id (two TVs at once).
            capture.limitedBy.collect { l -> _session.update { it?.copy(limitedBy = l) } }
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
            val locked = run.locked || host.phone.lockedNow()
            log(run.device, run.impl.protocol, CastJournal.Step.Capture, CastJournal.Outcome.Ended, e, if (locked) "the phone locked (${e?.detail})" else null)
            end(run, if (locked) R.string.cast_stopped_locked else R.string.cast_capture_stopped)
        }
        run.scope.launch {
            // The first TV's connection changes on reconnection, and with the TVs: follow the current one's figures.
            val linkStats = run.targetsFlow
                .flatMapLatest { ts -> ts.firstOrNull()?.links ?: flowOf(null) }
                .flatMapLatest { it?.connection?.mirrorStats ?: flowOf(MirrorLinkStats()) }
            combine(capture.stats, linkStats) { c, l -> stats(c, l) }.collect { st -> _session.update { it?.copy(stats = st) } }
        }
        watchTarget(run, run.primary, capture)
        run.scope.launch {
            // The keys drive the TVs only while their sound is the phone's: a session live, its sound sent. Never while
            // paused (by the user, a call, the lock screen or heat) or lost: the keys are then the phone's own. The
            // panel shows the first TV whose volume can be set, live (docs/cast-core.md §3).
            val volumes = run.targetsFlow.flatMapLatest { ts ->
                if (ts.isEmpty()) flowOf(emptyList())
                else combine(ts.map { t -> t.links.flatMapLatest { it?.connection?.tvVolume ?: flowOf(null) }.map { t.id to it } }) { it.toList() }
            }
            val keysOnTv = _session.map { s ->
                s != null && s.status != SessionStatus.Lost && s.status != SessionStatus.Paused && s.soundToTv(true)
            }.distinctUntilChanged()
            val live = _session.map { s -> s?.tvs?.filter { it.link == TvLinkState.Live }?.map { it.deviceId }?.toSet().orEmpty() }.distinctUntilChanged()
            combine(volumes, keysOnTv, live) { vs, on, l ->
                if (on) vs.firstOrNull { (id, v) -> v != null && id in l }?.second else null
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

    /** Follows one TV of a live session: its latency, whether its sound is carried, its link. */
    private fun watchTarget(run: MirrorRun, t: Target, capture: CaptureHandle) {
        t.scope.launch {
            t.links.flatMapLatest { it?.connection?.mirrorStats ?: flowOf(MirrorLinkStats()) }.collect { st ->
                _session.update { s -> s?.updateTv(t.id) { it.copy(latencyMs = st.latencyMs) } }
            }
        }
        t.source?.let { src ->
            capture.soundCarriedBy(src)?.let { carried ->
                t.scope.launch { carried.collect { c -> _session.update { s -> s?.updateTv(t.id) { it.copy(soundCarried = c) } } } }
            }
        }
        t.linkJob = t.scope.launch { followLink(run, t, retryFirst = false) }
    }

    // What pauses or lightens a live session besides the user: a call, the lock screen, the heat, a lost TV.

    /** Follows the phone's call, lock and heat for [run] (host.phone), as long as it runs. */
    private fun guard(run: MirrorRun, capture: CaptureHandle) {
        val phone = host.phone
        run.scope.launch {
            phone.inCall.collectLatest { inCall ->
                if (inCall) {
                    if (!run.callOverridden) hold(run, PauseReason.Call, true, "a call rings or runs")
                } else {
                    // The dialer still shows « Call ended » and the caller's name for a moment after the hang-up (and
                    // some phones pass through the normal mode between ringing and the call): resume a little later.
                    if (PauseReason.Call in run.holds) delay(CALL_END_GRACE_MS)
                    run.callOverridden = false
                    hold(run, PauseReason.Call, false, "the call ended")
                }
            }
        }
        run.scope.launch {
            phone.locked.collect { locked ->
                run.locked = locked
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

    /** Adds or lifts the pause [reason] of [run] (journalled when it changes). */
    private fun hold(run: MirrorRun, reason: PauseReason, on: Boolean, why: String) {
        if (mirror !== run || (reason in run.holds) == on) return
        if (on) run.holds += reason else run.holds -= reason
        log(run.device, run.impl.protocol, CastJournal.Step.Pause, if (on) CastJournal.Outcome.Started else CastJournal.Outcome.Ended, detail = "${reason.name}: $why")
        applyHolds(run)
    }

    /**
     * Puts the capture, the receivers and the session in step with [run]'s pauses and its TVs' losses: the capture
     * stops encoding the screen while any pause holds or every TV is lost; each TV still connected is told about
     * pauses (a lost one is gone); the session says the first reason (PauseReason.shown), is Lost only once every TV
     * is, and counts the paused time out of its clock.
     *
     * With the TV card (CaptureHandle.cardsOnTv), a pause shows its card ([TvCard.forPause]) instead of the frozen
     * screen, on both TVs (one encode): the capture stops drawing the screen, draws the card and waits for its key
     * frame, then each receiver is paused (Google Cast: once it acknowledged the card). Nothing more is encoded only
     * once nobody takes the paused stream ([idleWanted]). A TV added or back during the pause gets the card again.
     */
    private fun applyHolds(run: MirrorRun) {
        if (mirror !== run) return
        val capture = run.capture
        val reason = PauseReason.shown(run.holds)
        val allLost = run.allLost
        if (capture != null && capture.cardsOnTv && !allLost) {
            val want = reason?.let(TvCard::forPause)
            when {
                want != null && want != run.card -> showCard(run, capture, want)
                want != null -> pauseNewcomers(run, capture, want)
                run.card != null -> {
                    run.cardJob?.cancel()
                    run.cardJob = null
                    run.card = null
                    holdsWithoutCard(run)
                }
                else -> holdsWithoutCard(run)
            }
        } else {
            // No card (no GL relay), or every TV lost: the TVs keep the last picture, or are gone.
            run.cardJob?.cancel()
            run.cardJob = null
            run.card = null
            holdsWithoutCard(run)
        }
        val now = host.now()
        _session.update { s ->
            if (s == null) return@update null
            val since = s.pausedSince
            s.copy(
                status = when {
                    allLost -> SessionStatus.Lost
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
     * Nothing at all is encoded when nobody takes the paused stream: every TV lost, the phone too hot, or every TV still
     * connected takes nothing while paused (Google Cast) and, with a card ([needAck]), has the card already. One TV
     * that takes the repeats (AirPlay) keeps the card coming for both.
     */
    private fun idleWanted(run: MirrorRun, needAck: Boolean): Boolean {
        val allLost = run.allLost
        if (run.holds.isEmpty() && !allLost) return false
        if (PauseReason.Heat in run.holds) return true
        // A TV being added needs pictures (its stream's start, the card's key frame): the encoder runs until it is in.
        if (run.targets.any { it.connecting }) return false
        if (allLost) return true
        val connected = run.active.filter { !it.lost }
        return connected.all { t ->
            t.link?.connection?.capabilities?.framesWhilePaused == false && (!needAck || t.pauseAcked)
        }
    }

    /** The TVs to tell about a pause: connected, mirroring, not lost. */
    private fun receivers(run: MirrorRun): List<Target> = run.active.filter { !it.lost && it.link != null }

    /**
     * Shows [card] on the TVs for the pause that holds (entering a pause, or its reason changed): the idle lifted, the
     * screen stopped, the card drawn and its key frame awaited, each receiver paused after it, then idle if wanted.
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
        val tvs = receivers(run)
        val wasPaused = tvs.filter { it.receiverPaused }.toSet()
        tvs.forEach { it.pauseJob?.cancel(); it.receiverPaused = true; it.pauseAcked = false }
        run.cardJob = run.scope.launch {
            // A receiver already paused (the reason changed) takes the new card's key frame: unpaused for it first.
            for (t in tvs) {
                val conn = t.link?.connection ?: continue
                if (t in wasPaused && conn.capabilities.framesWhilePaused == false) conn.setMirrorPaused(false)
            }
            val pts = capture.showCard(card)
            if (pts == null) {
                log(run.device, run.impl.protocol, CastJournal.Step.Pause, CastJournal.Outcome.Failed,
                    detail = "the « Paused » card was not encoded in time: the TV keeps the last picture")
            }
            coroutineScope {
                for (t in tvs) launch {
                    if (t.lost) return@launch
                    t.link?.connection?.setMirrorPaused(true, pts)
                    t.pauseAcked = true
                }
            }
            if (idleWanted(run, needAck = true)) setIdle(run, true)
        }
    }

    /**
     * The card is up and a TV has not been told yet (added, or back after a loss, during the pause): the card is drawn
     * again for its key frame, which that TV gets, then it is paused; idle again once nobody takes the stream.
     */
    private fun pauseNewcomers(run: MirrorRun, capture: CaptureHandle, card: TvCard) {
        val newcomers = receivers(run).filter { !it.receiverPaused }
        if (newcomers.isEmpty()) {
            // A TV left (removed, or lost): the one left may take nothing while paused, and have the card already.
            if (run.cardJob?.isActive != true && idleWanted(run, needAck = true)) setIdle(run, true)
            return
        }
        setIdle(run, false)
        for (t in newcomers) {
            t.receiverPaused = true
            t.pauseAcked = false
            t.pauseJob?.cancel()
            t.pauseJob = run.scope.launch {
                run.cardJob?.join()
                val pts = capture.showCard(card)
                if (t.lost) return@launch
                t.link?.connection?.setMirrorPaused(true, pts)
                t.pauseAcked = true
                if (run.card == card && idleWanted(run, needAck = true)) setIdle(run, true)
            }
        }
    }

    /** Today's steps without a card: the capture paused or resumed, idle, each receiver told. */
    private fun holdsWithoutCard(run: MirrorRun) {
        val captureOff = run.holds.isNotEmpty() || run.allLost
        // Nothing at all is encoded when nobody takes the paused stream: the TVs are lost or the phone too hot, or the
        // receivers take nothing while paused. Lifted before the pictures flow again, set once they stopped.
        val idle = idleWanted(run, needAck = false)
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
        for (t in receivers(run)) {
            if (receiverPaused == t.receiverPaused) continue
            t.pauseJob?.cancel()
            t.receiverPaused = receiverPaused
            t.pauseAcked = false
            t.link?.connection?.let { c -> run.scope.launch { c.setMirrorPaused(receiverPaused) } }
        }
    }

    /** Tells [run]'s capture to encode nothing at all ([idle]) or to encode again, when that changes. */
    private fun setIdle(run: MirrorRun, idle: Boolean) {
        if (run.idle == idle) return
        run.idle = idle
        run.capture?.setIdle(idle)
    }

    /** [t] is lost ([lost]) or back: nothing goes to it while it is lost; encoding stops once every TV is. */
    private fun setLost(run: MirrorRun, t: Target, lost: Boolean, retry: Int) {
        if (t.lost != lost) {
            t.lost = lost
            // A new link starts unpaused: tell it again (and show it the card again).
            t.receiverPaused = false
            t.pauseAcked = false
            t.pauseJob?.cancel()
            val others = run.active.size > 1
            log(t.device, t.impl.protocol, CastJournal.Step.Pause, if (lost) CastJournal.Outcome.Started else CastJournal.Outcome.Ended,
                detail = when {
                    lost && others -> "Lost: nothing sent to this TV until it is back; the other TV goes on"
                    lost -> "Lost: encoding stopped until the TV is back"
                    others -> "Lost: the TV is back"
                    else -> "Lost: the TV is back, encoding again"
                })
        }
        _session.update { s -> s?.updateTv(t.id) { it.copy(link = if (lost) TvLinkState.Lost else TvLinkState.Live, retry = retry) } }
        applyHolds(run)
    }

    // The TVs' volume, from the phone's volume keys (capture/TvVolumeKeys.kt).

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
     * Sends the volume keys' requests to the TVs, one burst at a time: the requests that came meanwhile are merged
     * into one target per TV, shown at once ([tvVolume]: the first TV the keys drive) and sent. The rule (two TVs,
     * docs/cast-core.md §3): every TV whose sound is the phone's and whose volume can be set moves by the same steps,
     * each from its own level; the panel's slider sets the first, and the other moves by as many steps (within its
     * range). The first of a burst re-reads a TV's volume when its protocol has to ask for it (its own remote may have
     * moved it since). The journal gets one line per burst and per TV, once it settles.
     */
    private suspend fun followVolume(run: MirrorRun) {
        for (first in run.volumeAsks) {
            val drivers = run.active.filter { !it.lost && it.link?.connection?.tvVolume?.value != null }
            if (drivers.isEmpty()) continue
            val refresh = host.now() - run.volumeAt > VOLUME_REFRESH_MS
            if (refresh) coroutineScope { drivers.forEach { t -> launch { t.link?.connection?.refreshTvVolume() } } }
            if (mirror !== run) continue
            // What each TV said last (a refresh just read it); for the first, what the keys show otherwise.
            val befores = drivers.mapNotNull { t ->
                val conn = t.link?.connection ?: return@mapNotNull null
                val v = (if (t === drivers.first()) conn.tvVolume.value?.takeIf { _tvVolume.value != null } ?: _tvVolume.value else conn.tvVolume.value)
                    ?: return@mapNotNull null
                Triple(t, conn, v)
            }
            if (befores.isEmpty()) continue
            val targets = IntArray(befores.size) { befores[it].third.steps }
            var presses = 0
            var ask: VolumeAsk? = first
            while (ask != null) {
                when (ask) {
                    is VolumeAsk.Step -> for (i in targets.indices) targets[i] = RemoteVolume.step(targets[i], ask.direction)
                    is VolumeAsk.To -> {
                        val to = ask.steps.coerceIn(0, RemoteVolume.STEPS)
                        val delta = to - targets[0]
                        targets[0] = to
                        for (i in 1 until targets.size) targets[i] = (targets[i] + delta).coerceIn(0, RemoteVolume.STEPS)
                    }
                }
                presses++
                ask = run.volumeAsks.tryReceive().getOrNull()
            }
            run.volumeAt = host.now()
            coroutineScope {
                befores.forEachIndexed { i, (t, conn, before) ->
                    val target = targets[i]
                    if (target == before.steps && !before.muted) return@forEachIndexed
                    // The session may have ended meanwhile (its teardown takes seconds): the keys are the phone's again.
                    if (mirror !== run || _tvVolume.value == null) return@forEachIndexed
                    val level = RemoteVolume.fromSteps(target)
                    if (i == 0) _tvVolume.value = TvVolume(level, muted = before.muted && target == 0)
                    launch {
                        val ok = conn.setTvVolume(level)
                        if (mirror !== run) return@launch
                        if (i == 0 && !ok && _tvVolume.value != null) _tvVolume.value = before
                        noteVolume(run, t, before, target, presses, ok)
                    }
                }
            }
        }
    }

    /** One journal line per burst of volume keys and per TV, [VOLUME_SETTLE_MS] after the last, [MAX_VOLUME_LINES] per TV. */
    private fun noteVolume(run: MirrorRun, t: Target, before: TvVolume, target: Int, presses: Int, ok: Boolean) {
        if (t.volumeFrom == null) t.volumeFrom = before
        t.volumePresses += presses
        if (!ok) t.volumeFailed = true
        t.volumeLog?.cancel()
        t.volumeLog = run.scope.launch {
            delay(VOLUME_SETTLE_MS)
            val start = t.volumeFrom ?: before
            val n = t.volumePresses
            val failed = t.volumeFailed
            t.volumeFrom = null
            t.volumePresses = 0
            t.volumeFailed = false
            t.volumeLog = null
            t.volumeLines++
            if (t.volumeLines > MAX_VOLUME_LINES + 1) return@launch
            val now = (t.link?.connection?.tvVolume?.value ?: TvVolume(RemoteVolume.fromSteps(target))).describe()
            log(
                t.device, t.impl.protocol, CastJournal.Step.Status,
                if (failed) CastJournal.Outcome.Failed else CastJournal.Outcome.Ok,
                detail = if (t.volumeLines > MAX_VOLUME_LINES) "TV volume: further changes are not noted"
                else "TV volume ${start.describe()} → $now by the phone's volume keys ($n ${if (n == 1) "request" else "requests"})" +
                    if (failed) "; the TV did not take one of them" else "",
            )
        }
    }

    /**
     * « Synchro du son » changed during a session ([ms], already stored as the app's setting): each TV's stream takes
     * it live, or at its next (re)connection, or cannot ([SyncApply]); the page says which.
     */
    fun setSoundSync(ms: Int) {
        val run = mirror ?: return
        run.syncMs = SoundSync.clamp(ms)
        val applied = run.active.mapNotNull { t ->
            val conn = t.link?.connection ?: return@mapNotNull null
            val a = conn.setSoundSync(run.syncMs)
            _session.update { s -> s?.updateTv(t.id) { it.copy(soundSync = a) } }
            t to a
        }
        if (applied.isEmpty()) return
        run.syncLog?.cancel()
        run.syncLog = run.scope.launch {
            delay(VOLUME_SETTLE_MS)
            for ((t, a) in applied) {
                log(
                    t.device, t.impl.protocol, CastJournal.Step.Status, CastJournal.Outcome.Ok,
                    detail = "sound sync ${SoundSync.label(run.syncMs)}: " + when (a) {
                        SyncApply.Live -> "applied live"
                        SyncApply.NextConnection -> "applied as far as this stream allows, fully at the next connection"
                        SyncApply.Unsupported -> "not on this stream (the TV's own player times it)"
                    },
                )
            }
        }
    }

    private fun stats(c: CaptureStats, l: MirrorLinkStats): SessionStats? {
        val lines = if (c.width != null && c.height != null) minOf(c.width, c.height) else null
        val s = SessionStats(lines, c.fps, c.bitrate?.let { Math.round(it / 100_000.0) / 10.0 }, l.latencyMs)
        return if (s == SessionStats()) null else s
    }

    private suspend fun followLink(run: MirrorRun, t: Target, retryFirst: Boolean) {
        var retry = retryFirst
        while (true) {
            if (!retry) {
                val link = t.link ?: return
                val st = link.connection.link.first { it is LinkState.Lost || it is LinkState.Closed }
                log(t.device, t.impl.protocol, CastJournal.Step.Link, CastJournal.Outcome.Ended, (st as? LinkState.Lost)?.error)
                when (st) {
                    LinkState.Closed -> {
                        // With two TVs, the one that ended the cast on its side leaves alone.
                        if (run.active.size > 1) {
                            removeTarget(run, t, "stopped by the TV")
                            emit(Event.Notice(R.string.session_tv_ended_by_tv, names = listOf(t.device.name)))
                        } else {
                            end(run, R.string.cast_ended_by_tv)
                        }
                        return
                    }
                    is LinkState.Lost -> {
                        setLost(run, t, true, 0)
                        if (!st.error.retryable) return
                    }
                    else -> return
                }
            }
            retry = false
            val capture = run.capture ?: return
            if (!reconnect(run, t, capture)) {
                setLost(run, t, true, 0)
                return
            }
        }
    }

    /**
     * « Nouvelle tentative… » for [t]: up to [backoffMs].size attempts; true once mirroring again. Each attempt goes to
     * the TV's address as discovery lists it now (a TV restarted with another address keeps its id), and the wait
     * before one is cut short when discovery hears the TV at another address. A cancelled attempt (the session stopped
     * while it connects) closes the connection it opened.
     */
    private suspend fun reconnect(run: MirrorRun, t: Target, capture: CaptureHandle): Boolean {
        for ((i, wait) in backoffMs.withIndex()) {
            setLost(run, t, true, i + 1)
            withTimeoutOrNull(wait) {
                // A list that ends without the TV elsewhere (no discovery) leaves the wait to its full length.
                if (host.devices.firstOrNull { moved(t, it) != null } == null) awaitCancellation()
            }
            t.link?.let { l ->
                t.link = null
                try {
                    quietly { l.connection.stopMirroring() }
                } finally {
                    l.close()
                }
            }
            followAddress(t)
            val link = (open(t.device, t.impl, t.scope, null) as? CastResult.Ok)?.value ?: continue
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
                if (link.connection.startMirroring(t.source ?: capture) is CastResult.Ok) {
                    t.link = link
                    val sync = link.connection.setSoundSync(run.syncMs)
                    _session.update { s -> s?.updateTv(t.id) { it.copy(soundSync = sync) } }
                    // The new link is told about a pause that holds (applyHolds), and the session leaves Lost.
                    setLost(run, t, false, 0)
                    capture.requestKeyFrame()
                    return true
                }
            } catch (c: CancellationException) {
                if (t.link !== link) {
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
        return false
    }

    /**
     * The device discovery lists now under [t]'s device id when it reaches [t]'s protocol at another address than the
     * one [t] knows, else null.
     */
    private fun moved(t: Target, devices: List<Device>): Device? {
        val p = t.impl.protocol
        val now = devices.firstOrNull { it.id == t.device.id } ?: return null
        val at = now.endpoint(p) ?: return null
        val was = t.device.endpoint(p)
        return now.takeIf { was == null || was.host != at.host || was.port != at.port }
    }

    /** Moves [t] to the TV's new address when discovery lists it at another one (journalled). */
    private suspend fun followAddress(t: Target) {
        val now = moved(t, host.devices.firstOrNull().orEmpty()) ?: return
        val p = t.impl.protocol
        val was = t.device.endpoint(p)?.let { "${it.host}:${it.port}" } ?: "none"
        val at = now.endpoint(p)?.let { "${it.host}:${it.port}" }
        log(t.device, p, CastJournal.Step.Link, CastJournal.Outcome.Started, detail = "the TV is back at another address: $was → $at (discovery)")
        t.device = now
    }

    private suspend fun end(run: MirrorRun, @StringRes notice: Int?) {
        if (mirror !== run) return
        mirror = null
        _tvVolume.value = null
        // The pages first: the teardown can take seconds, and a new session may start meanwhile (its state is not
        // this one's to clear).
        _session.value = null
        _preview.value = null
        _connect.value = null
        emit(Event.SessionEnded)
        notice?.let { emit(Event.Notice(it)) }
        release(run)
    }

    // Two TVs at once (docs/cast-core.md §3).

    /** What [addTv] did. */
    enum class AddResult {
        /** The TV is being connected (its row says so); a failure is said by a notice. */
        Started,
        /** No live session (none, or every TV lost). */
        NoSession,
        /** [MAX_TVS] already. */
        Full,
        /** That TV is already one of the session's. */
        AlreadyOn,
        /** None of its protocols receives a screen from Allcast (Miracast goes through the phone's own panel). */
        NotReceivable,
        /** Paused on a phone whose capture cannot draw the card: the new TV would get no picture. */
        Paused,
        /** The phone is too hot: nothing is encoded. */
        TooHot,
    }

    /**
     * Adds [device] to the running session (⋮ › « Add a TV »): the same capture, no new consent. The protocol follows the
     * same rule as the first TV's: [preferred] (the user's pick on the Add page) or the recommended one first, then the
     * rest of the ranking, each once (CastRegistry.mirrorOptions; Miracast is not one of them). Its steps show on its
     * row; a code screen comes over the session page when its TV asks for one.
     */
    fun addTv(device: Device, preferred: Protocol?): AddResult {
        val run = mirror ?: return AddResult.NoSession
        val capture = run.capture
        if (_session.value == null || capture == null || run.releasing || run.allLost) return AddResult.NoSession
        if (run.targets.size >= MAX_TVS) return AddResult.Full
        if (run.targets.any { it.id == device.id }) return AddResult.AlreadyOn
        val options = registry.mirrorOptions(device)
        val recommended = options.firstOrNull() ?: return AddResult.NotReceivable
        if (PauseReason.Heat in run.holds) return AddResult.TooHot
        if (run.holds.isNotEmpty() && !capture.cardsOnTv) return AddResult.Paused
        val first = options.firstOrNull { it.protocol == preferred } ?: recommended
        val note = if (first !== recommended) "preferred by the user (recommended: ${recommended.protocol.name})" else null
        val origin = if (first === recommended) ProtocolOrigin.Recommended else ProtocolOrigin.Picked
        val t = Target(device, first.impl, note, origin, run.scope, added = true)
        run.targets += t
        run.publishTargets()
        _session.update { s -> s?.copy(tvs = s.tvs + SessionTv(device.id, first.protocol, origin, link = TvLinkState.Connecting)) }
        // ATOMIC: a cancel before it runs still goes through its own clean-up (the row would stay « connecting »).
        t.job = run.scope.launch(start = CoroutineStart.ATOMIC) { addTarget(run, t, capture) }
        return AddResult.Started
    }

    private suspend fun addTarget(run: MirrorRun, t: Target, capture: CaptureHandle) {
        try {
            // Cancelled (×, « Annuler ») before it ran: straight to the clean-up below.
            currentCoroutineContext().ensureActive()
            log(t.device, null, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = "second TV: ${CastJournal.endpoints(t.device)}")
            t.preferred?.let { log(t.device, t.impl.protocol, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = it) }
            // The new TV needs pictures (a card while paused): the encoder runs while it starts.
            setIdle(run, false)
            t.source = capture.tap(t.id)
            while (true) {
                val error = attemptMirror(run, t, addSteps(t.id)) ?: break
                t.tried += t.impl.protocol
                val dead = capture.ended.value
                val next = if (dead == null) fallback(t.device, Capability.Mirror, error, t.tried) else null
                if (next == null || mirror !== run) {
                    failTarget(run, t, dead ?: error)
                    return
                }
                t.impl = next
                _session.update { s -> s?.updateTv(t.id) { it.copy(protocol = next.protocol, step = 0) } }
            }
            if (mirror !== run) return
            // Cancelled while it connected without suspending since: it does not join.
            currentCoroutineContext().ensureActive()
            t.connecting = false
            val conn = t.link?.connection
            _session.update { s ->
                s?.updateTv(t.id) {
                    it.copy(
                        protocol = t.impl.protocol,
                        origin = if (t.tried.isEmpty()) t.origin else ProtocolOrigin.Fallback(t.firstTried),
                        link = TvLinkState.Live, step = 0,
                        delayed = conn?.capabilities?.delayedMirror == true,
                        soundSync = conn?.setSoundSync(run.syncMs),
                    )
                }
            }
            log(t.device, t.impl.protocol, CastJournal.Step.Status, CastJournal.Outcome.Ok, detail = "second TV mirroring, along with ${run.primary.device.name}")
            watchTarget(run, t, capture)
            // Told the pause that holds (the card's key frame first), or idle again when nobody takes the stream.
            applyHolds(run)
            emit(Event.LeaveCastFlow)
        } catch (c: CancellationException) {
            withContext(NonCancellable) { dropTarget(run, t, "addition cancelled") }
            // Not once the session is over: a new cast's « Connexion en cours » may be up by then.
            if (mirror === run) emit(Event.LeaveCastFlow)
            throw c
        }
    }

    /** An addition failed: the TV leaves the session, which goes on with the first; the snackbar says why. */
    private suspend fun failTarget(run: MirrorRun, t: Target, error: CastError) {
        dropTarget(run, t, "not added")
        if (mirror !== run) return
        emit(Event.LeaveCastFlow)
        if (error != CastError.PairingCancelled) {
            emit(Event.Notice(R.string.session_add_failed, names = listOf(t.device.name), detail = error.message))
        }
    }

    /**
     * Takes [t] out of [run] ([why] for the journal): off the page at once, its tap left, its connection closed. The
     * other TV goes on (it becomes the first); idle may now be due. The session ends when no TV is left.
     */
    private suspend fun dropTarget(run: MirrorRun, t: Target, why: String) {
        if (t !in run.targets) return
        run.targets -= t
        run.publishTargets()
        if (mirror === run && run.targets.isEmpty()) {
            end(run, null)
            return
        }
        // The session shown may already be the next cast's (this one ending): only this one's page changes.
        if (mirror === run) {
            _session.update { s -> s?.takeIf { it.tvs.size > 1 }?.copy(tvs = s.tvs.filter { it.deviceId != t.id }) ?: s }
            applyHolds(run)
        }
        t.source?.let { src -> run.capture?.untap(src) }
        releaseLink(t, why)
        log(t.device, t.impl.protocol, CastJournal.Step.Status, CastJournal.Outcome.Ended, detail = "TV $why; ${run.targets.size} left")
    }

    private suspend fun removeTarget(run: MirrorRun, t: Target, why: String) = dropTarget(run, t, why)

    /** × on a TV's row: that TV leaves the cast; the last one ends it ([stopSession]). An addition in progress is cancelled. */
    fun removeTv(deviceId: String) {
        val run = mirror ?: return
        val t = run.targets.firstOrNull { it.id == deviceId } ?: return
        if (run.targets.none { it !== t && !it.connecting }) {
            stopSession()
            return
        }
        if (t.connecting) {
            t.job?.cancel()
            return
        }
        scope.launch { removeTarget(run, t, "removed by the user") }
    }

    /** « Se reconnecter » on a lost TV's row: tries again at once, that TV only. */
    fun reconnectTv(deviceId: String) {
        val run = mirror ?: return
        val t = run.targets.firstOrNull { it.id == deviceId && it.lost } ?: return
        val capture = run.capture ?: return
        if (capture.ended.value != null) return reconnect()
        t.linkJob?.cancel()
        t.linkJob = t.scope.launch { followLink(run, t, retryFirst = true) }
    }

    /** « Annuler » on « Connexion en cours », or the code screen closed. */
    fun cancelConnect() {
        pinAnswer?.complete(null)
        if (_requests.value is Request.Consent) _requests.value = null
        val run = mirror ?: pending
        _connect.value = null
        _pin.value = null
        if (run != null && _session.value != null && mirror === run) {
            // An addition's code screen: only that TV's connection stops, the session goes on.
            run.targets.filter { it.connecting }.forEach { it.job?.cancel() }
            emit(Event.LeaveCastFlow)
            return
        }
        if (run == null || _session.value != null) return
        pending = null
        mirror = null
        run.scope.cancel()
        scope.launch { release(run) }
        emit(Event.LeaveCastFlow)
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
        if (_session.value == null || run.allLost) return
        if (run.holds.isEmpty()) {
            hold(run, PauseReason.User, true, "by the user")
            return
        }
        if (PauseReason.Call in run.holds) run.callOverridden = true
        hold(run, PauseReason.Call, false, "resumed by the user during the call")
        hold(run, PauseReason.User, false, "resumed by the user")
    }

    /** « Arrêter »: the session ends (the notification, the tile and the page all call this). */
    fun stopSession() {
        val run = mirror
        if (run == null) {
            _session.value = null
            _preview.value = null
            return
        }
        scope.launch { end(run, null) }
    }

    /**
     * « Réessayer » after a loss (the page, the notification, the tile): tries again at once, with the same capture,
     * every TV that is lost; when the capture is gone, starts over with the first TV (a new consent).
     */
    fun reconnect() {
        val run = mirror
        val capture = run?.capture
        if (run == null || capture == null || capture.ended.value != null) {
            val s = _session.value ?: return
            val device = run?.device ?: return
            if (run.targets.size > 1) log(device, run.impl.protocol, CastJournal.Step.Begin, CastJournal.Outcome.Started, detail = "the capture is gone: starting over with the first TV only")
            // begin() ends the old session before asking for a new consent. The protocol that mirrored goes first again.
            start(device, s.source, s.protocol, "the protocol of the lost session", s.origin)
            return
        }
        for (t in run.active.filter { it.lost }) {
            t.linkJob?.cancel()
            t.linkJob = t.scope.launch { followLink(run, t, retryFirst = true) }
        }
    }

    fun setQuality(q: Quality) { mirror?.capture?.setQuality(q) }

    /** « Son sur la TV » during a session: RECORD_AUDIO is asked first if needed. */
    fun setSoundOnTv(on: Boolean) {
        val run = mirror ?: return
        if (on && !host.hasAudioPermission()) {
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

    internal fun seedJournal(entries: List<CastJournal.Entry>) = journal.seed(entries)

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
        /** How long a new mirroring session waits for the previous one's teardown. */
        const val RELEASE_WAIT_MS = 5_000L
        /** A volume key after this long re-reads the TV's volume first. */
        const val VOLUME_REFRESH_MS = 10_000L
        /** The journal notes a burst of volume keys (or of sync steps) this long after the last one. */
        const val VOLUME_SETTLE_MS = 2_000L
        const val MAX_VOLUME_LINES = 12
        const val MAX_KEY_LINES = 6
        /** How long after a call ends the picture resumes (the dialer's « Call ended » screen, a mode that flickers). */
        const val CALL_END_GRACE_MS = 3_000L
        /**
         * TVs one session mirrors to at once. More is not trivially safe: the Wi-Fi's airtime, one more AAC encoder,
         * more streams sharing one encoder's bitrate.
         */
        const val MAX_TVS = 2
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
        is CastError.Unreachable, is CastError.Timeout -> true
        else -> false
    }

/** What the snackbar says for an error. */
@get:StringRes
val CastError.message: Int
    get() = when (this) {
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
    }
