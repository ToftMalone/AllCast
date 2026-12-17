package com.allcast.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.MirrorChoice
import com.allcast.ui.components.Segment
import com.allcast.ui.components.SegmentedControl
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S

/**
 * « Diffuser avec » on a device's page, when more than one of its protocols mirrors ([MainViewModel.mirrorChoices]):
 * Allcast's recommended one marked and preselected, the user free to pick another (amnesic: kept for this device's
 * page only). Nothing when there is no choice to make.
 */
@Composable
fun DeviceProtocolChoice(vm: MainViewModel, d: Device, modifier: Modifier = Modifier) {
    // The pick recomposes the card.
    vm.pick.collectAsStateWithLifecycle().value
    val choices = vm.mirrorChoices(d)
    val chosen = vm.chosen(d) ?: return
    if (choices.size < 2) return
    ProtocolChoices(choices, chosen, { vm.choose(d.id, it.protocol) }, modifier)
}

/**
 * The device's protocols, a single choice kept compact so « Dupliquer l’écran » stays above the dock: « Diffuser avec »
 * and, on the same line, how the picked one mirrors (« Recommandé · en direct », « Avec 15 à 20 s de retard », « Par le
 * panneau de diffusion du téléphone »), then one [SegmentedControl] option per protocol in the ranking's order (best
 * first; the picked one filled with the page's accent, a star on the recommended one).
 */
@Composable
private fun ProtocolChoices(
    choices: List<MirrorChoice>,
    chosen: MirrorChoice,
    onChoose: (MirrorChoice) -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = AllcastTheme.accent
    val title = S(R.string.castflow_protocol_title)
    val recommended = S(R.string.castflow_protocol_recommended)
    val how = S(
        when {
            chosen.throughSystem -> R.string.castflow_protocol_system
            chosen.live -> R.string.castflow_protocol_live
            else -> R.string.castflow_protocol_delayed
        },
    )
    val line = if (chosen.recommended) recommended + S(R.string.castflow_protocol_separator) + how else how.replaceFirstChar { it.titlecase() }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = Txt.chipLabel, color = cs.onSurfaceVariant)
            Text(line, Modifier.weight(1f), style = Txt.supporting, color = cs.onSurfaceVariant, textAlign = TextAlign.End)
        }
        SegmentedControl(
            options = choices.map { Segment(it.protocol, it.protocol.label, icon = if (it.recommended) Sym.Star else null) },
            selected = chosen.protocol,
            onSelect = { p -> choices.firstOrNull { it.protocol == p }?.let(onChoose) },
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            selectedColor = accent.accent,
            onSelectedColor = accent.onAccent,
            label = title,
        )
    }
}
