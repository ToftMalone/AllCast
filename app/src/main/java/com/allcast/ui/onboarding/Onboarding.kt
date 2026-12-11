package com.allcast.ui.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.ui.components.Badge
import com.allcast.ui.components.ExpressiveShape
import com.allcast.ui.components.PageIndicator
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.ProtocolShape
import com.allcast.ui.components.SegmentedListItem
import com.allcast.ui.components.ShapeKind
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.components.glyph
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S
import kotlinx.coroutines.launch

private const val PAGES = 3

/** The mockup's (CSS) leading: the extra line height split evenly above and below the glyphs, nothing trimmed. */
private fun TextStyle.css() = copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))

/**
 * The three onboarding screens (design/spec/04 §1–3) in a pager: swipe or the CTA moves on, « Passer » (pages 1 and
 * 2) and « Ouvrir l’app » (page 3) end the onboarding through [onDone]. The top row, the page dots and the CTA stay
 * put while the pages slide under them.
 */
@Composable
fun Onboarding(vm: MainViewModel, onDone: () -> Unit) {
    val pager = rememberPagerState(initialPage = vm.onboardingStartPage.coerceIn(0, PAGES - 1)) { PAGES }
    val scope = rememberCoroutineScope()
    val page = pager.currentPage
    BackHandler(enabled = page > 0) { scope.launch { pager.animateScrollToPage(page - 1) } }

    OnboardingScaffold(
        page = page,
        showSkip = page < PAGES - 1,
        onSkip = onDone,
        ctaLabel = S(
            when (page) {
                0 -> R.string.onboarding_start
                1 -> R.string.onboarding_continue
                else -> R.string.onboarding_open_app
            },
        ),
        onCta = { if (page < PAGES - 1) scope.launch { pager.animateScrollToPage(page + 1) } else onDone() },
    ) {
        HorizontalPager(pager, Modifier.fillMaxSize(), verticalAlignment = Alignment.Top) { p ->
            when (p) {
                0 -> WelcomePage()
                1 -> PermissionsPage(vm)
                else -> ReadyPage(vm)
            }
        }
    }
}

/**
 * Status bar, then a 40 dp top row holding « Passer » when [showSkip], the [content] (the pager, full width), and the
 * bottom row: page dots on the left, the CTA pill with a trailing arrow on the right. The mockup's 40 dp bottom margin
 * counts its 20 dp navigation bar, so the row keeps 20 dp above the real one.
 */
@Composable
private fun OnboardingScaffold(
    page: Int,
    showSkip: Boolean,
    onSkip: () -> Unit,
    ctaLabel: String,
    onCta: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp, end = 16.dp).height(40.dp),
            horizontalArrangement = Arrangement.End,
        ) {
            AnimatedVisibility(showSkip, enter = fadeIn(tween(200)), exit = fadeOut(tween(150))) {
                SkipLink(onSkip)
            }
        }
        Column(Modifier.weight(1f).fillMaxWidth(), content = content)
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 24.dp, top = 28.dp, end = 24.dp, bottom = 20.dp)
                .height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PageIndicator(PAGES, page, Modifier.weight(1f))
            PillButton(ctaLabel, onCta, trailingIcon = Sym.ArrowForward)
        }
    }
}

/** « Passer »: text button h44 (2 dp above and below the 40 dp row), padding 0 × 16, ripple radius 22. */
@Composable
private fun SkipLink(onClick: () -> Unit) {
    Box(
        Modifier
            .requiredHeight(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(S(R.string.onboarding_skip), style = Txt.buttonMedium.css(), color = cs.primary, maxLines = 1)
    }
}

/**
 * A page's column, 24 dp from the sides. It scrolls when the screen is too short; otherwise it fills the page and
 * [arrangement] places the blocks (the welcome page pushes its text to the bottom, the last page centres).
 */
@Composable
private fun PageColumn(
    arrangement: Arrangement.Vertical,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
        verticalArrangement = arrangement,
        horizontalAlignment = horizontalAlignment,
        content = content,
    )
}

// Page 1 · bienvenue.

@Composable
private fun WelcomePage() {
    PageColumn(Arrangement.SpaceBetween) {
        ProtocolShapes(Modifier.align(Alignment.CenterHorizontally).padding(top = 32.dp))
        Column(Modifier.padding(top = 32.dp)) {
            Text(S(R.string.onboarding_welcome_title), style = Txt.onboardingTitle.css(), color = cs.onSurface)
            Text(
                S(R.string.onboarding_welcome_body),
                Modifier.padding(top = 12.dp),
                style = Txt.input.css(),
                color = cs.onSurfaceVariant,
            )
        }
    }
}

/**
 * The four protocol shapes, 137 dp in a 2 × 2 grid with 14 dp gaps, each turning at its own pace (spec 04 §0.4); the
 * glyphs (52 dp) stay upright. A decorative composition: its pairing of shapes differs from the board's.
 */
@Composable
private fun ProtocolShapes(modifier: Modifier = Modifier) {
    @Composable
    fun cell(p: Protocol, kind: ShapeKind, periodMs: Int, reverse: Boolean) =
        ProtocolShape(p, size = 137.dp, kind = kind, glyphSize = 52.dp, periodMs = periodMs, reverse = reverse)
    Column(modifier.width(288.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            cell(Protocol.GoogleCast, ShapeKind.Cookie9, 24_000, false)
            cell(Protocol.AirPlay, ShapeKind.Clover4, 30_000, true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            cell(Protocol.Miracast, ShapeKind.Cookie12, 36_000, false)
            cell(Protocol.Browser, ShapeKind.Cookie7, 42_000, true)
        }
    }
}

// Page 2 · autorisations.

/** Where a permission row is. */
private enum class Access { Granted, Request }

@Composable
private fun PermissionsPage(vm: MainViewModel) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val haptics = AllcastTheme.haptics
    val asked = AllcastTheme.settings.askedPermissions

    // States read again each time the app comes back (the user may have changed them in Android's settings).
    var refresh by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        refresh++
        onPauseOrDispose { }
    }
    val networkPermissions = remember { localNetworkPermissions() }
    val network = remember(refresh) { if (networkPermissions.all { context.has(it) }) Access.Granted else Access.Request }
    val notifications = remember(refresh) { if (notificationsAllowed(context)) Access.Granted else Access.Request }

    // After a second denial Android no longer shows its dialog (no rationale for a permission asked before): from
    // then on « Autoriser » opens the app's page in Android's settings.
    fun blocked(group: String, permissions: List<String>) = group in asked && activity != null &&
        permissions.any { !context.has(it) && !activity.shouldShowRequestPermissionRationale(it) }

    val networkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        refresh++
        if (result.isNotEmpty() && result.values.all { it }) haptics.confirm()
    }
    val notificationsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refresh++
        if (granted) haptics.confirm()
    }

    PageColumn(Arrangement.Top) {
        Text(
            S(R.string.onboarding_permissions_title),
            Modifier.padding(top = 8.dp),
            style = Txt.pageTitle.css(),
            color = cs.onSurface,
        )
        Text(
            S(R.string.onboarding_permissions_lead),
            Modifier.padding(top = 8.dp),
            style = Txt.stateBody.css(),
            color = cs.onSurfaceVariant,
        )
        Column(Modifier.padding(top = 22.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val networkTitle = S(R.string.onboarding_perm_network)
            PermissionRow(0, Sym.Lan, Protocol.GoogleCast, networkTitle, S(R.string.onboarding_perm_network_body)) {
                AccessPill(network, Protocol.GoogleCast, networkTitle) {
                    haptics.tick()
                    if (blocked(ASKED_NETWORK, networkPermissions)) context.openAppSettings()
                    else {
                        vm.updateSettings { markAsked(ASKED_NETWORK) }
                        networkLauncher.launch(networkPermissions.toTypedArray())
                    }
                }
            }
            val notificationsTitle = S(R.string.onboarding_perm_notifications)
            PermissionRow(1, Sym.Notifications, Protocol.AirPlay, notificationsTitle, S(R.string.onboarding_perm_notifications_body)) {
                AccessPill(notifications, Protocol.AirPlay, notificationsTitle) {
                    haptics.tick()
                    if (Build.VERSION.SDK_INT < 33 || blocked(ASKED_NOTIFICATIONS, listOf(Manifest.permission.POST_NOTIFICATIONS))) {
                        context.openNotificationSettings()
                    } else {
                        vm.updateSettings { markAsked(ASKED_NOTIFICATIONS) }
                        notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
            // MediaProjection: Android asks at each mirroring, there is nothing to grant here.
            PermissionRow(2, Sym.ScreenShare, Protocol.Miracast, S(R.string.onboarding_perm_capture), S(R.string.onboarding_perm_capture_body)) {
                Badge(S(R.string.onboarding_perm_each_time), cs.surfaceContainerHighest, cs.onSurfaceVariant)
            }
        }
        TintedBanner(
            icon = Sym.VerifiedUser,
            title = S(R.string.onboarding_privacy_title),
            body = S(R.string.onboarding_privacy_body),
            tint = AllcastTheme.protocols.success,
            modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
        )
    }
}

/**
 * One access (spec 04 `PermissionRow`): segmented item (inner radius 8), padding 12 12 12 14, gap 12; a 44/r14 tile in
 * the [tint] protocol's container, title RF 15/20 600 over a subtitle RF 12/17, then the [trailing] state.
 */
@Composable
private fun PermissionRow(
    index: Int,
    icon: String,
    tint: Protocol,
    title: String,
    subtitle: String,
    trailing: @Composable () -> Unit,
) {
    SegmentedListItem(
        index, 3,
        inner = 8.dp,
        padding = androidx.compose.foundation.layout.PaddingValues(start = 14.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
    ) {
        ProtocolIconTile(tint, icon, size = 44.dp, radius = 14.dp, glyphSize = 24.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(title, style = Txt.buttonMedium.css(), color = cs.onSurface)
            Text(subtitle, style = Txt.permissionSubtitle.css(), color = cs.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        trailing()
    }
}

/** « Accordée » once granted, « Autoriser » (in the row's accent) until then; the change cross-fades. */
@Composable
private fun AccessPill(access: Access, tint: Protocol, title: String, onRequest: () -> Unit) {
    AnimatedContent(
        access,
        transitionSpec = { (fadeIn(tween(220, 90)) + scaleIn(tween(220, 90), initialScale = 0.85f)).togetherWith(fadeOut(tween(90))) },
        contentAlignment = Alignment.CenterEnd,
        label = "access",
    ) { a ->
        when (a) {
            Access.Granted -> GrantedPill()
            Access.Request -> RequestButton(tint, title, onRequest)
        }
    }
}

/** h36, padding 0 12 0 8, r18, 1 dp `outlineVariant` stroke; `check` 18 and RF 13/18 700 in the success green. */
@Composable
private fun GrantedPill() {
    val success = AllcastTheme.protocols.success
    val shape = RoundedCornerShape(18.dp)
    Row(
        Modifier.height(36.dp).border(1.dp, cs.outlineVariant, shape).padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Symbol(Sym.Check, size = 18.dp, tint = success, description = null)
        Text(S(R.string.onboarding_perm_granted), style = Txt.pillLabel.css(), color = success, maxLines = 1, softWrap = false)
    }
}

/** « Autoriser »: a 36 dp filled pill (padding 0 × 14, r18) in the [tint] accent, inside a 44 dp touch target. */
@Composable
private fun RequestButton(tint: Protocol, title: String, onClick: () -> Unit) {
    val roles = AllcastTheme.protocols[tint]
    val interaction = remember { MutableInteractionSource() }
    val label = S(R.string.onboarding_perm_allow_a11y, title)
    Box(
        Modifier
            .height(44.dp)
            .semantics { contentDescription = label }
            .clickable(interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .height(36.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(roles.accent)
                .indication(interaction, ripple(color = roles.onAccent))
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                S(R.string.onboarding_perm_allow),
                Modifier.clearAndSetSemantics {},
                style = Txt.pillLabel.css(),
                color = roles.onAccent,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

/**
 * What backs « Réseau local »: the local network access of Android 17 and, from Android 13, the nearby Wi-Fi devices
 * (Wi-Fi Direct screens, without location). Nothing to ask before Android 13.
 */
private fun localNetworkPermissions(): List<String> = buildList {
    if (Build.VERSION.SDK_INT >= 37) add(ACCESS_LOCAL_NETWORK)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
}

private const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

/** Permission groups recorded in AppSettings.askedPermissions once requested. */
private const val ASKED_NETWORK = "local_network"
private const val ASKED_NOTIFICATIONS = "notifications"

private fun Context.has(permission: String) =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** Notifications need a permission from Android 13; before, they are on unless switched off in the settings. */
private fun notificationsAllowed(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= 33) context.has(Manifest.permission.POST_NOTIFICATIONS)
    else androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()

private fun Context.openAppSettings() {
    runCatching {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

private fun Context.openNotificationSettings() {
    runCatching {
        startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure { openAppSettings() }
}

// Page 3 · c’est prêt.

@Composable
private fun ReadyPage(vm: MainViewModel) {
    val devices by vm.devices.collectAsStateWithLifecycle()
    val discovery by vm.discovery.collectAsStateWithLifecycle()
    PageColumn(Arrangement.Center, Alignment.CenterHorizontally) {
        ExpressiveShape(ShapeKind.Cookie9, 160.dp, cs.primary, periodMs = 30_000, reverse = false) {
            Symbol(Sym.Check, size = 72.dp, tint = cs.onPrimary, description = null)
        }
        Text(
            S(R.string.onboarding_ready_title),
            Modifier.padding(top = 28.dp),
            style = Txt.pageTitle.css(),
            color = cs.onSurface,
            textAlign = TextAlign.Center,
        )
        val ssid = discovery.ssid
        val body = when {
            devices.isEmpty() -> S(R.string.onboarding_ready_searching)
            ssid != null -> P(R.plurals.onboarding_ready_body, devices.size, devices.size, ssid)
            else -> P(R.plurals.onboarding_ready_body_no_ssid, devices.size, devices.size)
        }
        Text(
            body,
            Modifier.padding(top = 8.dp).widthIn(max = 320.dp),
            style = Txt.stateBody.css().copy(lineBreak = LineBreak.Heading),
            color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (devices.isNotEmpty()) DeviceChips(vm, devices, Modifier.padding(top = 20.dp))
    }
}

/**
 * One 48/r16 tile per device found, in its protocol's container colour with its glyph (22): not interactive, read as
 * « Appareils trouvés » and the names. Past five, the last tile counts the others.
 */
@Composable
private fun DeviceChips(vm: MainViewModel, devices: List<Device>, modifier: Modifier = Modifier) {
    val label = S(R.string.onboarding_found_devices, devices.joinToString(", ") { it.name })
    val shown = if (devices.size > MAX_CHIPS) devices.take(MAX_CHIPS - 1) else devices
    Row(
        modifier.semantics(mergeDescendants = true) { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        shown.forEach { d ->
            val p = vm.primaryProtocol(d)
            ProtocolIconTile(p, deviceGlyph(d, p), size = 48.dp, radius = 16.dp, glyphSize = 22.dp)
        }
        if (devices.size > MAX_CHIPS) {
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(16.dp)).background(cs.surfaceContainerHighest),
                contentAlignment = Alignment.Center,
            ) {
                Text(S(R.string.onboarding_more_devices, devices.size - shown.size), style = Txt.chipLabel.css(), color = cs.onSurfaceVariant)
            }
        }
    }
}

private const val MAX_CHIPS = 5

/** A device's glyph: its protocol's, except a Google Cast TV, drawn as a TV (spec 01, note on icons). */
private fun deviceGlyph(d: Device, p: Protocol): String =
    if (p == Protocol.GoogleCast && d.kind == DeviceKind.Tv) Sym.Tv else p.glyph
