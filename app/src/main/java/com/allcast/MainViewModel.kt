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
import com.allcast.discovery.WakeSendResult
import com.allcast.discovery.WakeState
import com.allcast.discovery.WakeWatch
import com.allcast.discovery.WifiDirectAccess
import com.allcast.model.Device
import com.allcast.model.MirrorChoice
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.cast.CastController
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
    /** A device's page: its Écran tab (the Miracast page for a Miracast-only device). */
    data class Device(val id: String) : Page
    /** Connexion en cours (after « Dupliquer l’écran », once a protocol can mirror). */
    data class Connecting(val id: String) : Page
    /** Code AirPlay. */
    data class Pin(val id: String) : Page
    /** Session active (its « Infos techniques » open or not; lost and protected states included). */
    data object Session : Page
    data object Settings : Page
    /** Réglages › Journal technique: the casting core's last steps, in memory only. */
    data object Journal : Page
    /** Réglages › Applis privées: the apps hidden on the TV during a whole-screen cast. */
    data object PrivateApps : Page
    /** Session › ⋮ › « Ajouter une TV »: a second TV for the running cast. */
    data object AddTv : Page
    /** Aide: short topics that open in place; [topic] opens already open, scrolled to the top (from where it shows). */
    data class Help(val topic: com.allcast.model.HelpTopic? = null) : Page
}

data class NavState(
    /** Device picked on the home screen (its card lifted, the dock shown). */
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
    /** A VPN applies to Allcast. */
    val vpn: Boolean = false,
    /** Android refused to bind discovery's sockets to the Wi-Fi (a VPN that allows no local network access). */
    val lanRefused: Boolean = false,
    /** Whether multicast reaches anyone on the Wi-Fi: the empty home screen's network check. */
    val multicast: MulticastCheck = MulticastCheck.Unknown,
)

private fun DiscoverySnapshot.toState() = DiscoveryState(
    wifiOn = wifiOn, ssid = ssid, live = live, localNetwork = localNetwork, wifiDirect = wifiDirect,
    wifiConnected = wifiConnected, vpn = vpn, lanRefused = lanRefused, multicast = multicast,
)

/** Moved to the model (com.allcast.model.ConnectState); kept here for the callers that import it from here. */
typealias ConnectState = com.allcast.model.ConnectState

private const val WAKE_WATCH_MS = 45_000L
private const val WAKE_SECOND_ROUND_MS = 10_000L
/** How long « did not answer » or a failure stays on the card when nothing else replaces it. */
private const val WAKE_KEPT_MS = 120_000L
private const val WIFI_LINK_POLL_MS = 2_000L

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

    init {
        viewModelScope.launch {
            // At every launch: a newer GitHub release is offered in a window with its notes. A launch while offline
            // stays silent.
            runCatching { g.updater.check(autoInstall = false, force = true) }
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
        if (s.page == Page.Home) {
            if (s.selected != null) { navigate { it.copy(selected = null) }; return true }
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

    /** Back to Home with [id] selected (from Recherche): its card opens there, the dock with nothing chosen. */
    fun selectOnHome(id: String) = navigate { NavState(selected = id, page = Page.Home) }

    fun openDevice(id: String) = navigate { NavState(selected = id, page = Page.Device(id)) }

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
     * The device of the home screen's « Recommandé » card: the top-ranked one (idle first, then unknown, busy and in
     * standby; then the one that mirrors best; then by name), even when none can mirror; null only for an empty list.
     * Nothing is remembered: no last used device, no favourite.
     */
    fun recommended(devices: List<Device>): Device? =
        DeviceRanker.recommended(devices, getApplication<Application>().resources.configuration.locales[0])

    // The protocol of the selected device: Allcast recommends one and preselects it; the user may pick another of the
    // device's. Kept in memory for the selected device only (amnesic): another selection, or none, forgets it.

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

    /** The user picks [protocol] for the device [id] (selected on the home screen). */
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

    /** One-off messages of the casting core (string resources, the TVs they name), for the snackbar. */
    private val _notices = MutableSharedFlow<CastController.Event.Notice>(extraBufferCapacity = 8)
    val notices: SharedFlow<CastController.Event.Notice> = _notices.asSharedFlow()

    private fun notice(@androidx.annotation.StringRes id: Int) { _notices.tryEmit(CastController.Event.Notice(id)) }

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
            CastController.Event.LeaveCastFlow -> leaveCastFlow()
            // The session page leaves by itself once the session is gone.
            CastController.Event.SessionEnded -> Unit
            is CastController.Event.Notice -> _notices.tryEmit(e)
        }
    }

    /** Leaves « Connexion en cours » and the code screen, back to where the cast was started. */
    private fun leaveCastFlow() {
        while (_nav.value.page.let { it is Page.Connecting || it is Page.Pin }) pop()
    }

    /** From the notification: the session when it runs, else the home screen. */
    fun openSession() {
        if (session.value != null) open(Page.Session) else home()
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
     * caller says so. The protocol picked on the home screen goes first ([chosen]); when it fails, the core falls back
     * to the rest of the ranking. Not for a device mirrored through the system's panel ([MirrorChoice.throughSystem]):
     * its page offers that panel.
     */
    fun startMirroring(id: String): Boolean {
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

    // Two TVs at once: ⋮ › « Ajouter une TV » on the session page. The device and protocol picked live only while the
    // page is open (amnesic): opening it, leaving it and the session's end forget them.

    private val _addSelected = MutableStateFlow<String?>(null)

    /** The device picked on « Ajouter une TV », null until one is. */
    val addSelected: StateFlow<String?> = _addSelected.asStateFlow()

    /** The protocol picked for it (its id first), null while it is the recommended one. */
    val addPick = MutableStateFlow<Pair<String, Protocol>?>(null)

    init {
        viewModelScope.launch {
            session.collect { if (it == null) { _addSelected.value = null; addPick.value = null } }
        }
    }

    fun addSelect(id: String?) {
        if (id != _addSelected.value) addPick.value = null
        _addSelected.value = id
    }

    /**
     * Opens « Ajouter une TV », or says why a TV cannot be added now (a snackbar): no session, the phone too hot, a
     * pause that the TV card cannot stand for (the new TV would get no picture), or two TVs already.
     */
    fun openAddTv() {
        val s = session.value ?: return
        when {
            s.status == com.allcast.model.SessionStatus.Lost -> return
            s.pauseReason == com.allcast.model.PauseReason.Heat -> notice(R.string.session_add_hot)
            s.pauseReason != null && s.tvCard != true -> notice(R.string.session_add_paused)
            s.tvs.size >= CastController.MAX_TVS -> notice(R.string.session_add_full)
            else -> {
                _addSelected.value = null
                addPick.value = null
                open(Page.AddTv)
            }
        }
    }

    /**
     * The devices « Ajouter une TV » lists: those found (ranked as on the home screen), less the session's own TVs and
     * those Allcast cannot mirror to itself (Miracast only: the phone's panel takes the whole cast).
     */
    fun addCandidates(devices: List<Device>): List<Device> {
        val own = session.value?.tvs?.map { it.deviceId }?.toSet().orEmpty()
        return devices.filter { it.id !in own && addChoices(it).isNotEmpty() }
    }

    /** The ways to add [d]: its protocols Allcast mirrors with, the recommended one first (no Miracast). */
    fun addChoices(d: Device): List<MirrorChoice> = mirrorChoices(d).filterNot { it.throughSystem }

    /** The protocol [d] would be added with: the one picked on the page, else the recommended one. */
    fun addChosen(d: Device): MirrorChoice? {
        val choices = addChoices(d)
        val picked = addPick.value?.takeIf { it.first == d.id }?.second
        return choices.firstOrNull { it.protocol == picked } ?: choices.firstOrNull()
    }

    /** « Ajouter à la diffusion »: the device [id] joins the cast; back to the session page. False with a snackbar else. */
    fun addTv(id: String): Boolean {
        val d = device(id)
        if (d == null) {
            notice(R.string.mirror_device_gone)
            return false
        }
        val r = cast.addTv(d, addChosen(d)?.protocol)
        when (r) {
            CastController.AddResult.Started -> {
                _addSelected.value = null
                addPick.value = null
                if (_nav.value.page == Page.AddTv) pop()
                return true
            }
            CastController.AddResult.NotReceivable -> notice(R.string.mirror_not_receivable)
            CastController.AddResult.Full -> notice(R.string.session_add_full)
            CastController.AddResult.Paused -> notice(R.string.session_add_paused)
            CastController.AddResult.TooHot -> notice(R.string.session_add_hot)
            CastController.AddResult.AlreadyOn, CastController.AddResult.NoSession -> Unit
        }
        return false
    }

    /** × on a TV's row: that TV leaves the cast (the last one ends it, and the page goes home). */
    fun removeTv(id: String) {
        if (session.value?.tvs?.size == 1) {
            stopSession()
            return
        }
        cast.removeTv(id)
    }

    /** « Se reconnecter » on a lost TV's row. */
    fun reconnectTv(id: String) = cast.reconnectTv(id)

    fun setQuality(q: Quality) {
        updateSettings { setQuality(q) }
        cast.setQuality(q)
    }

    fun setSoundOnTv(on: Boolean) {
        updateSettings { setSoundOnTv(on) }
        cast.setSoundOnTv(on)
    }

    /** « Synchro du son » (ms): kept as the app's setting, and given to the running cast. */
    fun setSoundSync(ms: Int) {
        val v = com.allcast.cast.SoundSync.clamp(ms)
        updateSettings { setSoundSyncMs(v) }
        cast.setSoundSync(v)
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

    /** The journal as text, for the clipboard, under a line naming the app's version and the phone. */
    fun journalText(): String = g.cast.journal.text(
        "Allcast ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT}) · " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
    )

    // No Wi-Fi Direct scan while something is cast: it would take the radio off the Wi-Fi channel. (After the flows it
    // reads, which are declared above.)
    init {
        viewModelScope.launch {
            combine(connect, session) { c, s -> c != null || s != null }
                .distinctUntilChanged()
                .collect { g.discovery.setCasting(it) }
        }
    }

    // Waking a TV on standby (Wake-on-LAN, discovery/WakeOnLan.kt). Its MAC comes live from discovery (Device.wake) and
    // is never kept; the state of each wake lives in memory, a few minutes at most. Waking selects nothing and changes
    // no ranking.

    private val _wake = MutableStateFlow<Map<String, WakeState>>(emptyMap())

    /** Where waking each device stands, by device id (absent: no wake asked, or it is over). */
    val wake: StateFlow<Map<String, WakeState>> = _wake.asStateFlow()

    private val wakeJobs = HashMap<String, kotlinx.coroutines.Job>()

    /**
     * Whether [d] gets « Turn on »: a device on standby with a wake target (a Samsung TV whose power state is watched),
     * while the phone is connected to a Wi-Fi it may use (Android 17's local network access).
     */
    fun canWake(d: Device): Boolean =
        d.wake != null && d.state == com.allcast.model.DeviceState.Standby &&
            _discovery.value.let { it.wifiOn && it.wifiConnected && it.localNetwork }

    /**
     * « Turn on » on [id]'s card or page: the magic packets (a second round after 10 s if it still sleeps), then its
     * power state is watched 40 s ([WakeWatch]): « The TV is on. » in the snackbar, or « did not answer ». A tap
     * while it sends or waits does nothing.
     */
    fun wake(id: String) {
        val current = _wake.value[id]
        if (current == WakeState.Sending || current == WakeState.Waiting) return
        val d = device(id) ?: return
        val target = d.wake ?: return
        if (!canWake(d)) return
        wakeJobs.remove(id)?.cancel()
        setWake(id, WakeState.Sending)
        val name = d.name
        wakeJobs[id] = viewModelScope.launch {
            val clock = { android.os.SystemClock.elapsedRealtime() }
            val sent = g.wakeSender.send(target, 0)
            val source = when (target.source) {
                com.allcast.model.WakeSource.Samsung -> "Samsung's answer"
                com.allcast.model.WakeSource.AirPlay -> "AirPlay deviceid"
            }
            if (sent !is WakeSendResult.Sent) {
                val notSame = sent == WakeSendResult.NotSameNetwork
                wakeLog(name, false, if (notSame) "not sent: the phone is not on the TV's network" else "not sent: ${(sent as WakeSendResult.Failed).reason}")
                setWake(id, WakeState.Failed(notSameNetwork = notSame))
                forgetWakeLater(id, WAKE_KEPT_MS)
                return@launch
            }
            wakeLog(name, null, "sent ${sent.destinations} destinations × ${sent.bursts} bursts, MAC from $source")
            setWake(id, WakeState.Waiting)
            val startedAt = clock()
            g.discovery.watchPower(target.host, WAKE_WATCH_MS)
            val watch = WakeWatch(target, id, startedAt)
            var secondRound = false
            while (true) {
                val now = clock()
                val state = watch.update(_devices.value, now)
                if (state == WakeState.Woke) {
                    wakeLog(name, true, "TV on after %.1f s (Samsung PowerState)".format(java.util.Locale.ROOT, (now - startedAt) / 1000.0))
                    setWake(id, WakeState.Woke)
                    _notices.tryEmit(CastController.Event.Notice(R.string.wake_done))
                    forgetWakeLater(id, 3_000)
                    return@launch
                }
                if (state == WakeState.NoAnswer) {
                    val seen = watch.find(_devices.value)
                    wakeLog(name, false, if (seen != null) "no answer in 40 s (PowerState still standby)" else "no answer in 40 s (no Samsung answer)")
                    setWake(id, WakeState.NoAnswer)
                    forgetWakeLater(id, WAKE_KEPT_MS)
                    return@launch
                }
                // Still asleep after 10 s: one more round (the first may have come while its Wi-Fi was dozing).
                if (!secondRound && now - startedAt >= WAKE_SECOND_ROUND_MS) {
                    secondRound = true
                    launch { g.wakeSender.send(target, 1) }
                }
                kotlinx.coroutines.delay(500)
            }
        }
    }

    private fun setWake(id: String, s: WakeState?) {
        _wake.update { if (s == null) it - id else it + (id to s) }
    }

    /** Drops [id]'s wake state after [ms] (unless a new wake replaced it meanwhile). */
    private suspend fun forgetWakeLater(id: String, ms: Long) {
        val mine = _wake.value[id]
        kotlinx.coroutines.delay(ms)
        if (_wake.value[id] === mine) setWake(id, null)
    }

    /** The wake in the technical journal: what was sent and how it ended. Never the MAC nor an address. */
    private fun wakeLog(name: String, ok: Boolean?, detail: String) {
        g.cast.journal.record(
            name, null, com.allcast.cast.CastJournal.Step.Wake,
            when (ok) {
                null -> com.allcast.cast.CastJournal.Outcome.Started
                true -> com.allcast.cast.CastJournal.Outcome.Ok
                false -> com.allcast.cast.CastJournal.Outcome.Failed
            },
            detail = detail,
        )
    }

    init {
        // A new selection forgets the wakes that are over (« did not answer », a failure): the next card starts afresh.
        viewModelScope.launch {
            nav.collect { n ->
                val over = _wake.value.filterValues { it is WakeState.NoAnswer || it is WakeState.Failed }.keys
                    .filter { it != n.selected }
                if (over.isNotEmpty()) _wake.update { it - over.toSet() }
            }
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
                val tv = session.value?.tvs?.firstOrNull()
                val host = tv?.let { device(it.deviceId)?.endpoint(it.protocol)?.host?.takeIf { h -> h.isNotEmpty() } }
                _wifiLink.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { g.wifiLink.read(host) }.getOrNull()
                }
                kotlinx.coroutines.delay(WIFI_LINK_POLL_MS)
            }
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

    @VisibleForTesting
    internal fun seedConnection(state: ConnectState?) = cast.seedConnection(state)

    @VisibleForTesting
    internal fun seedSession(session: ScreenSession?, preview: Bitmap? = null) = cast.seedSession(session, preview)

    /** Puts device [id]'s wake in state [s] (null: none). */
    @VisibleForTesting
    internal fun seedWake(id: String, s: WakeState?) = setWake(id, s)

    /** Shows [link] as the phone's Wi-Fi link, for good (no reading). */
    @VisibleForTesting
    internal fun seedWifiLink(link: com.allcast.model.WifiLink?) {
        wifiLinkSeeded = true
        wifiLinkJob?.cancel()
        _wifiLink.value = link
    }

    @VisibleForTesting
    internal fun seedJournal(entries: List<com.allcast.cast.CastJournal.Entry>) = cast.seedJournal(entries)
}
