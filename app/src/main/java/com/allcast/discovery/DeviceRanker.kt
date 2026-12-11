package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import java.text.Collator
import java.util.Locale

/**
 * The fixed order of the devices for an action. No user-set priority, nothing remembered: the same devices in the
 * same states always come in the same order.
 *
 * 1. Devices that can do the action come first; the others follow, in the same order among themselves.
 * 2. State: idle, then unknown, then busy (casting would interrupt something), then standby.
 * 3. How well the device does the action ([fitness]):
 *    - mirroring: live, low-latency mirroring (Google Cast) > delayed mirroring (AirPlay or DLNA live stream) >
 *      hand-off to the phone's cast panel (Miracast);
 *    - playing a photo, video or song: by the protocol Allcast would use ([Device.Ranking.Media]): Google Cast >
 *      DLNA > AirPlay.
 * 4. Name, alphabetically (case and accents ignored), then id so that equal names keep a stable order.
 *
 * The « Recommandé » card is the first device ([recommended]), whatever it can do; none only when the list is empty.
 */
object DeviceRanker {
    /** What the user wants to do: mirror the screen, or play a file of one type. */
    enum class Action(val need: Capability) {
        Mirror(Capability.Mirror), Video(Capability.Video), Photo(Capability.Photo), Audio(Capability.Audio)
    }

    /** 0 best. */
    fun stateLevel(state: DeviceState): Int = when (state) {
        DeviceState.Idle -> 0
        DeviceState.Unknown -> 1
        DeviceState.Busy -> 2
        DeviceState.Standby -> 3
    }

    /** How well [device] does [action]: higher is better, 0 when it cannot. */
    fun fitness(device: Device, action: Action): Int = when (action) {
        Action.Mirror -> device.endpoints.maxOfOrNull { e ->
            when {
                e.protocol == Protocol.Miracast -> if (Capability.Mirror in e.capabilities) 1 else 0
                Capability.Mirror in e.capabilities -> 3
                Capability.MirrorDelayed in e.capabilities -> 2
                else -> 0
            }
        } ?: 0
        else -> {
            val order = Device.Ranking.Media
            val best = order.indexOfFirst { p -> device.endpoint(p)?.capabilities?.contains(action.need) == true }
            if (best < 0) 0 else order.size - best
        }
    }

    fun comparator(action: Action, locale: Locale = Locale.ROOT): Comparator<Device> {
        val collator = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
        return compareBy<Device> { if (fitness(it, action) > 0) 0 else 1 }
            .thenBy { stateLevel(it.state) }
            .thenByDescending { fitness(it, action) }
            .thenComparator { a, b -> collator.compare(a.name, b.name) }
            .thenBy { it.id }
    }

    fun rank(devices: List<Device>, action: Action = Action.Mirror, locale: Locale = Locale.ROOT): List<Device> =
        devices.sortedWith(comparator(action, locale))

    /** The device of the « Recommandé » card: the top-ranked one, null only for an empty list. */
    fun recommended(devices: List<Device>, action: Action = Action.Mirror, locale: Locale = Locale.ROOT): Device? =
        rank(devices, action, locale).firstOrNull()
}
