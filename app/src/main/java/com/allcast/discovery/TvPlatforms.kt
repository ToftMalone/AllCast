package com.allcast.discovery

import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.model.TvPlatform
import java.util.Locale

/**
 * What a Miracast TV's own LAN announcement tells about it (docs/research/beyond-lan.md §1.2), read without driving
 * the TV: a Roku's `GET :8060/query/device-info` (ECP, no setting needed on the Roku), an LG or Panasonic TV's UPnP
 * description (the LOCATION of its SSDP reply, [Ssdp]), a Fire TV's `_amzn-wplay._tcp` mDNS record. Each becomes a
 * [Sighting] whose Miracast endpoint has no capability: the TV is listed and the Miracast page says what to open on it;
 * the endpoint takes [com.allcast.model.Capability.Mirror] only from the Wi-Fi Direct peer, once the scan sees the
 * receiver listen (DeviceMerger joins them).
 *
 * The field names of the Roku's device-info and of the Fire TV's TXT record come from public documentation and
 * community captures, not from a capture of the owner's devices: every field is optional, and what cannot be read
 * leaves the TV listed under its family's name, never guessed.
 */
object TvPlatforms {
    /** Largest description read (a UPnP description or device-info is a few kB). */
    const val MAX_BODY = 64 * 1024

    /** What one LAN announcement and its description say. */
    data class Info(
        val name: String? = null,
        val model: String? = null,
        val manufacturer: String? = null,
        val macs: Set<String> = emptySet(),
        val kind: DeviceKind = DeviceKind.Unknown,
        val power: Power = Power.Unknown,
    )

    /** The name a family's TV is listed under when its own name could not be read (a brand, never translated). */
    fun fallbackModel(platform: TvPlatform): String = when (platform) {
        TvPlatform.Roku -> "Roku"
        TvPlatform.FireTv -> "Fire TV"
        TvPlatform.WebOs -> "LG webOS TV"
        TvPlatform.Panasonic -> "Panasonic TV"
    }

    /** The URL whose body describes the TV of an SSDP [reply]: a Roku's device-info, else the LOCATION itself. */
    fun describeUrl(reply: Ssdp.Reply): String = when (reply.target) {
        Ssdp.Target.Roku -> "http://${reply.ip}:${Ssdp.ROKU_PORT}/query/device-info"
        else -> reply.location
    }

    /** Reads the body of [describeUrl] for [target]; null when it is not what the family answers. */
    fun parse(target: Ssdp.Target, body: String): Info? = when (target) {
        Ssdp.Target.Roku -> roku(body)
        Ssdp.Target.WebOs, Ssdp.Target.Panasonic -> upnp(body, target)
    }

    /**
     * A Roku's `/query/device-info` (ECP): `<device-info>` with `user-device-name`, `friendly-device-name` or
     * `default-device-name`, `friendly-model-name` or `model-name`, `vendor-name` (the maker of a Roku TV), `is-tv`,
     * `wifi-mac`, `ethernet-mac` and `power-mode` (`PowerOn`; `DisplayOff` is a Roku TV on standby).
     */
    fun roku(body: String): Info? {
        if (body.length > MAX_BODY) return null
        val root = MiniXml.parse(body)?.takeIf { it.name == "device-info" } ?: return null
        fun field(name: String) = root.children.firstOrNull { it.name == name }?.text?.let(::clean)
        val tv = field("is-tv")?.equals("true", ignoreCase = true) == true
        return Info(
            name = field("user-device-name") ?: field("friendly-device-name") ?: field("default-device-name"),
            model = field("friendly-model-name") ?: field("model-name"),
            manufacturer = field("vendor-name"),
            macs = setOfNotNull(Macs.normalize(field("wifi-mac")), Macs.normalize(field("ethernet-mac"))),
            kind = if (tv) DeviceKind.Tv else DeviceKind.SetTopBox,
            power = when (field("power-mode")?.lowercase(Locale.ROOT)) {
                "poweron" -> Power.On
                "displayoff" -> Power.Standby
                else -> Power.Unknown
            },
        )
    }

    /** A leading `[LG] ` or `[TV] ` in a friendly name. */
    private val brandPrefix = Regex("^\\s*\\[(LG|TV)]\\s*", RegexOption.IGNORE_CASE)

    /**
     * A UPnP device description (`<root><device>` with `friendlyName`, `manufacturer`, `modelName`): an LG webOS or a
     * Panasonic VIERA TV. Null when it is no description, or when its maker says it is not that family's (a reply that
     * borrowed the search target).
     */
    fun upnp(body: String, target: Ssdp.Target): Info? {
        if (body.length > MAX_BODY) return null
        val root = MiniXml.parse(body)?.takeIf { it.name == "root" } ?: return null
        val device = root.children.firstOrNull { it.name == "device" } ?: return null
        fun field(name: String) = device.children.firstOrNull { it.name == name }?.text?.let(::clean)
        val maker = field("manufacturer")
        val brand = when (target) {
            Ssdp.Target.WebOs -> "lg"
            Ssdp.Target.Panasonic -> "panasonic"
            Ssdp.Target.Roku -> return null
        }
        if (maker != null && brand !in maker.lowercase(Locale.ROOT)) return null
        return Info(
            name = field("friendlyName")?.replace(brandPrefix, "")?.let(::clean),
            model = field("modelName"),
            manufacturer = maker,
            kind = DeviceKind.Tv,
        )
    }

    /** « Fire TV » in a name, or an Amazon Fire TV model code (`AFTMM`, `AFTKA`…). */
    private val fireTvHint = Regex("fire\\s*tv|^aft[a-z0-9]{1,8}$", RegexOption.IGNORE_CASE)

    /** An instance name that is an identifier, not a name (`amzn.dmgr:…`, a long hex string). */
    private val idLike = Regex("^amzn\\.|^[0-9a-f:-]{16,}$", RegexOption.IGNORE_CASE)

    /** What [fireTv] made of a `_amzn-wplay` service: a [sighting], or none and why (for the technical journal). */
    data class FireTvRead(val sighting: Sighting?, val why: String)

    /**
     * A `_amzn-wplay._tcp` service (Amazon's WhisperPlay). Fire tablets and Echo devices may announce it too, so a
     * service is taken only when its instance name or TXT says « Fire TV » or gives a Fire TV model code (`AFT…`); a
     * Fire TV renamed with neither is left to Wi-Fi Direct. The TXT key `n` (its name, as community captures show
     * it) is read when present. Needs an IPv4 address.
     */
    fun fireTv(s: MdnsService): FireTvRead {
        if (s.type != Mdns.FireTv) return FireTvRead(null, "not a Fire TV service")
        val ip = s.ipv4.firstOrNull { it.isIpv4() } ?: return FireTvRead(null, "Fire TV service without an IPv4 address")
        val txt = s.txt.toMap()
        val texts = listOfNotNull(s.name) + txt.values.filterNotNull().map { it.take(80) }
        if (texts.none { fireTvHint.containsMatchIn(it.trim()) }) return FireTvRead(null, "Amazon service with no Fire TV name or model, left out")
        val name = listOfNotNull(txt.entries.firstOrNull { it.key.equals("n", ignoreCase = true) }?.value, s.name)
            .map(::clean).firstOrNull { it != null && !idLike.containsMatchIn(it) }
        return FireTvRead(
            Sighting(
                source = Source.FireTv,
                key = ip,
                protocol = Protocol.Miracast,
                host = ip,
                name = name,
                model = fallbackModel(TvPlatform.FireTv),
                manufacturer = "Amazon",
                kind = DeviceKind.Unknown,
                platform = TvPlatform.FireTv,
            ),
            "Fire TV taken",
        )
    }

    /** The sighting of an SSDP [reply] and what its description said ([info], null when not read). */
    fun sighting(reply: Ssdp.Reply, info: Info?): Sighting {
        val platform = reply.target.platform
        return Sighting(
            source = when (reply.target) {
                Ssdp.Target.Roku -> Source.Roku
                Ssdp.Target.WebOs -> Source.WebOs
                Ssdp.Target.Panasonic -> Source.Panasonic
            },
            key = reply.ip,
            protocol = Protocol.Miracast,
            host = reply.ip,
            name = info?.name,
            model = info?.model ?: fallbackModel(platform),
            manufacturer = info?.manufacturer,
            kind = info?.kind ?: if (platform == TvPlatform.Roku) DeviceKind.Unknown else DeviceKind.Tv,
            macs = info?.macs.orEmpty(),
            power = info?.power ?: Power.Unknown,
            platform = platform,
        )
    }

    /** Trimmed, control characters out, at most 80 characters; null when nothing is left. */
    private fun clean(s: String?): String? =
        s?.filter { !it.isISOControl() }?.trim()?.take(80)?.trim()?.takeIf { it.isNotEmpty() }
}
