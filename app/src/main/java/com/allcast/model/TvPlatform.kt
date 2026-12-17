package com.allcast.model

import androidx.annotation.StringRes
import com.allcast.R

/**
 * A family of TVs that takes a phone's screen only over Miracast and that Allcast can also recognise on the local
 * network (docs/research/beyond-lan.md §1.2): Allcast lists it from its own LAN announcement, even while its Miracast
 * receiver is closed and Wi-Fi Direct cannot see it, and tells the user what to open on the TV. Allcast never drives
 * the TV: it sends no command to it (no pairing, nothing stored), and the cast itself is the phone's own tool's.
 *
 * Hisense VIDAA, older Sony Bravias and the Xbox are not here: nothing documented and open lets Allcast tell them
 * apart on the LAN, so they show only through Wi-Fi Direct, once their receiver is open (the Help page says how).
 */
enum class TvPlatform(
    /** What to open on the TV so that its Miracast receiver listens; null when it always listens. */
    @StringRes val openStep: Int?,
    /** Its receiver listens whenever the TV is on (it asks on the TV the first time). */
    val alwaysListening: Boolean = false,
) {
    /** Roku sticks and Roku TVs: « Screen mirroring » always listens; the TV asks Allow / Block the first time. */
    Roku(null, alwaysListening = true),

    /** Amazon Fire TV (Fire OS): mirroring only while « Enable Display Mirroring » is open on the TV. */
    FireTv(R.string.other_miracast_step_tv_firetv),

    /** LG webOS: the Screen Share app. */
    WebOs(R.string.other_miracast_step_tv_webos),

    /** Panasonic VIERA (its own OS): the Mirroring app, from the remote's APPS button. */
    Panasonic(R.string.other_miracast_step_tv_panasonic),
}
