package com.allcast

import android.app.Application
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.data.MediaAccess
import com.allcast.data.MediaSource
import com.allcast.data.Thumbnails
import com.allcast.discovery.DeviceRanker
import com.allcast.discovery.DiscoverySnapshot
import com.allcast.discovery.WifiDirectAccess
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    /** Connexion en cours (after « Dupliquer l’écran », once a protocol can mirror). */
    data class Connecting(val id: String) : Page
    /** Code AirPlay. */
    data class Pin(val id: String) : Page
    /** Session active (its « Infos techniques » open or not; lost and protected states included). */
    data object Session : Page
    /** Lecteur à distance. */
    data object Player : Page
    /** Mode navigateur. */
    data object Browser : Page
    data object Settings : Page
}

data class NavState(
    /** Device picked on the home screen (its card lifted, the dock shown). */
    val selected: String? = null,
    val page: Page = Page.Home,
)

/**
 * Where device discovery is (discovery/DeviceDiscovery.kt), as the screens show it. Discovery fills
 * [MainViewModel.devices] from every way the phone can see a screen: the local network (mDNS, SSDP, Samsung's REST
 * answer) and Wi-Fi Direct (Miracast screens).
 */
data class DiscoveryState(
    val wifiOn: Boolean = true,
    /** Name of the Wi-Fi network searched, when Android lets Allcast read it. */
    val ssid: String? = null,
    /** Still looking. */
    val live: Boolean = true,
    /** Android 17's local network access is granted (always true before 17): without it, nothing on the LAN is found. */
    val localNetwork: Boolean = true,
    /** Whether Miracast screens are looked for over Wi-Fi Direct, and if not, why. */
    val wifiDirect: WifiDirectAccess = WifiDirectAccess.Available,
)

private fun DiscoverySnapshot.toState() = DiscoveryState(
    wifiOn = wifiOn, ssid = ssid, live = live, localNetwork = localNetwork, wifiDirect = wifiDirect,
)

/** Progress of a connection (Connexion en cours), as the protocol reports it. */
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

    // Devices: what discovery finds now (the Application's Discovery), ranked for mirroring. Nothing is remembered:
    // the list is the network's, from the moment the app came to the foreground.

    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()

    private val _discovery = MutableStateFlow(DiscoveryState())
    val discovery: StateFlow<DiscoveryState> = _discovery.asStateFlow()

    /** Set by the test seam: the seeded devices and state stay, whatever discovery reports. */
    private var seeded = false

    init {
        viewModelScope.launch {
            g.discovery.snapshot.collect { if (!seeded) apply(it) }
        }
    }

    private fun apply(s: DiscoverySnapshot) {
        _devices.value = rank(s.devices)
        _discovery.value = s.toState()
    }

    private fun rank(devices: List<Device>) =
        DeviceRanker.rank(devices, DeviceRanker.Action.Mirror, getApplication<Application>().resources.configuration.locales[0])

    fun device(id: String?): Device? = _devices.value.firstOrNull { it.id == id }

    /**
     * The device of the home screen's « Recommandé » card: the top-ranked one (idle first, then unknown, busy and in
     * standby; then the one that mirrors best; then by name), even when none can mirror; null only for an empty list.
     * Nothing is remembered: no last used device, no favourite.
     */
    fun recommended(devices: List<Device>): Device? =
        DeviceRanker.recommended(devices, DeviceRanker.Action.Mirror, getApplication<Application>().resources.configuration.locales[0])

    /** « Relancer la recherche », or a permission was just answered: discovery checks again and searches anew. */
    fun refreshDiscovery() {
        g.discovery.refresh()
        if (seeded) _discovery.update { it.copy(live = true) }
    }

    // Casting. The protocols land in later steps of the plan; until one can do a job, the actions that would cast say
    // so (they return false) rather than pretend.

    /** The protocols Allcast can mirror the screen with. None yet: Google Cast, AirPlay and DLNA come in later steps. */
    private val mirroringProtocols: Set<Protocol> = emptySet()

    /** The protocols Allcast can play a photo, video or song with. None yet. */
    private val mediaProtocols: Set<Protocol> = emptySet()

    // Screen mirroring.

    private val _source = MutableStateFlow(ScreenSource.WholeScreen)
    val source: StateFlow<ScreenSource> = _source.asStateFlow()
    fun setSource(s: ScreenSource) { _source.value = s }

    private val _connect = MutableStateFlow<ConnectState?>(null)
    val connect: StateFlow<ConnectState?> = _connect.asStateFlow()

    private val _session = MutableStateFlow<ScreenSession?>(null)
    val session: StateFlow<ScreenSession?> = _session.asStateFlow()

    /** The latest picture sent to the TV, shown small on the session page; null until the protocol sends one. */
    private val _sessionPreview = MutableStateFlow<Bitmap?>(null)
    val sessionPreview: StateFlow<Bitmap?> = _sessionPreview.asStateFlow()

    /**
     * « Dupliquer l’écran »: the code screen first when the device asks for one, then the connection. False when
     * Allcast cannot mirror to [id] yet (its mirroring protocol is not implemented): the caller says so. Not for a
     * device that never mirrors ([Device.mirrorProtocol] null): its page offers the system's panel or no button.
     */
    fun startMirroring(id: String): Boolean {
        val d = device(id) ?: return false
        val p = d.mirrorProtocol?.takeIf { it in mirroringProtocols } ?: return false
        if (d.endpoint(p)?.needsPin == true) {
            navigate { it.copy(selected = id, page = Page.Pin(id)) }
            return true
        }
        connect(id, p)
        return true
    }

    /**
     * The code typed on the AirPlay screen, for the protocol to check (pairing comes with AirPlay). False while no
     * protocol can check it: the code screen says so.
     */
    fun submitPin(id: String, code: String): Boolean {
        val p = device(id)?.mirrorProtocol ?: return false
        if (code.length != 4 || p !in mirroringProtocols) return false
        connect(id, p)
        return true
    }

    /** Opens Connexion en cours; the protocol moves [connect] through its steps, then opens the session. */
    private fun connect(id: String, p: Protocol) {
        _connect.value = ConnectState(id, p, 0)
        navigate { it.copy(selected = id, page = Page.Connecting(id)) }
    }

    fun cancelConnect() {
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
        _sessionPreview.value = null
        home()
    }

    fun reconnect() {
        val s = _session.value ?: return
        _session.value = null
        _sessionPreview.value = null
        connect(s.deviceId, s.protocol)
    }

    fun setQuality(q: Quality) = updateSettings { setQuality(q) }

    fun setSoundOnTv(on: Boolean) = updateSettings { setSoundOnTv(on) }

    // Media: the phone's own gallery (data/MediaRepository.kt).

    private var mediaSource: MediaSource = g.media

    /** Thumbnails of [media], read off the main thread. */
    val thumbnails: Thumbnails get() = mediaSource

    private val _media = MutableStateFlow<List<MediaItem>>(emptyList())
    val media: StateFlow<List<MediaItem>> = _media.asStateFlow()

    private val _mediaAccess = MutableStateFlow(MediaType.entries.associateWith { MediaAccess.None })

    /** What Allcast may read of each kind of media (the Médias tab asks when it first shows). */
    val mediaAccess: StateFlow<Map<MediaType, MediaAccess>> = _mediaAccess.asStateFlow()

    private var mediaJob: Job? = null

    /** Reads the access and the gallery again (the tab shows, a permission was answered, the app comes back). */
    fun refreshMedia() {
        // Only the latest read may land: an older one finishing last would overwrite a newer gallery.
        mediaJob?.cancel()
        _mediaAccess.value = MediaType.entries.associateWith { mediaSource.access(it) }
        if (_mediaAccess.value.values.all { it == MediaAccess.None }) {
            _media.value = emptyList()
            return
        }
        val locale = getApplication<Application>().resources.configuration.locales[0]
        mediaJob = viewModelScope.launch { _media.value = mediaSource.load(locale) }
    }

    private val _player = MutableStateFlow<PlayerState?>(null)
    val player: StateFlow<PlayerState?> = _player.asStateFlow()

    /** Casts [item] to the device. False when no protocol of the device can play it yet: the caller says so. */
    fun play(item: MediaItem, deviceId: String): Boolean {
        val d = device(deviceId) ?: return false
        val need = when (item.type) {
            MediaType.Photo -> Capability.Photo
            MediaType.Video -> Capability.Video
            MediaType.Audio -> Capability.Audio
        }
        val p = d.best(need)?.takeIf { it in mediaProtocols } ?: return false
        _player.value = PlayerState(deviceId, p, item, 0, item.type != MediaType.Photo, _player.value?.volume ?: 0.6f, SystemClock.elapsedRealtime())
        if (item.type != MediaType.Photo) open(Page.Player)
        return true
    }

    // The player's commands, for the protocol to send to the TV (which then reports the new state).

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
        val list = _media.value.filter { it.type == s.item.type }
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

    // Home unit (Recherche).

    /** The text typed in Recherche, kept while the app runs (and set by the screenshot tests). */
    val searchQuery = MutableStateFlow("")

    // Session unit.

    /** « Infos techniques » open on the session page (kept from one session to the next). */
    val sessionInfoExpanded = MutableStateFlow(false)

    // Other ways to cast (unit "other": Navigateur).

    /**
     * Where the browser mode's page is served (« ip:port »): set by the page server once it runs (a later step), null
     * until then.
     */
    private val _browserAddress = MutableStateFlow<String?>(null)
    val browserAddress: StateFlow<String?> = _browserAddress.asStateFlow()

    // No Wi-Fi Direct scan while something is cast: it would take the radio off the Wi-Fi channel. (After the flows it
    // reads, which are declared above.)
    init {
        viewModelScope.launch {
            combine(_connect, _session, _player) { c, s, p -> c != null || s != null || p != null }
                .distinctUntilChanged()
                .collect { g.discovery.setCasting(it) }
        }
    }

    // Test seam: the screenshot tests put the view model in the mockups' states with these. No screen calls them.

    /** Replaces what discovery reports with [devices] (ranked as discovery's would be) and [discovery], for good. */
    @VisibleForTesting
    internal fun seedDevices(devices: List<Device>, discovery: DiscoveryState = _discovery.value) {
        seeded = true
        _devices.value = rank(devices)
        _discovery.value = discovery
    }

    /** Replaces the phone's gallery with [source], then reads it. */
    @VisibleForTesting
    internal fun seedMedia(source: MediaSource) {
        mediaSource = source
        refreshMedia()
    }

    @VisibleForTesting
    internal fun seedConnection(state: ConnectState?) {
        _connect.value = state
    }

    @VisibleForTesting
    internal fun seedSession(session: ScreenSession?, preview: Bitmap? = null) {
        _session.value = session
        _sessionPreview.value = preview
    }

    @VisibleForTesting
    internal fun seedPlayer(state: PlayerState?) {
        _player.value = state
    }

    @VisibleForTesting
    internal fun seedBrowserAddress(address: String?) {
        _browserAddress.value = address
    }
}
