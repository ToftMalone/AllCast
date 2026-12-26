package com.allcast.ui.device

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.capture.QualityPolicy.Rung
import com.allcast.cast.SettingChange
import com.allcast.cast.StepMeasure
import com.allcast.cast.ThermalGovernor
import com.allcast.cast.TvTest
import com.allcast.cast.TvTestAdvice
import com.allcast.cast.TvTestLimit
import com.allcast.cast.TvTestReport
import com.allcast.cast.TvTestResult
import com.allcast.cast.TvTestStop
import com.allcast.cast.TvTestVerdict
import com.allcast.cast.message
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.model.Protocol
import com.allcast.model.SignalWord
import com.allcast.model.WifiBand
import com.allcast.model.WifiLink
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.HeroCard
import com.allcast.ui.components.InfoListCard
import com.allcast.ui.components.InfoRow
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.SectionCard
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import com.allcast.util.fmt

/**
 * « Tester ma TV », from the device's page: what will happen, the test as it runs, then what it found, in plain words
 * first, a few facts, and one advice (cast/TvTest.kt decides it all). Leaving the page ends the test and forgets it; the
 * code the TV may ask for opens over it, and the test goes on after.
 */
@Composable
fun TvTestScreen(vm: MainViewModel, id: String) {
    val device = vm.device(id)
    val now = vm.tvTest.collectAsStateWithLifecycle().value?.takeIf { it.deviceId == id }
    val nav = vm.nav.collectAsStateWithLifecycle().value
    // The page leaves as it is: the core has forgotten the test by then.
    val last = remember { arrayOfNulls<TvTest>(1) }
    if (nav.page is Page.TvTest) last[0] = now
    val test = last[0]
    vm.pick.collectAsStateWithLifecycle().value
    val protocol = test?.protocol ?: device?.let { vm.chosen(it)?.protocol ?: it.mirrorProtocol } ?: Protocol.GoogleCast
    val live = device?.let { d -> vm.mirrorChoices(d).firstOrNull { it.protocol == protocol }?.live } != false
    val name = device?.name.orEmpty()
    val toaster = LocalToaster.current
    val haptics = AllcastTheme.haptics
    val cannot = S(R.string.tv_test_cannot)
    val start = {
        haptics.confirm()
        if (!vm.startTvTest(id)) toaster.show(cannot)
    }

    ProvideAccent(protocol) {
        val accent = AllcastTheme.accent
        Column(Modifier.fillMaxSize()) {
            StatusBarSpace()
            DeviceTopBar(title = S(R.string.tv_test_title), subtitle = "$name · ${protocol.label}", onBack = { vm.back() }, trailingIcon = null)
            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 24.dp)
                    .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (val phase = test?.phase) {
                    null -> {
                        Message(Sym.Speed, S(R.string.tv_test_intro_title, nameInSentence(shortName(name))), S(R.string.tv_test_intro_body))
                        SectionCard {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Point(Sym.Tv, S(R.string.tv_test_intro_stops))
                                Point(Sym.VisibilityOff, S(R.string.tv_test_intro_private))
                                Point(Sym.Close, S(R.string.tv_test_intro_leave))
                            }
                        }
                        PillButton(S(R.string.tv_test_start), start, Modifier.fillMaxWidth(), icon = Sym.PlayArrow, bg = accent.accent, fg = accent.onAccent, maxLines = 2)
                    }
                    TvTest.Phase.Connecting, is TvTest.Phase.Running -> {
                        Running(phase as? TvTest.Phase.Running, name, live)
                        OutlinedPillButton(S(R.string.castflow_cancel), { haptics.tick(); vm.cancelTvTest() }, Modifier.fillMaxWidth(), icon = Sym.Close)
                    }
                    is TvTest.Phase.Stopped -> {
                        Message(Sym.Info, S(R.string.tv_test_stopped_title), S(stopText(phase.why)))
                        Again(start)
                    }
                    is TvTest.Phase.Failed -> {
                        Message(Sym.Error, S(R.string.tv_test_failed_title), S(phase.error.message))
                        Again(start)
                    }
                    is TvTest.Phase.Done -> {
                        val r = phase.result
                        Message(icon(r), S(title(r), *rungArgs(r)), S(body(r), *rungArgs(r)))
                        Advice(vm, r.advice)
                        Facts(r.report)
                        Again(start)
                    }
                }
            }
        }
    }
}

/** The page's own words, in the hero: what will happen, how it went. TalkBack says it when it changes. */
@Composable
private fun Message(icon: String, title: String, body: String) {
    val on = AllcastTheme.accent.onContainer
    HeroCard {
        Symbol(icon, size = 32.dp, filled = true, tint = on, description = null)
        Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(title, Modifier.padding(top = 10.dp).semantics { heading() }, style = Txt.stateTitle, color = on)
            Text(body, Modifier.padding(top = 8.dp, bottom = 4.dp), style = Txt.stateBody, color = on)
        }
    }
}

@Composable
private fun Point(icon: String, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Symbol(icon, size = 22.dp, tint = AllcastTheme.accent.accent, description = null)
        Text(text, Modifier.weight(1f), style = Txt.body, color = cs.onSurface)
    }
}

@Composable
private fun Running(phase: TvTest.Phase.Running?, name: String, live: Boolean) {
    val accent = AllcastTheme.accent
    val on = accent.onContainer
    HeroCard {
        CircularSpinner(32.dp, on)
        Text(
            if (phase == null) S(R.string.castflow_connecting_title, nameInSentence(shortName(name))) else S(R.string.tv_test_running_title),
            Modifier.padding(top = 10.dp).semantics { heading(); liveRegion = LiveRegionMode.Polite }, style = Txt.stateTitle, color = on,
        )
        Text(
            phase?.rung?.let { S(R.string.tv_test_running_step, lines(it.lines), it.fps) } ?: S(R.string.tv_test_running_wait),
            Modifier.padding(top = 8.dp), style = Txt.stateBody, color = on,
        )
        val progress = phase?.progress ?: 0f
        Box(
            Modifier.padding(top = 16.dp, bottom = 8.dp).fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))
                .background(on.copy(alpha = 0.2f)).semantics { progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f) },
        ) {
            Box(Modifier.fillMaxWidth(progress.coerceIn(0f, 1f)).height(8.dp).clip(RoundedCornerShape(4.dp)).background(accent.accent))
        }
    }
    Text(S(if (live) R.string.tv_test_running_watch else R.string.tv_test_running_late), Modifier.padding(horizontal = 4.dp), style = Txt.supporting, color = cs.onSurfaceVariant)
}

@Composable
private fun Again(start: () -> Unit) =
    OutlinedPillButton(S(R.string.tv_test_again), start, Modifier.fillMaxWidth(), icon = Sym.Refresh, maxLines = 2)

@Composable
private fun Advice(vm: MainViewModel, advice: TvTestAdvice) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    SectionCard {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Symbol(Sym.Lightbulb, size = 22.dp, tint = accent.accent, description = null)
            Column(Modifier.weight(1f)) {
                Text(S(R.string.tv_test_advice), Modifier.semantics { heading() }, style = Txt.sectionHeader, color = accent.accent)
                val upTo = (advice.change as? SettingChange.UpTo)?.resolution
                Text(S(adviceText(advice.kind), upTo?.let { lines(it.lines) }.orEmpty()), Modifier.padding(top = 4.dp), style = Txt.body, color = cs.onSurface)
            }
        }
        val change = advice.change ?: return@SectionCard
        val settings = AllcastTheme.settings
        val done = when (change) {
            is SettingChange.To -> settings.quality == change.quality
            is SettingChange.UpTo -> settings.maxResolution == change.resolution
        }
        val label = when (change) {
            is SettingChange.To -> S(R.string.tv_test_set_quality, S(if (change.quality == Quality.Smooth) R.string.settings_quality_smooth else R.string.settings_quality_auto))
            is SettingChange.UpTo -> S(R.string.tv_test_set_resolution, lines(change.resolution.lines))
        }
        if (done) Row(
            Modifier.padding(top = 12.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Symbol(Sym.CheckCircle, size = 20.dp, filled = true, tint = AllcastTheme.protocols.success, description = null)
            Text(S(R.string.tv_test_set_done), style = Txt.body, color = cs.onSurface)
        } else PillButton(
            label, { haptics.confirm(); vm.applyTestAdvice(change) }, Modifier.fillMaxWidth().padding(top = 12.dp),
            bg = accent.accent, fg = accent.onAccent, maxLines = 2,
        )
    }
}

/** What was measured, and only that: what the TV or the phone does not tell has no row, or says so. */
@Composable
private fun Facts(r: TvTestReport) {
    val m: StepMeasure? = r.shown
    InfoListCard(S(R.string.tv_test_facts), footnote = S(R.string.tv_test_facts_note)) {
        r.agreed?.let { InfoRow(S(R.string.tv_test_fact_accepted), S(R.string.tv_test_rung, lines(it.lines), it.fps)) }
        r.connectMs?.let { InfoRow(S(R.string.tv_test_fact_connect), S(R.string.tv_test_seconds, fmt(it / 1000.0, 1))) }
        m?.bitrate?.let { InfoRow(S(R.string.tv_test_fact_bitrate), S(R.string.tv_test_mbps, fmt(it / 1_000_000.0, 1))) }
        m?.fps?.let { InfoRow(S(R.string.tv_test_fact_fps), S(R.string.tv_test_fps_of, it, m.rung.fps)) }
        if (!r.lost && m != null) {
            InfoRow(S(R.string.tv_test_fact_loss), m.lossPercent?.let { S(R.string.tv_test_percent, it) } ?: S(R.string.tv_test_unknown))
            InfoRow(S(R.string.tv_test_fact_rtt), m.rttMs?.let { S(R.string.tv_test_ms, it) } ?: S(R.string.tv_test_unknown))
        }
        m?.playoutDelayMs?.let { InfoRow(S(R.string.tv_test_fact_delay), S(R.string.tv_test_ms, it)) }
        m?.keyFrames?.let { InfoRow(S(R.string.tv_test_fact_keyframes), "$it") }
        r.wifi?.let { InfoRow(S(R.string.session_wifi_title), wifiText(it)) }
        InfoRow(S(R.string.tv_test_fact_heat), S(heatText(r.thermal)))
    }
}

@Composable
private fun wifiText(w: WifiLink): String {
    val band = when (w.band) {
        WifiBand.B24 -> S(R.string.session_wifi_band_24)
        WifiBand.B5 -> S(R.string.session_wifi_band_5)
        WifiBand.B6 -> S(R.string.session_wifi_band_6)
        null -> null
    }
    val word = S(
        when (w.word) {
            SignalWord.Excellent -> R.string.session_wifi_excellent
            SignalWord.Good -> R.string.session_wifi_good
            SignalWord.Fair -> R.string.session_wifi_fair
            SignalWord.Weak -> R.string.session_wifi_weak
        },
    )
    return listOfNotNull(band, S(R.string.tv_test_signal, word)).joinToString(" · ")
}

@StringRes
private fun heatText(status: Int): Int = when {
    status >= ThermalGovernor.SEVERE -> R.string.tv_test_heat_hot
    status >= ThermalGovernor.MODERATE -> R.string.tv_test_heat_warm
    else -> R.string.tv_test_heat_normal
}

/** « 1080p », « 4K ». */
private fun lines(n: Int): String = if (n >= MaxResolution.P2160.lines) "4K" else "${n}p"

/** The rung the words name: the best that went, else what the TV accepted. */
private fun rungArgs(r: TvTestResult): Array<Any> {
    val rung = r.best ?: r.report.steps.lastOrNull()?.rung ?: r.report.agreed?.let { Rung(it.lines, it.fps) } ?: return emptyArray()
    return arrayOf(lines(rung.lines), rung.fps)
}

private fun icon(r: TvTestResult): String = when (r.verdict) {
    TvTestVerdict.VeryGood, TvTestVerdict.Good -> Sym.CheckCircle
    TvTestVerdict.Delayed -> Sym.Timer
    TvTestVerdict.Lost, TvTestVerdict.Bad -> Sym.Error
    TvTestVerdict.Fair, TvTestVerdict.Unsure -> Sym.Info
}

@StringRes
private fun title(r: TvTestResult): Int = when (r.verdict) {
    TvTestVerdict.VeryGood -> R.string.tv_test_title_very_good
    TvTestVerdict.Good -> R.string.tv_test_title_good
    TvTestVerdict.Fair -> when (r.limit) {
        TvTestLimit.Wifi -> R.string.tv_test_title_wifi
        TvTestLimit.Phone -> R.string.tv_test_title_phone
        else -> R.string.tv_test_title_fair
    }
    TvTestVerdict.Bad -> when (r.limit) {
        TvTestLimit.Wifi -> R.string.tv_test_title_bad_wifi
        TvTestLimit.Phone -> R.string.tv_test_title_bad_phone
        else -> R.string.tv_test_title_bad
    }
    TvTestVerdict.Delayed -> R.string.tv_test_title_delayed
    TvTestVerdict.Lost -> R.string.tv_test_title_lost
    TvTestVerdict.Unsure -> if (r.report.stoppedByHeat) R.string.tv_test_title_hot else R.string.tv_test_title_unsure
}

@StringRes
private fun body(r: TvTestResult): Int = when (r.verdict) {
    TvTestVerdict.VeryGood -> R.string.tv_test_body_all
    TvTestVerdict.Bad -> R.string.tv_test_body_bad
    TvTestVerdict.Delayed -> R.string.tv_test_body_delayed
    TvTestVerdict.Lost -> R.string.tv_test_body_lost
    TvTestVerdict.Unsure -> if (r.report.stoppedByHeat) R.string.tv_test_body_heat else R.string.tv_test_body_unsure
    TvTestVerdict.Good, TvTestVerdict.Fair -> when (r.limit) {
        // No step failed (a hitch, or a second try that took the last turn): nothing to say of what was not tried.
        TvTestLimit.Wifi -> if (r.report.steps.last().outcome.held) R.string.tv_test_body_hitch else R.string.tv_test_body_wifi
        TvTestLimit.Phone -> R.string.tv_test_body_phone
        TvTestLimit.Both -> R.string.tv_test_body_both
        TvTestLimit.Heat -> R.string.tv_test_body_heat
        null -> if (r.report.steps.last().outcome.held) R.string.tv_test_body_all else R.string.tv_test_body_partly
    }
}

@StringRes
private fun adviceText(k: TvTestAdvice.Kind): Int = when (k) {
    TvTestAdvice.Kind.Nothing -> R.string.tv_test_advice_nothing
    TvTestAdvice.Kind.SharperAuto -> R.string.tv_test_advice_sharper
    TvTestAdvice.Kind.TryMoreLines -> R.string.tv_test_advice_more_lines
    TvTestAdvice.Kind.Auto -> R.string.tv_test_advice_auto
    TvTestAdvice.Kind.Closer -> R.string.tv_test_advice_closer
    TvTestAdvice.Kind.Band5 -> R.string.tv_test_advice_band5
    TvTestAdvice.Kind.FewerLines -> R.string.tv_test_advice_fewer_lines
    TvTestAdvice.Kind.Smooth -> R.string.tv_test_advice_smooth
    TvTestAdvice.Kind.Network -> R.string.tv_test_advice_network
    TvTestAdvice.Kind.RestPhone -> R.string.tv_test_advice_rest
    TvTestAdvice.Kind.AutoCopes -> R.string.tv_test_advice_copes
    TvTestAdvice.Kind.CoolDown -> R.string.tv_test_advice_cool
    TvTestAdvice.Kind.DelayIsNormal -> R.string.tv_test_advice_delay
    TvTestAdvice.Kind.CheckTv -> R.string.tv_test_advice_check_tv
    TvTestAdvice.Kind.TryAgain -> R.string.tv_test_advice_try_again
}

@StringRes
private fun stopText(why: TvTestStop): Int = when (why) {
    TvTestStop.User -> R.string.tv_test_stop_user
    TvTestStop.Background -> R.string.tv_test_stop_background
    TvTestStop.Call -> R.string.tv_test_stop_call
    TvTestStop.Locked -> R.string.tv_test_stop_locked
    TvTestStop.Hot -> R.string.tv_test_stop_hot
    TvTestStop.ByTv -> R.string.tv_test_stop_tv
    TvTestStop.Capture -> R.string.tv_test_stop_capture
}
