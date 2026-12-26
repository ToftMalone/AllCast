package com.allcast.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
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
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import androidx.compose.ui.input.pointer.PointerEventPass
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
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
import com.allcast.ui.components.FloatingDock
import com.allcast.ui.device.ConnectingScreen
import com.allcast.ui.device.nameInSentence
import com.allcast.ui.device.shortName
import com.allcast.ui.device.DeviceScreenTab
import com.allcast.ui.device.PinScreen
import com.allcast.session.MirrorNotice
import com.allcast.ui.media.GalleryScreen
import com.allcast.ui.media.PhotoScreen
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

    /** Height of the bar a page keeps at its bottom (« Photos et vidéos »), above the navigation bar: messages show over it. */
    var bottomBar by mutableStateOf(0.dp)
        private set
    private var barOwner: Any? = null

    /** [height] is the bar's of [owner], null once it is gone: two pages with one cross while one opens from the other. */
    fun bar(owner: Any, height: Dp?) {
        if (height != null) { bottomBar = height; barOwner = owner }
        else if (barOwner === owner) { bottomBar = 0.dp; barOwner = null }
    }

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
        LaunchedEffect(vm) { vm.notices.collect { toaster.show(com.allcast.util.S(it)) } }
        CompositionLocalProvider(LocalToaster provides toaster) {
            Box(Modifier.fillMaxSize().background(cs.surface).then(if (systemBars != null) Modifier.padding(systemBars) else Modifier)) {
                if (!settings.onboardingDone) {
                    Onboarding(vm, onDone = { vm.updateSettings { setOnboardingDone(true) } })
                } else {
                    MainShell(vm)
                }
                // In the view model's scope: a recreated activity (dark mode, rotation) does not cut an update short.
                com.allcast.ui.update.UpdateBanner(vm.updater, vm.viewModelScope, Modifier.align(Alignment.TopCenter))
                if (settings.onboardingDone) com.allcast.ui.update.UpdateDialog(vm.updater, vm.viewModelScope)
                com.allcast.ui.device.BusyDialog(vm)
                val nav = vm.nav.collectAsStateWithLifecycle().value
                vm.devices.collectAsStateWithLifecycle().value
                val dock = settings.onboardingDone && dockVisible(nav)
                // Above the dock, or above the bottom action of a page without it.
                val lift = when {
                    dock -> 108.dp
                    !settings.onboardingDone -> 24.dp
                    nav.page == Page.Gallery || nav.page == Page.Photo -> toaster.bottomBar + 12.dp
                    else -> snackbarLift(nav.page)
                }
                Snackbar(toaster, lift, Modifier.align(Alignment.BottomCenter))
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

    // Keeps the phone awake while its screen is cast (Réglages › Écran toujours allumé), not once the TV is lost for
    // good. Photos and videos go on with the phone locked: nothing to keep on for them.
    val keepAwake = AllcastTheme.settings.keepScreenOn && session?.isMedia == false && MirrorNotice.sending(session)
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
    // Plain back: a page that does not close onto the home screen.
    BackHandler(enabled = !closesToHome && pageOpen) { vm.back() }

    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    // The home screen leaves the composition while a page covers it: its scroll and the notices dismissed come back
    // with it.
    val homeState = rememberSaveableStateHolder()
    CompositionLocalProvider(LocalCardBounds provides cardBounds) {
        Box(Modifier.fillMaxSize().onSizeChanged { rootSize = it }) {
            val homeVisible = shown == null || progress.value < 1f || back.value > 0f || progress.isRunning
            // A pane of its own: TalkBack names the home screen when it comes back.
            val homeTitle = S(R.string.app_title)
            if (homeVisible) Box(Modifier.fillMaxSize().semantics { paneTitle = homeTitle }) {
                homeState.SaveableStateProvider("home") { HomeScreen(vm) }
            }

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
                        Box(
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = contentAlpha.value }
                                // The page takes no touches while it is barely seen (opening or closing): the second tap
                                // of a double tap on a card would press what is under the finger on the page.
                                .pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) {
                                            val event = awaitPointerEvent(PointerEventPass.Initial)
                                            if (contentAlpha.value < 0.5f) event.changes.forEach { it.consume() }
                                        }
                                    }
                                },
                        ) {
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

/** A page's key: one per device page, one per other kind of page (Help's topic is where it opens, not another page). */
private fun pageKey(p: Page): String = if (p is Page.Device) "device:${p.id}" else p::class.java.name

/**
 * The open page. Each page keeps its state (scroll, topics open…) while a page opened from it is on top, so Back
 * finds it as it was left; a page no longer on the way back forgets it, and the next time it opens it starts afresh.
 */
@Composable
private fun PageHost(vm: MainViewModel, page: Page) {
    val holder = rememberSaveableStateHolder()
    val kept = remember { mutableSetOf<String>() }
    LaunchedEffect(page) {
        val live = (vm.backTrail() + page).mapTo(HashSet(), ::pageKey)
        kept.filter { it !in live }.forEach { holder.removeState(it); kept.remove(it) }
    }
    AnimatedContent(
        targetState = page,
        contentKey = ::pageKey,
        transitionSpec = {
            (fadeIn(tween(400, 90, Motion.Emphasized)) + slideInVertically(tween(400, 90, Motion.Emphasized)) { it / 60 })
                .togetherWith(fadeOut(tween(90)))
        },
        label = "page",
    ) { p ->
        // On a page, the cards rise into place as they appear (All Radio Tools' PageColumn). Each page is a pane:
        // TalkBack says its name when it opens.
        val title = paneTitleOf(vm, p)
        val key = pageKey(p)
        kept += key
        Box(Modifier.fillMaxSize().semantics { paneTitle = title }) {
            holder.SaveableStateProvider(key) {
                CompositionLocalProvider(LocalCardEntrance provides true) { PageContent(vm, p) }
            }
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
    Page.Session -> S(if (vm.session.collectAsStateWithLifecycle().value?.isMedia == true) R.string.castflow_casting_title else R.string.session_subtitle_live)
    Page.Gallery -> S(R.string.castflow_source_media)
    Page.Photo -> S(R.string.photo_view_title)
    is Page.TvTest -> S(R.string.tv_test_title)
    Page.Settings -> S(R.string.settings_title)
    Page.Journal -> S(R.string.settings_journal)
    Page.PrivateApps -> S(R.string.settings_private)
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
                // Miracast picked on the Écran tab, or no other protocol mirrors: the phone's own cast panel.
                d.mirrorsThroughSystem || vm.chosen(d)?.throughSystem == true -> MiracastScreen(vm, d)
                else -> DeviceScreenTab(vm, d)
            }
        }
        is Page.Connecting -> ConnectingScreen(vm, p.id)
        is Page.Pin -> PinScreen(vm, p.id)
        Page.Session -> SessionScreen(vm)
        Page.Gallery -> GalleryScreen(vm)
        Page.Photo -> PhotoScreen(vm)
        is Page.TvTest -> com.allcast.ui.device.TvTestScreen(vm, p.id)
        Page.Settings -> SettingsScreen(vm)
        Page.Journal -> JournalScreen(vm)
        Page.PrivateApps -> PrivateAppsScreen(vm)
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
 * The device's dock, on its page (leading « Tous les appareils », the Écran tab selected). It springs in from below
 * over a fading scrim. None on the home screen: a tap on a card opens the device's page.
 */
@Composable
private fun DockLayer(vm: MainViewModel, nav: NavState, modifier: Modifier) {
    val page = nav.page
    vm.devices.collectAsStateWithLifecycle().value
    val visible = dockVisible(nav)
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
            onScreen = { vm.openDevice(device.id) },
            onAllDevices = { haptics.tick(); vm.home() },
            modifier = modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 28.dp)
                .graphicsLayer { translationY = offset.value },
        )
    }
}

/** Whether the dock shows: on a device's page only. */
private fun dockVisible(nav: NavState) = nav.page is Page.Device

/**
 * How far above the navigation bar the snackbar sits on a page without the dock: above the page's own bottom action
 * (Connexion's « Annuler », the code screen's keypad), else near the bottom.
 */
private fun snackbarLift(page: Page): Dp = when (page) {
    // « Annuler »: 20 dp from the bottom, 48 dp tall, and 8 dp of air.
    is Page.Connecting -> 76.dp
    // The keypad: four 56 dp rows 8 dp apart on a 16 dp margin, and 8 dp of air.
    is Page.Pin -> 272.dp
    else -> 24.dp
}

/**
 * The shell's snackbar (All Radio Tools' look): every message and error of the app. TalkBack hears it (a polite live
 * region, with a dismiss action) and it stays as long as Android's accessibility timeout asks for a text with a button,
 * from a base that grows with the text (4 s for a short one, up to 10 s for the longest).
 */
@Composable
private fun Snackbar(toaster: Toaster, lift: Dp, modifier: Modifier) {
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
            .padding(start = 16.dp, end = 16.dp, bottom = lift)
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
