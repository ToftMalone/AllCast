package com.allcast.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.ProtocolIconTile
import com.allcast.ui.components.glyph
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S

/** Glyph of a device: a TV or a speaker by its kind, otherwise the glyph of the protocol it is shown with. */
internal fun deviceGlyph(device: Device, protocol: Protocol): String = when (device.kind) {
    DeviceKind.Tv -> Sym.Tv
    DeviceKind.Speaker -> Sym.Speaker
    else -> protocol.glyph
}

/**
 * A device of « Mes appareils » (spec 04 §4.7): h64, padding 10 4 10 16, gap 12. Its 40/r14/22 tile in the
 * [protocol]'s container, the name RF 16/22 500 on one line over « Pièce · Protocole » RF 13/18, then the 44 dp
 * favourite star (FILL 1 `primary` when on) and the 44 dp « Renommer » button.
 */
@Composable
internal fun SavedDeviceRow(
    device: Device,
    protocol: Protocol,
    index: Int,
    count: Int,
    onToggleFavorite: () -> Unit,
    onRename: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(settingsShape(index, count))
            .background(cs.surfaceContainerLow)
            .padding(start = 16.dp, top = 10.dp, end = 4.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ProtocolIconTile(protocol, deviceGlyph(device, protocol), size = 40.dp, radius = 14.dp, glyphSize = 22.dp)
        Column(Modifier.weight(1f)) {
            Text(device.name, style = Txt.settingsTitle, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val sub = device.room?.let { S(R.string.settings_device_subtitle, it, protocol.label) } ?: protocol.label
            Text(sub, style = Txt.supporting, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconCircleButton(
            Sym.Star, onToggleFavorite,
            size = 44.dp,
            filled = device.favorite,
            tint = if (device.favorite) cs.primary else cs.onSurfaceVariant,
            label = S(if (device.favorite) R.string.settings_favorite_remove else R.string.settings_favorite_add),
        )
        IconCircleButton(Sym.Edit, onRename, size = 44.dp, tint = cs.onSurfaceVariant, label = S(R.string.settings_rename))
    }
}
