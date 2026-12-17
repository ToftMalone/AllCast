package com.allcast.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.Protocol
import com.allcast.ui.LocalCardBounds
import com.allcast.ui.components.Badge
import com.allcast.ui.components.ProtocolShape
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.util.S

private val CardShape = RoundedCornerShape(28.dp)

/**
 * A discovered device on the home screen: the recommended [hero] card (r28, min-h 156, « Recommandé » badge, RF 18/24
 * title) or a grid tile (min-h 164, RF 17/22 title), in its accent's container colours ([protocol]: the design's
 * colour of the device, never named on the card). [subtitle]: its state, when it says. Tapped, it opens the device's
 * page ([onOpen]), which grows out of it: its bounds go to [LocalCardBounds]. The protocol to cast with and
 * « Dupliquer l’écran » are on that page, never on the card.
 */
@Composable
fun DeviceCard(
    device: Device,
    protocol: Protocol,
    hero: Boolean,
    subtitle: String?,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    /** A session casts to the device: no « Recommandé » badge then (its subtitle says it is being cast). */
    casting: Boolean = false,
) {
    val roles = AllcastTheme.protocols[protocol]
    val bounds = LocalCardBounds.current
    Column(
        modifier
            .onGloballyPositioned { bounds[device.id] = it.boundsInRoot() }
            .fillMaxWidth()
            .clip(CardShape)
            .background(roles.container)
            .clickable(role = Role.Button, onClickLabel = S(R.string.home_a11y_open), onClick = onOpen)
            .heightIn(min = if (hero) 156.dp else 164.dp)
            .padding(16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
            ProtocolShape(protocol, size = 56.dp, glyph = deviceGlyph(device, protocol), kind = deviceShape(device, protocol))
            if (hero && !casting) {
                Badge(S(R.string.home_badge_recommended), roles.accent, roles.onAccent, Modifier.padding(start = 8.dp), icon = Sym.Star)
            }
        }
        Spacer(Modifier.height(12.dp))
        Spacer(Modifier.weight(1f))
        Text(device.name, style = if (hero) Txt.cardTitleLarge else Txt.cardTitle, color = roles.onContainer)
        if (subtitle != null) {
            Text(subtitle, Modifier.padding(top = 4.dp), style = Txt.supporting, color = roles.onContainer.copy(alpha = 0.85f))
        }
    }
}
