package com.allcast.model

/** What the phone sends to the TV. */
enum class ScreenSource { WholeScreen, SingleApp }

enum class SessionStatus { Live, Paused, Lost, Protected }

/**
 * Live figures of a mirroring session (Infos techniques), as measured: each one null until something measured it (the
 * screen shows « — »). Resolution, frame rate and bitrate are the encoder's output; the latency is what the protocol
 * measured (Cast Streaming's RTCP reports, the browser's echo), never an estimate.
 */
data class SessionStats(
    val resolutionLines: Int? = null,
    val fps: Int? = null,
    val bitrateMbps: Double? = null,
    val latencyMs: Int? = null,
)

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
) {
    fun elapsed(now: Long): Long = (now - startedAt - pausedTotalMs - (pausedSince?.let { now - it } ?: 0)).coerceAtLeast(0)
}

/**
 * Media playing on a TV (Lecteur and the mini-player), as the protocol reports it: [positionMs] at [positionAt], the
 * position in between estimated from the time passed while it plays (renderers report it every few seconds).
 */
data class PlayerState(
    val deviceId: String,
    val protocol: Protocol,
    val item: MediaItem,
    val positionMs: Long,
    val playing: Boolean,
    /** 0..1 */
    val volume: Float,
    /** elapsedRealtime of [positionMs]. */
    val positionAt: Long,
    /** The length the TV reports, else the gallery's (0 unknown: a photo, a live stream). */
    val durationMs: Long = item.durationMs,
    /** The TV is loading or buffering. */
    val buffering: Boolean = false,
) {
    fun position(now: Long): Long =
        if (!playing || buffering) positionMs else (positionMs + (now - positionAt)).coerceAtMost(durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
}
