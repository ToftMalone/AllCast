package com.allcast.protocol.dlna

import com.allcast.stream.HttpExchange
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpResource
import java.util.Locale

/**
 * A file the core serves (RemoteMedia.url, on Allcast's own server), served again under the DLNA connection's lease
 * with the headers DLNA renderers look for (dlna-browser.md §1.8):
 * - `transferMode.dlna.org`: the mode the renderer asked for when it is a valid one, else Streaming for sound and
 *   video, Interactive for pictures;
 * - `contentFeatures.dlna.org`: the same 4th field as the DIDL's protocolInfo (`DLNA.ORG_OP=01`: byte seek);
 * - the renderer's spelling of the MIME type ([contentType], from its Sink list).
 *
 * The core's resource answers in-process ([HttpLease.localResource], looked up at each request: unpublished, it is a
 * 404), with these headers laid over its own (HttpExchange.overrideHeaders): its Range support (206, Content-Range,
 * suffix ranges, 416, HEAD) and its throughput are the TV's own. It used to be fetched again over a loopback socket
 * for each of the TV's requests, which doubled every byte, every connection and every open of the file, and showed
 * the phone's own fetches in the journal in place of the TV's.
 */
class DlnaMediaResource(
    private val upstream: String,
    private val contentType: String,
    private val contentFeatures: String,
    private val defaultTransferMode: String,
    private val lease: HttpLease,
) : HttpResource {
    override fun serve(exchange: HttpExchange) {
        val r = exchange.request
        val dlna = dlnaHeaders(r.header("transfermode.dlna.org"))
        if (r.method != "GET" && r.method != "HEAD") {
            exchange.send(405, mapOf("Allow" to "GET, HEAD"))
            return
        }
        exchange.logEach = true
        // A source of unknown size (its stat failed) is sent close-delimited, as the old relay did: not chunked.
        exchange.closeDelimited = true
        val core = lease.localResource(upstream)
        if (core == null) {
            exchange.send(404, dlna)
            return
        }
        exchange.overrideHeaders(mapOf("Content-Type" to contentType) + dlna)
        core.serve(exchange)
    }

    /** The DLNA headers of an answer to a request that asked for [requestedMode] (`transferMode.dlna.org`). */
    fun dlnaHeaders(requestedMode: String?): Map<String, String> {
        val mode = MODES.firstOrNull { it.equals(requestedMode?.trim(), ignoreCase = true) } ?: defaultTransferMode
        return linkedMapOf("transferMode.dlna.org" to mode, "contentFeatures.dlna.org" to contentFeatures)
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
