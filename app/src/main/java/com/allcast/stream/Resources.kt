package com.allcast.stream

import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A resource answering GET and HEAD only: other methods get 405. */
abstract class ReadOnlyResource : HttpResource {
    final override fun serve(exchange: HttpExchange) {
        val m = exchange.request.method
        if (m != "GET" && m != "HEAD") {
            exchange.send(405, mapOf("Allow" to "GET, HEAD"))
            return
        }
        get(exchange)
    }

    protected abstract fun get(exchange: HttpExchange)
}

/** Fixed bytes (a thumbnail, an HLS segment, a page), with Range support. */
class BytesResource(
    private val bytes: ByteArray,
    private val mimeType: String,
    private val headers: Map<String, String> = emptyMap(),
) : ReadOnlyResource() {
    private val seekable = SeekableResource(ByteArraySource(bytes), mimeType, headers)
    override fun get(exchange: HttpExchange) = seekable.serve(exchange)
}

/** Bytes made at each request (an HLS live playlist), never cached; null answers 404. */
class DynamicResource(
    private val mimeType: String,
    private val headers: Map<String, String> = emptyMap(),
    private val content: () -> ByteArray?,
) : ReadOnlyResource() {
    override fun get(exchange: HttpExchange) {
        val body = content()
        if (body == null) {
            exchange.send(404)
            return
        }
        exchange.send(200, mapOf("Content-Type" to mimeType, "Cache-Control" to "no-cache") + headers, body)
    }
}

/** Bytes that can be read from any offset: a file, a MediaStore item ([ContentUriSource]), an array. */
interface SeekableSource {
    /** Length in bytes, or -1 when unknown (then the resource is served whole, without ranges). */
    val size: Long

    /** A fresh stream positioned at [offset]: each request reads through its own. */
    @Throws(IOException::class)
    fun open(offset: Long): InputStream
}

class ByteArraySource(private val bytes: ByteArray) : SeekableSource {
    override val size: Long get() = bytes.size.toLong()
    override fun open(offset: Long): InputStream = ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
}

/** A file on disk: each request opens it and seeks with the channel (no read from 0 to skip to a range's start). */
class FileSource(private val file: File) : SeekableSource {
    override val size: Long get() = if (file.isFile) file.length() else -1

    override fun open(offset: Long): InputStream {
        val input = FileInputStream(file)
        try {
            if (offset > 0) input.channel.position(offset)
        } catch (e: IOException) {
            input.close()
            throw e
        }
        return input
    }
}

/**
 * A seekable resource served with byte ranges (RFC 9110 §14): `Accept-Ranges: bytes`, 206 with Content-Range for one
 * range, 416 past the end, the whole resource (200) for no range or several ranges. HEAD answers the same headers.
 * [headers] are added to every answer (DLNA's `contentFeatures.dlna.org`…). [logEach]: a media file, each request
 * written in full in the journal (HttpExchange.logEach).
 *
 * Throughput: each request reads its own stream ([SeekableSource.open] at the range's start, no read from 0 to skip
 * to it) through a [COPY_BUFFER] buffer, written straight to the socket (larger than the connection's output buffer,
 * so it is not copied twice) with no flush until the body is over; one thread per connection, so the parallel ranges
 * of a TV (its read of the end of an MP4 for the `moov` box while it reads the start) are served at once.
 */
class SeekableResource(
    private val source: SeekableSource,
    private val mimeType: String,
    private val headers: Map<String, String> = emptyMap(),
    private val logEach: Boolean = false,
) : ReadOnlyResource() {
    override fun get(exchange: HttpExchange) {
        if (logEach) exchange.logEach = true
        val size = source.size
        val base = mapOf("Content-Type" to mimeType) + headers
        if (size < 0) {
            // Unknown length (a pipe): the whole stream, until the connection closes.
            exchange.sendStream(200, base, chunked = true) { out -> source.open(0).use { copy(it, out, Long.MAX_VALUE) } }
            return
        }
        val ranged = base + ("Accept-Ranges" to "bytes")
        when (val r = ByteRange.parse(exchange.request.header("range"), size)) {
            ByteRange.Full -> exchange.sendFixed(200, ranged, size) { out -> source.open(0).use { copy(it, out, size) } }
            is ByteRange.Part -> exchange.sendFixed(
                206,
                ranged + ("Content-Range" to "bytes ${r.start}-${r.endInclusive}/$size"),
                r.length,
            ) { out -> source.open(r.start).use { copy(it, out, r.length) } }
            ByteRange.Unsatisfiable -> exchange.send(416, ranged + ("Content-Range" to "bytes */$size"))
        }
    }

    private fun copy(input: InputStream, out: OutputStream, length: Long) {
        val buf = ByteArray(minOf(COPY_BUFFER.toLong(), length).toInt().coerceAtLeast(1))
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) {
                if (length == Long.MAX_VALUE) return
                throw IOException("source ended early")
            }
            out.write(buf, 0, n)
            left -= n
        }
    }

    companion object {
        /** Bytes read from the source and written to the socket at once. */
        const val COPY_BUFFER = 256 * 1024
    }
}

/** MIME types of what Allcast serves, by file extension (the MediaStore type is used first when it has one). */
object MimeTypes {
    private val byExtension = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp",
        "gif" to "image/gif", "heic" to "image/heic", "heif" to "image/heif", "bmp" to "image/bmp",
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime", "mkv" to "video/x-matroska",
        "webm" to "video/webm", "3gp" to "video/3gpp", "ts" to "video/mp2t", "m2ts" to "video/mp2t",
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "flac" to "audio/flac",
        "ogg" to "audio/ogg", "opus" to "audio/ogg", "wav" to "audio/wav", "amr" to "audio/amr",
        "m3u8" to "application/vnd.apple.mpegurl", "m4s" to "video/mp4",
        "html" to "text/html; charset=utf-8", "js" to "text/javascript; charset=utf-8", "css" to "text/css; charset=utf-8",
        "json" to "application/json", "svg" to "image/svg+xml", "ico" to "image/x-icon", "wasm" to "application/wasm",
    )

    const val HLS_PLAYLIST = "application/vnd.apple.mpegurl"
    const val MPEG_TS = "video/mp2t"
    const val MP4 = "video/mp4"

    fun forName(name: String): String? = byExtension[name.substringAfterLast('.', "").lowercase()]

    /**
     * The usual file extension of [type] (renderers that guess from the URL get it right), "bin" when unknown. A
     * renderer's own spelling (`image/jpg`, `audio/x-flac`, `video/x-mkv`…) gives the same extension as the usual one.
     */
    fun extension(type: String): String {
        val raw = type.substringBefore(';').trim().lowercase()
        val t = normalize(raw) ?: raw
        return preferred[t] ?: aliases[t] ?: byExtension.entries.firstOrNull { it.value.substringBefore(';') == t }?.key ?: "bin"
    }

    private val preferred = mapOf("image/jpeg" to "jpg", "video/mp4" to "mp4", "audio/mp4" to "m4a", "audio/mpeg" to "mp3", "video/mp2t" to "ts", "audio/ogg" to "ogg")

    /** Spellings renderers list in their Sink that [normalize] keeps as they are. */
    private val aliases = mapOf(
        "video/x-mkv" to "mkv", "video/mkv" to "mkv", "video/mpeg4" to "mp4", "video/x-m4v" to "m4v",
        "video/mov" to "mov", "video/3gp" to "3gp", "audio/l16" to "wav", "audio/x-mpeg" to "mp3",
        "application/ogg" to "ogg", "audio/x-ogg" to "ogg", "video/mpeg" to "mpg",
    )

    /** [type] as receivers expect it (`audio/x-wav` → `audio/wav`, `audio/mp4a-latm` → `audio/mp4`…). */
    fun normalize(type: String?): String? = when (type?.lowercase()) {
        null -> null
        "audio/x-wav", "audio/wave" -> "audio/wav"
        "audio/mp4a-latm", "audio/x-m4a", "audio/m4a" -> "audio/mp4"
        "audio/x-flac" -> "audio/flac"
        "audio/mp3" -> "audio/mpeg"
        "image/jpg" -> "image/jpeg"
        "video/mp2ts" -> "video/mp2t"
        else -> type
    }
}
