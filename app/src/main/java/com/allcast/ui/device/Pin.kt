package com.allcast.ui.device

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.ui.LocalToaster
import com.allcast.model.Protocol
import com.allcast.ui.components.CloseBar
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.glyph
import com.allcast.ui.components.symbolLabel
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S
import kotlinx.coroutines.delay

private const val PIN_LENGTH = 4

/**
 * Example code drawn on the TV of the illustration (the mockup's). It only shows where to look: the real code appears
 * on the TV itself.
 */
private const val ILLUSTRATION_CODE = "4827"

/** The TV of the illustration: theme-independent colours (screen, bezel and stand, AirPlay glyph). */
private val TvScreen = Color(0xFF120E1C)
private val TvBezel = Color(0xFF2A2338)
private val TvGlyph = Color(0xFFCBBEFF)

/**
 * Code AirPlay (design/spec/02-cast-flow.md §4): the code shown on the TV, typed on the keypad. The fourth digit sends
 * it to the protocol ([MainViewModel.submitPin]), which goes on to the connection.
 */
@Composable
fun PinScreen(vm: MainViewModel, id: String) {
    val device = vm.device(id)
    // The protocol that asks for the code (AirPlay after a Google Cast refusal, on a TV that does both).
    val connecting = vm.connect.collectAsStateWithLifecycle().value?.takeIf { it.deviceId == id }
    // The test has no « Connexion en cours »: the request itself says its protocol.
    val asking = vm.pin.collectAsStateWithLifecycle().value?.takeIf { it.deviceId == id }
    val protocol = connecting?.protocol ?: asking?.protocol ?: device?.let { it.mirrorProtocol ?: it.primary } ?: Protocol.AirPlay
    val haptics = AllcastTheme.haptics
    var code by rememberSaveable(id) { mutableStateOf("") }
    val toaster = LocalToaster.current
    val notAwaited = S(R.string.pin_not_awaited)

    LaunchedEffect(code) {
        if (code.length == PIN_LENGTH) {
            // Lets the fourth digit show before the connection screen.
            delay(250)
            if (vm.submitPin(code)) haptics.confirm()
            else {
                // No protocol waits for a code any more (the connection was cancelled or timed out meanwhile).
                toaster.show(notAwaited)
                code = ""
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        CloseBar(onClose = { vm.back() })
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TvCodeIllustration(protocol, ILLUSTRATION_CODE, Modifier.padding(top = 4.dp))
            Column(
                Modifier.fillMaxWidth().padding(start = 24.dp, top = 20.dp, end = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(S(R.string.castflow_pin_title), Modifier.semantics { heading() }, style = Txt.stateTitle, color = cs.onSurface, textAlign = TextAlign.Center)
                Text(
                    S(R.string.castflow_pin_body, nameInSentence(device?.name.orEmpty())),
                    Modifier.padding(top = 8.dp),
                    style = Txt.stateBody.copy(lineBreak = LineBreak.Heading), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                )
            }
            // Past the first attempt the code typed was wrong: said here, under the code, rather than in the snackbar
            // that would cover the keypad. TalkBack reads it when it appears.
            val wrong = (vm.pin.collectAsStateWithLifecycle().value?.takeIf { it.deviceId == id }?.attempt ?: 1) > 1
            PinBoxes(code, Modifier.padding(top = 24.dp, bottom = if (wrong) 8.dp else 16.dp))
            if (wrong) {
                Text(
                    S(R.string.cast_pin_wrong),
                    Modifier
                        .padding(start = 24.dp, end = 24.dp, bottom = 16.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    style = Txt.supporting.copy(lineBreak = LineBreak.Heading), color = cs.error, textAlign = TextAlign.Center,
                )
            }
        }
        NumericKeypad(
            onDigit = { d -> if (code.length < PIN_LENGTH) { haptics.tick(); code += d } },
            onBackspace = { if (code.isNotEmpty()) { haptics.tick(); code = code.dropLast(1) } },
            onClear = { if (code.isNotEmpty()) { haptics.longPress(); code = "" } },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)).height(16.dp))
    }
}

/**
 * `TvCodeIllustration`: a 200 dp 16:9 TV (r14, `#120E1C`, 4 dp `#2A2338` bezel) showing the protocol glyph, its caption
 * RF 11/14 and [code] GSF 26/30 tracked 6, on a 44 × 6 stand. Decorative.
 */
@Composable
private fun TvCodeIllustration(protocol: Protocol, code: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(14.dp)
    Column(modifier.clearAndSetSemantics {}, horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier
                .width(200.dp)
                .aspectRatio(16f / 9f)
                .clip(shape)
                .background(TvScreen)
                .border(4.dp, TvBezel, shape),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
        ) {
            Symbol(protocol.glyph, size = 20.dp, filled = true, tint = TvGlyph, description = null)
            Text(S(R.string.castflow_pin_tv_caption, protocol.label), style = Txt.micro, color = Color.White.copy(alpha = 0.7f))
            Text(code, style = Txt.tvCode, color = Color.White, maxLines = 1)
        }
        Box(Modifier.size(44.dp, 6.dp).clip(RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp)).background(TvBezel))
    }
}

/**
 * `PinBoxes`: four 56 × 64 r16 boxes on `surfaceContainerHigh`, gap 12, digits GSF 32/40. The next box to fill has a
 * 2 dp inset ring and a 2 × 28 caret in the accent.
 */
@Composable
private fun PinBoxes(code: String, modifier: Modifier = Modifier) {
    val accent = AllcastTheme.accent.accent
    val label = S(R.string.castflow_pin_group)
    val typed = P(R.plurals.castflow_pin_typed, code.length, code.length)
    Row(
        modifier.clearAndSetSemantics { contentDescription = label; stateDescription = typed },
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        repeat(PIN_LENGTH) { i ->
            val focused = i == code.length
            val shape = RoundedCornerShape(16.dp)
            val ring by animateColorAsState(if (focused) accent else accent.copy(alpha = 0f), tween(200, easing = Motion.Emphasized), label = "pinRing")
            Box(
                Modifier.size(56.dp, 64.dp).clip(shape).background(cs.surfaceContainerHigh).border(2.dp, ring, shape),
                contentAlignment = Alignment.Center,
            ) {
                AnimatedContent(
                    code.getOrNull(i),
                    transitionSpec = { (fadeIn(tween(150)) + scaleIn(tween(200, easing = Motion.Emphasized), 0.6f)).togetherWith(fadeOut(tween(90))) },
                    contentAlignment = Alignment.Center,
                    label = "pinDigit",
                ) { digit ->
                    if (digit != null) Text(digit.toString(), style = Txt.pinDigit, color = cs.onSurface)
                    else Box(Modifier.size(2.dp, 28.dp))
                }
                if (focused) Box(Modifier.size(2.dp, 28.dp).background(accent))
            }
        }
    }
}

/**
 * `NumericKeypad`: 3 columns, gap 8. Keys h56 r28 on `surfaceContainerLow`, GSF 26/32; the bottom-left cell is empty,
 * the bottom-right one erases (a long press clears the code).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NumericKeypad(onDigit: (Char) -> Unit, onBackspace: () -> Unit, onClear: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(28.dp)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("123", "456", "789", " 0<").forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { key ->
                    val cell = Modifier.weight(1f).height(56.dp)
                    when (key) {
                        ' ' -> Spacer(cell)
                        '<' -> Box(
                            cell.clip(shape).combinedClickable(role = Role.Button, onLongClick = onClear, onClick = onBackspace),
                            contentAlignment = Alignment.Center,
                        ) { Symbol(Sym.Backspace, size = 24.dp, tint = cs.onSurfaceVariant, description = symbolLabel(Sym.Backspace)) }
                        else -> Box(
                            cell.clip(shape).background(cs.surfaceContainerLow).clickable(role = Role.Button) { onDigit(key) },
                            contentAlignment = Alignment.Center,
                        ) { Text(key.toString(), style = Txt.keypadDigit, color = cs.onSurface) }
                    }
                }
            }
        }
    }
}
