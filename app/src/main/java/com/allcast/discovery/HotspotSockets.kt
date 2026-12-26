package com.allcast.discovery

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL

/**
 * Discovery's sockets ([LanSockets]) on the phone's own hotspot [hotspot]; null when its interface is gone. Nothing can
 * leave by another network: the queries are bound to the phone's address there and sent through its interface, only what
 * comes from its prefix is read, and an HTTP request or an AirPlay probe goes to an address of that prefix only, from
 * that same address ([HotspotLink.tcp]). Where Android would send them elsewhere (a VPN that takes all of Allcast's
 * traffic, [HotspotLink.routed]), nothing opens and the link says it was refused ([LanLink.bindRefused]).
 */
internal fun openHotspotSockets(hotspot: HotspotLink, sink: LanSink): LanLink? {
    if (runCatching { NetworkInterface.getByName(hotspot.interfaceName) }.getOrNull() == null) return null
    val routed = hotspot.routed()
    val tcp = {
        // Asked again each time: a VPN may have started since.
        if (!hotspot.routed()) throw IOException("not routed through the hotspot")
        hotspot.tcp()
    }
    return LanSockets.open(
        hotspot.interfaceName,
        bind = { if (!routed) throw IOException("not routed through the hotspot") },
        http = LanHttp(open = { url ->
            if (LanAddress.parseIpv4(url.host)?.let { it in hotspot } != true) throw IOException("not on the hotspot")
            SocketHttpConnection(url, tcp)
        }),
        sink = sink.onHotspot(hotspot),
        tcp = tcp,
        linkAddresses = hotspot.prefixes,
        source = hotspot.address,
    )
}

/**
 * This sink for what comes from the phone's hotspot: a record announces only IPv4 addresses of the hotspot (there is no
 * other subnet behind it: the phone is its router).
 */
internal fun LanSink.onHotspot(hotspot: HotspotLink): LanSink = filtered { ip ->
    LanAddress.parseLiteral(ip).let { it !is Inet4Address || it in hotspot }
}

/** This sink for what comes from the Wi-Fi while [hotspot] is searched too: nobody there speaks for a device of it. */
internal fun LanSink.besideHotspot(hotspot: HotspotLink): LanSink = filtered { ip ->
    LanAddress.parseLiteral(ip).let { it == null || it !in hotspot }
}

/** This sink, where a record's address must also pass [allowed]. */
private fun LanSink.filtered(allowed: (String) -> Boolean): LanSink {
    val to = this
    return object : LanSink {
        override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String?, announced: (String) -> Boolean) =
            to.onMdns(data, length, legacyUnicast, from) { ip -> allowed(ip) && announced(ip) }

        override fun onSsdp(data: ByteArray, length: Int, from: String) = to.onSsdp(data, length, from)
    }
}

/**
 * The Wi-Fi network and the phone's own hotspot searched as one: a phone may be on a Wi-Fi (a hotel's) and share it with
 * its hotspot, the TV on either. Multicast questions go to both, a question or a request for one device to the link that
 * holds its address.
 */
internal class WifiAndHotspot(private val wifi: LanLink, private val shared: LanLink, private val hotspot: HotspotLink) : LanLink {
    private fun of(ip: String): LanLink = if (LanAddress.parseIpv4(ip)?.let { it in hotspot } == true) shared else wifi

    /** Runs [send] on both; one that fails does not keep the other from sending, and only both failing is a failure. */
    private fun both(send: (LanLink) -> Unit) {
        val a = runCatching { send(wifi) }
        val b = runCatching { send(shared) }
        if (a.isFailure && b.isFailure) a.getOrThrow()
    }

    override fun sendMdns(packet: ByteArray) = both { it.sendMdns(packet) }
    override fun sendSsdp(packet: ByteArray) = both { it.sendSsdp(packet) }
    override fun sendMdnsTo(ip: String, packet: ByteArray) = of(ip).sendMdnsTo(ip, packet)
    override fun httpGet(url: String): String? = of(runCatching { URL(url).host }.getOrNull().orEmpty()).httpGet(url)
    override fun airplayInfo(ip: String, port: Int): ByteArray? = of(ip).airplayInfo(ip, port)

    /** Refused only when neither can be searched: « a VPN keeps Allcast off » is said only when it is certain. */
    override val bindRefused: Boolean get() = wifi.bindRefused && shared.bindRefused
    override val canQuery: Boolean get() = wifi.canQuery || shared.canQuery

    override fun close() {
        runCatching { wifi.close() }
        runCatching { shared.close() }
    }
}

/**
 * One HTTP/1.1 GET over a socket [open]ed for it: HttpURLConnection cannot be told which socket to use, and on the
 * phone's hotspot it must leave from the phone's address there. Only what [LanHttp] uses of it is done: a literal IPv4
 * host (a name is never resolved), the headers, a body of known length, chunked or until the connection closes. LanHttp
 * keeps its own rules over it (local addresses, redirects, size).
 */
internal class SocketHttpConnection(url: URL, private val open: () -> Socket) : HttpURLConnection(url) {
    private val asked = LinkedHashMap<String, String>()
    private var socket: Socket? = null
    private var status = -1
    private var headers: List<Pair<String, String>> = emptyList()
    private var body: InputStream? = null

    override fun setRequestProperty(key: String, value: String) {
        asked[key] = value
    }

    override fun connect() {
        if (connected) return
        val host = LanAddress.parseIpv4(url.host) ?: throw IOException("not an address")
        val s = open()
        socket = s
        s.connect(InetSocketAddress(host, if (url.port == -1) url.defaultPort else url.port), connectTimeout)
        s.soTimeout = readTimeout
        connected = true
    }

    override fun getResponseCode(): Int {
        if (status == -1) exchange()
        return status
    }

    override fun getHeaderField(name: String?): String? {
        getResponseCode()
        return headers.lastOrNull { it.first.equals(name, ignoreCase = true) }?.second
    }

    override fun getInputStream(): InputStream {
        getResponseCode()
        return body ?: throw IOException("no body")
    }

    private fun exchange() {
        connect()
        val s = socket ?: throw IOException("closed")
        val host = url.host + if (url.port == -1) "" else ":${url.port}"
        // The path comes from the network (an SSDP answer, a redirect): it must not end the request's first line.
        if (url.file.any { it <= ' ' || it >= '\u007F' }) throw IOException("not a path")
        val request = buildString {
            append("GET ").append(url.file.ifEmpty { "/" }).append(" HTTP/1.1\r\nHost: ").append(host).append("\r\n")
            for ((k, v) in asked) append(k).append(": ").append(v).append("\r\n")
            append("\r\n")
        }
        s.getOutputStream().apply { write(request.toByteArray(Charsets.ISO_8859_1)); flush() }
        val input = s.getInputStream().buffered()
        val first = input.line().split(' ', limit = 3)
        val code = first.getOrNull(1)?.toIntOrNull()
        if (!first[0].startsWith("HTTP/1.") || code == null) throw IOException("not an HTTP answer")
        val all = ArrayList<Pair<String, String>>()
        while (true) {
            val line = input.line()
            if (line.isEmpty()) break
            if (all.size >= MAX_HEADERS) throw IOException("too many headers")
            all += line.substringBefore(':').trim() to line.substringAfter(':', "").trim()
        }
        headers = all
        fun header(name: String) = all.lastOrNull { it.first.equals(name, ignoreCase = true) }?.second
        val length = header("Content-Length")?.toLongOrNull()
        body = when {
            header("Transfer-Encoding").equals("chunked", ignoreCase = true) -> Chunked(input)
            length != null -> Sized(input, length)
            else -> input
        }
        status = code
    }

    /** One line, its CRLF (or LF) left out. */
    private fun InputStream.line(): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = read()
            if (b < 0) throw EOFException("the answer stops in its headers")
            if (b == '\n'.code) break
            if (out.size() >= MAX_LINE) throw IOException("line too long")
            out.write(b)
        }
        return out.toString(Charsets.ISO_8859_1.name()).removeSuffix("\r")
    }

    /** The first [left] bytes of [from]: a server may keep the connection open after them. */
    private open inner class Sized(protected val from: InputStream, protected var left: Long) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = from.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException("the body stops early")
            left -= n
            return n
        }
    }

    /** A chunked body, up to its last chunk (the trailers are not read). */
    private inner class Chunked(from: InputStream) : Sized(from, 0) {
        private var started = false
        private var over = false

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (over) return -1
            if (left == 0L) {
                if (started) from.line()
                started = true
                left = from.line().substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("not a chunk")
                if (left == 0L) {
                    over = true
                    return -1
                }
            }
            return super.read(b, off, len)
        }
    }

    override fun disconnect() {
        runCatching { socket?.close() }
    }

    override fun usingProxy() = false

    private companion object {
        const val MAX_LINE = 8 * 1024
        const val MAX_HEADERS = 100
    }
}
