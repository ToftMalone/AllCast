package com.allcast.model

import androidx.annotation.StringRes
import com.allcast.R
import com.allcast.util.S

/**
 * The ways Allcast can reach a screen. The user picks a device, never a protocol: each device lists the protocols it
 * answers to and Allcast uses the best one for what is asked, by a fixed ranking (Device.Ranking).
 */
enum class Protocol(@StringRes private val labelRes: Int) {
    GoogleCast(R.string.protocol_google_cast),
    AirPlay(R.string.protocol_airplay),
    Miracast(R.string.protocol_miracast);

    /** Name shown to the user (« Google Cast », « AirPlay »…). */
    val label: String get() = S(labelRes)
}
