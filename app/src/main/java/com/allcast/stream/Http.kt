package com.allcast.stream

import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A request the local server received. Header names are lower-cased; [path] is the decoded path, query removed. */
class HttpRequest(
    val method: String,
    val target: String,
    val path: String,
    val query: String?,
    val version: String,
    val headers: Map<String, String>,
    val remote: InetAddress,
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]

    val isHead: Boolean get() = method == "HEAD"

    /** HTTP/1.1 keeps the connection unless told to close; HTTP/1.0 closes unless told to keep it. */
    val keepAlive: Boolean
        get() {
            val c = header("connection")?.lowercase(Locale.ROOT).orEmpty()
            return if (version == "HTTP/1.0") "keep-alive" in c else "close" !in c
        }

    val isHttp10: Boolean get() = version == "HTTP/1.0"

    /** It announces a body (Content-Length above 0, or Transfer-Encoding): never read, its connection closes once answered. */
    val hasBody: Boolean
        get() = header("transfer-encoding") != null || (header("content-length")?.trim()?.let { it != "0" } ?: false)
}

/**
 * What the server did with one request of a lease, for the technical journal (HttpLease.requestListener): [name] is
 * the path inside the lease (its token left out), [bytes] the body bytes written, [open] true for the head of a body
 * still being written (a live stream: its record with [open] false comes when it ends).
 *
 * [length] tells a body the client left early ([bytes] below it) from a whole one.
 *
 * [stray]: a request no lease answered (unknown or missing token, `/`, an unreadable request). It
 * goes to every open lease, with an empty [name] (the path may hold another lease's token) and, for an unreadable
 * request, method `?` and no headers.
 */
class HttpLog(
    val client: InetAddress,
    val method: String,
    val name: String,
    val range: String?,
    val status: Int,
    val bytes: Long,
    val durationMs: Long,
    val userAgent: String?,
    val version: String,
    val open: Boolean,
    val stray: Boolean = false,
    /** The body length the answer declared (Content-Length), -1 when it had none (a live stream, no answer). */
    val length: Long = -1,
)

/**
 * [s] fit for the technical journal: printable ASCII only (anything else, line breaks and escapes included, becomes
 * `?`), at most [max] characters (`…` past it). A client's header (User-Agent, Range) is the client's own text.
 */
fun journalSafe(s: String, max: Int = 80): String {
    val clean = buildString(minOf(s.length, max)) { for (c in s.take(max)) append(if (c in ' '..'~') c else '?') }
    return if (s.length > max) "$clean…" else clean
}

/**
 * Something the server serves at a path of a lease ([HttpLease.publish]). [serve] answers the request through the
 * exchange: exactly one of its `send…` calls. It runs on the connection's own thread and
 * may block (a live stream writes until its reader leaves).
 */
fun interface HttpResource {
    fun serve(exchange: HttpExchange)
}

/** The response side of one request, on a connection the server owns. */
class HttpExchange internal constructor(
    val request: HttpRequest,
    private val output: OutputStream,
    internal val socket: Socket,
) {
    /**
     * Whether the connection may carry another request once this one is answered. Never after a request with a body:
     * the server only serves GET and HEAD, and reading a body a client may never send would hold its place.
     */
    internal var keepAlive = request.keepAlive && !request.hasBody
        private set

    /** The connection closes once this request is answered (call it before the response). */
    internal fun closeAfterResponse() {
        keepAlive = false
    }
    internal var responded = false
        private set

    /** The lease the request was for, and the path inside it (set by the server before the resource answers). */
    internal var lease: HttpLease? = null
    internal var leaseName: String = ""

    /** The status sent, 0 before the head. */
    internal var status = 0
        private set

    /** Body bytes written so far (headers and chunk framing left out). */
    @Volatile internal var bodyBytes = 0L
        private set

    /** Called once the head of a body of unknown length (a streamed file) is written. */
    internal var onOpenBody: (() -> Unit)? = null

    /** The Content-Length of the answer, -1 when it has none. */
    internal var declaredLength = -1L
        private set

    private fun counted(out: OutputStream): OutputStream = object : OutputStream() {
        override fun write(b: Int) { out.write(b); bodyBytes++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); bodyBytes += len }
        override fun flush() = out.flush()
    }

    /** A complete response: [body] (not written for HEAD), its length in Content-Length. */
    fun send(status: Int, headers: Map<String, String> = emptyMap(), body: ByteArray? = null) {
        val b = body ?: ByteArray(0)
        sendFixed(status, headers, b.size.toLong()) { it.write(b) }
    }

    /** A response of [length] bytes written by [write] (not called for HEAD). */
    fun sendFixed(status: Int, headers: Map<String, String>, length: Long, write: (OutputStream) -> Unit) {
        declaredLength = length
        writeHead(status, headers + ("Content-Length" to length.toString()), close = !keepAlive)
        if (!request.isHead && length > 0) write(counted(output))
        output.flush()
    }

    /**
     * A body of unknown length: chunked on HTTP/1.1 when [chunked], else delimited by closing the connection (always
     * for HTTP/1.0 clients, which do not know chunked encoding). [write] gets a stream that frames what it is given; it
     * returns when the body is over.
     */
    fun sendStream(status: Int, headers: Map<String, String>, chunked: Boolean, write: (OutputStream) -> Unit) {
        val useChunked = chunked && !request.isHttp10
        if (!useChunked) keepAlive = false
        val h = if (useChunked) headers + ("Transfer-Encoding" to "chunked") else headers
        writeHead(status, h, close = !keepAlive)
        output.flush()
        if (request.isHead) return
        onOpenBody?.invoke()
        if (useChunked) {
            val c = ChunkedOutput(output)
            write(counted(c))
            c.finish()
        } else {
            write(counted(output))
        }
        output.flush()
    }

    private fun writeHead(status: Int, headers: Map<String, String>, close: Boolean) {
        check(!responded) { "already answered" }
        responded = true
        this.status = status
        val sb = StringBuilder()
        sb.append(if (request.isHttp10) "HTTP/1.0 " else "HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n")
        val all = LinkedHashMap<String, String>()
        all["Server"] = SERVER_NAME
        all["Date"] = httpDate()
        all.putAll(headers)
        all["Connection"] = if (close) "close" else "keep-alive"
        for ((k, v) in all) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    companion object {
        const val SERVER_NAME = "Allcast"

        fun reason(status: Int): String = when (status) {
            200 -> "OK"
            204 -> "No Content"
            206 -> "Partial Content"
            302 -> "Found"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            413 -> "Payload Too Large"
            416 -> "Range Not Satisfiable"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Status"
        }

        private val dateFormat = ThreadLocal.withInitial {
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
        }

        fun httpDate(ms: Long = System.currentTimeMillis()): String = dateFormat.get()!!.format(Date(ms))
    }
}

/** HTTP/1.1 chunked transfer coding (RFC 9112 §7.1) over [out]; [finish] writes the last chunk. */
internal class ChunkedOutput(private val out: OutputStream) : OutputStream() {
    private var finished = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len == 0) return
        out.write((Integer.toHexString(len) + "\r\n").toByteArray(Charsets.ISO_8859_1))
        out.write(b, off, len)
        out.write(CRLF)
    }

    override fun flush() = out.flush()

    fun finish() {
        if (finished) return
        finished = true
        out.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private companion object {
        val CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte())
    }
}

/** What a `Range` header asks of a resource of a known size (RFC 9110 §14). Only single byte ranges are honoured. */
sealed interface ByteRange {
    /** No range, an ignored one (another unit, several ranges, bad syntax): the whole resource, 200. */
    data object Full : ByteRange

    /** Bytes [start]..[endInclusive], 206. */
    data class Part(val start: Long, val endInclusive: Long) : ByteRange {
        val length: Long get() = endInclusive - start + 1
    }

    /** A range that starts past the end: 416. */
    data object Unsatisfiable : ByteRange

    companion object {
        fun parse(header: String?, size: Long): ByteRange {
            val h = header?.trim() ?: return Full
            if (!h.startsWith("bytes=", ignoreCase = true)) return Full
            val spec = h.substring(6).trim()
            // Several ranges would need multipart/byteranges: serving the whole resource is allowed instead.
            if (',' in spec) return Full
            val dash = spec.indexOf('-')
            if (dash < 0) return Full
            val a = spec.substring(0, dash).trim()
            val b = spec.substring(dash + 1).trim()
            if (a.isEmpty()) {
                // Suffix range: the last n bytes.
                val n = b.toLongOrNull()?.takeIf { b.all(Char::isDigit) } ?: return Full
                if (n == 0L || size == 0L) return Unsatisfiable
                return Part((size - n).coerceAtLeast(0), size - 1)
            }
            if (!a.all(Char::isDigit) || (b.isNotEmpty() && !b.all(Char::isDigit))) return Full
            val start = a.toLongOrNull() ?: return Full
            val end = if (b.isEmpty()) null else (b.toLongOrNull() ?: return Full)
            if (end != null && end < start) return Full
            if (start >= size) return Unsatisfiable
            return Part(start, minOf(end ?: (size - 1), size - 1))
        }
    }
}
