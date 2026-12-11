package com.allcast.ui.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.allcast.R
import com.allcast.model.Protocol
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.floatingShadow
import com.allcast.ui.components.glyph
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S

/**
 * Protocoles › Ordre de priorité (spec 04 §4.6): the explanatory row, then one [ProtocolPriorityRow] per protocol.
 * A long press on a row's handle lifts it; dragging moves it among the others and the ranks follow. The new order is
 * saved on release ([onReorder]). TalkBack reaches the same through the handle's « Monter » / « Descendre » actions.
 */
@Composable
internal fun ProtocolPriorityGroup(order: List<Protocol>, onReorder: (List<Protocol>) -> Unit) {
    // Read through state: the drag gesture outlives recompositions (and a change of the haptics setting).
    val haptics by rememberUpdatedState(AllcastTheme.haptics)
    val save by rememberUpdatedState(onReorder)
    var items by remember { mutableStateOf(order) }
    var dragging by remember { mutableStateOf<Protocol?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    val heights = remember { mutableStateMapOf<Protocol, Int>() }
    val gap = with(LocalDensity.current) { 2.dp.toPx() }
    // Follows the saved order, except in the middle of a drag.
    LaunchedEffect(order) { if (dragging == null) items = order }

    fun move(from: Int, to: Int) {
        if (to !in items.indices || from == to) return
        items = items.toMutableList().apply { add(to, removeAt(from)) }
        save(items)
    }

    val count = items.size + 1
    SettingsGroup {
        SettingsRow(0, count, Sym.SwapVert, S(R.string.settings_priority), S(R.string.settings_priority_sub))
        items.forEachIndexed { i, p ->
            key(p) {
                val lifted = dragging == p
                ProtocolPriorityRow(
                    rank = i + 1,
                    protocol = p,
                    index = i + 1,
                    count = count,
                    lifted = lifted,
                    modifier = Modifier
                        .onSizeChanged { heights[p] = it.height }
                        .zIndex(if (lifted) 1f else 0f)
                        .graphicsLayer { translationY = if (lifted) offset else 0f },
                    handle = Modifier.pointerInput(p) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                dragging = p
                                offset = 0f
                                haptics.longPress()
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                offset += amount.y
                                val at = items.indexOf(p)
                                val next = items.getOrNull(at + 1)
                                val prev = items.getOrNull(at - 1)
                                if (next != null && offset > ((heights[next] ?: 0) + gap) / 2f) {
                                    items = items.toMutableList().apply { add(at + 1, removeAt(at)) }
                                    offset -= (heights[next] ?: 0) + gap
                                    haptics.segment()
                                } else if (prev != null && offset < -((heights[prev] ?: 0) + gap) / 2f) {
                                    items = items.toMutableList().apply { add(at - 1, removeAt(at)) }
                                    offset += (heights[prev] ?: 0) + gap
                                    haptics.segment()
                                }
                            },
                            onDragEnd = {
                                dragging = null
                                offset = 0f
                                haptics.confirm()
                                save(items)
                            },
                            onDragCancel = {
                                dragging = null
                                offset = 0f
                                save(items)
                            },
                        )
                    },
                    onMoveUp = if (i > 0) ({ move(i, i - 1) }) else null,
                    onMoveDown = if (i < items.lastIndex) ({ move(i, i + 1) }) else null,
                )
            }
        }
    }
}

/**
 * One protocol of the priority list (spec 04 §4.6): h64, padding 8 8 8 16, gap 12. Rank RF 14/20 700 (24 wide), the
 * protocol's 36/r12/20 tile, its name RF 16/22 500, and the 48 dp drag handle « Déplacer <nom> ». [lifted] raises it
 * while dragged.
 */
@Composable
internal fun ProtocolPriorityRow(
    rank: Int,
    protocol: Protocol,
    index: Int,
    count: Int,
    lifted: Boolean,
    modifier: Modifier = Modifier,
    handle: Modifier = Modifier,
    onMoveUp: (() -> Unit)? = null,
    onMoveDown: (() -> Unit)? = null,
) {
    val lift by animateFloatAsState(if (lifted) 1f else 0f, Motion.standard(), label = "lift")
    val shape = settingsShape(index, count)
    val name = protocol.label
    val moveLabel = S(R.string.settings_move, name)
    val up = S(R.string.settings_move_up)
    val down = S(R.string.settings_move_down)
    Row(
        modifier
            .graphicsLayer {
                val s = 1f + 0.02f * lift
                scaleX = s; scaleY = s
            }
            .then(if (lift > 0f) Modifier.floatingShadow(shape, (4 * lift).dp, (18 * lift).dp) else Modifier)
            .fillMaxWidth()
            .clip(shape)
            .background(lerp(cs.surfaceContainerLow, cs.surfaceContainerHighest, lift))
            .padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(rank.toString(), Modifier.width(24.dp), style = Txt.rankNumber, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
        ProtocolIconTile(protocol, protocol.glyph, size = 36.dp, radius = 12.dp, glyphSize = 20.dp)
        Text(name, Modifier.weight(1f), style = Txt.settingsTitle, color = cs.onSurface, maxLines = 1)
        Box(
            handle
                .size(48.dp)
                .clip(CircleShape)
                .background(cs.onSurface.copy(alpha = 0.08f * lift))
                .semantics {
                    contentDescription = moveLabel
                    customActions = listOfNotNull(
                        onMoveUp?.let { f -> CustomAccessibilityAction(up) { f(); true } },
                        onMoveDown?.let { f -> CustomAccessibilityAction(down) { f(); true } },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Symbol(Sym.DragIndicator, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        }
    }
}
