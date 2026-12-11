package com.allcast.ui.home

import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import com.allcast.ui.components.ShapeKind
import com.allcast.ui.components.glyph
import com.allcast.ui.components.shape
import com.allcast.ui.theme.Sym
import com.allcast.util.S

/**
 * Glyph of a device on its card: it depends on what the device is, not only on its protocol (spec 01 §2.2): a Cast
 * TV shows `tv`, a Chromecast `cast`, the others their protocol's glyph.
 */
fun deviceGlyph(device: Device, protocol: Protocol): String = when {
    device.kind == DeviceKind.Tv && (protocol == Protocol.GoogleCast || protocol == Protocol.AirPlay) -> Sym.Tv
    device.kind == DeviceKind.Speaker -> Sym.Speaker
    else -> protocol.glyph
}

/** Shape of a device's card: a Cast dongle is the rounded square with its pulse ring, the others their protocol's. */
fun deviceShape(device: Device, protocol: Protocol): ShapeKind =
    if (device.kind == DeviceKind.Dongle && protocol == Protocol.GoogleCast) ShapeKind.RoundedSquare else protocol.shape

/** In French, the device is « la TV », « la box », « l’enceinte » (feminine) or « le Chromecast », « l’ordinateur ». */
private val Device.feminine: Boolean
    get() = kind == DeviceKind.Tv || kind == DeviceKind.SetTopBox || kind == DeviceKind.Speaker

private val separator: String get() = S(R.string.home_separator)

/**
 * A device's state as a short line, in lower case: « prête », « occupé par YouTube », « en veille »; null when the
 * device says nothing of it (DeviceState.Unknown). In French it agrees with the device ([feminine]).
 */
fun deviceStateText(device: Device): String? {
    val f = device.feminine
    return when (device.state) {
        DeviceState.Idle -> S(if (f) R.string.home_state_ready_f else R.string.home_state_ready_m)
        DeviceState.Busy -> device.activity?.takeIf { it.isNotBlank() }
            ?.let { S(if (f) R.string.home_state_busy_with_f else R.string.home_state_busy_with_m, it) }
            ?: S(if (f) R.string.home_state_busy_f else R.string.home_state_busy_m)
        DeviceState.Standby -> S(R.string.home_state_standby)
        DeviceState.Unknown -> null
    }
}

/**
 * The line under a device's name on its home card: its protocol, then its state (« Google Cast · prête »). The
 * « Recommandé » card ([full]) always says the state it knows; a tile only says when the device is busy or in standby,
 * the states worth a warning (a ready device is what a tile shows by default).
 */
fun deviceSubtitle(device: Device, protocol: Protocol, full: Boolean): String {
    val state = deviceStateText(device)?.takeIf { full || device.state == DeviceState.Busy || device.state == DeviceState.Standby }
    return listOfNotNull(protocol.label, state).joinToString(separator)
}

/** The state alone, capitalised (« Prête », « En veille »; « État inconnu » when the device does not say). */
fun deviceStateLine(device: Device): String =
    (deviceStateText(device) ?: S(R.string.home_state_unknown)).replaceFirstChar { it.titlecase() }
