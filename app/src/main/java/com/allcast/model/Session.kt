package com.allcast.model

/** What the phone sends to the TV. */
enum class ScreenSource { WholeScreen, SingleApp }

enum class SessionStatus { Live, Paused, Lost, Protected }

/** Live figures of a mirroring session (Infos techniques). */
data class SessionStats(
    val resolutionLines: Int,
    val fps: Int,
    val bitrateMbps: Double,
    val latencyMs: Int,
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
) {
    fun position(now: Long): Long =
        if (!playing) positionMs else (positionMs + (now - positionAt)).coerceAtMost(item.durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE)
}
