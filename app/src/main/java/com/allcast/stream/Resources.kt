package com.allcast.stream

import java.io.ByteArrayInputStream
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

/** Fixed bytes (an HLS segment, its init section), with Range support. */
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

/** Bytes that can be read from any offset. */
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

/**
 * A seekable resource served with byte ranges (RFC 9110 §14): `Accept-Ranges: bytes`, 206 with Content-Range for one
 * range, 416 past the end, the whole resource (200) for no range or several ranges. HEAD answers the same headers.
 * [headers] are added to every answer.
 *
 * Throughput: each request reads its own stream ([SeekableSource.open] at the range's start, no read from 0 to skip
 * to it) through a [COPY_BUFFER] buffer, written straight to the socket (larger than the connection's output buffer,
 * so it is not copied twice) with no flush until the body is over; one thread per connection, so a TV's parallel
 * requests are served at once.
 */
class SeekableResource(
    private val source: SeekableSource,
    private val mimeType: String,
    private val headers: Map<String, String> = emptyMap(),
) : ReadOnlyResource() {
    override fun get(exchange: HttpExchange) {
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

/** MIME types of what Allcast serves: the screen's live stream. */
object MimeTypes {
    const val HLS_PLAYLIST = "application/vnd.apple.mpegurl"
    const val MPEG_TS = "video/mp2t"
    const val MP4 = "video/mp4"
}
