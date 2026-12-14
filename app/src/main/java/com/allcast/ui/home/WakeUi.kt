package com.allcast.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.discovery.WakeState
import com.allcast.model.HelpTopic
import com.allcast.ui.help.HelpLink
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.util.S

/**
 * « Turn on » for a TV on standby (Wake-on-LAN), on its selected home card and its page, in [fg] (the card's or the
 * hero's text colour): the outlined button (« Try again » after no answer or a failure), « Sent… waiting for the
 * TV » with a spinner while it sends and watches, and under it what came of it (did not answer, with the Samsung
 * setting to check, or why it could not be sent), read by TalkBack when it changes. The TV waking up is said by the
 * snackbar, and the button then goes with the standby state. After « did not answer », a link to Help's topic.
 */
@Composable
fun WakeControl(
    state: WakeState?,
    name: String,
    onWake: () -> Unit,
    fg: Color,
    modifier: Modifier = Modifier,
    /** Opens Help on how to allow the wake (under « did not answer » only). */
    onHelp: ((HelpTopic) -> Unit)? = null,
) {
    val haptics = AllcastTheme.haptics
    Column(modifier.fillMaxWidth()) {
        when (state) {
            WakeState.Sending, WakeState.Waiting -> Row(
                // Read by TalkBack when the button turns into it: the tap did something.
                Modifier.fillMaxWidth().height(48.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            ) {
                CircularSpinner(20.dp, fg)
                Text(S(R.string.wake_sending), style = Txt.buttonMedium, color = fg)
            }
            else -> {
                val retry = state is WakeState.NoAnswer || state is WakeState.Failed
                val label = S(R.string.wake_a11y, name)
                val wake = {
                    haptics.confirm()
                    onWake()
                }
                OutlinedPillButton(
                    S(if (retry) R.string.wake_action_retry else R.string.wake_action),
                    wake,
                    Modifier.fillMaxWidth().semantics { onClick(label = label) { wake(); true } },
                    icon = Sym.PowerSettingsNew,
                    fg = fg,
                    stroke = fg.copy(alpha = fg.alpha * 0.5f),
                    size = PillSize.Medium,
                )
            }
        }
        val status = when (state) {
            WakeState.NoAnswer -> S(R.string.wake_no_answer) + "\n" + S(R.string.wake_no_answer_samsung)
            is WakeState.Failed -> S(if (state.notSameNetwork) R.string.wake_failed_network else R.string.wake_failed)
            else -> null
        }
        if (status != null) {
            Text(
                status,
                Modifier.padding(top = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                style = Txt.supporting,
                color = fg.copy(alpha = fg.alpha * 0.85f),
            )
            if (state is WakeState.NoAnswer && onHelp != null) {
                // The button's own 12 dp padding sits left of the text.
                HelpLink(S(R.string.help_link_wake), HelpTopic.Wake, onHelp, Modifier.offset(x = (-12).dp), color = fg)
            }
        }
    }
}
