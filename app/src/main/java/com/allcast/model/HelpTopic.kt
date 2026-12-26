package com.allcast.model

/**
 * The topics of the Help page (ui/help/HelpScreen.kt), one short answer each, in the order the page lists them. A
 * screen where a problem shows opens the page on the topic that explains it (MainViewModel.openHelp).
 */
enum class HelpTopic {
    /** No TV found, and what the empty home screen's network check names. */
    NoTv,

    /** How Allcast ranks the TVs and recommends a protocol; the user may pick another; nothing is remembered. */
    Protocol,

    /** Miracast through the system's tool (Smart View on a Samsung). */
    Miracast,

    /** « Photos et vidéos »: what goes to the TV, moving through them, a photo that takes a moment, a video that does not play. */
    Media,

    /** Protected apps: a black picture on the TV. */
    Black,

    /** No sound on the TV. */
    NoSound,

    /** AirPlay's 4-digit code. */
    AirPlayCode,

    /** Live, or « 15 to 20 s behind » (AirPlay's delayed stream). */
    Delay,

    /** The phone locking during a cast. */
    Locked,

    /** What the TV shows during a pause (the « Paused » card). */
    Paused,

    /** Connection lost. */
    Lost,

    /** Choppy picture or long delay (the phone's Wi-Fi link, the heat). */
    Slow,

    /** A single app or the whole screen. */
    SingleApp,

    /** Private apps, hidden on the TV during a whole-screen cast. */
    PrivateApps,

    /** What Allcast keeps (no device) and what leaves the network. */
    Keeps,
}
