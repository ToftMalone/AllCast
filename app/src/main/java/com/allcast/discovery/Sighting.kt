package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import java.text.Normalizer
import java.util.Locale

/** Where a [Sighting] comes from. Its order is the order of trust for names and kinds (see [DeviceMerger]). */
enum class Source { GoogleCast, Samsung, AirPlay, Raop, Miracast }

/** Power of a device as one source reports it. Only Samsung's `PowerState`, Cast's `isStandBy` and Miracast say it. */
enum class Power { On, Standby, Unknown }

/** Whether something already plays on the device, as one source reports it. */
enum class Activity { Idle, Busy, Unknown }

/**
 * One device as one source sees it: a Cast receiver, an AirPlay or RAOP service, a Samsung TV's REST answer or a
 * Wi-Fi Direct peer. [DeviceMerger] turns sightings into devices, one per physical screen.
 */
data class Sighting(
    val source: Source,
    /** Identifier within the source (Cast `id`, AirPlay instance, Samsung IP, P2P address). */
    val key: String,
    /** The protocol Allcast reaches it with; null for Samsung's REST answer, which only describes the TV. */
    val protocol: Protocol?,
    /** Address to reach it at: an IPv4 address when there is one, else IPv6; empty for a Wi-Fi Direct peer. */
    val host: String = "",
    val port: Int = 0,
    /** Its IPv4 addresses (merge keys). */
    val ipv4: Set<String> = setOfNotNull(host.takeIf { it.isIpv4() }),
    val capabilities: Set<Capability> = emptySet(),
    val needsPin: Boolean = false,
    val attributes: Map<String, String> = emptyMap(),
    /** Name as the source gives it, `[TV] ` prefix already removed. */
    val name: String? = null,
    val model: String? = null,
    val manufacturer: String? = null,
    val kind: DeviceKind = DeviceKind.Unknown,
    /** MAC addresses of the device on the local network that the source publishes, normalised ([Macs.normalize]). */
    val macs: Set<String> = emptySet(),
    /** Wi-Fi Direct device address (Miracast peers only), normalised. */
    val p2pAddress: String? = null,
    val power: Power = Power.Unknown,
    val activity: Activity = Activity.Unknown,
    /** What plays when [activity] is busy, as the device names it (Cast `rs`: « YouTube »). */
    val activityText: String? = null,
    /**
     * A MAC that Wake-on-LAN can wake the device by (Samsung's `wifiMac` on a set on Wi-Fi, a universally administered
     * AirPlay device ID), normalised; in memory only ([DeviceMerger] picks one for a Samsung TV on standby).
     */
    val wakeMac: String? = null,
)

internal fun String.isIpv4(): Boolean {
    val parts = split('.')
    return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it.isDigit() } && p.toInt() <= 255 }
}

/** MAC addresses as protocols publish them. */
object Macs {
    /**
     * `AA:BB:CC:DD:EE:FF` from `aa:bb:cc:dd:ee:ff`, `AA-BB-…`, `AABBCCDDEEFF`; null for anything else and for the
     * all-zero and broadcast addresses.
     */
    fun normalize(s: String?): String? {
        val hex = s?.trim()?.replace(":", "")?.replace("-", "")?.replace(".", "")?.uppercase(Locale.ROOT) ?: return null
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'A'..'F' }) return null
        if (hex == "000000000000" || hex == "FFFFFFFFFFFF") return null
        return hex.chunked(2).joinToString(":")
    }

    private fun octets(mac: String) = mac.split(':').map { it.toInt(16) }

    private fun format(o: List<Int>) = o.joinToString(":") { "%02X".format(it) }

    /**
     * A universally administered unicast address (first octet: bit 0x02 clear, bit 0x01 clear): a real network card's,
     * as Wake-on-LAN needs; a randomised or derived ID sets 0x02.
     */
    fun isUniversal(mac: String): Boolean {
        val first = normalize(mac)?.substring(0, 2)?.toIntOrNull(16) ?: return false
        return first and 0x02 == 0 && first and 0x01 == 0
    }

    /** The address with the locally-administered bit (0x02 of the first octet) flipped. */
    fun toggleLocal(mac: String): String = octets(mac).toMutableList().also { it[0] = it[0] xor 0x02 }.let(::format)

    /** Same address, or the same with only the locally-administered bit flipped: how many TVs derive their P2P address. */
    fun sameOrLocal(p2p: String, lan: String) = p2p == lan || p2p == toggleLocal(lan)

    /**
     * The first five octets equal (locally-administered bit ignored) and the last ones 1 or 2 apart: another
     * derivation of P2P addresses, only a clue (needs the names to match too).
     */
    fun nearby(p2p: String, lan: String, maxDiff: Int = 2): Boolean {
        val a = octets(p2p)
        val b = octets(lan)
        if (a[0] or 0x02 != b[0] or 0x02 || a.subList(1, 5) != b.subList(1, 5)) return false
        return kotlin.math.abs(a[5] - b[5]) in 1..maxDiff
    }
}

/** Device names as protocols publish them. */
object Names {
    private val tvPrefix = Regex("^\\s*\\[TV]\\s*", RegexOption.IGNORE_CASE)

    /** For display: Samsung's `[TV] ` prefix removed, spaces trimmed; null when nothing is left. */
    fun display(s: String?): String? = s?.replace(tvPrefix, "")?.trim()?.takeIf { it.isNotEmpty() }

    /** For comparing: [display], accents removed, case folded, only letters and digits kept. */
    fun normalize(s: String?): String {
        val d = display(s) ?: return ""
        return Normalizer.normalize(d, Normalizer.Form.NFD).filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)
    }
}
