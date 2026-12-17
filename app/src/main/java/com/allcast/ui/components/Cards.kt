package com.allcast.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.allcast.R
import com.allcast.util.S
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.ui.theme.cssLineBox

/** Grouped list shape: [outer] corners at the ends of the group, [inner] between items. */
fun groupShape(index: Int, count: Int, outer: Dp = 24.dp, inner: Dp = 8.dp): Shape = when {
    count == 1 -> RoundedCornerShape(outer)
    index == 0 -> RoundedCornerShape(outer, outer, inner, inner)
    index == count - 1 -> RoundedCornerShape(inner, inner, outer, outer)
    else -> RoundedCornerShape(inner)
}

/** 3 dp ring drawn [gap] outside the bounds, following [radius] (the selected mode card of the Écran tab). */
fun Modifier.selectionRing(color: Color, radius: Dp, width: Dp = 3.dp, gap: Dp = 3.dp): Modifier = drawBehind {
    val o = (gap + width / 2).toPx()
    drawRoundRect(
        color = color,
        topLeft = Offset(-o, -o),
        size = Size(size.width + 2 * o, size.height + 2 * o),
        cornerRadius = CornerRadius(radius.toPx() + o),
        style = Stroke(width.toPx()),
    )
}

/** Set by a scrolling page: its cards rise in when they appear (All Radio Tools' entrance). */
val LocalCardEntrance = staticCompositionLocalOf { false }

/** `surfaceContainerLow` card with 24 dp corners. */
@Composable
fun SectionCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(24.dp),
    color: Color = cs.surfaceContainerLow,
    padding: PaddingValues = PaddingValues(16.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            // On a page, a card that comes in (a page opened, a section that appears) rises into place.
            .then(if (LocalCardEntrance.current) Modifier.fadeUp() else Modifier)
            .fillMaxWidth()
            .clip(shape)
            .background(color)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(padding),
        content = content,
    )
}

/** r32 card in the protocol container, rising into place when it appears, content in on-container (padding 20/20/16 by default). */
@Composable
fun HeroCard(
    modifier: Modifier = Modifier,
    container: Color = AllcastTheme.accent.container,
    onContainer: Color = AllcastTheme.accent.onContainer,
    padding: PaddingValues = PaddingValues(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    CompositionLocalProvider(LocalContentColor provides onContainer) {
        Column(
            modifier.fadeUp().fillMaxWidth().clip(RoundedCornerShape(32.dp)).background(container).padding(padding),
            content = content,
        )
    }
}

/**
 * Banner tinted at 12 % (`TintedBanner` / `TipCard` / `InfoNote`): r24, padding 12/4/12/16, icon 22 in [tint], title
 * RF 14/20 600, body RF 13/18, optional 36 dp dismiss button (All Radio Tools' AdviceCard).
 */
@Composable
fun TintedBanner(
    icon: String,
    title: String,
    body: String,
    tint: Color,
    modifier: Modifier = Modifier,
    iconFilled: Boolean = false,
    onDismiss: (() -> Unit)? = null,
    dismissLabel: String? = symbolLabel(Sym.Close),
    /** Drawn under the body, in the text's column (a SmallTextButton: « Open settings »…). */
    action: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(tint.copy(alpha = 0.12f))
            .padding(start = 16.dp, top = 12.dp, end = 4.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Symbol(icon, Modifier.padding(top = 2.dp), size = 22.dp, filled = iconFilled, tint = tint, description = null)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = Txt.sectionHeader.cssLineBox(), color = cs.onSurface)
            Text(body, style = Txt.supporting.cssLineBox(), color = cs.onSurfaceVariant)
            action?.invoke()
        }
        if (onDismiss != null) {
            IconCircleButton(Sym.Close, onDismiss, size = 36.dp, tint = cs.onSurface, label = dismissLabel)
        }
    }
}

/** Section header: RF 14/20 600 in `primary` (or the accent on device pages). */
@Composable
fun SectionHeader(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = cs.primary,
    padding: PaddingValues = PaddingValues(start = 4.dp, top = 8.dp, end = 4.dp),
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(modifier.fillMaxWidth().padding(padding), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f).semantics { heading() }, style = Txt.sectionHeader, color = color)
        trailing?.invoke(this)
    }
}

/** One item of a grouped list on `surfaceContainerLow` (outer radius 24, inner [inner]). */
@Composable
fun SegmentedListItem(
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    inner: Dp = 8.dp,
    padding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(groupShape(index, count, 24.dp, inner))
            .background(cs.surfaceContainerLow)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(padding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** 1 dp `outlineVariant` separator. */
@Composable
fun Hairline(modifier: Modifier = Modifier) = HorizontalDivider(modifier, color = cs.outlineVariant, thickness = 1.dp)

/** Card of key/value rows: r24, padding 6 × 16, header min-h 36 in the accent, optional footnote. */
@Composable
fun InfoListCard(
    title: String,
    modifier: Modifier = Modifier,
    titleColor: Color = AllcastTheme.accent.accent,
    footnote: String? = null,
    rows: @Composable ColumnScope.() -> Unit,
) {
    SectionCard(modifier, padding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = 36.dp), contentAlignment = Alignment.CenterStart) {
            Text(title, Modifier.semantics { heading() }, style = Txt.sectionHeader, color = titleColor)
        }
        rows()
        if (footnote != null) {
            Text(footnote, Modifier.padding(top = 4.dp, bottom = 10.dp), style = Txt.caption, color = cs.onSurfaceVariant)
        }
    }
}

/** Row of an [InfoListCard]: top hairline, min-h 48, label RF 14/20 `onSurfaceVariant`, value RF 14/20 500 at the end. */
@Composable
fun InfoRow(label: String, value: String, modifier: Modifier = Modifier) {
    Hairline()
    Row(modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Txt.body, color = cs.onSurfaceVariant)
        Spacer(Modifier.width(12.dp).weight(1f))
        Text(value, Modifier.padding(vertical = 8.dp), style = Txt.labelMedium, color = cs.onSurface, textAlign = TextAlign.End)
    }
}

/**
 * Metric tile (r20, `surfaceContainerLow`, padding 14/16): icon 16 + RF 12/16 label (two lines with a large font),
 * value GSF 28/32 tnum with its unit RF 12/16 on the baseline. TalkBack reads it as one « label, value unit », or
 * « label, unknown » when nothing is measured yet ([known] false: the value shows « — »).
 */
@Composable
fun MetricTile(label: String, value: String, modifier: Modifier = Modifier, unit: String = "", icon: String? = null, known: Boolean = true) {
    val spoken = if (known) listOf(label, "$value $unit".trim()).joinToString(", ") else S(R.string.session_metric_unknown_spoken, label)
    // The value's 32 sp line box, as in the mockup (32 dp at the default font size), growing with a larger font.
    val valueLine = with(LocalDensity.current) { 32.sp.toDp() }
    Column(
        modifier
            .clip(RoundedCornerShape(20.dp))
            .background(cs.surfaceContainerLow)
            .clearAndSetSemantics { contentDescription = spoken }
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (icon != null) {
                // The glyph's line is taller than the icon (19 dp for 16): keep the row at the label's 16 dp.
                Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                    Symbol(icon, Modifier.wrapContentSize(unbounded = true), size = 16.dp, tint = cs.onSurfaceVariant, description = null)
                }
            }
            Text(label, style = Txt.caption.cssLineBox(), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        // The value's line box: Google Sans Flex is taller than that (35 dp at 28 sp), so it overflows it evenly instead
        // of growing the tile (82 dp).
        Row(Modifier.padding(top = 6.dp).height(valueLine), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(value, Modifier.alignByBaseline().wrapContentHeight(unbounded = true), style = Txt.metric, color = cs.onSurface, maxLines = 1)
            if (unit.isNotEmpty()) Text(unit, Modifier.alignByBaseline(), style = Txt.caption.cssLineBox(), color = cs.onSurfaceVariant)
        }
    }
}

/** 8 dp dot. */
@Composable
fun Dot(color: Color, size: Dp = 8.dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(RoundedCornerShape(50)).background(color))
}
