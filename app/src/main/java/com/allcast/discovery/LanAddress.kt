package com.allcast.discovery

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Where discovery may connect: only addresses of the local network (Android 16's local ranges, docs/research/
 * android-platform.md §6.1). A URL is fetched only when its host is such an address written as a literal: a name is
 * never resolved, so nothing is ever looked up or sent beyond the LAN.
 */
object LanAddress {
    /** RFC 1918 private ranges, link-local (169.254/16, fe80::/10), CGNAT 100.64/10, IPv6 ULA fc00::/7, loopback. */
    fun isLocal(address: InetAddress): Boolean {
        if (address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        val b = address.address
        return when (address) {
            is Inet4Address -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
            is Inet6Address -> (b[0].toInt() and 0xFE) == 0xFC
            else -> false
        }
    }

    /** The IPv4 address [host] spells (four decimal numbers), null for anything else. Never resolves a name. */
    fun parseIpv4(host: String): Inet4Address? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val v = p.toInt()
            if (v > 255) return null
            bytes[i] = v.toByte()
        }
        return InetAddress.getByAddress(bytes) as Inet4Address
    }

    /** [host] is a literal local address (IPv4, or IPv6 between brackets or not). */
    fun isLocalHost(host: String): Boolean {
        val h = host.removePrefix("[").removeSuffix("]")
        parseIpv4(h)?.let { return isLocal(it) }
        // An IPv6 literal (scope id dropped): between brackets InetAddress parses it as a literal or fails, no lookup.
        val v6 = h.substringBefore('%')
        if (':' in v6 && v6.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return runCatching { isLocal(InetAddress.getByName("[$v6]")) }.getOrDefault(false)
        }
        return false
    }

    /** An `http://` URL whose host is a literal local address. */
    fun isLocalUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        val host = uri.host ?: return false
        return isLocalHost(host)
    }

    /**
     * The address [host] spells as a literal (IPv4, or IPv6 between brackets or not, scope id dropped), null for
     * anything else. Never resolves a name.
     */
    fun parseLiteral(host: String): InetAddress? {
        val h = host.removePrefix("[").removeSuffix("]")
        parseIpv4(h)?.let { return it }
        val v6 = h.substringBefore('%')
        if (':' in v6 && v6.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return runCatching { InetAddress.getByName("[$v6]") }.getOrNull()
        }
        return null
    }
}

/**
 * The on-link prefixes of the Wi-Fi network (its `LinkProperties.linkAddresses`: address and prefix length), what
 * RFC 6762 §11 calls the local link: an mDNS response is taken only from a source inside one of them, and an address a
 * record announces only when it is inside one of them too. Empty (the network's addresses unknown): nothing is.
 */
class LinkPrefixes(prefixes: Collection<Pair<InetAddress, Int>>) {
    private val prefixes = prefixes.filter { (a, len) -> len in 0..a.address.size * 8 && !a.isLoopbackAddress }

    val isEmpty: Boolean get() = prefixes.isEmpty()

    /** [a] lies in one of the prefixes (same family), and is no loopback, unspecified or multicast address. */
    operator fun contains(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress) return false
        val b = a.address
        return prefixes.any { (p, len) -> p.address.size == b.size && samePrefix(p.address, b, len) }
    }

    private fun samePrefix(p: ByteArray, b: ByteArray, len: Int): Boolean {
        val full = len / 8
        for (i in 0 until full) if (p[i] != b[i]) return false
        val rest = len % 8
        if (rest == 0) return true
        val mask = (0xFF shl (8 - rest)) and 0xFF
        return (p[full].toInt() and mask) == (b[full].toInt() and mask)
    }

    companion object {
        val None = LinkPrefixes(emptyList())
    }
}
