package com.allcast.ui.home

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.DiscoveryState
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.ui.LocalToaster
import com.allcast.model.Device
import com.allcast.model.SessionStatus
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
 * Accueil: the live discovery with the recommended device and the others as tiles (Main), one of them picked
 * (Accueil-selection: the shell draws the dock), nothing found (Aucun appareil trouvé, with what the network check
 * found), no local network access (Android 17, instead of « Aucun appareil trouvé »), Wi-Fi off, or Wi-Fi on but
 * connected to no network.
 */
@Composable
fun HomeScreen(vm: MainViewModel) {
    val nav by vm.nav.collectAsStateWithLifecycle()
    val devices by vm.devices.collectAsStateWithLifecycle()
    val discovery by vm.discovery.collectAsStateWithLifecycle()
    val mode = when {
        !discovery.wifiOn -> HomeMode.WifiOff
        // Once the search window is over (no flash at launch, before Android names the network): Miracast screens
        // found over Wi-Fi Direct without a network keep their cards.
        devices.isEmpty() && !discovery.live && !discovery.wifiConnected -> HomeMode.NotConnected
        // Without the permission nothing on the network can answer: say so rather than « no device found ».
        devices.isEmpty() && !discovery.localNetwork -> HomeMode.NoAccess
        devices.isEmpty() && !discovery.live -> HomeMode.NoDevice
        else -> HomeMode.Devices
    }
    val requestAccess = rememberNetworkAccessRequest(vm)
    val onSearch = { vm.open(Page.Search) }
    val onSettings = { vm.open(Page.Settings) }
    AnimatedContent(
        mode,
        transitionSpec = { fadeIn(tween(300, 90, Motion.Emphasized)).togetherWith(fadeOut(tween(150))) },
        label = "home",
    ) { m ->
        when (m) {
            HomeMode.Devices -> DevicesHome(vm, nav.selected, devices, discovery, onSearch, onSettings, requestAccess)
            HomeMode.NoDevice -> NoDeviceHome(
                discovery, onSearch, onSettings,
                onRescan = { vm.refreshDiscovery() },
                onAllowNearby = requestAccess,
                onHelp = vm::openHelp,
            )
            HomeMode.NoAccess -> NoAccessHome(onSearch, onSettings, requestAccess)
            HomeMode.WifiOff -> WifiOffHome(onSearch, onSettings)
            HomeMode.NotConnected -> NotConnectedHome(onSearch, onSettings, onRescan = { vm.refreshDiscovery() })
        }
    }
}

@Composable
private fun DevicesHome(
    vm: MainViewModel,
    selectedId: String?,
    devices: List<Device>,
    discovery: DiscoveryState,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
    onAllowNearby: () -> Unit,
) {
    val selected = selectedId?.takeIf { id -> devices.any { it.id == id } }
    // The recommended device (MainViewModel.recommended: the top-ranked one); the others are tiles, two per row, in
    // the ranking's order.
    val hero = vm.recommended(devices)
    val toaster = LocalToaster.current
    val deviceGone = S(R.string.mirror_device_gone)
    val notReceivable = S(R.string.mirror_not_receivable)
    val tiles = devices.filter { it !== hero }
    // Room for the dock (All Radio Tools' 128 dp dock space) once a device is picked.
    val bottom by animateDpAsState(if (selected != null) 128.dp else 16.dp, tween(300, easing = Motion.Emphasized), label = "homeBottom")

    fun stateOf(d: Device) = when (selected) {
        null -> CardState.Normal
        d.id -> CardState.Selected
        else -> CardState.Dimmed
    }

    // The protocol picked for the selected device (recomposes the card when it changes).
    vm.pick.collectAsStateWithLifecycle().value
    // The device being cast: its card says so, and its button opens the session.
    val session = vm.session.collectAsStateWithLifecycle().value

    @Composable
    fun Card(d: Device, isHero: Boolean, modifier: Modifier) {
        val state = stateOf(d)
        val castingSession = session?.takeIf { vm.isCasting(d.id) }
        val casting = castingSession != null
        // Shown once the card is selected; computed always, so that they leave with the card's closing animation.
        val choices = vm.mirrorChoices(d)
        val chosen = vm.chosen(d)
        // The selected card is brought into view (a device picked in Recherche may be below the fold).
        val reveal = remember { BringIntoViewRequester() }
        LaunchedEffect(state == CardState.Selected) { if (state == CardState.Selected) reveal.bringIntoView() }
        DeviceCard(
            device = d,
            protocol = d.primary,
            hero = isHero,
            // Only a cast that runs says so: a paused or lost one says that instead.
            subtitle = when (castingSession?.status) {
                null -> deviceSubtitle(d)
                SessionStatus.Paused -> S(R.string.home_state_casting_paused)
                SessionStatus.Lost -> S(R.string.home_state_casting_lost)
                SessionStatus.Live, SessionStatus.Protected -> S(R.string.home_state_casting)
            },
            state = state,
            choices = choices,
            chosen = chosen,
            onChoose = { vm.choose(d.id, it.protocol) },
            onSelect = { vm.select(d.id) },
            onOpen = { vm.openDevice(d.id) },
            onExpress = {
                // Being cast: its session's page.
                if (casting) vm.openSession()
                // Miracast (picked, or the only way) goes through the phone's own cast panel: its page explains how.
                else if (chosen?.throughSystem == true || d.mirrorsThroughSystem) vm.openDevice(d.id)
                // Refused when the device has just left the list, or when none of its protocols receives a screen.
                else if (!vm.startMirroring(d.id)) toaster.show(if (vm.device(d.id) == null) deviceGone else notReceivable)
            },
            castingProtocol = castingSession?.protocol,
            modifier = modifier.bringIntoViewRequester(reveal),
        )
    }

    // The status bar's space stays put: the list scrolls under it, clipped, never behind the status bar.
    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())) {
            HomeHeader(S(R.string.home_greeting), onSearch, onSettings)
            Column(
                Modifier
                    .padding(start = 16.dp, top = 20.dp, end = 16.dp)
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                    .padding(bottom = bottom),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val ssid = discovery.ssid
                DiscoveryStatusRow(
                    label = when {
                        discovery.live && ssid != null -> S(R.string.home_discovery_searching, ssid)
                        discovery.live -> S(R.string.home_discovery_searching_unnamed)
                        ssid != null -> S(R.string.home_discovery_done, ssid)
                        else -> S(R.string.home_discovery_done_unnamed)
                    },
                    live = discovery.live,
                    count = devices.size.takeIf { it > 0 }?.let { P(R.plurals.device_count, it, it) },
                )
                if (hero != null) Card(hero, true, Modifier.fillMaxWidth())
                tiles.chunked(2).forEach { row ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .zIndex(if (row.any { it.id == selected }) 1f else 0f),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        row.forEach { d -> Card(d, false, Modifier.weight(1f).fillMaxHeight()) }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                // Wi-Fi Direct not searched (no permission): the TVs listed are not all there may be (a Miracast-only screen,
                // a console's Wireless Display app). Same notice as on « Aucun appareil trouvé », below the devices.
                val miracastOff = when (discovery.wifiDirect) {
                    WifiDirectAccess.NeedsNearbyPermission -> S(R.string.home_miracast_off_nearby)
                    WifiDirectAccess.NeedsLocation -> S(R.string.home_miracast_off_location)
                    else -> null
                }
                var noticeHidden by rememberSaveable { mutableStateOf(false) }
                // All Radio Tools' AdviceCard: it unfolds and folds away on the default springs.
                AnimatedVisibility(
                    miracastOff != null && !noticeHidden,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        TintedBanner(
                            icon = Sym.Info,
                            title = S(R.string.home_miracast_off_title),
                            body = miracastOff.orEmpty(),
                            tint = cs.primary,
                            onDismiss = { noticeHidden = true },
                            dismissLabel = S(R.string.home_tip_dismiss),
                        )
                        if (discovery.wifiDirect == WifiDirectAccess.NeedsNearbyPermission) {
                            SmallTextButton(S(R.string.home_miracast_off_allow), onAllowNearby)
                        }
                    }
                }
            }
        }
    }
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
) {
    val ssid = discovery.ssid
    val wifiDirect = discovery.wifiDirect
    // What the network check found (discovery/NetworkCheck.kt): named only with evidence.
    val findings = networkFindings(discovery.vpn, discovery.lanRefused, discovery.multicast)
    var tipHidden by rememberSaveable { mutableStateOf(false) }
    FullHeightColumn {
        HomeHeader(S(R.string.home_greeting), onSearch, onSettings)
        DiscoveryStatusRow(
            label = if (ssid != null) S(R.string.home_discovery_done, ssid) else S(R.string.home_discovery_done_unnamed),
            live = false,
            modifier = Modifier.padding(start = 16.dp, top = 20.dp, end = 16.dp),
        )
        // Centred in the room left, between two weighted spaces: when the findings fill the page, the spaces shrink
        // and the page scrolls, the empty state keeps its height.
        Spacer(Modifier.weight(1f))
        EmptyState(
            icon = Sym.WifiFind,
            title = S(R.string.home_empty_title),
            body = if (ssid != null) S(R.string.home_empty_body, ssid) else S(R.string.home_empty_body_unnamed),
            primary = { PillButton(S(R.string.home_action_rescan), onRescan, icon = Sym.Refresh) },
            // Miracast TVs are only found with the nearby devices permission (Android 13+). Then, unless the network
            // check's findings carry it, Help's « Why is no TV found? » (one link on the page).
            secondary = if (wifiDirect == WifiDirectAccess.NeedsNearbyPermission || findings.isEmpty()) {
                {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (wifiDirect == WifiDirectAccess.NeedsNearbyPermission) {
                            SmallTextButton(S(R.string.home_miracast_off_allow), onAllowNearby)
                        }
                        if (findings.isEmpty()) HelpLink(S(R.string.help_link_no_tv), HelpTopic.NoTv, onHelp)
                    }
                }
            } else null,
            modifier = Modifier.padding(vertical = 16.dp),
        )
        Spacer(Modifier.weight(1f))
        // Where Wi-Fi Direct cannot be searched, the banner says Miracast screens were not looked for (an empty list
        // must not read as « no screen »); else the deep-sleep tip.
        val miracastOff = when (wifiDirect) {
            WifiDirectAccess.NeedsNearbyPermission -> S(R.string.home_miracast_off_nearby)
            WifiDirectAccess.NeedsLocation -> S(R.string.home_miracast_off_location)
            else -> null
        }
        AnimatedVisibility(findings.isNotEmpty(), enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            // The last findings stay drawn while they fold away.
            val last = remember { arrayOf(findings) }
            if (findings.isNotEmpty()) last[0] = findings
            Column {
                NetworkFindings(last[0], ssid)
                // After what the check found (« Your Wi-Fi looks fine » included): Help's topic on the other causes.
                HelpLink(
                    S(R.string.help_link_no_tv), HelpTopic.NoTv, onHelp,
                    Modifier.align(Alignment.CenterHorizontally).padding(top = 4.dp),
                )
            }
        }
        // With findings, the deep-sleep tip goes (« Your Wi-Fi looks fine » carries its advice); the Miracast notice
        // stays, after them.
        val tip = findings.isEmpty() || miracastOff != null
        AnimatedVisibility(tip && !tipHidden, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            TintedBanner(
                icon = if (miracastOff != null) Sym.Info else Sym.Lightbulb,
                title = S(if (miracastOff != null) R.string.home_miracast_off_title else R.string.home_tip_title),
                body = miracastOff ?: S(R.string.home_tip_deep_sleep),
                tint = cs.primary,
                modifier = Modifier.padding(start = 16.dp, top = if (findings.isNotEmpty()) 8.dp else 0.dp, end = 16.dp),
                onDismiss = { tipHidden = true },
                dismissLabel = S(R.string.home_tip_dismiss),
            )
        }
        Spacer(Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)).height(32.dp - MockNavBar))
    }
}

/**
 * « What Allcast checked »: one banner per finding (not dismissible: each is evidence), under a section header, read
 * by TalkBack when they change.
 */
@Composable
private fun NetworkFindings(findings: List<Finding>, ssid: String?) {
    val context = LocalContext.current
    val warning = AllcastTheme.protocols.warning
    val vpnSettings: @Composable () -> Unit = {
        SmallTextButton(
            S(R.string.home_check_vpn_action),
            onClick = { context.openSettings(Settings.ACTION_VPN_SETTINGS) },
            modifier = Modifier.offset(x = (-12).dp),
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
                        Sym.VpnKey, S(R.string.home_check_vpn_blocks_title), S(R.string.home_check_vpn_blocks_body), warning,
                        action = vpnSettings,
                    )
                    Finding.VpnMay -> TintedBanner(
                        Sym.VpnKey, S(R.string.home_check_vpn_title), S(R.string.home_check_vpn_body), warning,
                        action = vpnSettings,
                    )
                    Finding.Silent -> TintedBanner(
                        Sym.Router,
                        S(R.string.home_check_silent_title),
                        if (ssid != null) S(R.string.home_check_silent_body, ssid) else S(R.string.home_check_silent_body_unnamed),
                        warning,
                    )
                    Finding.GatewayOnly -> TintedBanner(
                        Sym.Router, S(R.string.home_check_isolated_title), S(R.string.home_check_isolated_body), warning,
                    )
                    Finding.LooksFine -> TintedBanner(
                        Sym.CheckCircle, S(R.string.home_check_ok_title), S(R.string.home_check_ok_body), cs.primary,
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
private fun NotConnectedHome(onSearch: () -> Unit, onSettings: () -> Unit, onRescan: () -> Unit) {
    val context = LocalContext.current
    FullHeightColumn {
        HomeHeader(S(R.string.home_greeting), onSearch, onSettings)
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
private fun NoAccessHome(onSearch: () -> Unit, onSettings: () -> Unit, onAllow: () -> Unit) {
    FullHeightColumn {
        HomeHeader(S(R.string.home_greeting), onSearch, onSettings)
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
private fun WifiOffHome(onSearch: () -> Unit, onSettings: () -> Unit) {
    val context = LocalContext.current
    FullHeightColumn {
        HomeHeader(S(R.string.home_greeting), onSearch, onSettings)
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
