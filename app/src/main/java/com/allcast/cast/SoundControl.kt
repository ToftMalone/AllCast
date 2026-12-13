package com.allcast.cast

import com.allcast.model.SyncApply
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The TV's volume as a protocol reports it: [level] from 0 to 1 (as Google Cast's receiver volume), [muted] when the
 * TV's sound is off.
 */
data class TvVolume(val level: Double, val muted: Boolean = false) {
    /** The step the phone's volume keys show ([RemoteVolume.STEPS] of them); a muted TV is at 0. */
    val steps: Int get() = if (muted) 0 else RemoteVolume.toSteps(level)

    fun describe(): String = if (muted) "muted" else "${(level * 100).roundToInt()} %"
}

/**
 * How the phone's volume keys map to the TV's volume while a cast carries the sound (as Google Cast does): the keys
 * move the TV by one of [STEPS] steps, which each protocol turns into its own scale.
 * - Google Cast: the receiver's level, 0 to 1 (`SET_VOLUME` on `urn:x-cast:com.google.cast.receiver`).
 * - AirPlay: `SET_PARAMETER volume: X` in dB, −30 (quietest) to 0 (loudest), −144 for silence: the scale Apple's
 *   senders use, the slider's fraction mapped linearly onto −30..0 dB, its bottom onto −144.
 */
object RemoteVolume {
    /** Steps of the phone's volume keys over the TV's whole range (Google Cast senders step 0.05). */
    const val STEPS = 20

    const val AIRPLAY_MIN_DB = -30.0
    const val AIRPLAY_MAX_DB = 0.0
    const val AIRPLAY_MUTED_DB = -144.0

    fun toSteps(level: Double): Int = (level.coerceIn(0.0, 1.0) * STEPS).roundToInt().coerceIn(0, STEPS)

    fun fromSteps(steps: Int): Double = steps.coerceIn(0, STEPS).toDouble() / STEPS

    /** One key press ([direction] −1, 0 or 1, as Android gives it) from [current]: the new step. */
    fun step(current: Int, direction: Int): Int = (current + direction.coerceIn(-1, 1)).coerceIn(0, STEPS)

    /** The AirPlay volume (dB) for [level]: 0 is silence (−144 dB), the rest −30..0 dB. */
    fun airPlayDb(level: Double): Double {
        val l = level.coerceIn(0.0, 1.0)
        return if (l <= 0.0) AIRPLAY_MUTED_DB else AIRPLAY_MIN_DB + (AIRPLAY_MAX_DB - AIRPLAY_MIN_DB) * l
    }

    /** What an AirPlay volume (dB, as `GET_PARAMETER` answers or as sent) is on the keys' scale. */
    fun airPlayVolume(db: Double): TvVolume = when {
        db.isNaN() -> TvVolume(0.0, muted = true)
        db <= AIRPLAY_MUTED_DB + 1 -> TvVolume(0.0, muted = true)
        db <= AIRPLAY_MIN_DB -> TvVolume(0.0)
        db >= AIRPLAY_MAX_DB -> TvVolume(1.0)
        else -> TvVolume((db - AIRPLAY_MIN_DB) / (AIRPLAY_MAX_DB - AIRPLAY_MIN_DB))
    }

    fun db(db: Double): String = String.format(Locale.ROOT, "%.1f dB", db)
}

/**
 * « Synchro du son »: the sound moved against the picture on the TV, from −300 ms (sooner) to +300 ms (later), by
 * 20 ms. Positive delays the sound, negative delays the picture (the only way to make the sound come sooner than it
 * is sent).
 *
 * The picture's delay is set when the stream starts ([videoDelayMs], the share of a negative offset); the sound's
 * moves live ([plan]): never below zero, so that no sound is stamped earlier than it was captured (a receiver would
 * then get it too late to play). An offset that needs more picture delay than the stream started with is applied as
 * far as it goes, and fully at the next (re)connection.
 */
object SoundSync {
    const val MIN_MS = -300
    const val MAX_MS = 300
    const val STEP_MS = 20

    /** [ms] on the setting's scale: a multiple of [STEP_MS] within [MIN_MS]..[MAX_MS]. */
    fun clamp(ms: Int): Int {
        val c = ms.coerceIn(MIN_MS, MAX_MS)
        return Math.round(c / STEP_MS.toFloat()) * STEP_MS
    }

    /** The picture's delay for a stream that starts with [offsetMs]. */
    fun videoDelayMs(offsetMs: Int): Int = maxOf(0, -clamp(offsetMs))

    /** What a stream started with [videoDelayMs] does for [offsetMs]: the sound's delay, and whether that is exact. */
    data class Plan(val videoDelayMs: Int, val audioDelayMs: Int, val exact: Boolean)

    fun plan(offsetMs: Int, videoDelayMs: Int): Plan {
        val want = clamp(offsetMs) + videoDelayMs
        return Plan(videoDelayMs, maxOf(0, want), want >= 0)
    }

    /** « +120 ms », « −40 ms », « 0 ms » (a true minus). */
    fun label(ms: Int): String = when {
        ms > 0 -> "+$ms ms"
        ms < 0 -> "−${-ms} ms"
        else -> "0 ms"
    }
}
