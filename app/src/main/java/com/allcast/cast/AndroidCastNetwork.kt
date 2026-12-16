package com.allcast.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.allcast.stream.LocalServer
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket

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
        /**
         * The Wi-Fi or Ethernet network (never a VPN) with an IPv4 address on [peer]'s subnet, else the default network
         * when it is Wi-Fi or Ethernet, else the first such network; null when the phone has none.
         */
        fun find(context: Context, peer: String?): AndroidCastNetwork? = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val target = peer?.let(LocalServer::ipv4Literal)
            val active = cm.activeNetwork
            @Suppress("DEPRECATION")
            val lans = cm.allNetworks.mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                if (!wifi && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                val v4 = cm.getLinkProperties(n)?.linkAddresses.orEmpty()
                    .filter { it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }
                Triple(n, if (wifi) "Wi-Fi" else "Ethernet", v4)
            }
            val chosen = target?.let { t -> lans.firstOrNull { (_, _, v4) -> v4.any { LocalServer.sameSubnet(it.address, it.prefixLength, t) } } }
                ?: lans.firstOrNull { it.first == active }
                ?: lans.firstOrNull()
                ?: return null
            val (n, kind, v4) = chosen
            val internet = cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val label = buildString {
                append(kind)
                v4.firstOrNull()?.let { append(' ').append(it.address.hostAddress).append('/').append(it.prefixLength) }
                if (n != active) append(", not the default network")
                if (!internet) append(", no internet")
            }
            // Every address of the network (IPv4 and IPv6) with its prefix: what is on-link (LanExit).
            val onLink = cm.getLinkProperties(n)?.linkAddresses.orEmpty().map { it.address to it.prefixLength }
            AndroidCastNetwork(n, label, onLink)
        }.getOrNull()
    }
}
