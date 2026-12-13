package com.allcast.cast

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * What the phone says about itself while a session runs, which pauses or lightens it (CastController.watch):
 * - [inCall]: a call rings or runs; the picture pauses so that the dialer and the caller's name never show on the TV.
 * - [locked]: the screen went off or the lock screen is up; the picture pauses until the phone is unlocked.
 * - [thermal]: PowerManager's thermal status (THERMAL_STATUS_*); [ThermalGovernor] steps the quality down and up.
 *
 * Each flow is cold: the listeners are registered only while the session collects them. No extra permission: the call
 * is read from AudioManager's mode, not from the telephony state (READ_PHONE_STATE).
 */
interface PhoneSignals {
    val inCall: Flow<Boolean> get() = flowOf(false)
    val locked: Flow<Boolean> get() = flowOf(false)

    /** Whether the phone is locked (or its screen off) right now. */
    fun lockedNow(): Boolean = false
    val thermal: Flow<Int> get() = flowOf(ThermalGovernor.NONE)

    /** A phone that says nothing (tests, and before a session). */
    object Quiet : PhoneSignals
}

/** AudioManager modes during which a call rings or runs (MODE_RINGTONE … MODE_COMMUNICATION_REDIRECT). */
fun isCallMode(mode: Int): Boolean = mode in CALL_MODES

/** RINGTONE 1, IN_CALL 2, IN_COMMUNICATION 3, CALL_SCREENING 4, CALL_REDIRECT 5, COMMUNICATION_REDIRECT 6. */
private val CALL_MODES = 1..6

/**
 * The quality steps for the phone's heat, from the thermal status (THERMAL_STATUS_*), with hysteresis:
 * - at SEVERE or above, the quality steps down at once (step 1: fewer frames per second), then one more step
 *   (step 2: fewer lines too) if it is still that hot [stepDownMs] later;
 * - at CRITICAL or above, [critical]: the session pauses (and the quality goes to its last step, for when it resumes);
 *   it resumes as soon as the status is below CRITICAL;
 * - once it is MODERATE or below, the quality steps back up one step every [stepUpMs] the phone stays that cool. A
 *   phone that warms up again before then keeps its step (no back and forth on the status's edge).
 *
 * Pure: the controller feeds it the status ([onStatus]) and the time ([onTick] at [nextCheckAt]).
 */
class ThermalGovernor(
    private val stepDownMs: Long = 30_000,
    private val stepUpMs: Long = 60_000,
) {
    var status = NONE
        private set
    var step = 0
        private set
    val critical: Boolean get() = status >= CRITICAL

    /** When the current regime (hot, cool) began, or the last step was taken. */
    private var since = 0L

    private fun hot(status: Int) = status >= SEVERE

    fun onStatus(status: Int, now: Long) {
        val wasHot = hot(this.status)
        this.status = status
        when {
            status >= CRITICAL -> { step = MAX_STEP; since = now }
            hot(status) && !wasHot && step == 0 -> { step = 1; since = now }
            hot(status) != wasHot -> since = now
        }
    }

    fun onTick(now: Long) {
        val due = nextCheckAt() ?: return
        if (now < due) return
        if (hot(status)) step++ else step--
        since = now
    }

    /** When [onTick] may change the step, null when nothing will change until the status does. */
    fun nextCheckAt(): Long? = when {
        hot(status) -> if (!critical && step < MAX_STEP) since + stepDownMs else null
        else -> if (step > 0) since + stepUpMs else null
    }

    companion object {
        const val NONE = 0
        const val MODERATE = 2
        const val SEVERE = 3
        const val CRITICAL = 4
        const val MAX_STEP = 2
    }
}
