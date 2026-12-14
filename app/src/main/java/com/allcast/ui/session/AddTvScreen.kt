package com.allcast.ui.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.TvLinkState
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.EmptyState
import com.allcast.ui.components.IconTile
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.components.SegmentedListItem
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.device.nameInSentence
import com.allcast.ui.device.shortName
import com.allcast.ui.home.ProtocolChoices
import com.allcast.ui.home.deviceGlyph
import com.allcast.ui.home.deviceStateLine
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S

/**
 * « Ajouter une TV » (session › ⋮): the devices found, less the session's own and those only Miracast reaches, each with
 * the protocol Allcast recommends for it (preselected; the selected card offers the others, as on the home screen);
 * then « Ajouter à la diffusion ». No new consent: the running capture serves both TVs. A delayed protocol next to a
 * live first TV is said before adding (15 to 20 s behind it). The pick lives only while the page is open.
 */
@Composable
fun AddTvScreen(vm: MainViewModel) {
    val session by vm.session.collectAsStateWithLifecycle()
    LaunchedEffect(session == null) {
        if (session == null && vm.nav.value.page == Page.AddTv) vm.home()
    }
    DisposableEffect(Unit) { onDispose { vm.addSelect(null) } }
    val s = session ?: return
    val devices by vm.devices.collectAsStateWithLifecycle()
    val selected by vm.addSelected.collectAsStateWithLifecycle()
    // The pick is read below (addChosen); collected so that a new pick redraws the page.
    vm.addPick.collectAsStateWithLifecycle().value
    val first = vm.device(s.deviceId)?.name.orEmpty()
    val firstName = nameInSentence(shortName(first.ifEmpty { s.protocol.label }))
    val candidates = vm.addCandidates(devices)
    // A device that left the list is no longer picked.
    LaunchedEffect(candidates.map { it.id }, selected) {
        if (selected != null && candidates.none { it.id == selected }) vm.addSelect(null)
    }
    val firstLive = s.tvs.first().let { it.link != TvLinkState.Connecting && !it.delayed }
    val haptics = AllcastTheme.haptics
    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        DeviceTopBar(
            title = S(R.string.session_add_title),
            subtitle = S(R.string.session_add_subtitle, firstName),
            onBack = { vm.back() },
            trailingIcon = Sym.Help,
            onTrailing = { vm.openHelp(com.allcast.model.HelpTopic.TwoTvs) },
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(S(R.string.session_add_intro), style = Txt.body, color = cs.onSurfaceVariant)
            if (candidates.isEmpty()) {
                EmptyState(
                    icon = Sym.Tv,
                    title = S(R.string.session_add_empty_title),
                    body = S(R.string.session_add_empty_body),
                    primary = {
                        PillButton(S(R.string.home_action_rescan), onClick = { vm.refreshDiscovery() }, icon = Sym.Refresh, bg = cs.primary, fg = cs.onPrimary)
                    },
                )
            } else {
                SectionHeader(S(R.string.session_add_found))
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    candidates.forEachIndexed { i, d ->
                        AddCandidate(vm, d, i, candidates.size, d.id == selected, firstLive, firstName) {
                            if (d.id != selected) {
                                haptics.segment()
                                vm.addSelect(d.id)
                            }
                        }
                    }
                }
            }
            Text(S(R.string.session_add_footnote), style = Txt.footnote, color = cs.onSurfaceVariant)
            val picked = candidates.firstOrNull { it.id == selected }
            val roles = picked?.let { AllcastTheme.protocols[vm.addChosen(it)?.protocol ?: it.primary] }
            val enabled = picked != null
            Spacer(Modifier.height(4.dp))
            PillButton(
                S(R.string.session_add_button),
                onClick = { if (picked != null) { haptics.confirm(); vm.addTv(picked.id) } },
                modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.38f),
                icon = Sym.Add,
                bg = roles?.accent ?: cs.primary,
                fg = roles?.onAccent ?: cs.onPrimary,
                enabled = enabled,
            )
        }
    }
}

/** One device found: its tile, name and state with the recommended protocol; selected, its protocols to pick from. */
@Composable
private fun AddCandidate(
    vm: MainViewModel,
    d: Device,
    index: Int,
    count: Int,
    selected: Boolean,
    firstLive: Boolean,
    firstName: String,
    onSelect: () -> Unit,
) {
    val choices = vm.addChoices(d)
    val chosen = vm.addChosen(d) ?: return
    val recommended = choices.first()
    val roles = AllcastTheme.protocols[chosen.protocol]
    val fg = if (selected) roles.onContainer else cs.onSurface
    val sub = if (selected) roles.onContainer.copy(alpha = 0.85f) else cs.onSurfaceVariant
    SegmentedListItem(
        index, count,
        modifier = Modifier.selectable(selected, role = Role.RadioButton, onClick = onSelect),
        inner = 4.dp,
        bg = if (selected) roles.container else cs.surfaceContainerLow,
    ) {
        CompositionLocalProvider(LocalContentColor provides fg) {
            Column(Modifier.weight(1f)) {
                androidx.compose.foundation.layout.Row(
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Selected, the tile takes the accent (as the home screen's selected card): on the card's container
                    // colour, the container-coloured tile would not show.
                    if (selected) {
                        IconTile(deviceGlyph(d, recommended.protocol), roles.accent, roles.onAccent, size = 44.dp, radius = 14.dp, glyphSize = 24.dp)
                    } else {
                        ProtocolIconTile(recommended.protocol, deviceGlyph(d, recommended.protocol), size = 44.dp, radius = 14.dp, glyphSize = 24.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(d.name, style = Txt.listTitle, color = fg, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            deviceStateLine(d) + S(R.string.home_separator) + recommended.protocol.label,
                            style = Txt.supporting, color = sub, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Symbol(
                        if (selected) Sym.CheckCircle else Sym.RadioButtonUnchecked,
                        size = 24.dp,
                        filled = selected,
                        tint = if (selected) roles.accent else cs.outline,
                        description = null,
                    )
                }
                AnimatedVisibility(
                    selected,
                    enter = fadeIn(tween(200, 100)) + expandVertically(tween(300, easing = Motion.Emphasized)),
                    exit = fadeOut(tween(120)) + shrinkVertically(tween(300, easing = Motion.Emphasized)),
                ) {
                    Column {
                        ProtocolChoices(choices, chosen, { vm.addPick.value = d.id to it.protocol }, roles, Modifier.padding(top = 10.dp))
                        if (firstLive && !chosen.live) {
                            Text(
                                S(R.string.session_add_mixed, firstName),
                                Modifier.padding(top = 6.dp),
                                style = Txt.supporting,
                                color = roles.onContainer.copy(alpha = 0.85f),
                            )
                        }
                    }
                }
            }
        }
    }
}
