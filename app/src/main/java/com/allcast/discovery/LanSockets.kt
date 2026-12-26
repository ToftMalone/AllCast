package com.allcast.discovery

import android.os.Build
import android.util.Log
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.net.StandardSocketOptions
import kotlin.concurrent.thread

/**
 * The sockets of discovery on the Wi-Fi network (docs/research/discovery.md §1.2, §3.2 and their corrections), IPv4:
 * - mDNS queries from an ephemeral port to 224.0.0.251:5353 (TTL 255); legacy-unicast and QU replies come back to it;
 * - an mDNS listener on 5353 joined to the group (SO_REUSEADDR, next to the system's own socket): announcements, TXT
 *   updates, goodbyes and the replies some responders only multicast;
 * - for an AirPlay probe, an mDNS query sent from the query socket straight to a TV's 5353, and `GET /info` on a TCP
 *   socket from [tcp] (bound to the Wi-Fi network like the others);
 * - SSDP searches for Miracast TVs ([Ssdp]) from another ephemeral port to 239.255.255.250:1900, TTL 1 (the link
 *   only); their unicast replies come back to it. Nothing listens on 1900.
 * Every socket is bound to the Wi-Fi network by [bind] (`Network.bindSocket`) and sends through [iface]. On the phone's
 * own hotspot, which is no Network, the ones that send are bound to the phone's address there instead ([source],
 * openHotspotSockets). The listener needs the multicast lock (held by DeviceDiscovery while this runs); one that cannot
 * open is left out, the others still work. Each socket has its own receive thread, which ends when [close] closes the
 * socket.
 *
 * Only datagrams from the Wi-Fi network's own link are read (RFC 6762 §11: [link], its on-link prefixes), never one
 * from the phone itself (its own responder, another app's advertisement, a loopback sender), and an address of that
 * link a record announces must be its sender's own ([announces]).
 */
class LanSockets private constructor(
    private val iface: NetworkInterface?,
    private val link: LinkPrefixes,
    private val http: LanHttp,
    private val sink: LanSink,
    private val tcp: () -> Socket,
    /** The phone's address the query sockets are bound to; null: any (they are bound to a Network then). */
    private val source: InetAddress? = null,
) : LanLink {
    private val mdnsGroup = InetSocketAddress(InetAddress.getByName(Mdns.GROUP), Mdns.PORT)
    private val sockets = ArrayList<DatagramSocket>()
    @Volatile private var closed = false
    private var mdnsQuery: MulticastSocket? = null
    private var ssdpQuery: MulticastSocket? = null
    private val ssdpGroup = InetSocketAddress(InetAddress.getByName(Ssdp.GROUP), Ssdp.PORT)

    /**
     * A socket could not be bound to the Wi-Fi network (`Network.bindSocket` refused): what a VPN that allows no local
     * network access does to Allcast. Read by the home screen's network check.
     */
    @Volatile private var refused = false
    override val bindRefused: Boolean get() = refused

    /** The phone's own addresses on [iface], read once at open: its own mDNS responder never counts as « someone ». */
    private var own: Set<String> = emptySet()

    /** Senders already looked up among the phone's interfaces (any of them, not only [iface], which may be unknown). */
    private val ownSeen = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * The query socket opened: without it [sendMdns] sends nothing, so the network check's probes never went out and
     * silence proves nothing.
     */
    override val canQuery: Boolean get() = mdnsQuery != null

    private fun open(bind: (DatagramSocket) -> Unit) {
        own = runCatching { iface?.inetAddresses?.toList()?.mapNotNull { it.hostAddress }?.toSet() }.getOrNull().orEmpty()
        mdnsQuery = sender(ttl = 255, bind)?.also { s -> receive(s, "mdns-q") { p -> mdns(p, legacyUnicast = true) } }
        listener(Mdns.PORT, mdnsGroup, bind)?.let { s -> receive(s, "mdns-l") { p -> mdns(p, legacyUnicast = false) } }
        // TTL 1: a search never crosses a router (UDA suggests 2; the TVs Allcast looks for are on the phone's link).
        ssdpQuery = sender(ttl = 1, bind)?.also { s -> receive(s, "ssdp") { p -> ssdp(p) } }
    }

    /**
     * An SSDP reply: only from an IPv4 address of the Wi-Fi's link ([receive] dropped the rest), never from the phone
     * itself (another app posing as a TV).
     */
    private fun ssdp(p: DatagramPacket) {
        val a = p.address as? java.net.Inet4Address ?: return
        val from = a.hostAddress ?: return
        if (from in own || isOwn(a, from)) return
        sink.onSsdp(p.data, p.length, from)
    }

    /**
     * RFC 6762 §6 and §6.7: an mDNS response comes from port 5353, legacy-unicast replies included; anything else
     * (another querier's packet, a stray datagram) is ignored. So is a datagram from the phone itself: its own mDNS
     * responder, or another app on the phone posing as a TV (it would receive the screen Allcast was allowed to
     * capture); it never counts for the network check either.
     */
    private fun mdns(p: DatagramPacket, legacyUnicast: Boolean) {
        if (p.port != Mdns.PORT) return
        val a = p.address ?: return
        val from = a.hostAddress ?: return
        if (from in own || isOwn(a, from)) return
        sink.onMdns(p.data, p.length, legacyUnicast, from) { ip -> announces(ip, a) }
    }

    /**
     * Whether an address a record announces ([ip], a literal) may be taken from a datagram sent by [from]: never the
     * phone's own, nor loopback, unspecified or multicast; then
     * - an IPv4 address of the Wi-Fi's own link only when it is the sender's: a host speaks for itself, so a record
     *   cannot put another device's address (a TV's) next to its sender's own;
     * - an IPv4 address outside the Wi-Fi's link when it is a local one (private, CGNAT, link-local): a TV on another
     *   subnet (an IoT VLAN), as an mDNS gateway or reflector on the link relays it;
     * - an IPv6 address when it is link-local, on the link, or a local one (ULA).
     */
    private fun announces(ip: String, from: InetAddress): Boolean = announcedBy(ip, from, link) { a, key -> key in own || isOwn(a, key) }

    /** Whether [a] is one of the phone's own addresses on any interface (cached per address, capped). */
    private fun isOwn(a: InetAddress, key: String): Boolean {
        ownSeen[key]?.let { return it }
        val mine = isLocalAddress(a)
        if (ownSeen.size < MAX_OWN_CACHE) ownSeen[key] = mine
        return mine
    }

    /** Binds [s] to the Wi-Fi network; a refusal is remembered ([bindRefused]) and thrown on. */
    private fun bindTo(s: DatagramSocket, bind: (DatagramSocket) -> Unit) {
        try {
            bind(s)
        } catch (e: Exception) {
            refused = true
            throw e
        }
    }

    private fun sender(ttl: Int, bind: (DatagramSocket) -> Unit): MulticastSocket? = runCatching {
        MulticastSocket(null as java.net.SocketAddress?).also { s ->
            track(s)
            s.reuseAddress = false
            s.bind(InetSocketAddress(source, 0))
            bindTo(s, bind)
            iface?.let { s.networkInterface = it }
            s.timeToLive = ttl
            // Its own queries are not looped back to the phone. A refusal leaves the loopback on (the listener reads
            // them as any other query) rather than the socket out: without it no query is sent at all.
            runCatching { noLoopback(s) }.onFailure { warn("multicast loopback: $it") }
        }
    }.onFailure { warn("sender socket: $it") }.getOrNull()

    /** IP_MULTICAST_LOOP off: DatagramSocket.setOption is Android 13+; before, setLoopbackMode(true) disables it. */
    private fun noLoopback(s: MulticastSocket) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            s.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, false)
        } else {
            @Suppress("DEPRECATION")
            s.loopbackMode = true
        }
    }

    private fun listener(port: Int, group: InetSocketAddress, bind: (DatagramSocket) -> Unit): MulticastSocket? = runCatching {
        MulticastSocket(null as java.net.SocketAddress?).also { s ->
            track(s)
            s.reuseAddress = true
            s.bind(InetSocketAddress(port))
            bindTo(s, bind)
            s.joinGroup(group, iface)
        }
    }.onFailure { warn("listener $port: $it") }.getOrNull()

    private fun track(s: DatagramSocket) = synchronized(sockets) {
        if (closed) { s.close(); error("closed") }
        sockets += s
    }

    private fun receive(s: DatagramSocket, name: String, onPacket: (DatagramPacket) -> Unit) {
        thread(name = "allcast-$name", isDaemon = true) {
            val buf = ByteArray(9000)
            while (!closed && !s.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                try {
                    s.receive(p)
                } catch (_: Exception) {
                    break
                }
                // Only what comes from the Wi-Fi network's link (a TV, a box): anything else, another routed private
                // network included, is dropped.
                if (!fromLink(p.address)) continue
                runCatching { onPacket(p) }.onFailure { Log.w(TAG, "$name packet: $it") }
            }
        }
    }

    private fun fromLink(a: InetAddress?): Boolean = a != null && LanAddress.isLocal(a) && a in link

    override fun sendMdns(packet: ByteArray) {
        mdnsQuery?.send(DatagramPacket(packet, packet.size, mdnsGroup))
    }

    override fun sendSsdp(packet: ByteArray) {
        ssdpQuery?.send(DatagramPacket(packet, packet.size, ssdpGroup))
    }

    override fun sendMdnsTo(ip: String, packet: ByteArray) {
        val address = LanAddress.parseIpv4(ip)?.takeIf { fromLink(it) } ?: return
        mdnsQuery?.send(DatagramPacket(packet, packet.size, InetSocketAddress(address, Mdns.PORT)))
    }

    override fun airplayInfo(ip: String, port: Int): ByteArray? {
        val address = LanAddress.parseIpv4(ip)?.takeIf { fromLink(it) } ?: return null
        return runCatching { tcp().use { s -> AirPlayInfoFetch.get(s, InetSocketAddress(address, port)) } }
            .onFailure { Log.d(TAG, "airplay info $ip: $it") }.getOrNull()
    }

    override fun httpGet(url: String): String? = http.get(url)

    override fun close() {
        val all = synchronized(sockets) {
            closed = true
            sockets.toList().also { sockets.clear() }
        }
        all.forEach { s -> runCatching { (s as Closeable).close() } }
    }

    companion object {
        private const val TAG = "AllcastLan"
        private const val MAX_OWN_CACHE = 256

        /** A warning in logcat; never throws (the plain-JVM tests open these sockets without Android's Log). */
        private fun warn(message: String) {
            runCatching { Log.w(TAG, message) }
        }

        /** [announces], for any [link] and test of the phone's own addresses ([mine]). */
        internal fun announcedBy(ip: String, from: InetAddress, link: LinkPrefixes, mine: (InetAddress, String) -> Boolean): Boolean {
            val a = LanAddress.parseLiteral(ip) ?: return false
            if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress) return false
            val key = a.hostAddress ?: return false
            if (mine(a, key)) return false
            return when {
                a is java.net.Inet4Address && a in link -> a == from
                a is java.net.Inet4Address -> LanAddress.isLocal(a)
                else -> a.isLinkLocalAddress || a in link || LanAddress.isLocal(a)
            }
        }

        /**
         * Whether [a] belongs to one of the phone's interfaces: the phone's own mDNS responder (Android's, or another
         * app's advertisement) must never count as another device for the network check, even when [iface] is unknown.
         * An error counts as « not the phone's ».
         */
        internal fun isLocalAddress(a: InetAddress): Boolean =
            a.isLoopbackAddress || runCatching { NetworkInterface.getByInetAddress(a) != null }.getOrDefault(false)

        /**
         * Opens the sockets on the interface [ifaceName] (the Wi-Fi network's), each bound with [bind]; incoming
         * datagrams go to [sink]. [linkAddresses]: the network's addresses and prefix lengths (its LinkProperties);
         * with none, the interface's own are used, and with none either, nothing is read. [source]: the phone's address
         * the query sockets are bound to, null for any. Blocking: call it on an IO thread.
         */
        fun open(
            ifaceName: String?,
            bind: (DatagramSocket) -> Unit,
            http: LanHttp,
            sink: LanSink,
            tcp: () -> Socket = { Socket() },
            linkAddresses: List<Pair<InetAddress, Int>> = emptyList(),
            source: InetAddress? = null,
        ): LanSockets {
            val iface = ifaceName?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() }
            val prefixes = linkAddresses.ifEmpty {
                runCatching { iface?.interfaceAddresses?.mapNotNull { ia -> ia.address?.let { it to ia.networkPrefixLength.toInt() } } }
                    .getOrNull().orEmpty()
            }
            return LanSockets(iface, LinkPrefixes(prefixes), http, sink, tcp, source).also { it.open(bind) }
        }
    }
}
