package com.allcast.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.allcast.ui.components.LocalCardEntrance
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.NavState
import com.allcast.Page
import com.allcast.R
import com.allcast.ui.components.BottomFadeScrim
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.EmptyState
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.DockLeading
import com.allcast.ui.components.FloatingDock
import com.allcast.ui.device.ConnectingScreen
import com.allcast.ui.device.nameInSentence
import com.allcast.ui.device.shortName
import com.allcast.ui.device.DeviceScreenTab
import com.allcast.ui.device.PinScreen
import com.allcast.ui.session.SessionScreen
import com.allcast.ui.home.HomeScreen
import com.allcast.ui.home.SearchScreen
import com.allcast.ui.miracast.MiracastScreen
import com.allcast.ui.onboarding.Onboarding
import com.allcast.ui.settings.JournalScreen
import com.allcast.ui.settings.PrivateAppsScreen
import com.allcast.ui.settings.SettingsScreen
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Short messages at the bottom of the screen (« Adresse copiée »). */
@Stable
class Toaster {
    var message by mutableStateOf<String?>(null)
        private set
    var serial by mutableIntStateOf(0)
        private set

    fun show(text: String) {
        message = text
        serial++
    }

    fun dismiss(s: Int) {
        if (s == serial) message = null
    }
}

val LocalToaster = staticCompositionLocalOf { Toaster() }

/**
 * [rose] forces the mockups' Rose palette (screenshots compared with them); the app itself follows the settings
 * (wallpaper colours or the neutral palette). [systemBars] stands in for the status and navigation bars where the
 * window has none (screenshot tests, where the mockups' 32 dp status bar has to be there).
 */
@Composable
fun AllcastApp(vm: MainViewModel, rose: Boolean = false, systemBars: androidx.compose.foundation.layout.PaddingValues? = null) {
    val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
    AllcastTheme(settings, rose) {
        val view = LocalView.current
        val dark = AllcastTheme.dark
        SideEffect {
            val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        val toaster = remember { Toaster() }
        // What the casting core says (a connection failed, the TV stopped the cast…).
        LaunchedEffect(vm) { vm.notices.collect { toaster.show(noticeText(it)) } }
        CompositionLocalProvider(LocalToaster provides toaster) {
            Box(Modifier.fillMaxSize().background(cs.surface).then(if (systemBars != null) Modifier.padding(systemBars) else Modifier)) {
                if (!settings.onboardingDone) {
                    Onboarding(vm, onDone = { vm.updateSettings { setOnboardingDone(true) } })
                } else {
                    MainShell(vm)
                }
                com.allcast.ui.update.UpdateBanner(vm.updater, Modifier.align(Alignment.TopCenter))
                if (settings.onboardingDone) com.allcast.ui.update.UpdateDialog(vm.updater)
                val dock = settings.onboardingDone && dockVisible(vm.nav.collectAsStateWithLifecycle().value)
                Snackbar(toaster, dock, Modifier.align(Alignment.BottomCenter))
            }
        }
    }
}

/** Bounds of the home cards in the root, so a device page grows out of its card. */
val LocalCardBounds = staticCompositionLocalOf<MutableMap<String, Rect>> { mutableMapOf() }

@Composable
private fun MainShell(vm: MainViewModel) {
    val nav by vm.nav.collectAsStateWithLifecycle()
    val session by vm.session.collectAsStateWithLifecycle()
    val haptics = AllcastTheme.haptics
    val cardBounds = remember { mutableStateMapOf<String, Rect>() }
    val pageOpen = nav.page != Page.Home

    // Keeps the phone awake while a session runs (Réglages › Garder l’écran allumé).
    val keepAwake = AllcastTheme.settings.keepScreenOn && session != null
    val view = LocalView.current
    DisposableEffect(keepAwake) {
        view.keepScreenOn = keepAwake
        onDispose { view.keepScreenOn = false }
    }

    // Container transform: a device page grows out of its card, the other pages slide in from the right over the home
    // screen (All Radio Tools' settings page).
    val progress = remember { Animatable(0f) }
    val contentAlpha = remember { Animatable(0f) }
    val back = remember { Animatable(0f) }
    var shown by remember { mutableStateOf<NavState?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(pageOpen) {
        if (pageOpen) {
            val closing = shown != null && progress.value > 0f
            shown = nav
            back.snapTo(0f)
            if (!closing) {
                progress.snapTo(0f)
                contentAlpha.snapTo(0f)
            }
            haptics.confirm()
            launch { contentAlpha.animateTo(1f, tween(300, if (closing) 0 else 120, Motion.Emphasized)) }
            progress.animateTo(1f, tween(520, easing = Motion.Emphasized))
        } else if (shown != null) {
            launch { contentAlpha.animateTo(0f, tween(120)) }
            progress.animateTo(0f, tween(380, easing = Motion.EmphasizedAccelerate))
            back.snapTo(0f)
            shown = null
        }
    }
    LaunchedEffect(nav) { if (pageOpen) shown = nav }

    // Predictive back when the page closes onto the home screen; plain back otherwise.
    val closesToHome = pageOpen && vm.backTargetIsHome()
    PredictiveBackHandler(enabled = closesToHome) { events ->
        var buzzed = false
        try {
            events.collect { e ->
                back.snapTo(e.progress)
                if (!buzzed && e.progress > 0.3f) { buzzed = true; haptics.threshold() }
            }
            vm.back()
        } catch (e: CancellationException) {
            scope.launch { back.animateTo(0f, Motion.standard()) }
            throw e
        }
    }
    BackHandler(enabled = !closesToHome && (pageOpen || nav.selected != null)) { vm.back() }

    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    CompositionLocalProvider(LocalCardBounds provides cardBounds) {
        Box(Modifier.fillMaxSize().onSizeChanged { rootSize = it }) {
            val homeVisible = shown == null || progress.value < 1f || back.value > 0f || progress.isRunning
            // A pane of its own: TalkBack names the home screen when it comes back.
            val homeTitle = S(R.string.app_title)
            if (homeVisible) Box(Modifier.fillMaxSize().semantics { paneTitle = homeTitle }) { HomeScreen(vm) }

            val s = shown
            if (s != null) {
                val deviceId = (s.page as? Page.Device)?.id
                val device = vm.device(s.selected ?: deviceId)
                val protocol = device?.primary
                val full = Rect(0f, 0f, rootSize.width.toFloat(), rootSize.height.toFloat())
                val origin = deviceId?.let { cardBounds[it] }?.takeIf { it != Rect.Zero }
                val p = progress.value
                val b = back.value
                val density = LocalDensity.current
                val r28 = with(density) { 28.dp.toPx() }
                val rect = if (origin != null) lerpRect(origin, full, p) else full
                val radius = if (origin != null) maxOf(r28 * (1f - p), r28 * b) else r28 * b
                val startBg = if (origin != null && protocol != null) AllcastTheme.protocols[protocol].container else cs.surface
                val content = @Composable {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val sc = 1f - 0.1f * b
                                scaleX = sc; scaleY = sc
                                if (origin == null) {
                                    translationX = (1f - p) * size.width * 0.25f
                                    alpha = p
                                }
                                clip = true
                                shape = RoundRectShape(rect, radius)
                            }
                            .background(lerp(startBg, cs.surface, p)),
                    ) {
                        Box(Modifier.fillMaxSize().graphicsLayer { alpha = contentAlpha.value }) {
                            PageHost(vm, s.page)
                        }
                    }
                }
                if (protocol != null) ProvideAccent(protocol) { content() } else content()
            }

            DockLayer(vm, nav, Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** True when going back from the current page lands on the home screen. */
private fun MainViewModel.backTargetIsHome(): Boolean = previousPage() == Page.Home

@Composable
private fun PageHost(vm: MainViewModel, page: Page) {
    AnimatedContent(
        targetState = page,
        contentKey = { if (it is Page.Device) "device:${it.id}" else it::class },
        transitionSpec = {
            (fadeIn(tween(400, 90, Motion.Emphasized)) + slideInVertically(tween(400, 90, Motion.Emphasized)) { it / 60 })
                .togetherWith(fadeOut(tween(90)))
        },
        label = "page",
    ) { p ->
        // On a page, the cards rise into place as they appear (All Radio Tools' PageColumn). Each page is a pane:
        // TalkBack says its name when it opens.
        val title = paneTitleOf(vm, p)
        Box(Modifier.fillMaxSize().semantics { paneTitle = title }) {
            CompositionLocalProvider(LocalCardEntrance provides true) { PageContent(vm, p) }
        }
    }
}

/** What TalkBack calls a page when it opens: its title, or the device it is about. */
@Composable
private fun paneTitleOf(vm: MainViewModel, p: Page): String = when (p) {
    Page.Home -> S(R.string.app_title)
    Page.Search -> S(R.string.a11y_search)
    is Page.Device -> vm.device(p.id)?.name ?: S(R.string.mirror_device_gone)
    // As the page's own title says it (« Connexion à la TV du salon… »).
    is Page.Connecting -> S(R.string.castflow_connecting_title, nameInSentence(shortName(vm.device(p.id)?.name.orEmpty())))
    is Page.Pin -> S(R.string.castflow_pin_title)
    Page.Session -> S(R.string.session_subtitle_live)
    Page.Settings -> S(R.string.settings_title)
    Page.Journal -> S(R.string.settings_journal)
    Page.PrivateApps -> S(R.string.settings_private)
    Page.AddTv -> S(R.string.session_add_title)
    is Page.Help -> S(R.string.help_title)
}

@Composable
private fun PageContent(vm: MainViewModel, p: Page) {
    when (p) {
        Page.Home -> Box(Modifier.fillMaxSize())
        Page.Search -> SearchScreen(vm)
        is Page.Device -> {
            // Recomposes with discovery's list; a device a cast holds stays drawn while the list is rebuilt.
            vm.devices.collectAsStateWithLifecycle().value
            vm.pick.collectAsStateWithLifecycle().value
            val d = vm.device(p.id)
            // The name it had, for the page that says it left the network.
            var name by remember(p.id) { mutableStateOf<String?>(null) }
            if (d != null) name = d.name
            when {
                d == null -> DeviceGonePage(vm, name)
                // Miracast picked on the home screen, or no other protocol mirrors: the phone's own cast panel.
                d.mirrorsThroughSystem || vm.chosen(d)?.throughSystem == true -> MiracastScreen(vm, d)
                else -> DeviceScreenTab(vm, d)
            }
        }
        is Page.Connecting -> ConnectingScreen(vm, p.id)
        is Page.Pin -> PinScreen(vm, p.id)
        Page.Session -> SessionScreen(vm)
        Page.Settings -> SettingsScreen(vm)
        Page.Journal -> JournalScreen(vm)
        Page.PrivateApps -> PrivateAppsScreen(vm)
        Page.AddTv -> com.allcast.ui.session.AddTvScreen(vm)
        is Page.Help -> com.allcast.ui.help.HelpScreen(vm, p.topic)
    }
}

/**
 * A device's page once the device has left the network (a TV gone to standby, no cast holding it): its name and Back,
 * then why, « Relancer la recherche » (the page comes back if it is found) and « Tous les appareils ».
 */
@Composable
private fun DeviceGonePage(vm: MainViewModel, name: String?) {
    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        DeviceTopBar(title = name.orEmpty(), subtitle = null, onBack = { vm.back() }, trailingIcon = null)
        // Centred in the page, and still scrolling when the text is too large for it.
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val viewport = maxHeight
            Box(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = viewport)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    // Clears the shell's dock (All Radio Tools' 128 dp dock space).
                    .padding(top = 24.dp, bottom = 128.dp),
                contentAlignment = Alignment.Center,
            ) {
                EmptyState(
                    icon = Sym.LinkOff,
                    title = S(R.string.mirror_device_gone),
                    body = S(R.string.castflow_gone_body),
                    primary = { PillButton(S(R.string.home_action_rescan), { vm.refreshDiscovery() }, icon = Sym.Refresh) },
                    secondary = { SmallTextButton(S(R.string.dock_all_devices), { vm.home() }) },
                )
            }
        }
    }
}

/**
 * The selected device's dock: on the home screen once a device is picked (leading « Désélectionner ») and on its
 * pages (leading « Tous les appareils »). It springs in from below over a fading scrim.
 */
@Composable
private fun DockLayer(vm: MainViewModel, nav: NavState, modifier: Modifier) {
    val page = nav.page
    val onDevicePage = page is Page.Device
    val visible = dockVisible(nav)
    vm.devices.collectAsStateWithLifecycle().value
    // The last device shown is kept, so the dock still leaves with its animation when the device drops off the list.
    val current = vm.device((page as? Page.Device)?.id ?: nav.selected)
    var last by remember { mutableStateOf(current) }
    if (current != null) last = current
    val device = last ?: return
    val density = LocalDensity.current
    val hidden = with(density) { 180.dp.toPx() }
    val offset = remember { Animatable(hidden) }
    LaunchedEffect(visible) {
        if (visible) offset.animateTo(0f, Motion.bouncy())
        else offset.animateTo(hidden, tween(350, easing = Motion.EmphasizedAccelerate))
    }
    if (!visible && offset.value >= hidden) return
    val haptics = AllcastTheme.haptics
    // The page fades out under the dock instead of running into it; it leaves with the dock. It takes no touches.
    BottomFadeScrim(modifier.graphicsLayer { translationY = offset.value * 0.8f })
    ProvideAccent(device.primary) {
        FloatingDock(
            key = device.id,
            // On the home screen nothing is selected yet: the user picks what to do (« Écran »).
            screenSelected = onDevicePage,
            onScreen = { vm.openDevice(device.id) },
            leading = if (onDevicePage) DockLeading.AllDevices else DockLeading.Deselect,
            onLeading = { haptics.tick(); if (onDevicePage) vm.home() else vm.select(null) },
            modifier = modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 28.dp)
                .graphicsLayer { translationY = offset.value },
        )
    }
}

/** Whether the dock shows: on the home screen once a device is picked, and on its pages. */
private fun dockVisible(nav: NavState) = (nav.page == Page.Home && nav.selected != null) || nav.page is Page.Device

/**
 * The shell's snackbar (All Radio Tools' look): every message and error of the app. TalkBack hears it (a polite live
 * region, with a dismiss action) and it stays as long as Android's accessibility timeout asks for a text with a button,
 * from a base that grows with the text (4 s for a short one, up to 10 s for the longest).
 */
@Composable
private fun Snackbar(toaster: Toaster, dock: Boolean, modifier: Modifier) {
    val msg = toaster.message
    val serial = toaster.serial
    val y = remember { Animatable(1f) }
    var text by remember { mutableStateOf("") }
    val a11y = LocalAccessibilityManager.current
    LaunchedEffect(serial, msg) {
        if (msg != null) {
            text = msg
            y.animateTo(0f, Motion.standard())
            val base = snackbarBaseMs(msg)
            delay(a11y?.calculateRecommendedTimeoutMillis(base, containsIcons = false, containsText = true, containsControls = true) ?: base)
            toaster.dismiss(serial)
        } else {
            y.animateTo(1f, tween(200, easing = Motion.Emphasized))
        }
    }
    if (y.value >= 1f && msg == null) return
    val dismissLabel = S(R.string.snackbar_dismiss)
    Row(
        modifier
            .windowInsetsPadding(WindowInsets.navigationBars)
            // Above the dock, or near the bottom where the dock is hidden.
            .padding(start = 16.dp, end = 16.dp, bottom = if (dock) 108.dp else 24.dp)
            .fillMaxWidth()
            .graphicsLayer {
                translationY = y.value * 20.dp.toPx()
                alpha = 1f - y.value
            }
            .clip(RoundedCornerShape(8.dp))
            .background(cs.inverseSurface)
            .semantics {
                liveRegion = LiveRegionMode.Polite
                dismiss(dismissLabel) { toaster.dismiss(serial); true }
            }
            // A tap anywhere closes it too (no node of its own: « OK » is the button).
            .pointerInput(serial) { detectTapGestures { toaster.dismiss(serial) } }
            .heightIn(min = 48.dp)
            .padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f).padding(vertical = 12.dp), style = Txt.body, color = cs.inverseOnSurface)
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(4.dp))
                .clickable(enabled = msg != null, role = Role.Button, onClickLabel = dismissLabel) { toaster.dismiss(serial) }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(S(R.string.snackbar_ok), style = Txt.sectionHeader, color = cs.inversePrimary)
        }
    }
}

/** How long a message stays before Android's accessibility timeout: 4 s, and 50 ms more per character past 40, 10 s at most. */
private fun snackbarBaseMs(text: String): Long = (4_000L + (text.length - 40).coerceAtLeast(0) * 50L).coerceAtMost(10_000L)

private fun lerpRect(a: Rect, b: Rect, t: Float) = Rect(
    lerp(a.left, b.left, t), lerp(a.top, b.top, t), lerp(a.right, b.right, t), lerp(a.bottom, b.bottom, t),
)

/** Clip to an absolute rounded rect inside the layer's bounds. */
private class RoundRectShape(private val rect: Rect, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(rect, CornerRadius(radius)))
}

/**
 * A notice of the casting core as the snackbar says it: its text, formatted with the TVs it names (short, in a
 * sentence, capitalised at its start), then its detail (an error's text) after it.
 */
private fun noticeText(n: com.allcast.cast.CastController.Event.Notice): String {
    val detail = n.detail?.let { com.allcast.util.S(it) }
    if (n.names.isEmpty()) return com.allcast.util.S(n.message) + (detail?.let { " $it" } ?: "")
    val args: List<Any> = n.names.map { nameInSentence(shortName(it)) } + listOfNotNull(detail)
    return com.allcast.util.S(n.message, *args.toTypedArray()).trim().replaceFirstChar { it.titlecase() }
}
