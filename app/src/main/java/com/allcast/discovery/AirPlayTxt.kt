package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import java.util.Locale

/**
 * An AirPlay receiver as its `_airplay._tcp` TXT describes it, or as its `_raop._tcp` one does (docs/research/
 * airplay.md §1, discovery.md §2.2), or as its `GET /info` answer does ([AirPlayTxt.fromInfo], discovery.md §7 #4).
 */
data class AirPlayInfo(
    /** Instance name: the receiver's name for `_airplay`, `MAC@Name` for `_raop`. */
    val instance: String,
    val raop: Boolean,
    /** The receiver's name (for `_raop`, what follows the `@`). */
    val name: String,
    /** `deviceid` (or the hex before `@` of a `_raop` name), normalised; null on tvOS 18+, which hides it. */
    val deviceId: String?,
    /** `model` (`_airplay`) or `am` (`_raop`): `AppleTV6,2`, a TV's model. */
    val model: String?,
    /** `manufacturer` (Samsung, Philips… licensees). */
    val manufacturer: String?,
    /** `features`/`ft`: 64 bits, null when absent or unreadable. */
    val features: Long?,
    /** `sf` then `flags` (pyatv's order): status flags, null when absent. */
    val flags: Long?,
    /** `pw=true` (`_raop`) or flag 0x80: a password is asked. */
    val passwordRequired: Boolean,
    /** `acl=1`: only members of the Home may cast (not possible for Allcast). */
    val homeOnly: Boolean,
    val host: String,
    val ipv4: List<String>,
    val port: Int,
) {
    private fun feature(n: Int) = features?.let { it and (1L shl n) != 0L } ?: false
    private fun flag(mask: Long) = flags?.let { it and mask != 0L } ?: false

    /** Video by URL: AirPlay 1 `/play` (bit 0), play queue (bit 33) or video v2 (bit 49). */
    val video: Boolean get() = feature(0) || feature(33) || feature(49)

    /** `PUT /photo` (bit 1), legacy receivers only. */
    val photo: Boolean get() = feature(1)

    /** HTTP Live Streaming (bit 4): what Allcast mirrors the screen with, a few seconds late. */
    val hls: Boolean get() = feature(4)

    /** Apple's screen mirroring (bit 7). */
    val screen: Boolean get() = feature(7)

    /** Screen mirroring Allcast can do live: see [AirPlayTxt.liveScreen]. */
    val liveScreen: Boolean get() = features?.let { AirPlayTxt.liveScreen(it) } ?: false

    /** Audio (bit 9). */
    val audio: Boolean get() = feature(9)

    /** An on-screen code must be typed: PIN required (0x8) or one-time pairing (0x200). */
    val needsPin: Boolean get() = flag(0x8) || flag(0x200)

    /** Flag bit 17 (0x20000), ReceiverSessionIsActive: something already plays over AirPlay. */
    val sessionActive: Boolean get() = flag(0x20000)

    val kind: DeviceKind get() = AirPlayTxt.kind(model, manufacturer, audio && !video)

    fun capabilitySet(): Set<Capability> = buildSet {
        if (video) add(Capability.Video)
        if (video && hls) add(Capability.MirrorDelayed)
        if (liveScreen && !homeOnly && !passwordRequired) add(Capability.Mirror)
        if (photo) add(Capability.Photo)
        if (audio) add(Capability.Audio)
    }

    fun toSighting() = Sighting(
        source = if (raop) Source.Raop else Source.AirPlay,
        key = (if (raop) "raop:" else "airplay:") + instance.lowercase(Locale.ROOT),
        protocol = Protocol.AirPlay,
        host = host,
        port = port,
        ipv4 = ipv4.toSet(),
        capabilities = capabilitySet(),
        needsPin = needsPin,
        attributes = buildMap {
            deviceId?.let { put("deviceId", it) }
            features?.let { put("features", "0x" + java.lang.Long.toHexString(it)) }
            flags?.let { put("flags", "0x" + java.lang.Long.toHexString(it)) }
            if (passwordRequired) put("password", "true")
            if (homeOnly) put("homeOnly", "true")
            put(if (raop) "raopPort" else "airplayPort", port.toString())
        },
        name = Names.display(name),
        model = model,
        manufacturer = manufacturer,
        kind = kind,
        macs = setOfNotNull(deviceId),
        // Bit 17 says busy; its absence says nothing (the TV may be off, or not set the bit at all).
        activity = if (sessionActive) Activity.Busy else Activity.Unknown,
    )
}

object AirPlayTxt {
    /**
     * Whether a receiver with [features] takes the live screen (stream type 110) without FairPlay: screen mirroring
     * (bit 7), CoreUtils/HomeKit pairing (bits 38, 43, 46 or 48), and neither FairPlay SAP (bit 14) nor SAPv2.5 (bit
     * 12). Such a receiver keys the screen's frames from the pair-verify secret (docs/research/airplay.md §4.1:
     * doubletake `internal/airplay/compatibility.go` lines 75-94, `discovery.go` lines 618-620; confirmed on a TCL Roku
     * TV whose mask differs from the Philips 55OLED760's only by bit 57, doubletake issue #70). Apple TVs, which
     * advertise bit 14, want FairPlay: not for Allcast.
     */
    fun liveScreen(features: Long): Boolean {
        fun bit(n: Int) = features and (1L shl n) != 0L
        return bit(7) && (bit(38) || bit(43) || bit(46) || bit(48)) && !bit(14) && !bit(12)
    }

    /** Reads an `_airplay._tcp` or `_raop._tcp` service; null for other types. */
    fun parse(s: MdnsService): AirPlayInfo? {
        val raop = when (s.type) {
            Mdns.AirPlay -> false
            Mdns.Raop -> true
            else -> return null
        }
        val t = s.txt
        val instance = s.name
        val at = instance.indexOf('@')
        val raopMac = if (raop && at > 0) Macs.normalize(instance.substring(0, at)) else null
        val name = if (raop && at >= 0) instance.substring(at + 1) else instance
        val flags = parseHex(t.string("sf")) ?: parseHex(t.string("flags"))
        return AirPlayInfo(
            instance = instance,
            raop = raop,
            name = name,
            deviceId = Macs.normalize(t.string("deviceid")) ?: raopMac,
            model = (t.string("model") ?: t.string("am"))?.takeIf { it.isNotBlank() },
            manufacturer = t.string("manufacturer")?.takeIf { it.isNotBlank() },
            features = parseFeatures(t.string("features") ?: t.string("ft")),
            flags = flags,
            passwordRequired = t.string("pw").equals("true", ignoreCase = true) || t.string("pw") == "1" ||
                (flags?.let { it and 0x80L != 0L } ?: false),
            homeOnly = t.string("acl")?.trim() == "1",
            host = s.ipv4.firstOrNull() ?: s.addresses.first(),
            ipv4 = s.ipv4,
            port = s.port,
        )
    }

    /**
     * The answer to `GET http://<ip>:7000/info` (a binary or XML plist), read as an AirPlay receiver at [ip]; null when
     * it is not one. Its keys (openairplay spec, « /info »; pyatv `airplay/utils.py`): `deviceID` (else `macAddress`),
     * `features` (a 64-bit integer, not the TXT's two words), `statusFlags` (an integer), `name`, `model`,
     * `manufacturer`, `pw` (a boolean). What discovery uses when the TV's own mDNS answers never reach the phone: the
     * key is `airplay:info:<ip>`, so it never takes the place of an `_airplay` service of the same receiver.
     */
    fun fromInfo(ip: String, plist: Any?, port: Int = 7000): AirPlayInfo? {
        val m = plist as? Map<*, *> ?: return null
        fun str(k: String) = (m[k] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        fun num(k: String): Long? = when (val v = m[k]) {
            is Number -> v.toLong()
            is String -> parseHex(v) ?: v.toLongOrNull()
            else -> null
        }
        val features = when (val f = m["features"]) {
            is Number -> f.toLong()
            is String -> parseFeatures(f)
            else -> null
        } ?: return null
        val deviceId = Macs.normalize(str("deviceID")) ?: Macs.normalize(str("macAddress"))
        // Without an identity or a name this is not a receiver worth a card.
        if (deviceId == null && str("name") == null) return null
        val flags = num("statusFlags")
        val pw = when (val v = m["pw"]) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true) || v == "1"
            is Number -> v.toLong() != 0L
            else -> false
        }
        return AirPlayInfo(
            instance = "info:$ip",
            raop = false,
            name = str("name") ?: ip,
            deviceId = deviceId,
            model = str("model"),
            manufacturer = str("manufacturer"),
            features = features,
            flags = flags,
            passwordRequired = pw || (flags?.let { it and 0x80L != 0L } ?: false),
            homeOnly = num("acl") == 1L,
            host = ip,
            ipv4 = listOf(ip),
            port = port,
        )
    }

    /** A hex number with or without `0x` (`0x244`, `244`); null when unreadable. */
    fun parseHex(s: String?): Long? {
        val v = s?.trim()?.removePrefix("0x")?.removePrefix("0X") ?: return null
        if (v.isEmpty() || v.length > 16) return null
        return v.toULongOrNull(16)?.toLong()
    }

    /**
     * `features`: `0xLOWER,0xUPPER` = `(upper << 32) | lower`, or a single 32-bit word. Words are not always
     * zero-padded (`0x7F8AD0,0xB8BCF46`, LG), so they are read as numbers, never concatenated.
     */
    fun parseFeatures(s: String?): Long? {
        val parts = s?.split(',')?.map { it.trim() } ?: return null
        val lower = parseHex(parts.getOrNull(0)) ?: return null
        if (lower > 0xFFFFFFFFL) return null
        if (parts.size == 1) return lower
        if (parts.size != 2) return null
        val upper = parseHex(parts[1])?.takeIf { it <= 0xFFFFFFFFL } ?: return null
        return (upper shl 32) or lower
    }

    /** What the receiver is, from its model and maker. */
    fun kind(model: String?, manufacturer: String?, audioOnly: Boolean): DeviceKind {
        val m = model?.lowercase(Locale.ROOT) ?: ""
        val maker = manufacturer?.lowercase(Locale.ROOT) ?: ""
        return when {
            m.startsWith("appletv") -> DeviceKind.SetTopBox
            m.startsWith("audioaccessory") || m.startsWith("airport") || m.contains("homepod") -> DeviceKind.Speaker
            m.startsWith("mac") || m.startsWith("imac") -> DeviceKind.Computer
            listOf("samsung", "lg", "philips", "sony", "tcl", "hisense", "vizio", "panasonic", "toshiba", "sharp")
                .any { maker.startsWith(it) } -> DeviceKind.Tv
            Regex("\\btv\\b").containsMatchIn(m) -> DeviceKind.Tv
            audioOnly -> DeviceKind.Speaker
            else -> DeviceKind.Unknown
        }
    }
}
