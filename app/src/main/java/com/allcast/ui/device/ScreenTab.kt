package com.allcast.ui.device

import android.app.NotificationManager
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.DisposableEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.allcast.model.WifiBand
import com.allcast.model.WifiLink
import com.allcast.ui.help.HelpLink
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.ui.LocalToaster
import com.allcast.model.Device
import com.allcast.model.DeviceState
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStatus
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.home.deviceStateText
import com.allcast.ui.components.HeroCard
import com.allcast.model.HelpTopic
import com.allcast.ui.components.InfoChip
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.StatusChip
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.components.glyph
import com.allcast.ui.components.selectionRing
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import com.allcast.ui.share.shareWhat

/** Mirroring one app rather than the whole screen needs Android 14's app picker (MediaProjection). */
private val singleAppSupported get() = Build.VERSION.SDK_INT >= 34

/**
 * Écran tab of a device (design/spec/02-cast-flow.md §2), opened by a tap on its home card: what the TV shows (the whole
 * screen, one app, or photos and videos chosen in Allcast, which need no screen capture), the protocol to cast with when the device has more than one ([DeviceProtocolChoice]), the « Ne
 * pas déranger » tip, then « Dupliquer l’écran » ([CastingScreenTab] for the device being cast). The dock below is the
 * shell's.
 */
@Composable
fun DeviceScreenTab(vm: MainViewModel, device: Device) {
    // The device as discovery sees it now.
    val devices by vm.devices.collectAsStateWithLifecycle()
    val d = devices.firstOrNull { it.id == device.id } ?: device
    val toaster = LocalToaster.current
    val deviceGone = S(R.string.mirror_device_gone)
    val notReceivable = S(R.string.mirror_not_receivable)
    val chosen by vm.source.collectAsStateWithLifecycle()
    val source = if (chosen == ScreenSource.SingleApp && !singleAppSupported) ScreenSource.WholeScreen else chosen
    // The protocol picked below (else the recommended one): the one this page starts with.
    vm.pick.collectAsStateWithLifecycle().value
    val choice = vm.chosen(d)
    val protocol = choice?.protocol ?: d.primary
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    var tipDismissed by rememberSaveable(d.id) { mutableStateOf(false) }
    // The device being cast: its session's state and protocol, and the way to its page, rather than a new cast.
    val session = vm.session.collectAsStateWithLifecycle().value?.takeIf { vm.isCasting(d.id) }
    if (session != null) {
        ProvideAccent(session.protocol) { CastingScreenTab(vm, d, session) }
        return
    }
    val dndOn = rememberDoNotDisturb()

    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        DeviceTopBar(
            title = d.name,
            subtitle = S(R.string.castflow_screen_subtitle, protocol.label),
            onBack = { vm.back() },
            trailingIcon = null,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 4.dp, end = 16.dp)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                // Clears the shell's dock (All Radio Tools' 128 dp dock space).
                .padding(bottom = 128.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeroCard {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Only what discovery knows: the receiver's resolution comes once a protocol reports it.
                    // The state discovery reports (none when the device says nothing of it).
                    deviceStateText(d)?.let { state ->
                        val dot = when (d.state) {
                            DeviceState.Idle -> AllcastTheme.protocols.success
                            DeviceState.Busy -> AllcastTheme.protocols.warning
                            else -> cs.outline
                        }
                        StatusChip(state.replaceFirstChar { it.titlecase() }, dot)
                    }
                    // The protocol it starts with, and how it mirrors (if it fails, the core falls back to the next).
                    InfoChip(protocol.glyph, protocol.label)
                    if (choice != null && !choice.throughSystem) {
                        // « 15 to 20 s behind » opens Help on why; « Live » says enough.
                        if (choice.live) InfoChip(Sym.Speed, S(R.string.castflow_chip_live))
                        else InfoChip(
                            Sym.Timer, S(R.string.castflow_chip_delayed),
                            onClick = { vm.openHelp(HelpTopic.Delay) }, onClickLabel = S(R.string.help_open_label),
                        )
                    }
                }
                Text(S(R.string.castflow_screen_title), Modifier.padding(top = 14.dp), style = Txt.stateTitle, color = accent.onContainer)
            }

            // One choice of three: the two ways to show the phone's screen side by side, then the photos and videos. Kept
            // compact, as is the rest: « Dupliquer l’écran » stays above the dock (CastflowScreenshotTest).
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SelectableOptionCard(
                        selected = source == ScreenSource.WholeScreen,
                        title = S(R.string.castflow_source_whole),
                        description = S(R.string.castflow_source_whole_desc),
                        onClick = { haptics.segment(); vm.setSource(ScreenSource.WholeScreen) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    ) { WholeScreenIllustration(it) }
                    SelectableOptionCard(
                        selected = source == ScreenSource.SingleApp,
                        title = S(R.string.castflow_source_app),
                        description = S(if (singleAppSupported) R.string.castflow_source_app_desc else R.string.castflow_source_app_unavailable),
                        onClick = { haptics.segment(); vm.setSource(ScreenSource.SingleApp) },
                        enabled = singleAppSupported,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    ) { SingleAppIllustration(it) }
                }
                SelectableOptionCard(
                    selected = source == ScreenSource.Media,
                    title = S(R.string.castflow_source_media),
                    description = S(R.string.castflow_source_media_desc),
                    onClick = { haptics.segment(); vm.setSource(ScreenSource.Media) },
                    modifier = Modifier.fillMaxWidth(),
                    wide = true,
                ) { MediaIllustration(it) }
            }

            // « Diffuser avec »: Allcast's recommended protocol preselected, another of the device's for the asking
            // (Miracast picked: the page becomes the phone's cast panel's, PageContent).
            DeviceProtocolChoice(vm, d)

            // Only the whole screen shows the notifications, and only while « Ne pas déranger » is off.
            AnimatedVisibility(
                visible = source == ScreenSource.WholeScreen && !tipDismissed && !dndOn,
                // All Radio Tools' AdviceCard: it unfolds and folds away on the default springs.
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                TintedBanner(
                    icon = Sym.NotificationsOff,
                    title = S(R.string.castflow_dnd_title),
                    body = S(R.string.castflow_dnd_body),
                    tint = AllcastTheme.protocols.warning,
                    onDismiss = { tipDismissed = true },
                    dismissLabel = S(R.string.castflow_dnd_dismiss),
                )
            }

            // The phone's Wi-Fi link is weak: the cast may stutter. A warning only, the button stays.
            val castWifi by vm.castWifi.collectAsStateWithLifecycle()
            WeakWifiBeforeCast(d.id, castWifi, onWatch = vm::watchWifiBeforeCast, onStop = vm::stopWifiBeforeCast, onHelp = vm::openHelp)

            Column {
                // None of the device's protocols receives a screen (a renderer that only plays files): no button to
                // promise it.
                val canMirror = d.mirrorProtocol != null
                val media = source == ScreenSource.Media
                val waiting = vm.share.collectAsStateWithLifecycle().value?.takeIf { media && !it.used }
                PillButton(
                    if (waiting != null) S(R.string.share_start, shareWhat(waiting.items))
                    else S(if (media) R.string.castflow_media_start else R.string.castflow_mirror),
                    // Refused when the device has just left the list, or when none of its protocols receives a
                    // screen: the snackbar says which.
                    onClick = {
                        haptics.confirm()
                        if (!vm.startMirroring(d.id)) toaster.show(if (vm.device(d.id) == null) deviceGone else notReceivable)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    icon = if (media) Sym.PhotoLibrary else Sym.Cast,
                    bg = accent.accent,
                    fg = accent.onAccent,
                    enabled = canMirror,
                    maxLines = 2,
                )
                Text(
                    S(
                        when {
                            !canMirror -> R.string.castflow_mirror_not_supported
                            media -> R.string.castflow_media_footnote
                            else -> R.string.castflow_mirror_footnote
                        },
                    ),
                    Modifier.fillMaxWidth().padding(top = 8.dp),
                    style = Txt.caption, color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                )
                // Below what the page is for. Not while another TV is cast to: the test would have to stop that cast.
                val casting = vm.session.collectAsStateWithLifecycle().value != null
                if (canMirror && !casting) {
                    OutlinedPillButton(
                        S(R.string.tv_test_title),
                        onClick = { haptics.tick(); vm.openTvTest(d.id) },
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        icon = Sym.Speed,
                        size = PillSize.Medium,
                        maxLines = 2,
                    )
                }
            }
        }
    }
}

/**
 * The Écran tab of the device being cast: the session's state and protocol, and « Voir la diffusion » (its page holds
 * the quality, the pause and the stop). No source to pick: nothing here would change the running session.
 */
@Composable
private fun CastingScreenTab(vm: MainViewModel, d: Device, session: ScreenSession) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        DeviceTopBar(
            title = d.name,
            subtitle = S(R.string.castflow_screen_subtitle, session.protocol.label),
            onBack = { vm.back() },
            trailingIcon = null,
        )
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 4.dp, end = 16.dp)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .padding(bottom = 128.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HeroCard {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (session.isMedia) InfoChip(Sym.PhotoLibrary, S(R.string.castflow_source_media))
                    else when (session.status) {
                        SessionStatus.Paused -> StatusChip(S(R.string.session_subtitle_paused), cs.outline)
                        SessionStatus.Lost -> StatusChip(S(R.string.session_subtitle_lost), AllcastTheme.protocols.warning)
                        else -> StatusChip(S(R.string.session_subtitle_live), AllcastTheme.protocols.live, blink = true)
                    }
                    InfoChip(session.protocol.glyph, session.protocol.label)
                }
                // The title and body follow the session, like the chip above them.
                val title = when (session.status) {
                    SessionStatus.Paused -> R.string.castflow_casting_title_paused
                    SessionStatus.Lost -> R.string.session_lost_title
                    else -> R.string.castflow_casting_title
                }
                val body = when {
                    session.status == SessionStatus.Lost -> R.string.castflow_casting_body_lost
                    session.isMedia -> R.string.castflow_casting_body_media
                    else -> R.string.castflow_casting_body
                }
                Text(S(title), Modifier.padding(top = 14.dp), style = Txt.stateTitle, color = accent.onContainer)
                Text(
                    S(body), Modifier.padding(top = 4.dp),
                    style = Txt.body, color = accent.onContainer.copy(alpha = 0.85f),
                )
            }
            PillButton(
                S(if (session.isMedia) R.string.castflow_media_start else R.string.castflow_view_cast),
                onClick = { haptics.tick(); vm.openSession() },
                modifier = Modifier.fillMaxWidth(),
                icon = if (session.isMedia) Sym.PhotoLibrary else Sym.ScreenShare,
                bg = accent.accent,
                fg = accent.onAccent,
                maxLines = 2,
            )
        }
    }
}

/**
 * « Wi-Fi faible : la diffusion risque de saccader », before a cast: the session's weak-link tip (same −67 dBm
 * threshold, same hysteresis, the 5 GHz advice only when the phone is on 2.4 GHz) with the way to Help's « Choppy
 * picture ». It never blocks casting. The link of the device [deviceId] is read only while the page is seen (STARTED):
 * a stopped activity keeps its composition, and nothing is read in the background. [link] null (not read yet, or not
 * on a Wi-Fi): nothing shows.
 */
@Composable
internal fun WeakWifiBeforeCast(
    deviceId: String,
    link: WifiLink?,
    /** Starts reading the link towards the device; returns what [onStop] takes to stop that reading only. */
    onWatch: (String) -> Any,
    onStop: (Any) -> Unit,
    onHelp: (HelpTopic) -> Unit,
) {
    val started = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    DisposableEffect(deviceId, started) {
        // This page's own reading: leaving stops it, never one another device page started meanwhile.
        val token = if (started) onWatch(deviceId) else null
        onDispose { token?.let(onStop) }
    }
    // Hysteresis: the last decision, held between readings (each new reading recomposes).
    val held = remember(deviceId) { booleanArrayOf(false) }
    held[0] = link?.weakAfter(held[0]) ?: false
    val warning = AllcastTheme.protocols.warning
    AnimatedVisibility(held[0], enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        TintedBanner(
            Sym.SignalWifiBad,
            S(R.string.castflow_wifi_weak_title),
            S(if (link?.band == WifiBand.B24) R.string.castflow_wifi_weak_24 else R.string.castflow_wifi_weak_closer),
            warning,
            action = {
                HelpLink(S(R.string.help_link_slow), HelpTopic.Slow, onHelp, Modifier.offset(x = (-12).dp), color = warning)
            },
        )
    }
}

/** True while the phone's « Ne pas déranger » holds notifications back (re-read when the app comes back). */
@Composable
private fun rememberDoNotDisturb(): Boolean {
    val context = LocalContext.current
    fun read(): Boolean = when (context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter) {
        NotificationManager.INTERRUPTION_FILTER_PRIORITY,
        NotificationManager.INTERRUPTION_FILTER_ALARMS,
        NotificationManager.INTERRUPTION_FILTER_NONE -> true
        else -> false
    }
    var on by remember { mutableStateOf(read()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { on = read() }
    return on
}

/** Colours of an option card's drawing: the phone's body, its screen, the faint bits and the highlighted ones. */
@Immutable
private data class IllustrationColors(val body: Color, val screen: Color, val faint: Color, val highlight: Color)

/**
 * `SelectableOptionCard`: r28, padding 16, gap 8. Selected: protocol container, a 3 dp accent ring 3 dp outside and a
 * filled `check_circle`. Otherwise `surfaceContainerLow` and an `outline` ring. Title RF 16/22 600, description RF 13/18.
 * [wide]: across the page, the drawing on the left, the texts beside it.
 */
@Composable
private fun SelectableOptionCard(
    selected: Boolean,
    title: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    wide: Boolean = false,
    illustration: @Composable (IllustrationColors) -> Unit,
) {
    val accent = AllcastTheme.accent
    @Composable fun Color.animated() = animateColorAsState(this, tween(250, easing = Motion.Emphasized), label = "option").value
    val bg = (if (selected) accent.container else cs.surfaceContainerLow).animated()
    val fg = (if (selected) accent.onContainer else cs.onSurface).animated()
    val descColor = (if (selected) accent.onContainer.copy(alpha = 0.85f) else cs.onSurfaceVariant).animated()
    val ring = (if (selected) accent.accent else accent.accent.copy(alpha = 0f)).animated()
    val colors = IllustrationColors(
        body = (if (selected) accent.onContainer else cs.onSurfaceVariant).animated(),
        screen = cs.surface,
        faint = (if (selected) accent.onContainer.copy(alpha = 0.22f) else cs.outlineVariant).animated(),
        highlight = (if (selected) accent.accent else cs.outline).animated(),
    )
    val check: @Composable () -> Unit = {
        Symbol(
            if (selected) Sym.CheckCircle else Sym.RadioButtonUnchecked,
            size = 24.dp, filled = selected, tint = if (selected) accent.accent else cs.outline, description = null,
        )
    }
    val texts: @Composable (Modifier) -> Unit = { m ->
        Column(m) {
            Text(title, style = Txt.listTitle, color = fg)
            Text(description, Modifier.padding(top = 2.dp), style = Txt.supporting, color = descColor)
        }
    }
    val card = modifier
        .selectionRing(ring, 28.dp)
        .clip(RoundedCornerShape(28.dp))
        .background(bg)
        .selectable(selected, enabled, role = Role.RadioButton) { if (!selected) onClick() }
        .padding(16.dp)
        .alpha(if (enabled) 1f else 0.38f)
    if (wide) Row(card, horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        illustration(colors)
        texts(Modifier.weight(1f))
        check()
    } else Column(
        card,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
            illustration(colors)
            check()
        }
        texts(Modifier)
    }
}

/** The drawings are 64 × 108 units shown at 34 × 58 dp (SVG `meet`: uniform scale, centred). */
private val PHONE_DRAWING = DpSize(34.dp, 58.dp)

private fun DrawScope.unitRect(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color, alpha: Float = 1f) {
    val s = size.width / 64f
    val oy = (size.height - 108f * s) / 2f
    drawRoundRect(color, Offset(x * s, oy + y * s), Size(w * s, h * s), CornerRadius(r * s), alpha = alpha)
}

/** « Écran entier »: a phone whose whole screen (status bits, top bar, app grid, dock) is shared. */
@Composable
private fun WholeScreenIllustration(c: IllustrationColors) {
    Canvas(Modifier.size(PHONE_DRAWING)) {
        unitRect(2f, 2f, 60f, 104f, 12f, c.body)
        unitRect(6f, 6f, 52f, 96f, 9f, c.screen)
        unitRect(12f, 12f, 16f, 3f, 1.5f, c.faint)
        unitRect(40f, 12f, 12f, 3f, 1.5f, c.faint)
        unitRect(12f, 19f, 40f, 5f, 2.5f, c.highlight, alpha = 0.55f)
        for (col in 0..2) for (row in 0..2) {
            unitRect(13f + 13f * col, 28f + 14f * row, 9f, 9f, 3f, if (col == row) c.highlight else c.faint)
        }
        unitRect(12f, 80f, 40f, 14f, 5f, c.faint)
    }
}

/** « Une seule appli »: one app window shared, the rest of the phone hatched out. */
@Composable
private fun SingleAppIllustration(c: IllustrationColors) {
    Canvas(Modifier.size(PHONE_DRAWING)) {
        unitRect(2f, 2f, 60f, 104f, 12f, c.body)
        unitRect(6f, 6f, 52f, 96f, 9f, c.screen)
        val s = size.width / 64f
        val oy = (size.height - 108f * s) / 2f
        val hatch = listOf(10f to 20f to (18f to 12f), 10f to 32f to (30f to 12f), 10f to 44f to (42f to 12f), 14f to 52f to (52f to 14f), 26f to 52f to (52f to 26f), 38f to 52f to (52f to 38f))
        hatch.forEach { (a, b) ->
            drawLine(c.faint, Offset(a.first * s, oy + a.second * s), Offset(b.first * s, oy + b.second * s), strokeWidth = 2f * s, cap = StrokeCap.Round)
        }
        unitRect(10f, 40f, 44f, 58f, 7f, c.highlight)
        unitRect(16f, 48f, 20f, 4f, 2f, c.screen)
        unitRect(16f, 58f, 32f, 20f, 4f, c.screen, alpha = 0.85f)
        unitRect(16f, 84f, 24f, 4f, 2f, c.screen)
    }
}

/** « Photos et vidéos »: a landscape picture (sun, hills) on the TV, and the phone's gallery it comes from. */
@Composable
private fun MediaIllustration(c: IllustrationColors) {
    Canvas(Modifier.size(66.dp, 48.dp)) {
        // 88 × 64 units.
        val u = size.width / 88f
        fun rect(x: Float, y: Float, w: Float, h: Float, r: Float, color: Color, alpha: Float = 1f) =
            drawRoundRect(color, Offset(x * u, y * u), Size(w * u, h * u), CornerRadius(r * u), alpha = alpha)
        rect(0f, 2f, 78f, 48f, 8f, c.body)
        rect(4f, 6f, 70f, 40f, 5f, c.screen)
        drawCircle(c.highlight, 5f * u, Offset(24f * u, 18f * u), alpha = 0.55f)
        val hills = Path().apply {
            moveTo(8f * u, 42f * u); lineTo(28f * u, 26f * u); lineTo(38f * u, 34f * u); lineTo(50f * u, 20f * u); lineTo(70f * u, 42f * u); close()
        }
        drawPath(hills, c.highlight)
        rect(26f, 53f, 26f, 4f, 2f, c.body)
        // The phone in front, its gallery three tiles wide, one of them chosen.
        rect(58f, 14f, 30f, 50f, 7f, c.screen)
        rect(60f, 16f, 26f, 46f, 6f, c.body)
        rect(62f, 18f, 22f, 42f, 4f, c.screen)
        for (row in 0..4) for (col in 0..2) {
            rect(64f + 6.5f * col, 21f + 7.5f * row, 5f, 6f, 1.5f, if (row == 1 && col == 1) c.highlight else c.faint)
        }
    }
}
