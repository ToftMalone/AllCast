package com.allcast.model

/** What the phone sends to the TV. */
enum class ScreenSource { WholeScreen, SingleApp }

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
)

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

    /** The user picked it on the selected card, over the recommended one. */
    data object Picked : ProtocolOrigin

    /** Used because [failed], the protocol tried first, did not mirror to the device. */
    data class Fallback(val failed: Protocol) : ProtocolOrigin
}

/** Progress of a connection (Connexion en cours), as the protocol reports it. */
data class ConnectState(
    val deviceId: String,
    val protocol: Protocol,
    /** 0 TV trouvée, 1 connexion sécurisée, 2 envoi de l’image, 3 done. */
    val step: Int,
)

/** Where one TV of a session is: connecting (an added TV), live, or lost (reconnecting while [SessionTv.retry] > 0). */
enum class TvLinkState { Connecting, Live, Lost }

/**
 * One TV of a mirroring session (a session mirrors to one TV, or two at once). Its own link, protocol and figures; the
 * picture, the pause and the sound setting are the session's.
 */
data class SessionTv(
    val deviceId: String,
    val protocol: Protocol,
    /** Why [protocol] is the one in use: recommended, picked by the user, or the next one after a failure. */
    val origin: ProtocolOrigin = ProtocolOrigin.Recommended,
    val link: TvLinkState = TvLinkState.Live,
    /** While [TvLinkState.Connecting]: the step reached (ConnectState.step). */
    val step: Int = 0,
    /** Reconnection attempt in progress after a loss (1-based), or 0. */
    val retry: Int = 0,
    /** Its protocol takes only a delayed stream (AirPlay's HLS): it shows the screen 15 to 20 s late. */
    val delayed: Boolean = false,
    /** Whether its protocol carries the phone's sound to it now; null when not known. */
    val soundCarried: Boolean? = null,
    /** How its stream took « Synchro du son »; null when not known. */
    val soundSync: SyncApply? = null,
    /** The latency its protocol measured, null when not measured. */
    val latencyMs: Int? = null,
)

/**
 * A screen-mirroring session: one capture, sent to one TV or two ([tvs], never empty; the first is the one the cast
 * started with, or the one left after the other was removed). [deviceId], [protocol], [origin], [retry] and [soundSync]
 * are the first TV's.
 */
data class ScreenSession(
    val tvs: List<SessionTv>,
    val source: ScreenSource,
    /** elapsedRealtime when it started. */
    val startedAt: Long,
    /** Lost only when every TV is lost. */
    val status: SessionStatus = SessionStatus.Live,
    /** Time spent paused so far, and since when it is paused. */
    val pausedTotalMs: Long = 0,
    val pausedSince: Long? = null,
    /** The figures the protocol reports, null until it has measured them (the latency is the first TV's). */
    val stats: SessionStats? = null,
    /** Whether the phone's sound goes to the TV in this session, null when not known (then the setting shows). */
    val soundOnTv: Boolean? = null,
    /** « Son sur la TV » is on but RECORD_AUDIO is not granted: the sound stays on the phone. */
    val soundNeedsPermission: Boolean = false,
    /** Whether a protocol carries the sound to a TV now; null when not known. */
    val soundCarried: Boolean? = null,
    /** Why it is paused (PauseReason.shown), null when it is not. */
    val pauseReason: PauseReason? = null,
    /** How far the quality was stepped down for the phone's heat: 0 not, 1 fewer frames, 2 fewer lines too. */
    val heatStep: Int = 0,
    /**
     * Whether the TV shows a card while the cast is paused ([TvCard]): true with the capture's GL relay, false without
     * (the TV then keeps the last picture, and the page says so); null until the capture runs.
     */
    val tvCard: Boolean? = null,
    /** Whether the private apps are hidden on the TV during this cast, and why not. */
    val privateGuard: PrivateGuard = PrivateGuard.Off,
    /** The private app in front (its label, for the phone's texts only, never the TV's), while [PauseReason.Private] holds. */
    val privateApp: String? = null,
    /** With two TVs: the one whose limits the picture fits when it is strictly the weaker (its device id), else null. */
    val limitedBy: String? = null,
) {
    init {
        require(tvs.isNotEmpty()) { "a session has a TV" }
    }

    /** One TV, as before two TVs could share a session. */
    constructor(
        deviceId: String,
        protocol: Protocol,
        source: ScreenSource,
        startedAt: Long,
        status: SessionStatus = SessionStatus.Live,
        pausedTotalMs: Long = 0,
        pausedSince: Long? = null,
        stats: SessionStats? = null,
        retry: Int = 0,
        soundOnTv: Boolean? = null,
        soundNeedsPermission: Boolean = false,
        soundCarried: Boolean? = null,
        soundSync: SyncApply? = null,
        pauseReason: PauseReason? = null,
        heatStep: Int = 0,
        origin: ProtocolOrigin = ProtocolOrigin.Recommended,
        tvCard: Boolean? = null,
        privateGuard: PrivateGuard = PrivateGuard.Off,
        privateApp: String? = null,
    ) : this(
        listOf(
            SessionTv(
                deviceId, protocol, origin,
                link = if (status == SessionStatus.Lost) TvLinkState.Lost else TvLinkState.Live,
                retry = retry, soundCarried = soundCarried, soundSync = soundSync, latencyMs = stats?.latencyMs,
            ),
        ),
        source, startedAt, status, pausedTotalMs, pausedSince, stats, soundOnTv, soundNeedsPermission, soundCarried,
        pauseReason, heatStep, tvCard, privateGuard, privateApp,
    )

    val deviceId: String get() = tvs.first().deviceId
    val protocol: Protocol get() = tvs.first().protocol
    val origin: ProtocolOrigin get() = tvs.first().origin
    val retry: Int get() = tvs.first().retry
    val soundSync: SyncApply? get() = tvs.first().soundSync

    /** A lost TV is being reconnected on its own (« Nouvelle tentative… »). */
    val retrying: Boolean get() = tvs.any { it.link == TvLinkState.Lost && it.retry > 0 }

    /** The TV [id] of this session, null when it is not one of them. */
    fun tv(id: String): SessionTv? = tvs.firstOrNull { it.deviceId == id }

    /** This session with the TV [id] changed by [f] (unchanged when [id] is not one of its TVs). */
    fun updateTv(id: String, f: (SessionTv) -> SessionTv): ScreenSession =
        if (tvs.none { it.deviceId == id }) this else copy(tvs = tvs.map { if (it.deviceId == id) f(it) else it })

    /** What the session page says: the phone's sound really goes to the TV. */
    fun soundToTv(setting: Boolean): Boolean = (soundOnTv ?: setting) && !soundNeedsPermission && soundCarried != false

    fun elapsed(now: Long): Long = (now - startedAt - pausedTotalMs - (pausedSince?.let { now - it } ?: 0)).coerceAtLeast(0)
}
