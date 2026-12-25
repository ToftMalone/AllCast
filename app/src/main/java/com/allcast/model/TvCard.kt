package com.allcast.model

/**
 * The card the TV shows instead of the phone's screen (capture/TvCardArt.kt): while the cast is paused for a reason
 * whose frozen picture could show something private, while a private app is in front (Settings › « Private apps »), and
 * in a cast of photos and videos until the first one is chosen.
 * Its texts never name an app, a caller or a device.
 *
 * [moveMs]: how long it moves on the TV (capture/CardScene.kt) before it stands still. A receiver that keeps the last
 * picture by itself (Google Cast) is then sent nothing more: a phone left paused does not encode all night.
 */
enum class TvCard(val moveMs: Long = 10 * 60_000L) {
    /** « Paused / Resume from your phone. »: the user's own pause. */
    Paused,

    /** « Paused / The picture comes back on its own. »: a call (the call is not named on the TV). */
    Call,

    /** « Paused / Unlock your phone to resume. » */
    Locked(moveMs = 2 * 60_000L),

    /** « Paused / Go back to the shared app on your phone to resume. » (single app out of sight). */
    Hidden,

    /** « Paused / The phone is cooling down. The picture comes back on its own. »: it never moves, the phone must rest. */
    Heat(moveMs = 0),

    /** « Private app hidden / An app marked private is open on the phone… » */
    Private,

    /**
     * « Choosing a photo / A photo or video is being chosen on the phone. »: a cast of photos and videos with nothing
     * chosen yet (ScreenSource.Media). Not a pause: [forPause] never gives it.
     */
    Choosing;

    companion object {
        /** The card that stands for the pause [reason] on the TV. */
        fun forPause(reason: PauseReason): TvCard = when (reason) {
            PauseReason.User -> Paused
            PauseReason.Call -> Call
            PauseReason.Locked -> Locked
            PauseReason.Hidden -> Hidden
            PauseReason.Heat -> Heat
            PauseReason.Private -> Private
        }
    }
}

/** Whether the private apps are watched during a cast (Settings › « Private apps »), and why not. */
enum class PrivateGuard {
    /** Not needed: a single-app cast, or no private app chosen. */
    Off,

    /** Watching the app in front: a private app is hidden on the TV. */
    Watching,

    /** No usage access: Allcast cannot tell which app is in front, nothing is hidden. */
    NoAccess,

    /** No GL relay on this phone: no card can be drawn; a private app freezes the last picture. */
    NoCard,
}
