package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol

/** Wi-Fi Display role (`WifiP2pWfdInfo.getDeviceType()`: the values of its `DEVICE_TYPE_*` constants). */
enum class WfdRole(val value: Int) {
    Source(0), PrimarySink(1), SecondarySink(2), SourceOrPrimarySink(3);

    val isSink: Boolean get() = this != Source

    companion object {
        fun of(value: Int): WfdRole? = entries.firstOrNull { it.value == value }
    }
}

/**
 * A Wi-Fi Direct peer, copied by the Android layer from `WifiP2pDevice` (docs/research/android-platform.md §8.2,
 * beyond-lan.md §1.2). Allcast only detects Miracast screens; the system's cast panel connects them.
 */
data class MiracastPeer(
    val deviceName: String,
    /** P2P device address. */
    val deviceAddress: String,
    /** WPS type `<category>-<OUI>-<subcategory>`: `7-0050F204-1` is a display, television. */
    val primaryDeviceType: String? = null,
    /** From `getWfdInfo()`, null when the peer gave none (or the phone could not read it). */
    val wfdRole: WfdRole? = null,
    /** `WifiP2pWfdInfo.isSessionAvailable()`: the sink takes a new session now; null without WFD info. */
    val sessionAvailable: Boolean? = null,
    /** RTSP control port of the sink (usually 7236). */
    val controlPort: Int? = null,
)

object Miracast {
    private fun category(type: String?) = type?.substringBefore('-')?.trim()?.toIntOrNull()
    private fun subcategory(type: String?) = type?.substringAfterLast('-', "")?.trim()?.toIntOrNull()

    /**
     * A screen worth listing (beyond-lan.md §1.2): a WFD sink that is a display or has no WPS category, or with no WFD
     * info a display (category 7); a computer (1) only when WFD says sink; never a WFD source, a phone (10) or a
     * printer (3).
     */
    fun isScreen(p: MiracastPeer): Boolean {
        val cat = category(p.primaryDeviceType)
        if (cat == 10 || cat == 3) return false
        val role = p.wfdRole
        return when {
            role != null -> role.isSink && (cat == null || cat == 7 || cat == 1)
            else -> cat == 7
        }
    }

    fun kind(p: MiracastPeer): DeviceKind = when (category(p.primaryDeviceType)) {
        7 -> if (subcategory(p.primaryDeviceType) == 1) DeviceKind.Tv else DeviceKind.Unknown
        1 -> DeviceKind.Computer
        else -> DeviceKind.Unknown
    }

    /** As a sighting; null when [isScreen] is false or its address is unreadable. */
    fun toSighting(p: MiracastPeer): Sighting? {
        if (!isScreen(p)) return null
        val address = Macs.normalize(p.deviceAddress) ?: return null
        return Sighting(
            source = Source.Miracast,
            key = address,
            protocol = Protocol.Miracast,
            port = p.controlPort ?: 0,
            capabilities = setOf(Capability.Mirror),
            attributes = buildMap {
                put("p2pAddress", address)
                p.primaryDeviceType?.let { put("primaryDeviceType", it) }
                if (p.wfdRole == null) put("wfdUnknown", "true")
            },
            name = Names.display(p.deviceName),
            kind = kind(p),
            p2pAddress = address,
            // A sink that is off does not answer P2P discovery: one that offers a session is on and free.
            power = if (p.sessionAvailable == true) Power.On else Power.Unknown,
            activity = when (p.sessionAvailable) {
                true -> Activity.Idle
                false -> Activity.Busy
                null -> Activity.Unknown
            },
        )
    }
}
