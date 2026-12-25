package com.allcast.ui.components

import androidx.compose.animation.core.animateDpAsState
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S

/** Space of the status bar (the mockups' empty 32 dp block). */
@Composable
fun StatusBarSpace() = Spacer(Modifier.windowInsetsPadding(WindowInsets.statusBars))

/**
 * Top app bar of the device and settings pages: h64, padding start 4 / end 8, gap 4; 48 dp leading button
 * ([leadingIcon] in `onSurface`), title GSF 22/28 over subtitle RF 12/16, both on one line; trailing 48 dp button in
 * `onSurfaceVariant`, or a 48 dp spacer when [trailingIcon] is null. [subtitleLive]: TalkBack says each change of the
 * subtitle (a state, as on the session page).
 */
@Composable
fun DeviceTopBar(
    title: String,
    subtitle: String?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: String = Sym.ArrowBack,
    leadingLabel: String? = symbolLabel(leadingIcon),
    trailingIcon: String? = Sym.MoreVert,
    trailingLabel: String? = trailingIcon?.let { symbolLabel(it) },
    onTrailing: () -> Unit = {},
    subtitleLive: Boolean = false,
) {
    Row(
        // 64 dp, taller rather than cutting the subtitle with a large font.
        modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 4.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconCircleButton(leadingIcon, onBack, tint = cs.onSurface, label = leadingLabel)
        Column(Modifier.weight(1f)) {
            Text(title, Modifier.semantics { heading() }, style = Txt.topBarTitle, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(
                    subtitle,
                    if (subtitleLive) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                    style = Txt.caption, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailingIcon != null) IconCircleButton(trailingIcon, onTrailing, tint = cs.onSurfaceVariant, label = trailingLabel)
        else Spacer(Modifier.width(48.dp))
    }
}

/** Close-only bar (Connexion, code AirPlay): padding 4/4/0, 48 dp `close` « Annuler ». */
@Composable
fun CloseBar(onClose: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp, end = 4.dp)) {
        IconCircleButton(Sym.Close, onClose, tint = cs.onSurface, label = S(R.string.a11y_cancel))
    }
}

/**
 * Header of the home screens: padding 12/12/0/24, gap 8; « Allcast » GSF 32/40 and the greeting RF 14/20, then the
 * search and settings buttons.
 */
@Composable
fun HomeHeader(
    greeting: String,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier.fillMaxWidth().padding(start = 24.dp, top = 12.dp, end = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f)) {
            Text(S(R.string.app_title), Modifier.semantics { heading() }, style = Txt.brandTitle, color = cs.onSurface)
            Text(greeting, Modifier.padding(top = 4.dp), style = Txt.body, color = cs.onSurfaceVariant)
        }
        TonalIconButton(Sym.Search, onSearch)
        TonalIconButton(Sym.Settings, onSettings)
    }
}

/**
 * Discovery status: h32, padding 0 × 4, gap 10. A 10 dp dot (`primary` pulsing every 1.8 s while [live], static
 * `outline` otherwise), the label RF 13/18 500 and an optional count RF 12/16 600.
 */
@Composable
fun DiscoveryStatusRow(label: String, live: Boolean, modifier: Modifier = Modifier, count: String? = null, onRescan: (() -> Unit)? = null) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PulseDot(cs.primary, size = 10.dp, live = live)
        // TalkBack says when the search starts and ends (not each device counted meanwhile).
        Text(label, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = Txt.statusLabel, color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (count != null) Text(count, style = Txt.countLabel, color = cs.onSurfaceVariant)
        if (onRescan != null) RescanButton(live, onRescan)
    }
}

/** « Relancer la recherche », in the status row: it turns while the quick search runs, and waits for its end. */
@Composable
private fun RescanButton(live: Boolean, onRescan: () -> Unit) {
    val haptics = AllcastTheme.haptics
    val turn = if (live) rememberInfiniteTransition(label = "rescan").animateFloat(
        0f, 360f, infiniteRepeatable(tween(1_200, easing = LinearEasing)), label = "turn",
    ) else null
    Box(
        Modifier.size(48.dp).clip(CircleShape).clickable(enabled = !live, role = Role.Button) { haptics.tick(); onRescan() },
        contentAlignment = Alignment.Center,
    ) {
        Symbol(
            Sym.Refresh, size = 22.dp, tint = if (live) cs.onSurfaceVariant else cs.primary, description = S(R.string.home_action_rescan),
            modifier = Modifier.graphicsLayer { rotationZ = turn?.value ?: 0f },
        )
    }
}

/** Solid dot with one 2 dp ring pulsing every [periodMs] when [live]. */
@Composable
fun PulseDot(color: Color, size: Dp = 12.dp, live: Boolean = true, periodMs: Int = 1800, modifier: Modifier = Modifier) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        if (live) PulseRing(color, size, periodMs)
        Box(Modifier.size(size).clip(CircleShape).background(color))
    }
}

/**
 * Per-device floating dock, ported from All Radio Tools: h64, padding 8, gap 6, r32 on the accent container, 14 dp
 * elevation shadow. It squashes when it appears and each time [key] (the device) changes. Leading 48 dp circle
 * (`grid_view` « Tous les appareils »), then the Écran tab, selected (Allcast casts only the screen; a photo goes to the
 * TV by mirroring). Shown on a device's page only. Colours come from LocalAccent, which cross-fades with the device's
 * protocol.
 */
@Composable
fun FloatingDock(
    key: Any,
    onScreen: () -> Unit,
    onAllDevices: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val acc = AllcastTheme.accent
    val shadow = AllcastTheme.protocols.shadow
    val shape = RoundedCornerShape(32.dp)
    val dockLabel = S(R.string.dock_semantics)
    val squash = remember { Animatable(0f) }
    LaunchedEffect(key) {
        squash.snapTo(1f)
        launch { squash.animateTo(0f, spring(0.5f, 500f)) }
    }
    Row(
        modifier
            .graphicsLayer {
                scaleX = 1f + 0.06f * squash.value
                scaleY = 1f - 0.1f * squash.value
            }
            .semantics { paneTitle = dockLabel; isTraversalGroup = true }
            .shadow(14.dp, shape, ambientColor = shadow, spotColor = shadow)
            .clip(shape)
            .background(acc.container)
            .height(64.dp)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onAllDevices),
            contentAlignment = Alignment.Center,
        ) {
            Symbol(Sym.GridView, size = 24.dp, tint = acc.onContainer, description = S(R.string.dock_all_devices))
        }
        DockTabButton(Sym.ScreenShare, S(R.string.dock_tab_screen), true, onScreen)
    }
}

/**
 * A tab of the dock (All Radio Tools' TabButton): its icon alone, or opened into a pill with its label. Opening and
 * closing, the pill's own colour fades in and out, the icon fills, and the icon and label slide with the pill's width,
 * clipped by it rather than squeezed into an ellipsis.
 */
@Composable
private fun DockTabButton(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    val acc = AllcastTheme.accent
    val style = Txt.sectionHeader
    // Open, the tab is as wide as its label needs (longer in some languages), never under 128 dp.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelW = remember(label) { with(density) { measurer.measure(label, style).size.width.toDp() } }
    val open = maxOf(128.dp, TabIcon + TabGap + labelW + 32.dp)
    val width by animateDpAsState(if (active) open else TabClosed, Motion.standard(), label = "tabW")
    val shown by animateFloatAsState(if (active) 1f else 0f, tween(250, easing = Motion.Emphasized), label = "tabOn")
    // How far open the pill is: the content (icon, then the label at its full width) stays centred as it grows.
    val opened = ((width - TabClosed) / (open - TabClosed)).coerceIn(0f, 1f)
    val fg = lerp(acc.onContainer, acc.onAccent, shown)
    Box(
        Modifier
            .width(width)
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(acc.accent.copy(alpha = acc.accent.alpha * shown))
            .semantics { this.selected = active; contentDescription = label }
            .clickable(role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier
                .offset { IntOffset(((width - TabIcon - (TabGap + labelW) * opened) / 2).roundToPx(), 0) }
                .wrapContentWidth(Alignment.Start, unbounded = true),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Symbol(icon, Modifier.graphicsLayer { alpha = 1f - shown }, size = TabIcon, tint = fg, description = null)
                Symbol(icon, Modifier.graphicsLayer { alpha = shown }, size = TabIcon, filled = true, tint = fg, description = null)
            }
            if (shown > 0.01f) {
                Text(
                    label, Modifier.padding(start = TabGap).graphicsLayer { alpha = shown }.clearAndSetSemantics {},
                    style = style, color = fg, maxLines = 1, softWrap = false,
                )
            }
        }
    }
}

private val TabClosed = 48.dp
private val TabIcon = 24.dp
private val TabGap = 6.dp

/**
 * 150 dp scrim behind the dock: `background` from transparent to 92 % to opaque, as in All Radio Tools. Its top fifth
 * (30 dp) stays clear, so the last item of a page, which stops at the 128 dp dock space, is never tinted.
 */
@Composable
fun BottomFadeScrim(modifier: Modifier = Modifier, height: Dp = 150.dp) {
    val bg = cs.background
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .background(
                Brush.verticalGradient(
                    0f to Color.Transparent, 0.2f to Color.Transparent, 0.6f to bg.copy(alpha = 0.92f), 1f to bg,
                ),
            ),
    )
}
