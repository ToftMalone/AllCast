package com.allcast.ui.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.DiscoveryState
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.model.Device
import com.allcast.discovery.WifiDirectAccess
import com.allcast.ui.components.DiscoveryStatusRow
import com.allcast.ui.components.EmptyState
import com.allcast.ui.components.HomeHeader
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.TintedBanner
import com.allcast.discovery.Finding
import com.allcast.model.HelpTopic
import com.allcast.ui.help.HelpLink
import com.allcast.ui.share.ShareCard
import com.allcast.discovery.networkFindings
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S

/** What the home screen shows. */
private enum class HomeMode { Devices, NoDevice, NoAccess, WifiOff, NotConnected }

/**
 * Accueil: the live discovery with the recommended device and the others as tiles (Main; a tap opens the device's
 * page), nothing found (Aucun appareil trouvé, with what the network check
 * found), no local network access (Android 17, instead of « Aucun appareil trouvé »), Wi-Fi off, or Wi-Fi on but
 * connected to no network. With the phone's own hotspot on, the last two never show: the TVs connected to it are searched.
 */
@Composable
fun HomeScreen(vm: MainViewModel) {
    val found by vm.devices.collectAsStateWithLifecycle()
    val discovery by vm.discovery.collectAsStateWithLifecycle()
    val session by vm.session.collectAsStateWithLifecycle()
    val castId = session?.deviceId
    val devices = remember(found, castId) { vm.withCastDevice(found, castId) }
    val mode = when {
        // The TV being cast keeps its card whatever becomes of the Wi-Fi (« connexion perdue »): the way back to the cast.
        castId != null && devices.any { it.id == castId } -> HomeMode.Devices
        !discovery.wifiOn && !discovery.hotspot -> HomeMode.WifiOff
        // Once the search window is over (no flash at launch, before Android names the network): Miracast screens
        // found over Wi-Fi Direct without a network keep their cards.
        devices.isEmpty() && !discovery.live && !discovery.wifiConnected && !discovery.hotspot -> HomeMode.NotConnected
        // Without the permission nothing on the network can answer: say so rather than « no device found ».
        devices.isEmpty() && !discovery.localNetwork -> HomeMode.NoAccess
        devices.isEmpty() && !discovery.live -> HomeMode.NoDevice
        else -> HomeMode.Devices
    }
    // The notices closed, above the states that show them: a new search goes through another state and back.
    var miracastNoticeHidden by rememberSaveable { mutableStateOf(false) }
    var sleepTipHidden by rememberSaveable { mutableStateOf(false) }
    val requestAccess = rememberNetworkAccessRequest(vm)
    val onSearch = { vm.open(Page.Search) }
    val onSettings = { vm.open(Page.Settings) }
    // What another app shared stays in sight, whatever the search finds.
    val share: @Composable () -> Unit = { ShareCard(vm, Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp)) }
    AnimatedContent(
        mode,
        transitionSpec = { fadeIn(tween(300, 90, Motion.Emphasized)).togetherWith(fadeOut(tween(150))) },
        label = "home",
    ) { m ->
        when (m) {
            HomeMode.Devices -> DevicesHome(
                vm, devices, discovery, onSearch, onSettings, requestAccess,
                share = share,
                noticeHidden = miracastNoticeHidden,
                onHideNotice = { miracastNoticeHidden = true },
            )
            HomeMode.NoDevice -> NoDeviceHome(
                discovery, onSearch, onSettings,
                onRescan = { vm.refreshDiscovery() },
                onAllowNearby = requestAccess,
                onHelp = vm::openHelp,
                share = share,
                noticeHidden = miracastNoticeHidden,
                onHideNotice = { miracastNoticeHidden = true },
                tipHidden = sleepTipHidden,
                onHideTip = { sleepTipHidden = true },
            )
            HomeMode.NoAccess -> NoAccessHome(share, onSearch, onSettings, requestAccess)
            HomeMode.WifiOff -> WifiOffHome(share, onSearch, onSettings)
            HomeMode.NotConnected -> NotConnectedHome(share, onSearch, onSettings, onRescan = { vm.refreshDiscovery() })
        }
    }
}

@Composable
private fun DevicesHome(
    vm: MainViewModel,
    devices: List<Device>,
    discovery: DiscoveryState,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
    onAllowNearby: () -> Unit,
    share: @Composable () -> Unit,
    /** The Miracast notice was closed ([onHideNotice]). */
    noticeHidden: Boolean,
    onHideNotice: () -> Unit,
) {
    // The recommended device (MainViewModel.recommended: the top-ranked one); the others are tiles, two per row, in
    // the ranking's order.
    val hero = vm.recommended(devices)
    val tiles = devices.filter { it !== hero }
    // The device being cast: its card says so.
    val session = vm.session.collectAsStateWithLifecycle().value

    @Composable
    fun Card(d: Device, isHero: Boolean, modifier: Modifier) {
        val castingSession = session?.takeIf { vm.isCasting(d.id) }
        DeviceCard(
            device = d,
            protocol = d.primary,
            hero = isHero,
            subtitle = deviceLine(d, castingSession),
            // Its page: the Écran tab (what to mirror, the protocol, « Dupliquer l’écran »), the Miracast page for a
            // Miracast-only device, or « Voir la diffusion » for the device being cast.
            onOpen = { vm.pickDevice(d.id) },
            casting = castingSession != null,
            modifier = modifier,
        )
    }

    // The status bar's space stays put: the list scrolls under it, clipped, never behind the status bar.
    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
            HomeHeader(S(Greetings.ofThisLaunch), onSearch, onSettings)
            share()
            Column(
                Modifier
                    .padding(start = 16.dp, top = 20.dp, end = 16.dp)
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                    .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DiscoveryStatusRow(
                    label = when {
                        discovery.hotspot -> searchLabel(discovery)
                        // This state shows then for the TV being cast alone.
                        !discovery.wifiOn -> S(R.string.home_wifi_off_title)
                        !discovery.live && !discovery.wifiConnected && devices.size == 1 && vm.isCasting(devices[0].id) ->
                            S(R.string.home_wifi_disconnected_title)
                        else -> searchLabel(discovery)
                    },
                    live = discovery.live,
                    count = devices.size.takeIf { it > 0 }?.let { P(R.plurals.device_count, it, it) },
                    onRescan = { vm.refreshDiscovery() },
                )
                if (hero != null) Card(hero, true, Modifier.fillMaxWidth())
                tiles.chunked(2).forEach { row ->
                    Row(
                        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        row.forEach { d -> Card(d, false, Modifier.weight(1f).fillMaxHeight()) }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                // Wi-Fi Direct not searched (no permission): the TVs listed are not all there may be (a Miracast-only screen,
                // a console's Wireless Display app). Same notice as on « Aucun appareil trouvé », below the devices.
                val miracastOff = miracastOff(discovery)
                // All Radio Tools' AdviceCard: it unfolds and folds away on the default springs.
                AnimatedVisibility(
                    miracastOff != null && !noticeHidden,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    TintedBanner(
                        icon = Sym.Info,
                        title = S(R.string.home_miracast_off_title),
                        body = miracastOff.orEmpty(),
                        tint = cs.primary,
                        onDismiss = onHideNotice,
                        dismissLabel = S(R.string.home_tip_dismiss),
                        // Its action in the banner, like every other banner's.
                        action = miracastAllow(discovery.wifiDirect, onAllowNearby),
                    )
                }
            }
        }
    }
}

/** The status row's line: where the search runs (the Wi-Fi, named when Android tells; the phone's own hotspot; both). */
@Composable
private fun searchLabel(d: DiscoveryState): String = when {
    d.hotspotOnly -> S(if (d.live) R.string.home_discovery_searching_hotspot else R.string.home_discovery_done_hotspot)
    d.hotspot -> S(if (d.live) R.string.home_discovery_searching_both else R.string.home_discovery_done_unnamed)
    d.live -> if (d.ssid != null) S(R.string.home_discovery_searching, d.ssid) else S(R.string.home_discovery_searching_unnamed)
    d.ssid != null -> S(R.string.home_discovery_done, d.ssid)
    else -> S(R.string.home_discovery_done_unnamed)
}

/**
 * Why Miracast screens are not looked for over Wi-Fi Direct, when a permission would change it; null otherwise. Not with
 * the phone's hotspot on and its Wi-Fi off: no permission finds them then.
 */
@Composable
private fun miracastOff(d: DiscoveryState): String? = when (d.wifiDirect.takeUnless { d.hotspot && !d.wifiOn }) {
    WifiDirectAccess.NeedsNearbyPermission -> S(R.string.home_miracast_off_nearby)
    WifiDirectAccess.NeedsLocation -> S(R.string.home_miracast_off_location)
    else -> null
}

/**
 * A full-height page under the status bar's space that still scrolls when the window is too short (clipped below the
 * status bar): [content] gets at least the viewport's height, so a weighted region can centre what it holds.
 */
@Composable
private fun FullHeightColumn(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val min = maxHeight
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Column(Modifier.fillMaxWidth().heightIn(min = min), content = content)
            }
        }
    }
}

/**
 * The Miracast banner's action: Miracast TVs are only found with the nearby devices permission (Android 13+), asked
 * from there; null when that permission is not what is missing.
 */
private fun miracastAllow(access: WifiDirectAccess, onAllowNearby: () -> Unit): (@Composable () -> Unit)? =
    if (access != WifiDirectAccess.NeedsNearbyPermission) null
    else {
        { SmallTextButton(S(R.string.home_miracast_off_allow), onAllowNearby, Modifier.offset(x = (-12).dp)) }
    }

/** The mockups end 20 dp above the frame for the navigation bar; on a device, its real height takes that place. */
private val MockNavBar: Dp = 20.dp

@Composable
private fun NoDeviceHome(
    discovery: DiscoveryState,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
    onRescan: () -> Unit,
    onAllowNearby: () -> Unit,
    onHelp: (HelpTopic) -> Unit,
    share: @Composable () -> Unit,
    /** The Miracast notice was closed ([onHideNotice]). */
    noticeHidden: Boolean,
    onHideNotice: () -> Unit,
    /** The deep-sleep tip was closed ([onHideTip]). */
    tipHidden: Boolean,
    onHideTip: () -> Unit,
) {
    val ssid = discovery.ssid
    val wifiDirect = discovery.wifiDirect
    // What the network check found (discovery/NetworkCheck.kt): named only with evidence.
    val findings = networkFindings(discovery.vpn, discovery.lanRefused, discovery.multicast)
    FullHeightColumn {
        HomeHeader(S(Greetings.ofThisLaunch), onSearch, onSettings)
        share()
        DiscoveryStatusRow(
            label = searchLabel(discovery),
            live = false,
            modifier = Modifier.padding(start = 16.dp, top = 20.dp, end = 16.dp),
        )
        // Centred in the room left, between two weighted spaces: when the findings fill the page, the spaces shrink
        // and the page scrolls, the empty state keeps its height.
        Spacer(Modifier.weight(1f))
        EmptyState(
            icon = Sym.WifiFind,
            title = S(R.string.home_empty_title),
            body = when {
                discovery.hotspotOnly -> S(R.string.home_empty_body_hotspot)
                discovery.hotspot -> S(R.string.home_empty_body_both)
                ssid != null -> S(R.string.home_empty_body, ssid)
                else -> S(R.string.home_empty_body_unnamed)
            },
            primary = { PillButton(S(R.string.home_action_rescan), onRescan, icon = Sym.Refresh) },
            // Unless the network check's findings carry it, Help's « Why is no TV found? » (one link on the page). The
            // nearby devices permission (Miracast TVs, Android 13+) is asked from the Miracast banner below.
            secondary = if (findings.isEmpty()) {
                { HelpLink(S(R.string.help_link_no_tv), HelpTopic.NoTv, onHelp) }
            } else null,
            modifier = Modifier.padding(vertical = 16.dp),
        )
        Spacer(Modifier.weight(1f))
        // Where Wi-Fi Direct cannot be searched, the banner says Miracast screens were not looked for (an empty list
        // must not read as « no screen »); else the deep-sleep tip.
        val miracastOff = miracastOff(discovery)
        AnimatedVisibility(findings.isNotEmpty(), enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            // The last findings stay drawn while they fold away.
            val last = remember { arrayOf(findings) }
            if (findings.isNotEmpty()) last[0] = findings
            Column {
                NetworkFindings(last[0], discovery)
                // After what the check found (« Your Wi-Fi looks fine » included): Help's topic on the other causes.
                HelpLink(
                    S(R.string.help_link_no_tv), HelpTopic.NoTv, onHelp,
                    Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp),
                )
            }
        }
        // With findings, the deep-sleep tip goes (« Your Wi-Fi looks fine » carries its advice); the Miracast notice
        // stays, after them.
        val shown = if (miracastOff != null) !noticeHidden else findings.isEmpty() && !tipHidden
        AnimatedVisibility(shown, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            TintedBanner(
                icon = if (miracastOff != null) Sym.Info else Sym.Lightbulb,
                title = S(if (miracastOff != null) R.string.home_miracast_off_title else R.string.home_tip_title),
                body = miracastOff ?: S(R.string.home_tip_deep_sleep),
                tint = cs.primary,
                modifier = Modifier.padding(start = 16.dp, top = if (findings.isNotEmpty()) 8.dp else 0.dp, end = 16.dp),
                onDismiss = if (miracastOff != null) onHideNotice else onHideTip,
                dismissLabel = S(R.string.home_tip_dismiss),
                action = if (miracastOff != null) miracastAllow(wifiDirect, onAllowNearby) else null,
            )
        }
        Spacer(Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)).height(32.dp - MockNavBar))
    }
}

/**
 * « What Allcast checked »: one banner per finding (not dismissible: each is evidence), under a section header, read
 * by TalkBack when they change. On the phone's own hotspot, they say so rather than « this Wi-Fi » (with both searched,
 * « only the box » and « nothing answered » stay true of the Wi-Fi; who answered may be on either).
 */
@Composable
private fun NetworkFindings(findings: List<Finding>, discovery: DiscoveryState) {
    val context = LocalContext.current
    val ssid = discovery.ssid
    val hotspotOnly = discovery.hotspotOnly
    val warning = AllcastTheme.protocols.warning
    val vpnSettings: @Composable () -> Unit = {
        SmallTextButton(
            S(R.string.home_check_vpn_action),
            onClick = { context.openSettings(Settings.ACTION_VPN_SETTINGS) },
            modifier = Modifier.offset(x = (-12).dp),
            color = warning,
            icon = Sym.OpenInNew,
        )
    }
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        SectionHeader(S(R.string.home_check_title), padding = PaddingValues(start = 20.dp, top = 8.dp, end = 20.dp))
        Column(
            Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            findings.forEach { f ->
                when (f) {
                    Finding.VpnBlocks -> TintedBanner(
                        Sym.VpnKey,
                        S(if (hotspotOnly) R.string.home_check_vpn_blocks_title_hotspot else R.string.home_check_vpn_blocks_title),
                        S(if (hotspotOnly) R.string.home_check_vpn_blocks_body_hotspot else R.string.home_check_vpn_blocks_body),
                        warning,
                        action = vpnSettings,
                    )
                    Finding.VpnMay -> TintedBanner(
                        Sym.VpnKey,
                        S(R.string.home_check_vpn_title),
                        S(if (discovery.hotspot) R.string.home_check_vpn_body_hotspot else R.string.home_check_vpn_body),
                        warning,
                        action = vpnSettings,
                    )
                    Finding.Silent -> TintedBanner(
                        Sym.Router,
                        S(if (hotspotOnly) R.string.home_check_silent_title_hotspot else R.string.home_check_silent_title),
                        when {
                            hotspotOnly -> S(R.string.home_check_silent_body_hotspot)
                            ssid != null -> S(R.string.home_check_silent_body, ssid)
                            else -> S(R.string.home_check_silent_body_unnamed)
                        },
                        warning,
                    )
                    Finding.GatewayOnly -> TintedBanner(
                        Sym.Router, S(R.string.home_check_isolated_title), S(R.string.home_check_isolated_body), warning,
                    )
                    Finding.LooksFine -> TintedBanner(
                        Sym.CheckCircle,
                        S(if (discovery.hotspot) R.string.home_check_ok_title_hotspot else R.string.home_check_ok_title),
                        S(if (discovery.hotspot) R.string.home_check_ok_body_hotspot else R.string.home_check_ok_body),
                        cs.primary,
                    )
                }
            }
        }
    }
}

/**
 * Wi-Fi on, but connected to no network (WifiOffHome's layout): a button to choose one (the system's Wi-Fi panel)
 * and one to search again.
 */
@Composable
private fun NotConnectedHome(share: @Composable () -> Unit, onSearch: () -> Unit, onSettings: () -> Unit, onRescan: () -> Unit) {
    val context = LocalContext.current
    FullHeightColumn {
        HomeHeader(S(Greetings.ofThisLaunch), onSearch, onSettings)
        share()
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .padding(bottom = 72.dp - MockNavBar),
            contentAlignment = Alignment.Center,
        ) {
            EmptyState(
                icon = Sym.WifiFind,
                title = S(R.string.home_wifi_disconnected_title),
                body = S(R.string.home_wifi_disconnected_body),
                primary = {
                    PillButton(S(R.string.home_action_choose_wifi), {
                        context.openSettings(Settings.Panel.ACTION_WIFI) || context.openSettings(Settings.ACTION_WIFI_SETTINGS)
                    }, icon = Sym.Wifi)
                },
                secondary = { SmallTextButton(S(R.string.home_action_rescan), onRescan) },
            )
        }
    }
}

/** No local network access (Android 17): what it is for, and a button that asks for it (or opens the settings). */
@Composable
private fun NoAccessHome(share: @Composable () -> Unit, onSearch: () -> Unit, onSettings: () -> Unit, onAllow: () -> Unit) {
    FullHeightColumn {
        HomeHeader(S(Greetings.ofThisLaunch), onSearch, onSettings)
        share()
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .padding(bottom = 72.dp - MockNavBar),
            contentAlignment = Alignment.Center,
        ) {
            EmptyState(
                icon = Sym.Lan,
                title = S(R.string.home_permission_title),
                body = S(R.string.home_permission_body),
                primary = { PillButton(S(R.string.home_permission_action), onAllow, icon = Sym.Lan) },
                iconFilled = true, // `lan` is FILL 1 in the spec.
            )
        }
    }
}

@Composable
private fun WifiOffHome(share: @Composable () -> Unit, onSearch: () -> Unit, onSettings: () -> Unit) {
    val context = LocalContext.current
    FullHeightColumn {
        HomeHeader(S(Greetings.ofThisLaunch), onSearch, onSettings)
        share()
        // Raised above the centre (padding-bottom 72 in the mockup, its navigation bar included).
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .padding(bottom = 72.dp - MockNavBar),
            contentAlignment = Alignment.Center,
        ) {
            EmptyState(
                icon = Sym.WifiOff,
                title = S(R.string.home_wifi_off_title),
                body = S(R.string.home_wifi_off_body),
                primary = {
                    PillButton(S(R.string.home_action_enable_wifi), {
                        // Apps cannot turn Wi-Fi on since Android 10: the system's Wi-Fi panel does it.
                        context.openSettings(Settings.Panel.ACTION_WIFI) || context.openSettings(Settings.ACTION_WIFI_SETTINGS)
                    }, icon = Sym.PowerSettingsNew)
                },
                secondary = {
                    SmallTextButton(S(R.string.home_action_wifi_settings), { context.openSettings(Settings.ACTION_WIFI_SETTINGS) })
                },
            )
        }
    }
}

/** Opens a system settings screen; false when the phone has none for [action]. */
private fun Context.openSettings(action: String): Boolean = runCatching {
    startActivity(Intent(action).apply { if (this@openSettings !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
}.isSuccess
