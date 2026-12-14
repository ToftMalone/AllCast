package com.allcast.discovery

import com.allcast.model.Device
import com.allcast.model.DeviceState
import com.allcast.model.WakeTarget

/** Where waking a TV stands (MainViewModel.wake), in memory only. */
sealed interface WakeState {
    /** The packets go out. */
    data object Sending : WakeState
    /** Sent: watching the TV's power state. */
    data object Waiting : WakeState
    /** The TV reports it is on. */
    data object Woke : WakeState
    /** Still on standby (or silent) when the watch ended. */
    data object NoAnswer : WakeState
    /** Could not send ([notSameNetwork]: the phone is not on the TV's network). */
    data class Failed(val notSameNetwork: Boolean) : WakeState
}

/**
 * Watches discovery's devices after a wake was sent to [target] (pure). The TV is found by its device id, else (its
 * id may change as its sightings come and go) by the same wake MAC (in memory, for these 40 s only), else by its
 * address. It woke when it shows as idle or busy; still on standby, unknown or gone (it may drop out of the list for a
 * moment while it starts) it is waited for, until [timeoutMs] after [startedAt]: then it did not answer.
 */
class WakeWatch(
    private val target: WakeTarget,
    private val deviceId: String,
    private val startedAt: Long,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
    /** The TV in [devices], if listed. */
    fun find(devices: List<Device>): Device? =
        devices.firstOrNull { it.id == deviceId }
            ?: devices.firstOrNull { it.wake?.mac == target.mac }
            ?: devices.firstOrNull { d -> d.endpoints.any { it.host == target.host } }

    fun update(devices: List<Device>, now: Long): WakeState {
        val d = find(devices)
        if (d != null && (d.state == DeviceState.Idle || d.state == DeviceState.Busy)) return WakeState.Woke
        return if (now - startedAt >= timeoutMs) WakeState.NoAnswer else WakeState.Waiting
    }

    companion object {
        const val TIMEOUT_MS = 40_000L
    }
}
