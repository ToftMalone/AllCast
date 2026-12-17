package com.allcast.discovery

import com.allcast.model.TvPlatform
import java.net.URI
import java.util.Locale

/**
 * A discovery-only SSDP search (UPnP Device Architecture 2.0 §1.3.2) for three TV families that take a phone's screen
 * only over Miracast: Roku (`roku:ecp`), LG webOS (`webos-second-screen`) and Panasonic VIERA (`p00RemoteController`).
 * Nothing else of UPnP: no control, no eventing, no media; the only follow-up is one GET of what the reply names
 * (TvPlatforms.kt), to learn the TV's name. Allcast does not drive these TVs.
 *
 * The M-SEARCH leaves from an ephemeral port bound to the Wi-Fi network (LanSockets), and the replies come back to it,
 * unicast; Allcast never listens on 1900, so it hears no NOTIFY. A reply counts only when it is an HTTP 200, small
 * ([MAX_REPLY]), names one of the three search targets exactly, comes from a private IPv4 address of the Wi-Fi's link
 * (checked by the socket and again by [read]) that is not the gateway (the engine), and points its LOCATION at that
 * same address over plain HTTP (a Roku on its documented port [ROKU_PORT]). Anything else is no sighting, and a reason
 * for the technical journal.
 */
object Ssdp {
    const val GROUP = "239.255.255.250"
    const val PORT = 1900

    /** Largest reply read: a search reply is a few hundred bytes. */
    const val MAX_REPLY = 2048

    /** Roku's External Control Protocol port (developer.roku.com, ECP). */
    const val ROKU_PORT = 8060

    /** What Allcast searches for, and the TV family each one means. */
    enum class Target(val st: String, val platform: TvPlatform) {
        Roku("roku:ecp", TvPlatform.Roku),
        WebOs("urn:lge-com:service:webos-second-screen:1", TvPlatform.WebOs),
        Panasonic("urn:panasonic-com:device:p00RemoteController:1", TvPlatform.Panasonic),
        ;

        companion object {
            fun of(st: String?): Target? = entries.firstOrNull { it.st.equals(st?.trim(), ignoreCase = true) }
        }
    }

    /** One accepted reply: the TV at [ip], what it answered for, and where its description is. */
    data class Reply(
        val target: Target,
        val ip: String,
        /** The LOCATION, checked: `http://<ip>:<port>/…`. */
        val location: String,
        val usn: String? = null,
        val server: String? = null,
    )

    /** What [read] made of a datagram: a [reply], or none and why (for the technical journal). */
    data class Read(val reply: Reply?, val why: String)

    /**
     * The M-SEARCH for [target] (MX 2: answer within 2 s). Exactly the four headers UDA §1.3.2 requires, no
     * USER-AGENT (nothing about the phone).
     */
    fun search(target: Target): ByteArray = (
        "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $GROUP:$PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 2\r\n" +
            "ST: ${target.st}\r\n" +
            "\r\n"
        ).toByteArray(Charsets.US_ASCII)

    /** The searches of one round, one per target. */
    fun searches(): List<ByteArray> = Target.entries.map(::search)

    /** Reads a datagram that came from [from] (an IPv4 literal); see [Ssdp] for what is taken. */
    fun read(data: ByteArray, length: Int, from: String): Read {
        fun no(why: String) = Read(null, why)
        if (length <= 0) return no("empty")
        if (length > MAX_REPLY) return no("reply too large ($length bytes)")
        val source = LanAddress.parseIpv4(from) ?: return no("source not an IPv4 address")
        if (!LanAddress.isLocal(source) || source.isLoopbackAddress) return no("source not a private address")
        val text = String(data, 0, length, Charsets.ISO_8859_1)
        val lines = text.split("\r\n", "\n")
        val status = lines.firstOrNull()?.trim().orEmpty()
        val parts = status.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/1.", ignoreCase = true) || parts[1] != "200") return no("not a search reply")
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isBlank()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().uppercase(Locale.ROOT)
            // The first occurrence counts: a second LOCATION never replaces the one checked.
            if (name !in headers) headers[name] = line.substring(colon + 1).trim()
        }
        val target = Target.of(headers["ST"]) ?: return no("search target not asked for")
        val location = headers["LOCATION"] ?: return no("${target.name}: no LOCATION")
        if (location.length > MAX_LOCATION) return no("${target.name}: LOCATION too long")
        val uri = runCatching { URI(location) }.getOrNull() ?: return no("${target.name}: LOCATION unreadable")
        if (!uri.scheme.equals("http", ignoreCase = true)) return no("${target.name}: LOCATION not plain HTTP")
        if (uri.rawUserInfo != null) return no("${target.name}: LOCATION with user info")
        val host = uri.host ?: return no("${target.name}: LOCATION without host")
        if (LanAddress.parseIpv4(host) != source) return no("${target.name}: LOCATION names another host")
        val port = if (uri.port == -1) 80 else uri.port
        if (port !in 1..65535) return no("${target.name}: LOCATION port $port")
        if (target == Target.Roku && port != ROKU_PORT) return no("Roku: LOCATION port $port, not $ROKU_PORT")
        val path = uri.rawPath?.ifEmpty { "/" } ?: "/"
        val clean = "http://$from:$port$path" + (uri.rawQuery?.let { "?$it" } ?: "")
        return Read(
            Reply(
                target = target,
                ip = from,
                location = clean,
                usn = headers["USN"]?.take(MAX_FIELD),
                server = headers["SERVER"]?.take(MAX_FIELD),
            ),
            "${target.name} reply taken (description on port $port)",
        )
    }

    private const val MAX_LOCATION = 256
    private const val MAX_FIELD = 200
}
