package com.allcast.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.model.Protocol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs

/** h28 pill on `surface` with an 8 dp dot (static or blinking) and RF 12/16 500 (« Prête », « En direct · 0:42 »). */
@Composable
fun StatusChip(text: String, dot: Color, modifier: Modifier = Modifier, blink: Boolean = false) {
    Row(
        modifier
            .height(28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(cs.surface)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (blink) BlinkDot(dot, 8.dp) else Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Text(text, style = Txt.labelSmall, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** h32 r10 chip on `surface`: 18 dp accent icon + RF 13/18 500. */
@Composable
fun InfoChip(icon: String, text: String, modifier: Modifier = Modifier, iconTint: Color = AllcastTheme.accent.accent, iconFilled: Boolean = true) {
    Row(
        modifier
            .height(32.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(cs.surface)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Symbol(icon, size = 18.dp, filled = iconFilled, tint = iconTint, description = null)
        Text(text, style = Txt.statusLabel, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** h28 r14 badge, RF 12/16 700 ls 0.3, optional 16 dp icon (« Recommandé » with a filled star). */
@Composable
fun Badge(text: String, bg: Color, fg: Color, modifier: Modifier = Modifier, icon: String? = null, iconFilled: Boolean = true) {
    Row(
        modifier
            .height(28.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) Symbol(icon, size = 16.dp, filled = iconFilled, tint = fg, description = null)
        Text(text, style = Txt.badge, color = fg, maxLines = 1, softWrap = false)
    }
}

/** Pill tag, padding 4 × 10, RF 11/14 600: protocol container colours, or neutral when [protocol] is null. */
@Composable
fun Tag(text: String, protocol: Protocol? = null, modifier: Modifier = Modifier) {
    val roles = protocol?.let { AllcastTheme.protocols[it] }
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .background(roles?.container ?: cs.surfaceContainerHighest)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(text, style = Txt.tag, color = roles?.onContainer ?: cs.onSurfaceVariant, maxLines = 1, softWrap = false)
    }
}

/**
 * M3 filter chip of the mockups: h32 (44 touch), r8, RF 13/18 600. Selected: `primaryContainer` with a `check` 18.
 * Unselected: 1 dp `outlineVariant` stroke, `onSurfaceVariant`.
 */
@Composable
fun AllcastFilterChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: String? = null,
) {
    val bg by animateColorAsState(if (selected) cs.primaryContainer else Color.Transparent, tween(200, easing = Motion.Emphasized), label = "chip")
    val haptics = AllcastTheme.haptics
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier
            .height(44.dp)
            .semantics { this.selected = selected }
            .clickable(role = Role.Checkbox, indication = null, interactionSource = null) { haptics.tick(); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .height(32.dp)
                .clip(shape)
                .background(bg)
                .then(if (selected) Modifier else Modifier.border(1.dp, cs.outlineVariant, shape))
                .padding(start = if (selected || leadingIcon != null) 8.dp else 14.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val fg = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant
            if (selected) Symbol(Sym.Check, size = 18.dp, tint = fg, description = null)
            else if (leadingIcon != null) Symbol(leadingIcon, size = 18.dp, tint = fg, description = null)
            Text(text, style = Txt.chipLabel, color = fg, maxLines = 1)
        }
    }
}

/** h32 r8 outlined suggestion chip with a leading 18 dp icon, RF 13/18 500 (history of addresses). */
@Composable
fun SuggestionChip(text: String, icon: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier
            .height(32.dp)
            .clip(shape)
            .border(1.dp, cs.outlineVariant, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Symbol(icon, size = 18.dp, tint = cs.onSurfaceVariant, description = null)
        Text(text, style = Txt.statusLabel, color = cs.onSurfaceVariant, maxLines = 1)
    }
}

/**
 * Rounded square in the protocol container colour with the glyph in on-container. Presets: 36/r12/20, 40/r14/22,
 * 44/r14/24, 48/r14/26, 48/r16/22.
 */
@Composable
fun ProtocolIconTile(
    protocol: Protocol,
    glyph: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    radius: Dp = 14.dp,
    glyphSize: Dp = 22.dp,
    filled: Boolean = glyph != Sym.Language,
) {
    val roles = AllcastTheme.protocols[protocol]
    IconTile(glyph, roles.container, roles.onContainer, modifier, size, radius, glyphSize, filled)
}

/** Rounded square tile holding a glyph. */
@Composable
fun IconTile(
    glyph: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    radius: Dp = 14.dp,
    glyphSize: Dp = 22.dp,
    filled: Boolean = true,
) {
    Box(modifier.size(size).clip(RoundedCornerShape(radius)).background(bg), contentAlignment = Alignment.Center) {
        Symbol(glyph, size = glyphSize, filled = filled, tint = fg, description = null)
    }
}
