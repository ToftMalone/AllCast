package com.allcast.ui.addip

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.AllcastFilterChip
import com.allcast.ui.components.AllcastTextField
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.SectionCard
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.SuggestionChip
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.miracast.css
import com.allcast.ui.theme.cs
import com.allcast.util.S

/**
 * Ajout par adresse IP (spec 03 §6): the TV's address (validated as it is typed, with recent addresses as chips), the
 * device found there, its name and room. An app-level form, so it keeps the app's primary colours. Probing arrives
 * with discovery (step 2): the « Appareil trouvé » card shows only when [probe] answers for the typed address.
 */
@Composable
fun AddIpScreen(
    vm: MainViewModel,
    probe: MainViewModel.ProbeResult? = vm.probe.collectAsStateWithLifecycle().value,
) {
    val toaster = LocalToaster.current
    val history by vm.addressHistory.collectAsStateWithLifecycle()
    val draft = remember { vm.addIpDraft }
    val presets = listOf(
        S(R.string.other_addip_room_living),
        S(R.string.other_addip_room_bedroom),
        S(R.string.other_addip_room_office),
        S(R.string.other_addip_room_kitchen),
    )

    var ip by rememberSaveable { mutableStateOf(draft?.ip.orEmpty()) }
    var name by rememberSaveable { mutableStateOf(draft?.name.orEmpty()) }
    var room by rememberSaveable { mutableStateOf(draft?.room) }
    var customRooms by rememberSaveable { mutableStateOf(listOfNotNull(draft?.room?.takeIf { it !in presets })) }
    var customOpen by rememberSaveable { mutableStateOf(false) }
    var customText by rememberSaveable { mutableStateOf("") }
    // An incomplete address only shows as an error once the user says they are done typing.
    var submitted by rememberSaveable { mutableStateOf(false) }
    var autoFocused by rememberSaveable { mutableStateOf(false) }

    val state = ipv4State(ip)
    val isError = state == Ipv4.Invalid || (submitted && state == Ipv4.Partial)
    val found = probe?.takeIf { state == Ipv4.Valid && it.host == ip }
    val ipFocus = remember { FocusRequester() }
    val nameFocus = remember { FocusRequester() }
    val customFocus = remember { FocusRequester() }
    val haptics = AllcastTheme.haptics

    // The address is what the user came to type.
    LaunchedEffect(Unit) {
        if (!autoFocused) {
            autoFocused = true
            runCatching { ipFocus.requestFocus() }
        }
    }
    LaunchedEffect(customOpen) { if (customOpen) runCatching { customFocus.requestFocus() } }

    fun commitCustomRoom() {
        val r = customText.trim()
        if (r.isNotEmpty()) {
            if (r !in presets && r !in customRooms) customRooms = customRooms + r
            room = r
        }
        customText = ""
        customOpen = false
    }

    fun add() {
        if (state != Ipv4.Valid) { submitted = true; return }
        val finalName = name.trim().ifEmpty { found?.name ?: ip }
        vm.addManualDevice(finalName, room, ip)
        toaster.show(S(R.string.other_addip_added, finalName))
        vm.home()
    }

    Column(
        Modifier
            .fillMaxSize()
            // The keyboard shrinks the scrolling area, so the focused field can scroll above it.
            .imePadding()
            .verticalScroll(rememberScrollState())
            .windowInsetsPadding(WindowInsets.navigationBars),
    ) {
        StatusBarSpace()
        DeviceTopBar(
            title = S(R.string.other_addip_title),
            subtitle = S(R.string.other_addip_subtitle),
            onBack = { vm.back() },
            trailingIcon = null,
        )
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(S(R.string.other_addip_intro), style = Txt.stateBody.css, color = cs.onSurfaceVariant)

            Column {
                AllcastTextField(
                    value = ip,
                    // Spaces dropped, and the comma of some French number pads read as a dot.
                    onValueChange = { ip = it.filterNot(Char::isWhitespace).replace(',', '.'); submitted = false },
                    label = S(R.string.other_addip_ip_label),
                    leadingIcon = Sym.Router,
                    keyboardType = KeyboardType.Uri,
                    // Done on a whole address moves on to the name.
                    onDone = { submitted = true; if (state == Ipv4.Valid) runCatching { nameFocus.requestFocus() } },
                    isError = isError,
                    focusRequester = ipFocus,
                    clearLabel = S(R.string.other_addip_clear),
                )
                if (isError) {
                    Text(
                        S(R.string.other_addip_ip_error),
                        Modifier.padding(start = 16.dp, top = 4.dp, end = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = Txt.caption.css,
                        color = cs.error,
                    )
                }
                if (history.isNotEmpty()) {
                    Row(
                        Modifier.padding(top = 12.dp).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        history.forEach { h ->
                            SuggestionChip(h, Sym.History, onClick = { haptics.tick(); ip = h; submitted = false })
                        }
                    }
                }
            }

            if (found != null) FoundDeviceCard(found)

            AllcastTextField(
                value = name,
                onValueChange = { name = it },
                label = S(R.string.other_addip_name_label),
                leadingIcon = Sym.Edit,
                placeholder = found?.name.orEmpty(),
                focusRequester = nameFocus,
                clearable = false,
            )

            Column {
                Text(
                    S(R.string.other_addip_rooms),
                    Modifier.padding(horizontal = 4.dp).semantics { heading() },
                    style = Txt.sectionHeader.css,
                    color = cs.primary,
                )
                // Chips are 32 dp tall in a 44 dp touch target: rows 40 apart, 12 below the header.
                FlowRow(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy((-4).dp),
                ) {
                    (presets + customRooms).forEach { r ->
                        AllcastFilterChip(r, selected = room == r, onClick = { room = if (room == r) null else r })
                    }
                    AllcastFilterChip(
                        S(R.string.other_addip_room_other),
                        selected = false,
                        onClick = { if (customOpen) commitCustomRoom() else customOpen = true },
                        leadingIcon = Sym.Add,
                    )
                }
                if (customOpen) {
                    AllcastTextField(
                        value = customText,
                        onValueChange = { customText = it },
                        label = S(R.string.other_addip_room_custom_label),
                        modifier = Modifier.padding(top = 8.dp),
                        leadingIcon = Sym.Add,
                        onDone = { commitCustomRoom() },
                        focusRequester = customFocus,
                        clearLabel = S(R.string.other_addip_clear),
                    )
                }
            }

            PillButton(
                S(R.string.other_addip_add),
                onClick = { add() },
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                icon = Sym.Add,
                size = PillSize.Large,
                enabled = state == Ipv4.Valid,
            )
        }
    }
}

/**
 * The device that answered at the typed address: its icon tile in its protocol's container, « Appareil trouvé » in
 * the success green, its name and protocols (r24, `surfaceContainerLow`, padding 14 × 16).
 */
@Composable
private fun FoundDeviceCard(probe: MainViewModel.ProbeResult) {
    val order = AllcastTheme.settings.protocolOrder
    val protocols = probe.protocols.distinct().sortedBy { p -> order.indexOf(p).let { if (it < 0) Int.MAX_VALUE else it } }
    val primary = protocols.firstOrNull() ?: Protocol.Browser
    val success = AllcastTheme.protocols.success
    val meta = when {
        protocols.size > 1 -> S(R.string.other_addip_found_also, protocols.first().label, protocols.drop(1).joinToString(", ") { it.label })
        else -> protocols.firstOrNull()?.label.orEmpty()
    }
    SectionCard(
        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        padding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ProtocolIconTile(primary, probe.kind.glyph, size = 44.dp, radius = 14.dp, glyphSize = 24.dp, filled = true)
            Column(Modifier.weight(1f)) {
                Text(S(R.string.other_addip_found), style = Txt.countLabel.css, color = success)
                Text(probe.name, style = Txt.listTitle.css, color = cs.onSurface, maxLines = 1)
                if (meta.isNotEmpty()) Text(meta, style = Txt.supporting.css, color = cs.onSurfaceVariant, maxLines = 1)
            }
            Symbol(Sym.CheckCircle, size = 24.dp, filled = true, tint = success, description = null)
        }
    }
}

/** Glyph of a kind of device. */
private val DeviceKind.glyph: String
    get() = when (this) {
        DeviceKind.Tv -> Sym.Tv
        DeviceKind.Dongle -> Sym.Cast
        DeviceKind.SetTopBox -> Sym.LiveTv
        DeviceKind.Speaker -> Sym.Speaker
        DeviceKind.Computer, DeviceKind.Unknown -> Sym.Devices
    }

/** Where an IPv4 address being typed stands. */
internal enum class Ipv4 { Empty, Partial, Valid, Invalid }

/**
 * Checks [s] as an IPv4 address being typed: Valid for four numbers 0–255 (no leading zero), Partial while it can
 * still become one (« 192.168. »), Invalid when it cannot.
 */
internal fun ipv4State(s: String): Ipv4 {
    if (s.isEmpty()) return Ipv4.Empty
    if (s.any { it != '.' && it !in '0'..'9' }) return Ipv4.Invalid
    val parts = s.split('.')
    if (parts.size > 4) return Ipv4.Invalid
    parts.forEachIndexed { i, p ->
        if (p.isEmpty()) {
            if (i != parts.lastIndex) return Ipv4.Invalid
        } else if (p.length > 3 || p.toInt() > 255 || (p.length > 1 && p[0] == '0')) {
            return Ipv4.Invalid
        }
    }
    return if (parts.size == 4 && parts.last().isNotEmpty()) Ipv4.Valid else Ipv4.Partial
}
