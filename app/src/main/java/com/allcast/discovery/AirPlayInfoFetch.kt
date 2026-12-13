package com.allcast.discovery

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * `GET /info` of an AirPlay receiver (discovery.md §7 #4), on a plain TCP socket rather than [LanHttp]: AirPlay
 * receivers speak HTTP on an RTSP server, and several (shairport-sync, some TVs) answer `RTSP/1.0 200 OK`, a status
 * line `HttpURLConnection` refuses. Blocking, short timeouts, body capped at [MAX_BYTES]; null for anything but a 200.
 * The request asks for nothing and changes nothing on the TV (no pairing, no session).
 */
object AirPlayInfoFetch {
    const val MAX_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 1500
    private const val READ_TIMEOUT_MS = 2500

    fun get(socket: Socket, address: InetSocketAddress): ByteArray? {
        socket.connect(address, CONNECT_TIMEOUT_MS)
        socket.soTimeout = READ_TIMEOUT_MS
        // The literal address as given (no reverse lookup), the name when the address was never resolved.
        val host = address.hostString + ":" + address.port
        // HTTP/1.0: the answer comes whole, never chunked (a receiver on a generic Java HTTP server would chunk a 1.1
        // answer); an RTSP server answers it the same.
        val request = "GET /info HTTP/1.0\r\nHost: $host\r\nUser-Agent: Allcast/1.0\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }
        return read(socket.getInputStream())
    }

    /** Reads one response: its body when the status is 200, else null. */
    fun read(input: InputStream): ByteArray? {
        val all = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var headerEnd = -1
        var length: Int? = null
        while (true) {
            if (headerEnd >= 0 && length != null && all.size() - headerEnd >= length) break
            val n = try {
                input.read(buf)
            } catch (e: java.net.SocketTimeoutException) {
                // A server that keeps the connection open with no Content-Length: what came is the body.
                if (headerEnd >= 0 && length == null) -1 else throw e
            }
            if (n < 0) break
            all.write(buf, 0, n)
            if (all.size() > MAX_BYTES + 8192) return null
            if (headerEnd < 0) {
                val bytes = all.toByteArray()
                headerEnd = headerEnd(bytes)
                if (headerEnd >= 0) {
                    val head = String(bytes, 0, headerEnd, Charsets.ISO_8859_1).split("\r\n")
                    val status = head.first().split(' ').getOrNull(1)?.toIntOrNull()
                    val proto = head.first().substringBefore('/')
                    if ((proto != "HTTP" && proto != "RTSP") || status != 200) return null
                    // A chunked body is not read as a plist (its chunk sizes would sit in it): nothing rather than junk.
                    if (head.drop(1).any { it.substringBefore(':').trim().equals("Transfer-Encoding", true) &&
                            !it.substringAfter(':').trim().equals("identity", true) }) return null
                    length = head.drop(1).firstOrNull { it.substringBefore(':').trim().equals("Content-Length", true) }
                        ?.substringAfter(':')?.trim()?.toIntOrNull()
                    if (length != null && (length < 0 || length > MAX_BYTES)) return null
                }
            }
        }
        if (headerEnd < 0) return null
        val bytes = all.toByteArray()
        val end = length?.let { headerEnd + it } ?: bytes.size
        if (end > bytes.size) return null
        return bytes.copyOfRange(headerEnd, end).takeIf { it.isNotEmpty() }
    }

    private fun headerEnd(b: ByteArray): Int {
        for (i in 0..b.size - 4) {
            if (b[i] == 13.toByte() && b[i + 1] == 10.toByte() && b[i + 2] == 13.toByte() && b[i + 3] == 10.toByte()) return i + 4
        }
        return -1
    }
}
