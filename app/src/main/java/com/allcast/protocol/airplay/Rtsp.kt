package com.allcast.protocol.airplay

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/** Header lines in order, looked up without regard to case. */
class Headers(entries: List<Pair<String, String>> = emptyList()) {
    private val list = entries.toMutableList()
    val entries: List<Pair<String, String>> get() = list

    operator fun get(name: String): String? = list.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    fun set(name: String, value: String) {
        list.removeAll { it.first.equals(name, ignoreCase = true) }
        list += name to value
    }

    fun contains(name: String) = list.any { it.first.equals(name, ignoreCase = true) }

    override fun toString() = list.joinToString { "${it.first}: ${it.second}" }
}

/** A request on an AirPlay connection: RTSP/1.0 or HTTP/1.1 text, the same shape. */
class RtspRequest(
    val method: String,
    val uri: String,
    val protocol: String = RTSP_1_0,
    val headers: Headers = Headers(),
    val body: ByteArray = ByteArray(0),
) {
    override fun toString() = "$method $uri $protocol"

    companion object {
        const val RTSP_1_0 = "RTSP/1.0"
        const val HTTP_1_1 = "HTTP/1.1"
    }
}

class RtspResponse(
    val protocol: String,
    val status: Int,
    val reason: String,
    val headers: Headers = Headers(),
    val body: ByteArray = ByteArray(0),
) {
    val ok: Boolean get() = status in 200..299

    /** The body as a plist, null when it is empty or not one. */
    fun plist(): Any? = Plist.decodeOrNull(body)

    @Suppress("UNCHECKED_CAST")
    fun plistDict(): Map<String, Any?>? = plist() as? Map<String, Any?>

    override fun toString() = "$protocol $status $reason"
}

/** Formats and parses the text messages (pyatv `support/http.py`). */
object RtspCodec {
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_BODY_BYTES = 8 * 1024 * 1024

    fun format(r: RtspRequest): ByteArray {
        val sb = StringBuilder()
        sb.append(r.method).append(' ').append(r.uri).append(' ').append(r.protocol).append("\r\n")
        val hasLength = r.headers.contains("Content-Length")
        for ((k, v) in r.headers.entries) sb.append(k).append(": ").append(v).append("\r\n")
        if (!hasLength && r.body.isNotEmpty()) sb.append("Content-Length: ").append(r.body.size).append("\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8) + r.body
    }

    fun format(r: RtspResponse): ByteArray {
        val sb = StringBuilder()
        sb.append(r.protocol).append(' ').append(r.status).append(' ').append(r.reason).append("\r\n")
        val hasLength = r.headers.contains("Content-Length")
        for ((k, v) in r.headers.entries) sb.append(k).append(": ").append(v).append("\r\n")
        if (!hasLength) sb.append("Content-Length: ").append(r.body.size).append("\r\n")
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8) + r.body
    }

    /** A parsed head and the size of the whole message, or null while incomplete. */
    class Parsed(val startLine: List<String>, val headers: Headers, val body: ByteArray, val consumed: Int)

    /** Parses the first message in [buf] (up to [len]); null when more bytes are needed. Throws on garbage. */
    fun parse(buf: ByteArray, len: Int): Parsed? {
        val end = headerEnd(buf, len)
        if (end < 0) {
            if (len > MAX_HEADER_BYTES) throw IOException("header too long")
            return null
        }
        val head = String(buf, 0, end, Charsets.UTF_8)
        val lines = head.split("\r\n")
        val start = lines.first().split(' ', limit = 3)
        if (start.size < 2) throw IOException("bad start line: ${lines.first()}")
        val headers = Headers(
            lines.drop(1).filter { it.isNotEmpty() }.map { l ->
                val c = l.indexOf(':')
                if (c <= 0) throw IOException("bad header line")
                l.substring(0, c).trim() to l.substring(c + 1).trim()
            },
        )
        val length = headers["Content-Length"]?.trim()?.toIntOrNull() ?: 0
        if (length < 0 || length > MAX_BODY_BYTES) throw IOException("bad Content-Length")
        val bodyStart = end + 4
        if (len < bodyStart + length) return null
        return Parsed(start, headers, buf.copyOfRange(bodyStart, bodyStart + length), bodyStart + length)
    }

    fun toResponse(p: Parsed): RtspResponse {
        val s = p.startLine
        val status = s.getOrNull(1)?.toIntOrNull() ?: throw IOException("bad status line")
        return RtspResponse(s[0], status, s.getOrElse(2) { "" }, p.headers, p.body)
    }

    fun toRequest(p: Parsed): RtspRequest {
        val s = p.startLine
        if (s.size < 3) throw IOException("bad request line")
        return RtspRequest(s[0].uppercase(Locale.ROOT), s[1], s[2], p.headers, p.body)
    }

    private fun headerEnd(b: ByteArray, len: Int): Int {
        var i = 0
        while (i + 3 < len) {
            if (b[i] == '\r'.code.toByte() && b[i + 1] == '\n'.code.toByte() && b[i + 2] == '\r'.code.toByte() && b[i + 3] == '\n'.code.toByte()) return i
            i++
        }
        return -1
    }
}

/**
 * Reads and writes messages on one TCP stream, through a [HapCipher] once one is set. The cipher is switched on
 * between two exchanges (after pair-verify M4), so no plaintext is ever left half read.
 */
class MessageStream(private val input: InputStream, private val output: OutputStream) {
    @Volatile var cipher: HapCipher? = null
    private var buf = ByteArray(8192)
    private var len = 0
    private val chunk = ByteArray(8192)

    fun write(bytes: ByteArray) {
        val c = cipher
        synchronized(output) {
            output.write(if (c != null) c.seal(bytes) else bytes)
            output.flush()
        }
    }

    fun readResponse(): RtspResponse = RtspCodec.toResponse(readMessage())

    fun readRequest(): RtspRequest = RtspCodec.toRequest(readMessage())

    private fun readMessage(): RtspCodec.Parsed {
        while (true) {
            RtspCodec.parse(buf, len)?.let { p ->
                System.arraycopy(buf, p.consumed, buf, 0, len - p.consumed)
                len -= p.consumed
                return p
            }
            val n = input.read(chunk)
            if (n < 0) throw EOFException("connection closed")
            val plain = cipher?.open(chunk, 0, n) ?: chunk.copyOf(n)
            if (len + plain.size > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + plain.size))
            System.arraycopy(plain, 0, buf, len, plain.size)
            len += plain.size
            if (len > RtspCodec.MAX_HEADER_BYTES + RtspCodec.MAX_BODY_BYTES) throw IOException("message too long")
        }
    }
}
