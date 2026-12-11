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
import com.allcast.cast.CastController
import com.allcast.ui.components.DockTab
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    /** Réglages › Journal technique: the casting core's last steps, in memory only. */
    data object Journal : Page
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

/** Moved to the model (com.allcast.model.ConnectState); kept here for the callers that import it from here. */
typealias ConnectState = com.allcast.model.ConnectState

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
        when (_nav.value.page) {
            // Closing the code screen cancels the pairing (the core then leaves « Connexion en cours » too).
            is Page.Pin -> if (g.cast.pin.value != null) { g.cast.cancelConnect(); return true }
            // Leaving the browser page before a browser connected stops the waiting.
            Page.Browser -> if (g.cast.session.value == null && g.cast.browserDevice != null) g.cast.cancelConnect()
            else -> Unit
        }
        return pop()
    }

    /** One page back, nothing else. */
    private fun pop(): Boolean {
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

    fun device(id: String?): Device? =
        _devices.value.firstOrNull { it.id == id } ?: g.cast.browserDevice?.takeIf { it.id == id }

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

    // Casting: the core (AllcastApplication.cast, docs/cast-core.md) connects through the protocols implemented so far
    // (cast/Protocols.kt). Until one can do a job, the actions that would cast say so (they return false) rather than
    // pretend.

    private val cast: CastController get() = g.cast

    /** One-off messages of the casting core (string resources), for the snackbar. */
    private val _notices = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val notices: SharedFlow<Int> = _notices.asSharedFlow()

    init {
        viewModelScope.launch { g.cast.events.collect { onCastEvent(it) } }
    }

    private fun onCastEvent(e: CastController.Event) {
        val page = _nav.value.page
        when (e) {
            is CastController.Event.ShowConnecting -> navigate { it.copy(selected = e.deviceId, page = Page.Connecting(e.deviceId)) }
            is CastController.Event.ShowPin -> if (page != Page.Pin(e.deviceId)) navigate { it.copy(page = Page.Pin(e.deviceId)) }
            CastController.Event.PinDone -> if (page is Page.Pin) pop()
            CastController.Event.ShowSession -> { leaveCastFlow(); open(Page.Session) }
            CastController.Event.ShowPlayer -> if (page != Page.Player) open(Page.Player)
            CastController.Event.ShowBrowser -> if (page != Page.Browser) open(Page.Browser)
            CastController.Event.LeaveCastFlow -> leaveCastFlow()
            // The session and player pages leave by themselves once their state is gone.
            CastController.Event.SessionEnded, CastController.Event.PlayerEnded -> Unit
            is CastController.Event.Notice -> _notices.tryEmit(e.message)
        }
    }

    /** Leaves « Connexion en cours » and the code screen, back to where the cast was started. */
    private fun leaveCastFlow() {
        while (_nav.value.page.let { it is Page.Connecting || it is Page.Pin }) pop()
    }

    /** From the notification: the session or the player when it runs, else the home screen. */
    fun openCastPage(page: Page) {
        val running = when (page) {
            Page.Session -> session.value != null
            Page.Player -> player.value != null
            else -> false
        }
        if (running) open(page) else home()
    }

    // Screen mirroring.

    private val _source = MutableStateFlow(ScreenSource.WholeScreen)
    val source: StateFlow<ScreenSource> = _source.asStateFlow()
    fun setSource(s: ScreenSource) { _source.value = s }

    val connect: StateFlow<ConnectState?> = g.cast.connect

    val session: StateFlow<ScreenSession?> = g.cast.session

    /** The latest picture sent to the TV, shown small on the session page; null until the capture has one. */
    val sessionPreview: StateFlow<Bitmap?> = g.cast.preview

    /**
     * « Dupliquer l’écran »: the system's capture consent, then « Connexion en cours » (and the code screen if the TV
     * asks for one). False when Allcast cannot mirror to [id] yet (no implemented protocol of the device mirrors): the
     * caller says so. Not for a device that never mirrors ([Device.mirrorProtocol] null): its page offers the
     * system's panel or no button.
     */
    fun startMirroring(id: String): Boolean {
        val d = device(id) ?: return false
        return cast.startMirroring(d, _source.value)
    }

    /**
     * The code typed on the code screen, for the protocol waiting for it. False while no protocol asks for one: the
     * code screen says so.
     */
    @Suppress("UNUSED_PARAMETER")
    fun submitPin(id: String, code: String): Boolean = cast.submitPin(code)

    /** « Annuler »: the connection stops; the core sends the pages back. */
    fun cancelConnect() {
        if (cast.connect.value == null && cast.pin.value == null) { leaveCastFlow(); return }
        cast.cancelConnect()
    }

    fun togglePause() = cast.togglePause()

    fun stopSession() {
        cast.stopSession()
        home()
    }

    fun reconnect() = cast.reconnect()

    fun setQuality(q: Quality) {
        updateSettings { setQuality(q) }
        cast.setQuality(q)
    }

    fun setSoundOnTv(on: Boolean) {
        updateSettings { setSoundOnTv(on) }
        cast.setSoundOnTv(on)
    }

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

    val player: StateFlow<PlayerState?> = g.cast.player

    /**
     * Casts [item] to the device and opens the player. False when no implemented protocol of the device can play it
     * yet: the caller says so.
     */
    fun play(item: MediaItem, deviceId: String): Boolean {
        val d = device(deviceId) ?: return false
        return cast.play(item, d)
    }

    // The player's commands go to the TV (which then reports the new state).

    fun togglePlay() = cast.togglePlay()

    fun seekBy(deltaMs: Long) = cast.seekBy(deltaMs)

    fun seekTo(ms: Long) = cast.seekTo(ms)

    /** The items « précédent » and « suivant » move through: the same kind, in the same gallery section. */
    fun siblings(item: MediaItem): List<MediaItem> =
        _media.value.filter { it.type == item.type && it.section == item.section }.ifEmpty { listOf(item) }

    fun skip(direction: Int) {
        val s = player.value ?: return
        val list = siblings(s.item)
        val i = list.indexOfFirst { it.id == s.item.id }
        val next = list.getOrNull(i + direction) ?: return
        play(next, s.deviceId)
    }

    fun setVolume(v: Float) = cast.setVolume(v)

    fun stopPlayback() = cast.stopPlayback()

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

    /** Where the browser mode's page is served (« ip:port »), once the browser protocol serves it; null until then. */
    val browserAddress: StateFlow<String?> = g.cast.browserAddress

    /** « Un autre écran ? »: false when no browser implementation is registered (the caller says so). */
    fun openBrowser(): Boolean = cast.openBrowser()

    /** Réglages › Journal technique: the last steps of the casting core, newest first (in memory only). */
    val journal: StateFlow<List<com.allcast.cast.CastJournal.Entry>> get() = g.cast.journal.entries

    /** The journal as text, for the clipboard, under a line naming the app's version and the phone. */
    fun journalText(): String = g.cast.journal.text(
        "Allcast ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}) · " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
    )

    /** Leaving the browser page while no browser has connected: the waiting stops. */
    fun leaveBrowser() {
        back()
    }

    // No Wi-Fi Direct scan while something is cast: it would take the radio off the Wi-Fi channel. (After the flows it
    // reads, which are declared above.)
    init {
        viewModelScope.launch {
            combine(connect, session, player) { c, s, p -> c != null || s != null || p != null }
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
    internal fun seedConnection(state: ConnectState?) = cast.seedConnection(state)

    @VisibleForTesting
    internal fun seedSession(session: ScreenSession?, preview: Bitmap? = null) = cast.seedSession(session, preview)

    @VisibleForTesting
    internal fun seedPlayer(state: PlayerState?) = cast.seedPlayer(state)

    @VisibleForTesting
    internal fun seedBrowserAddress(address: String?) = cast.seedBrowserAddress(address)

    @VisibleForTesting
    internal fun seedJournal(entries: List<com.allcast.cast.CastJournal.Entry>) = cast.seedJournal(entries)
}
