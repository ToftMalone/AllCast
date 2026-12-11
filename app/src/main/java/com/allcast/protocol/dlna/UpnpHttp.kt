package com.allcast.protocol.dlna

import com.allcast.discovery.LanAddress
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.Charset
import java.util.Locale

/** An HTTP answer read whole: status, headers (names lower-cased), body. */
class HttpReply(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]

    val text: String get() = String(body, charsetOf(header("content-type")))

    private fun charsetOf(contentType: String?): Charset {
        val name = contentType?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substringAfter('=')?.trim('"', '\'', ' ')
        return name?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
    }
}

/** An HTTP answer whose body is still to be read from [body] (the media proxy streams it). Close it when done. */
class HttpStreamReply internal constructor(
    val status: Int,
    val headers: Map<String, String>,
    val body: InputStream,
    private val socket: Socket,
) : Closeable {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]
    override fun close() = runCatching { socket.close() }.let { }
}

/** The renderer's address is not a literal local one: nothing is sent beyond the LAN. */
class NotLocalException(url: String) : IOException("not a local address: $url")

/**
 * The plain HTTP/1.1 client of the DLNA control point: SOAP actions, descriptions, SCPDs, and the media proxy's
 * fetches from Allcast's own server. One connection per request (`Connection: close`), which every TV handles; short
 * timeouts; bodies capped at [maxBytes]. A raw socket rather than HttpURLConnection, for exact control of what TVs
 * see (header names and order, `M-POST`, HTTP/1.1 framing) and to read the body of a 500 (a SOAP fault).
 *
 * Only URLs whose host is a literal local address are fetched ([LanAddress.isLocalUrl]): a name is never resolved.
 * [socketFactory] gives an unconnected socket (in the app, one bound to the Wi-Fi network).
 */
class UpnpHttp(
    private val socketFactory: () -> Socket = { Socket() },
    private val connectTimeoutMs: Int = 3000,
    private val readTimeoutMs: Int = 5000,
    private val maxBytes: Int = 1 shl 20,
    val userAgent: String = USER_AGENT,
) {
    /** A complete request; throws IOException (SocketTimeoutException on a timeout, [NotLocalException]). */
    fun request(method: String, url: String, headers: List<Pair<String, String>> = emptyList(), body: ByteArray? = null): HttpReply {
        open(method, url, headers, body).use { r ->
            val bytes = readBody(r.body, r.headers)
            return HttpReply(r.status, r.headers, bytes)
        }
    }

    fun get(url: String): HttpReply = request("GET", url)

    /** Sends a request and returns once the status line and headers are read; the body is left to the caller. */
    fun open(method: String, url: String, headers: List<Pair<String, String>> = emptyList(), body: ByteArray? = null): HttpStreamReply {
        if (!LanAddress.isLocalUrl(url)) throw NotLocalException(url)
        val uri = URI(url)
        val host = uri.host
        val port = if (uri.port > 0) uri.port else 80
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        val socket = socketFactory()
        try {
            socket.connect(InetSocketAddress(host.removePrefix("[").removeSuffix("]"), port), connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            socket.tcpNoDelay = true
            val out = socket.getOutputStream()
            out.write(requestHead(method, path, hostHeader(host, port), headers, body).toByteArray(Charsets.ISO_8859_1))
            if (body != null) out.write(body)
            out.flush()
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            var status: Int
            var head: Map<String, String>
            do {
                // 100 Continue (never asked for, but tolerated) is followed by the real answer.
                val statusLine = readLine(input) ?: throw IOException("no answer")
                val parts = statusLine.split(' ', limit = 3)
                if (parts.size < 2 || !parts[0].startsWith("HTTP/")) throw IOException("bad status line")
                status = parts[1].toIntOrNull() ?: throw IOException("bad status")
                head = readHeaders(input)
            } while (status == 100)
            return HttpStreamReply(status, head, if (method == "HEAD") InputStream.nullInputStream() else bodyStream(input, head), socket)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e as? IOException ?: IOException(e)
        }
    }

    private fun hostHeader(host: String, port: Int) = if (port == 80) host else "$host:$port"

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().removeSuffix("\r")
            if (sb.length > 16 * 1024) throw IOException("line too long")
            sb.append(c.toChar())
        }
    }

    private fun readHeaders(input: InputStream): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        var total = 0
        while (true) {
            val l = readLine(input) ?: break
            if (l.isEmpty()) break
            total += l.length
            if (total > 64 * 1024) throw IOException("headers too long")
            val colon = l.indexOf(':')
            if (colon <= 0) continue
            val k = l.substring(0, colon).trim().lowercase(Locale.ROOT)
            val v = l.substring(colon + 1).trim()
            headers[k] = headers[k]?.let { "$it, $v" } ?: v
        }
        return headers
    }

    /** The body as the headers frame it: chunked, a Content-Length, or until the connection closes. */
    private fun bodyStream(input: InputStream, headers: Map<String, String>): InputStream {
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) return ChunkedInput(input)
        val length = headers["content-length"]?.trim()?.toLongOrNull()
        return if (length != null) BoundedInput(input, length) else input
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val declared = headers["content-length"]?.trim()?.toLongOrNull()
        if (declared != null && declared > maxBytes) throw IOException("body too long")
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) throw IOException("body too long")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        const val USER_AGENT = "Android UPnP/1.1 Allcast/1.0"

        /** The request line and headers, in the order written (tests check them byte for byte). */
        fun requestHead(method: String, path: String, host: String, headers: List<Pair<String, String>>, body: ByteArray?, userAgent: String = USER_AGENT): String {
            val sb = StringBuilder()
            sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            sb.append("HOST: ").append(host).append("\r\n")
            for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
            if (body != null) sb.append("CONTENT-LENGTH: ").append(body.size).append("\r\n")
            sb.append("USER-AGENT: ").append(userAgent).append("\r\n")
            sb.append("CONNECTION: close\r\n\r\n")
            return sb.toString()
        }
    }
}

/** Reads at most [length] bytes of [input]. */
private class BoundedInput(private val input: InputStream, private var left: Long) : InputStream() {
    override fun read(): Int {
        if (left <= 0) return -1
        val c = input.read()
        if (c >= 0) left--
        return c
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
    }
}

/** HTTP/1.1 chunked transfer coding, decoded (RFC 9112 §7.1); trailers skipped. */
private class ChunkedInput(private val input: InputStream) : InputStream() {
    private var left = 0L
    private var done = false

    private fun line(): String {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("chunked body cut short")
            if (c == '\n'.code) return sb.toString().trim()
            if (sb.length > 1024) throw IOException("chunk line too long")
            sb.append(c.toChar())
        }
    }

    private fun next(): Boolean {
        if (done) return false
        if (left > 0) return true
        val size = line().substringBefore(';').trim().toLongOrNull(16) ?: throw IOException("bad chunk size")
        if (size == 0L) {
            while (line().isNotEmpty()) Unit
            done = true
            return false
        }
        left = size
        return true
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!next()) return -1
        val n = input.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) throw IOException("chunked body cut short")
        left -= n
        if (left == 0L) line()
        return n
    }
}
