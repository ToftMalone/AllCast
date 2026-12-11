package com.allcast.cast

import android.graphics.Bitmap
import androidx.annotation.StringRes
import com.allcast.R
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Capability
import com.allcast.model.ConnectState
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.PlayerState
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import com.allcast.stream.HttpLease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The casting core (docs/cast-core.md §3), one per process (AllcastApplication.cast): it picks the protocol for a
 * device, connects through it, runs the mirroring session and the remote player, and reconnects after a loss. The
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
    /** Media: attempts to get a lost renderer back before giving up. */
    private val mediaRetries: Int = 3,
) {
    /** One-off things the pages do (navigation, a snackbar). */
    sealed interface Event {
        data class ShowConnecting(val deviceId: String) : Event
        data class ShowPin(val deviceId: String) : Event
        /** The code was sent: back from the code screen to « Connexion en cours ». */
        data object PinDone : Event
        data object ShowSession : Event
        data object ShowPlayer : Event
        data object ShowBrowser : Event
        /** The connection failed or was cancelled: leave « Connexion en cours » and the code screen. */
        data object LeaveCastFlow : Event
        /** The mirroring session is over. */
        data object SessionEnded : Event
        /** The media stopped (the TV stopped it, it failed). */
        data object PlayerEnded : Event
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

    private val _player = MutableStateFlow<PlayerState?>(null)
    val player: StateFlow<PlayerState?> = _player.asStateFlow()

    private val _pin = MutableStateFlow<PinRequest?>(null)
    val pin: StateFlow<PinRequest?> = _pin.asStateFlow()

    private val _browserAddress = MutableStateFlow<String?>(null)
    val browserAddress: StateFlow<String?> = _browserAddress.asStateFlow()

    private val _requests = MutableStateFlow<Request?>(null)
    val requests: StateFlow<Request?> = _requests.asStateFlow()

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 32)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    private fun emit(e: Event) { _events.tryEmit(e) }

    /** The controller's dispatcher, without its job (a protocol's coroutine keeps its own). */
    private val main = scope.coroutineContext.minusKey(Job)

    // What the protocols can do, for the pages that say « not available yet » otherwise.

    fun canMirror(device: Device): Boolean = registry.best(device, Capability.Mirror) != null

    fun canPlay(device: Device, type: MediaType): Boolean = registry.best(device, type.need) != null

    val browserAvailable: Boolean get() = registry.browser != null

    /** The pseudo-device of the browser mode while it runs (its session's deviceId is [BROWSER_DEVICE_ID]). */
    var browserDevice: Device? = null
        private set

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
        override val job: CastJob,
        override val settings: AppSettings,
        override val scope: CoroutineScope,
        private val deviceId: String,
        private val protocol: Protocol,
        private val showProgress: Boolean,
    ) : CastContext {
        val leases = ArrayList<HttpLease>()
        override val android get() = host.android
        override val localAddress: String? get() = host.localAddress

        override fun progress(step: ConnectStep) {
            if (!showProgress) return
            this@CastController.scope.launch {
                _connect.update { c -> if (c != null && c.deviceId == deviceId) c.copy(step = maxOf(c.step, step.ordinal)) else c }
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

        override suspend fun http(): CastResult<HttpLease> {
            val r = host.lease()
            if (r is CastResult.Ok) synchronized(leases) { leases += r.value }
            return r
        }
    }

    private var pinAnswer: CompletableDeferred<String?>? = null

    /** Opens a connection to [device] through [impl]; its scope is a child of [parent]. */
    private suspend fun open(device: Device, impl: CastProtocol, job: CastJob, parent: CoroutineScope, showProgress: Boolean): CastResult<Link> {
        val endpoint = device.endpoint(impl.protocol) ?: return CastResult.Err(CastError.NotSupported("no endpoint"))
        val connScope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
        val ctx = Ctx(job, host.settings(), connScope, device.id, impl.protocol, showProgress)
        val r = try {
            impl.connect(device, endpoint, ctx)
        } catch (c: CancellationException) {
            connScope.cancel()
            withContext(NonCancellable) { ctx.leases.forEach { runCatching { it.close() } } }
            throw c
        } catch (t: Throwable) {
            CastResult.Err(CastError.Failed(t.toString()))
        }
        return when (r) {
            is CastResult.Ok -> CastResult.Ok(Link(r.value, connScope, synchronized(ctx.leases) { ctx.leases.toList() }))
            is CastResult.Err -> {
                connScope.cancel()
                ctx.leases.forEach { runCatching { it.close() } }
                r
            }
        }
    }

    // Mirroring.

    private inner class MirrorRun(val device: Device, val impl: CastProtocol, val source: ScreenSource, val browser: Boolean) {
        val scope = CoroutineScope(this@CastController.scope.coroutineContext + SupervisorJob(this@CastController.scope.coroutineContext[Job]))
        var capture: CaptureHandle? = null
        val links = MutableStateFlow<Link?>(null)
        var link: Link?
            get() = links.value
            set(v) { links.value = v }
        var linkJob: Job? = null
        var paused = false
    }

    private var pending: MirrorRun? = null
    private var mirror: MirrorRun? = null

    /**
     * « Dupliquer l’écran » on [device]: asks for the consent (and the microphone-free audio capture permission when
     * the sound goes to the TV), then connects ([onConsent]). False when no implemented protocol can mirror to it:
     * the caller says it is not available yet.
     */
    fun startMirroring(device: Device, source: ScreenSource): Boolean {
        val impl = registry.best(device, Capability.Mirror) ?: return false
        begin(MirrorRun(device, impl, source, browser = false))
        return true
    }

    /** « Un autre écran ? »: the browser mode. False while no browser implementation is registered. */
    fun openBrowser(): Boolean {
        val impl = registry.browser ?: return false
        val d = Device(
            BROWSER_DEVICE_ID, Protocol.Browser.label, DeviceKind.Computer,
            listOf(Endpoint(Protocol.Browser, host.localAddress.orEmpty(), capabilities = setOf(Capability.Mirror))),
        )
        browserDevice = d
        begin(MirrorRun(d, impl, ScreenSource.WholeScreen, browser = true))
        return true
    }

    private fun begin(run: MirrorRun) {
        val old = mirror
        pending?.scope?.cancel()
        pending = run
        scope.launch {
            // One session at a time: a new one replaces the running one.
            if (old != null) end(old, null)
            if (pending !== run) return@launch
            host.prepareCapture()
            _requests.value = Request.Consent(run.source, host.settings().soundOnTv)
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
            host.stopCapture()
            run.scope.cancel()
            if (run.browser) browserDevice = null
            return
        }
        mirror = run
        run.scope.launch { runMirror(run, grant, audioGranted) }
    }

    private suspend fun runMirror(run: MirrorRun, grant: ProjectionGrant, audioGranted: Boolean) {
        val id = run.device.id
        run {
            val settings = host.settings()
            val sound = settings.soundOnTv && audioGranted
            if (settings.soundOnTv && !audioGranted) emit(Event.Notice(R.string.cast_sound_needs_permission))
            if (!run.browser) {
                _connect.value = ConnectState(id, run.impl.protocol, 0)
                emit(Event.ShowConnecting(id))
            }
            val capture = when (val r = host.startCapture(grant, run.source, sound, settings.quality)) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> return failMirror(run, r.error)
            }
            run.capture = capture
            val link = when (val r = open(run.device, run.impl, CastJob.Mirror, run.scope, showProgress = !run.browser)) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> return failMirror(run, r.error)
            }
            run.link = link
            if (run.browser) {
                _browserAddress.value = link.connection.viewerAddress
                emit(Event.ShowBrowser)
                val s = link.connection.link.first { it != LinkState.Waiting }
                if (s != LinkState.Connected) return failMirror(run, (s as? LinkState.Lost)?.error ?: CastError.LinkLost())
            }
            _connect.update { c -> c?.copy(step = maxOf(c.step, ConnectStep.Sending.ordinal)) }
            when (val r = link.connection.startMirroring(capture)) {
                is CastResult.Ok -> Unit
                is CastResult.Err -> return failMirror(run, r.error)
            }
            _connect.update { c -> c?.copy(step = 3) }
            _connect.value = null
            _session.value = ScreenSession(id, run.impl.protocol, run.source, host.now(), soundOnTv = sound)
            emit(Event.ShowSession)
            watch(run, capture)
        }
    }

    private suspend fun failMirror(run: MirrorRun, error: CastError) {
        if (mirror !== run) return
        mirror = null
        _connect.value = null
        _pin.value = null
        _browserAddress.value = null
        release(run)
        emit(Event.LeaveCastFlow)
        if (error != CastError.PairingCancelled) {
            // The stream of the screen is not a file: a TV that refuses it says so in its own words.
            emit(Event.Notice(if (error is CastError.MediaNotSupported) R.string.cast_error_stream else error.message))
        }
    }

    private suspend fun release(run: MirrorRun) {
        withContext(NonCancellable) {
            run.link?.let { l -> runCatching { l.connection.stopMirroring() }; l.close() }
            run.link = null
            host.stopCapture()
            run.scope.cancel()
            if (run.browser) browserDevice = null
        }
    }

    /** Follows a live session: stats, preview, protected content, the end of the capture, the link. */
    private fun watch(run: MirrorRun, capture: CaptureHandle) {
        run.scope.launch { capture.preview.collect { _preview.value = it } }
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
            capture.ended.first { it != null }
            end(run, R.string.cast_capture_stopped)
        }
        run.scope.launch {
            // The connection changes on reconnection: follow the current one's figures.
            val linkStats = run.links.flatMapLatest { it?.connection?.mirrorStats ?: flowOf(MirrorLinkStats()) }
            combine(capture.stats, linkStats) { c, l -> stats(c, l) }.collect { st -> _session.update { it?.copy(stats = st) } }
        }
        run.linkJob = run.scope.launch { followLink(run, capture, retryFirst = false) }
    }

    private fun stats(c: CaptureStats, l: MirrorLinkStats): SessionStats? {
        val lines = if (c.width != null && c.height != null) minOf(c.width, c.height) else null
        val s = SessionStats(lines, c.fps, c.bitrate?.let { Math.round(it / 100_000.0) / 10.0 }, l.latencyMs)
        return if (s == SessionStats()) null else s
    }

    private suspend fun followLink(run: MirrorRun, capture: CaptureHandle, retryFirst: Boolean) {
        var retry = retryFirst
        while (true) {
            if (!retry) {
                val link = run.link ?: return
                when (val st = link.connection.link.first { it is LinkState.Lost || it is LinkState.Closed }) {
                    LinkState.Closed -> { end(run, R.string.cast_ended_by_tv); return }
                    is LinkState.Lost -> {
                        _session.update { it?.copy(status = SessionStatus.Lost, retry = 0) }
                        if (!st.error.retryable) return
                    }
                    else -> return
                }
            }
            retry = false
            if (!reconnect(run, capture)) {
                _session.update { it?.copy(status = SessionStatus.Lost, retry = 0) }
                return
            }
        }
    }

    /** « Nouvelle tentative… »: up to [backoffMs].size attempts; true once mirroring again. */
    private suspend fun reconnect(run: MirrorRun, capture: CaptureHandle): Boolean {
        for ((i, wait) in backoffMs.withIndex()) {
            _session.update { it?.copy(status = SessionStatus.Lost, retry = i + 1) }
            delay(wait)
            run.link?.let { l -> runCatching { l.connection.stopMirroring() }; l.close() }
            run.link = null
            val link = (open(run.device, run.impl, CastJob.Mirror, run.scope, showProgress = false) as? CastResult.Ok)?.value ?: continue
            if (link.connection.startMirroring(capture) is CastResult.Ok) {
                run.link = link
                if (run.paused) link.connection.setMirrorPaused(true)
                capture.requestKeyFrame()
                _session.update {
                    it?.copy(
                        status = when {
                            run.paused -> SessionStatus.Paused
                            capture.protectedContent.value -> SessionStatus.Protected
                            else -> SessionStatus.Live
                        },
                        retry = 0,
                    )
                }
                return true
            }
            link.close()
        }
        return false
    }

    private suspend fun end(run: MirrorRun, @StringRes notice: Int?) {
        if (mirror !== run) return
        mirror = null
        release(run)
        _session.value = null
        _preview.value = null
        _connect.value = null
        _browserAddress.value = null
        emit(Event.SessionEnded)
        notice?.let { emit(Event.Notice(it)) }
    }

    /** « Annuler » on « Connexion en cours », or the code screen closed. */
    fun cancelConnect() {
        pinAnswer?.complete(null)
        if (_requests.value is Request.Consent) _requests.value = null
        val run = mirror ?: pending
        _connect.value = null
        _pin.value = null
        if (run == null || _session.value != null) return
        pending = null
        mirror = null
        run.scope.cancel()
        scope.launch { release(run) }
        if (run.browser) _browserAddress.value = null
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

    fun togglePause() {
        val run = mirror ?: return
        val s = _session.value ?: return
        val now = host.now()
        val pause = s.pausedSince == null
        if (s.status == SessionStatus.Lost) return
        run.paused = pause
        run.capture?.setPaused(pause)
        _session.value = if (pause) s.copy(status = SessionStatus.Paused, pausedSince = now)
        else s.copy(
            status = if (run.capture?.protectedContent?.value == true) SessionStatus.Protected else SessionStatus.Live,
            pausedTotalMs = s.pausedTotalMs + now - s.pausedSince,
            pausedSince = null,
        )
        run.link?.connection?.let { c -> run.scope.launch { c.setMirrorPaused(pause) } }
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
     * « Réessayer » after a loss: tries again at once with the same capture; when the capture is gone, starts over
     * (a new consent).
     */
    fun reconnect() {
        val run = mirror
        val capture = run?.capture
        if (run == null || capture == null || capture.ended.value != null) {
            val s = _session.value ?: return
            val device = run?.device ?: return
            // begin() ends the old session before asking for a new consent.
            if (s.deviceId == BROWSER_DEVICE_ID) openBrowser() else startMirroring(device, s.source)
            return
        }
        run.linkJob?.cancel()
        run.linkJob = run.scope.launch { followLink(run, capture, retryFirst = true) }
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
        _session.update { it?.copy(soundOnTv = on) }
    }

    fun onAudioPermission(granted: Boolean) {
        if (_requests.value == Request.AudioPermission) _requests.value = null
        if (granted) setSoundOnTv(true) else emit(Event.Notice(R.string.cast_sound_needs_permission))
    }

    // Media.

    private inner class MediaRun(val device: Device, val impl: CastProtocol) {
        val scope = CoroutineScope(this@CastController.scope.coroutineContext + SupervisorJob(this@CastController.scope.coroutineContext[Job]))
        var link: Link? = null
        var lease: HttpLease? = null
        var statusJob: Job? = null
        var item: MediaItem? = null
        var lastRemote: RemoteMedia? = null
    }

    private var media: MediaRun? = null
    private var mediaJob: Job? = null

    /**
     * Plays [item] on [device] through the best implemented media protocol and opens the player. False when none can:
     * the caller says it is not available yet.
     */
    fun play(item: MediaItem, device: Device): Boolean {
        val impl = registry.best(device, item.type.need) ?: return false
        mediaJob?.cancel()
        val volume = _player.value?.takeIf { it.deviceId == device.id }?.volume ?: DEFAULT_VOLUME
        _player.value = PlayerState(device.id, impl.protocol, item, 0, playing = false, volume, host.now(), buffering = true)
        emit(Event.ShowPlayer)
        mediaJob = scope.launch { runMedia(device, impl, item) }
        return true
    }

    private suspend fun runMedia(device: Device, impl: CastProtocol, item: MediaItem) {
        val current = media
        val run = if (current != null && current.device.id == device.id && current.impl === impl &&
            current.link?.connection?.link?.value == LinkState.Connected
        ) current else {
            current?.let { closeMedia(it, stop = false) }
            MediaRun(device, impl).also { media = it }
        }
        run.item = item
        if (run.link == null) {
            run.link = when (val r = open(device, impl, CastJob.Media, run.scope, showProgress = false)) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> return failMedia(run, r.error)
            }
        }
        val lease = run.lease ?: when (val r = host.lease()) {
            is CastResult.Ok -> r.value.also { run.lease = it }
            is CastResult.Err -> return failMedia(run, r.error)
        }
        val remote = when (val r = host.serveMedia(lease, item)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return failMedia(run, r.error)
        }
        run.lastRemote = remote
        val conn = run.link!!.connection
        when (val r = conn.load(remote)) {
            is CastResult.Ok -> Unit
            is CastResult.Err -> return failMedia(run, r.error)
        }
        host.setMediaActive(true)
        if (run.statusJob?.isActive != true) run.statusJob = run.scope.launch { followMedia(run) }
    }

    private suspend fun followMedia(run: MediaRun) {
        while (true) {
            val link = run.link ?: return
            when (val outcome = followStatus(run, link.connection)) {
                LinkState.Closed -> return endMedia(run, R.string.cast_ended_by_tv)
                is LinkState.Lost -> if (!outcome.error.retryable || !retryMedia(run)) return failMedia(run, outcome.error)
                else -> return
            }
        }
    }

    /** The renderer dropped: up to [mediaRetries] attempts to connect again and resume where it was. */
    private suspend fun retryMedia(run: MediaRun): Boolean {
        run.link?.close()
        run.link = null
        repeat(mediaRetries) { i ->
            _player.update { it?.copy(buffering = true) }
            delay(backoffMs.getOrElse(i) { backoffMs.last() })
            val again = (open(run.device, run.impl, CastJob.Media, run.scope, showProgress = false) as? CastResult.Ok)?.value
                ?: return@repeat
            val p = _player.value
            val resume = run.lastRemote?.copy(startMs = p?.position(host.now()) ?: 0, autoplay = p?.playing ?: true)
            if (resume != null && again.connection.load(resume) is CastResult.Ok) {
                run.link = again
                return true
            }
            again.close()
        }
        return false
    }

    /** Mirrors [conn]'s status into the player until its link drops or closes; returns that link state. */
    private suspend fun followStatus(run: MediaRun, conn: CastConnection): LinkState {
        val statusJob = run.scope.launch {
            conn.status.collect { st ->
                val err = st.error
                if (err != null) {
                    failMedia(run, err)
                    return@collect
                }
                _player.update { p -> if (p == null || media !== run) p else p.merge(st) }
            }
        }
        val end = conn.link.first { it is LinkState.Lost || it is LinkState.Closed }
        statusJob.cancel()
        return end
    }

    private fun PlayerState.merge(st: RemoteStatus): PlayerState {
        val now = host.now()
        return copy(
            playing = st.state == PlaybackState.Playing || st.state == PlaybackState.Buffering && playing,
            buffering = st.state == PlaybackState.Buffering,
            positionMs = when {
                st.state == PlaybackState.Ended -> durationMs.takeIf { it > 0 } ?: position(now)
                st.positionMs != null -> st.positionMs
                else -> position(now)
            },
            positionAt = if (st.positionMs != null && st.at > 0) st.at else now,
            durationMs = st.durationMs?.takeIf { it > 0 } ?: durationMs,
            volume = st.volume ?: volume,
        ).let { if (st.state == PlaybackState.Ended || st.state == PlaybackState.Paused || st.state == PlaybackState.Idle) it.copy(playing = false) else it }
    }

    private suspend fun failMedia(run: MediaRun, error: CastError) {
        if (media !== run) return
        endMedia(run, error.message)
    }

    private suspend fun endMedia(run: MediaRun, @StringRes notice: Int?) {
        if (media !== run) return
        closeMedia(run, stop = false)
        _player.value = null
        host.setMediaActive(false)
        emit(Event.PlayerEnded)
        notice?.let { emit(Event.Notice(it)) }
    }

    private suspend fun closeMedia(run: MediaRun, stop: Boolean) {
        if (media === run) media = null
        withContext(NonCancellable) {
            run.link?.let { l -> if (stop) runCatching { l.connection.stop() }; l.close() }
            run.link = null
            run.lease?.let { runCatching { it.close() } }
            run.lease = null
            run.scope.cancel()
        }
    }

    private fun conn(): CastConnection? = media?.link?.connection

    private fun command(block: suspend (CastConnection) -> CastResult<Unit>) {
        val c = conn() ?: return
        scope.launch {
            val r = block(c)
            if (r is CastResult.Err && r.error !is CastError.NotSupported) emit(Event.Notice(r.error.message))
        }
    }

    fun togglePlay() {
        val p = _player.value ?: return
        val now = host.now()
        _player.value = p.copy(positionMs = p.position(now), positionAt = now, playing = !p.playing)
        command { if (p.playing) it.pause() else it.play() }
    }

    fun seekTo(ms: Long) {
        val p = _player.value ?: return
        if (conn()?.capabilities?.seek == false) return
        val to = if (p.durationMs > 0) ms.coerceIn(0, p.durationMs) else ms.coerceAtLeast(0)
        _player.value = p.copy(positionMs = to, positionAt = host.now())
        command { it.seek(to) }
    }

    fun seekBy(deltaMs: Long) {
        val p = _player.value ?: return
        seekTo(p.position(host.now()) + deltaMs)
    }

    /** The TV's volume, when the protocol exposes it (else the slider stays where the TV reported). */
    fun setVolume(v: Float) {
        if (conn()?.capabilities?.volume != true) return
        val level = v.coerceIn(0f, 1f)
        _player.update { it?.copy(volume = level) }
        command { it.setVolume(level) }
    }

    fun stopPlayback() {
        mediaJob?.cancel()
        val run = media
        _player.value = null
        host.setMediaActive(false)
        if (run != null) scope.launch { closeMedia(run, stop = true) }
    }

    // Test seam: the screenshot tests put the core in the mockups' states. No screen calls them.

    internal fun seedConnection(state: ConnectState?) { _connect.value = state }

    internal fun seedSession(session: ScreenSession?, preview: Bitmap?) {
        _session.value = session
        _preview.value = preview
    }

    internal fun seedPlayer(state: PlayerState?) { _player.value = state }

    internal fun seedBrowserAddress(address: String?) { _browserAddress.value = address }

    companion object {
        const val BROWSER_DEVICE_ID = "browser"
        const val DEFAULT_VOLUME = 0.5f
    }
}

/** The capability a media type needs. */
val MediaType.need: Capability
    get() = when (this) {
        MediaType.Photo -> Capability.Photo
        MediaType.Video -> Capability.Video
        MediaType.Audio -> Capability.Audio
    }

/** What the snackbar says for an error. */
@get:StringRes
val CastError.message: Int
    get() = when (this) {
        is CastError.Unreachable, is CastError.Timeout -> R.string.cast_error_unreachable
        is CastError.Refused -> R.string.cast_error_refused
        CastError.PairingCancelled, is CastError.PairingFailed -> R.string.cast_error_pairing
        is CastError.NotSupported -> R.string.cast_error_not_supported
        is CastError.MediaNotSupported -> R.string.cast_error_media
        is CastError.LinkLost -> R.string.cast_error_lost
        CastError.LocalNetworkDenied -> R.string.cast_error_local_network
        CastError.NoWifi -> R.string.cast_error_no_wifi
        is CastError.CaptureFailed -> R.string.cast_error_capture
        is CastError.Failed -> R.string.cast_error_failed
    }
