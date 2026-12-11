package com.allcast.protocol.dlna

import com.allcast.model.MediaType
import java.util.Locale

/**
 * The DLNA 4th field of a `protocolInfo` and of `contentFeatures.dlna.org` (docs/research/dlna-browser.md §1.8: the
 * bit tables of async_upnp_client and minidlna, which agree).
 */
object DlnaFeatures {
    /** DLNA 1.5, connection stalling, background transfer mode. */
    private const val BASE = 0x00100000 or 0x00200000 or 0x00400000
    private const val STREAMING = 0x01000000
    private const val INTERACTIVE = 0x00800000

    /** `01700000…`: streaming transfer, for sound and video (minidlna's and Clementine's value). */
    val AV_FLAGS = flags(BASE or STREAMING)

    /** `00f00000…`: interactive transfer, for pictures (minidlna's value). */
    val IMAGE_FLAGS = flags(BASE or INTERACTIVE)

    fun flags(bits: Int) = "%08x".format(Locale.ROOT, bits) + "0".repeat(24)

    /**
     * The 4th field for a file of [mime] served by Allcast: byte seek only (`OP=01`, our server answers Range, not
     * TimeSeekRange), not converted (`CI=0`). A profile name only where conformance is certain: `MP3` for MP3 (the
     * renderers Clementine met need it). Pictures go without `JPEG_*`: the size of a phone photo is not known here and
     * a wrong profile is worse than none.
     */
    fun forFile(mime: String, type: MediaType): String {
        val pn = if (mime.equals("audio/mpeg", ignoreCase = true)) "DLNA.ORG_PN=MP3;" else ""
        val flags = if (type == MediaType.Photo) IMAGE_FLAGS else AV_FLAGS
        return "${pn}DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=$flags"
    }

    /** The live screen: no seek (`OP=00`), made on the fly (`CI=1`), streaming transfer. No profile name. */
    val LIVE: String = "DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=$AV_FLAGS"

    /** `transferMode.dlna.org` for [type]: Interactive for pictures, Streaming otherwise. */
    fun transferMode(type: MediaType) = if (type == MediaType.Photo) "Interactive" else "Streaming"
}

/** `http-get:*:<mime>:<4th field>`. */
fun protocolInfo(mime: String, features: String) = "http-get:*:$mime:$features"

/** One entry of a ConnectionManager `Sink` (or `Source`) list: `protocol:network:contentFormat:additionalInfo`. */
data class ProtocolInfoEntry(val protocol: String, val network: String, val contentFormat: String, val additionalInfo: String) {
    /** The MIME type without parameters, lower-cased. */
    val mime: String get() = contentFormat.substringBefore(';').trim().lowercase(Locale.ROOT)

    companion object {
        fun parse(s: String): ProtocolInfoEntry? {
            val parts = s.trim().split(':', limit = 4)
            if (parts.size < 3) return null
            return ProtocolInfoEntry(parts[0].trim(), parts[1].trim(), parts[2].trim(), parts.getOrNull(3)?.trim() ?: "*")
        }
    }
}

/**
 * What a renderer says it takes (ConnectionManager `GetProtocolInfo` → `Sink`, dlna-browser.md §1.4). A listed format
 * is no proof the player plays it (a TV lists MPEG-TS and refuses it), but an unlisted one is a sure refusal on a
 * renderer that lists formats at all.
 */
class SinkProtocols(val entries: List<ProtocolInfoEntry>) {
    private val httpGet = entries.filter { it.protocol.equals("http-get", ignoreCase = true) }

    /** The renderer lists nothing usable (empty, or not http-get): then nothing is ruled out. */
    val isOpen: Boolean get() = httpGet.isEmpty() || httpGet.any { it.mime == "*" || it.mime == "*/*" }

    /**
     * The spelling of [mime] the renderer lists (`audio/x-m4a` for `audio/mp4`…), [mime] itself when it lists it or
     * lists nothing, null when it does not take it.
     */
    fun accepted(mime: String): String? {
        val m = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (httpGet.any { it.mime == m }) return m
        aliases(m).firstOrNull { a -> httpGet.any { it.mime == a } }?.let { return it }
        val major = m.substringBefore('/')
        if (httpGet.any { it.mime == "$major/*" }) return m
        return if (isOpen) m else null
    }

    /** The first of [mimes] the renderer takes, in the renderer's spelling. */
    fun firstAccepted(mimes: List<String>): String? = mimes.firstNotNullOfOrNull { m ->
        val exact = httpGet.any { it.mime == m } || aliases(m).any { a -> httpGet.any { it.mime == a } }
        if (exact) accepted(m) else null
    } ?: mimes.firstNotNullOfOrNull { accepted(it) }

    /** The listed entry for [mime], to learn whether the renderer gives a wildcard 4th field for it. */
    fun entry(mime: String): ProtocolInfoEntry? = httpGet.firstOrNull { it.mime == mime.lowercase(Locale.ROOT) }

    companion object {
        /** A `Sink` value: entries separated by commas (a comma inside an entry is escaped as `\,`). */
        fun parse(csv: String?): SinkProtocols {
            if (csv.isNullOrBlank()) return SinkProtocols(emptyList())
            val parts = ArrayList<String>()
            val sb = StringBuilder()
            var i = 0
            while (i < csv.length) {
                val c = csv[i]
                if (c == '\\' && i + 1 < csv.length && csv[i + 1] == ',') { sb.append(','); i += 2; continue }
                if (c == ',') { parts += sb.toString(); sb.setLength(0) } else sb.append(c)
                i++
            }
            parts += sb.toString()
            return SinkProtocols(parts.mapNotNull { it.takeIf(String::isNotBlank)?.let(ProtocolInfoEntry::parse) })
        }

        /** Other names renderers give the same format (Jellyfin's Samsung and LG profiles, dlna-browser.md §1.8). */
        fun aliases(mime: String): List<String> = when (mime) {
            "audio/mp4" -> listOf("audio/x-m4a", "audio/m4a", "audio/mp4a-latm", "audio/aac")
            "audio/mpeg" -> listOf("audio/mp3", "audio/x-mpeg")
            "audio/flac" -> listOf("audio/x-flac")
            "audio/wav" -> listOf("audio/x-wav", "audio/wave", "audio/l16")
            "audio/ogg" -> listOf("application/ogg", "audio/x-ogg")
            "video/x-matroska" -> listOf("video/x-mkv", "video/mkv")
            // MOV and 3GP are ISO base media files like MP4: a renderer that lists only MP4 is sent them as MP4 (its
            // player probes the boxes, not the brand).
            "video/quicktime" -> listOf("video/mov", "video/mp4")
            "video/3gpp" -> listOf("video/3gp", "video/mp4")
            "video/mp4" -> listOf("video/mpeg4", "video/x-m4v")
            "video/mpeg" -> listOf("video/mp2t")
            "video/mp2t" -> listOf("video/mpeg")
            "image/jpeg" -> listOf("image/jpg")
            else -> emptyList()
        }
    }
}

/** The DIDL-Lite of `CurrentURIMetaData` (ContentDirectory:1 / DLNA; dlna-browser.md §1.5). */
object Didl {
    private const val HEAD = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """ +
        """xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" """ +
        """xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/" xmlns:sec="http://www.sec.co.kr/">"""

    fun upnpClass(type: MediaType): String = when (type) {
        MediaType.Photo -> "object.item.imageItem.photo"
        MediaType.Video -> "object.item.videoItem"
        MediaType.Audio -> "object.item.audioItem.musicTrack"
    }

    /**
     * One item: [title], its class, the artist line for music, the artwork, and one `res` with its protocolInfo,
     * and what is known of size, duration, resolution (`WxH`) and bitrate (ContentDirectory: bytes per second, the
     * file's average, from its size and duration). A renderer sizes its buffer and its first read from these rather
     * than probing the file for them. Values are escaped; the whole document is escaped again by the SOAP envelope.
     */
    fun item(
        url: String,
        protocolInfo: String,
        type: MediaType,
        title: String,
        upnpClass: String = upnpClass(type),
        artist: String? = null,
        artworkUrl: String? = null,
        sizeBytes: Long? = null,
        durationMs: Long? = null,
        width: Int? = null,
        height: Int? = null,
    ): String {
        val sb = StringBuilder(HEAD)
        sb.append("""<item id="0" parentID="-1" restricted="1">""")
        sb.append("<dc:title>").append(Xml.escape(title)).append("</dc:title>")
        sb.append("<upnp:class>").append(upnpClass).append("</upnp:class>")
        if (!artist.isNullOrBlank()) {
            sb.append("<upnp:artist>").append(Xml.escape(artist)).append("</upnp:artist>")
            sb.append("<dc:creator>").append(Xml.escape(artist)).append("</dc:creator>")
        }
        if (!artworkUrl.isNullOrBlank()) sb.append("<upnp:albumArtURI>").append(Xml.escape(artworkUrl)).append("</upnp:albumArtURI>")
        sb.append("<res protocolInfo=\"").append(Xml.escape(protocolInfo)).append('"')
        if (sizeBytes != null && sizeBytes >= 0) sb.append(" size=\"").append(sizeBytes).append('"')
        if (durationMs != null && durationMs > 0) sb.append(" duration=\"").append(UpnpTime.duration(durationMs)).append('"')
        if (width != null && height != null && width > 0 && height > 0) sb.append(" resolution=\"").append(width).append('x').append(height).append('"')
        if (sizeBytes != null && sizeBytes > 0 && durationMs != null && durationMs >= 1000 && type != MediaType.Photo) {
            sb.append(" bitrate=\"").append(sizeBytes * 1000 / durationMs).append('"')
        }
        sb.append('>').append(Xml.escape(url)).append("</res>")
        sb.append("</item></DIDL-Lite>")
        return sb.toString()
    }
}

/** UPnP AV times (`H+:MM:SS[.F+]` or `H+:MM:SS[.F0/F1]`, AVTransport:1 §2.2.15). */
object UpnpTime {
    /** A Seek target: `00:01:23` (whole seconds, two-digit hours: valid `H+` and what renderers expect). */
    fun target(ms: Long): String {
        val s = (ms.coerceAtLeast(0)) / 1000
        return "%02d:%02d:%02d".format(Locale.ROOT, s / 3600, (s / 60) % 60, s % 60)
    }

    /** A DIDL `duration`: `0:03:12.000`. */
    fun duration(ms: Long): String {
        val t = ms.coerceAtLeast(0)
        val s = t / 1000
        return "%d:%02d:%02d.%03d".format(Locale.ROOT, s / 3600, (s / 60) % 60, s % 60, t % 1000)
    }

    /** Milliseconds of [s]; null for `NOT_IMPLEMENTED`, an empty or unreadable value. */
    fun parse(s: String?): Long? {
        val t = s?.trim()?.takeIf { it.isNotEmpty() && !it.equals("NOT_IMPLEMENTED", ignoreCase = true) } ?: return null
        val negative = t.startsWith('-')
        val body = t.removePrefix("-").removePrefix("+")
        val parts = body.split(':')
        if (parts.size !in 2..3) return null
        val h = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0
        val m = parts[parts.size - 2].toLongOrNull() ?: return null
        val secPart = parts.last()
        val whole = secPart.substringBefore('.')
        val sec = whole.toLongOrNull() ?: return null
        var fracMs = 0L
        if ('.' in secPart) {
            val f = secPart.substringAfter('.')
            if ('/' in f) {
                val num = f.substringBefore('/').toLongOrNull() ?: return null
                val den = f.substringAfter('/').toLongOrNull()?.takeIf { it > 0 } ?: return null
                fracMs = num * 1000 / den
            } else if (f.isNotEmpty()) {
                if (!f.all(Char::isDigit)) return null
                fracMs = (f + "00").take(3).toLong()
            }
        }
        if (m > 59 && parts.size == 3 || sec > 59) return null
        val ms = ((h * 3600 + m * 60 + sec) * 1000) + fracMs
        return if (negative) -ms else ms
    }
}
