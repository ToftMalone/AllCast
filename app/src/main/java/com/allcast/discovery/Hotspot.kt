package com.allcast.discovery

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The phone's own Wi-Fi hotspot (« partage de connexion »), seen from the phone: its interface and the phone's IPv4
 * address there, with its prefix length. The TVs connected to the phone are on that prefix.
 *
 * Android has no Network for it, so no socket can be bound to it with Network.bindSocket, and an unbound one goes where
 * Android's routes send it. Each socket is bound to the phone's [address] on the hotspot instead: Android routes what
 * goes to the prefix through the hotspot (its « local network » routes come before the default network's), and once the
 * hotspot is off the address is gone and the socket fails, rather than reach another network (mobile data).
 */
data class HotspotLink(val interfaceName: String, val address: Inet4Address, val prefixLength: Int) {
    /** What is on the hotspot's link: this prefix, nothing else. */
    val prefixes: List<Pair<InetAddress, Int>> get() = listOf(address to prefixLength)

    /** [a] is on the hotspot's prefix. */
    operator fun contains(a: InetAddress): Boolean = a in LinkPrefixes(prefixes)

    /** A TCP socket that leaves from the hotspot's address, not connected yet; throws once the hotspot is off. */
    fun tcp(): Socket {
        val s = Socket()
        try {
            s.bind(InetSocketAddress(address, 0))
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
        return s
    }

    /** Puts [socket] (not bound yet) on the hotspot's address, any port; throws once the hotspot is off. */
    fun bind(socket: DatagramSocket) = socket.bind(InetSocketAddress(address, 0))

    /**
     * Whether Android sends what Allcast sends to the hotspot's devices through the hotspot: a UDP socket connected to a
     * neighbour's address, which sends nothing, tells the address it would leave from. False under a VPN that takes all
     * of Allcast's traffic (its tunnel's address then). An error says nothing: true, the sockets being bound to
     * [address] all the same.
     */
    fun routed(): Boolean = runCatching {
        DatagramSocket(null as java.net.SocketAddress?).use { s ->
            s.connect(InetSocketAddress(neighbour(), DISCARD_PORT))
            val from = s.localAddress
            from == null || from.isAnyLocalAddress || from == address
        }
    }.getOrDefault(true)

    /** The address next to the phone's on the prefix: not the network's own, nor its broadcast one. */
    internal fun neighbour(): InetAddress {
        val b = address.address
        val last = b[3].toInt() and 0xFF
        val hostMask = if (prefixLength >= 24) 0xFF shr (prefixLength - 24) else 0xFF
        // The phone is on .1 nearly always: .2 then. At the end of the range, the one before.
        b[3] = (if ((last and hostMask) < hostMask - 1) last + 1 else last - 1).toByte()
        return InetAddress.getByAddress(b)
    }

    private companion object {
        /** RFC 863's discard port: nothing is ever sent to it. */
        const val DISCARD_PORT = 9
    }
}

/**
 * Finds the phone's own Wi-Fi hotspot, which no ConnectivityManager callback tells: the interface that serves it, among
 * the phone's, from what the system says is shared ([reported]) and what the interfaces themselves show ([choose]).
 */
object Hotspot {
    /** One of the phone's network interfaces, as `java.net.NetworkInterface` tells it. */
    data class Iface(
        val name: String,
        /** Its addresses and their prefix lengths. */
        val addresses: List<Pair<InetAddress, Int>>,
        val up: Boolean = true,
        val loopback: Boolean = false,
        val pointToPoint: Boolean = false,
    )

    /**
     * Sent at each change of what the phone shares, to every app, and kept (sticky) for the next one to ask: it names the
     * shared interfaces. In the system since Android 4, not in the public API (which has a callback from Android 16).
     */
    const val TETHER_STATE_CHANGED = "android.net.conn.TETHER_STATE_CHANGED"
    /** The names of the interfaces shared now, in [TETHER_STATE_CHANGED]. */
    const val EXTRA_TETHERED = "tetherArray"
    /** Sent when the hotspot starts and stops (WifiManager's, not public either; needs ACCESS_WIFI_STATE). */
    const val AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"

    /**
     * [caps] are those of a network the phone itself serves (its hotspot, USB sharing), not of one it is connected to: on
     * recent versions the hotspot may show as a Network of its own, a Wi-Fi one with this capability. Older versions do
     * not know the capability, and answer no.
     */
    @SuppressLint("InlinedApi")
    fun isShared(caps: NetworkCapabilities?): Boolean = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK) == true

    /**
     * Interfaces that are never a Wi-Fi hotspot, whatever their address: mobile data, VPNs, Wi-Fi Direct, USB and
     * Bluetooth sharing (a computer's, never a TV's), Ethernet, tunnels and the like.
     */
    private val NEVER = Regex(
        "^(lo|dummy|ifb|tun|tap|ppp|ipsec|wg|utun|sit|ip6|gre|erspan|vti|" + // VPNs, tunnels
            "rmnet|r_rmnet|rev_rmnet|v4-|clat|ccmni|cc\\d?mni|ccemni|pdp|seth|umts|wwan|qmi|hsi|epdg|" + // mobile data
            "p2p|aware|nan|wigig|wfd|wpan|thread|" + // Wi-Fi Direct, Wi-Fi Aware, Thread
            "rndis|usb|ncm|bt-|bnep|eth).*", // USB, Bluetooth, Ethernet
        RegexOption.IGNORE_CASE,
    )

    /**
     * The names phones give their access point: ap0, ap_br_wlan2 (two bands bridged), softap0, swlan0 (Samsung), and
     * wlan0, wlan1, wlan2 (the Wi-Fi's own radio, or a second one).
     */
    private val ACCESS_POINT = Regex("^(ap\\d|ap_|softap|swlan|wlan|wifi).*", RegexOption.IGNORE_CASE)

    /** Android gives its hotspot a /24; a wider or narrower one is taken when it still leaves room for a TV. */
    private val PREFIXES = 16..30

    /**
     * The hotspot among [interfaces], null when none is: an interface that is up, belongs to no network the phone is
     * connected to ([networks], their interfaces' names), is no other kind of interface ([NEVER]) and has a private
     * IPv4 address with a sensible prefix. [tethered]: the interfaces the system says are shared, the only ones taken
     * then; null when it does not say (nothing was shared since the phone started, or a system that keeps it to
     * itself): the ones named like an access point.
     *
     * Wrong, it is harmless: the search also sends its questions there, to nobody, and a socket for a TV elsewhere never
     * goes through it.
     */
    fun choose(interfaces: List<Iface>, networks: Set<String>, tethered: Set<String>?): HotspotLink? {
        for (i in interfaces) {
            if (!i.up || i.loopback || i.pointToPoint || i.name in networks || NEVER.matches(i.name)) continue
            if (if (tethered != null) i.name !in tethered else !ACCESS_POINT.matches(i.name)) continue
            val (a, len) = i.addresses.firstOrNull { (a, len) -> a is Inet4Address && a.isSiteLocalAddress && len in PREFIXES } ?: continue
            return HotspotLink(i.name, a as Inet4Address, len)
        }
        return null
    }

    /**
     * The hotspot now, null while it is off. Any thread, a few milliseconds; the app may be in the background.
     * [tethered]: the shared interfaces when the caller knows them ([HotspotWatch]), else the last broadcast's.
     */
    fun find(context: Context, tethered: Set<String>? = reported(context)): HotspotLink? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val networks = HashSet<String>()
        val shared = HashSet<String>()
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val name = cm.getLinkProperties(n)?.interfaceName ?: continue
            val caps = cm.getNetworkCapabilities(n)
            if (!isShared(caps)) networks += name
            else if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) shared += name
        }
        choose(interfaces(), networks, if (shared.isEmpty()) tethered else tethered.orEmpty() + shared)
    }.getOrNull()

    /** The interfaces shared now, from the last [TETHER_STATE_CHANGED]; null when there was none since the phone started. */
    fun reported(context: Context): Set<String>? = runCatching {
        // Without a receiver, nothing is registered: the broadcast kept by the system comes back at once.
        context.applicationContext.registerReceiver(null, IntentFilter(TETHER_STATE_CHANGED))
            ?.getStringArrayListExtra(EXTRA_TETHERED)?.toSet()
    }.getOrNull()

    /** The phone's interfaces that have an address, as [choose] reads them. */
    private fun interfaces(): List<Iface> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().mapNotNull { i ->
        runCatching {
            Iface(
                name = i.name,
                addresses = i.interfaceAddresses.mapNotNull { a -> a.address?.let { it to a.networkPrefixLength.toInt() } },
                up = i.isUp, loopback = i.isLoopback, pointToPoint = i.isPointToPoint,
            )
        }.getOrNull()
    }
}

/**
 * Follows the phone's own hotspot ([Hotspot]) between [start] and [stop]: [link] is its interface and address, null while
 * it is off. The system's signals make it look again: Android 16's TetheringManager callback, before it (and with it) the
 * broadcasts [Hotspot.TETHER_STATE_CHANGED] and [Hotspot.AP_STATE_CHANGED]; [check] looks at once. Each signal is
 * checked twice, now and [SETTLE_MS] later: on some phones the interface gets its address after it.
 *
 * It holds nothing else (no name of the hotspot, no list of who is on it) and needs no permission the user grants.
 * Main thread for the calls; [onChange] is called there too, for each change after [start] (whose own look is in [link]
 * when it returns).
 */
class HotspotWatch(
    context: Context,
    private val find: (Set<String>?) -> HotspotLink? = finder(context),
    private val onChange: (HotspotLink?) -> Unit = {},
) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val _link = MutableStateFlow<HotspotLink?>(null)
    val link: StateFlow<HotspotLink?> = _link.asStateFlow()

    private var started = false
    /** The Wi-Fi interfaces shared, from Android 16's callback; null before it answers, and before Android 16. */
    private var shared: Set<String>? = null
    /** The callback's registration ([SharedInterfaces], Android 16), kept as a way to end it. */
    private var endCallback: (() -> Unit)? = null

    private val settle = Runnable { check() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = signalled()
    }

    fun start() {
        if (started) return
        started = true
        shared = null
        val filter = IntentFilter(Hotspot.TETHER_STATE_CHANGED).apply { addAction(Hotspot.AP_STATE_CHANGED) }
        // Exported: Android's tethering service sends its broadcast under its own user id, not the system's, and a
        // receiver that is not exported would never get it. Only the system may send these two.
        runCatching { ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED) }
            .onFailure { Log.w(TAG, "hotspot receiver: $it") }
        if (Build.VERSION.SDK_INT >= 36) {
            endCallback = SharedInterfaces.register(app, { main.post(it) }) { names ->
                if (started) {
                    shared = names
                    signalled()
                }
            }
        }
        _link.value = look()
    }

    fun stop() {
        if (!started) return
        started = false
        main.removeCallbacks(settle)
        runCatching { app.unregisterReceiver(receiver) }
        endCallback?.invoke()
        endCallback = null
        shared = null
        _link.value = null
    }

    /** Looks again now, and tells [onChange] when something changed. */
    fun check() {
        if (!started) return
        val now = look()
        if (now == _link.value) return
        _link.value = now
        onChange(now)
    }

    private fun signalled() {
        if (!started) return
        main.removeCallbacks(settle)
        main.postDelayed(settle, SETTLE_MS)
        check()
    }

    private fun look(): HotspotLink? = runCatching { find(shared) }.getOrNull()

    /** Android 16's public callback, in a class of its own: nothing before it knows its types. */
    @RequiresApi(36)
    private object SharedInterfaces {
        /** Tells [onNames] the Wi-Fi interfaces shared, now and at each change; returns how to end it, null if refused. */
        fun register(context: Context, run: (Runnable) -> Unit, onNames: (Set<String>) -> Unit): (() -> Unit)? {
            val manager = context.getSystemService(TetheringManager::class.java) ?: return null
            val callback = object : TetheringManager.TetheringEventCallback {
                override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
                    onNames(interfaces.filter { it.type == TetheringManager.TETHERING_WIFI }.mapTo(HashSet()) { it.`interface` })
                }
            }
            return runCatching {
                manager.registerTetheringEventCallback({ run(it) }, callback)
                val end = { runCatching { manager.unregisterTetheringEventCallback(callback) }; Unit }
                end
            }.onFailure { Log.w(TAG, "tethering callback: $it") }.getOrNull()
        }
    }

    private companion object {
        const val TAG = "AllcastHotspot"
        const val SETTLE_MS = 1_500L

        fun finder(context: Context): (Set<String>?) -> HotspotLink? {
            val app = context.applicationContext
            return { shared -> Hotspot.find(app, shared ?: Hotspot.reported(app)) }
        }
    }
}
