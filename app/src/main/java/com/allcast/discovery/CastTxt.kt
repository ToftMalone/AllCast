package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import java.util.Locale

/**
 * A Google Cast receiver as its `_googlecast._tcp` TXT describes it (Open Screen `receiver_info.h`; docs/research/
 * discovery.md §2.1).
 */
data class CastInfo(
    /** `id`: the receiver's unique id, 32 hex digits. */
    val id: String,
    /** `fn`: the name its owner gave it. */
    val friendlyName: String?,
    /** `md`: model (`Chromecast`, `Google Cast Group`, a TV's model). */
    val model: String?,
    /** `ca`: capability bits; null when absent. */
    val capabilities: Int?,
    /** `st`: 0 idle, 1 an app runs; null when absent. */
    val status: Int?,
    /** `rs`: the running app's name (« YouTube »), null when none. */
    val runningApp: String?,
    /** `ve`: protocol version. */
    val version: String?,
    val host: String,
    val ipv4: List<String>,
    val port: Int,
) {
    private fun bit(n: Int) = capabilities?.let { it and (1 shl n) != 0 }

    /** Video output (bit 0). Assumed when `ca` is absent. */
    val videoOut: Boolean get() = bit(0) ?: true

    /** Audio output (bit 2). Assumed when `ca` is absent. */
    val audioOut: Boolean get() = bit(2) ?: true

    /**
     * A multizone group: `ca` bit 5, model `Google Cast Group`, or a port other than 8009 (pychromecast). A group is
     * never a device: it lives on its leader's address and plays only audio.
     */
    val isGroup: Boolean
        get() = port != CastTxt.PORT || bit(5) == true || model.equals("Google Cast Group", ignoreCase = true)

    val activity: Activity
        get() = when {
            status == 1 || !runningApp.isNullOrBlank() -> Activity.Busy
            status == 0 -> Activity.Idle
            else -> Activity.Unknown
        }

    val kind: DeviceKind get() = CastTxt.kind(model, videoOut)

    fun capabilitySet(): Set<Capability> = buildSet {
        if (videoOut) addAll(listOf(Capability.Mirror, Capability.Video, Capability.Photo))
        if (audioOut) add(Capability.Audio)
    }

    /** As a sighting; null for a group (never listed). */
    fun toSighting(): Sighting? = if (isGroup) null else Sighting(
        source = Source.GoogleCast,
        key = id,
        protocol = Protocol.GoogleCast,
        host = host,
        port = port,
        ipv4 = ipv4.toSet(),
        capabilities = capabilitySet(),
        attributes = buildMap {
            put("castId", id)
            model?.let { put("model", it) }
            version?.let { put("version", it) }
        },
        name = Names.display(friendlyName),
        model = model,
        kind = kind,
        activity = activity,
        activityText = runningApp?.takeIf { it.isNotBlank() },
    )
}

/** The Cast state a CASTV2 `RECEIVER_STATUS` reports (fed by the protocol layer when it connects). */
data class CastReceiverStatus(
    /** `isStandBy`: the display is off (CEC); null when absent, which means unknown, never standby. */
    val standBy: Boolean?,
    /** An app other than the idle screen (Backdrop) runs; false when `applications` is empty. */
    val appRunning: Boolean,
    val appName: String? = null,
)

object CastTxt {
    const val PORT = 8009

    /** Reads a `_googlecast._tcp` service; null when it is not one or has no `id`. */
    fun parse(s: MdnsService): CastInfo? {
        if (s.type != Mdns.GoogleCast) return null
        val t = s.txt
        val id = t.string("id")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return CastInfo(
            id = id,
            friendlyName = t.string("fn"),
            model = t.string("md")?.takeIf { it.isNotBlank() },
            capabilities = t.string("ca")?.trim()?.toIntOrNull(),
            status = t.string("st")?.trim()?.toIntOrNull(),
            runningApp = t.string("rs")?.takeIf { it.isNotBlank() },
            version = t.string("ve"),
            host = s.ipv4.firstOrNull() ?: s.addresses.first(),
            ipv4 = s.ipv4,
            port = s.port,
        )
    }

    /**
     * What the receiver is, from its model: a Chromecast is a dongle, a Google TV Streamer, Shield or Freebox Player a
     * set-top box, a TV model a TV, a receiver with no video output a speaker.
     */
    fun kind(model: String?, videoOut: Boolean = true): DeviceKind {
        if (!videoOut) return DeviceKind.Speaker
        val m = model?.lowercase(Locale.ROOT) ?: return DeviceKind.Unknown
        return when {
            "chromecast" in m -> DeviceKind.Dongle
            listOf("freebox", "shield", "streamer", "mibox", "mi box", "box", "player", "fire tv stick").any { it in m } -> DeviceKind.SetTopBox
            listOf("nest audio", "nest mini", "google home", "speaker").any { it in m } -> DeviceKind.Speaker
            Regex("\\btv\\b|bravia|oled|qled|smart ?tv").containsMatchIn(m) -> DeviceKind.Tv
            else -> DeviceKind.Unknown
        }
    }
}
