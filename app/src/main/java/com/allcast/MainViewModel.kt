package com.allcast

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.demo.DemoData
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.PlayerState
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStatus
import com.allcast.ui.components.DockTab
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The screens of the app (design/spec/00-index.md §1). */
sealed interface Page {
    /** Accueil, with or without a selected device (NavState.selected). */
    data object Home : Page
    data object Search : Page
    /** A device's page: the Écran or Médias tab (the Miracast page for a Miracast-only device). */
    data class Device(val id: String, val tab: DockTab = DockTab.Screen) : Page
    /** Connexion en cours (after « Dupliquer l’écran »). */
    data class Connecting(val id: String) : Page
    /** Code AirPlay. */
    data class Pin(val id: String) : Page
    /** Session active (its « Infos techniques » open or not; lost and protected states included). */
    data object Session : Page
    /** Lecteur à distance. */
    data object Player : Page
    /** Mode navigateur. */
    data object Browser : Page
    /** Ajout par adresse IP. */
    data object AddIp : Page
    data object Settings : Page
}

data class NavState(
    /** Device picked on the home screen (its card lifted, the dock shown). */
    val selected: String? = null,
    val page: Page = Page.Home,
)

/** Where device discovery is. */
data class DiscoveryState(
    val wifiOn: Boolean = true,
    val ssid: String? = DemoData.SSID,
    /** Still looking. */
    val live: Boolean = true,
)

/** Progress of a connection (Connexion en cours). */
data class ConnectState(
    val deviceId: String,
    val protocol: Protocol,
    /** 0 TV trouvée, 1 connexion sécurisée, 2 envoi de l’image, 3 done. */
    val step: Int,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app as AllcastApplication

    val settings: StateFlow<AppSettings?> = g.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun updateSettings(block: suspend com.allcast.data.SettingsRepository.() -> Unit) {
        viewModelScope.launch { g.settings.block() }
    }

    /** New versions from the GitHub releases (checked at launch, at most every 6 hours). */
    val updater get() = g.updater

    init {
        viewModelScope.launch {
            runCatching { g.updater.check(autoInstall = false) }
            g.updater.forgetFailedCheck()
        }
    }

    private val order: List<Protocol> get() = settings.value?.protocolOrder ?: Protocol.DefaultOrder

    // Navigation.

    private val _nav = MutableStateFlow(NavState())
    val nav: StateFlow<NavState> = _nav.asStateFlow()

    /** Pages opened one from another, so "back" returns to the previous one. */
    private val trail = ArrayDeque<Page>()

    fun navigate(block: (NavState) -> NavState) {
        val old = _nav.value
        val new = block(old)
        if (new.page == Page.Home) trail.clear()
        else if (new.page != old.page) {
            val i = trail.indexOf(new.page)
            if (i >= 0) while (trail.size > i) trail.removeLast() else trail.addLast(old.page)
        }
        _nav.value = new
    }

    /** Goes back one page; returns false at the home screen. */
    fun back(): Boolean {
        val s = _nav.value
        if (s.page == Page.Home) {
            if (s.selected != null) { _nav.value = s.copy(selected = null); return true }
            return false
        }
        val prev = trail.removeLastOrNull() ?: Page.Home
        _nav.value = s.copy(page = prev)
        return true
    }

    /** The page "back" returns to. */
    fun previousPage(): Page = trail.lastOrNull() ?: Page.Home

    fun open(page: Page) = navigate { it.copy(page = page) }

    fun select(id: String?) = navigate { it.copy(selected = id) }

    fun openDevice(id: String, tab: DockTab = DockTab.Screen) = navigate { NavState(selected = id, page = Page.Device(id, tab)) }

    fun home() = navigate { NavState(selected = null, page = Page.Home) }

    // Devices (demo content until discovery lands).

    private val _devices = MutableStateFlow(DemoData.devices(System.currentTimeMillis()))
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()

    private val _discovery = MutableStateFlow(DiscoveryState())
    val discovery: StateFlow<DiscoveryState> = _discovery.asStateFlow()

    fun device(id: String?): Device? = _devices.value.firstOrNull { it.id == id }

    fun primaryProtocol(d: Device): Protocol = d.primary(order)

    /** The protocol used to mirror the screen on [d]. */
    fun mirrorProtocol(d: Device): Protocol? = d.best(order, Capability.Mirror)

    fun refreshDiscovery() {
        _discovery.update { it.copy(live = true) }
    }

    fun renameDevice(id: String, name: String) = _devices.update { list -> list.map { if (it.id == id) it.copy(name = name) else it } }

    fun toggleFavorite(id: String) = _devices.update { list -> list.map { if (it.id == id) it.copy(favorite = !it.favorite) else it } }

    /** Demo of the empty and error states of the home screen (debug builds). */
    fun demoDiscovery(state: DiscoveryState, empty: Boolean) {
        _discovery.value = state
        _devices.value = if (empty) emptyList() else DemoData.devices(System.currentTimeMillis())
    }

    // Screen mirroring.

    private val _source = MutableStateFlow(ScreenSource.WholeScreen)
    val source: StateFlow<ScreenSource> = _source.asStateFlow()
    fun setSource(s: ScreenSource) { _source.value = s }

    private val _connect = MutableStateFlow<ConnectState?>(null)
    val connect: StateFlow<ConnectState?> = _connect.asStateFlow()

    private val _session = MutableStateFlow<ScreenSession?>(null)
    val session: StateFlow<ScreenSession?> = _session.asStateFlow()

    private var connectJob: Job? = null

    /** « Dupliquer l’écran »: the code screen first when the device asks for one, then the connection. */
    fun startMirroring(id: String) {
        val d = device(id) ?: return
        val p = mirrorProtocol(d) ?: return
        if (d.endpoint(p)?.needsPin == true && !paired.contains(id)) {
            navigate { it.copy(selected = id, page = Page.Pin(id)) }
            return
        }
        connect(id, p)
    }

    private val paired = mutableSetOf<String>()

    /**
     * The devices, media, connections, sessions and playback are still the mockup's demo: discovery and the protocols
     * land in the next steps. While true, the screens that would look like they work say so (ui/components/Demo.kt).
     * The screenshot tests turn it off, as the mockups have no such notice.
     */
    var demoContent: Boolean = true

    /**
     * Code typed on the AirPlay screen. Demo: the code is not checked yet, so the device is not remembered as paired
     * (AirPlay pairing comes with the protocol).
     */
    fun submitPin(id: String, code: String): Boolean {
        if (code.length != 4) return false
        device(id)?.let { d -> mirrorProtocol(d)?.let { connect(id, it) } }
        return true
    }

    private fun connect(id: String, p: Protocol) {
        connectJob?.cancel()
        _connect.value = ConnectState(id, p, 1)
        navigate { it.copy(selected = id, page = Page.Connecting(id)) }
        connectJob = viewModelScope.launch {
            delay(1400)
            _connect.update { it?.copy(step = 2) }
            delay(1100)
            _connect.update { it?.copy(step = 3) }
            _session.value = ScreenSession(id, p, _source.value, SystemClock.elapsedRealtime())
            _connect.value = null
            navigate { it.copy(page = Page.Session) }
        }
    }

    fun cancelConnect() {
        connectJob?.cancel()
        _connect.value = null
        back()
    }

    fun togglePause() = _session.update { s ->
        if (s == null) null
        else if (s.pausedSince != null) s.copy(status = SessionStatus.Live, pausedTotalMs = s.pausedTotalMs + SystemClock.elapsedRealtime() - s.pausedSince, pausedSince = null)
        else s.copy(status = SessionStatus.Paused, pausedSince = SystemClock.elapsedRealtime())
    }

    fun stopSession() {
        _session.value = null
        home()
    }

    fun reconnect() {
        val s = _session.value ?: return
        _session.value = null
        connect(s.deviceId, s.protocol)
    }

    /** Demo of the lost and protected states (debug builds). */
    fun demoSessionStatus(status: SessionStatus) = _session.update { it?.copy(status = status, retry = if (status == SessionStatus.Lost) 2 else 0) }

    fun setQuality(q: Quality) = updateSettings { setQuality(q) }

    fun setSoundOnTv(on: Boolean) = updateSettings { setSoundOnTv(on) }

    // Media.

    val media: List<MediaItem> get() = DemoData.media

    private val _player = MutableStateFlow<PlayerState?>(null)
    val player: StateFlow<PlayerState?> = _player.asStateFlow()

    fun play(item: MediaItem, deviceId: String) {
        val d = device(deviceId) ?: return
        val need = when (item.type) {
            MediaType.Photo -> Capability.Photo
            MediaType.Video -> Capability.Video
            MediaType.Audio -> Capability.Audio
        }
        val p = d.best(order, need) ?: return
        _player.value = PlayerState(deviceId, p, item, 0, item.type != MediaType.Photo, _player.value?.volume ?: 0.6f, SystemClock.elapsedRealtime())
        if (item.type != MediaType.Photo) open(Page.Player)
    }

    fun togglePlay() = _player.update { s ->
        if (s == null) null
        else {
            val now = SystemClock.elapsedRealtime()
            s.copy(positionMs = s.position(now), positionAt = now, playing = !s.playing)
        }
    }

    fun seekBy(deltaMs: Long) = _player.update { s ->
        if (s == null) null
        else {
            val now = SystemClock.elapsedRealtime()
            s.copy(positionMs = (s.position(now) + deltaMs).coerceIn(0, s.item.durationMs), positionAt = now)
        }
    }

    fun seekTo(ms: Long) = _player.update { s -> s?.copy(positionMs = ms.coerceIn(0, s.item.durationMs), positionAt = SystemClock.elapsedRealtime()) }

    fun skip(direction: Int) {
        val s = _player.value ?: return
        val list = media.filter { it.type == s.item.type }
        val i = list.indexOfFirst { it.id == s.item.id }
        val next = list.getOrNull(i + direction) ?: return
        _player.value = s.copy(item = next, positionMs = 0, positionAt = SystemClock.elapsedRealtime())
    }

    fun setVolume(v: Float) = _player.update { it?.copy(volume = v.coerceIn(0f, 1f)) }

    fun stopPlayback() {
        _player.value = null
    }

    // Onboarding unit.

    /**
     * Page the onboarding opens on the first time it shows (0 bienvenue, 1 autorisations, 2 c’est prêt); the
     * screenshot tests open each page this way.
     */
    var onboardingStartPage: Int = 0

    // Settings unit (Réglages).

    /**
     * Shows the « Démo » section at the bottom of Réglages (empty and error states of the home screen). Debug builds
     * only; the screenshot tests turn it off, as the mockup has no such section.
     */
    var settingsDemoTools: Boolean = BuildConfig.DEBUG

    // Home unit (Recherche).

    /** The text typed in Recherche, kept while the app runs (and set by the screenshot tests). */
    val searchQuery = MutableStateFlow("")

    /** What Recherche looks through: the gallery, plus the mockup's album, video and playlist (demo). */
    val searchableMedia: List<MediaItem> get() = media + DemoData.searchMedia

    // Session unit: the « Infos techniques » state and a demo entry point.

    /** « Infos techniques » open on the session page (kept from one session to the next). */
    val sessionInfoExpanded = MutableStateFlow(false)

    /**
     * Demo (screenshots, debug builds): opens the session page on [id] as if mirroring had been running for
     * [elapsedMs], directly in [status], without the connection steps.
     */
    fun demoStartSession(id: String, elapsedMs: Long = 0, status: SessionStatus = SessionStatus.Live) {
        val d = device(id) ?: return
        val p = mirrorProtocol(d) ?: return
        connectJob?.cancel()
        _connect.value = null
        val now = SystemClock.elapsedRealtime()
        _session.value = ScreenSession(
            id, p, _source.value, now - elapsedMs,
            status = status,
            pausedSince = if (status == SessionStatus.Paused) now else null,
            retry = if (status == SessionStatus.Lost) 2 else 0,
        )
        navigate { it.copy(selected = id, page = Page.Session) }
    }

    // Other ways to cast (unit "other": Navigateur, Ajout-IP).

    /** What answered at an address typed on Ajout-IP: its name, kind and protocols (any order). */
    data class ProbeResult(val host: String, val name: String, val kind: com.allcast.model.DeviceKind, val protocols: List<Protocol>)

    /** Values the Ajout-IP form starts with (screenshot tests: the mockup's typed address, name and room). */
    data class AddIpDraft(val ip: String = "", val name: String = "", val room: String? = null)

    /**
     * Result of probing the address typed on Ajout-IP. Probing comes with discovery (step 2): until then only
     * [demoAddIp] sets it.
     */
    private val _probe = MutableStateFlow<ProbeResult?>(null)
    val probe: StateFlow<ProbeResult?> = _probe.asStateFlow()

    /** Addresses added by hand, most recent first (the history chips of Ajout-IP). */
    private val _addressHistory = MutableStateFlow<List<String>>(emptyList())
    val addressHistory: StateFlow<List<String>> = _addressHistory.asStateFlow()

    /** Initial values of the Ajout-IP form, null for an empty form. */
    var addIpDraft: AddIpDraft? = null
        private set

    /**
     * Address shown by the browser mode instead of the phone's Wi-Fi one, null to use the phone's. Screenshot tests
     * only (Robolectric has no Wi-Fi).
     */
    var demoBrowserAddress: String? = null

    /**
     * Adds a device typed by IP address. Its protocols are unknown until probing exists (step 2), so it has no endpoint
     * yet (it shows with the browser colours, Device.primary) and its address is kept in its id, « ip:<host> ».
     */
    fun addManualDevice(name: String, room: String?, host: String) {
        val id = "ip:$host"
        val kind = _probe.value?.takeIf { it.host == host }?.kind ?: com.allcast.model.DeviceKind.Unknown
        val device = Device(id, name, room, kind, endpoints = emptyList(), lastUsedAt = null, manual = true)
        _devices.update { list -> list.filterNot { it.id == id } + device }
        _addressHistory.update { (listOf(host) + it).distinct().take(5) }
        addIpDraft = null
    }

    /** The Ajout-IP form as the mockup draws it (screenshot tests and debug demos). */
    fun demoAddIp(draft: AddIpDraft?, probe: ProbeResult?, history: List<String>) {
        addIpDraft = draft
        _probe.value = probe
        _addressHistory.value = history
    }
}
