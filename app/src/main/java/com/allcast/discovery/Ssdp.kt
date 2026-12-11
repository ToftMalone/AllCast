package com.allcast.discovery

import java.util.Locale

/** An SSDP datagram: a search response, a NOTIFY, or another control point's M-SEARCH. */
data class SsdpMessage(
    val kind: Kind,
    /** Description URL (absent from `ssdp:byebye`). */
    val location: String?,
    /** `uuid:<UDN>::<type>`, or the bare `uuid:<UDN>`. */
    val usn: String?,
    /** ST of a search response, NT of a NOTIFY. */
    val target: String?,
    /** CACHE-CONTROL max-age in seconds, null when absent or unreadable. */
    val maxAgeSeconds: Int?,
    val server: String?,
    /** BOOTID.UPNP.ORG: changes when the device reboots (its description must be read again). */
    val bootId: Long?,
    /** All headers, names upper-cased. */
    val headers: Map<String, String>,
) {
    enum class Kind { SearchResponse, Alive, ByeBye, Update, Search }

    /** `uuid:…` from [usn], null without one. */
    val udn: String? get() = usn?.substringBefore("::")?.trim()?.takeIf { it.startsWith("uuid:", ignoreCase = true) }

    /** Announces itself as a Samsung TV (its SERVER header or a Samsung search target). */
    val looksSamsung: Boolean
        get() = server?.contains("samsung", ignoreCase = true) == true || target?.contains("samsung.com", ignoreCase = true) == true
}

/** SSDP (UPnP Device Architecture 1.1 §1; docs/research/dlna-browser.md §1.2, discovery.md §3). */
object Ssdp {
    const val GROUP = "239.255.255.250"
    const val PORT = 1900

    const val ST_MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val ST_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val ST_DIAL = "urn:dial-multiscreen-org:service:dial:1"
    const val ST_SAMSUNG_TV = "urn:samsung.com:device:RemoteControlReceiver:1"

    /** The search targets Allcast sends, one M-SEARCH each. */
    val SearchTargets = listOf(ST_MEDIA_RENDERER, ST_SAMSUNG_TV)

    /**
     * An M-SEARCH request. Multicast (the default [host]) needs [mx] (1–5 s: devices answer within a random delay up
     * to it); a unicast search to `ip:1900` has none (pass null).
     */
    fun mSearch(st: String, mx: Int? = 2, host: String = "$GROUP:$PORT", userAgent: String = "Android UPnP/1.1 Allcast/1.0"): String =
        buildString {
            append("M-SEARCH * HTTP/1.1\r\n")
            append("HOST: ").append(host).append("\r\n")
            append("MAN: \"ssdp:discover\"\r\n")
            if (mx != null) append("MX: ").append(mx.coerceIn(1, 5)).append("\r\n")
            append("ST: ").append(st).append("\r\n")
            append("USER-AGENT: ").append(userAgent).append("\r\n")
            append("\r\n")
        }

    /** Reads a datagram; null when it is not SSDP. Header names in any case, lines ended by CRLF or LF. */
    fun parse(text: String): SsdpMessage? {
        val lines = text.split('\n').map { it.trimEnd('\r') }
        val start = lines.firstOrNull()?.trim()?.uppercase(Locale.ROOT) ?: return null
        val headers = LinkedHashMap<String, String>()
        for (l in lines.drop(1)) {
            if (l.isBlank()) break
            val c = l.indexOf(':')
            if (c <= 0) continue
            val k = l.substring(0, c).trim().uppercase(Locale.ROOT)
            if (k !in headers) headers[k] = l.substring(c + 1).trim()
        }
        val kind = when {
            start.startsWith("HTTP/") -> {
                if (start.split(' ').getOrNull(1) != "200") return null
                SsdpMessage.Kind.SearchResponse
            }
            start.startsWith("NOTIFY ") -> when (headers["NTS"]?.lowercase(Locale.ROOT)) {
                "ssdp:alive" -> SsdpMessage.Kind.Alive
                "ssdp:byebye" -> SsdpMessage.Kind.ByeBye
                "ssdp:update" -> SsdpMessage.Kind.Update
                else -> return null
            }
            start.startsWith("M-SEARCH ") -> SsdpMessage.Kind.Search
            else -> return null
        }
        return SsdpMessage(
            kind = kind,
            location = headers["LOCATION"]?.takeIf { it.isNotEmpty() },
            usn = headers["USN"]?.takeIf { it.isNotEmpty() },
            target = (if (kind == SsdpMessage.Kind.SearchResponse || kind == SsdpMessage.Kind.Search) headers["ST"] else headers["NT"])
                ?.takeIf { it.isNotEmpty() },
            maxAgeSeconds = maxAge(headers["CACHE-CONTROL"]),
            server = headers["SERVER"]?.takeIf { it.isNotEmpty() },
            bootId = headers["BOOTID.UPNP.ORG"]?.trim()?.toLongOrNull(),
            headers = headers,
        )
    }

    /** `max-age=1800`, `max-age = 1800`, `no-cache="Ext", max-age=900` → seconds. */
    fun maxAge(cacheControl: String?): Int? =
        cacheControl?.let { Regex("max-age\\s*=\\s*\"?(\\d+)", RegexOption.IGNORE_CASE).find(it) }
            ?.groupValues?.get(1)?.toLongOrNull()?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

    /** Whether a search target or notification type is worth reading the description of: a renderer or its services. */
    fun isRendererTarget(target: String?): Boolean =
        target != null && (":device:MediaRenderer:" in target || ":service:AVTransport:" in target || ":service:RenderingControl:" in target)
}
