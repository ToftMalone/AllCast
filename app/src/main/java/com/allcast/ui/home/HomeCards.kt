package com.allcast.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.Protocol
import com.allcast.ui.LocalCardBounds
import com.allcast.ui.components.Badge
import com.allcast.ui.components.ExpressButton
import com.allcast.ui.components.ProtocolShape
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.floatingShadow
import com.allcast.ui.components.selectionRing
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.util.S

private val CardShape = RoundedCornerShape(28.dp)

/** How a home card stands: as on Main, lifted (the selected device) or dimmed (another device is selected). */
enum class CardState { Normal, Selected, Dimmed }

/**
 * Spring of a card into its [state]: scale 1.03 when selected, 0.96 and alpha 0.5 when dimmed. Returns the modifier
 * and the lift progress (0 → 1) that fades the selection ring and the shadow in.
 */
@Composable
private fun cardMotion(state: CardState): Pair<Modifier, Float> {
    val scale by animateFloatAsState(
        when (state) {
            CardState.Selected -> 1.03f
            CardState.Dimmed -> 0.96f
            CardState.Normal -> 1f
        },
        if (state == CardState.Selected) spring(0.55f, 500f) else spring(0.8f, 420f),
        label = "cardScale",
    )
    val alpha by animateFloatAsState(if (state == CardState.Dimmed) 0.5f else 1f, tween(260, easing = Motion.Emphasized), label = "cardAlpha")
    val lift by animateFloatAsState(if (state == CardState.Selected) 1f else 0f, tween(260, easing = Motion.Emphasized), label = "cardLift")
    val m = Modifier
        .zIndex(if (state == CardState.Selected) 1f else 0f)
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            this.alpha = alpha
            // Per-draw alpha: an offscreen layer would clip the selection ring drawn outside the bounds.
            compositingStrategy = CompositingStrategy.ModulateAlpha
        }
    return m to lift
}

/**
 * A discovered device on the home screen: the recommended [hero] card (r28, min-h 156, « Recommandé » badge, RF 18/24
 * title) or a grid tile (min-h 164, RF 17/22 title), in its protocol's container colours. Selected, it lifts with a 3 dp
 * accent ring, a floating shadow and the express button; dimmed, it fades and does nothing. Its bounds go to
 * [LocalCardBounds] so the device's page grows out of it.
 */
@Composable
fun DeviceCard(
    device: Device,
    protocol: Protocol,
    hero: Boolean,
    subtitle: String,
    state: CardState,
    onSelect: () -> Unit,
    onOpen: () -> Unit,
    onExpress: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val roles = AllcastTheme.protocols[protocol]
    val bounds = LocalCardBounds.current
    val haptics = AllcastTheme.haptics
    val (motion, lift) = cardMotion(state)
    val selected = state == CardState.Selected
    Box(
        modifier
            .then(motion)
            .onGloballyPositioned { bounds[device.id] = it.boundsInRoot() },
    ) {
        if (lift > 0f) {
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer { alpha = lift; compositingStrategy = CompositingStrategy.ModulateAlpha }
                    .floatingShadow(CardShape, 10.dp, 24.dp),
            )
        }
        Column(
            Modifier
                .fillMaxWidth()
                .then(if (lift > 0f) Modifier.selectionRing(roles.accent.copy(alpha = roles.accent.alpha * lift), 28.dp) else Modifier)
                .clip(CardShape)
                .background(roles.container)
                .semantics { this.selected = selected }
                .clickable(
                    enabled = state != CardState.Dimmed,
                    role = Role.Button,
                    onClickLabel = S(if (selected) R.string.home_a11y_open else R.string.home_a11y_select),
                ) {
                    if (selected) onOpen() else { haptics.tick(); onSelect() }
                }
                .heightIn(min = if (hero) 156.dp else 164.dp)
                .padding(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                ProtocolShape(protocol, size = 56.dp, glyph = deviceGlyph(device, protocol), kind = deviceShape(device, protocol))
                if (hero) {
                    Badge(S(R.string.home_badge_recommended), roles.accent, roles.onAccent, Modifier.padding(start = 8.dp), icon = Sym.Star)
                }
            }
            Spacer(Modifier.height(12.dp))
            Spacer(Modifier.weight(1f))
            Text(device.name, style = if (hero) Txt.cardTitleLarge else Txt.cardTitle, color = roles.onContainer)
            Text(subtitle, Modifier.padding(top = 4.dp), style = Txt.supporting, color = roles.onContainer.copy(alpha = 0.85f))
            AnimatedVisibility(
                selected,
                enter = fadeIn(tween(220, 60, Motion.Emphasized)) + expandVertically(spring(0.8f, 420f), Alignment.Top),
                exit = fadeOut(tween(120)) + shrinkVertically(spring(0.9f, 500f), Alignment.Top),
            ) {
                ProvideAccent(protocol) {
                    ExpressButton(
                        S(if (hero) R.string.home_action_mirror else R.string.home_action_mirror_short),
                        onExpress,
                        Modifier.padding(top = 14.dp),
                    )
                }
            }
        }
    }
}

/** « Un autre écran ? »: the web-browser receiver, r28, min-h 80, Navigateur colours, orbit 56, chevron. */
@Composable
fun BrowserCard(state: CardState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val roles = AllcastTheme.protocols.browser
    val (motion, _) = cardMotion(state)
    Row(
        modifier
            .then(motion)
            .fillMaxWidth()
            .heightIn(min = 80.dp)
            .clip(CardShape)
            .background(roles.container)
            .clickable(enabled = state != CardState.Dimmed, role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ProtocolShape(Protocol.Browser, size = 56.dp)
        Column(Modifier.weight(1f)) {
            Text(S(R.string.home_browser_title), style = Txt.cardTitle, color = roles.onContainer)
            Text(
                S(R.string.home_browser_subtitle),
                Modifier.padding(top = 2.dp),
                style = Txt.supporting,
                color = roles.onContainer.copy(alpha = 0.85f),
            )
        }
        Symbol(Sym.ChevronRight, size = 24.dp, tint = roles.onContainer, description = null)
    }
}
