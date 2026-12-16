package com.allcast.ui.device

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.ConnectState
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.cast.ConnectStep
import com.allcast.model.Protocol
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.CloseBar
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.ProtocolShape
import com.allcast.ui.components.PulseRings
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.home.foundStepLabel
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S

/**
 * Connexion en cours (design/spec/02-cast-flow.md §3): the device's shape spinning inside pulse rings, then the steps
 * the protocol reports ([MainViewModel.connect]). « Annuler » (and the system back) stops the connection.
 */
@Composable
fun ConnectingScreen(vm: MainViewModel, id: String) {
    val device = vm.device(id)
    val live = vm.connect.collectAsStateWithLifecycle().value
    // The progress stays on screen while the page leaves (the view model clears it once connected).
    val last = remember { arrayOfNulls<ConnectState>(1) }
    if (live != null && live.deviceId == id) last[0] = live
    val state = last[0]
    val primary = device?.let { it.primary } ?: state?.protocol ?: Protocol.GoogleCast
    val protocol = state?.protocol ?: device?.let { it.mirrorProtocol } ?: primary
    val step = state?.step ?: 1

    BackHandler { vm.cancelConnect() }

    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        CloseBar(onClose = { vm.cancelConnect() })
        CenteredScrollColumn(Modifier.weight(1f)) {
            ConnectingHero(primary)
            Column(
                Modifier.fillMaxWidth().padding(start = 24.dp, top = 16.dp, end = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    S(R.string.castflow_connecting_title, nameInSentence(shortName(device?.name.orEmpty()))),
                    Modifier.semantics { heading() },
                    style = Txt.stateTitle, color = cs.onSurface, textAlign = TextAlign.Center,
                )
                Text(
                    S(R.string.castflow_connecting_subtitle, protocol.label),
                    Modifier.padding(top = 8.dp),
                    style = Txt.stateBody.copy(lineBreak = LineBreak.Heading), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                )
            }
            StepChecklist(
                // Each label with the step it stands for (ConnectStep): a session in clear has no encryption step.
                listOfNotNull(
                    foundStepLabel(device?.kind) to ConnectStep.Found.ordinal,
                    (R.string.castflow_step_encrypted to ConnectStep.Encrypted.ordinal).takeIf { state?.cleartext != true },
                    R.string.castflow_step_image to ConnectStep.Sending.ordinal,
                ).map { (label, i) ->
                    S(label) to when {
                        i < step -> StepState.Done
                        i == step -> StepState.Running
                        else -> StepState.Pending
                    }
                },
                Modifier.padding(start = 16.dp, top = 24.dp, end = 16.dp),
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                .padding(bottom = 20.dp),
        ) {
            OutlinedPillButton(S(R.string.castflow_cancel), { vm.cancelConnect() }, Modifier.fillMaxWidth(), size = PillSize.Medium)
        }
    }
}

/** Content centred in the space it is given, scrolling when it does not fit (small screens, large fonts). */
@Composable
internal fun CenteredScrollColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            content = content,
        )
    }
}

/**
 * 240 × 220 hero: three 2 dp rings pulsing out of a 160 dp shape of the device's protocol (Cookie 9 for Google Cast)
 * that turns once every 12 s, its glyph 72 upright on top. Decorative, not a tap target.
 */
@Composable
private fun ConnectingHero(protocol: Protocol) {
    val accent = AllcastTheme.accent
    Box(Modifier.size(240.dp, 220.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        PulseRings(accent.accent, 160.dp)
        ProtocolShape(
            protocol,
            size = 160.dp,
            glyphSize = 72.dp,
            periodMs = 12_000,
            reverse = false,
            color = accent.accent,
            glyphColor = accent.onAccent,
        )
    }
}

private enum class StepState { Done, Running, Pending }

/**
 * `StepChecklist`: r24 card on `surfaceContainerLow`, padding 8 × 16; rows min-h 44, gap 14, a 24 dp indicator (filled
 * check in the success green, spinner, or an `outline` ring) and the label RF 15/20 (500, 600 with « … », 400).
 */
@Composable
private fun StepChecklist(steps: List<Pair<String, StepState>>, modifier: Modifier = Modifier) {
    val accent = AllcastTheme.accent
    val success = AllcastTheme.protocols.success
    val title = S(R.string.castflow_steps)
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerLow)
            .semantics { paneTitle = title }
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        steps.forEach { (label, state) ->
            val stateLabel = S(
                when (state) {
                    StepState.Done -> R.string.castflow_step_done_state
                    StepState.Running -> R.string.castflow_step_running_state
                    StepState.Pending -> R.string.castflow_step_pending_state
                },
            )
            val text = if (state == StepState.Running) S(R.string.castflow_step_running, label) else label
            val color = animateColorAsState(
                if (state == StepState.Pending) cs.onSurfaceVariant else cs.onSurface,
                tween(250, easing = Motion.Emphasized), label = "step",
            ).value
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clearAndSetSemantics {
                        contentDescription = label
                        stateDescription = stateLabel
                        if (state == StepState.Running) liveRegion = LiveRegionMode.Polite
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Crossfade(state, Modifier.size(24.dp), tween(200), label = "stepIcon") { s ->
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        when (s) {
                            StepState.Done -> Symbol(Sym.CheckCircle, size = 24.dp, filled = true, tint = success, description = null)
                            StepState.Running -> CircularSpinner(24.dp, accent.accent)
                            StepState.Pending -> Symbol(Sym.RadioButtonUnchecked, size = 24.dp, tint = cs.outline, description = null)
                        }
                    }
                }
                Text(
                    text,
                    style = Txt.stepLabel.copy(
                        fontWeight = when (state) {
                            StepState.Done -> FontWeight(500)
                            StepState.Running -> FontWeight(600)
                            StepState.Pending -> FontWeight(400)
                        },
                    ),
                    color = color,
                )
            }
        }
    }
}

/** A device's name without its brand: « TV du salon – Philips » → « TV du salon ». */
internal fun shortName(name: String): String = name.substringBefore(" – ").trim().ifEmpty { name }

/**
 * A device's name inside a sentence, with the article French needs: « la TV du salon », « l’Apple TV Chambre », or the
 * bare name (« Chromecast Bureau »). The forms come from the resources, so other languages keep the name alone.
 */
internal fun nameInSentence(name: String): String {
    val lower = name.lowercase()
    return when {
        lower == "tv" || lower.startsWith("tv ") || lower.startsWith("télé") -> S(R.string.castflow_name_tv, name)
        lower.firstOrNull()?.let { it in "aeiouyàâäéèêëîïôöùûü" } == true -> S(R.string.castflow_name_vowel, name)
        else -> name
    }
}
