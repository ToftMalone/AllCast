# All Radio Tools (ART) app shell → Allcast: implementation notes

> **Note (December 2026):** DLNA/UPnP and the browser mode were removed from the app on the owner's decision; what these notes say of them is kept for the record.

Source: `/home/user/toftmalone/all-radio-tools` (HEAD `e6faa62`), package `com.allnetworktools`, read-only.
All paths below are relative to `app/src/main/java/com/allnetworktools/` unless they start with `app/` or `.github/`.
Every file in the brief was read in full. Their direct dependencies were also read, because the shell cannot be ported without them: `update/AppUpdater.kt`, `ui/theme/{Theme,Color,Type}.kt`, `model/Network.kt`, `ui/pages/InternetAvailability.kt`, `ui/components/{Motion,StatePanel}.kt` and the used parts of `ui/components/Basics.kt`, `util/Strings.kt`, the `util/DebugLog.kt` API, `AndroidManifest.xml`, `res/xml/file_paths.xml`, `res/values/themes.xml`, `scripts/fetch_fonts.py` and `.github/workflows/release.yml`.
I also cross-checked the Allcast spec in `/home/user/AllCast/design/spec/*.md`. Most Allcast mockup metrics are ART's own values, so the UI port is mostly renaming plus small deltas. Each delta is flagged below.

Build facts: minSdk 31, targetSdk 37, compose BOM 2026.09.00, material3 1.5.0-alpha29 (Expressive APIs, opt-in `ExperimentalMaterial3ExpressiveApi`), activity-compose 1.13.0, lifecycle 2.11.0, datastore-preferences 1.2.1, `com.google.android.material:material` (only for `MaterialColors.harmonize`). No navigation library and no DI framework.

---

## 0. Map of the shell and the Network → Protocol rename

### 0.1 Runtime structure

```
MainActivity (single Activity, singleTop)
 └─ setContent { AntApp(vm) }                       ui/AntApp.kt
     └─ AntTheme(settings)                          ui/theme/Theme.kt
         └─ LocalActions = AppActions(...)          ui/AppActions.kt (permissions, intents, share/save, snackbar)
             └─ Box(fillMaxSize, bg surface)
                 ├─ Onboarding(vm)                  if !settings.onboardingDone
                 │  └─ else MainShell(vm)
                 │       ├─ HomeScreen(...)         ui/home/Home.kt (kept composed until a page fully covers it)
                 │       │    └─ ToolSearch dialog  ui/home/ToolSearch.kt (local state, not navigation)
                 │       ├─ page layer (clip-reveal container transform) → PageHostContent(vm, shown)   ui/pages/PageHost.kt
                 │       │    └─ PageBody → SettingsScreen / ChangelogScreen / BlockedPage / Dashboard / ToolsPage / tool
                 │       └─ DockLayer → scrim + FloatingDock   ui/home/Dock.kt
                 ├─ UpdateBanner(vm)  (TopCenter)   ui/UpdateBanner.kt
                 ├─ UpdateDialog(vm)  (only after onboarding)
                 └─ Snackbar(toaster) (BottomCenter)
MainViewModel (AndroidViewModel)  nav state, back trail, settings/permissions/blocker StateFlows, updater, ToolsHub
AntApplication  service locator: `open val x by lazy {}` repositories (overridable by the test FakeApp)
```

### 0.2 Concept mapping

| ART concept | Allcast concept | Notes |
|---|---|---|
| `Network` enum (Wifi, Bluetooth, Cellular, Gnss, Nfc, Sdr, WifiBt) | `Protocol` enum (GoogleCast, AirPlay, Miracast, Dlna, Browser) | Drives the accent only. Drop Nfc and WifiBt. |
| Home card = one network | Home card = one **discovered device**. Each device has a `protocol`, plus a "browser" row card | The selection state keys on the device, not the protocol (see §20.1). |
| `NavState(network, page)` | `NavState(device: DeviceKey?, page)` | The accent comes from `device.protocol`. The browser card uses a pseudo-device whose protocol is `Browser`. |
| `Page.Dashboard` / `Page.Tools` (dock tabs) | `Page.Screen` ("Écran") / `Page.Media` ("Médias") | Dock icons: `screen_share` / `photo_library`. |
| `Page.ToolPage(tool, arg)` | `Page.Sub(screen, arg)` with screens Connection, Pin, Session, SessionInfo, Player, Browser, Miracast, AddIp, ConnectionLost, Protected | The dock is hidden, as inside an ART tool. |
| `Tool` enum with `ToolParent` | Sub-screen enum, with a parent for back | Same `parentPage()` idea. |
| `Blocker` per network | Home-level blocker (WifiOff, no Wi-Fi network, LocalNetwork permission) plus optional per-protocol blockers (Miracast unsupported…) | See §3.4 and §11. |
| `ToolsHub` (one controller per tool, VM-owned) | `CastHub` (one controller per protocol + mirror / media / player) | Reuse the "exclusive owner" pattern: one cast session at a time. |

### 0.3 Accent colours (exact hex; `AccentRoles(accent, onAccent, container, onContainer)`)

| ART network → Allcast protocol | Light | Dark | Harmonize base |
|---|---|---|---|
| Wifi → **GoogleCast** (blue) | `#3A5BA9 / #FFFFFF / #DAE2FF / #001946` | `#B1C5FF / #002C71 / #23438F / #DAE2FF` | `0xFF3A5BA9` |
| Bluetooth → **AirPlay** (violet) | `#5E4DB2 / #FFFFFF / #E6DEFF / #1A0063` | `#CBBEFF / #2F1A83 / #46339A / #E6DEFF` | `0xFF5E4DB2` |
| Sdr → **Miracast** (teal) | `#006A6A / #FFFFFF / #9CF1F0 / #002020` | `#80D5D4 / #003737 / #004F4F / #9CF1F0` | `0xFF006A6A` |
| Cellular → **Dlna** (green) | `#2F6A3E / #FFFFFF / #B2F1BA / #00210C` | `#97D5A0 / #003919 / #155129 / #B2F1BA` | `0xFF2F6A3E` |
| Gnss → **Browser** (amber) | `#7F5700 / #FFFFFF / #FFDEA6 / #281800` | `#F8BD49 / #432C00 / #604100 / #FFDEA6` | `0xFF7F5700` |

Other `NetworkColors` fields to keep: `good` `#2F6A3E` (light) / `#97D5A0` (dark), `fair` `#8A5A00` / `#F8BD49`, `poor` `#BA1A1A` / `#FFB4AB`, `shadow` `Color(0x47461423)` (light: #461423 at 28 %) / `Color(0x99000000)` (dark: black at 60 %). These shadows are exactly the spec's card and dock shadow colours.
Drop `gps / galileo / glonass / beidou / qzss` and `constellationColor()`, and the nfc and wifiBt roles.

---

## 1. `MainActivity.kt` (130 lines)

**What it does.** This is the single Activity. It restarts the process on a language change, drives the exit animation of the platform splash screen, goes edge-to-edge, hosts `AntApp(vm)`, routes deep-link extras from notifications, refreshes permissions on resume and attaches NFC.

**Public API**
```kotlin
class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    companion object {
        const val EXTRA_OPEN = "open"
        const val OPEN_FAKE_CELLS = "fakecells"; const val OPEN_WARDRIVING = "wardriving"; const val OPEN_REMOTE_ID = "remoteid"
        const val OPEN_GLASSES = "glasses"; const val OPEN_DRIVE_TEST = "drivetest"
    }
}
internal fun leaveSplashScreen(splash: android.window.SplashScreenView, host: android.view.View)
private const val SPLASH_MAX_WAIT_MS = 1_200L    // longest wait for the icon animation (1 000 ms + margin)
internal const val SPLASH_EXIT_MS = 280L         // fade duration
internal const val SPLASH_ICON_GROWTH = 0.15f    // icon grows 15 % while fading
```

**onCreate, in this order**
1. Locale guard. Labels are built once in the start language: `Greetings.ofThisLaunch` and top-level `val` lists such as `ObPerms`, `AllPermRows` and `Licenses`. So a language change starts a fresh process:
   ```kotlin
   val started = (application as? AntApplication)?.startLocale
   if (started != null && started != resources.configuration.locales[0]) {
       startActivity(Intent.makeRestartActivityTask(componentName)); Runtime.getRuntime().exit(0); return
   }
   ```
2. `runCatching { splashScreen.setOnExitAnimationListener { leaveSplashScreen(it, window.decorView) } }`. This is the platform `Activity.getSplashScreen()` API (31+), not the androidx core-splashscreen library. Failures go to `DebugLog.w("Launch", ...)`.
3. `enableEdgeToEdge()` (no arguments). The system bars follow the *system* night mode, not the app's `ThemeMode`; see §21.2 for the fix to add in Allcast.
4. `setContent { AntApp(vm) }`, then `if (savedInstanceState == null) open(intent)`.

**Deep links.** `onNewIntent` calls `setIntent(intent)` and then `open(intent)` (the manifest has `launchMode="singleTop"`). `open()` maps `getStringExtra(EXTRA_OPEN)` to a `Tool` and calls `vm.navigate { it.copy(network = tool.network, page = Page.ToolPage(tool)) }`.
- Allcast: keep the mechanism and replace the constants. Examples: `OPEN_SESSION = "session"` for the cast notification and the QS tile (spec 04 §5), `OPEN_BROWSER = "browser"`. The target is `NavState(device = current session device, page = Page.Sub(Session))`.

**onResume / onPause.** `vm.refreshPermissions()` (keep: catches grants made in system Settings), then `(application as AntApplication).nfc.attach(this)` / `detach(this)` (drop NFC).

**`leaveSplashScreen`** (keep verbatim; `SplashScreenTest` covers it):
- `remaining = (iconAnimationStart.toEpochMilli() + iconAnimationDuration.toMillis() - System.currentTimeMillis()).coerceIn(0, 1_200)`, or 0 when either value is null.
- `ValueAnimator.ofFloat(0f, 1f)`, duration 280 ms, `AccelerateDecelerateInterpolator`. Each frame sets `splash.alpha = 1f - f`. If the icon is a `SurfaceView` (animated icon), it also sets `icon.alpha = 1f - f`: Android 14 multiplies the alpha on each call, so the icon is given the correct value back. Then `icon.scaleX = scaleY = 1f + 0.15f * f`. A failure cancels the animation.
- `onAnimationEnd` (it also runs after a cancel) calls `splash.remove()`. `host.postDelayed({ exit.start() }, remaining)`; if the start fails, it removes the splash at once.
- Splash theme items (`res/values/themes.xml`, parent `android:Theme.Material.Light.NoActionBar`): `windowSplashScreenBackground=@color/window_bg`, `windowSplashScreenAnimatedIcon=@drawable/splash_icon`, `windowSplashScreenAnimationDuration=1000`, `windowSplashScreenIconBackgroundColor=@color/ic_launcher_bg`, transparent status and navigation bars, `windowLightStatusBar=true`. For Allcast, set `window_bg` to Rose surface `#FFF8F7` and provide a `values-night` variant `#191113`.
- Manifest: `android:enableOnBackInvokedCallback="true"` on `<application>` is **required** for predictive back (§20.3).

---

## 2. `AntApplication.kt` (71 lines)

**What it does.** This is the process-wide service locator and start-up hooks.

```kotlin
open class AntApplication : Application() {
    var startLocale: java.util.Locale? = null; private set      // language the process started in
    open val settings by lazy { SettingsRepository(this) }
    open val permissions by lazy { PermissionsRepository(this) }
    open val history by lazy { HistoryStore(this) }
    open val updater by lazy { com.allnetworktools.update.AppUpdater(this, BuildConfig.VERSION_NAME) }
    // radio-specific: radios, wifi, bluetooth, cell, gnss, tles, towers, sdr, weatherTles, amateurTles, nfc, wifiDirect
}
```
`open` everywhere, so tests use `class FakeApp : AntApplication() { override val permissions by lazy { fakePermissions() } ... }` with `@Config(application = FakeApp::class)` under Robolectric (sdk 35, qualifiers "fr"). Keep this pattern.

**onCreate**
- `Res.context = this`. This is the non-composable string lookup used by `S(id, args)` / `P(id, count, args)` in `util/Strings.kt`. It lets labels be built outside composition and in the data layer; JVM tests read a strings file named by `-Dant.strings`. Keep it.
- `DebugLog.init(this)`: rotating journal in `filesDir/debug/journal.log` plus `journal.old.log`, 50 MB maximum, crash handler, logcat capture, IP and MAC redaction. Keep it; the Settings debug-log tile depends on it.
- `TxSettings.init(this)` (SDR transmit): **drop**.
- Deletes old notification channels `tracker_guard`, `tracker_alerts`, `ble_spam_guard`, `ble_spam_alerts`: **drop**.
- `registerActivityLifecycleCallbacks` writes each lifecycle event to `DebugLog.d("Lifecycle", ...)`: keep (optional).
- `startLocale = resources.configuration.locales[0]`: keep.
- WiGLE token sealing on `Dispatchers.IO`: **drop**.
- `onTrimMemory` / `onLowMemory` log a warning: keep.

**Allcast port.** Rename to `AllcastApplication`. Keep `settings`, `permissions` and `updater` (`AppUpdater(this, BuildConfig.VERSION_NAME, repo = "<owner>/Allcast")`). Add:
- `network` (Wi-Fi on/off, SSID, on-Wi-Fi)
- `discovery` (mDNS `_googlecast._tcp`, `_airplay._tcp`, SSDP for DLNA, plus manual IP)
- `devices` (saved devices, favourites, renames, last used)
- per-protocol senders (`googleCast`, `airplay`, `dlna`, `browser` local server)
- `mirror` (MediaProjection encoder)
- `media` (MediaStore)

Drop `history` (§19).

---

## 3. `MainViewModel.kt` (425 lines)

### 3.1 Types declared here
```kotlin
enum class Blocker { NoHardware, WifiOff, BluetoothOff, NearbyPermission, Airplane, PhonePermission, NoSim, LocationPermission, LocationOff, SdrMissing, NfcOff;
    /** Missing USB hardware: the network can still be browsed, only its tools refuse to start. */
    val soft: Boolean get() = this == SdrMissing }
sealed interface Page { data object Home; data object Dashboard; data object Tools; data class ToolPage(val tool: Tool, val arg: String? = null); data object Settings; data object Changelog }
data class NavState(val network: Network? = null, val page: Page = Page.Home)
data class WifiUi(...); data class RoamEvent(...); data class CellUi(...)       // radio: drop
private fun tickerFlow(periodMs: Long): Flow<Long>                                // radio polling: drop
private fun <T> Flow<T>.sampledHistory(rate: Flow<Long>, capacity: Int, value: (T) -> Float?): Flow<List<Float>>
```
`sampledHistory` samples the latest upstream value every `rate` ms into a sliding window of `capacity`. It can be reused for a bitrate sparkline on Session-infos; otherwise drop it.

### 3.2 State exposure
- `private val sharing = SharingStarted.WhileSubscribed(5_000)`. This is the standard for live sources: they stop 5 s after the last collector.
- `val settings: StateFlow<AppSettings?> = g.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)`. The **null initial value** is deliberate: `AntApp` returns early while it is null, so defaults never flash (for example, onboarding never shows for one frame).
- `val permissions: StateFlow<PermissionSnapshot> = g.permissions.state`; `fun refreshPermissions() = g.permissions.refresh()`.
- `wifiEnabled`, `bluetoothEnabled`, `airplane`, `onWifi`, `onMobileData`, `locationEnabled` are `stateIn(viewModelScope, sharing, <optimistic default>)`. Allcast keeps `wifiEnabled` (default true) and `onWifi`, and adds `ssid: StateFlow<String?>`.
- `val updater get() = g.updater`; `val history get() = g.history`; `val tools = ToolsHub(g, viewModelScope)`.
- `fun updateSettings(block: suspend SettingsRepository.() -> Unit)` logs, then runs `viewModelScope.launch { g.settings.block() }`. This is the **only** write path for settings, used as `vm.updateSettings { setTheme(it) }`.
- `fun markAsked(group: PermGroup) = updateSettings { markAsked(group.name) }`.

### 3.3 Navigation (no navigation library)
```kotlin
private val _nav = MutableStateFlow(NavState()); val nav: StateFlow<NavState> = _nav.asStateFlow()
/** Pages visited inside the open network, so "back" returns to the previous screen. */
private val trail = ArrayDeque<Page>()

fun navigate(block: (NavState) -> NavState) {
    val old = _nav.value; val new = block(old)
    when {
        new.network != old.network || new.page == Page.Home || old.page == Page.Home || old.page == Page.Settings ||
            new.page == Page.Settings || new.page == Page.Changelog -> trail.clear()
        new.page != old.page -> {
            val i = trail.indexOf(new.page)
            // Coming back to a page already in the trail: drop what was opened after it.
            if (i >= 0) while (trail.size > i) trail.removeLast() else trail.addLast(old.page)
            while (trail.size > 30) trail.removeFirst()
        }
    }
    _nav.value = new
}
fun backTarget(fallback: Page): Page = trail.lastOrNull() ?: fallback
fun back(fallback: Page) {
    val prev = trail.removeLastOrNull()
    _nav.value = _nav.value.copy(page = prev ?: fallback)
    if (prev == null && fallback == Page.Home) trail.clear()
}
```
Semantics:
- The trail only records moves *inside* one open network.
- Changing network, going to or leaving Home, and entering or leaving Settings/Changelog all reset it.
- Re-visiting a page truncates the loop, so A→B→A does not build A,B,A.
- The trail is capped at 30 entries.
- The callers' `fallback` is `parentPage(page)` (see §4.2).
- `NavState` lives only in the VM: it survives rotation but **not process death**. Allcast may persist `device` and `page` with `SavedStateHandle` (optional).

Tests (`NavAndDirectionTest`): `backReturnsToThePreviousScreen`, `toolBackStepsRunBeforeThePage`, `revisitingAPageDoesNotLoop`. Port them with Allcast pages.

### 3.4 Availability (`blockers`) and `whenAvailable`
```kotlin
val blockers: StateFlow<Map<Network, Blocker?>> = combine(combine(permissions, wifiEnabled, bluetoothEnabled, airplane, locationEnabled, ::CoreAvail), sdrDevice, nfcEnabled) { ... mapOf(Network.Wifi to when { !g.radios.hasWifi -> NoHardware; !wifi -> WifiOff; else -> null }, ...) }
    .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())
private fun <T> whenAvailable(network: Network, off: T, source: () -> Flow<T>): Flow<T> =
    blockers.map { it[network] == null && it.isNotEmpty() }.distinctUntilChanged()
        .flatMapLatest { ok -> if (ok) source().catch { emit(off) } else flowOf(off) }
```
`whenAvailable` is the key pattern. A repository flow runs only while its network is unblocked; errors become the `off` value. For Allcast, wrap the discovery flows: `whenAvailable(Protocol.GoogleCast, emptyList()) { g.discovery.cast() }`, and so on.

Allcast blockers (proposed):
- `WifiOff`: Etat-wifi. Action `Settings.Panel.ACTION_WIFI`, secondary `ACTION_WIFI_SETTINGS`.
- `NoWifiNetwork`: Wi-Fi on but not associated.
- `LocalNetworkPermission`: Android 17+ `ACCESS_LOCAL_NETWORK`.
- `NoHardware`: Miracast when the device has no Wi-Fi Display (Smart View) support.

Most are home-wide, not per card (see §7.6).

### 3.5 Radio-specific parts to drop
`wifiLive`, `wifi`, `roams`, `_channelMove` / `channelMove`, `setChannelMoveForTest`, `setRoamsForTest`, `trackRoam`, `wifiScan`, `wifiThrottledUntil`, `wifiGlance`, `startWifiScan`, `bluetooth`, `bleLowLatency`, `bleRestarts`, `setBleLowLatency`, `forgetBluetooth`, `restartBleScan`, `ble`, `cellLive`, `cell`, `sims`, `gnss`, `lastKnownLocation`, `gnssRaw`, `gnssCapabilities`, `gnssNav`, `wifiDirect`, `operatorPlmns`, `positions`, `sdrDevice`, `nfcEnabled`, `nfcCaps`, `stopSdr()` and the `init` that stops the SDR when leaving its network.

In Allcast a cast session must **survive** navigation, so do not port the "stop when leaving" init. Optionally pause fast discovery when not on Home.

### 3.6 init blocks
1. A debug logger collects `nav`, `blockers`, `permissions` and each radio flow into `DebugLog.i(...)`. Keep it for `nav`, `blockers`, `permissions` and `settings`.
2. SDR stop: drop.
3. Launch update check, **at every launch**:
   ```kotlin
   viewModelScope.launch {
       // At every launch: a newer GitHub release is offered in a window with its notes. A launch while offline stays silent.
       runCatching { g.updater.check(autoInstall = false, force = true) }
       g.updater.forgetFailedCheck()
   }
   viewModelScope.launch { g.history.purgeLegacyFiles() }   // drop
   ```

---

## 4. `ui/AntApp.kt` (360 lines): root composable, shell, container transform, dock layer, snackbar

### 4.1 `@Composable fun AntApp(vm: MainViewModel)`
```kotlin
val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
SideEffect { SoundCues.enabled = settings.soundCues }                // drop (radio sound cues)
AntTheme(settings) {
    val toaster = remember { Toaster() }
    val actions = rememberAppActions(vm, toaster)
    CompositionLocalProvider(LocalActions provides actions) {
        Box(Modifier.fillMaxSize().background(cs.surface)) {
            if (!settings.onboardingDone) Onboarding(vm, onDone = { vm.updateSettings { setOnboardingDone() } }) else MainShell(vm)
            UpdateBanner(vm, Modifier.align(Alignment.TopCenter))
            if (settings.onboardingDone) UpdateDialog(vm)
            val inTool = vm.nav.collectAsStateWithLifecycle().value.page is Page.ToolPage
            Snackbar(toaster, inTool, Modifier.align(Alignment.BottomCenter))
        }
    }
}
```
Onboarding is a plain boolean **gate**, not a route. `UpdateBanner` shows over onboarding too; `UpdateDialog` waits until onboarding is done.

### 4.2 `private fun parentPage(page: Page): Page`
- `ToolPage`: special case first. `CellDetail` with an arg other than `"serving"` goes to `ToolPage(Neighbors)`. Otherwise `tool.parent`: `ToolParent.Tools → Page.Tools`, `ToolParent.Dashboard → Page.Dashboard`, `ToolParent.Other(t) → ToolPage(t)`.
- `Changelog → Settings`.
- Anything else → `Home`.

Allcast:
- `Sub(Connection | Pin | Session | Miracast | Browser) → Screen`
- `Sub(SessionInfo) → Sub(Session)`
- `Sub(Player) → Media`
- `Sub(AddIp) → Settings` (the spec's Ajout-IP back goes to Réglages)
- `Changelog → Settings`
- else → `Home`

### 4.3 `private fun MainShell(vm)`: selection, keep-awake, container transform, back
State:
```kotlin
val nav by vm.nav.collectAsStateWithLifecycle()
val haptics = AntTheme.haptics
val cardBounds = remember { mutableStateMapOf<Network, Rect>() }   // root-coordinates of each home card (filled by HomeScreen)
var settingsBounds by remember { mutableStateOf(Rect.Zero) }       // gear button bounds (recorded but no longer used for growth)
val pageOpen = nav.page != Page.Home
val keepAwake = AntTheme.settings.keepAwake && pageOpen
DisposableEffect(keepAwake) { view.keepScreenOn = keepAwake; onDispose { view.keepScreenOn = false } }  // view = LocalView.current
```
- Allcast keep-awake: the setting is "Écran toujours allumé · Pendant une diffusion", so use `settings.keepAwake && sessionActive`, not `pageOpen`.

`fun select(n)`. The first tap selects; a second tap on the selected card, while on Home, opens its page:
```kotlin
val s = vm.nav.value
if (s.network == n && s.page == Page.Home) { haptics.confirm(); vm.navigate { it.copy(page = Page.Dashboard) } }
else { if (s.network != null && s.network != n) haptics.segment() else haptics.tick(); vm.navigate { it.copy(network = n) } }
```
In Allcast, the second tap on the selected card goes to `Page.Screen`. The spec's express button "Dupliquer l’écran" goes to `Sub(Connection)`. In ART, dimmed cards stay clickable and switch the selection. The spec draws them non-interactive; prefer ART's behaviour, because it is friendlier.

**Container transform state** (all `Animatable`):
```kotlin
val progress = remember { Animatable(0f) }      // 0 = card, 1 = full screen
val contentAlpha = remember { Animatable(0f) }  // page content fade
val back = remember { Animatable(0f) }          // predictive-back progress 0..1
var shown by remember { mutableStateOf<NavState?>(null) }   // what the page layer renders (lags nav on close)
LaunchedEffect(pageOpen) {
    if (pageOpen) {
        // Opened again while still closing: it grows back from where it is, not from the card in one jump.
        val closing = shown != null && progress.value > 0f
        shown = nav; back.snapTo(0f)
        if (!closing) { progress.snapTo(0f); contentAlpha.snapTo(0f) }
        haptics.confirm()
        launch { contentAlpha.animateTo(1f, tween(300, if (closing) 0 else 120, Motion.Emphasized)) }
        progress.animateTo(1f, tween(520, easing = Motion.Emphasized))
    } else if (shown != null) {
        // After a predictive back the page keeps the size the gesture left it at while it shrinks into its card.
        launch { contentAlpha.animateTo(0f, tween(120)) }
        progress.animateTo(0f, tween(380, easing = Motion.EmphasizedAccelerate))
        back.snapTo(0f); shown = null
    }
}
LaunchedEffect(nav) { if (pageOpen) shown = nav }   // page-to-page moves update the layer without re-running the transform
fun closePage() = vm.navigate { it.copy(page = Page.Home) }   // keeps `network`: the card stays selected after closing
```
Note: `select()` and this effect both call `haptics.confirm()`, so opening from a card buzzes twice. Fire it only in the effect when porting.

**Back handling** (two handlers, mutually exclusive):
```kotlin
val toolBack = remember { ToolBackStack() }
val toolSteps = toolBack.entries.isNotEmpty()
val closesToHome = pageOpen && !toolSteps && vm.backTarget(parentPage(nav.page)) == Page.Home
PredictiveBackHandler(enabled = closesToHome) { events ->
    var buzzed = false
    try {
        events.collect { e -> back.snapTo(e.progress); if (!buzzed && e.progress > 0.3f) { buzzed = true; haptics.threshold() } }
        closePage()
    } catch (e: CancellationException) { scope.launch { back.animateTo(0f, Motion.standard()) }; throw e }
}
BackHandler(enabled = !closesToHome && (pageOpen || nav.network != null)) {
    when {
        pageOpen && toolBack.pop() -> Unit                      // a tool's own sub-step first
        pageOpen -> vm.back(parentPage(nav.page))               // previous page in trail, else parent
        else -> vm.navigate { it.copy(network = null) }         // on Home with a selection: deselect
    }
}
```
Predictive back is wired **only** for the back that closes the page into its card. Back between pages, or inside a tool, is a plain `BackHandler`. With nothing selected on Home, no handler is enabled, so the system handles back (back-to-home animation).

**Layout**
```kotlin
var rootSize by remember { mutableStateOf(IntSize.Zero) }
Box(Modifier.fillMaxSize().onSizeChanged { rootSize = it }) {
    val homeVisible = shown == null || progress.value < 1f || back.value > 0f || progress.isRunning
    if (homeVisible) HomeScreen(data = HomeData(blockers = vm.blockers...), selected = nav.network, cardBounds = cardBounds,
        onSettingsBounds = { settingsBounds = it }, onCard = ::select, onPair = {...WifiBt...},
        onBlockerAction = actions::resolve, onDeselect = { vm.navigate { it.copy(network = null) } },
        onSettings = { vm.navigate { it.copy(network = null, page = Page.Settings) } },
        onOpenTool = { n, t -> vm.navigate { it.copy(network = n, page = Page.ToolPage(t)) } })
    shown?.let { s -> /* page layer, see 4.4 */ }
    DockLayer(vm, nav, Modifier.align(Alignment.BottomCenter), onClose = ::closePage)
}
```
- Home **leaves composition** while a page fully covers it, to save work.
- **Gotcha for Allcast:** `rememberScrollState()` lives inside `HomeScreen`, so the home scroll position is lost when Home leaves composition. On close, the cards lay out at scroll 0 and `cardBounds` updates, so the page shrinks toward the wrong place if the user had scrolled. ART's 6 cards hardly scroll. Allcast can list many devices, so **hoist the `ScrollState` (or `LazyListState`) into `MainShell`** and pass it down.
- Opening a search hit (`onOpenTool`) grows the page out of that network's card, underneath the closing dialog.
- Settings is opened with `network = null`, so the selection is cleared.

### 4.4 The container transform (custom clip-reveal, no shared elements)
It does **not** use `SharedTransitionLayout`, `sharedBounds` or `AnimatedContent`. The page is laid out **full-screen from the first frame**. A `graphicsLayer` clips it to a rounded rect that is interpolated from the card's root bounds to the full screen. The background is lerped from the card's container colour to `surface`, and the content fades in late. Card content and page content are never morphed; the card is simply covered.
```kotlin
val net = s.network ?: Network.Wifi
val isSettings = s.page == Page.Settings || s.page == Page.Changelog
val origin = (if (isSettings) settingsBounds else cardBounds[net])?.takeIf { it != Rect.Zero } ?: Rect(0f, 0f, rootW, rootH)
val full = Rect(0f, 0f, rootW, rootH)
val p = progress.value; val b = back.value
val cornerPx = with(density) { (if (isSettings) 24.dp else 28.dp).toPx() }    // effectively 28 dp (the 24 dp branch is unused)
// A network card grows into its page; the settings slide in from the right instead of swelling out of the small gear button.
val rect = if (isSettings) full else lerpRect(origin, full, p)
val radius = if (isSettings) 28.dp.toPx() * b else maxOf(cornerPx * (1f - p), 28.dp.toPx() * b)
val startBg = if (isSettings) cs.surface else AntTheme.net[net].container
ProvideAccent(net) {
    Box(Modifier.fillMaxSize()
        .graphicsLayer {
            val sc = 1f - 0.1f * b; scaleX = sc; scaleY = sc                         // predictive back: shrink to 90 %, about the centre
            if (isSettings) { translationX = (1f - p) * size.width * 0.25f; alpha = p }  // settings: slide 25 % from the right + fade
            clip = true; shape = RoundRectShape(rect, radius)
        }
        .background(lerp(startBg, cs.surface, p))) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = contentAlpha.value }) {
            CompositionLocalProvider(LocalToolBack provides toolBack) {
                PageHostContent(vm, s, onBack = { if (!toolBack.pop()) vm.back(parentPage(s.page)) })
            }
        }
    }
}
```
Helpers (private, keep verbatim):
```kotlin
private fun lerpRect(a: Rect, b: Rect, t: Float) = Rect(lerp(a.left, b.left, t), lerp(a.top, b.top, t), lerp(a.right, b.right, t), lerp(a.bottom, b.bottom, t))
/** Clip to an absolute rounded rect inside the layer's bounds. */
private class RoundRectShape(private val rect: Rect, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = Outline.Rounded(RoundRect(rect, CornerRadius(radius)))
}
```
Timing summary:
- Open: clip and colour use `tween(520, Emphasized)`; content alpha uses `tween(300, delay 120, Emphasized)`; one `confirm` haptic.
- Close: content alpha uses `tween(120)`; clip uses `tween(380, EmphasizedAccelerate)`.
- Re-open during a close continues from the current progress.

Allcast:
- Key `cardBounds` by **device key**, and include the browser row card.
- `startBg = AllcastTheme.protocols[device.protocol].container`.
- `ProvideAccent(device.protocol)`.
- Settings and Changelog keep the slide-in.

### 4.5 `private fun DockLayer(vm, nav, modifier, onClose)`
```kotlin
// Hidden inside a tool, on every network: the tool gets the whole screen, and the dock comes back once it is closed.
val visible = nav.network != null && nav.page != Page.Settings && nav.page != Page.Changelog && nav.page !is Page.ToolPage
var lastNet by remember { mutableStateOf(nav.network ?: Network.Wifi) }; if (nav.network != null) lastNet = nav.network   // colours while leaving
val hidden = with(density) { 180.dp.toPx() }
val offset = remember { Animatable(hidden) }
LaunchedEffect(visible) {
    if (visible) offset.animateTo(0f, spring(0.6f, 500f))                         // = Motion.bouncy()
    else offset.animateTo(hidden, tween(350, easing = Motion.EmphasizedAccelerate))
}
if (!visible && offset.value >= hidden) return
// The page fades out under the dock instead of running into it; it leaves with the dock. It takes no touches.
Box(modifier.fillMaxWidth().height(150.dp).graphicsLayer { translationY = offset.value * 0.8f }
    .background(Brush.verticalGradient(listOf(Color.Transparent, cs.background.copy(alpha = 0.92f), cs.background))))
ProvideAccent(lastNet) {
    FloatingDock(network = lastNet, page = nav.page,
        onTab = { tab -> vm.navigate { it.copy(page = when (tab) { DockTab.Dashboard -> Page.Dashboard; DockTab.Tools -> Page.Tools }) } },
        onHome = { haptics.tick(); if (nav.page == Page.Home) vm.navigate { it.copy(network = null) } else onClose() },
        modifier = modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(bottom = 28.dp).graphicsLayer { translationY = offset.value })
}
```
- The dock is visible **on Home whenever a card is selected**. That is the spec's "Accueil-selection" state: its leading icon is `close` and it deselects. It stays visible on the Dashboard and Tools pages, where the icon is `grid_view` and closes the page.
- The scrim matches the spec exactly: 150 dp, transparent → background at 92 % → background. Note that both the scrim and the dock receive the same `modifier` (aligned BottomCenter).
- Allcast:
  - Visible when `device != null && page in {Home, Screen, Media}` and on `Sub(Miracast)` (spec 03 shows the dock there).
  - Hidden on other `Sub` pages, Settings and Changelog.
  - Tab mapping: `Screen` and `Media`.
- The spec says the dock sits "bottom 44 dp" from the frame. ART uses 28 dp above the navigation-bar inset; keep ART's value.

### 4.6 `private fun Snackbar(toaster: Toaster, inTool: Boolean, modifier: Modifier)`
- `y = Animatable(1f)`.
- `LaunchedEffect(serial, msg)`: when there is a message, set `text = msg`, run `y.animateTo(0f, Motion.standard())`, wait `delay(2400)`, then `toaster.dismiss(serial)`. Otherwise run `y.animateTo(1f, tween(200, easing = Motion.Emphasized))`.
- Return when `y >= 1 && msg == null`.
- Row:
  - `windowInsetsPadding(navigationBars).padding(start = 16.dp, end = 16.dp, bottom = if (inTool) 24.dp else 108.dp)`. The 108 dp clears the dock.
  - `.fillMaxWidth().graphicsLayer { translationY = y * 20.dp.toPx(); alpha = 1f - y }.clip(RoundedCornerShape(8.dp)).background(cs.inverseSurface)`
  - `.clickable(enabled = msg != null) { toaster.dismiss(serial) }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp)`
- Text: `Modifier.weight(1f)`, `rf(14, 20)`, `inverseOnSurface`. Action: `S(R.string.snackbar_ok)` ("OK"), `Modifier.padding(start = 12.dp)`, `rf(14, 20, 600)`, `inversePrimary`.
- Allcast: `inTool` becomes "dock hidden" (`page is Page.Sub`).

---

## 5. `ui/AppActions.kt` (212 lines): side effects reachable from any composable

```kotlin
/** Snackbar message holder (inverse surface, bottom, 2.4 s). */
class Toaster {
    var message by mutableStateOf<String?>(null); private set
    var serial by mutableStateOf(0); private set
    fun show(text: String) { message = text; serial++ }
    fun dismiss(forSerial: Int) { if (serial == forSerial) message = null }
}
class AppActions(private val context: Context, private val vm: MainViewModel, val toaster: Toaster,
                 private val requestPermissions: (Array<String>) -> Unit, private val createFile: (SaveRequest) -> Unit = {}) {
    fun toast(text: String)
    fun openAppSettings()                                  // ACTION_APPLICATION_DETAILS_SETTINGS, package:<pkg>
    fun isPermanentlyDenied(group: PermGroup): Boolean
    fun request(group: PermGroup)
    fun openWifiPanel()        // Settings.Panel.ACTION_WIFI       (keep: Etat-wifi primary)
    fun openWifiSettings()     // Settings.ACTION_WIFI_SETTINGS    (keep: Etat-wifi secondary)
    fun openBluetoothSettings(); fun openAirplaneSettings(); fun openLocationSettings(); fun openNfcSettings(); fun openNetworkSettings()  // drop
    fun enableBluetooth()                                  // drop
    fun share(title: String, text: String)                 // ACTION_SEND text/plain via chooser
    fun shareFile(title: String, file: java.io.File, mime: String = "text/plain")   // FileProvider "<pkg>.files", FLAG_GRANT_READ_URI_PERMISSION
    fun saveFile(fileName: String, mime: String, content: () -> ByteArray)
    fun saveStream(fileName: String, mime: String, write: (java.io.OutputStream) -> Unit)  // CSV guarded by util/Csv.Guard
    internal fun onFileChosen(uri: Uri?)                   // writes on Dispatchers.IO, toasts file_saved / could_not_write_the_file
    fun openUrl(url: String)                               // only http/https/geo are opened; anything else is copied
    fun copy(label: String, text: String)                  // clipboard + toast S(R.string.copied, label)
    fun resolve(blocker: Blocker)                          // primary action for a blocked network
}
data class SaveRequest(val fileName: String, val mime: String)
private class CreateFile : ActivityResultContract<SaveRequest, Uri?>()   // ACTION_CREATE_DOCUMENT, CATEGORY_OPENABLE, setType(mime), EXTRA_TITLE
val LocalActions = staticCompositionLocalOf<AppActions> { error("AppActions not provided") }
@Composable fun rememberAppActions(vm: MainViewModel, toaster: Toaster): AppActions
```
Key logic:
```kotlin
private fun launch(intent: Intent) { runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    .onFailure { toast(S(R.string.screen_unavailable_on_this_device)) } }
/** True if Android will no longer show the dialog for this group (denied twice or "don't ask again"). */
fun isPermanentlyDenied(group: PermGroup): Boolean {
    val act = activity() ?: return false                   // unwraps ContextWrapper chain to the Activity
    val asked = group.name in (vm.settings.value?.askedPermissions ?: emptySet())
    val missing = group.permissions.filter { ContextCompat.checkSelfPermission(context, it) != PERMISSION_GRANTED }
    return asked && missing.isNotEmpty() && missing.none { ActivityCompat.shouldShowRequestPermissionRationale(act, it) }
}
fun request(group: PermGroup) { when {
    group.permissions.isEmpty() -> vm.refreshPermissions()                            // nothing to ask on this API level
    isPermanentlyDenied(group) -> { openAppSettings(); toast(S(R.string.allow_access_in_android_settings_permissions)) }
    else -> { vm.markAsked(group); requestPermissions(group.permissions.toTypedArray()) }
} }
@Composable fun rememberAppActions(vm, toaster): AppActions {
    val context = LocalContext.current; val vmState by rememberUpdatedState(vm)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vmState.refreshPermissions() }
    val holder = remember { arrayOfNulls<AppActions>(1) }   // lets the saver callback reach the instance created below
    val saver = rememberLauncherForActivityResult(CreateFile()) { holder[0]?.onFileChosen(it) }
    return remember(context, vm, toaster) { AppActions(context, vm, toaster, { launcher.launch(it) }, { saver.launch(it) }).also { holder[0] = it } }
}
```
"Permanently denied" relies on the persisted `asked_permissions` set (§17), because `shouldShowRequestPermissionRationale` is also false *before* the first request.

Allcast additions:
- **MediaProjection consent launcher**: `ActivityResultContracts.StartActivityForResult()` with `MediaProjectionManager.createScreenCaptureIntent()` (on 34+ optionally `MediaProjectionConfig.createConfigForDefaultDisplay()`). Store the result for the mirror service.
- Photo or media access via MediaStore or `PickMultipleVisualMedia`.
- `openCastSettings()`: `Intent("android.settings.CAST_SETTINGS")`, falling back to `ACTION_WIRELESS_SETTINGS` (Miracast or Smart View redirect).
- `openNotificationSettings()` (`Settings.ACTION_APP_NOTIFICATION_SETTINGS` with `EXTRA_APP_PACKAGE`).
- `resolve()`: `WifiOff → openWifiPanel()`, `NoWifiNetwork → openWifiSettings()`, `LocalNetworkPermission → request(PermGroup.LocalNetwork)`, `NoHardware → Unit`.

Keep `shareFile` (debug log), `saveStream` (debug-log save; drop the CSV guard unless CSV is exported), `openUrl`, `copy` (copy the browser URL / IP) and `Toaster`.

---

## 6. `ui/UpdateBanner.kt` (196 lines) and `update/AppUpdater.kt` (321 lines): in-app update, end to end

### 6.1 Flow
1. **Trigger.**
   - At every launch, `MainViewModel.init` calls `updater.check(autoInstall = false, force = true)` and then `forgetFailedCheck()`, so an offline launch stays silent.
   - Settings has a manual "check again" button (same call) and a tap on the row that calls `reoffer()`.
2. **API call** (`check`):
   - It bails out if the state is Checking, Downloading or Installing, or, without `force`, if the last check was less than `CheckEveryMs = 6 * 3_600_000L` ago (SharedPreferences `"updates"`, key `"last_check"`).
   - Sets the state to `Checking`.
   - `GET https://api.github.com/repos/$repo/releases/latest`, `connectTimeout = 8000`, `readTimeout = 8000`, headers `Accept: application/vnd.github+json` and `User-Agent: AllRadioTools/$currentVersion`.
   - 404 → null (no release yet); 200 → `parse(body)`; anything else throws `IOException(S(R.string.github_answered, code))`.
   - On an exception the state becomes `Failed(S(R.string.check_failed, msg))` with `info = null`. Otherwise it saves `last_check`, sets `_latest.value = info`, and moves to `UpToDate(now)` or `Available(info)`. With `autoInstall` it goes straight to `Downloading` and `downloadAndInstall`.
3. **Parse** (`parse(json): UpdateInfo?`):
   - Null for `draft` or `prerelease`.
   - Takes the first asset whose name ends with `.apk` (case-insensitive).
   - **Origin check:** `browser_download_url` must start with `https://github.com/$repo/releases/download/`.
   - `sha256` comes from the asset's `digest` when it starts with `"sha256:"`.
   - `notes = localizedNotes(body)`, `version = tag.removePrefix("v")`.
   - `.takeIf { isNewerVersion(tag, currentVersion) }`.
4. **Version compare**:
   ```kotlin
   /** Compares dotted versions ("0.10" > "0.9"); a leading "v" and any suffix after "-" are ignored. */
   fun isNewerVersion(remote: String, local: String): Boolean {
       fun parts(v: String) = v.trim().removePrefix("v").removePrefix("V").substringBefore('-').split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
       val a = parts(remote); val b = parts(local)
       for (i in 0 until maxOf(a.size, b.size)) { val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }; if (x != y) return x > y }
       return false
   }
   ```
5. **Offer.** `UpdateDialog` (below) shows `Available(info)` with the notes. "Later" calls `postpone()`, which sets the state to Idle (`_latest` is kept, so Settings still says "Version X available" and a tap calls `reoffer()`).
6. **Download** (`downloadAndInstall(info)`):
   - Runs on `Dispatchers.IO`. It recreates `cacheDir/updates/` (`deleteRecursively(); mkdirs()`) and writes `AllRadioTools-${info.tag}.apk` there.
   - `connectTimeout = 10_000`, `readTimeout = 20_000`, same User-Agent, 64 KiB buffer.
   - SHA-256 is computed while streaming. The total is `contentLengthLong`, or `info.sizeBytes` when that is missing.
   - Progress is emitted as `Downloading(info, done/total)` at most every 100 ms (`System.nanoTime()` gate).
   - Aborts above `MaxApkBytes = 400L * 1024 * 1024`.
   - On a digest mismatch it deletes the file and throws (the message is `R.string.wrong_sha_256_fingerprint_file_corrupt`, reused for the oversize case too).
   - Any exception gives `Failed(S(R.string.download_failed, msg), info)`, which can be retried.
   - Then `pending = file to info` and `install()`.
7. **Install permission.**
   - `canInstall() = packageManager.canRequestPackageInstalls()`, which needs `<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES"/>`.
   - If the app cannot install, the state is `NeedsPermission(info)`. The banner button calls `openInstallPermissionSettings()`: `Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$pkg"))` with `FLAG_ACTIVITY_NEW_TASK`.
   - When the activity resumes, `UpdateBanner`'s lifecycle observer calls `install()` again if the state is `NeedsPermission` and `canInstall()` is now true.
8. **Install, using `PackageInstaller` and *not* an `ACTION_VIEW` + FileProvider intent**:
   ```kotlin
   val installer = context.packageManager.packageInstaller
   val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
       setAppPackageName(context.packageName)
       if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
   }
   val id = installer.createSession(params)
   installer.openSession(id).use { session ->
       file.inputStream().use { input -> session.openWrite("update.apk", 0, file.length()).use { out -> input.copyTo(out); session.fsync(out) } }
       val intent = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
       val pi = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)  // MUTABLE: installer adds extras
       session.commit(pi.intentSender)
   }
   ```
   The state is `Installing(info)` before this runs; an exception gives `Failed(S(R.string.installation_failed, msg), info)`.
9. **Result receiver.** It is declared `<receiver android:name=".update.InstallResultReceiver" android:exported="false" />`:
   ```kotlin
   class InstallResultReceiver : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) {
       val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
       val app = context.applicationContext as? AntApplication ?: return
       if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {   // system confirmation dialog
           val confirm = if (SDK >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else intent.getParcelableExtra(Intent.EXTRA_INTENT)
           confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }; return
       }
       app.updater.onInstallStatus(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
   } }
   ```
   `onInstallStatus` maps the status:
   - `SUCCESS → Idle` (the process is replaced)
   - `FAILURE_ABORTED → Failed(installation_cancelled)`
   - `FAILURE_CONFLICT` or `FAILURE_INCOMPATIBLE → Failed(signature_differs_from_the_installed_version)`
   - `FAILURE_STORAGE → Failed(not_enough_storage)`
   - anything else → `Failed(message ?: installation_failed_code)`
10. **FileProvider** is **not** part of the update path. It exists only for sharing the debug log:
    - authority `${applicationId}.files`, `exported=false`, `grantUriPermissions=true`
    - `res/xml/file_paths.xml`: `<cache-path name="share" path="share/" />`
    - `DebugLog.shareCopy(context)` writes `cacheDir/share/all-radio-tools-debug-<stamp>.log`, and `AppActions.shareFile` shares it.
    - The APK goes in `cacheDir/updates/`, which no provider exposes, and that is fine because PackageInstaller reads it directly.
11. **Changelog display.** `releases()`:
    - `GET https://api.github.com/repos/$repo/releases?per_page=50`, same headers and timeouts, non-200 throws.
    - `parseReleases` keeps non-draft, non-prerelease entries as `ReleaseNote(tag_name, published_at, localizedNotes(body))`, sorted newest first with `isNewerVersion`.
12. **Localized notes.** One release body holds every language:
    ```kotlin
    private val NotesBlock = Regex("""<!--\s*([A-Za-z]{2,3}(?:-[A-Za-z0-9]+)?)[ \t]*\r?\n(.*?)-->""", RegexOption.DOT_MATCHES_ALL)
    /** Release body in English, each translation hidden in an HTML comment: `<!-- fr` on its own line, the notes, then `-->`. */
    fun localizedNotes(body: String, language: String = Locale.getDefault().language): String {
        NotesBlock.findAll(body).firstOrNull { it.groupValues[1].substringBefore('-').equals(language, true) }?.let { return it.groupValues[2].trim() }
        return body.replace(NotesBlock, "").trim()
    }
    ```
13. **Publishing side** (`.github/workflows/release.yml`):
    - The workflow runs on a `v*` tag, or when `.github/release-version` changes (its content is the tag).
    - It requires `.github/release-notes/<tag>.md`.
    - It builds `assembleRelease`, signed with the secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`.
    - It attaches `AllRadioTools-<tag>.apk` and publishes with `softprops/action-gh-release@v2` (`body_path` = the notes, `make_latest: true`).
    - Release-notes format (from ART's CLAUDE.md): English sections `### ✨ New`, `### 🐛 Bug fixes`, `### 🧰 Other`, then `<!-- fr` with `### ✨ Nouveautés`, `### 🐛 Résolutions de bugs`, `### 🧰 Autres` and `-->`. Every bullet starts with one emoji; nested bullets use `  - `.

**State machine**
```kotlin
data class UpdateInfo(val version: String, val tag: String, val notes: String, val apkUrl: String, val sizeBytes: Long, val sha256: String?)
data class ReleaseNote(val tag: String, val publishedAt: String, val notes: String)
sealed interface UpdateState { Idle; Checking; UpToDate(checkedAtMs: Long); Available(info); Downloading(info, progress: Float);
    NeedsPermission(info); Installing(info); Failed(message: String, info: UpdateInfo? = null) }
open class AppUpdater(context: Context, currentVersion: String, repo: String = "ToftMalone/All-Radio-Tools") {
    open val state: StateFlow<UpdateState>; open val latest: StateFlow<UpdateInfo?>; val lastCheckMs: Long
    fun parse(json: String): UpdateInfo?; fun parseReleases(json: String): List<ReleaseNote>
    open suspend fun releases(): List<ReleaseNote>; open suspend fun check(autoInstall: Boolean, force: Boolean = false)
    open suspend fun downloadAndInstall(info: UpdateInfo); fun canInstall(): Boolean; fun openInstallPermissionSettings()
    open suspend fun install(); internal fun onInstallStatus(status: Int, message: String?)
    fun forgetFailedCheck()   // Failed with info == null → Idle
    fun postpone()            // Available → Idle
    fun reoffer()             // latest != null and not Downloading/Installing → Available(latest)
    internal fun offerForTest(info: UpdateInfo); fun dismiss()   // Failed/UpToDate → Idle
    companion object { const val CheckEveryMs = 6 * 3_600_000L; const val MaxApkBytes = 400L * 1024 * 1024 }
}
```
Allcast changes:
- `repo = "<owner>/Allcast"` (the owner must be confirmed).
- User-Agent `"Allcast/$currentVersion"`.
- APK file name `"Allcast-${info.tag}.apk"`; the workflow copies it as `Allcast-<tag>.apk` and names the release `Allcast <tag>`.
- Receiver cast to `AllcastApplication`.
- Port `UpdaterTest` (`comparesVersionsNumerically`, `listsPublishedReleasesNewestFirst`, `acceptsANewerReleaseWithAnApk`, `ignoresOlderPreReleaseAndForeignDownloads`, `notesFollowThePhoneLanguage`, `changelogBecomesSections`).
- Manifest needs `INTERNET` and `REQUEST_INSTALL_PACKAGES`.

### 6.2 `UpdateBanner.kt` UI API
```kotlin
@Composable fun UpdateDialog(vm: MainViewModel)
internal data class ChangelogItem(val text: String, val sub: Boolean = false)
internal data class ChangelogSection(val title: String?, val items: List<ChangelogItem>)
internal fun changelogSections(notes: String): List<ChangelogSection>
@Composable internal fun ChangelogList(notes: String, size: Int = 14)
@Composable fun UpdateBanner(vm: MainViewModel, modifier: Modifier = Modifier)
```
**`UpdateDialog`** is shown only in state `Available`. It is an M3 `AlertDialog`:
- `onDismissRequest = postpone()`.
- `icon = Symbol(Sym.Update, size = 28.dp, tint = cs.primary)`.
- `title = S(R.string.version_available, version)`.
- Text: `Column(spacedBy 12.dp)` holding:
  - `S(you_have_version, VERSION_NAME) + (if (sizeBytes > 0) S(mb_download_without_leaving_the_app).format(Locale.getDefault(), sizeBytes / 1e6) else "")`, in `rf(14,20)`, `onSurfaceVariant`.
  - `S(what_s_new)` in `rf(14,20,600)`.
  - The notes box: `Column(Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(RoundedCornerShape(16.dp)).background(cs.surfaceContainerHigh).verticalScroll(...).padding(14.dp), spacedBy 8.dp)`. It shows `ChangelogList(notes, 13)`, or `no_notes_for_this_version` in `rf(13,18)` `onSurfaceVariant`.
- Buttons: confirm `TextButton("Install") { scope.launch { downloadAndInstall(info) } }`; dismiss `TextButton("Later") { postpone() }`.

**`changelogSections(notes)`** parser rules:
- Strip `\r` and skip blank lines.
- A line starting with `#` closes the current section and starts a new one with title `trimStart('#').trim()`.
- Bullets are lines starting with `"- "`, `"* "` or `"• "`. `**` and backticks are removed.
- A bullet indented 2 or more spaces is `sub = true`.
- If the notes contain any bullet, a non-bullet line is appended to the previous item; otherwise each paragraph is its own item.
- Sections with no items are dropped.

**`ChangelogList(notes, size)`**:
- `Column(spacedBy 8.dp)`.
- Title: `Text(title, padding(top = if first 0 else 6.dp), rf(size+1, size+7, 700), cs.primary)`.
- Item: `Row(padding(start = if sub 18.dp else 0), spacedBy 8.dp)` with a bullet `"•"` or `"◦"` in `rf(size, size+6, 700)` primary, then the text (`weight(1f)`, `rf(size, size+6)`).

**`UpdateBanner`**:
- A `DisposableEffect(lifecycle, state)` adds a `LifecycleEventObserver`: on `ON_RESUME`, if the state is `NeedsPermission` and `canInstall()`, it launches `install()`.
- Visible states: Downloading, NeedsPermission, Installing, Failed.
- `AnimatedVisibility(visible, modifier, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut())`.
- Container: `Column(Modifier.windowInsetsPadding(statusBars).padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(cs.inverseSurface).padding(16.dp), spacedBy 10.dp)`, with `fg = cs.inverseOnSurface`.
- Each state is a Row (`spacedBy 12`, CenterVertically) with a 24 dp icon and a Column. The title is `rf(15,20,600)`; the line under it is `rf(12,16)`.
  - Downloading: `Sym.Download`; `updating_to` plus `downloading` (as %). Then `ProgressBar(progress, track = fg.copy(alpha = 0.25f))`.
  - NeedsPermission: `Sym.Shield`; `allow_installation` / `version_downloaded_android_asks_to_allow`. Then `PillButton(S(open_the_setting), { openInstallPermissionSettings() }, Modifier.fillMaxWidth(), height = 44.dp, bg = cs.inversePrimary, fg = cs.onSurface)`.
  - Installing: `Sym.Update`; `installing_version` / `confirm_in_the_android_window_if`.
  - Failed: `Sym.Error` and the message in `rf(13,18)`. Then a Row (`spacedBy 8`) with, when `info != null`, `PillButton("Retry", weight 1, height 40, bg inversePrimary, fg onSurface)`, and `PillButton("Close", weight 1, height 40, outlined = true, bg = fg)`, which calls `dismiss()`.

---

## 7. `ui/home/Home.kt` (479 lines): home grid, selection, card shapes

### 7.1 API
```kotlin
/** What the home screen needs: which networks are available. No measurement runs from here. */
data class HomeData(val blockers: Map<Network, Blocker?>)
@Composable private fun rememberBarsPhase(): Int          // 0,1,2 every 1000 ms (animated bars icons) → drop
@Composable fun HomeScreen(
    data: HomeData, selected: Network?, cardBounds: SnapshotStateMap<Network, Rect>, onSettingsBounds: (Rect) -> Unit,
    onCard: (Network) -> Unit, onPair: () -> Unit, onBlockerAction: (Blocker) -> Unit, onDeselect: () -> Unit,
    onSettings: () -> Unit, onOpenTool: (Network, com.allnetworktools.model.Tool) -> Unit = { _, _ -> },
)
@Composable private fun NetworkCard(network: Network, data: HomeData, selected: Boolean, dimmed: Boolean, onClick: () -> Unit,
    onAction: (Blocker) -> Unit, modifier: Modifier, shape: Shape = RoundedCornerShape(28.dp), plus: Boolean = false, onPlus: () -> Unit = {})
private fun description(n: Network): String
@Composable private fun CardIcon(network: Network)
@Composable private fun PairTile(merge: Float, onOpen: () -> Unit, onSeparate: () -> Unit, cards: @Composable () -> Unit)   // drop
private val PairCards = setOf(Network.Wifi, Network.Bluetooth)                                                              // drop
@Composable private fun ColumnScope.NetworkCardContent(network: Network)
@Composable private fun BlockedCardContent(network: Network, blocker: Blocker, onAction: (Blocker) -> Unit)
object Greetings { val ofThisLaunch: String = all.random() }   // one random line per process
```

### 7.2 Layout (it matches the Allcast spec header and padding exactly)
- Search state: `var searching by rememberSaveable { mutableStateOf(false) }`. When true, it renders `ToolSearch(onPick = { n, t -> searching = false; onOpenTool(n, t) }, onDismiss = { searching = false })`.
- Root: `Box(Modifier.fillMaxSize().background(cs.surface).clickable(interactionSource = null, indication = null) { onDeselect() })`. **A tap on any empty area deselects.** Inside it: `Box(windowInsetsPadding(statusBars))`, then `Column`.
- Header:
  - `Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 12.dp), verticalAlignment = Alignment.Top)`.
  - `Column(weight 1)`: `Text("All Radio Tools", style = gs(32, 40, 500, -0.3f), onSurface, maxLines = 1, Ellipsis)`, then `Text(Greetings.ofThisLaunch, Modifier.padding(top = 4.dp), rf(14, 20), onSurfaceVariant)`.
  - `IconCircleButton(Sym.Search, { searching = true }, bg = cs.surfaceContainerHigh, tint = cs.onSurfaceVariant, label = S(R.string.search_tools))`, then `Spacer(width 8.dp)`.
  - `IconCircleButton(Sym.Settings, onSettings, Modifier.onGloballyPositioned { onSettingsBounds(it.boundsInRoot()) }, bg = cs.surfaceContainerHigh, tint = cs.onSurfaceVariant)`.
- Grid:
  - `rows = Network.entries.filter { it.inGrid }.chunked(2)`; `cardH = 184.dp`.
  - `Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 16.dp), spacedBy 12.dp)`. The padding sits *inside* the scroll, so the selection outline and scale are not clipped.
  - Each row: `Row(Modifier.height(IntrinsicSize.Min), spacedBy 12.dp)`. Cards get `Modifier.weight(1f).heightIn(min = cardH).fillMaxHeight().onGloballyPositioned { cardBounds[n] = it.boundsInRoot() }`, which makes both cards of a row equal height.
  - `dimmed = selected != null && !picked` (plus pair exceptions).

### 7.3 `NetworkCard`: selection visuals (spec: selected scale 1.03 with a 3 dp outline offset 3 dp and a shadow; dimmed .5 / .96)
```kotlin
val roles = AntTheme.net[network]
val blocker = data.blockers[network]?.takeUnless { it.soft }
val scale by animateFloatAsState(if (selected) 1.03f else if (dimmed) 0.96f else 1f, Motion.standard(), label = "cardScale")
val alpha by animateFloatAsState(if (dimmed) 0.5f else 1f, tween(250, easing = Motion.Emphasized), label = "cardAlpha")
val outline by animateColorAsState(if (selected) roles.accent else Color.Transparent, tween(200, easing = Motion.Emphasized), label = "outline")
val elevation by animateDpAsState(if (selected) 10.dp else 0.dp, tween(300, easing = Motion.Emphasized), label = "elev")
val bg by animateColorAsState(if (blocker != null) cs.surfaceContainerHigh else roles.container, tween(250, easing = Motion.Emphasized), label = "cardBg")
Box(modifier
    .graphicsLayer { scaleX = scale; scaleY = scale }
    // The outline and the shadow sit outside the card, so they must stay out of the faded layer below.
    .drawBehind {
        val inset = 3.dp.toPx() + 1.5.dp.toPx()     // 3 dp gap + half the 3 dp stroke → ring spans 3..6 dp outside the edge
        drawRoundRect(outline.copy(alpha = outline.alpha * alpha), Offset(-inset, -inset), Size(size.width + inset * 2, size.height + inset * 2),
            CornerRadius(28.dp.toPx() + inset), style = Stroke(3.dp.toPx()))
    }
    // Fade the shadow with the card, or it shows through the card while it is half transparent.
    .shadow(elevation * ((alpha - 0.5f) * 2f).coerceIn(0f, 1f), shape, ambientColor = AntTheme.net.shadow, spotColor = AntTheme.net.shadow)
    .graphicsLayer { this.alpha = alpha }
    .clip(shape).background(bg).clickable(onClick = onClick))
```
The modifier order matters. The outline and shadow must sit outside the alpha layer, because a layer with alpha draws offscreen at the card's bounds and would cut them.
- Content: `if (blocker != null) BlockedCardContent(...)`. Otherwise it provides `LocalContentColor provides roles.onContainer` and renders `Column(Modifier.fillMaxSize().padding(16.dp)) { NetworkCardContent(network) }`.
- `NetworkCardContent`: `CardIcon(network)`, `Spacer(Modifier.weight(1f))`, `Text(network.label, rf(18, 24, 600), maxLines 1, Ellipsis)`, then `Text(description, Modifier.padding(top = 4.dp).graphicsLayer { alpha = 0.85f }, rf(13, 18), maxLines = 3, Ellipsis)`.
- The "+" pair button: `plusScale` uses `spring(0.5f, 500f)`; it is a 48 dp circle at TopEnd with padding 12 holding `Sym.Add` 28, test tag `"pair_plus"`. **Drop it.**

Allcast port, `DeviceCard`:
- The same visuals.
- Hero card (recommended device): min height **156**, title `rf(18,24,600)`, plus a "Recommandé" badge at TopEnd of the first row. The badge is `h28`, radius 14, padding `0×10`, `bg accent`, `fg onAccent`, gap 4, `star` FILL 1 16 dp and text `rf(12,16,700, tracking = 0.3f)`; it is `TechChip` plus an icon. When the hero is selected, it shows the express button below the content (see 7.5).
- Device tiles: min height **164**, title `rf(17,22,600)` on up to 2 lines, subtitle `rf(13,18)` at alpha .85 with `padding(top = 4)`.
- The browser card is a row: min height 80, radius 28, padding `12 12 12 16`, gap 14, Orbit 56, then a Column with a title `rf(17,22,600)` and a subtitle with `padding(top = 2)`, then `chevron_right` 24.

### 7.4 `CardIcon` shapes → reuse for the protocol shapes
| ART network badge | Exact ART code | Allcast use (spec 01 §1.5–1.6) |
|---|---|---|
| Wifi | `ShapeBadge(bars icon, cookieShape(), 56.dp, accent, onAccent, 28.dp, spinMs = 30_000)` | **Google Cast** Cookie 9, spin 30 s CW, glyph `tv` or `cast` FILL 1 28 dp |
| Cellular | `ShapeBadge(bars, cloverShape(), 56.dp, accent, onAccent, 28.dp, spinMs = 40_000, reverse = true)` | **AirPlay** Clover 4, `spinr 40s`, glyph `airplay` |
| Bluetooth | `Box(56) { Box(48.dp).spinning(rememberSpin(30_000)).clip(RoundedCornerShape(18.dp)).background(accent); PulseRing(accent, 40.dp, periodMs = 2400); Symbol(28.dp, filled) }` | **Chromecast-dongle tile** (Google Cast): rounded square 48, radius 17 in the spec (ART uses 18), spin 30 s, pulse ring 40 at 2.4 s |
| Sdr | `Box(56) { PulseRing(accent, 40.dp, 1800); Box(48.dp).spinning(rememberSpin(24_000, reverse = true)).clip(RoundedCornerShape(16.dp))...; Symbol(Antenna, 26.dp) }` | Speed only. **Miracast** is Cookie 7 `spinr 24s` → `ShapeBadge(icon, MaterialShapes.Cookie7Sided.toShape(), 56.dp, ..., spinMs = 24_000, reverse = true)` |
| (none) | — | **DLNA** Cookie 12 spin 36 s → `MaterialShapes.Cookie12Sided`, `spinMs = 36_000` |
| Gnss | `Box(56) { Box(44.dp).clip(CircleShape).background(accent); Canvas(56.dp).spinning(rememberSpin(8_000)) { drawCircle(accent, size.minDimension/2 - 1.dp.toPx(), style = Stroke(2.dp.toPx(), pathEffect = dashPathEffect(floatArrayOf(10f, 8f)))) }; Symbol(SatelliteAlt, 26.dp, filled) }` | **Browser** Orbit: identical geometry (disc 44, ring radius 27 dp, stroke 2 dp, 8 s). The spec dash is `5 4` dp: use `floatArrayOf(5.dp.toPx(), 4.dp.toPx())`, because ART's 10/8 are **px**. Glyph `language` 26 dp (outline, per spec) |
| Nfc, WifiBt | — | drop |

The spec notes that ART's `MaterialShapes` cookies are "close, not identical" to the mockup's sinusoidal cookies: `r(θ) = mid + amp·cos(N(θ+90°))`. That is optional fidelity work.

### 7.5 `BlockedCardContent`, which becomes the template for the express button
- `Column(fillMaxSize.padding(16.dp))`.
- Icon box: `Box(56.dp).clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHighest)` holding `Symbol(d.icon, 28.dp, onSurfaceVariant)`.
- `Spacer(weight 1)`, then `network.label` in `rf(16,22,600)`, `d.title` with `padding(top = 2)` in `rf(14,20,500)`, and `d.message` with `padding(top = 4)` in `rf(13,18)` `onSurfaceVariant`.
- Button: `Row(Modifier.padding(top = 14.dp).fillMaxWidth().height(40.dp).clip(RoundedCornerShape(20.dp)).background(roles.accent).clickable { onAction(blocker) }, spacedBy(6.dp, CenterHorizontally))` with `Symbol(d.buttonIcon, 18.dp, filled, onAccent)` and `Text(d.button, rf(14,20,600), onAccent)`.

This button is the spec's **ExpressButton** ("Dupliquer l’écran"): margin-top 14, 40 dp, radius 20, accent, `cast` FILL 1 18, label `rf(14,20,600)`. Change the gap to **8** and add `padding(horizontal = 16.dp)`.

### 7.6 Greetings and blockers on Allcast Home
- `Greetings.all` is a list of 28 radio jokes (`S(R.string.welcome_the_airwaves_are_waiting)`, …), and `val ofThisLaunch = all.random()`. For Allcast, use cast-themed lines and keep the spec line "Bonjour ! Sur quel écran on projette aujourd’hui ?" (with ` `) as the first or default entry. Alternatively, use only that line.
- Allcast's Home has states that ART does not:
  - a discovery status row: 32 dp, a 10 dp live dot pulsing at 1.8 s (`PulseRing(cs.primary, 10.dp, 1800)` + a dot), `rf(13,18,500)` text "Recherche sur le Wi-Fi « %1$s »…" and an `rf(12,16,600)` count;
  - "no device" (Etat-aucun-appareil);
  - "Wi-Fi off" (Etat-wifi).
- Render those two as a `StatePanel` under the kept header (spec padding-bottom 72; ART `BlockedPage` uses 96). That replaces ART's per-card blocked content.
- `HomeData` becomes `HomeData(devices: List<CastDevice>, recommended: CastDevice?, discovery: DiscoveryStatus, blocker: Blocker?)`.

---

## 8. `ui/home/Dock.kt` (157 lines): floating toolbar
```kotlin
enum class DockTab { Dashboard, Tools }
fun activeTab(page: Page): DockTab? = when (page) { Page.Dashboard -> Dashboard; Page.Tools -> Tools; is Page.ToolPage -> Tools; else -> null }
@Composable fun FloatingDock(network: Network, page: Page, onTab: (DockTab) -> Unit, onHome: () -> Unit, modifier: Modifier = Modifier)
@Composable private fun TabButton(icon: String, label: String, active: Boolean, onClick: () -> Unit)
private val TabClosed = 48.dp; private val TabIcon = 24.dp; private val TabGap = 6.dp
```
**FloatingDock**
- Accent: `val acc = AntTheme.accent`, provided by `ProvideAccent(lastNet)` in `DockLayer`.
- "Squash" when the network changes: `LaunchedEffect(network) { squash.snapTo(1f); launch { squash.animateTo(0f, spring(0.5f, 500f)) } }`, applied as `scaleX = 1f + 0.06f * squash`, `scaleY = 1f - 0.1f * squash`.
- Container: `Row(modifier.graphicsLayer{...}.shadow(14.dp, RoundedCornerShape(32.dp), ambientColor = AntTheme.net.shadow, spotColor = AntTheme.net.shadow).clip(RoundedCornerShape(32.dp)).background(acc.container).height(64.dp).padding(8.dp), CenterVertically, spacedBy(6.dp))`.
- Leading button: `Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onHome))` holding `Box(Modifier.pop(key = page == Page.Home)) { Symbol(if (page == Page.Home) Sym.Close else Sym.GridView, size = 24.dp, tint = acc.onContainer) }`. The icon pops (scale 0.4→1, rotation −40°→0) when it switches.
- Tabs: `DockTab.entries.forEach { TabButton(icon, label, tab == activeTab(page)) { onTab(tab) } }` with `Dashboard → (Sym.SpaceDashboard, S(R.string.dashboard))` and `Tools → (Sym.Handyman, S(R.string.tools))`.
- Total width: `48 + 6 + 128 + 6 + 48 + 2×8 = 252 dp`, exactly the spec's dock.

**TabButton**: a pill that animates its width
```kotlin
val style = rf(14, 20, 600)
val labelW = remember(label) { with(density) { measurer.measure(label, style).size.width.toDp() } }   // rememberTextMeasurer()
val open = maxOf(128.dp, TabIcon + TabGap + labelW + 32.dp)
val width by animateDpAsState(if (active) open else TabClosed, Motion.standard(), label = "tabW")
val shown by animateFloatAsState(if (active) 1f else 0f, tween(250, easing = Motion.Emphasized), label = "tabOn")
val opened = ((width - TabClosed) / (open - TabClosed)).coerceIn(0f, 1f)
val fg = lerp(acc.onContainer, acc.onAccent, shown)
Box(Modifier.width(width).height(48.dp).clip(RoundedCornerShape(24.dp))
    .background(acc.accent.copy(alpha = acc.accent.alpha * shown))      // never through transparent black
    .clickable(onClick = onClick), contentAlignment = Alignment.CenterStart) {
    Row(Modifier.offset { IntOffset(((width - TabIcon - (TabGap + labelW) * opened) / 2).roundToPx(), 0) }
        .wrapContentWidth(Alignment.Start, unbounded = true), verticalAlignment = CenterVertically) {
        Box { Symbol(icon, Modifier.graphicsLayer { alpha = 1f - shown }, size = TabIcon, tint = fg)
              Symbol(icon, Modifier.graphicsLayer { alpha = shown }, size = TabIcon, filled = true, tint = fg, description = null) }  // outline→filled crossfade
        if (shown > 0.01f) Text(label, Modifier.padding(start = TabGap).graphicsLayer { alpha = shown }, style = style, color = fg, maxLines = 1, softWrap = false)
    }
}
```
Allcast:
- `enum class DockTab { Screen, Media }` with `Screen → (Sym.ScreenShare = "screen_share", "Écran")` and `Media → (Sym.PhotoLibrary = "photo_library", "Médias")`. `activeTab`: `Screen`, `Sub(Connection/Session/…)` → Screen; `Media`, `Sub(Player)` → Media.
- Add `mediaEnabled: Boolean = true` (Miracast). When disabled, use `graphicsLayer { alpha = 0.38f }` and no click.
- Replace the dock's `network` parameter with `protocol`.
- Spec padding inside the pill is 0×20 (ART computes the label width + 32 = 16 per side); either value fits the 128 minimum for "Écran" and "Médias".

---

## 9. `ui/home/ToolSearch.kt` (153 lines): full-screen search
```kotlin
@Composable fun ToolSearch(onPick: (Network, Tool) -> Unit, onDismiss: () -> Unit) =
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) { ToolSearchContent(onPick, onDismiss) }
@Composable internal fun ToolSearchContent(onPick: (Network, Tool) -> Unit, onDismiss: () -> Unit, initialQuery: String = "")
@Composable private fun Hint(icon: String, text: String)
```
- Search is a **Dialog**, not a navigation destination. It is opened by local `rememberSaveable` state in `HomeScreen`, and system back dismisses it.
- `val all = remember { allToolHits() }`; `var query by rememberSaveable { mutableStateOf(initialQuery) }`; `val hits = remember(query) { searchTools(all, query) }`. Focus is requested on launch: `FocusRequester` with `LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }`.
- Container: `Column(Modifier.fillMaxSize().background(cs.surface).windowInsetsPadding(WindowInsets.statusBars.union(WindowInsets.navigationBars).union(WindowInsets.ime)))`.
- Search bar, which **matches the spec exactly**:
  - `Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp).height(56.dp).clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerHigh), CenterVertically)`.
  - `IconCircleButton(Sym.ArrowBack, onDismiss, tint = cs.onSurface, label = S(R.string.a11y_back))`.
  - `Box(weight 1)` holding a placeholder `Text(S(search_tools), rf(16,24), onSurfaceVariant)` when empty, and `BasicTextField(query, { query = it }, Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = ... }, textStyle = rf(16, 24).copy(color = cs.onSurface), singleLine = true, cursorBrush = SolidColor(AntTheme.accent.accent), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { hits.firstOrNull()?.let { onPick(...) } }))`.
  - When the query is not empty: `IconCircleButton(Sym.Close, { query = "" }, tint = onSurfaceVariant, label = a11y_clear)`.
- Body:
  - Blank query: `Hint(Sym.Search, P(R.plurals.p_search_tools_hint, n, n))`.
  - No hits: `Hint(Sym.SearchOff, S(R.string.search_no_tool, query.trim()))`.
  - Otherwise: `LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp), spacedBy(4.dp))`, `itemsIndexed(hits, key = { _, h -> "${h.network}/${h.tool}" })`.
- Rows rise only the first time they appear: `val shown = remember { HashSet<String>() }`; `val enter = remember { shown.add(key) }`; `if (enter) Modifier.rise(i, 25)`.
- Row: `Modifier.fillMaxWidth().clip(groupShape(i, hits.size)).background(cs.surfaceContainerLow).clickable { onPick(...) }.padding(horizontal = 14.dp, vertical = 12.dp)`, `spacedBy 14.dp`. It holds:
  - `LeadingIcon(h.icon, roles.container, roles.onContainer, 44.dp, RoundedCornerShape(14.dp), 24.dp)`;
  - a Column (weight 1) with the title in `rf(16,22,600)` (1 line) and the subtitle in `rf(13,18)` `onSurfaceVariant` (2 lines);
  - a tag: `Box(Modifier.clip(CircleShape).background(roles.container).padding(horizontal = 10.dp, vertical = 4.dp)) { Text(label, rf(11,14,600), roles.onContainer) }`.
- `Hint`: `Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp), CenterHorizontally)` with a 72 dp circle in `surfaceContainerHigh` holding a 32 dp symbol in `onSurfaceVariant`, then text with `padding(top = 16)` in `rf(14,20)`, centred.

Allcast "Recherche" (spec 01 §4):
- **Same bar and same rows.**
- The subtitle becomes **1 line** (`maxLines = 1`).
- Add a filter chip row `Tout / Appareils / Médias`: `padding(horizontal = 16)`, gap 8. Use `AntFilterChip(text, selected, onClick, color = cs.primaryContainer, onColor = cs.onPrimaryContainer)`; its metrics already match (h32, radius 8, start padding 8 when selected / 14, end 14, check 18, `rf(13,18,600)`, 1 dp `outlineVariant` border).
- Then two sections with headers (`rf(14,20,600)` primary, `padding(top 8, sides 4)`) and grouped rows (`groupShape`, gap 4).
- Media rows use a 44 dp thumbnail clipped to radius 14, and a neutral tag (`surfaceContainerHighest` / `onSurfaceVariant`).
- `onPick` becomes `onPickDevice(device)`, which goes to `NavState(device, Page.Screen)`, and `onPickMedia(item)`.
- The ranking is in §15 (`searchTools`).

---

## 10. `ui/home/Blockers.kt` (59 lines): copy for blocked states
```kotlin
/** Short copy for a disabled home card. */
data class CardBlock(val icon: String, val title: String, val message: String, val button: String?, val buttonIcon: String)
/** Full-page StatePanel copy. */
data class PageBlock(val icon: String, val title: String, val message: String, val primary: String?, val primaryIcon: String, val secondary: String?)
fun cardBlock(b: Blocker): CardBlock
fun pageBlock(network: Network, b: Blocker, permanentlyDenied: Boolean): PageBlock
```
Examples:
- `WifiOff → CardBlock(Sym.WifiOff, "Wi-Fi off", ..., "Turn on", Sym.PowerSettings)`.
- `pageBlock(WifiOff) = PageBlock(Sym.WifiOff, wi_fi_off, turn_on_wi_fi_to_show, turn_on_wi_fi, Sym.PowerSettings, wi_fi_settings)`.
- Permission blockers switch the primary label to "Open settings" with `Sym.OpenInNew` when `permanentlyDenied`.

Allcast:
- Keep `PageBlock` and `pageBlock(protocol, blocker, denied)`. The spec's Etat-wifi is `PageBlock(Sym.WifiOff = "wifi_off", "Le Wi-Fi est désactivé", "Allcast trouve vos écrans sur le Wi-Fi de la maison. Activez-le pour commencer.", "Activer le Wi-Fi", "power_settings_new", "Paramètres Wi-Fi")`.
- The spec's primary icon is 22 dp, while `PillButton` uses 20; adjust if pixel-matching.
- Add an equivalent for "no device found" (rescan, add by IP).
- `CardBlock` is likely unused (devices are not individually blocked).
- Drop: BluetoothOff, NearbyPermission, Airplane, PhonePermission, NoSim, LocationPermission, LocationOff, SdrMissing, NfcOff.

---

## 11. `ui/onboarding/Onboarding.kt` (210 lines): 3-page pager (the spec reuses its metrics)
```kotlin
private data class ObPerm(val group: PermGroup, val icon: String, val title: String, val subtitle: String, val network: Network, val doneIcon: String)
private val ObPerms = listOf(
    ObPerm(PermGroup.Location, Sym.LocationOn, S(precise_location), S(wi_fi_ssid_scans_and_gnss), Network.Wifi, Sym.Wifi),
    ObPerm(PermGroup.Nearby, Sym.BluetoothSearching, S(nearby_devices), S(bluetooth_scan_and_connection), Network.Bluetooth, Sym.Bluetooth),
    ObPerm(PermGroup.Phone, Sym.SimCard, S(phone), S(carrier_cells_dual_sim), Network.Cellular, Sym.CellBars3))
@Composable fun Onboarding(vm: MainViewModel, onDone: () -> Unit)
@Composable private fun Welcome(); @Composable private fun Permissions(vm: MainViewModel); @Composable private fun Done(vm: MainViewModel)
```
**Frame** (`Onboarding`)
- `val pager = rememberPagerState { 3 }`; `step = pager.currentPage`.
- `Column(Modifier.fillMaxSize().background(cs.surface).windowInsetsPadding(WindowInsets.safeDrawing).padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 24.dp))`. The spec bottom is 40; ART also adds the safe-drawing inset.
- Top row: `Row(fillMaxWidth.height(40.dp), Arrangement.End)`. When `step < 2`: `Box(Modifier.clip(RoundedCornerShape(20.dp)).clickable(onClick = onDone).padding(horizontal = 16.dp, vertical = 10.dp)) { Text(S(skip), rf(15,20,600), cs.primary) }`. **Skip ends onboarding** (it sets the flag). There is no skip on the last page.
- `HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth(), beyondViewportPageCount = 0)` with pages 0 `Welcome()`, 1 `Permissions(vm)`, 2 `Done(vm)`. Swiping is allowed.
- Bottom row: `Row(fillMaxWidth.padding(top = 28.dp), CenterVertically)`.
  - Dots: a Row (`weight 1`, `spacedBy 8`) of 3 boxes. Width animates `if (i == step) 28.dp else 8.dp` with `spring(0.7f, 450f)`; colour `primary` / `outlineVariant` with `tween(250, Emphasized)`; height 8, `RoundedCornerShape(4.dp)`.
  - CTA: `Row(Modifier.height(56.dp).clip(RoundedCornerShape(28.dp)).background(cs.primary).clickable { if (step < 2) scope.launch { pager.animateScrollToPage(step + 1) } else onDone() }.padding(horizontal = 28.dp), spacedBy 8)` holding `Text(listOf(start, continue_text, open_the_app)[step], rf(16,20,600), onPrimary)` and `Symbol(Sym.ArrowForward, 22.dp, onPrimary)`.
- `onDone` (from `AntApp`) is `vm.updateSettings { setOnboardingDone() }`. The gate flips and `MainShell` appears; there is no transition animation.

**Welcome**
- Shapes: `listOf(MaterialShapes.Cookie9Sided, MaterialShapes.Clover4Leaf, MaterialShapes.Cookie12Sided, MaterialShapes.Cookie7Sided)`, colours from `Network.entries[0..3]` (Wifi, Bluetooth, Cellular, Gnss).
- Grid: `Column(Modifier.padding(top = 32.dp).width(288.dp).align(CenterHorizontally), spacedBy 14)` with two Rows (`spacedBy 14`). Each cell is `ShapeBadge(nets[i].icon, shapes[i].toShape(), 137.dp, roles.accent, roles.onAccent, 52.dp, Modifier.pop(i * 90), spinMs = 24_000 + i * 6_000, reverse = i % 2 == 1)`, giving speeds 24 / 30 / 36 / 42 s that alternate CW and CCW, exactly as in the spec.
- Then `Spacer(weight 1)`, `Text(S(all_your_networks_measured_live), gs(36, 44, 500, -0.5f))` and `Text(S(...), Modifier.padding(top = 12.dp), rf(16, 24), onSurfaceVariant)`.
- **Allcast order is Cast, AirPlay, Miracast, Browser**, so iterate an explicit list instead of `entries`. Glyphs: `cast`, `airplay`, `connected_tv` (all FILL 1) and `language` (outline: pass `filled = false`). Strings: "Votre téléphone sur le grand écran" / "Photos, vidéos, musique ou l’écran entier…" / CTA "Commencer".

**Permissions**
- `perms by vm.permissions.collectAsStateWithLifecycle()`; `actions = LocalActions.current`.
- Title `Text(S(permissions), Modifier.padding(top = 8.dp), gs(32, 40, 500))`; lead text with `padding(top = 8)` in `rf(15,22)` `onSurfaceVariant`.
- List: `Column(padding(top = 22.dp), spacedBy 6.dp)`.
- Row: `Modifier.rise(i, 60).fillMaxWidth().clip(groupShape(i, size)).background(cs.surfaceContainerLow).padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)`, `spacedBy 12`. It holds:
  - a 44 dp `RoundedCornerShape(14.dp)` box in `roles.container` with a 24 dp filled glyph in `onContainer`;
  - a Column with the title in `rf(15,20,600)` and the subtitle in `rf(12,17)` `onSurfaceVariant`;
  - a trailing pill.
- Trailing pill:
  ```kotlin
  val bg by animateColorAsState(if (granted) Color.Transparent else roles.accent, tween(250, easing = Motion.Emphasized), label = "permBg")
  Row(Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(bg)
      .then(if (granted) Modifier.border(1.dp, cs.outlineVariant, RoundedCornerShape(18.dp)) else Modifier)
      .clickable(enabled = !granted) { haptics.confirm(); actions.request(p.group) }
      .padding(start = if (granted) 8.dp else 14.dp, end = if (granted) 12.dp else 14.dp), spacedBy 4.dp) {
      if (granted) Box(Modifier.pop(key = true)) { Symbol(Sym.Check, 18.dp, tint = AntTheme.net.good) }
      Text(if (granted) S(granted) else S(allow), rf(13, 18, 700), color = if (granted) AntTheme.net.good else roles.onAccent)
  }
  ```
  The row reflects the grant live via `PermissionSnapshot`. The permission launcher callback calls `refreshPermissions()`, and so does `onResume`.
- Allcast rows (spec 04 §2):
  1. Réseau local: `lan`, Cast container, `PermGroup.LocalNetwork`.
  2. Notifications: `notifications`, AirPlay container, `PermGroup.Notifications`.
  3. Capture d’écran: `screen_share`, Miracast container. This row has **no group**. It shows an info tag "À chaque fois" (`TechChip(text, cs.surfaceContainerHighest, cs.onSurfaceVariant)`: h28, radius 14, padding 10, `rf(12,16,700, 0.3)`).
- On API < 37 the LocalNetwork group has no permissions, so the row reads "Accordée" (empty group = granted).
- Add the PrivacyNote card below the list: `padding(top = 16)`, radius 24, background = DLNA accent at 12 % alpha, padding `12 4 12 16`, Row aligned to the top with gap 12, `verified_user` 22 dp outline with `padding(top = 2)`, title `rf(14,20,600)` and body `rf(13,18)`.

**Done**
- `ShapeBadge(Sym.Check, cookieShape(), 160.dp, cs.primary, cs.onPrimary, 72.dp, Modifier.pop(), spinMs = 30_000)`.
- `Text(S(all_set), Modifier.padding(top = 28.dp), gs(32, 40, 500))`.
- Body with `padding(top = 8.dp).widthIn(max = 320.dp)`, `rf(15,22)`, centred: "all available", or "N of 4 …" with `P(...)` plurals. ART has a bug: `granted == 4` is checked against 3 permissions.
- `Row(padding(top = 20.dp), spacedBy 8)` with one 48 dp `RoundedCornerShape(16.dp)` box per permission: `roles.container` when granted, otherwise `surfaceContainerHigh`, holding a 22 dp glyph (`doneIcon` or `Sym.Block`).
- Allcast: the chips are the **discovered devices** (5 in the spec), so discovery should start during onboarding, as soon as LocalNetwork is granted. The body becomes "%d appareils trouvés sur votre Wi-Fi « %s ». Touchez-en un pour commencer." CTA: "Ouvrir l’app".

---

## 12. `ui/settings/SettingsScreen.kt` (341 lines)
```kotlin
private data class PermRow(val group: PermGroup, val icon: String, val title: String, val subtitle: String)
private val PermRows get() = AllPermRows.filter { it.group.permissions.isNotEmpty() }      // hides groups with nothing to ask on this API
private val AllPermRows = listOf(Location, Nearby, Phone, LocalNetwork(Sym.Lan), Notifications(Sym.Notifications, "Notifications"))
private val Licenses = listOf("AndroidX, Jetpack Compose, Material 3" to "Apache 2.0", "Material Components for Android" to "Apache 2.0",
    "Kotlin, kotlinx.coroutines" to "Apache 2.0", "Roboto Flex, Google Sans Flex" to "SIL Open Font License 1.1",
    "Material Symbols" to "Apache 2.0", "OnAir (decoders, auto-gain design)" to "GPL-3.0-or-later")   // drop OnAir
@Composable fun SettingsScreen(vm: MainViewModel)
@Composable private fun CheckAgainButton(checking: Boolean, onClick: () -> Unit)
@Composable private fun Section(title: String, content: @Composable ColumnScope.() -> Unit)
@Composable private fun Item(index: Int, count: Int, icon: String, title: String, subtitle: String? = null, danger: Boolean = false,
    trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null, below: (@Composable () -> Unit)? = null)
@Composable private fun AntSwitch(checked: Boolean)
@Composable private fun LinkIcon(icon: String) = Symbol(icon, size = 22.dp, tint = cs.onSurfaceVariant)
@Composable private fun PermPill(granted: Boolean)
@Composable private fun <T> ChoiceDialog(title: String, options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit, onDismiss: () -> Unit)   // unused
@Composable private fun LogAction(icon: String, label: String, onClick: () -> Unit)
@Composable private fun InfoDialog(title: String, text: String, onDismiss: () -> Unit)
```
**Body**
- It reads `val s = AntTheme.settings`, which is `LocalAppSettings`, provided from the `StateFlow`.
- It registers `TopBarAction(Sym.Help) { dialog = "help" }`, so the "?" appears in `PageHostContent`'s top bar.
- Then `PageColumn { Column(spacedBy 8.dp) { Section… } }`, with sections in this order:
  1. **Appearance**: `Item(0,1, Sym.Contrast, theme, follows_the_android_setting_by_default) { SegmentedRow(listOf(System to "System", Light to "Light", Dark to "Dark"), s.theme, { vm.updateSettings { setTheme(it) } }, Modifier.fillMaxWidth(), selectedColor = cs.primary, onSelectedColor = cs.onPrimary, icons = mapOf(System to Sym.BrightnessAuto, Light to Sym.LightMode, Dark to Sym.DarkMode)) }`. The trailing lambda is the `below` slot.
  2. **Measurements** (5 rows): Units and Signal display (drop both); then three rows to keep:
     - **Haptic feedback**: `Item(2,5, Sym.Vibration, haptic_feedback, vibrations_on_important_actions, trailing = { AntSwitch(s.haptics) }, onClick = { vm.updateSettings { setHaptics(!s.haptics) } })`. The **whole row toggles**, and the switch has `onCheckedChange = null`.
     - **Screen always on** (`Sym.ScreenLock`, `setKeepAwake`).
     - **Sound cues** (`setSoundCues`): drop.
  3. **Permissions**: one row per `PermRows` item, `trailing = PermPill(granted)`. `onClick`: when granted, `toast(managed_in_android_settings_apps)` and then `openAppSettings()`; otherwise `actions.request(group)`.
  4. **App** (4 rows):
     - Update row: `Item(0,4, Sym.SystemUpdate, S(updated_2), subtitle = when (us) { Checking -> update_checking; Downloading -> downloading_version(v); Installing -> installing; UpToDate -> update_up_to_date(VERSION_NAME); Failed -> if (info == null) message else version_available(v); else -> latest?.let { version_available(it.version) } ?: installed_version(VERSION_NAME) }, trailing = { CheckAgainButton(us is Checking) { scope.launch { vm.updater.check(autoInstall = false, force = true) } } }, onClick = latest?.let { { vm.updater.reoffer() } })`.
     - Changelog: `Sym.NewReleases`, `LinkIcon(ChevronRight)`, `vm.navigate { it.copy(network = null, page = Page.Changelog) }`.
     - About: `Sym.Info`, opens the `"about"` dialog.
     - Debug log: `Sym.BugReport`, subtitle `debug_log_share_text(size, max)` using `Formatter.formatShortFileSize`, opens the `"debugLog"` dialog.
  5. Footer: `Text(S(all_radio_tools_no_measurement_is, VERSION_NAME, VERSION_CODE), Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 20.dp), rf(12, 18), onSurfaceVariant, TextAlign.Center)`.

**Dialogs** use a local `var dialog by remember { mutableStateOf<String?>(null) }`:
- `"debugLog"`: an AlertDialog with explanatory text and three `LogAction`s:
  - Share: on IO, `DebugLog.shareCopy(context)`, then `actions.shareFile(...)`.
  - Save: `actions.saveStream("all-radio-tools-debug-${Export.stamp(now)}.log", "text/plain") { DebugLog.writeTo(it) }`. `Export.stamp` uses the `"yyyy-MM-dd_HH-mm"` format.
  - Clear: opens `"clearLog"`, which confirms, calls `DebugLog.clear()` and toasts.
- `"about"`: an `InfoDialog` with the title `"All Radio Tools $VERSION_NAME"`. The body is the version, privacy text and licences joined `"$lib · $lic"`, plus the OnAir attribution (drop it).
- `"help"`: an InfoDialog.

**Components** (the spec's Réglages uses identical metrics)
- `Section`: `Text(title, Modifier.padding(start = 4.dp, end = 4.dp, top = 16.dp, bottom = 4.dp), rf(14, 20, 600), cs.primary)` followed by `Column(spacedBy 2.dp, content)`. Both land in the parent column, which has `spacedBy 8`.
  - **Allcast delta:** the spec has header padding 16/4/4 and then the group immediately (gap 0). So in Allcast set the outer column to `spacedBy(0.dp)` (ART adds 8 above and below every header).
- `Item`:
  ```kotlin
  Column(Modifier.fillMaxWidth().clip(groupShape(index, count, 24.dp, 6.dp)).background(cs.surfaceContainerLow)
      .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 12.dp)) {
      Row(Modifier.heightIn(min = 44.dp), verticalAlignment = CenterVertically, horizontalArrangement = spacedBy(16.dp)) {
          Symbol(icon, size = 24.dp, tint = cs.onSurfaceVariant)
          Column(Modifier.weight(1f)) { Text(title, rf(16, 22, 500), color = if (danger) cs.error else cs.onSurface)
              if (subtitle != null) Text(subtitle, rf(13, 18), cs.onSurfaceVariant) }
          trailing?.invoke()
      }
      if (below != null) Box(Modifier.padding(start = 40.dp, top = 12.dp)) { below() }
  }
  ```
- `AntSwitch`: `Switch(checked, onCheckedChange = null, thumbContent = if (checked) ({ Symbol(Sym.Check, size = 16.dp, tint = cs.primary) }) else null, colors = SwitchDefaults.colors(checkedTrackColor = cs.primary, checkedThumbColor = cs.onPrimary))`.
- `PermPill(granted)`: `Row(Modifier.height(32.dp).clip(RoundedCornerShape(16.dp)).background(if (granted) Transparent else cs.primary).padding(horizontal = 12.dp), spacedBy 4)`.
  - Granted: `CheckCircle` filled 16 in `net.good`, then `Text(rf(12,16,700))` in `good`.
  - Not granted: the text in `onPrimary`, then `ArrowForward` 16.
- `CheckAgainButton`: while checking, `rememberInfiniteTransition` animates 0→360 with `tween(900, LinearEasing)`; it is `IconCircleButton(Sym.Refresh, { if (!checking) { haptics.tick(); onClick() } }, Modifier.graphicsLayer { rotationZ = angle }, bg = cs.surfaceContainerHigh, tint = cs.primary, size = 40.dp, label = update_check_again)`.
- `LogAction`: `Row(fillMaxWidth.clip(RoundedCornerShape(12.dp)).clickable.padding(vertical = 12.dp, horizontal = 8.dp), spacedBy 16)` with a 24 dp symbol in `AntTheme.accent.accent` and `Text(rf(16,22))`.
- `InfoDialog`: `AlertDialog(title, text = Text(text, rf(14,20)), confirmButton = TextButton("OK"))`.

**Allcast Réglages** (spec 04 §4), in order:
- **Apparence**:
  - Thème: SegmentedRow with icons; `contrast` icon.
  - **Couleurs dynamiques**: a new `palette` switch row. In ART `dynamicColor` is fixed to `true` and not stored, so Allcast must add a key (§17).
- **Diffusion**:
  - Qualité par défaut: `high_quality` icon; Auto / Fluide / Haute qualité with **content-proportional widths**. `SegmentedRow` uses equal widths, so add a `weights` or intrinsic option.
  - Résolution maximale: `aspect_ratio` icon; 720p / 1080p / 4K.
  - Son sur la TV: `volume_up` switch.
  - Écran toujours allumé: `mobile_lock_portrait` switch, which is ART's keepAwake.
- **Protocoles**: a header row ("Ordre de priorité", no trailing) followed by 5 draggable `ProtocolPriorityRow`s (new component). Rows: rank (24 wide, `rf(14,20,700)` tnum), a 36 dp tile with radius 12, the name in `rf(16,22,500)`, and a 48 dp `drag_indicator` handle.
- **Mes appareils**: `SavedDeviceRow` ×N (new component): a 40 dp tile with radius 14, the name in 1 line, a 44 dp star toggle and a 44 dp edit button. Then an "Ajouter par adresse IP" row that navigates to `Sub(AddIp)`.
- **Application**:
  - Retour haptique: `mobile_vibrate` switch, which is ART's haptics toggle moved here.
  - Journal des nouveautés: `release_alert`, which is ART's Changelog row.
  - À propos: `info`.
  - **Add the ART update row** (the spec omits it, but the brief requires in-app updates). Make it the first row of Application, with `CheckAgainButton`. Keep the debug-log row too (optional).
- Footer: "Allcast %s · Rien ne quitte votre réseau local."
- Top bar: title "Réglages", subtitle "Allcast %s", help action.
- The spec has **no Permissions section**. The ART section can stay, after Application, or be dropped (open question for the port).

---

## 13. `ui/settings/ChangelogScreen.kt` (105 lines)
```kotlin
private sealed interface ChangelogUi { data object Loading; data class Loaded(val releases: List<ReleaseNote>); data class Failed(val message: String) }
private val DateFmt = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault())
internal fun releaseDate(iso: String): String? = runCatching { OffsetDateTime.parse(iso).format(DateFmt) }.getOrNull()
@Composable fun ChangelogScreen(vm: MainViewModel)
@Composable private fun ReleaseCard(r: ReleaseNote, modifier: Modifier)
```
- `var attempt by remember { mutableIntStateOf(0) }`.
- `LaunchedEffect(attempt) { ui = Loading; ui = runCatching { vm.updater.releases() }.fold({ Loaded(it) }, { Failed(it.message ?: S(network_unavailable)) }) }`.
- `TopBarAction(Sym.Refresh) { attempt++ }`.
- `PageColumn` content:
  - Loading: `Row(Modifier.padding(vertical = 48.dp).align(CenterHorizontally), spacedBy 12) { Spinner(); Text(reading_the_versions_on_github, rf(14,20), onSurfaceVariant) }`.
  - Failed: `ToolError(Sym.CloudOff, changelog_unavailable, could_not_reach_github(msg), retry) { attempt++ }`.
  - Empty: `ToolError(Sym.NewspaperNotes, no_version_published, ..., refresh)`.
  - Otherwise: `releases.forEachIndexed { i, r -> ReleaseCard(r, Modifier.rise(i)) }`.
- `ReleaseCard`:
  - `installed = !isNewerVersion(tag, VERSION) && !isNewerVersion(VERSION, tag)`; `newer = isNewerVersion(tag, VERSION)`.
  - `SectionCard(modifier)` holds a Row (`spacedBy 10`) with a Column (weight 1): `Text("Version ${tag.removePrefix("v")}", gs(20, 26, 500))`, then the date in `rf(13,18)` `onSurfaceVariant`.
  - Chip: installed → `TechChip(S(installed), cs.primary, cs.onPrimary)`; newer → `TechChip(S(new_text), AntTheme.net.good, cs.surface)`.
  - Body: if there are no items, `no_notes_for_this_version` with `padding(top = 10)`; otherwise `Box(padding(top = 10)) { ChangelogList(r.notes) }`.
- Allcast: port as is. The title string "Version" should be a resource. Spec label: "Journal des nouveautés".

---

## 14. `ui/pages/PageHost.kt` (630 lines): page chrome, back stack for sub-steps, routing
```kotlin
data class TopAction(val icon: String, val onClick: () -> Unit)
val LocalTopAction = staticCompositionLocalOf<MutableState<TopAction?>> { mutableStateOf(null) }
/** Registers the top-bar action of the current page while it is composed. */
@Composable fun TopBarAction(icon: String, onClick: () -> Unit) {
    val slot = LocalTopAction.current; val action = TopAction(icon, onClick)
    DisposableEffect(icon, onClick) { slot.value = action; onDispose { if (slot.value === action) slot.value = null } }
}
/** Back steps a tool takes itself before the page closes; the latest registered runs first (system back and top-bar arrow alike). */
class ToolBackStack { val entries = mutableStateListOf<() -> Unit>(); fun pop(): Boolean { val last = entries.lastOrNull() ?: return false; last(); return true } }
val LocalToolBack = staticCompositionLocalOf { ToolBackStack() }
/** While [enabled], back runs [onBack] instead of leaving the tool. */
@Composable fun ToolBack(enabled: Boolean, onBack: () -> Unit) {
    val stack = LocalToolBack.current; val current by rememberUpdatedState(onBack)
    if (enabled) DisposableEffect(stack) { val entry: () -> Unit = { current() }; stack.entries += entry; onDispose { stack.entries.remove(entry) } }
}
private fun titles(nav: NavState): Pair<String, String>
@Composable fun PageHostContent(vm: MainViewModel, nav: NavState, onBack: () -> Unit)
val LocalDockSpace = staticCompositionLocalOf { 128.dp }      // room under page content for the dock
val LocalPageTool = staticCompositionLocalOf<Tool?> { null }   // SDR advice banner: drop
@Composable fun PageColumn(content: @Composable ColumnScope.() -> Unit)
@Composable private fun PageBody(vm, net, page); @Composable private fun PageContent(vm, net, page)
@Composable private fun UnavailableTool(tool, why); MobileInternetRoute; WifiToolRoute; BtToolRoute   // radio: drop
@Composable private fun BlockedPage(net: Network, blocker: Blocker); @Composable private fun ComingSoon(tool: Tool)
@Composable private fun ShowingTool(tool: Tool)   // SDR ScreenShown: drop
```
**`titles(nav)`**
- `Changelog → (changelog, settings)`
- `Settings → (settings, "All Radio Tools $VERSION_NAME")`
- `Dashboard → (net.label, dashboard)`
- `Tools → (net.label, tools)`
- `ToolPage → (tool.title, tools_2(net.label))`
- `Home → ("", "")`

Allcast: Screen and Media → (device name, "Pièce · Protocole"); Sub → per-screen titles; Settings → ("Réglages", "Allcast $v").

**`PageHostContent`**: the top bar plus a fade-through body.
```kotlin
val topAction = remember { mutableStateOf<TopAction?>(null) }
CompositionLocalProvider(LocalTopAction provides topAction) { Column(Modifier.fillMaxSize()) {
    Row(Modifier.fillMaxWidth().background(cs.surface).windowInsetsPadding(WindowInsets.statusBars).height(64.dp).padding(start = 4.dp, end = 8.dp),
        verticalAlignment = CenterVertically, horizontalArrangement = spacedBy(4.dp)) {
        IconCircleButton(Sym.ArrowBack, onBack, tint = cs.onSurface)
        // The title fades through with the page under it, rather than switching ahead of it.
        AnimatedContent(title to subtitle, Modifier.weight(1f), transitionSpec = {
            (fadeIn(tween(300, 90, Motion.Emphasized)) + slideInVertically(tween(300, 90, Motion.Emphasized)) { it / 8 }).togetherWith(fadeOut(tween(90))) },
            contentAlignment = Alignment.CenterStart, label = "pageTitle") { (t, sub) ->
            Column(Modifier.fillMaxWidth()) { Text(t, gs(22, 28, 500), maxLines = 1, Ellipsis); Text(sub, rf(12, 16), onSurfaceVariant, maxLines = 1, Ellipsis) } }
        val a = topAction.value
        if (a != null) IconCircleButton(a.icon, a.onClick, tint = cs.onSurfaceVariant) else Spacer(Modifier.size(48.dp))
    }
    AnimatedContent(targetState = nav.network to nav.page, transitionSpec = {
        (fadeIn(tween(400, 90, Motion.Emphasized)) + slideInVertically(tween(400, 90, Motion.Emphasized)) { it / 60 }).togetherWith(fadeOut(tween(90))) },
        label = "fadeThrough", modifier = Modifier.weight(1f)) { (net, page) ->
        // Inside a tool the dock is hidden: the page needs no room kept for it under its content.
        CompositionLocalProvider(LocalDockSpace provides if (page is Page.ToolPage) 24.dp else 128.dp) { PageBody(vm, net ?: Network.Wifi, page) }
    }
} }
```
- Page-to-page moves inside an open page are an M3 **fade-through** (`AnimatedContent`).
- Opening and closing from or to Home is the container transform (§4.4).
- The top bar matches spec 04 §4.2: 64 dp; `arrow_back`; title `gs(22,28,500)`; subtitle `rf(12,16)`; trailing 48 dp action or spacer.
- Spec 02's Connexion uses a close-only bar. Add a `closeOnly` flag, or a per-page `leadingIcon` (`Sym.Close`).

**`PageColumn`**
```kotlin
val nav = WindowInsets.navigationBars.asPaddingValues()
Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
    .padding(PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = LocalDockSpace.current + nav.calculateBottomPadding())),
    verticalArrangement = Arrangement.spacedBy(12.dp)) {
    LocalPageTool.current?.takeIf { it.network == Network.Sdr }?.let { SdrAdviceBanner(it) }      // drop
    CompositionLocalProvider(LocalCardEntrance provides true) { content() }                     // SectionCards fadeUp on entry
}
```
Spec Réglages main padding is 4 / 16 / 40 with gap 0 (see §12 delta). Keep 12 for the device pages.

**`PageBody`**
1. Settings → `SettingsScreen(vm)`; Changelog → `ChangelogScreen(vm)`. These return early, so blockers do not apply.
2. `blocker = vm.blockers.value[net]`. If `blocker != null && !mobileInternet && (!blocker.soft || page is ToolPage)` → `BlockedPage(net, blocker)`. A soft blocker blocks only tool pages; a hard blocker blocks everything.
3. ToolPage with `rememberInternetAvailability(vm).why(tool) != null` → `UnavailableTool` (radio: drop).
4. A Wi-Fi tool page on Android 17 requests `PermGroup.LocalNetwork` up front when it is not permanently denied: `LaunchedEffect(Unit) { if (LocalNetwork !in perms && !actions.isPermanentlyDenied(LocalNetwork)) actions.request(LocalNetwork) }`. **Allcast: do this on Home / at discovery start**; discovery needs it everywhere.
5. `CompositionLocalProvider(LocalPageTool provides tool) { PageContent(vm, net, page) }`.

**`PageContent`**
- `Dashboard → when (net) { … }`, `Tools → ToolsPage(net, vm)`, `ToolPage → ShowingTool(tool); when (tool) { … }`, plus the routes.
- The pattern to keep: each tool composable receives its **VM-owned controller** (`vm.tools.x`) and the flows it needs, and permission gating is passed as `permitted` / `onGrant` lambdas built from `vm.permissions` and `LocalActions`.
- Allcast: `Screen → ScreenPage(vm, device)`, `Media → MediaPage(vm, device)`, and `Sub(s) → when (s) { Connection, Pin, Session, SessionInfo, Player, Browser, Miracast, AddIp, ConnectionLost, Protected }`.

**`BlockedPage(net, blocker)`**
- `group` maps the permission blockers to `PermGroup`. `denied = group != null && actions.isPermanentlyDenied(group)`; `d = pageBlock(net, blocker, denied)`.
- The secondary action opens Wi-Fi settings, Bluetooth settings, or else `openAppSettings`.
- Layout: `Box(Modifier.fillMaxSize().padding(bottom = 96.dp), Center) { StatePanel(icon, title, message, primary = d.primary?.let { PanelAction(it, d.primaryIcon) { if (denied) actions.openAppSettings() else actions.resolve(blocker) } }, secondary) }`.
- `ComingSoon` and `UnavailableTool` use the same Box + `StatePanel` with `primary = null`.

`StatePanel` (`ui/components/StatePanel.kt`) is reused by Allcast's Etat-wifi and Etat-aucun-appareil:
- `Column(modifier.fillMaxWidth().heightIn(min = 600.dp).padding(horizontal = 16.dp).fadeUp(), CenterHorizontally, Arrangement.Center)`.
- `ShapeBadge(icon, cookieShape(), 120.dp, cs.surfaceContainerHighest, cs.onSurfaceVariant, 52.dp, spinMs = 40_000)`.
- Title `Text(Modifier.padding(top = 28.dp), gs(26, 32, 500), Center)`; message `Text(Modifier.padding(top = 10.dp).widthIn(max = 300.dp), rf(15, 22), onSurfaceVariant, Center)`.
- `PillButton(primary.label, primary.onClick, Modifier.padding(top = 28.dp), icon = primary.icon)`.
- Secondary: `Box(padding(top = 8.dp)) { TextAction(label, onClick, trailingIcon = null) }`.
- These are exactly the spec values. In Allcast, under the Home header, drop `heightIn(min = 600)` and centre in the remaining space with `padding(bottom = 72.dp)`.

---

## 15. `ui/pages/ToolsPage.kt` (429 lines): the network's tools tab plus global tool search
```kotlin
private data class ToolEntry(val tool: Tool, val title: String, val subtitle: String, val icon: String = tool.icon)
private val comingSoon = emptySet<Tool>()
private data class ToolGroup(val title: String, val items: List<ToolEntry>, val icon: String? = null)
private fun sdrGroup(title: Int, icon: String, vararg items: ToolEntry): ToolGroup             // drop
/** The category opened on each radio, for this run of the app only. */
private object CategoryMemory { val chosen = mutableStateMapOf<Network, String>() }
private fun groups(net, connectedDevice, servingLabel): List<ToolGroup>   // themed() sorted by Collator per group
private fun themed(net, connectedDevice, servingLabel): List<ToolGroup>   // ALL radio content: drop
private fun featuredSubtitle(net, servingLabel, radio = null): String; @Composable private fun featuredBadge(net, vm): String?   // drop
@Composable fun ToolsPage(net: Network, vm: MainViewModel)
data class ToolHit(val network: Network, val tool: Tool, val title: String, val subtitle: String, val icon: String)
fun allToolHits(): List<ToolHit>
fun searchTools(all: List<ToolHit>, query: String): List<ToolHit>
```
**`ToolsPage` layout**, reusable for Allcast's Écran tab (hero) and Médias tab (tile grid):
- Featured hero, shown when no category is open:
  - `Column(Modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(acc.container).clickable { open(net.featured) }.padding(20.dp))`.
  - First Row (SpaceBetween, Top): `ShapeBadge(featured.icon, cookieShape(), 72.dp, acc.accent, acc.onAccent, 34.dp, spinMs = 30_000)` and an optional badge `Box(clip(RoundedCornerShape(14.dp)).background(cs.surface).padding(horizontal = 10.dp, vertical = 5.dp)) { Text(badge, rf(12,18,600), onSurface) }`.
  - `Text(featured.title, Modifier.padding(top = 16.dp), gs(26, 32, 500), acc.onContainer)`.
  - Subtitle: `Modifier.padding(top = 2.dp).graphicsLayer { alpha = 0.85f }`, `rf(14,20)`.
  - `Row(fillMaxWidth.padding(top = 14.dp), Arrangement.End) { PillButton(S(launch), { open(featured) }, icon = Sym.PlayArrow, height = 48.dp) }`.
- Categories (when there are more than 1 group): `SectionTitle(S(sdr_categories))`, then a `TileGrid(shownGroups)` of tiles. Each tile has a `LeadingIcon` (`surfaceContainerHighest` bg, `acc.accent` fg, `RoundedCornerShape(14.dp)`) and a count chip (`RoundedCornerShape(10.dp)`, `acc.container`, `padding(8,3)`, `rf(12,16,600)`). A tap sets `CategoryMemory.chosen[net] = title`. When a category is open, `BackHandler { CategoryMemory.chosen.remove(net) }` plus an "All categories" back link (an `ArrowBack` 22 in accent and `rf(14,20,600)` accent text).
- Tool tiles: `SectionTitle(g.title)`, then `TileGrid(g.items) { e, mod -> Column(mod.fadeUp(60).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainerLow).then(if (soon) graphicsLayer { alpha = 0.5f } else clickable { open(e.tool) }).padding(16.dp)) { LeadingIcon(e.icon, cs.surfaceContainerHighest, acc.accent, shape = RoundedCornerShape(14.dp)); Spacer(Modifier.weight(1f, fill = false).heightIn(min = 12.dp)); Text(e.title, padding(top = 12), rf(15,20,600), maxLines 2); Text(note ?: e.subtitle, padding(top = 2), rf(12,16, if (soon) 600 else 400), color = if (soon) acc.accent else onSurfaceVariant, maxLines 2) } }`.
- `TileGrid(items, gap = 8.dp)` lays out 2 per row with `Row(Modifier.height(IntrinsicSize.Min))`, and each tile gets `weight(1f).fillMaxHeight()`. A lone item gets a Spacer.

**Search ranking** (keep for the Allcast device and media search):
```kotlin
private fun fold(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()
private val splitter = Regex("[^\\p{L}\\p{N}]+")
private fun words(s: String) = fold(s).split(splitter).filter { it.isNotEmpty() }
/** Every word of [query] must start a word of name/description/radio, accents and case aside; name-only matches first. */
fun searchTools(all: List<ToolHit>, query: String): List<ToolHit> {
    val asked = words(query); if (asked.isEmpty()) return emptyList()
    fun hits(text: String): Boolean { val w = words(text); return asked.all { q -> w.any { it.startsWith(q) } } }
    return all.filter { hits("${it.title} ${it.subtitle} ${it.network.label}") }.sortedBy { if (hits(it.title)) 0 else 1 }
}
```
`allToolHits()` lists each network's featured tool first, then its grouped entries, `distinctBy { network to tool }`.

For Allcast, generalise to `SearchHit(kind: Device|Media, key, title, subtitle, protocol?, icon/thumbnail, tag)` and search over `"$title $subtitle $tag"`. The spec query "salon" matches "TV du salon – Philips", the "Salon · DLNA" subtitle, and so on.

---

## 16. `ui/tools/ToolKit.kt` (391 lines): shared tool-page widgets (port all of it; it is generic)
```kotlin
/** Shared state machine of every tool. */
enum class Phase { Idle, Running, Results, Empty, Error }
val Phase.active get() = this == Phase.Running || this == Phase.Results
val Phase.form get() = this == Phase.Idle || this == Phase.Error
fun mono(size: Number, line: Number = size.toFloat() * 1.5f, weight: Int = 400): TextStyle   // FontFamily.Monospace
@Composable fun HostInputField(value: String, onValueChange: (String) -> Unit, label: String, icon: String = Sym.Dns,
    recent: List<String> = emptyList(), keyboardType: KeyboardType = KeyboardType.Uri, onDone: () -> Unit = {})
@Composable fun ParamCard(content: @Composable ColumnScope.() -> Unit)
@Composable fun ParamRow(label: String, subtitle: String? = null, first: Boolean = false, trailing: @Composable () -> Unit)
@Composable fun Stepper(value: Int, onDec: () -> Unit, onInc: () -> Unit)
@Composable fun HeroCard(modifier: Modifier = Modifier, padding: Dp = 20.dp, content: @Composable ColumnScope.() -> Unit)
enum class BtnKind { Fill, Outline, OutlineOnSurface, Big }
data class ToolButton(val text: String, val icon: String, val kind: BtnKind = BtnKind.Fill, val onClick: () -> Unit)
@Composable fun RowScope.ToolBtn(b: ToolButton, grow: Boolean = true)
@Composable fun ToolButtons(vararg buttons: ToolButton, modifier: Modifier = Modifier)
@Composable fun StartButton(text: String, icon: String = Sym.PlayArrow, enabled: Boolean = true, onClick: () -> Unit)
@Composable fun ToolError(icon: String, title: String, message: String, button: String, onClick: () -> Unit)
@Composable fun ToolEmpty(icon: String, title: String, message: String, button: String?, onClick: () -> Unit = {})
@Composable fun rememberProgress(fraction: Float): State<Float>
@Composable fun ProgressBar(fraction: Float, modifier: Modifier = Modifier, track: Color = cs.surfaceContainerHighest, height: Dp = 8.dp)
@Composable fun IndeterminateBar(modifier: Modifier = Modifier)
@Composable fun Spinner(size: Dp = 28.dp)
@Composable fun ProgressRing(fraction: Float, label: String, size: Dp = 96.dp, stroke: Dp = 10.dp, track: Color = cs.surface)
@Composable fun HeroTile(value: String, label: String, modifier: Modifier = Modifier)
@Composable fun HeroChip(text: String, dot: Color, blink: Boolean = false)
@Composable fun HeroMetric(value: String, unit: String, size: Int = 56, modifier: Modifier = Modifier)
@Composable fun LogCard(title: String, lines: List<Pair<String, Color?>>)
```
Exact visuals:
- **HostInputField** (use it for Ajout-IP):
  - Column `spacedBy 10`.
  - Field Row: `clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 4.dp)).background(cs.surfaceContainerHigh)`, a 2 dp accent underline drawn by `drawBehind { drawRect(acc.accent, Offset(0f, size.height - 2.dp.toPx()), Size(size.width, 2.dp.toPx())) }`, `.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 6.dp)`, `spacedBy 12`.
  - Contents: a 24 dp icon in `onSurfaceVariant`; a Column (weight 1) with the label in `rf(12,16,500)` accent and a `BasicTextField` (`rf(16,24)`, `singleLine`, accent cursor, `KeyboardOptions(keyboardType, imeAction = ImeAction.Go, autoCorrectEnabled = false)`, `onGo = onDone`); and a clear button (40 dp circle, `Sym.Cancel` 22) when not empty.
  - Recent chips: a horizontally scrolling Row (`spacedBy 8`) of chips: h32, `RoundedCornerShape(8.dp)`, 1 dp `outlineVariant` border, `padding(start = 8, end = 12)`, `Sym.History` 18 plus text in `rf(13,18,500)`.
- **ParamCard**: `clip(24).background(surfaceContainerLow).padding(horizontal = 16, vertical = 4)`. **ParamRow**: a `Hairline()` unless first, then a Row with `heightIn(min = 64)`, `spacedBy 12`, label `rf(15,20,500)`, subtitle `rf(12,16)`.
- **Stepper**: `clip(20).background(surfaceContainerHigh).padding(4)`, `spacedBy 4`. Minus is a 36 dp circle in `surface` with `Sym.Remove` 20; the value is `gs(18,24,600,tnum)` with `widthIn(min = 36)`; plus is a 36 dp circle in accent with `Sym.Add` 20 in `onAccent`. Both buttons have `Role.Button`.
- **HeroCard**: `LocalContentColor = acc.onContainer`; `modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(acc.container).padding(padding)`.
- **ToolBtn**: radius 28; Fill/Big → accent / onAccent; Outline → transparent, onContainer, onContainer border; OutlineOnSurface → transparent, accent, `cs.outline` border. Height 56 for Big, 48 otherwise; `padding(horizontal = 18)`; `spacedBy(8, CenterHorizontally)`; filled 20 dp icon; `rf(Big ? 16 : 15, 20, 600)`. **ToolButtons**: a Row (`spacedBy 8`) with each button at `weight(1)`.
- **StartButton**:
  - 56 dp full-width pill, radius 28.
  - bg and fg animate over `tween(250)` between accent / onAccent and `onSurface` at 12 % / 38 % when disabled.
  - Content is `AnimatedContent(icon to text)` with `(fadeIn(tween(220, 60)) + scaleIn(tween(220, 60), initialScale = 0.92f)).togetherWith(fadeOut(tween(90)))`: a 22 dp filled icon and `rf(16,20,600)`.
  - Good for "Dupliquer l’écran" / "Arrêter".
- **ToolError**: `fadeUp`, radius 24, `errorContainer`, padding 16, `spacedBy 12`. A filled 24 dp icon; title `rf(15,20,600)`; message `rf(13,18)`; a button that is a 40 dp pill (radius 20, `cs.error`, `padding(horizontal = 16)`, `rf(14,20,600)` in `onError`) with `padding(top = 12)`.
- **ToolEmpty**: `fadeUp`, radius 32, `surfaceContainerLow`, `padding(24, 32)`, centred. `ShapeBadge(icon, cookie, 96, surfaceContainerHighest, onSurfaceVariant, 44, spinMs = 40_000)`; title with `padding(top = 18)` in `gs(22,28,500)`; message with `padding(top = 8)`, `widthIn(max = 300)`, `rf(14,20)`; optional button: 48 dp, radius 24, `acc.container`, `padding(horizontal = 22)`, `rf(15,20,600)` in `onContainer`.
- **rememberProgress**: eases forward with `Motion.standard()` and **snaps back** when the target decreases by more than 0.001. **ProgressBar**: track radius h/2, fill `fillMaxWidth(f)` in accent.
- **IndeterminateBar**: 4 dp high; a 40 %-wide segment sweeps from -0.4 to 1 over `tween(1400, Emphasized)`.
- **Spinner**: 28 dp; the track circle in `surfaceContainerHighest` with a 3 dp stroke; a 90° accent arc rotating 360° in 800 ms linear.
- **ProgressRing**: 96 dp with a 10 dp stroke; the arc starts at -90°; the label is `gs(22,28,600,tnum)`.
- **HeroTile**: radius 18, `surface`, `padding(12,10)`, value `gs(24,30,500,tnum)`, label `rf(12,16)`. **HeroChip**: h28, radius 14, `surface`, `padding(h10)`, an 8 dp dot (BlinkDot at 1200 ms when blinking), `rf(12,16,600)`. **HeroMetric**: value `gs(size, size+4, 500, -1.5f, tnum)` and unit `rf(18,24,500)` with `padding(bottom = size/8)`. These fit Session-infos metrics like "12:47 · 8,4 Mb/s".
- **LogCard**: radius 24, `surfaceContainerLow`; title `rf(14,20,600)` in accent; lines `mono(11.5f, 22)`.

---

## 17. `ui/tools/ToolsHub.kt` (150 lines): VM-owned controllers
```kotlin
/** One controller per tool, owned by the ViewModel so a scan survives navigating away and back. */
class ToolsHub(private val app: AntApplication, private val scope: CoroutineScope) {
    val ping by lazy { PingController(scope) } ...                         // `by lazy` = created on first use
    // One radio, one tool at a time: starting one stops the others (those created so far).
    private val sdrStops = LinkedHashMap<String, () -> Unit>()
    private fun takeSdr(owner: String) { SdrHealth.owner = owner; for ((name, stop) in sdrStops.entries.toList()) if (name != owner) stop() }
    private fun <T> sdrTool(owner: String, stop: (T) -> Unit, make: (() -> Unit) -> T): Lazy<T> = lazy {
        make { takeSdr(owner) }.also { c -> sdrStops[owner] = { stop(c) }; sdrActive[owner] = activeOf(c as Any) } }
    private val sdrActive = mutableStateMapOf<String, () -> Boolean>()
    private fun activeOf(c: Any): () -> Boolean   // reflection on getRunning/getStarting
    private fun receivingTool(): String?
    init { SdrSession.stopAll = { scope.launch { sdrStops.values.toList().forEach { it() } } }
           scope.launch { snapshotFlow { receivingTool() }.collect { name -> SdrSession.update(app, name) } } }   // foreground notification
    val spectrum: SpectrumController by sdrTool("Spectrum", { it.stop() }) { SpectrumController(app.sdr, scope, it) } ...
    val skyView = mutableStateOf(SkyView.Sky)
}
```
- Every controller is radio-specific: **drop all of them**.
- **Pattern to keep** for Allcast as `CastHub(app, viewModelScope)`:
  - controllers are created lazily and scoped to the VM, so a session survives navigation;
  - an **exclusive owner**: `takeSession(owner)` stops any other running protocol session (Cast, AirPlay, DLNA, Browser), using the `make { take(owner) }` lazy factory;
  - a `snapshotFlow { activeSession() }` that drives a foreground-service notification ("Diffusion en cours" with a Stop action that calls `stopAll`; spec 04 §5);
  - mirror and audio capture are owned by a `mediaProjection` foreground service (`foregroundServiceType="mediaProjection"`).
- Replace the reflection in `activeOf` with an interface: `interface SessionController { val active: Boolean; fun stop() }`.

---

## 18. `data/SettingsRepository.kt` (76 lines): DataStore Preferences
```kotlin
enum class ThemeMode { System, Light, Dark }
enum class Units { Metric, Imperial }            // drop
enum class SignalDisplay { Dbm, Percent }        // drop
data class AppSettings(
    val theme: ThemeMode = ThemeMode.System,
    /** Always on: colours follow the wallpaper (Material You). */
    val dynamicColor: Boolean = true,             // NOT persisted in ART
    val units: Units = Units.Metric, val signal: SignalDisplay = SignalDisplay.Dbm,   // drop
    /** Fixed at one second. */ val refreshSeconds: Float = 1f,                          // drop (+ refreshMillis getter)
    val haptics: Boolean = true,
    val keepAwake: Boolean = false,
    /** Short tones …; off unless switched on. */ val soundCues: Boolean = false,       // drop
    val onboardingDone: Boolean = false,
    /** Permission groups already requested once, to detect a permanent denial. */
    val askedPermissions: Set<String> = emptySet(),
) { val refreshMillis: Long get() = (refreshSeconds * 1000).toLong() }
private val Context.store: DataStore<Preferences> by preferencesDataStore("settings")
class SettingsRepository(private val context: Context) {
    private object K {
        val theme = stringPreferencesKey("theme"); val units = stringPreferencesKey("units"); val signal = stringPreferencesKey("signal")
        val haptics = booleanPreferencesKey("haptics"); val awake = booleanPreferencesKey("keep_awake"); val cues = booleanPreferencesKey("sound_cues")
        val onboarding = booleanPreferencesKey("onboarding_done"); val asked = stringSetPreferencesKey("asked_permissions")
    }
    val settings: Flow<AppSettings> = context.store.data.map { p -> val d = AppSettings(); AppSettings(
        theme = p[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: d.theme,   // enums stored by name, unknown → default
        ..., haptics = p[K.haptics] ?: d.haptics, keepAwake = p[K.awake] ?: d.keepAwake, soundCues = p[K.cues] ?: d.soundCues,
        onboardingDone = p[K.onboarding] ?: d.onboardingDone, askedPermissions = p[K.asked] ?: d.askedPermissions) }
    suspend fun setTheme(v: ThemeMode) = context.store.edit { it[K.theme] = v.name }
    suspend fun setUnits(v: Units); suspend fun setSignal(v: SignalDisplay)                          // drop
    suspend fun setHaptics(v: Boolean) = context.store.edit { it[K.haptics] = v }
    suspend fun setKeepAwake(v: Boolean) = context.store.edit { it[K.awake] = v }
    suspend fun setSoundCues(v: Boolean)                                                              // drop
    suspend fun setOnboardingDone(done: Boolean = true) = context.store.edit { it[K.onboarding] = done }
    suspend fun markAsked(group: String) = context.store.edit { it[K.asked] = (it[K.asked] ?: emptySet()) + group }
}
```
Exposure path:
- `SettingsRepository.settings: Flow` → `MainViewModel.settings: StateFlow<AppSettings?>` (Eagerly, null) → `AntApp` → `AntTheme(settings)` → `LocalAppSettings`.
- Composables read `AntTheme.settings`. Writes go through `vm.updateSettings { setX(...) }`. There is no optimistic local state: the DataStore round trip updates the UI.

**Allcast keys** (DataStore name `"settings"`):

| Key | Type | Default |
|---|---|---|
| `theme` | String (enum name) | `System` |
| **`dynamic_color`** | Boolean | `true` (new, plus `setDynamicColor`; the spec shows a switch) |
| `haptics` | Boolean | `true` |
| `keep_awake` | Boolean | spec draws it on; ART defaults to false (choose) |
| `onboarding_done` | Boolean | `false` |
| `asked_permissions` | StringSet | empty |
| `quality` | String enum `Auto \| Smooth \| High` | `Auto` |
| `max_resolution` | String enum `P720 \| P1080 \| P2160` | `P1080` (the spec selection) |
| `tv_audio` | Boolean | `true` |
| `protocol_order` | String, comma-joined `Protocol` names | `GoogleCast,AirPlay,Dlna,Miracast,Browser` |
| `favorites` | StringSet of device ids | empty |
| `last_device` | String | for "Recommandé" and "utilisée hier soir" (or keep this in a device store) |

Saved and renamed devices are probably better in a separate DataStore or JSON store.

---

## 19. `data/Permissions.kt` (59 lines) and `data/HistoryStore.kt` (26 lines)
```kotlin
enum class PermGroup(val permissions: List<String>) {
    Location(listOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)),
    Nearby(buildList { add(BLUETOOTH_SCAN); add(BLUETOOTH_CONNECT); if (SDK_INT >= 33) add(NEARBY_WIFI_DEVICES) }),
    Phone(listOf(READ_PHONE_STATE)),
    /** Talking over the SDR's transmitter. */ Microphone(listOf(RECORD_AUDIO)),
    /** Android 17 blocks the local network (LAN scan, ping, ports…) without it, and shows a device picker instead. */
    LocalNetwork(if (SDK_INT >= 37) listOf(Manifest.permission.ACCESS_LOCAL_NETWORK) else emptyList()),
    Notifications(if (SDK_INT >= 33) listOf(POST_NOTIFICATIONS) else emptyList()),
}
data class PermissionSnapshot(val granted: Set<PermGroup>) {
    operator fun contains(g: PermGroup) = g in granted
    val location get() = PermGroup.Location in granted; val nearby get() = ...; val phone get() = ...
}
open class PermissionsRepository(private val context: Context) {
    private val _state = MutableStateFlow(read()); open val state: StateFlow<PermissionSnapshot> = _state.asStateFlow()
    open fun refresh() { _state.value = read() }
    fun has(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    private fun read(): PermissionSnapshot = PermissionSnapshot(PermGroup.entries.filter { g -> when (g) {
        PermGroup.Location -> has(ACCESS_FINE_LOCATION)          // precise location is what counts
        else -> g.permissions.all(::has)                        // empty list → granted (nothing to ask on this API)
    } }.toSet())
}
```
- Permission state is a **polled snapshot**. It is refreshed in `onResume` and in the request launcher callback. No listener is involved.
- Allcast groups:
  - `LocalNetwork` (same definition; needs the `ACCESS_LOCAL_NETWORK` manifest entry).
  - `Notifications` (same).
  - `Microphone(listOf(RECORD_AUDIO))`, **repurposed**: `AudioPlaybackCaptureConfiguration` ("Son sur la TV" while mirroring) requires `RECORD_AUDIO`. Ask for it when the user enables TV sound or starts the first mirror.
  - `Media(if (SDK >= 33) listOf(READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_AUDIO) else listOf(READ_EXTERNAL_STORAGE))` for the Médias gallery. Treat Android 14's `READ_MEDIA_VISUAL_USER_SELECTED` partial access as granted-partial.
  - Possibly `NearbyWifi(NEARBY_WIFI_DEVICES)` if Wi-Fi Direct or P2P is used for Miracast (likely not: Miracast redirects to the system).
  - Drop Location, Nearby (BT), Phone. Keep the `PermissionSnapshot` helpers for the new groups.
- Screen capture is **not** a permission group. It is MediaProjection consent, asked on each mirror (the spec's "À chaque fois" tag). It needs `FOREGROUND_SERVICE` plus `FOREGROUND_SERVICE_MEDIA_PROJECTION` in the manifest.

**HistoryStore** (`open class HistoryStore(context)`) only deletes legacy files (`history.json`, `signal.csv`, `nmea/`) once per process under a `Mutex`, via `suspend fun purgeLegacyFiles()`. It keeps nothing. **Drop it** from Allcast: there is no legacy data. The device and last-used memory is a new store (§18).

---

## 20. Cross-cutting explanations

### 20.1 Navigation (no library)
- **State.** One `MutableStateFlow<NavState>` in the VM. `NavState(network, page)` encodes both the **home selection** (`network != null` while `page == Home` means a selected card) and the **open page**.
- **Rendering**:
  - `AntApp` gates on `onboardingDone`.
  - `MainShell` always composes Home (until it is fully covered), the page layer (whenever `shown != null`) and the dock overlay.
  - `PageHostContent` picks the body with a `when` on `page`, inside an `AnimatedContent` fade-through.
  - Search is a `Dialog` driven by local `rememberSaveable` state in `HomeScreen`.
  - Update UI and the snackbar are overlays in `AntApp`.
- **Back stack**, in priority order:
  1. `ToolBackStack`, filled by `ToolBack(enabled) { … }` inside a tool. It is checked by the system back and by the top-bar arrow.
  2. The VM `trail` of pages visited inside the network (`vm.back(fallback)`).
  3. The static parent hierarchy `parentPage(page)`.
  4. On Home with a selection: deselect.
  5. Otherwise the system handles back.
  6. `ToolsPage` also uses a local `BackHandler` for its open category.
- **Moves**:
  - Card tap: `select()`.
  - Dock: `onTab` / `onHome`.
  - Settings: `navigate { copy(network = null, page = Settings) }`.
  - Changelog: from Settings.
  - Search hit: `navigate { copy(network = n, page = ToolPage(t)) }`.
  - Notification: `MainActivity.open`.
  - In-page links: `vm.navigate { it.copy(page = Page.ToolPage(tool, arg)) }`, where `arg` carries an id such as a MAC or an IP.
- **Allcast `NavState`** (proposal):
  ```kotlin
  data class NavState(val device: String? = null /* device key; "browser" for the web receiver */, val page: Page = Page.Home)
  sealed interface Page { Home; Screen; Media; data class Sub(val screen: SubScreen, val arg: String? = null); Settings; Changelog }
  ```
  The accent is `devices[nav.device]?.protocol ?: Protocol.GoogleCast`. Keep `navigate` / `back` / `backTarget` / `trail` exactly as in §3.3.

### 20.2 Container transform card → page
This is a custom transform: a `graphicsLayer` clip to an interpolated absolute `RoundRect`, a background lerp from the card's container to `surface`, a delayed content fade, and the page laid out full-size from frame 0. It uses no shared-element API. Card bounds come from `onGloballyPositioned { boundsInRoot() }` into a `SnapshotStateMap` that is hoisted into `MainShell`. The Settings and Changelog pages slide in from 25 % to the right and fade. Details and timings are in §4.4.

### 20.3 Predictive back
- Manifest: `enableOnBackInvokedCallback="true"`.
- `PredictiveBackHandler` is enabled only when back would close the page to Home. It feeds `BackEventCompat.progress` into `back`, which scales the page to `1 - 0.1·progress` and rounds its corners to `28dp·progress`.
- A `threshold` haptic fires once past 0.3.
- On commit, `closePage()` runs and the close animation starts **from the scaled state** (`back` is only reset after the shrink).
- On cancel, `back.animateTo(0f, Motion.standard())` and the `CancellationException` is rethrown.
- All other backs use a plain `BackHandler` with no preview.

### 20.4 Home grid, selection and dock
- The grid is 2 columns, `chunked(2)`, with equal-height rows from `IntrinsicSize.Min` and a `fillMaxHeight` minimum of 184 dp.
- Selected: scale 1.03, a 3 dp accent ring offset 3 dp, 10 dp shadow in the rose-tinted shadow colour. Others are dimmed (alpha 0.5, scale 0.96).
- Tapping empty space or pressing back deselects; tapping the selected card opens it.
- The dock appears (spring 0.6 / 500, rising from 180 dp below) as soon as a card is selected, on Home too. Its leading button is ✕ (deselect) on Home and ⊞ (close page) on pages. It hides inside tools, Settings and Changelog with `tween(350, EmphasizedAccelerate)`. The 150 dp gradient scrim travels with it at 0.8× its offset. The dock squashes when the network changes, and its tab pills animate their width (`Motion.standard()`) and crossfade between outline and filled icons.
- Page content keeps `LocalDockSpace = 128.dp` of bottom room (24 dp in tools).

### 20.5 Search UI
A full-screen `Dialog` (`decorFitsSystemWindows = false`, edge-to-edge insets including the IME) with a 56 dp pill field, auto-focus, IME Search that picks the first hit, a hint state with a count, an empty state, and grouped result rows that rise once. Matching is word-prefix, accent- and case-insensitive, with title matches first. See §9 and §15.

### 20.6 Settings persistence and exposure
DataStore `"settings"` → `Flow<AppSettings>` → `StateFlow<AppSettings?>` (Eagerly, null until the first read) → `LocalAppSettings` through `AntTheme`. Writes use `vm.updateSettings { setX() }`. The `"updates"` SharedPreferences (`last_check`) belongs to the updater. Keys are listed in §18.

### 20.7 Onboarding and permission requests
- A 3-page `HorizontalPager` gated by `onboarding_done`. Skip and finish both set it.
- Permission rows call `actions.request(group)`:
  1. A group with no permissions on this API just refreshes.
  2. A permanently denied group (asked before, and Android no longer shows a rationale) opens app settings and toasts.
  3. Otherwise the group is added to `asked_permissions` and `RequestMultiplePermissions` is launched; its callback refreshes the snapshot.
- Rows update live from `vm.permissions`.
- After onboarding, missing permissions show as blocked cards or pages, and in the Settings Permissions section.

### 20.8 Haptics toggle
`ui/theme/Theme.kt`:
```kotlin
class Haptics(private val view: View, private val enabled: Boolean) {
    private fun perform(constant: Int) { if (enabled) view.performHapticFeedback(constant) }
    fun tick() = perform(HapticFeedbackConstants.CLOCK_TICK)
    fun segment() = perform(if (SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else CLOCK_TICK)
    fun confirm() = perform(HapticFeedbackConstants.CONFIRM)
    fun longPress() = perform(HapticFeedbackConstants.LONG_PRESS)
    fun threshold() = perform(if (SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else CLOCK_TICK)
}
val LocalHaptics = staticCompositionLocalOf<Haptics> { error("Haptics not provided") }
// in AntTheme: val haptics = remember(view, settings.haptics) { Haptics(view, settings.haptics) }
```
`view.performHapticFeedback` also respects the system "touch feedback" setting. Uses:

| Haptic | Where it fires |
|---|---|
| `tick` | first selection, dock home button, check-again button, filter chips |
| `segment` | switching selection, `SegmentedRow` option |
| `confirm` | opening a page, onboarding Allow |
| `threshold` | predictive back past 30 % |

The Allcast toggle row is "Retour haptique" in the Application section.

### 20.9 Theme mode and dynamic colours
`ui/theme/Theme.kt` and `Color.kt`:
```kotlin
@Composable fun isDarkTheme(settings: AppSettings): Boolean = when (settings.theme) { System -> isSystemInDarkTheme(); Light -> false; Dark -> true }
@Composable fun AntTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val dark = isDarkTheme(settings)
    val scheme = when { !settings.dynamicColor -> staticColorScheme(dark); dark -> dynamicDarkColorScheme(context); else -> dynamicLightColorScheme(context) }
    val netColors = remember(scheme.primary, dark, settings.dynamicColor) {
        if (settings.dynamicColor) harmonizedNetworkColors(scheme.primary, dark) else if (dark) NetworkColorsDark else NetworkColorsLight }
    MaterialExpressiveTheme(colorScheme = scheme.animated(), typography = AntTypography, shapes = AntShapes, motionScheme = MotionScheme.expressive()) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface,   // Text without colour would be black
            LocalNetworkColors provides netColors, LocalHaptics provides haptics, LocalAppSettings provides settings,
            LocalAccent provides netColors.wifi, content = content)
    }
}
@Composable fun ProvideAccent(network: Network, content: @Composable () -> Unit)   // 4 roles each animateColorAsState(tween(350, Emphasized))
private fun ColorScheme.animated(): ColorScheme   // 17 roles animate with tween(400, Emphasized) on theme/wallpaper change
val cs @Composable get() = MaterialTheme.colorScheme
fun harmonizedNetworkColors(primary: Color, dark: Boolean): NetworkColors   // MaterialColors.harmonize(base, primary) → MaterialColors.getColorRoles(h, !dark)
fun staticColorScheme(dark: Boolean): ColorScheme = if (dark) NeutralDark else NeutralLight
```
- `object AntTheme { net; accent; haptics; settings }` are `@Composable` getters over the CompositionLocals.
- `Motion`:
  - `Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)`
  - `EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)`
  - `standard() = spring(0.8f, 380f)`
  - `bouncy() = spring(0.6f, 500f)`
  - `emphasized(ms, delay) = tween(ms, delay, Emphasized)`
- `AntShapes`: extraSmall 4, small 8, medium 12, large 20, largeIncreased 24, extraLarge 28, extraLargeIncreased 32.
- Palettes, all hex (light / dark):
  - **Rose** (seed `#8C4A5A`): `RoseLight` primary `#8C4A5A` on `#FFFFFF`, primaryContainer `#FFD9E0` on `#3A0718`, secondary `#75565C`, secondaryContainer `#FFD9E0` / `#2B151A`, tertiary `#7B5733`, tertiaryContainer `#FFDCBE` / `#2C1600`, error `#BA1A1A`, errorContainer `#FFDAD6` / `#410002`, background = surface `#FFF8F7` on `#22191B`, surfaceVariant `#F3DDE0`, onSurfaceVariant `#524345`, surfaceContainerLowest `#FFFFFF`, Low `#FCF0F1`, (default) `#F6EAEB`, High `#F1E4E5`, Highest `#EBDEE0`, outline `#847375`, outlineVariant `#D7C1C4`, inverseSurface `#382E30`, inverseOnSurface `#FEEDEF`, inversePrimary `#FFB1C1`.
  - `RoseDark`: primary `#FFB1C1` on `#551D2D`, primaryContainer `#713343` / `#FFD9E0`, secondary `#E4BDC3` on `#43292E`, secondaryContainer `#5C3F44`, tertiary `#EDBD91` on `#462A09`, tertiaryContainer `#60401E`, error `#FFB4AB` on `#690005`, errorContainer `#93000A` / `#FFDAD6`, surface `#191113` on `#EFDFE1`, surfaceVariant `#524345`, onSurfaceVariant `#D7C1C4`, containers Lowest `#140C0E`, Low `#22191B`, (default) `#261D1F`, High `#312829`, Highest `#3C3234`, outline `#9F8C8F`, outlineVariant `#524345`, inverseSurface `#EFDFE1`, inverseOnSurface `#382E30`, inversePrimary `#8C4A5A`.
  - **Neutral** (`RoseLight.copy`): primary `#455E83`, primaryContainer `#D6E3FF` / `#001B3D`, secondary `#565F71`, secondaryContainer `#DAE2F9` / `#131C2B`, surface `#F8F9FB` on `#191C20`, surfaceVariant `#E0E2EC`, onSurfaceVariant `#43474E`, containers `#F2F3F7` / `#ECEEF2` / `#E6E8EC` / `#E0E2E6`, outline `#73777F`, outlineVariant `#C3C6CF`, inverseSurface `#2E3035`, inverseOnSurface `#F0F0F7`, inversePrimary `#ADC6EE`.
  - **NeutralDark** (`RoseDark.copy`): primary `#ADC6EE` on `#133053`, primaryContainer `#2D476A` / `#D6E3FF`, secondary `#BEC6DC`, secondaryContainer `#3E4759` / `#DAE2F9`, surface `#111318` on `#E2E2E9`, surfaceVariant `#43474E`, onSurfaceVariant `#C3C6CF`, containers `#0C0E13` / `#191C20` / `#1D2024` / `#282A2F` / `#33353A`, outline `#8D9199`, outlineVariant `#43474E`, inverseSurface `#E2E2E9`, inverseOnSurface `#2E3035`, inversePrimary `#455E83`.
  - The error and tertiary roles of Neutral are inherited from Rose.
  - In ART, Rose is only the base of Neutral and is never shown. `dynamicColor` is always true (minSdk 31, so dynamic colours always exist) and Neutral is unreachable.
- **Allcast:**
  - `dynamic_color` is a real setting.
  - Off → **Rose** (the mockup palette).
  - On → `dynamic{Light,Dark}ColorScheme(context)`.
  - Neutral stays available (for example as the fallback if the dynamic scheme fails, or for a future option).
  - The spec says protocol accents are fixed brand colours that do **not** follow dynamic colour (marked ≈). ART harmonizes them toward the dynamic primary. Choose; the recommendation is the fixed `ProtocolColorsLight/Dark` from §0.3, optionally harmonized when dynamic colours are on.
- Typography (`Type.kt`):
  - `gs(size: Int, line: Int = size, weight: Int = 500, tracking: Float = 0f, tnum: Boolean = false)` uses Google Sans Flex. `rf(size: Number, line: Number = size*1.4, weight: Int = 400, tracking = 0f, tnum = false)` uses Roboto Flex. Tracking is in px, converted to em (`px / size`); `tnum` sets `fontFeatureSettings = "tnum"`.
  - `variableFamily(res)` registers weights 300–800 with `FontVariation.weight(w)`.
  - `SymbolsOutlined` and `SymbolsFilled` are the same `material_symbols_rounded.ttf` with `FontVariation.Setting("FILL", 0f / 1f)`.
  - `Symbol(name, modifier, size = 24.dp, filled = false, tint = LocalContentColor.current, description = symbolLabel(name))` renders the **ligature text** in that font (size in dp → sp; semantics replaced by the description).
  - `AntTypography`: display 57/64, 45/52, 36/44 (400); headline 32/40, 28/36, 24/32 (gs 500); titleLarge `gs(22,28,500)`; titleMedium `rf(16,24,600)`; titleSmall `rf(14,20,600)`; body `rf(16,24)`, `rf(14,20)`, `rf(12,16)`; labelLarge `rf(14,20,600)`, labelMedium `rf(12,16,600)`, labelSmall `rf(11,16,500)`.
- Fonts (`scripts/fetch_fonts.py`):
  - Roboto Flex and Google Sans Flex are fetched as `wght@300..800` from Google Fonts CSS2 and subset to a `CHARSET`: ASCII, U+00A0–U+017F (which covers NBSP, « », ·, accents) plus `‐‑–—‘’“”„•…‰‹›←↑→↓↔↕⇄−±×≈≠≤≥∞Ω€™★`. That covers every Allcast French string (`’`, `–`, `…`, NBSP).
  - The icon font is `Material+Symbols+Rounded:opsz,wght,FILL,GRAD@24,400,0..1,0&icon_names=<every "x" constant in Symbols.kt>`.
  - Re-run with `--icons` after adding a `Sym` constant (`object Sym { const val Cast = "cast" … }`; the Symbols.kt header comment says so).
  - Allcast: point `SYMBOLS` at its own `Symbols.kt`. New names needed: `cast`, `airplay`, `connected_tv`, `ondemand_video`, `live_tv`, `tv`, `language`, `screen_share`, `photo_library`, `star`, `drag_indicator`, `swap_vert`, `palette`, `high_quality`, `aspect_ratio`, `volume_up`, `mobile_lock_portrait`, `mobile_vibrate`, `release_alert`, `verified_user`, `edit`, `wifi_off`, `power_settings_new`, `lan`, `notifications`, `contrast`, `brightness_auto`, `light_mode`, `dark_mode`, `info`, `chevron_right`, `arrow_back`, `arrow_forward`, `close`, `grid_view`, `search`, `search_off`, `settings`, `help`, `check`, `check_circle`, `add`, `refresh`, `update`, `system_update`, `download`, `error`, `shield`, `cloud_off`, `newspaper`, `bug_report`, `share`, `delete`, `history`, `cancel`, `play_arrow`, `block`, `open_in_new`.

### 20.10 Keep-awake
`DisposableEffect(keepAwake) { view.keepScreenOn = keepAwake; onDispose { view.keepScreenOn = false } }` in `MainShell`. In Allcast, base it on whether a session is active.

---

## 21. Gaps and improvements to make while porting
1. **Hoist the home scroll state** into `MainShell` (§4.3). Otherwise the close transform targets stale bounds.
2. **System-bar icon colour with a forced theme**: ART never updates it. In Allcast, call `enableEdgeToEdge(statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }, navigationBarStyle = …)` from a `SideEffect` keyed on `dark`, or set `WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !dark`.
3. Remove the double `confirm` haptic on open (§4.3).
4. Onboarding `Done` compares against 4 while there are 3 permissions; base it on the list size.
5. `dynamicColor` must be persisted (§18).
6. Optionally keep `NavState` in a `SavedStateHandle` to survive process death.
7. `SegmentedRow` needs a content-proportional-width option for "Qualité par défaut".
8. Section spacing in Réglages is 0 dp in the spec, versus 8 in ART (§12).

## 22. Radio/SDR-specific parts to drop (checklist)
- **MainActivity:** the `OPEN_*` tool constants (replace them), NFC attach and detach.
- **AntApplication:** `TxSettings.init`, the notification-channel cleanup, WiGLE token sealing, and the repositories `radios`, `wifi`, `bluetooth`, `cell`, `gnss`, `tles`, `towers`, `sdr`, `weatherTles`, `amateurTles`, `nfc`, `wifiDirect`, `history`.
- **MainViewModel:** everything listed in §3.5, plus `WifiUi`, `RoamEvent`, `CellUi`, `tickerFlow` and the radio `Blocker` values. Do not port stopping work when leaving a tab.
- **AntApp:** `SoundCues`, the `onPair` / WifiBt handling, the `CellDetail` special case in `parentPage`.
- **AppActions:** Bluetooth, airplane, location, NFC and network-operator intents, `enableBluetooth`, and the CSV guard (unless exporting CSV).
- **Home:** `rememberBarsPhase`, PairTile, PairCards, the plus button, `merge`, the radio descriptions and Greetings jokes, the WifiBt badge.
- **Blockers:** all values except WifiOff / NoHardware (plus new Allcast ones).
- **Onboarding:** Location, Nearby and Phone rows, and the radio texts.
- **Settings:** Units, Signal display, Sound cues, the Location / Nearby / Phone permission rows, the OnAir licence and attribution, and the radio help text.
- **PageHost:** `LocalPageTool`, `SdrAdviceBanner`, `ShowingTool` / `ScreenShown`, `InternetAvailability`, `UnavailableTool`, `MobileInternetRoute`, `WifiToolRoute`, `BtToolRoute`, every radio route in `PageContent`, and `ComingSoon` (keep it only if needed).
- **ToolsPage:** `themed()`, `sdrGroup`, `featuredSubtitle`, `featuredBadge`, `CategoryMemory` (keep it only if Médias gets categories), SDR compatibility filtering, `p_sdr_tools_hidden`.
- **ToolsHub:** every controller, `SdrHealth`, `SdrSession`, `skyView`. Keep only the exclusive-owner and notification pattern.
- **Data:** `Units`, `SignalDisplay`, `refreshSeconds`, `soundCues`, and the PermGroups Location / Nearby / Phone (`Microphone` repurposed for audio capture); `HistoryStore` entirely.
- **Theme:** constellation colours, `nfc` and `wifiBt` roles, `NetworkColors.gps..qzss`.
- **Manifest:** all radio permissions and features, USB intent filter and `usb_devices.xml`, every foreground service (Handover, GlassesGuard, DriveTest, CellWatch, RemoteId, SdrSession, Wardrive), ARCore meta-data, `usesCleartextTraffic`. DLNA or a local HTTP server may need cleartext to LAN IPs: use a `network_security_config` limited to local addresses instead.
- **Keep in the manifest:** `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_MULTICAST_STATE` (mDNS/SSDP), `ACCESS_LOCAL_NETWORK`, `POST_NOTIFICATIONS`, `REQUEST_INSTALL_PACKAGES`, `VIBRATE`, `FOREGROUND_SERVICE` (+ `_MEDIA_PROJECTION`, `_CONNECTED_DEVICE` if needed), `RECORD_AUDIO`, the FileProvider, `InstallResultReceiver`, `enableOnBackInvokedCallback`, `singleTop`, `adjustResize`.

## 23. File mapping for the port (suggested names)
| ART | Allcast |
|---|---|
| `MainActivity.kt` | `MainActivity.kt` (same; new `OPEN_*`) |
| `AntApplication.kt` | `AllcastApplication.kt` |
| `MainViewModel.kt` | `MainViewModel.kt` (`NavState(device, page)`, `Page`, `Blocker`, `whenAvailable`, discovery flows) |
| `ui/AntApp.kt` | `ui/AllcastApp.kt` (`MainShell`, transform, `DockLayer`, `Snackbar`) |
| `ui/AppActions.kt` | `ui/AppActions.kt` (+ MediaProjection, cast settings) |
| `ui/UpdateBanner.kt` + `update/AppUpdater.kt` | same (repo, UA and APK name changed) |
| `ui/home/Home.kt` | `ui/home/Home.kt` (`DeviceCard`, `HeroDeviceCard`, `BrowserRowCard`, `DiscoveryStatusRow`, `ProtocolShape`) |
| `ui/home/Dock.kt` | `ui/home/Dock.kt` (`DockTab.Screen` / `Media`, `mediaEnabled`) |
| `ui/home/ToolSearch.kt` | `ui/home/Search.kt` (filters, devices + media) |
| `ui/home/Blockers.kt` | `ui/home/Blockers.kt` (Allcast copy) |
| `ui/onboarding/Onboarding.kt` | same (Allcast rows, privacy note, device chips) |
| `ui/settings/SettingsScreen.kt` / `ChangelogScreen.kt` | same (Allcast sections; update row kept) |
| `ui/pages/PageHost.kt` | same (titles, routes, close-only bar variant) |
| `ui/pages/ToolsPage.kt` | `ui/pages/ScreenPage.kt` + `MediaPage.kt` (+ `SearchIndex.kt` for `searchTools`) |
| `ui/tools/ToolKit.kt` | `ui/components/ToolKit.kt` (verbatim) |
| `ui/tools/ToolsHub.kt` | `cast/CastHub.kt` |
| `data/SettingsRepository.kt` | same (Allcast keys) |
| `data/Permissions.kt` | same (Allcast groups) |
| `data/HistoryStore.kt` | — (dropped) |
