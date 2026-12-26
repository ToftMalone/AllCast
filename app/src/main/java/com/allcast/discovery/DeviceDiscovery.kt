package com.allcast.discovery

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.Proxy
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Discovery on the phone (the Application's [Discovery]). While the app is in the foreground ([start] … [stop]):
 * - follows the Wi-Fi network with a NetworkCallback, and the Wi-Fi radio's state;
 * - checks the permissions ([DiscoveryPermissions]) before any search, and again at each [refresh];
 * - with local network access and a Wi-Fi network: holds a multicast lock and runs a [DiscoveryRunner] on sockets
 *   bound to that network ([LanSockets]); a new network starts a new search from nothing; what it makes of the
 *   Miracast TVs it finds on the LAN (Roku, Fire TV, LG, Panasonic) goes to the technical journal;
 * - with local network access and the phone's own hotspot on ([HotspotWatch]): searches it the same way, on sockets that
 *   leave by it only ([openHotspotSockets]). On a Wi-Fi too, both are searched as one ([WifiAndHotspot]): a phone may
 *   share a hotel's Wi-Fi with a TV;
 * - with Wi-Fi Direct allowed and no cast running: a Wi-Fi Direct scan window ([WifiDirectScanner]) at each start
 *   and refresh and soon after a cast ends ([AFTER_CAST_MS]), then every [P2P_RESCAN_MS] (a Miracast receiver such as
 *   the Xbox's Wireless Display app advertises only while it is open: one opened after the first window is found by
 *   the next), each scan written to the technical journal ([WifiDirectJournal]).
 * Nothing is kept: nothing is ever written to storage. When the app comes back to the foreground on the same network,
 * the devices of the last run stay listed (in memory) until the new run finds them again or its live window ends, so
 * that the page of a running cast never goes blank while the network answers again.
 * Main thread for the public calls; the network work runs on Dispatchers.IO.
 */
class DeviceDiscovery(
    context: Context,
    /** The technical journal (CastController's), where the Wi-Fi Direct scans are written; null: none. */
    private val journal: () -> com.allcast.cast.CastJournal? = { null },
    /** Finds the phone's own hotspot, given the interfaces the system says are shared (the tests: a fake). */
    findHotspot: ((Set<String>?) -> HotspotLink?)? = null,
    /** Opens discovery's sockets on the phone's own hotspot (the tests: a fake). Blocking, on an IO thread. */
    private val openHotspot: (HotspotLink, LanSink) -> LanLink? = ::openHotspotSockets,
    /** Opens discovery's sockets on a Wi-Fi network, given its link (the tests: a fake). Blocking, on an IO thread. */
    private val openLan: (Network, LinkProperties?, LanSink) -> LanLink? = ::openLanSockets,
) : Discovery {
    private val app = context.applicationContext
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    private val runner = DiscoveryRunner(
        clock = { SystemClock.elapsedRealtime() },
        locale = { app.resources.configuration.locales[0] },
        journal = { n ->
            journal()?.record(
                n.device, com.allcast.model.Protocol.Miracast, com.allcast.cast.CastJournal.Step.LanTv,
                if (n.taken) com.allcast.cast.CastJournal.Outcome.Ok else com.allcast.cast.CastJournal.Outcome.Ignored,
                detail = n.detail,
            )
        },
    )
    /**
     * The Wi-Fi Direct peers seen since [start], by address, each with when it last came: not tied to the LAN, so
     * handed again to each new run.
     */
    private val lastPeers = LinkedHashMap<String, Pair<MiracastPeer, Long>>()
    private val p2pJournal = WifiDirectJournal(journal)
    private val p2p = WifiDirectScanner(
        app,
        onPeers = { peers ->
            val at = SystemClock.elapsedRealtime()
            lastPeers.values.removeAll { at - it.second > PEERS_KEPT_MS }
            for (p in peers) lastPeers[p.deviceAddress.lowercase(Locale.ROOT)] = p to at
            p2pJournal.peers(peers)
            runner.onMiracastPeers(peers, at)
        },
        onFailure = { reason, retrying -> p2pJournal.failed(reason, retrying) },
    )
    /** The periodic Wi-Fi Direct scan, while started. */
    private val rescan = object : Runnable {
        override fun run() {
            scanWifiDirect(null)
            main.postDelayed(this, P2P_RESCAN_MS)
        }
    }

    // « Searching » until the first start says otherwise: no « no device found » flashes at launch.
    private val _snapshot = MutableStateFlow(DiscoverySnapshot(live = true))
    override val snapshot: StateFlow<DiscoverySnapshot> = _snapshot.asStateFlow()

    /** The platform side of the snapshot (devices and live come from the runner). */
    private val platform = MutableStateFlow(DiscoverySnapshot())

    private var scope: CoroutineScope? = null
    private var publishJob: Job? = null
    private var started = false
    private var casting = false
    private var multicastLock: WifiManager.MulticastLock? = null

    /** Every Wi-Fi network available, with what its callbacks said, in the order they came. */
    private class WifiNetwork(var caps: NetworkCapabilities? = null, var link: LinkProperties? = null)
    private val networks = LinkedHashMap<Network, WifiNetwork>()

    /** The Wi-Fi network searched now (one of [networks]), its link and capabilities (null: none). */
    private var network: Network? = null
    private var link: LinkProperties? = null
    private var caps: NetworkCapabilities? = null
    /** The phone's own hotspot, followed while started; [hotspot]: where it is now, null while it is off. */
    private val hotspotWatch =
        if (findHotspot != null) HotspotWatch(app, findHotspot, ::onHotspotChanged) else HotspotWatch(app, onChange = ::onHotspotChanged)
    private val hotspot: HotspotLink? get() = hotspotWatch.link.value

    /** What a run of the runner searches: a Wi-Fi network, its interface and gateway, the phone's own hotspot, or both. */
    private data class Search(val network: Network?, val interfaceName: String?, val gateway: String?, val hotspot: HotspotLink?)
    /** What the runner searches now (null: not started). */
    private var searched: Search? = null
    /**
     * The gateway of the last network searched and the last hotspot searched, kept across [stop] (in memory): they tell a
     * return to the same place. [resumedGateway], [resumedHotspot]: the last run's, as [start] found them.
     */
    private var lastGateway: String? = null
    private var lastHotspot: HotspotLink? = null
    private var resumedGateway: String? = null
    private var resumedHotspot: HotspotLink? = null
    /** Since [start], until the first network is searched: the restart keeps the last run's devices listed. */
    private var resuming = false

    private fun searchKey() =
        Search(network?.takeIf { lanAllowed }, link?.interfaceName, gatewayOf(link), hotspot?.takeIf { lanAllowed })
    private var lanAllowed = false

    private var callback: ConnectivityManager.NetworkCallback? = null
    /** Follows the app's default network: a VPN there applies to Allcast. */
    private var defaultCallback: ConnectivityManager.NetworkCallback? = null
    /** The network check was written to the technical journal for this run. */
    private val checkLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    private val wifiState = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == WifiManager.WIFI_STATE_CHANGED_ACTION) {
                platform.update { it.copy(wifiOn = wifi?.isWifiEnabled != false) }
                // Sticky: it also comes right after start(), whose scan is running (not written twice).
                if (wifi?.isWifiEnabled == true) scanWifiDirect(if (p2p.scanning) null else "wifi on")
            }
        }
    }

    override fun start() {
        if (started) return
        started = true
        // A failure in one of discovery's loops is logged, never the process's end.
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.w(TAG, "discovery", e) })
        scope = s
        publishJob = s.launch {
            combine(platform, runner.devices, runner.live, runner.multicast, runner.lanRefused) { p, devices, live, multicast, refused ->
                p.copy(devices = devices, live = live, multicast = multicast, lanRefused = refused)
            }.collect {
                _snapshot.value = it
                logCheck(it)
            }
        }
        ContextCompat.registerReceiver(app, wifiState, IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
        registerNetworkCallback()
        registerDefaultCallback()
        checkPermissions()
        resuming = true
        resumedGateway = lastGateway
        resumedHotspot = lastHotspot
        hotspotWatch.start()
        // No network yet: the callback just registered delivers the current one, which restarts the search on it.
        restartLan()
        p2pJournal.reset()
        scanWifiDirect("start")
        main.removeCallbacks(rescan)
        main.postDelayed(rescan, P2P_RESCAN_MS)
    }

    override fun stop() {
        if (!started) return
        started = false
        callback?.let { runCatching { connectivity?.unregisterNetworkCallback(it) } }
        callback = null
        defaultCallback?.let { runCatching { connectivity?.unregisterNetworkCallback(it) } }
        defaultCallback = null
        runCatching { app.unregisterReceiver(wifiState) }
        main.removeCallbacks(rescan)
        hotspotWatch.stop()
        runner.stop()
        p2p.close()
        releaseLock()
        searched = null
        // Unregistered, the callback hears nothing more: forget the networks, the next start learns them anew.
        networks.clear()
        network = null; link = null; caps = null
        lastPeers.clear()
        // Not known until the next start: neither « not connected » nor a VPN is said meanwhile.
        platform.update { it.copy(ssid = null, wifiConnected = true, vpn = false) }
        publishJob?.cancel()
        scope?.cancel()
        scope = null
        _snapshot.update { it.copy(live = false) }
    }

    override fun refresh() {
        if (!started) return
        checkPermissions()
        hotspotWatch.check()
        // On the hotspot the sockets were refused where a VPN takes Allcast's traffic: they open again, it may be off.
        val again = hotspot != null && runner.lanRefused.value
        if (searchKey() != searched || !runner.running || again) restartLan() else runner.refresh()
        scanWifiDirect("refresh")
    }

    override fun onCastStatus(castId: String, status: CastReceiverStatus) = runner.onCastStatus(castId, status)

    override fun setCasting(casting: Boolean) {
        if (this.casting == casting) return
        this.casting = casting
        if (casting) {
            p2p.stop()
        } else if (started) {
            // A long cast outlives the Wi-Fi Direct peers (DiscoveryEngine): look for them again without waiting for
            // the next periodic scan.
            main.removeCallbacks(rescan)
            main.postDelayed(rescan, AFTER_CAST_MS)
        }
    }

    private fun checkPermissions() {
        lanAllowed = DiscoveryPermissions.localNetwork(app)
        platform.update {
            it.copy(
                wifiOn = wifi?.isWifiEnabled != false,
                localNetwork = lanAllowed,
                wifiDirect = DiscoveryPermissions.wifiDirect(app),
            )
        }
    }

    /** A Wi-Fi Direct scan window, when it can run; [trigger] names it in the journal (null: the periodic one). */
    private fun scanWifiDirect(trigger: String?) {
        if (!started || casting || wifi?.isWifiEnabled == false) return
        val access = DiscoveryPermissions.wifiDirect(app)
        if (access != WifiDirectAccess.Available) {
            p2pJournal.skipped(access.name)
            return
        }
        if (trigger != null) p2pJournal.scan(trigger)
        p2p.scan()
    }

    private fun registerNetworkCallback() {
        val cm = connectivity ?: return
        // With the location permission (granted in Android's settings, never asked), Android also gives the network's
        // name; without it the SSID reads « <unknown ssid> » and the home screen uses its unnamed texts.
        val flags = if (DiscoveryPermissions.location(app)) ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO else 0
        // Registered with the main handler: every call below runs on the main thread.
        val cb = object : ConnectivityManager.NetworkCallback(flags) {
            override fun onAvailable(n: Network) {
                networks.getOrPut(n) { WifiNetwork() }
                onNetworkChanged()
                hotspotWatch.check()
            }

            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                networks.getOrPut(n) { WifiNetwork() }.caps = c
                onNetworkChanged()
            }

            override fun onLinkPropertiesChanged(n: Network, lp: LinkProperties) {
                networks.getOrPut(n) { WifiNetwork() }.link = lp
                onNetworkChanged()
                // An interface that has just joined a network is no hotspot's, and one that left it may be.
                hotspotWatch.check()
            }

            override fun onLost(n: Network) {
                if (networks.remove(n) != null) onNetworkChanged()
                hotspotWatch.check()
            }
        }
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching { cm.registerNetworkCallback(request, cb, main) }.onSuccess { callback = cb }
            .onFailure { Log.w(TAG, "network callback: $it") }
    }

    /**
     * The app's default network (API 26's default callback): it is the VPN exactly when a VPN applies to Allcast's UID.
     * Only whether it is a VPN is kept, in memory.
     */
    private fun registerDefaultCallback() {
        val cm = connectivity ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                val vpn = c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                platform.update { if (it.vpn == vpn) it else it.copy(vpn = vpn) }
            }

            override fun onLost(n: Network) {
                platform.update { it.copy(vpn = false) }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb, main) }.onSuccess { defaultCallback = cb }
            .onFailure { Log.w(TAG, "default network callback: $it") }
    }

    /**
     * The network check in the technical journal, once per run, when its verdict leaves « unknown » or a bind is
     * refused: no network name and no address, only what was found.
     */
    private fun logCheck(s: DiscoverySnapshot) {
        if (s.multicast == MulticastCheck.Unknown && !s.lanRefused) return
        if (!checkLogged.compareAndSet(false, true)) return
        val detail = "connected=${yes(s.wifiConnected)} " + (if (s.hotspot) "hotspot=yes " else "") +
            "vpn=${yes(s.vpn)} bind=${if (s.lanRefused) "refused" else "ok"} " + runner.multicastDetail()
        val ok = s.multicast == MulticastCheck.Heard && !s.lanRefused
        runCatching {
            journal()?.record(
                "Wi-Fi", null, com.allcast.cast.CastJournal.Step.NetworkCheck,
                if (ok) com.allcast.cast.CastJournal.Outcome.Ok else com.allcast.cast.CastJournal.Outcome.Failed,
                detail = detail,
            )
        }
    }

    private fun yes(b: Boolean) = if (b) "yes" else "no"

    /**
     * The network to search among [networks]: the current one while it stays, unless another is validated and it is
     * not (a Wi-Fi to Wi-Fi handover); otherwise the latest validated one, else the latest one. Never the phone's own
     * hotspot, which recent versions of Android may list among them ([Hotspot.isShared]): [hotspotWatch] follows it.
     */
    private fun selectNetwork() {
        fun validated(w: WifiNetwork?) = w?.caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val joined = networks.filterValues { !Hotspot.isShared(it.caps) }
        val current = network?.let { n -> joined[n]?.let { n to it } }
        val best = joined.entries.lastOrNull { validated(it.value) }?.toPair() ?: joined.entries.lastOrNull()?.toPair()
        val chosen = if (current != null && (validated(current.second) || !validated(best?.second))) current else best
        network = chosen?.first
        caps = chosen?.second?.caps
        link = chosen?.second?.link
    }

    private fun onNetworkChanged() {
        if (!started) return
        selectNetwork()
        val ssid = (caps?.transportInfo as? WifiInfo)?.ssid?.let(::cleanSsid)
        platform.update { it.copy(ssid = ssid, wifiConnected = network != null) }
        // Its link comes in the same burst (onAvailable, onCapabilitiesChanged, onLinkPropertiesChanged): a search
        // without it could not tell a return to the same network by its gateway, and would forget the devices.
        if (network != null && link == null) return
        if (searchKey() != searched) restartLan()
    }

    /** The phone's own hotspot went on or off, or is on another address. */
    private fun onHotspotChanged(now: HotspotLink?) {
        if (!started) return
        platform.update { it.copy(hotspot = now != null) }
        // A Wi-Fi network whose link is on its way: the search restarts once with both (onNetworkChanged).
        if (network != null && link == null) return
        if (searchKey() != searched) restartLan()
    }

    /** Starts the runner anew on the current network, the phone's own hotspot, or both (with neither: Wi-Fi Direct only). */
    private fun restartLan() {
        val s = scope ?: return
        val before = searched
        val now = searchKey()
        val n = now.network
        val lp = link
        val shared = now.hotspot
        searched = now
        checkLogged.set(false)
        // At start no network is known yet: « not connected » waits for the live window (the callback comes first).
        platform.update { it.copy(wifiConnected = network != null, hotspot = hotspot != null) }
        if (n != null || shared != null) acquireLock() else releaseLock()
        // The hotspot searched since start changed: the phone is somewhere else already.
        if (before?.hotspot != null && before.hotspot != shared) resuming = false
        val carry = when {
            // Back in the same place (or no network known yet, its callback coming next): keep what was found.
            resuming -> (n == null || now.gateway == resumedGateway) && (shared == null || shared == resumedHotspot)
            // The hotspot alone went on or off beside the same Wi-Fi: its devices stay.
            else -> n != null && before != null && before != now && before.copy(hotspot = shared) == now
        }
        if (n != null) resuming = false
        if (n != null || shared != null) {
            lastGateway = now.gateway.takeIf { n != null }
            lastHotspot = shared
        }
        val open: ((LanSink) -> LanLink?)? = when {
            n != null && shared != null -> { sink -> openBoth(n, lp, shared, sink) }
            n != null -> { sink -> openLan(n, lp, sink) }
            shared != null -> { sink -> openHotspot(shared, sink) }
            else -> null
        }
        runner.start(s, now.gateway, carry, open)
        lastPeers.values.groupBy({ it.second }, { it.first }).forEach { (at, peers) -> runner.onMiracastPeers(peers, at) }
    }

    /** The Wi-Fi network's sockets and the hotspot's, searched as one; one of them alone when the other does not open. */
    private fun openBoth(n: Network, lp: LinkProperties?, shared: HotspotLink, sink: LanSink): LanLink? {
        val wifi = runCatching { openLan(n, lp, sink.besideHotspot(shared)) }.getOrNull()
        val own = runCatching { openHotspot(shared, sink) }.getOrNull()
        return if (wifi != null && own != null) WifiAndHotspot(wifi, own, shared) else wifi ?: own
    }

    private fun gatewayOf(lp: LinkProperties?): String? =
        lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress

    private fun acquireLock() {
        if (multicastLock?.isHeld == true) return
        multicastLock = runCatching {
            wifi?.createMulticastLock("allcast-discovery")?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
    }

    private fun releaseLock() {
        runCatching { multicastLock?.takeIf { it.isHeld }?.release() }
        multicastLock = null
    }

    private companion object {
        const val TAG = "AllcastDiscovery"
        /** Interval between two Wi-Fi Direct scans (each a 15 s window) while the app is in the foreground. */
        const val P2P_RESCAN_MS = 60_000L
        /**
         * From a cast's end to the Wi-Fi Direct scan: not at once, as a cast that starts (or moves to another TV) may
         * be said ended for an instant, and a scan takes the radio off the Wi-Fi channel.
         */
        const val AFTER_CAST_MS = 2_000L
        /** How long a Wi-Fi Direct peer is kept to hand to a new run (DiscoveryEngine drops it sooner). */
        const val PEERS_KEPT_MS = 600_000L

        /** « "Maison" » → « Maison »; Android's placeholder for a hidden name → null. */
        fun cleanSsid(raw: String): String? {
            val s = raw.removeSurrounding("\"")
            return s.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        }
    }
}

/** Discovery's sockets ([LanSockets]) bound to the Wi-Fi network [n], whose link is [lp]. */
private fun openLanSockets(n: Network, lp: LinkProperties?, sink: LanSink): LanLink = LanSockets.open(
    lp?.interfaceName, bind = { socket -> n.bindSocket(socket) }, sink = sink,
    http = LanHttp(open = { url -> n.openConnection(url, Proxy.NO_PROXY) }),
    tcp = { n.socketFactory.createSocket() },
    // The Wi-Fi network's on-link prefixes: mDNS is read only from its own link (RFC 6762 §11).
    linkAddresses = lp?.linkAddresses.orEmpty().map { it.address to it.prefixLength },
)
