package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import java.util.Locale

/** Wi-Fi Display role (`WifiP2pWfdInfo.getDeviceType()`: the values of its `DEVICE_TYPE_*` constants). */
enum class WfdRole(val value: Int) {
    Source(0), PrimarySink(1), SecondarySink(2), SourceOrPrimarySink(3);

    /** A sink that shows a picture (a secondary sink is a coupled speaker, never listed). */
    val isPrimarySink: Boolean get() = this == PrimarySink || this == SourceOrPrimarySink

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
    /**
     * The peer gave WFD info whose « enabled » bit is off: Allcast treats it as no WFD info ([wfdRole] null), as
     * Android's own WifiDisplayController does; kept for the technical journal.
     */
    val wfdDisabled: Boolean = false,
)

/** Whether a peer is listed as a Miracast screen ([listed]) and why ([reason], for the technical journal). */
data class MiracastVerdict(val listed: Boolean, val reason: String)

object Miracast {
    private fun category(type: String?) = type?.substringBefore('-')?.trim()?.toIntOrNull()
    private fun subcategory(type: String?) = type?.substringAfterLast('-', "")?.trim()?.toIntOrNull()
    /** The OUI of the WPS type: Windows receivers (and most likely the Xbox's Wireless Display app) use 0050F200. */
    private fun oui(type: String?) = type?.split('-')?.getOrNull(1)?.trim()?.uppercase()

    /** WPS categories that are never a screen, even when they say WFD sink: input, printer, camera, storage, network. */
    private val notDisplays = mapOf(2 to "input device", 3 to "printer", 4 to "camera", 5 to "storage", 6 to "network infrastructure")

    /** « TV » as a word in a peer's name (« Fire TV Stick »). */
    private val tvWord = Regex("\\btv\\b")

    /** Is a Miracast screen ([verdict]). */
    fun isScreen(p: MiracastPeer): Boolean = verdict(p).listed

    /**
     * A screen worth listing (beyond-lan.md §1.2), from its WFD role first, as Android's WifiDisplayController does
     * (it ignores the WPS category): a WFD primary sink (or source-or-primary-sink) is a screen whatever its category
     * — display (7), media box or dongle (8), game console (9, the Xbox), computer (1, 7-0050F200-0 for Windows and
     * the Xbox's Wireless Display app), Android-based TV stick (10, Fire TV) — except categories that are never one
     * ([notDisplays]) and a phone (10) that is also a source (a phone, not a receiver). Never a WFD source or a
     * secondary sink. With no WFD info (a third-party app cannot turn WFD on, so some sinks leave it out): a display
     * (7), a set-top box or media extender (8-x-4/5) or a game console (9); nothing else.
     */
    fun verdict(p: MiracastPeer): MiracastVerdict {
        val type = p.primaryDeviceType
        val cat = category(type)
        val sub = subcategory(type)
        val role = p.wfdRole
        fun no(why: String) = MiracastVerdict(false, why)
        fun yes(why: String) = MiracastVerdict(true, why)
        if (role != null) {
            if (role == WfdRole.Source) return no("WFD source")
            if (role == WfdRole.SecondarySink) return no("WFD secondary sink (speaker)")
            notDisplays[cat]?.let { return no("WPS category $cat ($it)") }
            if (cat == 10 && role != WfdRole.PrimarySink) return no("phone (category 10) that is also a WFD source")
            return yes("WFD primary sink")
        }
        val why = if (p.wfdDisabled) "WFD info disabled" else "no WFD info"
        return when {
            cat == 7 -> yes("$why, display (category 7)")
            cat == 8 && (sub == 4 || sub == 5) -> yes("$why, media box (category 8-$sub)")
            cat == 9 -> yes("$why, game console (category 9)")
            cat == null -> no("$why, no WPS category")
            else -> no("$why, WPS category $cat not a screen")
        }
    }

    fun kind(p: MiracastPeer): DeviceKind {
        val type = p.primaryDeviceType
        val sub = subcategory(type)
        val name = p.deviceName.lowercase(Locale.ROOT)
        return when (category(type)) {
            7 -> when {
                sub == 1 -> DeviceKind.Tv
                // Windows' receivers say 7-0050F200-0: the Xbox app (« Xbox… » unless renamed), else a PC.
                oui(type) == "0050F200" -> if ("xbox" in name) DeviceKind.SetTopBox else DeviceKind.Computer
                else -> DeviceKind.Unknown
            }
            8 -> when (sub) {
                4 -> DeviceKind.SetTopBox
                5 -> DeviceKind.Dongle
                else -> DeviceKind.Unknown
            }
            // A game console sits by the TV like a set-top box (« la console »: feminine as « la box »).
            9 -> DeviceKind.SetTopBox
            1 -> if ("xbox" in name) DeviceKind.SetTopBox else DeviceKind.Computer
            10 -> if (tvWord.containsMatchIn(name)) DeviceKind.Tv else DeviceKind.Unknown
            else -> if ("xbox" in name) DeviceKind.SetTopBox else DeviceKind.Unknown
        }
    }

    /** What the technical journal says of a peer: its WPS type, WFD role, session, port and address. */
    fun describe(p: MiracastPeer): String = buildString {
        append("type ").append(p.primaryDeviceType ?: "none")
        append(", wfd ")
        when {
            p.wfdRole != null -> append(p.wfdRole.name)
            p.wfdDisabled -> append("disabled")
            else -> append("none")
        }
        p.sessionAvailable?.let { append(if (it) ", available" else ", not available") }
        p.controlPort?.let { append(", port ").append(it) }
        append(", address ").append(p.deviceAddress.ifBlank { "none" })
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
