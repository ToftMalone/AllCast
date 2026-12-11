package com.allcast.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalDensity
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
import com.allcast.ui.components.DockLeading
import com.allcast.ui.components.DockTab
import com.allcast.ui.components.FloatingDock
import com.allcast.ui.device.ConnectingScreen
import com.allcast.ui.device.DeviceScreenTab
import com.allcast.ui.device.PinScreen
import com.allcast.ui.session.SessionScreen
import com.allcast.ui.home.HomeScreen
import com.allcast.ui.home.SearchScreen
import com.allcast.ui.media.DeviceMediaTab
import com.allcast.ui.media.MiniPlayer
import com.allcast.ui.media.PlayerScreen
import com.allcast.ui.miracast.MiracastScreen
import com.allcast.ui.onboarding.Onboarding
import com.allcast.ui.settings.JournalScreen
import com.allcast.ui.settings.SettingsScreen
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.ProvideAccent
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
        LaunchedEffect(vm) { vm.notices.collect { toaster.show(com.allcast.util.S(it)) } }
        CompositionLocalProvider(LocalToaster provides toaster, com.allcast.ui.media.LocalThumbnails provides vm.thumbnails) {
            Box(Modifier.fillMaxSize().background(cs.surface).then(if (systemBars != null) Modifier.padding(systemBars) else Modifier)) {
                if (!settings.onboardingDone) {
                    Onboarding(vm, onDone = { vm.updateSettings { setOnboardingDone(true) } })
                } else {
                    MainShell(vm)
                }
                com.allcast.ui.update.UpdateBanner(vm.updater, Modifier.align(Alignment.TopCenter))
                if (settings.onboardingDone) com.allcast.ui.update.UpdateDialog(vm.updater)
                Snackbar(toaster, Modifier.align(Alignment.BottomCenter))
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

    // Container transform: a device page grows out of its card, the other pages rise over the home screen.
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
            if (homeVisible) HomeScreen(vm)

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
                                    translationY = (1f - p) * 48.dp.toPx()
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
            (fadeIn(tween(220, 90, Motion.Emphasized)) + scaleIn(tween(300, easing = Motion.Emphasized), initialScale = 0.92f))
                .togetherWith(fadeOut(tween(90)))
        },
        label = "page",
    ) { p ->
        when (p) {
            Page.Home -> Box(Modifier.fillMaxSize())
            Page.Search -> SearchScreen(vm)
            is Page.Device -> {
                // Recomposes with discovery's list; a device a cast holds stays drawn while the list is rebuilt.
                vm.devices.collectAsStateWithLifecycle().value
                val d = vm.device(p.id)
                when {
                    d == null -> Box(Modifier.fillMaxSize())
                    d.miracastOnly -> MiracastScreen(vm, d)
                    p.tab == DockTab.Media -> DeviceMediaTab(vm, d)
                    // Its other protocols cannot mirror: the screen goes through the phone's own cast panel.
                    d.mirrorsThroughSystem -> MiracastScreen(vm, d)
                    else -> DeviceScreenTab(vm, d)
                }
            }
            is Page.Connecting -> ConnectingScreen(vm, p.id)
            is Page.Pin -> PinScreen(vm, p.id)
            Page.Session -> SessionScreen(vm)
            Page.Player -> PlayerScreen(vm)
            Page.Settings -> SettingsScreen(vm)
            Page.Journal -> JournalScreen(vm)
        }
    }
}

/**
 * The selected device's dock: on the home screen once a device is picked (leading « Désélectionner ») and on its
 * pages (leading « Tous les appareils »). It springs in from below over a fading scrim, with the mini-player above it
 * while something plays.
 */
@Composable
private fun DockLayer(vm: MainViewModel, nav: NavState, modifier: Modifier) {
    val page = nav.page
    val onDevicePage = page is Page.Device
    val visible = (page == Page.Home && nav.selected != null) || onDevicePage
    val id = (page as? Page.Device)?.id ?: nav.selected
    var lastId by remember { mutableStateOf(id) }
    if (id != null) lastId = id
    vm.devices.collectAsStateWithLifecycle().value
    val device = vm.device(lastId) ?: return
    val protocol = device.primary
    val density = LocalDensity.current
    val hidden = with(density) { 200.dp.toPx() }
    val offset = remember { Animatable(hidden) }
    LaunchedEffect(visible) {
        if (visible) offset.animateTo(0f, spring(0.6f, 500f))
        else offset.animateTo(hidden, tween(350, easing = Motion.EmphasizedAccelerate))
    }
    if (!visible && offset.value >= hidden) return
    val haptics = AllcastTheme.haptics
    Box(modifier.fillMaxWidth()) {
        BottomFadeScrim(Modifier.align(Alignment.BottomCenter).graphicsLayer { translationY = offset.value * 0.8f })
        ProvideAccent(protocol) {
            androidx.compose.foundation.layout.Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .padding(bottom = 24.dp)
                    .graphicsLayer { translationY = offset.value },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if ((page as? Page.Device)?.tab == DockTab.Media) {
                    MiniPlayer(vm, Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp))
                }
                FloatingDock(
                    protocol = protocol,
                    selected = (page as? Page.Device)?.tab ?: DockTab.Screen,
                    onSelect = { tab -> vm.openDevice(device.id, tab) },
                    leading = if (onDevicePage) DockLeading.AllDevices else DockLeading.Deselect,
                    onLeading = { haptics.tick(); if (onDevicePage) vm.home() else vm.select(null) },
                    mediaEnabled = !device.miracastOnly,
                )
            }
        }
    }
}

@Composable
private fun Snackbar(toaster: Toaster, modifier: Modifier) {
    val msg = toaster.message
    val serial = toaster.serial
    val y = remember { Animatable(1f) }
    var text by remember { mutableStateOf("") }
    LaunchedEffect(serial, msg) {
        if (msg != null) {
            text = msg
            y.animateTo(0f, Motion.standard())
            delay(2400)
            toaster.dismiss(serial)
        } else {
            y.animateTo(1f, tween(200, easing = Motion.Emphasized))
        }
    }
    if (y.value >= 1f && msg == null) return
    Row(
        modifier
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(start = 16.dp, end = 16.dp, bottom = 120.dp)
            .fillMaxWidth()
            .graphicsLayer {
                translationY = y.value * 20.dp.toPx()
                alpha = 1f - y.value
            }
            .clip(RoundedCornerShape(8.dp))
            .background(cs.inverseSurface)
            .clickable(enabled = msg != null) { toaster.dismiss(serial) }
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), style = Txt.body, color = cs.inverseOnSurface)
        Text(S(R.string.snackbar_ok), Modifier.padding(start = 12.dp), style = Txt.sectionHeader, color = cs.inversePrimary)
    }
}

private fun lerpRect(a: Rect, b: Rect, t: Float) = Rect(
    lerp(a.left, b.left, t), lerp(a.top, b.top, t), lerp(a.right, b.right, t), lerp(a.bottom, b.bottom, t),
)

/** Clip to an absolute rounded rect inside the layer's bounds. */
private class RoundRectShape(private val rect: Rect, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(rect, CornerRadius(radius)))
}
