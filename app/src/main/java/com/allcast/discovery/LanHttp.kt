package com.allcast.discovery

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.nio.charset.Charset

/**
 * The small HTTP client of discovery: Samsung's REST answer. GET only, blocking (call it on an IO thread), short
 * timeouts, bodies capped at [maxBytes], no proxy, no cookies, no cache. It only talks to literal local addresses
 * ([LanAddress.isLocalUrl]); a redirect is followed only on the same host and port (never to another device or to a
 * service of the phone: what a TV announces must not make Allcast send requests elsewhere), at most [maxRedirects]
 * times. Every failure (refused, timeout, not 2xx, too big, not local, redirected elsewhere) is a null.
 *
 * [open] opens a connection to a URL: on Android, through the Wi-Fi network (`Network.openConnection(url, NO_PROXY)`),
 * so the request leaves by the Wi-Fi interface whatever the default network is.
 */
class LanHttp(
    private val open: (URL) -> URLConnection = { it.openConnection(Proxy.NO_PROXY) },
    private val connectTimeoutMs: Int = 1500,
    private val readTimeoutMs: Int = 2500,
    private val maxBytes: Int = 512 * 1024,
    private val maxRedirects: Int = 2,
    private val userAgent: String = "Allcast/1.0",
) {
    fun get(url: String): String? = request(url, 0, null)

    /** [origin]: the URL first asked, whose host and port a redirect must keep (null for the first request). */
    private fun request(url: String, hops: Int, origin: URL?): String? {
        if (!LanAddress.isLocalUrl(url)) return null
        val target = runCatching { URL(url) }.getOrNull() ?: return null
        if (origin != null && !(target.host.equals(origin.host, ignoreCase = true) && portOf(target) == portOf(origin))) return null
        val c = runCatching { open(target) as? HttpURLConnection }.getOrNull() ?: return null
        try {
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.setRequestProperty("User-Agent", userAgent)
            c.setRequestProperty("Connection", "close")
            val code = c.responseCode
            if (code in 300..399) {
                val next = c.getHeaderField("Location") ?: return null
                if (hops >= maxRedirects) return null
                val resolved = runCatching { URL(target, next).toString() }.getOrNull() ?: return null
                return request(resolved, hops + 1, origin ?: target)
            }
            if (code !in 200..299) return null
            if (c.contentLengthLong > maxBytes) return null
            val bytes = c.inputStream.use { readCapped(it) } ?: return null
            return String(bytes, charsetOf(c.contentType))
        } catch (_: Exception) {
            return null
        } finally {
            c.disconnect()
        }
    }

    private fun portOf(u: URL) = if (u.port == -1) u.defaultPort else u.port

    private fun readCapped(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun charsetOf(contentType: String?): Charset {
        val name = contentType?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
            ?.substringAfter('=')?.trim('"', '\'', ' ')
        return name?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
    }
}
