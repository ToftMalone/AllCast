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
) {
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
            }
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
