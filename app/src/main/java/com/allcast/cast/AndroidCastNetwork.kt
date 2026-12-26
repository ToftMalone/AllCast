package com.allcast.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.allcast.discovery.Hotspot
import com.allcast.discovery.HotspotLink
import com.allcast.stream.LocalServer
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * The Wi-Fi or Ethernet [network] a cast's sockets go through. On a Wi-Fi without internet Android may route the
 * app's traffic through mobile data (its default network then): a socket bound to the Wi-Fi network still reaches the
 * TV. A socket the system refuses to bind (the network just went away) is left unbound rather than failing the cast.
 */
class AndroidCastNetwork(
    val network: Network,
    private val label: String,
    override val linkAddresses: List<Pair<InetAddress, Int>> = emptyList(),
) : CastNetwork {
    override fun tcp(): Socket = Socket().also { s -> runCatching { network.bindSocket(s) } }

    override fun bind(socket: DatagramSocket) {
        runCatching { network.bindSocket(socket) }
    }

    override fun toString() = label

    companion object {
        /** A network of the phone, for [choose]: what it is ([T]), its IPv4 addresses, and whether it is the default one. */
        internal class Lan<T>(val network: T, val v4: List<Pair<InetAddress, Int>>, val default: Boolean)

        /**
         * The network to reach [peer] through: the one of [lans] with an address on its subnet; else the phone's own
         * [hotspot] when [peer] is on it ([shared] makes it); else the default network when it is one of [lans], else
         * the first; null when there is none. A device that is not on the hotspot's own subnet never goes through it.
         */
        internal fun <T, R> choose(
            lans: List<Lan<T>>, peer: InetAddress?, hotspot: () -> HotspotLink?, shared: (HotspotLink) -> R, lan: (Lan<T>) -> R,
        ): R? {
            if (peer != null) {
                lans.firstOrNull { l -> l.v4.any { (a, len) -> LocalServer.sameSubnet(a, len, peer) } }?.let { return lan(it) }
                hotspot()?.takeIf { peer in it }?.let { return shared(it) }
            }
            return (lans.firstOrNull { it.default } ?: lans.firstOrNull())?.let(lan)
        }

        /**
         * The Wi-Fi or Ethernet network (never a VPN) with an IPv4 address on [peer]'s subnet, else the phone's own
         * hotspot when [peer] is connected to it ([HotspotCastNetwork]), else the default network when it is Wi-Fi or
         * Ethernet, else the first such network; null when the phone has none.
         */
        fun find(context: Context, peer: String?): CastNetwork? = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val active = cm.activeNetwork
            @Suppress("DEPRECATION")
            val lans = cm.allNetworks.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                if (!wifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || Hotspot.isShared(caps)) return@mapNotNull null
                val v4 = cm.getLinkProperties(n)?.linkAddresses.orEmpty()
                    .filter { it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }
                    .map { it.address to it.prefixLength }
                Lan(n to (if (wifi) "Wi-Fi" else "Ethernet"), v4, n == active)
            }
            return choose(
                lans, peer?.let(LocalServer::ipv4Literal),
                hotspot = { Hotspot.find(context) },
                shared = ::HotspotCastNetwork,
            ) { chosen ->
                val (n, kind) = chosen.network
                val internet = cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                val label = buildString {
                    append(kind)
                    chosen.v4.firstOrNull()?.let { (a, len) -> append(' ').append(a.hostAddress).append('/').append(len) }
                    if (!chosen.default) append(", not the default network")
                    if (!internet) append(", no internet")
                }
                // Every address of the network (IPv4 and IPv6) with its prefix: what is on-link (LanExit).
                val onLink = cm.getLinkProperties(n)?.linkAddresses.orEmpty().map { it.address to it.prefixLength }
                AndroidCastNetwork(n, label, onLink)
            }
        }.getOrNull()
    }
}

/**
 * The phone's own hotspot, with the TV connected to it. Android has no Network for it: each socket is bound to the phone's
 * address there ([HotspotLink]), and fails once the hotspot is off, rather than leave by mobile data as an unbound one
 * would.
 */
class HotspotCastNetwork(private val hotspot: HotspotLink) : CastNetwork {
    override val localAddress: InetAddress get() = hotspot.address
    /** The hotspot's IPv4 prefix alone: no IPv6 one, which it may share with mobile data (LanExit). */
    override val linkAddresses: List<Pair<InetAddress, Int>> get() = hotspot.prefixes

    override fun tcp(): Socket = hotspot.tcp()
    override fun bind(socket: DatagramSocket) = hotspot.bind(socket)

    override fun toString() = "hotspot ${hotspot.address.hostAddress}/${hotspot.prefixLength}"
}

/**
 * The TVs reached through the phone's own hotspot, by address, each with the hotspot as it was then (memory only). Such a
 * TV keeps that hotspot until a network that holds its address is found: with the hotspot off, an attempt then fails at
 * once, rather than leave by mobile data or by a Wi-Fi the TV is not on.
 */
internal class HotspotTvs {
    private val met = ConcurrentHashMap<String, CastNetwork>()

    /** The network to reach [peer] through, [found] being the one that looks right now. */
    fun settle(peer: String?, found: CastNetwork?): CastNetwork? {
        val tv = peer?.let(LocalServer::ipv4Literal) ?: return found
        if (found is HotspotCastNetwork) {
            met[peer] = found
            return found
        }
        if (found != null && found.linkAddresses.any { (a, len) -> LocalServer.sameSubnet(a, len, tv) }) {
            met.remove(peer)
            return found
        }
        return met[peer] ?: found
    }

    operator fun contains(peer: String?): Boolean = peer != null && met.containsKey(peer)
}
