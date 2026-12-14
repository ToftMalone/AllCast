package com.allcast.ui.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.SignalWord
import com.allcast.model.WifiBand
import com.allcast.model.WifiLink
import com.allcast.model.WifiStandard
import com.allcast.ui.components.TintedBanner
import com.allcast.model.HelpTopic
import com.allcast.ui.help.HelpLink
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import com.allcast.model.ProtocolOrigin
import com.allcast.model.ScreenSession
import com.allcast.model.SessionTv
import com.allcast.ui.device.nameInSentence
import com.allcast.ui.device.shortName
import com.allcast.ui.components.InfoListCard
import com.allcast.ui.components.InfoRow
import com.allcast.ui.components.MetricTile
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import com.allcast.util.fmt

/**
 * « Infos techniques »: a r24 row (title in the accent, the summary while closed, a chevron) that opens in place onto
 * the four live figures and the « Connexion » card.
 */
@Composable
fun SessionTechInfo(
    session: ScreenSession,
    device: Device,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    deviceOf: (String) -> Device? = { null },
    /** The phone's Wi-Fi link (MainViewModel.wifiLink), null while unknown or not on a Wi-Fi. */
    wifiLink: WifiLink? = null,
    /** Reading the Wi-Fi link starts while the figures are open, and stops when they close or leave. */
    onWatchWifi: (Boolean) -> Unit = {},
    /** Opens Help (the weak Wi-Fi tip's « Improve the picture »). */
    onHelp: ((HelpTopic) -> Unit)? = null,
) {
    DisposableEffect(expanded) {
        onWatchWifi(expanded)
        onDispose { onWatchWifi(false) }
    }
    val haptics = AllcastTheme.haptics
    val stats = session.stats
    val stateLabel = S(if (expanded) R.string.session_info_expanded else R.string.session_info_collapsed)
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, tween(300, easing = Motion.Emphasized), label = "chevron")
    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(cs.surfaceContainerLow)
                .semantics { stateDescription = stateLabel }
                .clickable(role = Role.Button) { haptics.tick(); onToggle() }
                .padding(start = 16.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(S(R.string.session_info_title), style = Txt.sectionHeader, color = AllcastTheme.accent.accent, maxLines = 1)
            Spacer(Modifier.weight(1f))
            AnimatedVisibility(
                !expanded,
                enter = fadeIn(tween(200, 100)) + expandHorizontally(tween(300, easing = Motion.Emphasized), Alignment.Start),
                exit = fadeOut(tween(120)) + shrinkHorizontally(tween(300, easing = Motion.Emphasized), Alignment.Start),
            ) {
                Text(
                    if (stats?.resolutionLines != null && stats.fps != null) S(R.string.session_info_summary, session.protocol.label, stats.resolutionLines, stats.fps)
                    else session.protocol.label,
                    style = Txt.caption, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Symbol(Sym.KeyboardArrowDown, Modifier.rotate(chevron), size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        }
        AnimatedVisibility(
            expanded,
            enter = fadeIn(tween(250, 60)) + expandVertically(tween(350, easing = Motion.Emphasized), Alignment.Top),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(300, easing = Motion.Emphasized), Alignment.Top),
        ) {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricGrid(session)
                if (session.tvs.size >= 2) {
                    // One picture for both: at the weaker TV's limits when one is weaker.
                    val limiter = session.limitedBy?.let { id -> session.tv(id)?.let { deviceOf(id)?.name ?: it.protocol.label } }
                    Text(
                        if (limiter != null) S(R.string.session_quality_two, nameInSentence(shortName(limiter))) else S(R.string.session_quality_two_same),
                        Modifier.padding(horizontal = 4.dp),
                        style = Txt.footnote,
                        color = cs.onSurfaceVariant,
                    )
                    session.tvs.forEach { tv ->
                        val d = (if (tv.deviceId == session.deviceId) device else deviceOf(tv.deviceId))
                            ?: Device(tv.deviceId, "", com.allcast.model.DeviceKind.Unknown, emptyList())
                        ConnectionCard(tv, d, S(R.string.session_connection_of, shortName(d.name.ifEmpty { tv.protocol.label })), latency = true)
                    }
                } else {
                    ConnectionCard(session.tvs.first(), device, S(R.string.session_connection))
                }
                if (wifiLink != null) WifiLinkCard(wifiLink, onHelp)
            }
        }
    }
}

/**
 * « Wi-Fi du téléphone »: the phone's own link to the box (band, signal in dBm with All Radio Tools' word, link speed,
 * standard), and, when it is weak, what to do. The tip shows at −67 dBm and goes only once back at −64 (no blinking).
 */
@Composable
private fun WifiLinkCard(link: WifiLink, onHelp: ((HelpTopic) -> Unit)?) {
    // Hysteresis: the last decision, held between readings (each new reading recomposes).
    val held = remember { booleanArrayOf(link.weak) }
    held[0] = when {
        link.weak -> true
        link.rssiDbm >= WifiLink.STRONG_AGAIN_RSSI -> false
        else -> held[0]
    }
    val weak = held[0]
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        InfoListCard(S(R.string.session_wifi_title), footnote = S(R.string.session_wifi_footnote)) {
            link.band?.let { b ->
                InfoRow(
                    S(R.string.session_wifi_band),
                    S(
                        when (b) {
                            WifiBand.B24 -> R.string.session_wifi_band_24
                            WifiBand.B5 -> R.string.session_wifi_band_5
                            WifiBand.B6 -> R.string.session_wifi_band_6
                        },
                    ),
                )
            }
            val word = S(
                when (link.word) {
                    SignalWord.Excellent -> R.string.session_wifi_excellent
                    SignalWord.Good -> R.string.session_wifi_good
                    SignalWord.Fair -> R.string.session_wifi_fair
                    SignalWord.Weak -> R.string.session_wifi_weak
                },
            )
            InfoRow(S(R.string.session_wifi_signal), S(R.string.session_wifi_signal_value, fmt(link.rssiDbm), word))
            link.txMbps?.let { InfoRow(S(R.string.session_wifi_speed), S(R.string.session_wifi_speed_value, fmt(it))) }
            link.standardName?.let { st ->
                val (name, ieee) = when (st) {
                    WifiStandard.Legacy -> R.string.wifi_std_legacy to R.string.wifi_std_legacy_ieee
                    WifiStandard.N -> R.string.wifi_std_n to R.string.wifi_std_n_ieee
                    WifiStandard.AC -> R.string.wifi_std_ac to R.string.wifi_std_ac_ieee
                    WifiStandard.AX -> R.string.wifi_std_ax to R.string.wifi_std_ax_ieee
                    WifiStandard.AX6E -> R.string.wifi_std_ax6e to R.string.wifi_std_ax_ieee
                    WifiStandard.BE -> R.string.wifi_std_be to R.string.wifi_std_be_ieee
                    WifiStandard.AD -> R.string.wifi_std_ad to R.string.wifi_std_ad_ieee
                }
                InfoRow(S(R.string.session_wifi_standard), S(R.string.session_wifi_standard_value, S(name), S(ieee)))
            }
        }
        AnimatedVisibility(weak, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            // A band known only once the link is: on 2.4 GHz, the box's 5 GHz network is the other way out.
            TintedBanner(
                Sym.SignalWifiBad,
                S(R.string.session_wifi_tip_title),
                S(if (link.band == WifiBand.B24) R.string.session_wifi_tip_24 else R.string.session_wifi_tip_closer),
                AllcastTheme.protocols.warning,
                action = onHelp?.let { open ->
                    {
                        HelpLink(
                            S(R.string.help_link_slow), HelpTopic.Slow, open,
                            Modifier.offset(x = (-12).dp), color = AllcastTheme.protocols.warning,
                        )
                    }
                },
            )
        }
    }
}

@Composable
private fun MetricGrid(session: ScreenSession) {
    // Until the protocol has measured them, the figures read « — ».
    val s = session.stats
    val none = S(R.string.session_metric_unknown)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile(S(R.string.session_metric_resolution), s?.resolutionLines?.toString() ?: none, Modifier.weight(1f), S(R.string.session_unit_resolution), Sym.AspectRatio, known = s?.resolutionLines != null)
            MetricTile(S(R.string.session_metric_fps), s?.fps?.let { fmt(it) } ?: none, Modifier.weight(1f), S(R.string.session_unit_fps), Sym.Movie, known = s?.fps != null)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile(S(R.string.session_metric_bitrate), s?.bitrateMbps?.let { fmt(it, 1) } ?: none, Modifier.weight(1f), S(R.string.session_unit_bitrate), Sym.Speed, known = s?.bitrateMbps != null)
            MetricTile(S(R.string.session_metric_latency), s?.latencyMs?.let { fmt(it) } ?: none, Modifier.weight(1f), S(R.string.session_unit_latency), Sym.Timer, known = s?.latencyMs != null)
        }
    }
}

/**
 * « Connexion »: the protocol in use, the device's other protocols and its address, then why that protocol: recommended
 * by Allcast, picked by the user on the selected card, or used because the one tried first failed.
 */
@Composable
private fun ConnectionCard(tv: SessionTv, device: Device, title: String, latency: Boolean = false) {
    val others = device.protocols.filter { it != tv.protocol }
    val address = device.endpoint(tv.protocol)?.host?.takeIf { it.isNotEmpty() } ?: device.address
    val note = when (val o = tv.origin) {
        ProtocolOrigin.Recommended -> S(R.string.session_protocol_note)
        ProtocolOrigin.Picked -> S(R.string.session_protocol_note_picked)
        is ProtocolOrigin.Fallback -> S(R.string.session_protocol_note_fallback, o.failed.label)
    }
    InfoListCard(title, footnote = note) {
        InfoRow(S(R.string.session_protocol), tv.protocol.label)
        if (others.isNotEmpty()) InfoRow(S(R.string.session_also_compatible), others.joinToString(", ") { it.label })
        if (address != null) InfoRow(S(R.string.session_tv_address), address)
        if (latency) tv.latencyMs?.let { InfoRow(S(R.string.session_metric_latency), "${fmt(it)} ${S(R.string.session_unit_latency)}") }
    }
}
