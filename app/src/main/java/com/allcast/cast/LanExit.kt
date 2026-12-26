package com.allcast.cast

import com.allcast.discovery.LanAddress
import com.allcast.discovery.LanSockets
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * The exit point of « nothing leaves the local network »: a connection to a device opens only when its address is
 * on the phone's Wi-Fi. Discovery's addresses come from unauthenticated mDNS records, so whatever it lists is checked
 * again here, right before any socket reaches it (the protocols' TLS, UDP and HTTP sockets all go to that address).
 *
 * Refused: a name (never resolved: no DNS lookup leaves the phone), loopback, the unspecified address, multicast, an
 * address of the phone itself (on any of its interfaces), and anything that is neither on the Wi-Fi's on-link prefixes
 * (IPv6 link-local fe80::/10 always is) nor a local address (private, link-local, CGNAT, ULA: a TV on another subnet
 * of the home network, behind an mDNS gateway). A public address never passes. The same holds for a TV connected to the
 * phone's own hotspot ([HotspotCastNetwork]): its private IPv4 prefix is the on-link one then.
 */
object LanExit {
    /** Why no connection may open to [host] through [network], or null when it may. [phone]: the phone's address. */
    fun refusal(host: String, network: CastNetwork?, phone: String?): CastError? {
        val a = literal(host) ?: return CastError.NotOnLan("$host is not an address")
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress) return CastError.NotOnLan("$host is not a device's address")
        val own = network?.linkAddresses.orEmpty().map { it.first } + listOfNotNull(phone?.let(::literal))
        if (own.any { it == a } || mine(a)) return CastError.NotOnLan("$host is the phone itself")
        val prefixes = network?.linkAddresses.orEmpty()
        val onLink = a.isLinkLocalAddress && a is Inet6Address || prefixes.any { (p, len) -> samePrefix(p, len, a) }
        // Off the Wi-Fi's own subnet, a local address still is the local network (a TV on an IoT VLAN, relayed by an
        // mDNS gateway); a public one never is.
        return if (onLink || LanAddress.isLocal(a)) null else CastError.NotOnLan("$host is not on the local network")
    }

    /**
     * Whether [a] belongs to one of the phone's interfaces, any of them (a VPN's, the hotspot's, the cellular CLAT's):
     * another app listening there would receive the cast. Reads the interfaces' addresses, never looks a name up.
     */
    internal var mine: (InetAddress) -> Boolean = { a -> LanSockets.isLocalAddress(a) }

    /** [host] as an IPv4 or IPv6 literal (brackets and scope id dropped), never resolved; null for a name. */
    internal fun literal(host: String): InetAddress? {
        val h = host.removePrefix("[").removeSuffix("]")
        LanAddress.parseIpv4(h)?.let { return it }
        val v6 = h.substringBefore('%')
        if (':' !in v6 || !v6.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
        // Brackets make InetAddress parse a literal or fail, never look a name up.
        return runCatching { InetAddress.getByName("[$v6]") }.getOrNull()
    }

    private fun samePrefix(p: InetAddress, len: Int, a: InetAddress): Boolean {
        if ((p is Inet4Address) != (a is Inet4Address)) return false
        val x = p.address
        val y = a.address
        if (len !in 1..x.size * 8) return false
        val full = len / 8
        for (i in 0 until full) if (x[i] != y[i]) return false
        val rest = len % 8
        if (rest == 0) return true
        val mask = (0xFF shl (8 - rest)) and 0xFF
        return (x[full].toInt() and mask) == (y[full].toInt() and mask)
    }
}
