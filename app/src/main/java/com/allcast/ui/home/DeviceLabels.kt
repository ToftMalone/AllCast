package com.allcast.ui.home

import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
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

/**
 * The first step of the connecting checklist, naming what the device is when known: « TV trouvée sur le Wi-Fi »,
 * « Box trouvée… », « Enceinte trouvée… », else « Appareil trouvé sur le Wi-Fi ».
 */
fun foundStepLabel(kind: DeviceKind?): Int = when (kind) {
    DeviceKind.Tv -> R.string.castflow_step_found_tv
    DeviceKind.SetTopBox -> R.string.castflow_step_found_box
    DeviceKind.Speaker -> R.string.castflow_step_found_speaker
    else -> R.string.castflow_step_found
}

/** In French, the device is « la TV », « la box », « l’enceinte » (feminine) or « le Chromecast », « l’ordinateur ». */
private val Device.feminine: Boolean
    get() = kind == DeviceKind.Tv || kind == DeviceKind.SetTopBox || kind == DeviceKind.Speaker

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
 * The line under a device's name on its home card: its state (« prête », « en veille »), else for a Miracast TV
 * whose receiver is closed what to do (« ouvrez la duplication sur la TV », [closedReceiver]), null when the device
 * says nothing of it. Never its protocol: the user picks a device; its protocols show on its page (the Écran tab).
 */
fun deviceSubtitle(device: Device): String? = deviceStateText(device)
    ?: if (closedReceiver(device)) S(R.string.home_device_open_mirroring) else null

/**
 * A TV that takes the screen only over Miracast, found from its own LAN announcement, whose receiver must be opened on
 * the TV and is not seen listening yet (a Fire TV, an LG, a Panasonic; never a Roku, whose receiver always listens).
 */
fun closedReceiver(device: Device): Boolean =
    device.mirrorsThroughSystem && device.platform?.openStep != null && !device.receiverListening

/**
 * The line under a device's name on its home card and in the search results, in lower case: the cast when [casting]
 * is this device's session (only a cast that runs says « mirroring now »; a paused or lost one says that instead),
 * else its state ([deviceSubtitle]); null when the device says nothing of it.
 */
fun deviceLine(device: Device, casting: ScreenSession?): String? = when (casting?.status) {
    null -> deviceSubtitle(device)
    SessionStatus.Paused -> S(if (casting.isMedia) R.string.home_state_casting_media_paused else R.string.home_state_casting_paused)
    SessionStatus.Lost -> S(R.string.home_state_casting_lost)
    SessionStatus.Live, SessionStatus.Protected -> S(if (casting.isMedia) R.string.home_state_casting_media else R.string.home_state_casting)
}
