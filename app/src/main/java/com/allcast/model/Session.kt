package com.allcast.model

/** What the phone sends to the TV. */
enum class ScreenSource {
    WholeScreen, SingleApp,

    /** The photos and videos chosen in Allcast (capture/media/): no screen capture, nothing else of the phone is sent. */
    Media,

    /**
     * « Tester ma TV »: a test picture made by Allcast (capture/TestCapture.kt), nothing of the phone. Never the source of
     * a [ScreenSession]: the test has its own state (cast/TvTest.kt).
     */
    Test,
}

enum class SessionStatus { Live, Paused, Lost, Protected }

/**
 * Why a session is paused (SessionStatus.Paused). Several can hold at once; the session shows the first of [shown].
 * - [User]: Pause, on the page, the notification or the tile.
 * - [Call]: a phone or VoIP call rings or runs (AudioManager's mode), so that the dialer and the caller's name never
 *   show on the TV; the user may resume during the call all the same.
 * - [Locked]: the screen is off or the lock screen is up (Android 15 QPR1 and later stop the projection instead).
 * - [Heat]: the phone reached THERMAL_STATUS_CRITICAL; it resumes once the phone cools down.
 * - [Hidden]: single app (Android 14+), the shared app is out of sight; it resumes once the user goes back to it.
 * - [Private]: a private app (Settings › « Private apps ») is in front during a whole-screen cast; lifted once no
 *   private app is visible. Not toggled by the user (the session has no Resume for it).
 */
enum class PauseReason {
    User, Call, Locked, Heat, Hidden, Private;

    companion object {
        /**
         * The reason the session shows when several hold: the one the user cannot lift first. The TV shows the
         * Private card whenever a private app is in front (the capture puts it first), whatever the session says.
         */
        fun shown(reasons: Set<PauseReason>): PauseReason? = listOf(Heat, Private, Call, Locked, Hidden, User).firstOrNull { it in reasons }
    }
}

/**
 * Live figures of a mirroring session (Infos techniques), as measured: each one null until something measured it (the
 * screen shows « — »). Resolution, frame rate and bitrate are the encoder's output; the latency is what the protocol
 * measured (Cast Streaming's RTCP reports), never an estimate.
 */
data class SessionStats(
    val resolutionLines: Int? = null,
    val fps: Int? = null,
    val bitrateMbps: Double? = null,
    val latencyMs: Int? = null,
    /** The video codec the capture sends (H.264, or HEVC when the TV took it), null until it runs. */
    val codec: VideoCodec? = null,
)

/**
 * What « Max » reached for this receiver (capture/QualityPolicy.reach), before the heat: its lines (the frame's short
 * side), its rate, and what kept it from more.
 */
data class QualityReach(
    val lines: Int,
    val fps: Int,
    val by: ReachLimit,
    /** The lines a photo may have in a cast of photos and videos, null when they are not more than [lines]. */
    val photoLines: Int? = null,
)

/**
 * Where adaptive « Auto » stands (capture/AutoQuality.kt): the lines and rate it sends now, and the most its ladder may
 * climb to with this TV and phone (QualityPolicy.autoLadder). Now's figures with the heat's step applied, the top's
 * without it. [adaptive] false: this path does not adapt (AirPlay's delayed stream, photos and videos), « Auto » stays at
 * its fixed rung; [photoLines]: as [QualityReach]'s.
 */
data class AutoLevel(
    val lines: Int,
    val fps: Int,
    val topLines: Int,
    val topFps: Int,
    val adaptive: Boolean = true,
    val photoLines: Int? = null,
) {
    /** At the top of its ladder now. */
    val atTop: Boolean get() = lines == topLines && fps == topFps
}

/**
 * What keeps « Max » from more: the TV (what it stated), the phone (its encoder, its screen), both, what the cast
 * offered the TV when it started in another quality ([Offer]: a new cast in « Max » gets more), or nothing.
 */
enum class ReachLimit {
    Tv, Phone, Both, Offer,
    /** Allcast's own most: 2160 lines at 60 fps. */
    Top,
}

/** How a sound sync offset was taken by the running stream. */
enum class SyncApply {
    /** In effect now. */
    Live,
    /** Partly or not in effect now: fully from the next (re)connection. */
    NextConnection,
    /** This stream cannot move its sound (AirPlay's delayed HLS stream). */
    Unsupported,
}

/** Why a session's protocol is the one in use (the Connection card's footnote). */
sealed interface ProtocolOrigin {
    /** The protocol Allcast recommends for the device (the first of its ranking). */
    data object Recommended : ProtocolOrigin

    /** The user picked it on the device's page, over the recommended one. */
    data object Picked : ProtocolOrigin

    /** Used because [failed], the protocol tried first, did not mirror to the device. */
    data class Fallback(val failed: Protocol) : ProtocolOrigin
}

/** Progress of a connection (Connexion en cours), as the protocol reports it. */
data class ConnectState(
    val deviceId: String,
    val protocol: Protocol,
    /** 0 TV trouvée, 1 connexion chiffrée, 2 envoi de l’image, 3 done. */
    val step: Int,
    /** The session is not encrypted (AirPlay 1): no « Connexion chiffrée » step is shown. */
    val cleartext: Boolean = false,
)

/** A screen-mirroring session. */
data class ScreenSession(
    val deviceId: String,
    val protocol: Protocol,
    val source: ScreenSource,
    /** elapsedRealtime when it started. */
    val startedAt: Long,
    val status: SessionStatus = SessionStatus.Live,
    /** Time spent paused so far, and since when it is paused. */
    val pausedTotalMs: Long = 0,
    val pausedSince: Long? = null,
    /** The figures the protocol reports, null until it has measured them. */
    val stats: SessionStats? = null,
    /** Reconnection attempt in progress after a loss (1-based), or 0. */
    val retry: Int = 0,
    /**
     * Lost because the phone itself left its Wi-Fi (or Ethernet): no attempt runs, and Allcast tries again by itself as
     * soon as the phone is back on it, for a limited time (CastController.RETURN_LIMIT_MS). False once nothing more
     * happens without the user.
     */
    val awaitsWifi: Boolean = false,
    /** Whether the phone's sound goes to the TV in this session, null when not known (then the setting shows). */
    val soundOnTv: Boolean? = null,
    /** « Son sur la TV » is on but RECORD_AUDIO is not granted: the sound stays on the phone. */
    val soundNeedsPermission: Boolean = false,
    /** Whether the protocol carries the sound to the TV now; null when not known. */
    val soundCarried: Boolean? = null,
    /** How the stream took « Synchro du son » (cast/SoundControl.kt); null when not known (then nothing is said). */
    val soundSync: SyncApply? = null,
    /** Why it is paused (PauseReason.shown), null when it is not. */
    val pauseReason: PauseReason? = null,
    /** What « Max » reaches with this TV and phone, and what bounds it; null until the capture runs. */
    val reach: QualityReach? = null,
    /** Where adaptive « Auto » stands now; null in another quality, on a path that does not adapt, or before it runs. */
    val auto: AutoLevel? = null,
    /** How far the quality was stepped down for the phone's heat: 0 not, 1 fewer frames, 2 fewer lines too. */
    val heatStep: Int = 0,
    /** Why [protocol] is the one in use: recommended, picked by the user, or the next one after a failure. */
    val origin: ProtocolOrigin = ProtocolOrigin.Recommended,
    /** Its protocol takes only a delayed stream (AirPlay's HLS): it shows the screen 15 to 20 s late (about 8 to 10 s expected on an Apple TV, not measured). */
    val delayed: Boolean = false,
    /**
     * Whether the TV shows a card while the cast is paused ([TvCard]): true with the capture's GL relay, false without
     * (the TV then keeps the last picture, and the page says so); null until the capture runs.
     */
    val tvCard: Boolean? = null,
    /** Whether the private apps are hidden on the TV during this cast, and why not. */
    val privateGuard: PrivateGuard = PrivateGuard.Off,
    /** The private app in front (its label, for the phone's texts only, never the TV's), while [PauseReason.Private] holds. */
    val privateApp: String? = null,
) {
    /** A cast of photos and videos chosen in Allcast, not of the phone's screen. */
    val isMedia: Boolean get() = source == ScreenSource.Media

    /** What the session page says: the phone's sound really goes to the TV. */
    fun soundToTv(setting: Boolean): Boolean = (soundOnTv ?: setting) && !soundNeedsPermission && soundCarried != false

    /**
     * Pause / Reprendre is offered (the session page and the notification): not while lost, nor while the lock screen,
     * the heat, a hidden app or a private app holds the pause, which all end on their own.
     */
    val canTogglePause: Boolean
        get() = status != SessionStatus.Lost && (pauseReason == null || pauseReason == PauseReason.User || pauseReason == PauseReason.Call)

    fun elapsed(now: Long): Long = (now - startedAt - pausedTotalMs - (pausedSince?.let { now - it } ?: 0)).coerceAtLeast(0)
}
