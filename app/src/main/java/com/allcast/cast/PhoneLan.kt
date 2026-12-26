package com.allcast.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.util.Log
import com.allcast.discovery.Hotspot
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * Whether the phone is on a Wi-Fi or Ethernet network ([CastHost.phoneOnLan]), from Android: as it is now, then each
 * time it leaves its last one or comes back to one. Its NetworkCallback is registered only while this is collected.
 *
 * The callback first replays the networks already there, and says nothing when there is none. So the state now is read
 * apart, once the callback is registered (nothing is missed in between): a network that is replayed is then no news,
 * never taken for one that came back. Android calls it on the main thread, where the core collects.
 *
 * The phone's own hotspot, which recent versions may list as a network, is ignored ([Hotspot.isShared]).
 */
internal fun phoneLan(context: Context): Flow<Boolean> = callbackFlow {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val up = HashSet<Network>()
    val shared = HashSet<Network>()
    var said: Boolean? = null
    fun say(here: Boolean) {
        if (here == said) return
        said = here
        trySend(here)
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        // Android calls it before the network's addresses.
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (Hotspot.isShared(caps)) shared += network
        }

        // Not onAvailable: the network's addresses come a moment after it, and an attempt needs one.
        override fun onLinkPropertiesChanged(network: Network, link: LinkProperties) {
            if (network in shared) return
            if (link.hasAddress) up += network else if (!up.remove(network)) return
            say(up.isNotEmpty())
        }

        override fun onLost(network: Network) {
            shared -= network
            if (up.remove(network)) say(up.isNotEmpty())
        }
    }
    // Either of them; never a VPN over it (a request leaves VPNs out unless it asks for them).
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
        .build()
    val registered = cm != null && runCatching { cm.registerNetworkCallback(request, callback, Handler(context.mainLooper)) }
        .onFailure { Log.w(TAG, "network callback", it) }.isSuccess
    if (cm == null || !registered) {
        // It cannot tell: over without a word.
        close()
        return@callbackFlow
    }
    // Not readable: taken as there, and the attempts go on as if nothing were known.
    say(runCatching { cm.onLan() }.getOrDefault(true))
    awaitClose { runCatching { cm.unregisterNetworkCallback(callback) } }
}

private val LinkProperties?.hasAddress: Boolean get() = this != null && linkAddresses.any { !it.address.isLoopbackAddress }

/** A Wi-Fi or Ethernet network with an address, now: what the callback above calls being there. */
@Suppress("DEPRECATION")
private fun ConnectivityManager.onLan(): Boolean = allNetworks.any { n ->
    val caps = getNetworkCapabilities(n) ?: return@any false
    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) &&
        !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && !Hotspot.isShared(caps) && getLinkProperties(n).hasAddress
}

private const val TAG = "AllcastLan"
