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
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import kotlinx.coroutines.launch

/** One option of a [SegmentedControl]. */
data class Segment<T>(val value: T, val label: String, val icon: String? = null)

/**
 * The mockups' segmented control: track h48 r24 on `surfaceContainerHigh`, padding and gap 4; a 40 dp r16 pill slides
 * to the selected option, each option taking the track's full 48 dp to the touch. Widths are equal, or
 * content-proportional (CSS `flex: 1 1 auto`) when [equalWidths] is false. Selected = [selectedColor] /
 * [onSelectedColor] with a FILL 1 icon. A label a little too wide for its option spills into its padding (as in CSS);
 * wider (a large font), the options share the room after their labels, each keeping its longest word, the labels wrap
 * between words and the control grows; if even a word cannot fit, the options are stacked. TalkBack reads one radio group, each option with the control's [label] and its
 * place (« Qualité, Auto, 1 sur 3 »).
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
    label: String? = null,
) {
    val haptics = AllcastTheme.haptics
    val density = LocalDensity.current
    // Bounds of each option (its touch area: the drawn option is [SegmentInset] inside it), measured by the layout
    // below, so the pill can slide between them. An option is 48 dp tall, more when a large font wraps its label.
    val xs = remember(options.size) { mutableStateListOf(*Array(options.size) { 0 }) }
    val ys = remember(options.size) { mutableStateListOf(*Array(options.size) { 0 }) }
    val ws = remember(options.size) { mutableStateListOf(*Array(options.size) { 0 }) }
    val hs = remember(options.size) { mutableStateListOf(*Array(options.size) { 0 }) }
    val idx = options.indexOfFirst { it.value == selected }
    var placed by remember { mutableStateOf(false) }
    val pillX = remember { Animatable(0f) }
    val pillY = remember { Animatable(0f) }
    val pillW = remember { Animatable(0f) }
    val pillH = remember { Animatable(0f) }
    LaunchedEffect(idx, placed, xs.toList(), ys.toList(), ws.toList(), hs.toList()) {
        if (idx < 0 || !placed) return@LaunchedEffect
        val tx = xs[idx].toFloat()
        val ty = ys[idx].toFloat()
        val tw = ws[idx].toFloat()
        val th = hs[idx].toFloat()
        if (pillW.value == 0f) { pillX.snapTo(tx); pillY.snapTo(ty); pillW.snapTo(tw); pillH.snapTo(th); return@LaunchedEffect }
        launch { pillX.animateTo(tx, spring(0.78f, 520f)) }
        launch { pillY.animateTo(ty, spring(0.78f, 520f)) }
        launch { pillH.animateTo(th, spring(0.78f, 520f)) }
        pillW.animateTo(tw, spring(0.78f, 520f))
    }
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerHigh)
            .padding(horizontal = 4.dp),
    ) {
        if (idx >= 0 && pillW.value > 0f && pillH.value > 0f) {
            Box(
                Modifier
                    .offset { androidx.compose.ui.unit.IntOffset(pillX.value.toInt(), pillY.value.toInt() + SegmentInset.roundToPx()) }
                    .width(with(density) { pillW.value.toDp() })
                    .height(with(density) { (pillH.value - 2 * SegmentInset.toPx()).coerceAtLeast(0f).toDp() })
                    .clip(RoundedCornerShape(16.dp))
                    .background(selectedColor),
            )
        }
        Layout(
            modifier = Modifier.selectableGroup(),
            content = {
                options.forEachIndexed { i, option ->
                    val active = i == idx
                    val fg by animateColorAsState(
                        if (active) onSelectedColor else cs.onSurfaceVariant,
                        tween(250, easing = Motion.Emphasized), label = "segFg",
                    )
                    val spoken = if (label != null) S(R.string.a11y_segment, label, option.label, i + 1, options.size)
                    else S(R.string.a11y_segment_unlabelled, option.label, i + 1, options.size)
                    val source = remember { MutableInteractionSource() }
                    // The whole track's height takes the touch; the option is drawn 4 dp inside it, under the pill.
                    Row(
                        Modifier
                            .selectable(active, source, indication = null, role = Role.RadioButton) {
                                if (!active) { haptics.segment(); onSelect(option.value) }
                            }
                            .semantics { contentDescription = spoken }
                            .padding(vertical = SegmentInset)
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .indication(source, ripple())
                            .padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (option.icon != null) Symbol(option.icon, size = 18.dp, filled = active, tint = fg, description = null)
                        Text(
                            option.label,
                            Modifier.spillInto(8.dp).clearAndSetSemantics {},
                            style = Txt.segmentLabel, color = fg, textAlign = TextAlign.Center,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
        ) { measurables, constraints ->
            val gap = 4.dp.roundToPx()
            val inset = SegmentInset.roundToPx()
            val total = constraints.maxWidth
            val n = measurables.size
            val free = total - gap * (n - 1)
            val minH = 40.dp.roundToPx() + 2 * inset
            val spill = 2 * 8.dp.roundToPx()
            val natural = measurables.map { it.maxIntrinsicWidth(minH) }
            // Its longest word (and icon): what an option needs not to break a word.
            val minimal = measurables.map { it.minIntrinsicWidth(minH) }
            if (minimal.sum() > free + n * spill) {
                // Even so a word would break (a very large font): the options are stacked, each the track's width.
                val placeables = measurables.map { m -> m.measure(Constraints.fixed(total, m.maxIntrinsicHeight(total).coerceAtLeast(minH))) }
                return@Layout layout(total, placeables.sumOf { it.height }) {
                    var y = 0
                    placeables.forEachIndexed { i, p ->
                        if (xs.size > i) { xs.put(i, 0); ys.put(i, y); ws.put(i, p.width); hs.put(i, p.height) }
                        p.place(0, y)
                        y += p.height
                    }
                    placed = true
                }
            }
            val widths = when {
                equalWidths && minimal.all { it <= free / n + spill } -> List(n) { free / n }
                !equalWidths && natural.sum() <= free -> natural.map { it + (free - natural.sum()) / n }
                // Too wide together (a large font): each keeps its longest word, the rest of the room shared after
                // what its label lacks, and the labels wrap between words (or spill into their padding).
                minimal.sum() < free -> {
                    val lack = natural.zip(minimal) { a, b -> (a - b).coerceAtLeast(0) }
                    val room = free - minimal.sum()
                    minimal.mapIndexed { i, m -> m + if (lack.sum() == 0) room / n else (lack[i].toLong() * room / lack.sum()).toInt() }
                }
                else -> minimal.map { (it.toLong() * free / minimal.sum()).toInt() }
            }
            // Every option as tall as the tallest one (a label wrapped by a large font), 48 dp at least.
            val h = measurables.mapIndexed { i, m -> m.maxIntrinsicHeight(widths[i]) }.maxOrNull()?.coerceAtLeast(minH) ?: minH
            val placeables = measurables.mapIndexed { i, m -> m.measure(Constraints.fixed(widths[i], h)) }
            layout(total, h) {
                var x = 0
                placeables.forEachIndexed { i, p ->
                    if (xs.size > i) { xs.put(i, x); ys.put(i, 0); ws.put(i, p.width); hs.put(i, p.height) }
                    p.place(x, 0)
                    x += p.width + gap
                }
                placed = true
            }
        }
    }
}

/** Space between a segmented control's track and its options (the pill's inset). */
private val SegmentInset = 4.dp

/** Sets [i] only when it changes (a state written during placement must not change for nothing). */
private fun MutableList<Int>.put(i: Int, v: Int) { if (this[i] != v) this[i] = v }

/**
 * A label may use [spill] of its parent's padding on each side (CSS lets a word overflow its box), never more: past
 * that it wraps. It reports no more than its slot, so it is centred over it.
 */
private fun Modifier.spillInto(spill: Dp): Modifier = layout { measurable, constraints ->
    val extra = (spill * 2).roundToPx()
    val wide = if (constraints.hasBoundedWidth) constraints.maxWidth + extra else constraints.maxWidth
    val p = measurable.measure(constraints.copy(minWidth = 0, maxWidth = wide))
    val w = p.width.coerceIn(constraints.minWidth, constraints.maxWidth)
    layout(w, p.height) { p.place((w - p.width) / 2, 0) }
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
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 44.dp) {
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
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
 * All Radio Tools' spinner: a 90° arc in [color] with round caps over a `surfaceContainerHighest` track, 3 dp stroke,
 * one turn per 800 ms.
 */
@Composable
fun CircularSpinner(size: Dp = 24.dp, color: Color = AllcastTheme.accent.accent, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "spinner")
    val a by t.animateFloat(0f, 360f, infiniteRepeatable(tween(800, easing = LinearEasing)), label = "spinner")
    val track = cs.surfaceContainerHighest
    Canvas(modifier.size(size)) {
        val sw = 3.dp.toPx()
        drawCircle(track, size.toPx() / 2 - sw / 2, style = Stroke(sw))
        drawArc(color, a, 90f, false, Offset(sw / 2, sw / 2), Size(this.size.width - sw, this.size.height - sw), style = Stroke(sw, cap = StrokeCap.Round))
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
 * Search bar: h56 r28 on `surfaceContainerHigh`, 48 back button (a `search` glyph instead when [onBack] is null: a
 * search field inside a page that has its own back), RF 16/24 field with a `primary` caret, 48 clear button when
 * there is text.
 */
@Composable
fun SearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    autoFocus: Boolean = false,
    clearLabel: String? = S(R.string.home_search_clear),
    fieldLabel: String? = null,
) {
    val focus = remember { FocusRequester() }
    if (autoFocus) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Row(
        modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerHigh),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) IconCircleButton(Sym.ArrowBack, onBack, tint = cs.onSurface)
        else Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Symbol(Sym.Search, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        }
        // The field is named once ([fieldLabel], else the placeholder): the placeholder itself is not read again.
        val spoken = fieldLabel ?: placeholder.takeIf { it.isNotEmpty() }
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, Modifier.clearAndSetSemantics {}, style = Txt.input, color = cs.onSurfaceVariant, maxLines = 1)
            }
            BasicTextField(
                query, onQueryChange,
                Modifier
                    .fillMaxWidth()
                    .focusRequester(focus)
                    .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier),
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
 * ([clearLabel] for screen readers) unless [clearable] is false (a 12 dp spacer instead).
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

/** Onboarding page dots: current 28 × 8 `primary`, others 8 × 8 `outlineVariant`, gap 8; read « Page 2 sur 3 ». */
@Composable
fun PageIndicator(count: Int, current: Int, modifier: Modifier = Modifier) {
    val spoken = S(R.string.a11y_page_of, current + 1, count)
    Row(modifier.clearAndSetSemantics { contentDescription = spoken }, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { i ->
            val active = i == current
            val w by animateDpAsState(if (active) 28.dp else 8.dp, spring(0.7f, 450f), label = "dotW")
            val c by animateColorAsState(if (active) cs.primary else cs.outlineVariant, tween(250, easing = Motion.Emphasized), label = "dotC")
            Box(Modifier.width(w).height(8.dp).clip(RoundedCornerShape(4.dp)).background(c))
        }
    }
}
