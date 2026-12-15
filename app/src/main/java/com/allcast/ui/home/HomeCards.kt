package com.allcast.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.unit.Dp
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.remember
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.animateColorAsState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.MirrorChoice
import com.allcast.model.Protocol
import com.allcast.ui.LocalCardBounds
import com.allcast.ui.components.Badge
import com.allcast.ui.components.ExpressButton
import com.allcast.ui.components.ProtocolShape
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.selectionRing
import com.allcast.ui.components.touchArea
import com.allcast.ui.theme.AccentRoles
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
 * How much a dimmed card fades, per part (the owner's « fade only the container »): the container goes as pale as
 * before (alpha 0.5 over the page), the decorative protocol tile fades to 0.6, and the texts and the badge only to
 * 0.9, so that they keep at least 4.5:1 against the faded container in light and dark (DimmedCardContrastTest).
 */
internal object CardDim {
    const val CONTAINER = 0.5f
    const val TEXT = 0.9f
    const val SHAPE = 0.6f
}

/** What [cardMotion] gives a card: its modifier, the selection ring's progress, its shadow and how dimmed it is (0–1). */
private data class CardMotion(val modifier: Modifier, val ring: Float, val elevation: Dp, val dim: Float)

/** The alpha of a part that fades to [to] when the card is fully dimmed ([dim] 1). */
private fun dimmed(to: Float, dim: Float) = 1f - (1f - to) * dim

/**
 * Motion of a card into its [state], as All Radio Tools' network cards: scale 1.03 when selected, 0.96 when dimmed
 * (spring(0.8, 380)). Returns the modifier, the selection ring's progress (tween 200), the shadow's elevation (0 → 10
 * dp, tween 300) and the dim progress (0 → 1, tween 250), which each part of the card applies on its own ([CardDim]):
 * never one alpha on the whole card, which would fade the texts with the container.
 */
@Composable
private fun cardMotion(state: CardState): CardMotion {
    val scale by animateFloatAsState(
        when (state) {
            CardState.Selected -> 1.03f
            CardState.Dimmed -> 0.96f
            CardState.Normal -> 1f
        },
        Motion.standard(),
        label = "cardScale",
    )
    val dim by animateFloatAsState(if (state == CardState.Dimmed) 1f else 0f, tween(250, easing = Motion.Emphasized), label = "cardDim")
    val ring by animateFloatAsState(if (state == CardState.Selected) 1f else 0f, tween(200, easing = Motion.Emphasized), label = "cardRing")
    val elevation by animateDpAsState(if (state == CardState.Selected) 10.dp else 0.dp, tween(300, easing = Motion.Emphasized), label = "cardElev")
    val m = Modifier
        .zIndex(if (state == CardState.Selected) 1f else 0f)
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    // Fade the shadow with the card, or it shows through the faded container (All Radio Tools).
    return CardMotion(m, ring, elevation * (1f - dim), dim)
}

/**
 * A discovered device on the home screen: the recommended [hero] card (r28, min-h 156, « Recommandé » badge, RF 18/24
 * title) or a grid tile (min-h 164, RF 17/22 title), in its accent's container colours ([protocol]: the design's
 * colour of the device, never named on the card). [subtitle]: its state, when it says. Selected, it lifts with a 3 dp
 * accent ring and a floating shadow, and opens on the device's protocols ([choices], the recommended one marked and
 * preselected, [chosen] the one picked) and the express button; dimmed, its colours fade but its texts stay readable ([CardDim]); tapped, it takes the selection. Its bounds go to
 * [LocalCardBounds] so the device's page grows out of it.
 */
@Composable
fun DeviceCard(
    device: Device,
    protocol: Protocol,
    hero: Boolean,
    subtitle: String?,
    state: CardState,
    choices: List<MirrorChoice>,
    chosen: MirrorChoice?,
    onChoose: (MirrorChoice) -> Unit,
    onSelect: () -> Unit,
    onOpen: () -> Unit,
    onExpress: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * The protocol of the session that casts to the device (null: none). No protocol to recommend or pick then, and
     * the button, in that protocol's colours, opens the session (« Voir la diffusion »).
     */
    castingProtocol: Protocol? = null,
) {
    val casting = castingProtocol != null
    val roles = AllcastTheme.protocols[protocol]
    val bounds = LocalCardBounds.current
    val haptics = AllcastTheme.haptics
    val (motion, ring, elevation, dim) = cardMotion(state)
    val shadow = AllcastTheme.protocols.shadow
    val selected = state == CardState.Selected
    Box(
        modifier
            .then(motion)
            .onGloballyPositioned { bounds[device.id] = it.boundsInRoot() },
    ) {
        if (elevation > 0.dp) {
            Box(Modifier.matchParentSize().shadow(elevation, CardShape, ambientColor = shadow, spotColor = shadow))
        }
        Column(
            Modifier
                .fillMaxWidth()
                .then(if (ring > 0f) Modifier.selectionRing(roles.accent.copy(alpha = roles.accent.alpha * ring), 28.dp) else Modifier)
                .clip(CardShape)
                .background(roles.container.copy(alpha = roles.container.alpha * dimmed(CardDim.CONTAINER, dim)))
                .semantics { this.selected = selected }
                // A dimmed card stays clickable: tapping it moves the selection to it.
                .clickable(
                    role = Role.Button,
                    onClickLabel = S(if (selected) R.string.home_a11y_open else R.string.home_a11y_select),
                ) {
                    if (selected) onOpen() else { if (state == CardState.Dimmed) haptics.segment() else haptics.tick(); onSelect() }
                }
                .heightIn(min = if (hero) 156.dp else 164.dp)
                .padding(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                ProtocolShape(
                    protocol,
                    size = 56.dp,
                    glyph = deviceGlyph(device, protocol),
                    kind = deviceShape(device, protocol),
                    // Per draw, as the whole card was faded before: an offscreen layer would clip the shape's turn.
                    modifier = Modifier.graphicsLayer {
                        alpha = dimmed(CardDim.SHAPE, dim)
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    },
                )
                if (hero && !casting) {
                    Badge(
                        S(R.string.home_badge_recommended), roles.accent, roles.onAccent,
                        Modifier.padding(start = 8.dp).graphicsLayer { alpha = dimmed(CardDim.TEXT, dim) },
                        icon = Sym.Star,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Spacer(Modifier.weight(1f))
            // Each text fades on its own (a layer on the whole column would multiply the alphas).
            Text(
                device.name,
                Modifier.graphicsLayer { alpha = dimmed(CardDim.TEXT, dim) },
                style = if (hero) Txt.cardTitleLarge else Txt.cardTitle,
                color = roles.onContainer,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    Modifier.padding(top = 4.dp).graphicsLayer { alpha = dimmed(CardDim.TEXT, dim) },
                    style = Txt.supporting,
                    color = roles.onContainer.copy(alpha = 0.85f),
                )
            }
            AnimatedVisibility(
                selected,
                enter = fadeIn(tween(220, 60, Motion.Emphasized)) + expandVertically(spring(0.8f, 420f), Alignment.Top),
                exit = fadeOut(tween(120)) + shrinkVertically(spring(0.9f, 500f), Alignment.Top),
            ) {
                Column {
                    if (!casting && choices.isNotEmpty() && chosen != null) {
                        ProtocolChoices(choices, chosen, onChoose, roles, Modifier.padding(top = 14.dp))
                    }
                    ProvideAccent(castingProtocol ?: protocol) {
                        ExpressButton(
                            S(
                                when {
                                    casting -> R.string.home_action_view_cast
                                    hero -> R.string.home_action_mirror
                                    else -> R.string.home_action_mirror_short
                                },
                            ),
                            onExpress,
                            Modifier.padding(top = 14.dp),
                            icon = if (casting) Sym.ScreenShare else Sym.Cast,
                        )
                    }
                }
            }
        }
    }
}

/**
 * The selected device's protocols, a single choice in the card's accent colours (in the ranking's order, best first):
 * « Diffuser avec », one h40 r20 row per protocol (48 dp to the touch, taller with a large font; the picked one filled
 * with the accent, a star on the recommended one), then how the picked one mirrors (« Recommandé · en direct », « avec 15 à 20 s de retard »).
 */
@Composable
private fun ProtocolChoices(
    choices: List<MirrorChoice>,
    chosen: MirrorChoice,
    onChoose: (MirrorChoice) -> Unit,
    roles: AccentRoles,
    modifier: Modifier = Modifier,
) {
    val haptics = AllcastTheme.haptics
    val recommended = S(R.string.home_badge_recommended)
    Column(modifier) {
        Text(S(R.string.home_protocol_title), style = Txt.chipLabel, color = roles.onContainer.copy(alpha = 0.85f))
        Column(Modifier.padding(top = 6.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            choices.forEach { c ->
                val active = c.protocol == chosen.protocol
                val bg by animateColorAsState(
                    if (active) roles.accent else roles.onContainer.copy(alpha = 0.08f),
                    tween(250, easing = Motion.Emphasized), label = "choiceBg",
                )
                val fg by animateColorAsState(
                    if (active) roles.onAccent else roles.onContainer,
                    tween(250, easing = Motion.Emphasized), label = "choiceFg",
                )
                val source = remember { MutableInteractionSource() }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 40.dp)
                        .touchArea(vertical = 4.dp)
                        .selectable(active, source, indication = null, role = Role.RadioButton) { if (!active) { haptics.segment(); onChoose(c) } }
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(bg)
                        .indication(source, ripple())
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(c.protocol.label, Modifier.weight(1f), style = Txt.sectionHeader, color = fg, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (c.recommended) Symbol(Sym.Star, size = 16.dp, filled = true, tint = fg, description = recommended)
                }
            }
        }
        val how = S(
            when {
                chosen.throughSystem -> R.string.home_protocol_system
                chosen.live -> R.string.home_protocol_live
                else -> R.string.home_protocol_delayed
            },
        )
        val line = if (chosen.recommended) recommended + S(R.string.home_separator) + how else how.replaceFirstChar { it.titlecase() }
        Text(line, Modifier.padding(top = 6.dp), style = Txt.supporting, color = roles.onContainer.copy(alpha = 0.85f))
    }
}
