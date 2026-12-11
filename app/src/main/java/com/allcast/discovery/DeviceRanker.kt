package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import java.text.Collator
import java.util.Locale

/**
 * The fixed order of the devices for mirroring the screen (the only thing Allcast casts). No user-set priority,
 * nothing remembered: the same devices in the same states always come in the same order.
 *
 * 1. Devices that can mirror come first; the others follow, in the same order among themselves.
 * 2. State: idle, then unknown, then busy (casting would interrupt something), then standby.
 * 3. How well the device mirrors ([fitness]): live, low-latency mirroring (Google Cast, AirPlay's live screen) >
 *    delayed mirroring (AirPlay's HLS) > hand-off to the phone's cast panel (Miracast).
 * 4. Name, alphabetically (case and accents ignored), then id so that equal names keep a stable order.
 *
 * The « Recommandé » card is the first device ([recommended]), whatever it can do; none only when the list is empty.
 */
object DeviceRanker {
    /** 0 best. */
    fun stateLevel(state: DeviceState): Int = when (state) {
        DeviceState.Idle -> 0
        DeviceState.Unknown -> 1
        DeviceState.Busy -> 2
        DeviceState.Standby -> 3
    }

    /** How well [device] mirrors the screen: higher is better, 0 when it cannot. */
    fun fitness(device: Device): Int = device.endpoints.maxOfOrNull { e ->
        when {
            e.protocol == Protocol.Miracast -> if (Capability.Mirror in e.capabilities) 1 else 0
            Capability.Mirror in e.capabilities -> 3
            Capability.MirrorDelayed in e.capabilities -> 2
            else -> 0
        }
    } ?: 0

    fun comparator(locale: Locale = Locale.ROOT): Comparator<Device> {
        val collator = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
        return compareBy<Device> { if (fitness(it) > 0) 0 else 1 }
            .thenBy { stateLevel(it.state) }
            .thenByDescending { fitness(it) }
            .thenComparator { a, b -> collator.compare(a.name, b.name) }
            .thenBy { it.id }
    }

    fun rank(devices: List<Device>, locale: Locale = Locale.ROOT): List<Device> =
        devices.sortedWith(comparator(locale))

    /** The device of the « Recommandé » card: the top-ranked one, null only for an empty list. */
    fun recommended(devices: List<Device>, locale: Locale = Locale.ROOT): Device? =
        rank(devices, locale).firstOrNull()
}
