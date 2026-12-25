package com.allcast.ui.home

import androidx.annotation.StringRes
import com.allcast.R

/** The light line under « Allcast » on the home screen, as in All Radio Tools: one drawn at each launch of the app. */
object Greetings {
    @StringRes
    val all: List<Int> = listOf(
        R.string.home_joke_sofa,
        R.string.home_joke_dream,
        R.string.home_joke_squint,
        R.string.home_joke_bored,
        R.string.home_joke_walks_in,
        R.string.home_joke_hdmi,
        R.string.home_joke_curtains,
        R.string.home_joke_popcorn,
        R.string.home_joke_inches,
        R.string.home_joke_guests,
        R.string.home_joke_zen,
        R.string.home_joke_chips,
        R.string.home_joke_notifications,
        R.string.home_joke_tabs,
        R.string.home_joke_plane,
        R.string.home_joke_languages,
        R.string.home_joke_cinema,
        R.string.home_joke_secret,
        R.string.home_joke_two,
        R.string.home_joke_resolution,
        R.string.home_joke_silence,
        R.string.home_joke_cat,
        R.string.home_joke_jealous,
        R.string.home_joke_neighbors,
    )

    /** The line of this launch, the same on every state of the home screen (the screenshot tests pin it). */
    @StringRes
    var ofThisLaunch: Int = all.random()
        internal set
}
