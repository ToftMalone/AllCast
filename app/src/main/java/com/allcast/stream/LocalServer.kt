package com.allcast.stream

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.allcast.discovery.Hotspot
import java.net.Inet4Address
import java.net.InetAddress

/**
 * The phone's one HTTP server (docs/cast-core.md §4), shared by every session: started on the first [lease], bound to
 * the Wi-Fi IPv4 address only (never all interfaces, never mobile data; the phone's address on its own hotspot for a TV
 * connected to it), on [preferredPort] when free else on a port the system picks; stopped once the last lease is closed.
 * A new Wi-Fi address (another network) starts a new server for the next lease.
 *
 * The address is the one on the TV's own subnet when the phone has several Wi-Fi or Ethernet networks (a TV can only
 * fetch from the address the URL names), else the default network's, else the first. The hotspot's address serves the TVs
 * on its own subnet only.
 */
class LocalServer(private val context: Context, private val preferredPort: Int = DEFAULT_PORT) {
    private var server: HttpServer? = null

    /**
     * A lease, or null off Wi-Fi or when no port could be bound. [peer]: the IPv4 literal of the device that will fetch
     * from it, to pick the address on its subnet; the lease then answers that address only (HttpServer.lease).
     */
    @Synchronized
    fun lease(peer: String? = null): HttpLease? {
        val all = candidates(context)
        val peerAddress = peer?.let(::ipv4Literal)
        val address = pick(all, peerAddress) ?: return null
        var s = server
        // Another address: the phone moved to another network (the old server serves nobody any more), or this peer is
        // on another of its networks (moved there while no other session uses the server).
        if (s != null && s.bindAddress != address && (s.leaseCount == 0 || all.none { it.address == s.bindAddress })) {
            s.close()
            s = null
        }
        if (s == null) {
            s = HttpServer(address, preferredPort)
            if (!s.start()) return null
            server = s
        }
        val lease = s.lease(peerAddress)
        val owner = s
        lease.onClose { release(owner) }
        return lease
    }

    @Synchronized
    private fun release(s: HttpServer) {
        if (s.leaseCount == 0) {
            s.close()
            if (server === s) server = null
        }
    }

    /** The Wi-Fi IPv4 address the server binds to, null off Wi-Fi. */
    val address: String? get() = wifiIpv4(context)?.hostAddress

    /**
     * An IPv4 address of a Wi-Fi or Ethernet network: its prefix length, and whether it is the default network's. Or the
     * phone's address on its own [hotspot].
     */
    data class Candidate(val address: InetAddress, val prefixLength: Int, val default: Boolean, val hotspot: Boolean = false)

    companion object {
        const val DEFAULT_PORT = 8080

        /** The IPv4 address of the Wi-Fi network (or Ethernet, or the phone's own hotspot), null otherwise. */
        fun wifiIpv4(context: Context, peer: InetAddress? = null): InetAddress? = pick(candidates(context), peer)

        /** Every Wi-Fi or Ethernet network's IPv4 address (no VPN, no loopback, no link-local), then the hotspot's when on. */
        fun candidates(context: Context): List<Candidate> =
            networks(context) + listOfNotNull(Hotspot.find(context)?.let { Candidate(it.address, it.prefixLength, default = false, hotspot = true) })

        private fun networks(context: Context): List<Candidate> = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            val active = cm.activeNetwork
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            networks.flatMap { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@flatMap emptyList()
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    return@flatMap emptyList()
                }
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || Hotspot.isShared(caps)) return@flatMap emptyList()
                cm.getLinkProperties(n)?.linkAddresses.orEmpty()
                    .filter { it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }
                    .map { Candidate(it.address, it.prefixLength, n == active) }
            }
        }.getOrDefault(emptyList())

        /**
         * The address on [peer]'s subnet, else the default network's, else the first; null when there is none. The
         * hotspot's only for a [peer] on it, or with no other when the peer is not known.
         */
        fun pick(candidates: List<Candidate>, peer: InetAddress?): InetAddress? {
            if (peer != null) candidates.firstOrNull { sameSubnet(it.address, it.prefixLength, peer) }?.let { return it.address }
            val others = if (peer != null) candidates.filterNot { it.hotspot } else candidates.sortedBy { it.hotspot }
            return (others.firstOrNull { it.default } ?: others.firstOrNull())?.address
        }

        fun sameSubnet(a: InetAddress, prefixLength: Int, b: InetAddress): Boolean {
            if (a !is Inet4Address || b !is Inet4Address || prefixLength !in 1..32) return false
            val mask = if (prefixLength == 32) -1 else ((1L shl 32) - (1L shl (32 - prefixLength))).toInt()
            return (a.toInt() and mask) == (b.toInt() and mask)
        }

        /** [s] as an address when it is an IPv4 literal (never a name: no DNS lookup), else null. */
        fun ipv4Literal(s: String): InetAddress? {
            val parts = s.split('.')
            if (parts.size != 4 || parts.any { p -> p.isEmpty() || p.length > 3 || !p.all(Char::isDigit) || p.toInt() > 255 }) return null
            return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray())
        }

        private fun InetAddress.toInt(): Int = address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
    }
}
