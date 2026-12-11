package com.allcast.discovery

import android.util.Log
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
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
 * - M-SEARCH from an ephemeral port to 239.255.255.250:1900 (TTL 2); the answers come back to it;
 * - an SSDP listener on 1900 joined to its group: NOTIFY alive, update and byebye;
 * - for an AirPlay probe, an mDNS query sent from the query socket straight to a TV's 5353, and `GET /info` on a TCP
 *   socket from [tcp] (bound to the Wi-Fi network like the others).
 * Every socket is bound to the Wi-Fi network by [bind] (`Network.bindSocket`) and sends through [iface]. The two
 * listeners need the multicast lock (held by DeviceDiscovery while this runs); one that cannot open is left out, the
 * others still work. Each socket has its own receive thread, which ends when [close] closes the socket.
 */
class LanSockets private constructor(
    private val iface: NetworkInterface?,
    private val http: LanHttp,
    private val sink: LanSink,
    private val tcp: () -> Socket,
) : LanLink {
    private val mdnsGroup = InetSocketAddress(InetAddress.getByName(Mdns.GROUP), Mdns.PORT)
    private val ssdpGroup = InetSocketAddress(InetAddress.getByName(Ssdp.GROUP), Ssdp.PORT)
    private val sockets = ArrayList<DatagramSocket>()
    @Volatile private var closed = false
    private var mdnsQuery: MulticastSocket? = null
    private var ssdpSearch: MulticastSocket? = null

    private fun open(bind: (DatagramSocket) -> Unit) {
        mdnsQuery = sender(ttl = 255, bind)?.also { s -> receive(s, "mdns-q") { p -> mdns(p, legacyUnicast = true) } }
        ssdpSearch = sender(ttl = 2, bind)?.also { s -> receive(s, "ssdp-s") { p -> ssdp(p) } }
        listener(Mdns.PORT, mdnsGroup, bind)?.let { s -> receive(s, "mdns-l") { p -> mdns(p, legacyUnicast = false) } }
        listener(Ssdp.PORT, ssdpGroup, bind)?.let { s -> receive(s, "ssdp-l") { p -> ssdp(p) } }
    }

    /**
     * RFC 6762 §6 and §6.7: an mDNS response comes from port 5353, legacy-unicast replies included; anything else
     * (another querier's packet, a stray datagram) is ignored. SSDP replies, by contrast, come from any port.
     */
    private fun mdns(p: DatagramPacket, legacyUnicast: Boolean) {
        if (p.port != Mdns.PORT) return
        sink.onMdns(p.data, p.length, legacyUnicast)
    }

    private fun ssdp(p: DatagramPacket) {
        val from = (p.address as? Inet4Address)?.hostAddress ?: return
        sink.onSsdp(String(p.data, 0, p.length, Charsets.UTF_8), from)
    }

    private fun sender(ttl: Int, bind: (DatagramSocket) -> Unit): MulticastSocket? = runCatching {
        MulticastSocket(null as java.net.SocketAddress?).also { s ->
            track(s)
            s.reuseAddress = false
            s.bind(InetSocketAddress(0))
            bind(s)
            iface?.let { s.networkInterface = it }
            s.timeToLive = ttl
            s.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, false)
        }
    }.onFailure { Log.w(TAG, "sender socket: $it") }.getOrNull()

    private fun listener(port: Int, group: InetSocketAddress, bind: (DatagramSocket) -> Unit): MulticastSocket? = runCatching {
        MulticastSocket(null as java.net.SocketAddress?).also { s ->
            track(s)
            s.reuseAddress = true
            s.bind(InetSocketAddress(port))
            bind(s)
            s.joinGroup(group, iface)
        }
    }.onFailure { Log.w(TAG, "listener $port: $it") }.getOrNull()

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
                // Only what comes from the local network (a TV, a box): anything else is dropped.
                if (!LanAddress.isLocal(p.address)) continue
                runCatching { onPacket(p) }.onFailure { Log.w(TAG, "$name packet: $it") }
            }
        }
    }

    override fun sendMdns(packet: ByteArray) {
        mdnsQuery?.send(DatagramPacket(packet, packet.size, mdnsGroup))
    }

    override fun sendSsdp(packet: ByteArray) {
        ssdpSearch?.send(DatagramPacket(packet, packet.size, ssdpGroup))
    }

    override fun sendMdnsTo(ip: String, packet: ByteArray) {
        val address = LanAddress.parseIpv4(ip)?.takeIf { LanAddress.isLocal(it) } ?: return
        mdnsQuery?.send(DatagramPacket(packet, packet.size, InetSocketAddress(address, Mdns.PORT)))
    }

    override fun airplayInfo(ip: String, port: Int): ByteArray? {
        val address = LanAddress.parseIpv4(ip)?.takeIf { LanAddress.isLocal(it) } ?: return null
        return runCatching { tcp().use { s -> AirPlayInfoFetch.get(s, InetSocketAddress(address, port)) } }
            .onFailure { Log.d(TAG, "airplay info $ip: $it") }.getOrNull()
    }

    override fun httpGet(url: String): String? = http.get(url)

    override fun httpSoap(url: String, soapAction: String, body: String): String? = http.soap(url, soapAction, body)

    override fun close() {
        val all = synchronized(sockets) {
            closed = true
            sockets.toList().also { sockets.clear() }
        }
        all.forEach { s -> runCatching { (s as Closeable).close() } }
    }

    companion object {
        private const val TAG = "AllcastLan"

        /**
         * Opens the sockets on the interface [ifaceName] (the Wi-Fi network's), each bound with [bind]; incoming
         * datagrams go to [sink]. Blocking: call it on an IO thread.
         */
        fun open(
            ifaceName: String?,
            bind: (DatagramSocket) -> Unit,
            http: LanHttp,
            sink: LanSink,
            tcp: () -> Socket = { Socket() },
        ): LanSockets {
            val iface = ifaceName?.let { runCatching { NetworkInterface.getByName(it) }.getOrNull() }
            return LanSockets(iface, http, sink, tcp).also { it.open(bind) }
        }
    }
}
