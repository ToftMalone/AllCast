package com.allcast.model

/**
 * One way to mirror a device's screen, as the device's Écran tab offers it (« Diffuser avec »): a protocol of the device,
 * whether it is live now (else delayed, AirPlay's HLS), and whether it is the one Allcast recommends (the first of
 * the fixed ranking, CastRegistry.mirrorOptions). [throughSystem]: Miracast, which goes through the phone's own cast
 * panel rather than through Allcast.
 */
data class MirrorChoice(
    val protocol: Protocol,
    val live: Boolean,
    val recommended: Boolean,
    val throughSystem: Boolean = false,
)
