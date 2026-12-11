package com.allcast.stream

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.InetAddress

/**
 * The phone's one HTTP server (docs/cast-core.md §4), shared by every session: started on the first [lease], bound to
 * the Wi-Fi IPv4 address only (never all interfaces, never mobile data), on [preferredPort] when free (the browser
 * mode's address stays the same from one time to the next) else on a port the system picks; stopped once the last
 * lease is closed. A new Wi-Fi address (another network) starts a new server for the next lease.
 */
class LocalServer(private val context: Context, private val preferredPort: Int = DEFAULT_PORT) {
    private var server: HttpServer? = null

    /** A lease, or null off Wi-Fi or when no port could be bound. */
    @Synchronized
    fun lease(): HttpLease? {
        val address = wifiIpv4(context) ?: return null
        var s = server
        if (s != null && s.bindAddress != address) {
            // The phone moved to another network: the old server serves nobody any more.
            s.close()
            s = null
        }
        if (s == null) {
            s = HttpServer(address, preferredPort)
            if (!s.start()) return null
            server = s
        }
        val lease = s.lease()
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

    companion object {
        const val DEFAULT_PORT = 8080

        /** The IPv4 address of the Wi-Fi network (or Ethernet), null otherwise. */
        fun wifiIpv4(context: Context): InetAddress? = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks
            networks.firstNotNullOfOrNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@firstNotNullOfOrNull null
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                    return@firstNotNullOfOrNull null
                }
                cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            }
        }.getOrNull()
    }
}
