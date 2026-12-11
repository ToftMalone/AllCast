package com.allcast.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.model.Protocol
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
 * `onSurfaceVariant`, or a 48 dp spacer when [trailingIcon] is null.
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
) {
    Row(
        modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconCircleButton(leadingIcon, onBack, tint = cs.onSurface, label = leadingLabel)
        Column(Modifier.weight(1f)) {
            Text(title, style = Txt.topBarTitle, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, style = Txt.caption, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
            Text(S(R.string.app_title), style = Txt.brandTitle, color = cs.onSurface)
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
fun DiscoveryStatusRow(label: String, live: Boolean, modifier: Modifier = Modifier, count: String? = null) {
    Row(
        modifier.fillMaxWidth().height(32.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PulseDot(if (live) cs.primary else cs.outline, size = 10.dp, live = live)
        Text(label, Modifier.weight(1f), style = Txt.statusLabel, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (count != null) Text(count, style = Txt.countLabel, color = cs.onSurfaceVariant)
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

/** The tabs of a device's dock. */
enum class DockTab { Screen, Media }

/** What the dock's leading button does. */
enum class DockLeading { Deselect, AllDevices }

/**
 * Per-device floating dock: h64, padding 8, gap 6, r32 on the protocol container, floating shadow. Leading 48 dp
 * circle (`close` « Désélectionner » or `grid_view` « Tous les appareils »), then the Écran and Médias tabs: the
 * selected one is an accent pill (min-w 128, h48, r24, FILL 1 icon + RF 14/20 600 label), the other a 48 dp icon.
 * Médias is at 38 % and inert when [mediaEnabled] is false.
 */
@Composable
fun FloatingDock(
    protocol: Protocol,
    selected: DockTab,
    onSelect: (DockTab) -> Unit,
    leading: DockLeading,
    onLeading: () -> Unit,
    modifier: Modifier = Modifier,
    mediaEnabled: Boolean = true,
) {
    val roles = AllcastTheme.protocols[protocol]
    val shape = RoundedCornerShape(32.dp)
    val dockLabel = S(R.string.dock_semantics)
    Row(
        modifier
            .semantics { paneTitle = dockLabel; isTraversalGroup = true }
            .floatingShadow(shape, 8.dp, 22.dp)
            .clip(shape)
            .background(roles.container)
            .padding(8.dp)
            .height(48.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconCircleButton(
            if (leading == DockLeading.Deselect) Sym.Close else Sym.GridView,
            onLeading,
            tint = roles.onContainer,
            label = S(if (leading == DockLeading.Deselect) R.string.dock_deselect else R.string.dock_all_devices),
        )
        DockTabButton(Sym.ScreenShare, S(R.string.dock_tab_screen), selected == DockTab.Screen, true, roles.accent, roles.onAccent, roles.onContainer) { onSelect(DockTab.Screen) }
        DockTabButton(Sym.PhotoLibrary, S(R.string.dock_tab_media), selected == DockTab.Media, mediaEnabled, roles.accent, roles.onAccent, roles.onContainer) { onSelect(DockTab.Media) }
    }
}

@Composable
private fun DockTabButton(
    icon: String,
    label: String,
    active: Boolean,
    enabled: Boolean,
    accent: Color,
    onAccent: Color,
    onContainer: Color,
    onClick: () -> Unit,
) {
    val haptics = AllcastTheme.haptics
    val bg by animateColorAsState(if (active) accent else accent.copy(alpha = 0f), tween(250, easing = Motion.Emphasized), label = "tabBg")
    val fg by animateColorAsState(if (active) onAccent else onContainer, tween(250, easing = Motion.Emphasized), label = "tabFg")
    val minW by animateDpAsState(if (active) 128.dp else 48.dp, spring(0.7f, 420f), label = "tabW")
    Row(
        Modifier
            .alpha(if (enabled) 1f else 0.38f)
            .widthIn(min = minW)
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(bg)
            .semantics { this.selected = active; if (!active) contentDescription = label }
            .clickable(enabled = enabled && !active, role = Role.Tab) { haptics.segment(); onClick() }
            .padding(horizontal = if (active) 20.dp else 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Symbol(icon, size = 24.dp, filled = active, tint = fg, description = null)
        AnimatedVisibility(
            active,
            enter = fadeIn(tween(200, 80)) + expandHorizontally(spring(0.8f, 420f)),
            exit = fadeOut(tween(100)) + shrinkHorizontally(spring(0.8f, 420f)),
        ) {
            Text(label, style = Txt.sectionHeader, color = fg, maxLines = 1, softWrap = false)
        }
    }
}

/** 150 dp scrim behind the dock: `surface` from transparent to 92 % to opaque. */
@Composable
fun BottomFadeScrim(modifier: Modifier = Modifier, height: Dp = 150.dp) {
    val s = cs.surface
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .background(Brush.verticalGradient(0f to s.copy(alpha = 0f), 0.5f to s.copy(alpha = 0.92f), 1f to s)),
    )
}

/** Minimum height of a list row with a 44 dp touch target. */
val RowMinHeight = 44.dp

/** Keeps a header row at least 44 dp tall. */
fun Modifier.minTouchRow(): Modifier = this.heightIn(min = RowMinHeight)
