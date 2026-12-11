package com.allcast.protocol.dlna

import com.allcast.stream.HttpExchange
import com.allcast.stream.HttpResource
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/**
 * A file the core serves (RemoteMedia.url, on Allcast's own server), served again under the DLNA connection's lease
 * with the headers DLNA renderers look for (dlna-browser.md §1.8):
 * - `transferMode.dlna.org`: the mode the renderer asked for when it is a valid one, else Streaming for sound and
 *   video, Interactive for pictures;
 * - `contentFeatures.dlna.org`: the same 4th field as the DIDL's protocolInfo;
 * - the renderer's spelling of the MIME type ([contentType], from its Sink list).
 *
 * The core's resource has no hook for extra headers (docs/cast-core.md §4: SeekableResource takes them, but the core
 * builds it), so this relays GET and HEAD, with Range, to [upstream] on the phone itself and copies the status,
 * length and range headers back. Nothing leaves the phone but the answer to the renderer.
 */
class DlnaMediaResource(
    private val upstream: String,
    private val contentType: String,
    private val contentFeatures: String,
    private val defaultTransferMode: String,
    private val http: UpnpHttp,
) : HttpResource {
    override fun serve(exchange: HttpExchange) {
        val r = exchange.request
        if (r.method != "GET" && r.method != "HEAD") {
            exchange.send(405, mapOf("Allow" to "GET, HEAD"))
            return
        }
        val dlna = dlnaHeaders(r.header("transfermode.dlna.org"))
        val forward = buildList { r.header("range")?.let { add("Range" to it) } }
        val up = try {
            http.open(r.method, upstream, forward)
        } catch (e: IOException) {
            exchange.send(503, dlna)
            return
        }
        up.use {
            val h = LinkedHashMap<String, String>()
            h["Content-Type"] = contentType
            up.header("accept-ranges")?.let { h["Accept-Ranges"] = it }
            up.header("content-range")?.let { h["Content-Range"] = it }
            h.putAll(dlna)
            val length = up.header("content-length")?.trim()?.toLongOrNull()
            when {
                up.status != 200 && up.status != 206 -> {
                    h.remove("Content-Type")
                    exchange.send(up.status, h)
                }
                length != null -> exchange.sendFixed(up.status, h, length) { out -> copy(up.body, out, length) }
                else -> exchange.sendStream(up.status, h, chunked = false) { out -> copy(up.body, out, Long.MAX_VALUE) }
            }
        }
    }

    /** The DLNA headers of an answer to a request that asked for [requestedMode] (`transferMode.dlna.org`). */
    fun dlnaHeaders(requestedMode: String?): Map<String, String> {
        val mode = MODES.firstOrNull { it.equals(requestedMode?.trim(), ignoreCase = true) } ?: defaultTransferMode
        return linkedMapOf("transferMode.dlna.org" to mode, "contentFeatures.dlna.org" to contentFeatures)
    }

    private fun copy(input: InputStream, out: OutputStream, length: Long) {
        val buf = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) {
                if (length == Long.MAX_VALUE) return
                throw IOException("upstream ended early")
            }
            out.write(buf, 0, n)
            left -= n
        }
    }

    private companion object {
        val MODES = listOf("Streaming", "Interactive", "Background")
    }
}

/** `http://host:port/` of [url], lower-cased, or null. */
internal fun originOf(url: String): String? = runCatching {
    val u = java.net.URI(url)
    if (u.scheme == null || u.host == null) null else "${u.scheme.lowercase(Locale.ROOT)}://${u.host.lowercase(Locale.ROOT)}:${if (u.port > 0) u.port else 80}/"
}.getOrNull()
