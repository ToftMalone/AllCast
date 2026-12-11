package com.allcast.model

import androidx.annotation.StringRes
import com.allcast.R
import com.allcast.util.S

/**
 * The ways Allcast can reach a screen. The user picks a device, never a protocol: each device lists the protocols it
 * answers to and Allcast uses the best one for what is asked, following the priority order of the settings.
 */
enum class Protocol(@StringRes private val labelRes: Int) {
    GoogleCast(R.string.protocol_google_cast),
    AirPlay(R.string.protocol_airplay),
    Dlna(R.string.protocol_dlna),
    Miracast(R.string.protocol_miracast),
    Browser(R.string.protocol_browser);

    /** Name shown to the user (« Google Cast », « Navigateur web »…). */
    val label: String get() = S(labelRes)

    companion object {
        /** Default priority order (Réglages › Protocoles). */
        val DefaultOrder = listOf(GoogleCast, AirPlay, Dlna, Miracast, Browser)
    }
}
