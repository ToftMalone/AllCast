package com.allcast.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs

/** Height of the large and medium pill buttons. */
enum class PillSize(val height: Dp, val padding: Dp, val icon: Dp) {
    /** 56: padding 0 × 28, RF 16/20 600, icon 20 (All Radio Tools' pill: 20 dp at every height). */
    Large(56.dp, 28.dp, 20.dp),
    /** 48: padding 0 × 18, RF 15/20 600, icon 20. */
    Medium(48.dp, 18.dp, 20.dp),
}

/**
 * Filled pill button (`PrimaryPillButton` / `AccentButton` / `CtaPill`): primary colours on app screens, the protocol
 * accent on device screens. [icon] leads (filled), [trailingIcon] follows the label (onboarding: 22 dp, outlined). No
 * haptic of its own, as in All Radio Tools: the start actions add their confirm.
 */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String? = null,
    trailingIcon: String? = null,
    iconFilled: Boolean = true,
    bg: Color = cs.primary,
    fg: Color = cs.onPrimary,
    size: PillSize = PillSize.Large,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(size.height / 2)
    Row(
        modifier
            .height(size.height)
            .clip(shape)
            .background(if (enabled) bg else cs.onSurface.copy(alpha = 0.12f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = size.padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        val color = if (enabled) fg else cs.onSurface.copy(alpha = 0.38f)
        if (icon != null) Symbol(icon, size = size.icon, filled = iconFilled, tint = color, description = null)
        Text(
            text,
            style = if (size == PillSize.Large) Txt.buttonLarge else Txt.buttonMedium,
            color = color, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
        )
        if (trailingIcon != null) Symbol(trailingIcon, size = 22.dp, tint = color, description = null)
    }
}

/**
 * Outlined pill (`AccentOutlinedButton`): 1 dp inset stroke in `outline` (or [stroke]), transparent, content in [fg]
 * (the accent, or the hero's on-container for `OnContainerOutlinedButton`).
 */
@Composable
fun OutlinedPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String? = null,
    iconFilled: Boolean = false,
    fg: Color = AllcastTheme.accent.accent,
    stroke: Color = cs.outline,
    size: PillSize = PillSize.Large,
) {
    val shape = RoundedCornerShape(size.height / 2)
    Row(
        modifier
            .height(size.height)
            .clip(shape)
            .border(1.dp, stroke, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = size.padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Symbol(icon, size = size.icon, filled = iconFilled, tint = fg, description = null)
        Text(
            text,
            style = if (size == PillSize.Large) Txt.buttonLarge else Txt.buttonMedium,
            color = fg, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Small text button: h44, r22, padding 0 × 12, gap 2, RF 13/18 600, transparent. */
@Composable
fun SmallTextButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = cs.primary,
    icon: String? = null,
) {
    Row(
        modifier
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Symbol(icon, size = 18.dp, tint = color, description = null)
        Text(text, style = Txt.chipLabel, color = color, maxLines = 1)
    }
}

/** « Dupliquer l’écran » in the selected card: full width, h40, r20, accent, `cast` 18 + RF 14/20 600. */
@Composable
fun ExpressButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: String = Sym.Cast) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    Row(
        modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(accent.accent)
            .clickable(role = Role.Button) { haptics.confirm(); onClick() }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        Symbol(icon, size = 18.dp, filled = true, tint = accent.onAccent, description = null)
        Text(text, style = Txt.sectionHeader, color = accent.onAccent, maxLines = 1, softWrap = false)
    }
}

/** 48 dp circular icon button with a 24 dp glyph. */
@Composable
fun IconCircleButton(
    icon: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    bg: Color = Color.Transparent,
    tint: Color = LocalContentColor.current,
    size: Dp = 48.dp,
    iconSize: Dp = 24.dp,
    filled: Boolean = false,
    enabled: Boolean = true,
    label: String? = symbolLabel(icon),
) {
    Box(
        modifier
            .size(size)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Symbol(icon, size = iconSize, tint = tint, filled = filled, description = label) }
}

/** Home header button: 48 circle on `surfaceContainerHigh`, 24 icon in `onSurfaceVariant`. */
@Composable
fun TonalIconButton(icon: String, onClick: () -> Unit, modifier: Modifier = Modifier, label: String? = symbolLabel(icon)) =
    IconCircleButton(icon, onClick, modifier, bg = cs.surfaceContainerHigh, tint = cs.onSurfaceVariant, label = label)
