package com.allcast

import android.app.Application
import android.graphics.Bitmap
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.discovery.DeviceRanker
import com.allcast.discovery.DiscoverySnapshot
import com.allcast.discovery.MulticastCheck
import com.allcast.discovery.WifiDirectAccess
import com.allcast.discovery.sameDevice
import com.allcast.data.MediaSource
import com.allcast.model.Device
import com.allcast.model.DeviceState
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.MirrorChoice
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.cast.CastController
import com.allcast.model.SessionStatus
import com.allcast.ui.media.GalleryState
import com.allcast.share.RoutedThumbnails
import com.allcast.share.Share
import com.allcast.share.mediaNeighbour
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The screens of the app (design/spec/00-index.md §1). */
sealed interface Page {
    /** Accueil: the devices found; a tap on one opens its page. */
    data object Home : Page
    data object Search : Page
    /** A device's page: its Écran tab (the Miracast page for a Miracast-only device). */
    data class Device(val id: String) : Page
    /** Connexion en cours (after « Dupliquer l’écran », once a protocol can mirror). */
    data class Connecting(val id: String) : Page
    /** Code AirPlay. */
    data class Pin(val id: String) : Page
    /** Session active (its « Infos techniques » open or not; lost and protected states included). */
    data object Session : Page
    /**
     * Photos et vidéos: the phone's gallery during a cast of what is chosen in it (ScreenSource.Media), and what is on
     * the TV. That cast's first page; [Session] opens from it.
     */
    data object Gallery : Page
    /** The photo on the TV, from the gallery's bar: zoom in it, point at it, draw on it. */
    data object Photo : Page
    /** « Tester ma TV » (ui/device/TvTestScreen.kt), from the device's page. The test ends when it is left. */
    data class TvTest(val id: String) : Page
    data object Settings : Page
    /** Réglages › Journal technique: the casting core's last steps, in memory only. */
    data object Journal : Page
    /** Réglages › Applis privées: the apps hidden on the TV during a whole-screen cast. */
    data object PrivateApps : Page
    /** Aide: short topics that open in place; [topic] opens already open, scrolled to the top (from where it shows). */
    data class Help(val topic: com.allcast.model.HelpTopic? = null) : Page
}

data class NavState(
    /**
     * The device whose pages are open (its page, the connection steps, its session): the dock's and the container
     * transform's. Never set on the home screen: a tap on a card opens the device's page at once.
     */
    val selected: String? = null,
    val page: Page = Page.Home,
)

/**
 * Where device discovery is (discovery/DeviceDiscovery.kt), as the screens show it. Discovery fills
 * [MainViewModel.devices] from every way the phone can see a screen: the local network (mDNS, Samsung's REST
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
    /** Connected to a Wi-Fi network (Wi-Fi on but connected to none: « Not connected to a Wi-Fi »). */
    val wifiConnected: Boolean = true,
    /** The phone's own hotspot is on, and the TVs connected to it are searched (with the Wi-Fi's, when on one). */
    val hotspot: Boolean = false,
    /** A VPN applies to Allcast. */
    val vpn: Boolean = false,
    /** Android refused to bind discovery's sockets to the Wi-Fi (a VPN that allows no local network access). */
    val lanRefused: Boolean = false,
    /** Whether multicast reaches anyone on the Wi-Fi: the empty home screen's network check. */
    val multicast: MulticastCheck = MulticastCheck.Unknown,
) {
    /** Only the phone's own hotspot is searched: the phone is on no Wi-Fi. */
    val hotspotOnly: Boolean get() = hotspot && !(wifiOn && wifiConnected)
}

private fun DiscoverySnapshot.toState() = DiscoveryState(
    wifiOn = wifiOn, ssid = ssid, live = live, localNetwork = localNetwork, wifiDirect = wifiDirect,
    wifiConnected = wifiConnected, hotspot = hotspot, vpn = vpn, lanRefused = lanRefused, multicast = multicast,
)

/** Moved to the model (com.allcast.model.ConnectState); kept here for the callers that import it from here. */
typealias ConnectState = com.allcast.model.ConnectState

/** How long « did not answer » or a failure stays on the card when nothing else replaces it. */
private const val WIFI_LINK_POLL_MS = 2_000L

/** How long a photo chosen for a delayed stream (AirPlay's HLS) takes to show on the TV, at most: « 15 à 20 s ». */
private const val MEDIA_DELAY_MS = 20_000L

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app as AllcastApplication

    val settings: StateFlow<AppSettings?> = g.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun updateSettings(block: suspend com.allcast.data.SettingsRepository.() -> Unit) {
        viewModelScope.launch { g.settings.block() }
    }

    private val _installedApps = kotlinx.coroutines.flow.MutableStateFlow<List<com.allcast.data.AppEntry>?>(null)

    /** The phone's launchable apps for « Private apps », null until read ([loadInstalledApps]); in memory only. */
    val installedApps: StateFlow<List<com.allcast.data.AppEntry>?> = _installedApps

    /** Reads the launchable apps again (each time the page opens: apps come and go). */
    fun loadInstalledApps() {
        viewModelScope.launch {
            _installedApps.value = runCatching { com.allcast.data.InstalledApps.launchable(g) }.getOrDefault(emptyList())
        }
    }

    /** New versions from the GitHub releases (checked at every launch, as in All Radio Tools). */
    val updater get() = g.updater

    // At every launch.
    init { checkForUpdate() }

    /**
     * A newer GitHub release is offered in a window with its notes; offline, it stays silent. Also asked by the
     * background search's notification: nothing more when a search already runs (the launch's own).
     */
    fun checkForUpdate() {
        viewModelScope.launch {
            runCatching { g.updater.check() }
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
        // Back on the home screen, no device stays picked (nor its protocol).
        val new = block(old).let { if (it.page == Page.Home) it.copy(selected = null) else it }
        if (new.page == Page.Home) trail.clear()
        else if (new.page != old.page) {
            val i = trail.indexOf(new.page)
            if (i >= 0) while (trail.size > i) trail.removeLast() else trail.addLast(old.page)
        }
        // The protocol picked is the selected device's only: another device, or none, forgets it.
        if (new.selected != old.selected) _pick.value = null
        _nav.value = new
    }

    /** Goes back one page; returns false at the home screen. */
    fun back(): Boolean {
        when (_nav.value.page) {
            // Closing the code screen cancels the pairing (the core then leaves « Connexion en cours » too).
            is Page.Pin -> if (g.cast.pin.value != null) { g.cast.cancelConnect(); return true }
            else -> Unit
        }
        return pop()
    }

    /** One page back, nothing else. */
    private fun pop(): Boolean {
        val s = _nav.value
        if (s.page == Page.Home) return false
        val prev = trail.removeLastOrNull() ?: Page.Home
        // Back to the home screen: the device is no longer picked, its protocol forgotten (navigate).
        if (prev == Page.Home) navigate { NavState() }
        // Back out of the device's pages (to Recherche or Réglages, opened before it): the same, as Help says.
        else if (s.selected != null && !prev.isDeviceFlow() && trail.none { it.isDeviceFlow() }) {
            _pick.value = null
            _nav.value = NavState(selected = null, page = prev)
        } else _nav.value = s.copy(page = prev)
        return true
    }

    /** A page of the selected device: its page, the connection steps, its session. */
    private fun Page.isDeviceFlow() = this is Page.Device || this is Page.Connecting || this is Page.Pin || this is Page.TvTest || this.isCastPage()

    /** The pages of the cast that runs: they stand only while one does. */
    private fun Page.isCastPage() = this == Page.Session || this == Page.Gallery || this == Page.Photo

    /** The page "back" returns to. */
    fun previousPage(): Page = trail.lastOrNull() ?: Page.Home

    /** The pages "back" goes through, oldest first (the current page not included). */
    fun backTrail(): List<Page> = trail.toList()

    fun open(page: Page) = navigate { it.copy(page = page) }

    /** The device [id]'s page (a home card or a search result tapped): its Écran tab, the protocol to cast with on it. */
    fun openDevice(id: String) = navigate { NavState(selected = id, page = Page.Device(id)) }

    /** The page of the cast that runs: the gallery for photos and videos, else the session's. */
    private fun castPage(): Page = if (session.value?.isMedia == true) Page.Gallery else Page.Session

    /**
     * Back from a page of the cast: the session of photos and videos, and the photo's page, return to the gallery, the
     * others to the device's page. The page left is replaced, not covered: it is not on the way back any more, so Back
     * never goes round in a circle.
     */
    fun leaveCastPage() {
        val id = session.value?.deviceId ?: _nav.value.selected ?: return home()
        replaceCastPage(id, if (_nav.value.page.let { it == Page.Session || it == Page.Photo } && session.value?.isMedia == true) Page.Gallery else Page.Device(id))
    }

    /** [target], a page of the device [id], in place of the cast's page, on the way back too. */
    private fun replaceCastPage(id: String, target: Page) {
        val i = trail.indexOf(target)
        if (i >= 0) while (trail.size > i) trail.removeLast()
        trail.removeAll { it.isCastPage() }
        if (_nav.value.selected != id) _pick.value = null
        _nav.value = NavState(selected = id, page = target)
    }

    fun home() = navigate { NavState(selected = null, page = Page.Home) }

    /**
     * The Help page, on [topic] when given (from where a problem shows). Never from the connection steps or the code
     * screen: they leave the trail only while on top of it.
     */
    fun openHelp(topic: com.allcast.model.HelpTopic? = null) = open(Page.Help(topic))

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
        DeviceRanker.rank(devices, getApplication<Application>().resources.configuration.locales[0])

    /**
     * The device [id]: discovery's, else the one a cast in progress holds (in memory only), so that a cast's pages
     * never go blank while discovery rebuilds its list after the app comes back to the foreground.
     */
    fun device(id: String?): Device? =
        _devices.value.firstOrNull { it.id == id } ?: g.cast.castDevice(id)

    /**
     * [devices] (discovery's list) as the home screen and Recherche show it: the TV [castId] of the cast that runs, a
     * lost one included, keeps its card, the way back to the cast, while discovery does not find it. Found under
     * another id (only one of its protocols heard so far), it is listed once, as the cast holds it, and ranked as the
     * busy TV it is: an idle one stays recommended. In memory only: it goes with the cast.
     */
    fun withCastDevice(devices: List<Device>, castId: String?): List<Device> {
        if (castId == null || devices.any { it.id == castId }) return devices
        val held = g.cast.castDevice(castId) ?: return devices
        return rank(devices.filterNot { sameDevice(it, held) } + held.copy(state = DeviceState.Busy))
    }

    /**
     * The device of the home screen's « Recommandé » card: the top-ranked one (idle first, then unknown, busy and in
     * standby; then the one that mirrors best; then by name), even when none can mirror; null only for an empty list.
     * Nothing is remembered: no last used device, no favourite.
     */
    fun recommended(devices: List<Device>): Device? =
        DeviceRanker.recommended(devices, getApplication<Application>().resources.configuration.locales[0])

    // The protocol of the device whose page is open: Allcast recommends one and preselects it; the user may pick another
    // of the device's on its Écran tab. Kept in memory for that device only (amnesic): another device, or the home
    // screen, forgets it.

    private val _pick = MutableStateFlow<Pair<String, Protocol>?>(null)

    /** The protocol picked by the user for the selected device (its id first), null while it is the recommended one. */
    val pick: StateFlow<Pair<String, Protocol>?> = _pick.asStateFlow()

    /**
     * The ways to mirror [d], best first: the protocols Allcast mirrors with (CastRegistry.mirrorOptions: the fixed
     * ranking, live before delayed, what was refused earlier in this run included), then Miracast through the phone's
     * own cast panel. The first is the recommended one. Empty when the device can be mirrored by none.
     */
    fun mirrorChoices(d: Device): List<MirrorChoice> {
        val core = cast.registry.mirrorOptions(d).map { MirrorChoice(it.protocol, it.live, recommended = false) }
        val system = if (Protocol.Miracast in d.protocols) {
            listOf(MirrorChoice(Protocol.Miracast, live = true, recommended = false, throughSystem = true))
        } else emptyList()
        return (core + system).mapIndexed { i, c -> c.copy(recommended = i == 0) }
    }

    /** The way [d] is mirrored now: the one the user picked for it, else the recommended one; null when none. */
    fun chosen(d: Device): MirrorChoice? {
        val choices = mirrorChoices(d)
        val picked = _pick.value?.takeIf { it.first == d.id }?.second
        return choices.firstOrNull { it.protocol == picked } ?: choices.firstOrNull()
    }

    /** The user picks [protocol] for the device [id] (on its Écran tab). */
    fun choose(id: String, protocol: Protocol) {
        _pick.value = id to protocol
    }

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
            is CastController.Event.ShowConnecting -> {
                // From a running cast (« Photos et vidéos » on its page): its page is over, and a connection that fails
                // or is cancelled comes back to the device's page.
                if (page.isCastPage()) replaceCastPage(e.deviceId, Page.Device(e.deviceId))
                navigate { it.copy(selected = e.deviceId, page = Page.Connecting(e.deviceId)) }
            }
            is CastController.Event.ShowPin -> if (page != Page.Pin(e.deviceId)) navigate { it.copy(page = Page.Pin(e.deviceId)) }
            CastController.Event.PinDone -> if (page is Page.Pin) pop()
            CastController.Event.ShowSession -> { leaveCastFlow(); open(castPage()) }
            CastController.Event.LeaveCastFlow -> leaveCastFlow()
            // The session page leaves by itself once the session is gone.
            CastController.Event.SessionEnded -> Unit
            // The code screen says a wrong code itself, under the code (the snackbar would cover its keypad).
            is CastController.Event.Notice -> if (e.message != R.string.cast_pin_wrong) _notices.tryEmit(e.message)
        }
    }

    /** Leaves « Connexion en cours » and the code screen, back to where the cast was started. */
    private fun leaveCastFlow() {
        while (_nav.value.page.let { it is Page.Connecting || it is Page.Pin }) pop()
    }

    /** Whether the session running (lost included) is the one on the device [id]. */
    fun isCasting(id: String?): Boolean = id != null && session.value?.deviceId == id

    /**
     * From the notification or the device page: the cast's page when one runs; « Connexion en cours » while one starts,
     * with the code screen over it when the TV waits for its code; else the home screen.
     */
    fun openSession() {
        if (session.value != null) return open(castPage())
        val code = pin.value
        val id = code?.deviceId ?: connect.value?.deviceId ?: return home()
        navigate { NavState(selected = id, page = Page.Connecting(id)) }
        // In the same turn: from the code screen itself, nothing moves, and the digits typed stay.
        if (code != null) open(Page.Pin(id))
    }

    // Screen mirroring.

    private val _source = MutableStateFlow(ScreenSource.WholeScreen)
    val source: StateFlow<ScreenSource> = _source.asStateFlow()
    fun setSource(s: ScreenSource) { _source.value = s }

    val connect: StateFlow<ConnectState?> = g.cast.connect

    /** The code a protocol waits for (its attempt: past the first, the code typed before was wrong); null otherwise. */
    val pin: StateFlow<CastController.PinRequest?> = g.cast.pin

    val session: StateFlow<ScreenSession?> = g.cast.session

    /** The TV already plays something for somebody: the question of ui/device/BusyDialog.kt; null when nothing is asked. */
    val busyQuestion: StateFlow<com.allcast.cast.BusyQuestion?> = g.cast.busyQuestion

    fun answerBusy(replace: Boolean) = g.cast.answerBusy(replace)

    /** The latest picture sent to the TV, shown small on the session page; null until the capture has one. */
    val sessionPreview: StateFlow<Bitmap?> = g.cast.preview

    /**
     * « Dupliquer l’écran »: the system's capture consent, then « Connexion en cours » (and the code screen if the TV
     * asks for one). False when Allcast cannot mirror to [id] yet (no implemented protocol of the device mirrors): the
     * caller says so. The protocol picked on the device's Écran tab goes first ([chosen]); when it fails, the core falls back
     * to the rest of the ranking. Not for a device mirrored through the system's panel ([MirrorChoice.throughSystem]):
     * its page offers that panel. For the device already being cast, the session's page opens instead.
     */
    fun startMirroring(id: String): Boolean {
        if (isCasting(id)) { open(castPage()); return true }
        val d = device(id) ?: return false
        val choice = chosen(d)?.takeIf { !it.throughSystem }
        return cast.startMirroring(d, _source.value, choice?.protocol)
    }

    /**
     * The code typed on the code screen, for the protocol waiting for it. False while no protocol asks for one: the
     * code screen says so.
     */
    fun submitPin(code: String): Boolean = cast.submitPin(code)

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

    // « Tester ma TV »: the core runs it (CastController.startTest); its result lives as long as its page.

    val tvTest: StateFlow<com.allcast.cast.TvTest?> = g.cast.tvTest

    init {
        viewModelScope.launch {
            _nav.collect { n -> if (n.page !is Page.TvTest && n.page !is Page.Pin) g.cast.closeTest() }
        }
    }

    fun openTvTest(id: String) = open(Page.TvTest(id))

    /** Runs the test on [id] with the protocol its page has; false when the device left, or something is cast already. */
    fun startTvTest(id: String): Boolean {
        val d = device(id) ?: return false
        val choice = chosen(d)?.takeIf { !it.throughSystem } ?: return false
        val host = d.endpoint(choice.protocol)?.host?.takeIf { it.isNotEmpty() }
        return cast.startTest(d, choice.protocol) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { g.wifiLink.read(host) }.getOrNull() }
        }
    }

    fun cancelTvTest() = cast.cancelTest()

    internal fun seedTvTest(test: com.allcast.cast.TvTest?) = cast.seedTvTest(test)

    /** The setting the test's advice proposes, once tapped. */
    fun applyTestAdvice(change: com.allcast.cast.SettingChange) = when (change) {
        is com.allcast.cast.SettingChange.To -> setQuality(change.quality)
        is com.allcast.cast.SettingChange.UpTo -> updateSettings { setMaxResolution(change.resolution) }
    }

    /**
     * « Son sur la TV » on the cast's page: the app's setting too, but for a cast of photos and videos, whose sound is
     * that cast's own.
     */
    fun setSoundOnTv(on: Boolean) {
        if (cast.session.value?.isMedia != true) updateSettings { setSoundOnTv(on) }
        cast.setSoundOnTv(on)
    }

    /** « Son sur la TV » in Réglages: always the app's setting, given to the running cast but one of photos and videos. */
    fun setSoundSetting(on: Boolean) {
        updateSettings { setSoundOnTv(on) }
        if (cast.session.value?.isMedia != true) cast.setSoundOnTv(on)
    }

    /** « Synchro du son » (ms): kept as the app's setting, and given to the running cast. */
    fun setSoundSync(ms: Int) {
        val v = com.allcast.cast.SoundSync.clamp(ms)
        updateSettings { setSoundSyncMs(v) }
        cast.setSoundSync(v)
    }

    // Photos and videos (ScreenSource.Media): the phone's gallery, and what the user shows of it on the TV. Read while
    // the gallery's page is in front, in memory only; nothing of it goes to the journal.

    private var mediaSource: MediaSource = g.gallery

    /** The gallery's thumbnails, for ui/media/MediaThumb.kt. */
    var thumbnails: com.allcast.data.Thumbnails = RoutedThumbnails(mediaSource, g.shareThumbnails)
        private set

    private val _gallery = MutableStateFlow(GalleryState())
    val gallery: StateFlow<GalleryState> = _gallery.asStateFlow()

    /** What the TV shows of the gallery, null without such a cast. */
    val mediaOnTv: StateFlow<MediaOnTv?> = g.cast.media

    private var galleryLoad: kotlinx.coroutines.Job? = null
    private var galleryWatch: kotlinx.coroutines.Job? = null

    /** Reads what Allcast may see, and the gallery, again. */
    fun refreshGallery() {
        val source = mediaSource
        val photos = source.access(MediaType.Photo)
        val videos = source.access(MediaType.Video)
        // What may be read shows at once; its items follow. A reading made while nothing could be read says nothing of
        // the gallery: until the next one ends, it is not empty but not loaded.
        _gallery.update { it.copy(checked = true, photos = photos, videos = videos, loaded = it.loaded && it.mayRead) }
        galleryLoad?.cancel()
        galleryLoad = viewModelScope.launch {
            val items = source.load(getApplication<Application>().resources.configuration.locales[0])
            _gallery.value = GalleryState(checked = true, loaded = true, photos = photos, videos = videos, items = items)
        }
    }

    /** The gallery's page is in front ([on]): read now, and again when the phone's photos and videos change. */
    fun watchGallery(on: Boolean) {
        galleryWatch?.cancel()
        galleryWatch = null
        if (!on) return
        refreshGallery()
        galleryWatch = viewModelScope.launch { mediaSource.changes.collect { refreshGallery() } }
    }

    // « Partager » from another app (share/ShareDesk.kt).

    /** What was shared, until its cast ends or the user drops it. */
    val share: StateFlow<Share?> = g.share.share
    val shareReading: StateFlow<Boolean> = g.share.reading

    private val _wholeGallery = MutableStateFlow(false)
    /** During the cast of a share: its page shows the phone's whole gallery rather than what was shared. */
    val wholeGallery: StateFlow<Boolean> = _wholeGallery.asStateFlow()
    fun showWholeGallery(on: Boolean) { _wholeGallery.value = on }

    fun dropShare() = g.share.drop()

    /** « Photos et vidéos » was chosen for the share, on the TV's page: it goes with it. */
    private var sourceOfShare = false

    /** A share waits for its TV, and no TV is taken yet. */
    private val shareWaits get() = share.value?.used == false && session.value == null && connect.value == null

    /**
     * A TV tapped in a list: its page; and, when a share waits (« choisissez une TV »), its cast of photos and videos at
     * once. Not while another TV is in use, nor while the share is still read: its page then offers it, on a button. Nor
     * on a device that cannot.
     */
    fun pickDevice(id: String) {
        openDevice(id)
        if ((share.value?.used == false || shareReading.value) && _source.value != ScreenSource.Media) {
            setSource(ScreenSource.Media)
            sourceOfShare = true
        }
        val d = device(id)
        if (shareWaits && d != null && chosen(d)?.throughSystem == false) startMirroring(id)
    }

    init {
        viewModelScope.launch {
            g.share.arrivals.collect {
                // A cast whose TV is still asked whether it is in use is not what the user is at any more.
                cast.cancelAsked()
                if (session.value != null || connect.value != null || pin.value != null) openSession() else home()
            }
        }
        viewModelScope.launch {
            g.share.nothing.collect {
                // Allcast may be opening for it: once the shell listens.
                _notices.subscriptionCount.first { it > 0 }
                _notices.emit(R.string.share_nothing)
            }
        }
        viewModelScope.launch {
            share.map { it?.items }.distinctUntilChanged().collect { _wholeGallery.value = false }
        }
        viewModelScope.launch {
            combine(share, shareReading) { s, reading -> s == null && !reading }.collect { none ->
                if (none && sourceOfShare) {
                    sourceOfShare = false
                    if (_source.value == ScreenSource.Media) _source.value = ScreenSource.WholeScreen
                }
            }
        }
    }

    private val _mediaWanted = MutableStateFlow<MediaItem?>(null)

    /**
     * The item chosen last, until [mediaOnTv] tells it was asked for: the capture says so a little later (up to a second
     * when it closes a video), and a second « Suivant » meanwhile goes on from it.
     */
    val mediaWanted: StateFlow<MediaItem?> = _mediaWanted.asStateFlow()

    /** The way the user goes through the gallery: towards the older ones until « Précédent » says otherwise. */
    private val mediaTowardsOlder = MutableStateFlow(true)

    fun showMedia(item: MediaItem) = showMedia(item, older = true)

    private fun showMedia(item: MediaItem, older: Boolean) {
        _mediaWanted.value = item
        mediaTowardsOlder.value = older
        if (!cast.showMedia(item)) _mediaWanted.value = null
    }

    /** « Précédent »: shows the newer one, the tile before, and returns it; from the last one asked for, so an unreadable one is passed over. */
    fun previousMedia(photosOnly: Boolean = false): MediaItem? = neighbourOnTv(older = false, photosOnly)?.also { showMedia(it, older = false) }

    /** « Suivant »: the older one, the tile after. */
    fun nextMedia(photosOnly: Boolean = false): MediaItem? = neighbourOnTv(older = true, photosOnly)?.also { showMedia(it, older = true) }

    private fun neighbourOnTv(older: Boolean, photosOnly: Boolean): MediaItem? {
        fun shown(all: List<MediaItem>) = if (photosOnly) all.filter { it.type == MediaType.Photo } else all
        return mediaNeighbour(shown(share.value?.items.orEmpty()), shown(_gallery.value.items), _mediaWanted.value ?: mediaOnTv.value?.asked, older)
    }

    /** The photo on the TV, as its page shows it. */
    val photoOnTv: StateFlow<com.allcast.cast.PhotoOnTv?> = g.cast.photo

    /** What the user does with it on its page ([Page.Photo]); the plain photo is back on the TV once that page is left. */
    val photoBoard = com.allcast.ui.media.PhotoBoard(viewModelScope) { g.cast.showPhotoAs(it) }

    init {
        viewModelScope.launch {
            combine(_nav, g.cast.photo) { nav, photo -> photo.takeIf { nav.page == Page.Photo } }.collect { photoBoard.follow(it) }
        }
        viewModelScope.launch {
            // No page for a video, nor for a cast that starts over on « Choosing ».
            combine(_nav, g.cast.media) { nav, m -> nav.page == Page.Photo && m != null && m.item?.type != MediaType.Photo }
                .distinctUntilChanged().collect { if (it) leaveCastPage() }
        }
    }

    /** Allcast is closed (swiped away) while the cast goes on: no page is left to undo a zoom or a drawing on the TV. */
    override fun onCleared() { g.cast.showPhotoAs(null) }

    fun toggleMediaPlay() = cast.toggleMediaPlay()

    /** Moves the video on the TV; called once the finger lifts, not all along the bar. */
    fun seekMedia(ms: Long) {
        cast.seekMedia(ms)
        if (session.value?.delayed == true) startMediaDelay()
    }

    /** « Photos et vidéos » from a cast of the screen: the same TV, without the screen. False when it cannot. */
    fun switchToMedia(): Boolean = cast.switchToMedia()

    private val _mediaUnderWay = MutableStateFlow(false)

    /**
     * A delayed stream (ScreenSession.delayed): the last choice, move or resume left the phone less than
     * [MEDIA_DELAY_MS] ago, so the TV does not show it yet.
     */
    val mediaUnderWay: StateFlow<Boolean> = _mediaUnderWay.asStateFlow()
    private var mediaDelayJob: kotlinx.coroutines.Job? = null

    private fun startMediaDelay() {
        mediaDelayJob?.cancel()
        _mediaUnderWay.value = true
        mediaDelayJob = viewModelScope.launch {
            kotlinx.coroutines.delay(MEDIA_DELAY_MS)
            _mediaUnderWay.value = false
        }
    }

    init {
        viewModelScope.launch {
            // What the TV of a delayed stream is on its way to: the item (its playback toggled too), once not paused.
            combine(g.cast.session, g.cast.media) { s, m ->
                if (s == null || !s.delayed || s.status != SessionStatus.Live) null
                else m?.item?.let { Triple(it.type, it.id, m.playback?.playing) }
            }.distinctUntilChanged().collect { key ->
                if (key != null) startMediaDelay()
                else { mediaDelayJob?.cancel(); _mediaUnderWay.value = false }
            }
        }
        viewModelScope.launch {
            g.cast.media.collect { m ->
                val wanted = _mediaWanted.value
                if (wanted != null && (m == null || wanted.same(m.asked))) _mediaWanted.value = null
            }
        }
        viewModelScope.launch {
            // Once a choice is on the TV (or failed), the photos on either side of it are read in advance, the one the
            // user goes towards first: what « Suivant » and « Précédent » would show ([neighbourOnTv]).
            val settled = g.cast.media.map { m -> m?.takeIf { it.loading == null }?.let { it.asked to it.item } }.distinctUntilChanged()
            combine(settled, _gallery, _mediaWanted, mediaTowardsOlder, share) { media, gallery, wanted, older, share ->
                val (asked, onTv) = media ?: return@combine null
                if (asked == null || wanted != null) null
                else listOf(older, !older).mapNotNull { mediaNeighbour(share?.items.orEmpty(), gallery.items, asked, it) }.filter { it.type == MediaType.Photo && !it.same(onTv) }
            }.distinctUntilChanged().collect { if (it != null) cast.prepareMedia(it) }
        }
        viewModelScope.launch {
            // Each failed choice is said once, wherever the user is in the app.
            g.cast.media.map { it?.failure }.distinctUntilChanged().collect { f ->
                if (f == null) return@collect
                _notices.emit(
                    when (f.why) {
                        MediaFailure.Gone -> R.string.media_failed_gone
                        MediaFailure.Unreadable -> R.string.media_failed_unreadable
                        MediaFailure.NotSupported -> R.string.media_failed_unsupported
                    },
                )
                if (f.why == MediaFailure.Gone) refreshGallery()
            }
        }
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

    /** Réglages › Journal technique: the last steps of the casting core, newest first (in memory only). */
    val journal: StateFlow<List<com.allcast.cast.CastJournal.Entry>> get() = g.cast.journal.entries

    /** A Miracast page handed off to the system's tool (Smart View, the cast settings): [opened] or not, and how. */
    fun journalHandOff(device: String, opened: Boolean, detail: String) {
        g.cast.journal.record(
            device,
            Protocol.Miracast,
            com.allcast.cast.CastJournal.Step.HandOff,
            if (opened) com.allcast.cast.CastJournal.Outcome.Ok else com.allcast.cast.CastJournal.Outcome.Failed,
            detail = detail,
        )
    }

    /** Whether this phone has a Miracast sender ([com.allcast.ui.miracast.PhoneMiracast]); read once, then kept in memory. */
    private var phoneMiracast: com.allcast.ui.miracast.PhoneMiracast? = null

    /**
     * Whether this phone can send its screen over Miracast (the Miracast page's wording), read on first use and
     * written once to the technical journal with what it was read from, so that a wrong « this phone can't » can be
     * traced on a real phone.
     */
    fun phoneMiracast(): com.allcast.ui.miracast.PhoneMiracast {
        phoneMiracast?.let { return it }
        val (value, detail) = com.allcast.ui.miracast.readPhoneMiracast(getApplication())
        phoneMiracast = value
        g.cast.journal.record(
            "Phone", Protocol.Miracast, com.allcast.cast.CastJournal.Step.LanTv,
            if (value == com.allcast.ui.miracast.PhoneMiracast.None) com.allcast.cast.CastJournal.Outcome.Ignored else com.allcast.cast.CastJournal.Outcome.Ok,
            detail = "Miracast sender: ${value.name} ($detail)",
        )
        return value
    }

    /**
     * The cause of Allcast's last crash (an earlier run), shown at the top of the journal until the user clears it;
     * null when none. Kept on this phone only (CrashLog), never sent.
     */
    val lastCrash: StateFlow<com.allcast.cast.CrashLog.Crash?> get() = g.crashLog.last

    /** The journal's « Effacer » of the last crash: the file is deleted. */
    fun clearCrash() = g.crashLog.clear()

    /**
     * The journal as text, for the clipboard, under a line naming the app's version and the phone: the last crash
     * first when there is one, then the casting core's steps.
     */
    fun journalText(): String {
        val header = "Allcast ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}) · " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}"
        val crash = g.crashLog.last.value ?: return g.cast.journal.text(header)
        return listOf(header, crash.text(), g.cast.journal.text()).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    // No Wi-Fi Direct scan while something is cast: it would take the radio off the Wi-Fi channel. (After the flows it
    // reads, which are declared above.)
    init {
        viewModelScope.launch {
            combine(connect, session, tvTest) { c, s, t -> c != null || s != null || t?.running == true }
                .distinctUntilChanged()
                .collect { g.discovery.setCasting(it) }
        }
    }

    // The phone's Wi-Fi link (the session's technical info): read every 2 s while « Infos techniques » is open, from
    // the Wi-Fi that reaches the first TV; nothing kept, nothing in the journal.

    private val _wifiLink = MutableStateFlow<com.allcast.model.WifiLink?>(null)
    val wifiLink: StateFlow<com.allcast.model.WifiLink?> = _wifiLink.asStateFlow()
    private var wifiLinkJob: kotlinx.coroutines.Job? = null
    private var wifiLinkSeeded = false

    /** Starts ([on]) or stops reading the Wi-Fi link (stopped: it is forgotten). */
    fun watchWifiLink(on: Boolean) {
        if (wifiLinkSeeded) return
        wifiLinkJob?.cancel()
        wifiLinkJob = null
        if (!on) {
            _wifiLink.value = null
            return
        }
        wifiLinkJob = viewModelScope.launch {
            while (true) {
                val s = session.value
                val host = s?.let { device(it.deviceId)?.endpoint(it.protocol)?.host?.takeIf { h -> h.isNotEmpty() } }
                _wifiLink.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { g.wifiLink.read(host) }.getOrNull()
                }
                kotlinx.coroutines.delay(WIFI_LINK_POLL_MS)
            }
        }
    }

    // The phone's Wi-Fi link before a cast (the device page's « Wi-Fi faible » warning): read every 2 s while that page
    // is seen, from the Wi-Fi that reaches the device through the protocol it would start with; nothing kept, nothing
    // in the journal. Its own reading, so the session page's and this one never stop each other mid-transition.

    private val _castWifi = MutableStateFlow<com.allcast.model.WifiLink?>(null)
    val castWifi: StateFlow<com.allcast.model.WifiLink?> = _castWifi.asStateFlow()
    private var castWifiJob: kotlinx.coroutines.Job? = null

    /** The page whose reading runs ([watchWifiBeforeCast]'s token), and the device it reads towards. */
    private var castWifiWatcher: Any? = null
    private var castWifiDevice: String? = null

    /**
     * Starts reading the Wi-Fi link towards the device [deviceId] (in place of any reading running) and returns the
     * token that stops it ([stopWifiBeforeCast]). A reading towards another device starts from no link.
     */
    fun watchWifiBeforeCast(deviceId: String): Any {
        val token = Any()
        if (wifiLinkSeeded) return token
        castWifiJob?.cancel()
        castWifiWatcher = token
        if (castWifiDevice != deviceId) _castWifi.value = null
        castWifiDevice = deviceId
        castWifiJob = viewModelScope.launch {
            while (true) {
                val host = device(deviceId)?.let { d ->
                    val protocol = chosen(d)?.protocol ?: d.primary
                    d.endpoint(protocol)?.host?.takeIf { it.isNotEmpty() }
                }
                _castWifi.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { g.wifiLink.read(host) }.getOrNull()
                }
                kotlinx.coroutines.delay(WIFI_LINK_POLL_MS)
            }
        }
        return token
    }

    /**
     * Stops the reading [token] started, and forgets the link; nothing when another page's reading has replaced it since
     * (a device page leaving while the next one is already shown must not stop that one's).
     */
    fun stopWifiBeforeCast(token: Any) {
        if (wifiLinkSeeded || castWifiWatcher !== token) return
        castWifiJob?.cancel()
        castWifiJob = null
        castWifiWatcher = null
        castWifiDevice = null
        _castWifi.value = null
    }

    // Test seam: the screenshot tests put the view model in the mockups' states with these. No screen calls them.

    /** Replaces what discovery reports with [devices] (ranked as discovery's would be) and [discovery], for good. */
    @VisibleForTesting
    internal fun seedDevices(devices: List<Device>, discovery: DiscoveryState = _discovery.value) {
        seeded = true
        _devices.value = rank(devices)
        _discovery.value = discovery
    }

    @VisibleForTesting
    internal fun seedConnection(state: ConnectState?) = cast.seedConnection(state)

    @VisibleForTesting
    internal fun seedSession(session: ScreenSession?, preview: Bitmap? = null) = cast.seedSession(session, preview)

    /** Reads the gallery from [source] in place of the phone's. */
    @VisibleForTesting
    internal fun seedGallery(source: MediaSource) {
        mediaSource = source
        thumbnails = RoutedThumbnails(source, g.shareThumbnails)
        refreshGallery()
    }

    /** What the TV shows of the gallery, as the capture would report it. */
    @VisibleForTesting
    internal fun seedMediaOnTv(media: MediaOnTv?) = cast.seedMedia(media)

    @VisibleForTesting
    internal fun seedPhotoOnTv(photo: com.allcast.cast.PhotoOnTv?) = cast.seedPhoto(photo)

    /** Shows [link] as the phone's Wi-Fi link, for good (no reading), on the session page and before a cast. */
    @VisibleForTesting
    internal fun seedWifiLink(link: com.allcast.model.WifiLink?) {
        wifiLinkSeeded = true
        wifiLinkJob?.cancel()
        castWifiJob?.cancel()
        _wifiLink.value = link
        _castWifi.value = link
    }

    /** A protocol waiting for a code on [request]'s device (its attempt past the first: the code before was wrong). */
    @VisibleForTesting
    internal fun seedPin(request: CastController.PinRequest?) = cast.seedPin(request)

    @VisibleForTesting
    internal fun seedJournal(entries: List<com.allcast.cast.CastJournal.Entry>) = cast.seedJournal(entries)

    /** Takes [value] as this phone's Miracast sender, without reading the phone. */
    @VisibleForTesting
    internal fun seedPhoneMiracast(value: com.allcast.ui.miracast.PhoneMiracast) { phoneMiracast = value }

    @VisibleForTesting
    internal fun seedCrash(crash: com.allcast.cast.CrashLog.Crash?) = g.crashLog.seed(crash)

    /** Shows [message] in the snackbar as the casting core would, once the shell listens. */
    @VisibleForTesting
    internal fun seedNotice(message: Int) {
        viewModelScope.launch {
            _notices.subscriptionCount.first { it > 0 }
            _notices.emit(message)
        }
    }
}
