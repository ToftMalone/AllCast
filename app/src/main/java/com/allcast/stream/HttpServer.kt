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
 * Allcast's own small HTTP/1.1 server (docs/cast-core.md §3): what TVs and browsers fetch from the phone.
 *
 * - Listens on [bindAddress] only (the Wi-Fi interface's IPv4 in the app, loopback in the tests), on [preferredPort]
 *   or, when taken, on a port the system picks.
 * - Everything lives under a lease's random token (`/<token>/<name>`, [HttpLease]): an unknown token is 403, an
 *   unknown name 404. A lease may claim the root (`/` redirects to its token), for the browser mode's typed address.
 * - Clients outside the local network are refused ([clientFilter], LanAddress.isLocal by default).
 * - GET, HEAD and CORS preflights; keep-alive; one thread per connection, at most [maxConnections].
 */
class HttpServer(
    val bindAddress: InetAddress,
    private val preferredPort: Int = 0,
    private val clientFilter: (InetAddress) -> Boolean = LanAddress::isLocal,
    private val maxConnections: Int = 32,
    private val idleTimeoutMs: Int = 20_000,
) : Closeable {
    private var socket: ServerSocket? = null
    private val leases = ConcurrentHashMap<String, HttpLease>()
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val active = AtomicInteger()
    @Volatile private var rootToken: String? = null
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

    /** A new namespace with its own random token. */
    fun lease(): HttpLease {
        val l = HttpLease(this, newToken())
        leases[l.token] = l
        return l
    }

    internal fun release(lease: HttpLease) {
        leases.remove(lease.token)
        if (rootToken == lease.token) rootToken = null
    }

    internal fun claimRoot(lease: HttpLease) {
        rootToken = lease.token
    }

    val leaseCount: Int get() = leases.size

    /**
     * The resource [url] names when it is one of this server's own (`<origin>/<token>/<name>`, any lease), else null: a
     * resource can answer with another one's bytes in-process, rather than fetching them again over a socket.
     */
    internal fun resolve(url: String): HttpResource? {
        val prefix = "$origin/"
        if (!url.startsWith(prefix)) return null
        val raw = url.substring(prefix.length).substringBefore('?').substringBefore('#')
        val path = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: return null
        val lease = leases[path.substringBefore('/')] ?: return null
        if ('/' !in path) return null
        return lease.resource(path.substringAfter('/'))
    }

    override fun close() {
        running = false
        runCatching { socket?.close() }
        connections.forEach { runCatching { it.close() } }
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
            if (active.incrementAndGet() > maxConnections) {
                active.decrementAndGet()
                // Every connection is held (a TV that keeps stalled ones open?): the journal says so.
                val from = client.inetAddress
                refuse(client, 503)
                reportUnreadable(from, 503)
                continue
            }
            connections.add(client)
            Thread({
                try {
                    serveConnection(client)
                } finally {
                    connections.remove(client)
                    active.decrementAndGet()
                    runCatching { client.close() }
                }
            }, "allcast-http").apply { isDaemon = true }.start()
        }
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

    private fun serveConnection(client: Socket) {
        client.tcpNoDelay = true
        client.soTimeout = idleTimeoutMs
        val input = BufferedInputStream(client.getInputStream(), 16 * 1024)
        val output = BufferedOutputStream(client.getOutputStream(), 64 * 1024)
        while (running && !client.isClosed) {
            val request = try {
                readRequest(input, client.inetAddress) ?: return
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
            val exchange = HttpExchange(request, input, output, client)
            val started = System.nanoTime()
            try {
                // A live body can last as long as the reader stays: no read timeout once a request is being answered.
                client.soTimeout = 0
                dispatch(exchange)
                if (!exchange.responded) exchange.send(500)
                if (exchange.upgraded) return
                exchange.drainBody()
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
        val lease = if (rest.isEmpty()) null else leases[rest.substringBefore('/')]
        if (lease != null) {
            x.lease = lease
            x.leaseName = if ('/' in rest) rest.substringAfter('/') else ""
        }
        if (r.method == "OPTIONS") {
            // CORS preflight (a browser page, a Cast receiver's XHR with a Range header).
            x.send(
                204,
                mapOf(
                    "Access-Control-Allow-Methods" to "GET, HEAD, POST, OPTIONS",
                    "Access-Control-Allow-Headers" to (r.header("access-control-request-headers") ?: "Range, Content-Type"),
                    "Access-Control-Max-Age" to "600",
                ),
            )
            return
        }
        if (rest.isEmpty()) {
            val root = rootToken
            if (root != null) x.send(302, mapOf("Location" to "/$root/")) else x.send(403)
            return
        }
        if (lease == null) {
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
            each = x.logEach,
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

    /** Reads a request line and its headers; null when the connection closed before a request. */
    private fun readRequest(input: InputStream, remote: InetAddress): HttpRequest? {
        var total = 0
        fun line(): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else throw BadRequest()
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
class HttpLease internal constructor(private val server: HttpServer, val token: String) : Closeable {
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

    /**
     * The resource of this server [url] names (this lease's or another's), null when the URL is not this server's or
     * names nothing published now. For serving it again in-process under another name, with other headers.
     */
    fun localResource(url: String): HttpResource? = server.resolve(url)

    /** `http://<ip>:<port>/` redirects to this lease's root page (the browser mode's address, typed by hand). */
    fun claimRoot() = server.claimRoot(this)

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
