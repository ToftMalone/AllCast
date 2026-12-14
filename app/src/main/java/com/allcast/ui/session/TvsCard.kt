package com.allcast.ui.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import com.allcast.model.HelpTopic
import com.allcast.ui.help.HelpLink
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.ScreenSession
import com.allcast.model.SessionTv
import com.allcast.model.TvLinkState
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.Dot
import com.allcast.ui.components.Hairline
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.SectionCard
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.device.nameInSentence
import com.allcast.ui.device.shortName
import com.allcast.ui.home.deviceGlyph
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.ui.theme.cssLineBox
import com.allcast.util.S

/**
 * « Sur les TV »: the session's two TVs, one row each (its protocol's tile, its name, its own state: live or 15 to 20 s
 * behind, connecting, reconnecting, lost), with « Se reconnecter » when it is lost for good and × to take it out of the
 * cast; then why both show the same picture and how Pause and Stop apply, and a link to Help's topic. Shown only with
 * two TVs.
 */
@Composable
fun TvsCard(
    session: ScreenSession,
    device: (String) -> Device?,
    soundToTv: Boolean,
    onReconnect: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
    onHelp: ((HelpTopic) -> Unit)? = null,
) {
    SectionCard(modifier, padding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            S(R.string.session_tvs_title),
            Modifier.padding(top = 12.dp, bottom = 4.dp).semantics { heading() },
            style = Txt.rowTitle.cssLineBox(),
            color = cs.onSurface,
        )
        session.tvs.forEachIndexed { i, tv ->
            if (i > 0) Hairline()
            TvRow(tv, device(tv.deviceId), soundToTv, onReconnect, onRemove)
        }
        Text(
            S(R.string.session_tvs_footnote),
            Modifier.padding(top = 4.dp, bottom = if (onHelp != null) 0.dp else 14.dp),
            style = Txt.footnote,
            color = cs.onSurfaceVariant,
        )
        if (onHelp != null) {
            // The button's own 12 dp padding sits left of the footnote's text.
            HelpLink(
                S(R.string.help_link_two_tvs), HelpTopic.TwoTvs, onHelp,
                Modifier.offset(x = (-12).dp).padding(bottom = 6.dp),
            )
        }
    }
}

@Composable
private fun TvRow(tv: SessionTv, known: Device?, soundToTv: Boolean, onReconnect: (String) -> Unit, onRemove: (String) -> Unit) {
    val haptics = AllcastTheme.haptics
    val accent = AllcastTheme.accent
    val device = known ?: Device(tv.deviceId, "", DeviceKind.Unknown, emptyList())
    val name = device.name.ifEmpty { tv.protocol.label }
    val label = tv.protocol.label
    val lostForGood = tv.link == TvLinkState.Lost && tv.retry == 0
    val status = when (tv.link) {
        TvLinkState.Connecting -> S(R.string.session_tv_connecting, label)
        TvLinkState.Lost -> S(if (tv.retry > 0) R.string.session_tv_retrying else R.string.session_tv_lost)
        TvLinkState.Live -> S(if (tv.delayed) R.string.session_tv_delayed else R.string.session_tv_live, label)
    } + if (tv.link == TvLinkState.Live && soundToTv && tv.soundCarried == false) S(R.string.home_separator) + S(R.string.session_tv_sound_phone) else ""
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.weight(1f).semantics(mergeDescendants = true) {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ProtocolIconTile(tv.protocol, deviceGlyph(device, tv.protocol), size = 40.dp, radius = 14.dp, glyphSize = 22.dp)
            Column(Modifier.weight(1f)) {
                Text(name, style = Txt.rowTitle.cssLineBox(), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(
                    // TalkBack says a TV's new state (connected, lost, back).
                    Modifier.padding(top = 2.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    when {
                        tv.link == TvLinkState.Connecting -> CircularSpinner(16.dp, accent.accent)
                        // 15 to 20 s behind: the banner's warning colour, not the live red.
                        tv.link == TvLinkState.Live && tv.delayed -> Dot(AllcastTheme.protocols.warning)
                        tv.link == TvLinkState.Live -> Dot(AllcastTheme.protocols.live)
                        tv.retry > 0 -> Dot(AllcastTheme.protocols.warning)
                        else -> Dot(cs.error)
                    }
                    Text(status, style = Txt.caption.cssLineBox(), color = cs.onSurfaceVariant)
                }
                // Under its state, so the name keeps the row's width (a button is its own TalkBack node).
                if (lostForGood) SmallTextButton(
                    S(R.string.session_reconnect),
                    onClick = { haptics.tick(); onReconnect(tv.deviceId) },
                    modifier = Modifier.padding(top = 4.dp),
                    color = accent.accent,
                )
            }
        }
        IconCircleButton(
            Sym.Close,
            onClick = { haptics.confirm(); onRemove(tv.deviceId) },
            bg = cs.surfaceContainerHigh,
            tint = cs.onSurfaceVariant,
            size = 40.dp,
            label = S(R.string.session_tv_remove, nameInSentence(shortName(name))),
        )
    }
}
