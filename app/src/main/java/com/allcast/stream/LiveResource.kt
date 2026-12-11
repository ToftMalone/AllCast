package com.allcast.stream

import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** How a body of unknown length ends on HTTP/1.1 (HTTP/1.0 readers always get close-delimited bodies). */
enum class LiveFraming { Chunked, CloseDelimited }

/**
 * A stream that grows while it is read (an endless MPEG-TS for a DLNA TV, a raw fMP4 for a player): one writer, any
 * number of readers, each with its own cursor into a shared buffer of the last [bufferBytes].
 *
 * - A new reader gets [preamble] (an fMP4 init segment), then starts at the latest *start point* (what [write] was
 *   told can begin a stream: PAT/PMT + an IDR for TS), or waits for the next one. [onReaderJoined] runs so the encoder
 *   can make a key frame right away.
 * - A reader that falls behind the buffer skips to the latest start point: a slow TV never stalls the others.
 * - HEAD answers the headers without reading. Range is ignored (200), as a live body has no length.
 */
class LiveResource(
    private val mimeType: String,
    private val framing: LiveFraming = LiveFraming.Chunked,
    private val headers: Map<String, String> = emptyMap(),
    private val bufferBytes: Long = 8L * 1024 * 1024,
    private val onReaderJoined: (() -> Unit)? = null,
) : ReadOnlyResource(), Closeable {
    private class Chunk(val seq: Long, val data: ByteArray, val start: Boolean)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val chunks = ArrayDeque<Chunk>()
    private var bytes = 0L
    private var nextSeq = 0L
    private var closed = false
    private val readers = AtomicInteger()

    /** Sent first to each reader (an fMP4 init segment); null for none. */
    @Volatile var preamble: ByteArray? = null

    val readerCount: Int get() = readers.get()

    /** Appends [data]; [startPoint] when a reader may begin here. */
    fun write(data: ByteArray, startPoint: Boolean = false) {
        if (data.isEmpty()) return
        lock.withLock {
            if (closed) return
            chunks.addLast(Chunk(nextSeq++, data, startPoint))
            bytes += data.size
            while (bytes > bufferBytes && chunks.size > 1) bytes -= chunks.removeFirst().data.size
            changed.signalAll()
        }
    }

    /** Ends every reader's body (a chunked body gets its last chunk). */
    override fun close() {
        lock.withLock {
            closed = true
            changed.signalAll()
        }
    }

    override fun get(exchange: HttpExchange) {
        val h = mapOf("Content-Type" to mimeType, "Cache-Control" to "no-cache") + headers
        if (exchange.request.isHead) {
            exchange.sendStream(200, h, chunked = framing == LiveFraming.Chunked) {}
            return
        }
        readers.incrementAndGet()
        try {
            onReaderJoined?.invoke()
            exchange.sendStream(200, h, chunked = framing == LiveFraming.Chunked) { out ->
                preamble?.let { out.write(it); out.flush() }
                var cursor = -1L
                while (true) {
                    val next: Chunk = lock.withLock {
                        while (true) {
                            if (closed) return@sendStream
                            val first = chunks.peekFirst()
                            if (cursor < 0 || (first != null && cursor < first.seq)) {
                                // Not started yet, or fell behind: (re)start at the latest start point, or wait for
                                // the next one.
                                cursor = chunks.lastOrNull { it.start }?.seq ?: -1
                            }
                            if (cursor >= 0) {
                                val c = chunks.firstOrNull { it.seq == cursor }
                                if (c != null) return@withLock c
                            }
                            changed.await()
                        }
                        @Suppress("UNREACHABLE_CODE") error("unreachable")
                    }
                    try {
                        out.write(next.data)
                        out.flush()
                    } catch (e: IOException) {
                        return@sendStream
                    }
                    cursor = next.seq + 1
                }
            }
        } finally {
            readers.decrementAndGet()
        }
    }
}
