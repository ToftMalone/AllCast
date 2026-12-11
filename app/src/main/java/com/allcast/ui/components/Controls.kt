package com.allcast.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import kotlinx.coroutines.launch

/** One option of a [SegmentedControl]. */
data class Segment<T>(val value: T, val label: String, val icon: String? = null)

/**
 * The mockups' segmented control: track h48 r24 on `surfaceContainerHigh`, padding and gap 4; a 40 dp r16 pill slides
 * to the selected option (44 dp touch). Widths are equal, or content-proportional (CSS `flex: 1 1 auto`) when
 * [equalWidths] is false. Selected = [selectedColor] / [onSelectedColor] with a FILL 1 icon.
 */
@Composable
fun <T> SegmentedControl(
    options: List<Segment<T>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    equalWidths: Boolean = true,
    selectedColor: Color = cs.primary,
    onSelectedColor: Color = cs.onPrimary,
) {
    val haptics = AllcastTheme.haptics
    val density = LocalDensity.current
    // Bounds of each option, measured by the layout below, so the pill can slide between them.
    val xs = remember(options.size) { mutableStateListOf(*Array(options.size) { 0 }) }
    val ws = remember(options.size) { mutableStateListOf(*Array(options.size) { 0 }) }
    val idx = options.indexOfFirst { it.value == selected }
    var placed by remember { mutableStateOf(false) }
    val pillX = remember { Animatable(0f) }
    val pillW = remember { Animatable(0f) }
    LaunchedEffect(idx, placed, xs.toList(), ws.toList()) {
        if (idx < 0 || !placed) return@LaunchedEffect
        val tx = xs[idx].toFloat()
        val tw = ws[idx].toFloat()
        if (pillW.value == 0f) { pillX.snapTo(tx); pillW.snapTo(tw); return@LaunchedEffect }
        launch { pillX.animateTo(tx, spring(0.78f, 520f)) }
        pillW.animateTo(tw, spring(0.78f, 520f))
    }
    Box(
        modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerHigh)
            .padding(4.dp),
    ) {
        if (idx >= 0 && pillW.value > 0f) {
            Box(
                Modifier
                    .offset { androidx.compose.ui.unit.IntOffset(pillX.value.toInt(), 0) }
                    .width(with(density) { pillW.value.toDp() })
                    .height(40.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(selectedColor),
            )
        }
        Layout(
            content = {
                options.forEachIndexed { i, option ->
                    val active = i == idx
                    val fg by animateColorAsState(
                        if (active) onSelectedColor else cs.onSurfaceVariant,
                        tween(250, easing = Motion.Emphasized), label = "segFg",
                    )
                    Row(
                        Modifier
                            .height(40.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .selectable(active, role = Role.RadioButton) { if (!active) { haptics.segment(); onSelect(option.value) } }
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (option.icon != null) Symbol(option.icon, size = 18.dp, filled = active, tint = fg, description = null)
                        // A label a little too wide spills into the padding (as in CSS) instead of being cut.
                        Text(option.label, Modifier.wrapContentWidth(unbounded = true), style = Txt.segmentLabel, color = fg, maxLines = 1, softWrap = false)
                    }
                }
            },
        ) { measurables, constraints ->
            val gap = 4.dp.roundToPx()
            val total = constraints.maxWidth
            val n = measurables.size
            val free = total - gap * (n - 1)
            val widths = if (equalWidths) {
                List(n) { free / n }
            } else {
                val natural = measurables.map { it.maxIntrinsicWidth(40.dp.roundToPx()) }
                val extra = ((free - natural.sum()) / n).coerceAtLeast(0)
                natural.map { it + extra }
            }
            val placeables = measurables.mapIndexed { i, m -> m.measure(Constraints.fixed(widths[i], 40.dp.roundToPx())) }
            layout(total, 40.dp.roundToPx()) {
                var x = 0
                placeables.forEachIndexed { i, p ->
                    if (xs.size > i && (xs[i] != x || ws[i] != p.width)) { xs[i] = x; ws[i] = p.width }
                    p.place(x, 0)
                    x += p.width + gap
                }
                placed = true
            }
        }
    }
}

/** M3 switch of the mockups: 52 × 32 track, 24 thumb with a 16 `check` when on; 44 dp touch height. */
@Composable
fun AllcastSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    accent: Color = cs.primary,
    onAccent: Color = cs.onPrimary,
) {
    val haptics = AllcastTheme.haptics
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 44.dp) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange?.let { cb -> { v: Boolean -> haptics.tick(); cb(v) } },
            modifier = modifier,
            thumbContent = if (checked) {
                { Symbol(Sym.Check, size = 16.dp, tint = accent, description = null) }
            } else null,
            colors = SwitchDefaults.colors(
                checkedTrackColor = accent,
                checkedThumbColor = onAccent,
                checkedIconColor = accent,
                checkedBorderColor = accent,
            ),
        )
    }
}

/**
 * Fixed-length arc spinner: radius 9/24 and stroke 3/24 of [size], track in the accent at 20 %, arc ≈ 32 % of the
 * circumference with round caps, one turn per second.
 */
@Composable
fun CircularSpinner(size: Dp = 24.dp, color: Color = AllcastTheme.accent.accent, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "spinner")
    val angle by t.animateFloat(0f, 360f, infiniteRepeatable(tween(1000, easing = LinearEasing)), label = "spinner")
    Canvas(modifier.size(size).graphicsLayer { rotationZ = angle }) {
        val u = this.size.minDimension / 24f
        val r = 9f * u
        val stroke = 3f * u
        drawCircle(color.copy(alpha = 0.2f), r, style = Stroke(stroke))
        drawArc(
            color, startAngle = -90f, sweepAngle = 360f * 18f / 56.55f, useCenter = false,
            topLeft = Offset(center.x - r, center.y - r), size = Size(2 * r, 2 * r),
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
    }
}

/** Horizontal level track: h8 r4 on `surfaceContainerHighest`, filled to [fraction] in [color]. */
@Composable
fun LevelTrack(fraction: Float, color: Color, modifier: Modifier = Modifier, height: Dp = 8.dp, track: Color = cs.surfaceContainerHighest) {
    val f by animateFloatAsState(fraction.coerceIn(0f, 1f), Motion.standard(), label = "level")
    Box(modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(height / 2)).background(track)) {
        Box(Modifier.fillMaxWidth(f).height(height).clip(RoundedCornerShape(height / 2)).background(color))
    }
}

/**
 * Search bar: h56 r28 on `surfaceContainerHigh`, 48 back button, RF 16/24 field with a `primary` caret, 48 clear
 * button when there is text.
 */
@Composable
fun SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    autoFocus: Boolean = false,
    clearLabel: String? = symbolLabel(Sym.Close),
    fieldLabel: String? = null,
) {
    val focus = remember { FocusRequester() }
    if (autoFocus) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Row(
        modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerHigh),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconCircleButton(Sym.ArrowBack, onBack, tint = cs.onSurface)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, style = Txt.input, color = cs.onSurfaceVariant, maxLines = 1)
            BasicTextField(
                query, onQueryChange,
                Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .then(if (fieldLabel != null) Modifier.semantics { contentDescription = fieldLabel } else Modifier),
                textStyle = Txt.input.copy(color = cs.onSurface),
                singleLine = true,
                cursorBrush = SolidColor(cs.primary),
            )
        }
        if (query.isNotEmpty()) IconCircleButton(Sym.Close, { onQueryChange("") }, tint = cs.onSurfaceVariant, label = clearLabel)
        else Spacer(Modifier.width(48.dp))
    }
}

/**
 * Filled text field of the mockups: r16/16/4/4 on `surfaceContainerHigh`, padding 8/4/6/16, leading 24 icon, label RF
 * 12/16 500 (`primary` when focused), value RF 16/24, 2 dp `primary` indicator when focused, 44 dp clear button
 * ([clearLabel] for screen readers) unless [clearable] is false (a 12 dp spacer instead, as « Nom » on Ajout-IP).
 */
@Composable
fun AllcastTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    leadingIcon: String? = null,
    placeholder: String = "",
    keyboardType: KeyboardType = KeyboardType.Text,
    onDone: (() -> Unit)? = null,
    isError: Boolean = false,
    focusRequester: FocusRequester? = null,
    clearable: Boolean = true,
    clearLabel: String? = symbolLabel(Sym.Cancel),
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val indicator = when {
        isError -> cs.error
        focused -> cs.primary
        else -> cs.onSurfaceVariant
    }
    val indicatorH by animateDpAsState(if (focused || isError) 2.dp else 1.dp, tween(150), label = "ind")
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 4.dp))
            .background(cs.surfaceContainerHigh)
            .drawBehind {
                val h = indicatorH.toPx()
                drawRect(indicator, topLeft = Offset(0f, size.height - h), size = Size(size.width, h))
            }
            .padding(start = 16.dp, top = 8.dp, end = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (leadingIcon != null) Symbol(leadingIcon, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        Column(Modifier.weight(1f)) {
            Text(label, style = Txt.labelSmall.copy(lineHeightStyle = FieldLines), color = if (isError) cs.error else if (focused) cs.primary else cs.onSurfaceVariant)
            Box(contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && placeholder.isNotEmpty()) Text(placeholder, style = Txt.input.copy(lineHeightStyle = FieldLines), color = cs.onSurfaceVariant, maxLines = 1)
                BasicTextField(
                    value, onValueChange,
                    Modifier.fillMaxWidth().then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
                    textStyle = Txt.input.copy(color = cs.onSurface, lineHeightStyle = FieldLines),
                    singleLine = true,
                    cursorBrush = SolidColor(if (isError) cs.error else cs.primary),
                    interactionSource = source,
                    keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
                )
            }
        }
        if (clearable && value.isNotEmpty()) IconCircleButton(Sym.Cancel, { onValueChange("") }, size = 44.dp, iconSize = 22.dp, tint = cs.onSurfaceVariant, label = clearLabel)
        else Spacer(Modifier.width(12.dp))
    }
}

/**
 * Full 16 + 24 dp lines for the label and value, as in the mockups' CSS (Compose trims the first and last lines by
 * default, which made a field without a clear button 46 dp tall instead of 54).
 */
private val FieldLines = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

/** Onboarding page dots: current 28 × 8 `primary`, others 8 × 8 `outlineVariant`, gap 8. */
@Composable
fun PageIndicator(count: Int, current: Int, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { i ->
            val active = i == current
            val w by animateDpAsState(if (active) 28.dp else 8.dp, Motion.standard(), label = "dotW")
            val c by animateColorAsState(if (active) cs.primary else cs.outlineVariant, tween(250), label = "dotC")
            Box(Modifier.width(w).height(8.dp).clip(RoundedCornerShape(4.dp)).background(c))
        }
    }
}

/** A row that the whole of is one click target with a ripple, without changing its layout. */
fun Modifier.rowClick(onClick: (() -> Unit)?): Modifier =
    if (onClick == null) this else this.clickable(role = Role.Button, onClick = onClick)
