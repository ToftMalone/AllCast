package com.allcast.stream

import com.allcast.discovery.LanAddress
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Allcast's own small HTTP/1.1 server (docs/cast-core.md §3): what TVs fetch from the phone.
 *
 * - Listens on [bindAddress] only (the Wi-Fi interface's IPv4 in the app, loopback in the tests), on [preferredPort]
 *   or, when taken, on a port the system picks.
 * - Everything lives under a lease's random token (`/<token>/<name>`, [HttpLease]): an unknown token is 403, an
 *   unknown name 404.
 * - Clients outside the local network are refused ([clientFilter], LanAddress.isLocal by default); a lease made for a
 *   peer answers that address only.
 * - GET and HEAD (other methods: 405; no CORS, the TVs' own players fetch, never a web page); a request with a body is
 *   answered then its connection closed, its body never read, and so is a stray request (403). Keep-alive otherwise; one thread per connection, at most
 *   [maxConnections], [maxPerClient] of them from one address; a request's head must come whole within
 *   [headerTimeoutMs].
 * - A new connection over a limit first takes the place of an idle one (waiting for its next request), the oldest of
 *   its address (or of all, for [maxConnections]): connections a host leaves open cannot keep the TV out.
 */
class HttpServer(
    val bindAddress: InetAddress,
    private val preferredPort: Int = 0,
    private val clientFilter: (InetAddress) -> Boolean = LanAddress::isLocal,
    private val maxConnections: Int = 32,
    private val idleTimeoutMs: Int = 20_000,
    private val maxPerClient: Int = 8,
    private val headerTimeoutMs: Int = 10_000,
) : Closeable {
    /** A connection, idle while it waits for (or reads) a request's head, busy while one is answered. */
    private class Conn(val socket: Socket, val since: Long) {
        val address: InetAddress get() = socket.inetAddress
        val state = AtomicInteger(IDLE)
    }

    private var socket: ServerSocket? = null
    private val leases = ConcurrentHashMap<String, HttpLease>()
    private val connections = ConcurrentHashMap.newKeySet<Conn>()
    @Volatile private var running = false

    /** The port it listens on, once started. */
    val port: Int get() = socket?.localPort ?: -1

    /** `http://<address>:<port>`. */
    val origin: String get() = "http://${hostLiteral(bindAddress)}:$port"

    /** Starts listening; false when no port could be bound. */
    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val s = bind(preferredPort) ?: (if (preferredPort != 0) bind(0) else null) ?: return false
        socket = s
        running = true
        Thread({ acceptLoop(s) }, "allcast-http-accept").apply { isDaemon = true }.start()
        return true
    }

    private fun bind(port: Int): ServerSocket? = runCatching {
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, port), 32)
        }
    }.getOrNull()

    /**
     * A new namespace with its own random token. With a [peer] (the TV it is for), only that address is answered:
     * another host that learnt the token (the delayed stream's URL goes in clear on the Wi-Fi) gets a 403.
     */
    fun lease(peer: InetAddress? = null): HttpLease {
        val l = HttpLease(this, newToken(), peer)
        leases[l.token] = l
        return l
    }

    internal fun release(lease: HttpLease) {
        leases.remove(lease.token)
    }

    val leaseCount: Int get() = leases.size

    override fun close() {
        running = false
        runCatching { socket?.close() }
        connections.forEach { runCatching { it.socket.close() } }
        connections.clear()
        leases.clear()
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                if (running) continue else break
            }
            if (!clientFilter(client.inetAddress)) {
                // Not from the local network: nothing is served beyond it.
                refuse(client, 403)
                continue
            }
            val from = client.inetAddress
            val ok = (connections.count { sameHost(it.address, from) } < maxPerClient || evictIdle { sameHost(it.address, from) }) &&
                (connections.size < maxConnections || evictIdle { true })
            if (!ok) {
                // Every connection is held and busy (a TV that keeps stalled ones open?): the journal says so.
                refuse(client, 503)
                reportUnreadable(from, 503)
                continue
            }
            val conn = Conn(client, System.nanoTime())
            connections.add(conn)
            Thread({
                try {
                    serveConnection(conn)
                } finally {
                    connections.remove(conn)
                    runCatching { client.close() }
                }
            }, "allcast-http").apply { isDaemon = true }.start()
        }
    }

    /** Closes the oldest idle connection that [which] picks, to make room; false when there is none. */
    private fun evictIdle(which: (Conn) -> Boolean): Boolean {
        val victim = connections.filter { which(it) && it.state.get() == IDLE }.sortedBy { it.since }
            .firstOrNull { it.state.compareAndSet(IDLE, EVICTED) } ?: return false
        connections.remove(victim)
        runCatching { victim.socket.close() }
        return true
    }

    private fun refuse(client: Socket, status: Int) {
        runCatching {
            client.soTimeout = 2000
            val msg = "HTTP/1.1 $status ${HttpExchange.reason(status)}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(msg.toByteArray(Charsets.ISO_8859_1))
            client.getOutputStream().flush()
        }
        runCatching { client.close() }
    }

    private fun serveConnection(conn: Conn) {
        val client = conn.socket
        client.tcpNoDelay = true
        client.soTimeout = idleTimeoutMs
        val input = BufferedInputStream(client.getInputStream(), 16 * 1024)
        val output = BufferedOutputStream(client.getOutputStream(), 64 * 1024)
        while (running && !client.isClosed) {
            val request = try {
                readRequest(input, client) ?: return
            } catch (e: HeaderTooLarge) {
                runCatching { simple(output, 431) }
                reportUnreadable(client.inetAddress, 431)
                return
            } catch (e: BadRequest) {
                runCatching { simple(output, 400) }
                reportUnreadable(client.inetAddress, 400)
                return
            } catch (e: SocketTimeoutException) {
                return
            } catch (e: IOException) {
                return
            }
            // Taken for a new connection while the head came: this one is closed.
            if (!conn.state.compareAndSet(IDLE, BUSY)) return
            val exchange = HttpExchange(request, output, client)
            val started = System.nanoTime()
            try {
                // A live body can last as long as the reader stays: no read timeout once a request is being answered.
                // (A request body is never read: its connection closes once answered, HttpExchange.keepAlive.)
                client.soTimeout = 0
                dispatch(exchange)
                if (!exchange.responded) exchange.send(500)
                output.flush()
            } catch (e: SocketException) {
                return
            } catch (e: IOException) {
                return
            } catch (e: RuntimeException) {
                if (!exchange.responded) runCatching { exchange.send(500) }
                return
            } finally {
                report(exchange, started, open = false)
            }
            if (!exchange.keepAlive) return
            client.soTimeout = idleTimeoutMs
            conn.state.set(IDLE)
        }
    }

    private fun simple(output: java.io.OutputStream, status: Int) {
        output.write("HTTP/1.1 $status ${HttpExchange.reason(status)}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        output.flush()
    }

    private fun dispatch(x: HttpExchange) {
        val r = x.request
        val path = r.path
        val rest = path.removePrefix("/")
        // A lease made for a peer answers that address only: another one is a stray request (403, in the journal).
        val lease = (if (rest.isEmpty()) null else leases[rest.substringBefore('/')])
            ?.takeIf { l -> l.peer == null || sameHost(l.peer, r.remote) }
        if (lease != null) {
            x.lease = lease
            x.leaseName = if ('/' in rest) rest.substringAfter('/') else ""
        }
        // A stray request gets one small answer and its connection closes: a host that pipelines requests and never
        // reads the answers cannot leave a connection blocked in write() (no write timeout) and keep its place.
        if (lease == null) {
            x.closeAfterResponse()
            x.send(403)
            return
        }
        val started = System.nanoTime()
        x.onOpenBody = { report(x, started, open = true) }
        val resource = lease.resource(x.leaseName)
        if (resource == null) {
            x.send(404)
            return
        }
        resource.serve(x)
    }

    /**
     * Tells the request's lease what was answered (its journal), or every open lease when none answered it (HttpLog.
     * stray: the path left out); never lets a listener break the connection.
     */
    private fun report(x: HttpExchange, startedNs: Long, open: Boolean) {
        val r = x.request
        val lease = x.lease
        val log = HttpLog(
            client = r.remote,
            method = r.method,
            name = if (lease != null) x.leaseName else "",
            range = r.header("range"),
            status = x.status,
            bytes = if (open) 0 else x.bodyBytes,
            durationMs = (System.nanoTime() - startedNs) / 1_000_000,
            userAgent = r.header("user-agent"),
            version = r.version,
            open = open,
            stray = lease == null,
            length = x.declaredLength,
        )
        if (lease != null) tell(lease, log) else leases.values.forEach { tell(it, log) }
    }

    private fun reportUnreadable(client: InetAddress, status: Int) {
        val log = HttpLog(client, "?", "", null, status, 0, 0, null, "?", open = false, stray = true)
        leases.values.forEach { tell(it, log) }
    }

    private fun tell(lease: HttpLease, log: HttpLog) {
        val listener = lease.requestListener ?: return
        runCatching { listener(log) }
    }

    private class HeaderTooLarge : IOException()
    private class BadRequest : IOException()

    /**
     * Reads a request line and its headers; null when the connection closed before a request. From its first byte the
     * head must come whole within [headerTimeoutMs] (a host sending it a byte at a time keeps no place for long).
     */
    private fun readRequest(input: InputStream, client: Socket): HttpRequest? {
        val remote = client.inetAddress
        var total = 0
        var deadline = 0L
        fun line(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else throw BadRequest()
                if (total == 0) {
                    deadline = System.nanoTime() + headerTimeoutMs * 1_000_000L
                    client.soTimeout = headerTimeoutMs
                } else if (System.nanoTime() > deadline) {
                    throw SocketTimeoutException("request head too slow")
                }
                total++
                if (total > MAX_HEADER_BYTES) throw HeaderTooLarge()
                if (c == '\n'.code) return sb.toString().removeSuffix("\r")
                sb.append(c.toChar())
            }
        }
        var first = line() ?: return null
        // Tolerate empty lines between keep-alive requests.
        while (first.isEmpty()) first = line() ?: return null
        val parts = first.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw BadRequest()
        // A method is a short word (it goes to the journal): anything else is not HTTP.
        if (parts[0].length !in 1..MAX_METHOD || !parts[0].all { it in 'A'..'Z' || it in 'a'..'z' }) throw BadRequest()
        val headers = HashMap<String, String>()
        while (true) {
            val l = line() ?: throw BadRequest()
            if (l.isEmpty()) break
            val colon = l.indexOf(':')
            if (colon <= 0) throw BadRequest()
            val key = l.substring(0, colon).trim().lowercase(Locale.ROOT)
            val value = l.substring(colon + 1).trim()
            headers[key] = headers[key]?.let { "$it, $value" } ?: value
        }
        val target = parts[1]
        val rawPath = target.substringBefore('?')
        val query = if ('?' in target) target.substringAfter('?') else null
        val path = runCatching { URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8") }.getOrElse { throw BadRequest() }
        return HttpRequest(parts[0].uppercase(Locale.ROOT), target, path, query, parts[2], headers, remote)
    }

    companion object {
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_METHOD = 16
        private const val IDLE = 0
        private const val BUSY = 1
        private const val EVICTED = 2

        /** The same host: IPv4 compared by its 4 bytes, an IPv4-mapped IPv6 address as the IPv4 it maps. */
        fun sameHost(a: InetAddress, b: InetAddress): Boolean = v4Bytes(a).contentEquals(v4Bytes(b))

        private fun v4Bytes(a: InetAddress): ByteArray {
            val b = a.address
            val mapped = b.size == 16 && (0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xff.toByte() && b[11] == 0xff.toByte()
            return if (mapped) b.copyOfRange(12, 16) else b
        }
        private val random = SecureRandom()

        /** 128 random bits, hex. */
        fun newToken(): String {
            val b = ByteArray(16)
            random.nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }

        fun hostLiteral(a: InetAddress): String = a.hostAddress.orEmpty().let { if (':' in it) "[${it.substringBefore('%')}]" else it }
    }
}

/**
 * One session's namespace on the server (docs/cast-core.md §3): `http://<ip>:<port>/<token>/<name>`. The token is
 * random and unguessable, so another host of the LAN cannot list or fetch what a session serves. [close] removes
 * everything it published.
 */
class HttpLease internal constructor(
    private val server: HttpServer,
    val token: String,
    /** The only address answered, when the lease was made for one (HttpServer.lease). */
    val peer: InetAddress? = null,
) : Closeable {
    private val resources = ConcurrentHashMap<String, HttpResource>()
    private val closeListeners = mutableListOf<() -> Unit>()

    /** Told of every request this lease answers (the technical journal); called on the connection's thread. */
    @Volatile var requestListener: ((HttpLog) -> Unit)? = null

    /** Told of every [publish]: the name and the URL handed out. */
    @Volatile var publishListener: ((name: String, url: String) -> Unit)? = null
    @Volatile var closed = false
        private set

    /** `http://<ip>:<port>/<token>/`. */
    val baseUrl: String get() = "${server.origin}/$token/"

    /** The address the server listens on (the phone on the Wi-Fi). */
    val address: InetAddress get() = server.bindAddress

    val port: Int get() = server.port

    /** Serves [resource] at [name] (may contain `/`; "" is the lease's root page). Returns its URL. */
    fun publish(name: String, resource: HttpResource): String {
        check(!closed) { "lease closed" }
        resources[name] = resource
        val u = url(name)
        publishListener?.let { l -> runCatching { l(name, u) } }
        return u
    }

    fun unpublish(name: String) {
        (resources.remove(name) as? Closeable)?.let { runCatching { it.close() } }
    }

    fun url(name: String): String = baseUrl + name.split('/').joinToString("/") { encodeSegment(it) }

    internal fun resource(name: String): HttpResource? = resources[name]

    /** Called once when the lease closes (the owner of the server stops it when none is left). */
    fun onClose(listener: () -> Unit) = synchronized(closeListeners) { closeListeners += listener }

    override fun close() {
        if (closed) return
        closed = true
        resources.values.forEach { (it as? Closeable)?.let { c -> runCatching { c.close() } } }
        resources.clear()
        server.release(this)
        synchronized(closeListeners) { closeListeners.toList() }.forEach { runCatching { it() } }
    }

    private fun encodeSegment(s: String): String =
        java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
