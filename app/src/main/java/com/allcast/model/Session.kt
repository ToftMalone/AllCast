package com.allcast.model

/** What the phone sends to the TV. */
enum class ScreenSource { WholeScreen, SingleApp }

enum class SessionStatus { Live, Paused, Lost, Protected }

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

/** Progress of a connection (Connexion en cours), as the protocol reports it. */
data class ConnectState(
    val deviceId: String,
    val protocol: Protocol,
    /** 0 TV trouvée, 1 connexion sécurisée, 2 envoi de l’image, 3 done. */
    val step: Int,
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
    /** Whether the phone's sound goes to the TV in this session, null when not known (then the setting shows). */
    val soundOnTv: Boolean? = null,
    /** « Son sur la TV » is on but RECORD_AUDIO is not granted: the sound stays on the phone. */
    val soundNeedsPermission: Boolean = false,
    /** Whether the protocol carries the sound to the TV now; null when not known. */
    val soundCarried: Boolean? = null,
    /** How the stream took « Synchro du son » (cast/SoundControl.kt); null when not known (then nothing is said). */
    val soundSync: SyncApply? = null,
) {
    /** What the session page says: the phone's sound really goes to the TV. */
    fun soundToTv(setting: Boolean): Boolean = (soundOnTv ?: setting) && !soundNeedsPermission && soundCarried != false

    fun elapsed(now: Long): Long = (now - startedAt - pausedTotalMs - (pausedSince?.let { now - it } ?: 0)).coerceAtLeast(0)
}
