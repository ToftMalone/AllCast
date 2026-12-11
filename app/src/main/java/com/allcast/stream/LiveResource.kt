package com.allcast.stream

import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** How a body of unknown length ends on HTTP/1.1 (HTTP/1.0 readers always get close-delimited bodies). */
enum class LiveFraming { Chunked, CloseDelimited }

/**
 * A floor under the byte rate each reader of a [LiveResource] gets (docs/research/dlna-browser.md §2.7): while no
 * data is due, [filler] (one whole packet that every demuxer drops, an MPEG-TS null packet) is sent so that the reader
 * takes at least [floorBytesPerSecond]; and right after the reader's first chunk, [burstBytes] of it at once.
 *
 * For a renderer that would wait for a fixed number of BYTES before it plays: filler carries no media and no time, the
 * demuxer drops it at once, so it would shorten that wait without adding latency itself. No renderer uses it now: the
 * Philips 55OLED760 (GStreamer 1.18 playbin3) buffers by time, and on the bench padding changed nothing there and a
 * burst made it worse (docs/research/dlna-browser.md §2.7); DLNA's live screen catches up by its media clock instead.
 *
 * Filler only goes between chunks (a chunk is whole packets: one frame), never inside one, and a chunk that is ready
 * is always sent before filler: the media's packets, and so its PCRs, leave when they would have without padding,
 * give or take one filler write ([tickMs] of the floor).
 */
class LivePadding(
    val floorBytesPerSecond: Long,
    val burstBytes: Int,
    filler: ByteArray,
    /** How often filler is topped up while no media comes. */
    val tickMs: Long = 10,
) {
    init {
        require(floorBytesPerSecond > 0 && burstBytes >= 0 && filler.isNotEmpty() && tickMs > 0)
    }

    /** As many fillers as fit in [WRITE_BYTES], written in one go. */
    internal val block: ByteArray = ByteArray((WRITE_BYTES / filler.size).coerceAtLeast(1) * filler.size).also { b ->
        for (i in b.indices step filler.size) System.arraycopy(filler, 0, b, i, filler.size)
    }
    internal val fillerSize = filler.size

    companion object {
        private const val WRITE_BYTES = 16 * 1024
    }
}

/**
 * What one reader of a [LiveResource] took (the technical journal, the DLNA watchdog's proof that the TV reads):
 * monotonic times from [System.nanoTime].
 */
class LiveReaderStats internal constructor(val startedAtNs: Long) {
    internal val media = AtomicLong()
    internal val padding = AtomicLong()
    internal val skipCount = AtomicInteger()
    internal val offered = AtomicLong()

    /** Bytes of the stream itself sent to this reader. */
    val mediaBytes: Long get() = media.get()

    /** Filler sent to this reader, the burst included. */
    val paddingBytes: Long get() = padding.get()

    /** The filler of the burst (part of [paddingBytes]). */
    @Volatile var burstBytes: Long = 0L
        internal set

    /**
     * The writer's position of the chunk this reader started on (see [LiveResource.write]: a TS output's media time),
     * null before it started or when the writer gave none. A reader that fell behind and skipped keeps its first one.
     */
    @Volatile var startPosition: Long? = null
        internal set

    /** When the first chunk went out (null before). */
    @Volatile var firstChunkAtNs: Long? = null
        internal set

    /**
     * When the first chunk and the burst after it were both out (null before): from then on [steadyBytes] only grows
     * with what the reader takes at its own pace.
     */
    @Volatile var pacedAtNs: Long? = null
        internal set

    /**
     * The floor this reader gets now, in bytes per second (0 without padding): it starts at
     * [LivePadding.floorBytesPerSecond] and is lowered when the link cannot carry it (see [LiveResource]).
     */
    @Volatile var floorBytesPerSecond: Long = 0L
        internal set

    /** What the floor offered this reader since [pacedAtNs]: its rate over time, whatever was really sent. */
    val offeredBytes: Long get() = offered.get()

    /** Whether the body ended (the reader left, or the resource was closed). */
    @Volatile var ended: Boolean = false
        internal set
    @Volatile var endedAtNs: Long? = null
        internal set

    /** Times this reader fell behind the buffer and was moved to the latest start point. */
    val skips: Int get() = skipCount.get()

    val totalBytes: Long get() = mediaBytes + paddingBytes

    /** What was sent after the burst: what the reader took at its own pace. */
    val steadyBytes: Long get() = totalBytes - burstBytes
}

/**
 * A stream that grows while it is read (an endless MPEG-TS for a DLNA TV, a raw fMP4 for a player): one writer, any
 * number of readers, each with its own cursor into a shared buffer of the last [bufferBytes].
 *
 * - A new reader gets [preamble] (an fMP4 init segment), then starts at the latest *start point* (what [write] was
 *   told can begin a stream: PAT/PMT + an IDR for TS), or waits for the next one. With [freshStartMs], a start point
 *   older than that is not used: the reader waits for the next one ([onReaderJoined] asks for it), since every second
 *   of old video a reader starts with is a second of latency for good on a player that plays at the clock's pace.
 *   [onReaderJoined] runs so the encoder can make a key frame right away.
 * - A reader that falls behind the buffer skips to the latest start point: a slow TV never stalls the others.
 * - With [padding], each reader gets filler up to a minimum byte rate, and a burst after its first chunk. Its socket
 *   send buffer is capped ([SEND_BUFFER_BYTES]), so that filler never piles up ahead of the media in the kernel, and
 *   the floor adapts to the link: when writes to the reader stay blocked for more than half the time for
 *   [SATURATED_MS] (a link slower than floor plus media: 2.4 GHz, a TV far from the router), the floor is halved, down
 *   to the rate really sent, and below [MIN_FLOOR_BYTES_PER_SECOND] padding stops. It is never raised again for that
 *   reader: filler that queues ahead of media would add the very latency it is there to remove.
 * - HEAD answers the headers without reading. Range is ignored (200), as a live body has no length.
 */
class LiveResource(
    private val mimeType: String,
    private val framing: LiveFraming = LiveFraming.Chunked,
    private val headers: Map<String, String> = emptyMap(),
    private val bufferBytes: Long = 8L * 1024 * 1024,
    private val onReaderJoined: (() -> Unit)? = null,
    private val padding: LivePadding? = null,
    private val freshStartMs: Long? = null,
) : ReadOnlyResource(), Closeable {
    private class Chunk(val seq: Long, val data: ByteArray, val start: Boolean, val atNs: Long, val position: Long?)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val chunks = ArrayDeque<Chunk>()
    private var bytes = 0L
    private var nextSeq = 0L
    private var closed = false
    private val readers = AtomicInteger()
    private val written = AtomicLong()

    /** Sent first to each reader (an fMP4 init segment); null for none. */
    @Volatile var preamble: ByteArray? = null

    val readerCount: Int get() = readers.get()

    /** Bytes [write] was given since the start (the stream's own rate, without padding). */
    val writtenBytes: Long get() = written.get()

    /** The latest reader that sent a GET (not a HEAD), null before any. */
    @Volatile var lastReader: LiveReaderStats? = null
        private set

    /**
     * Appends [data]; [startPoint] when a reader may begin here; [position]: the writer's own mark for it (a TS output's
     * media time), told to the reader that starts on it ([LiveReaderStats.startPosition]).
     */
    fun write(data: ByteArray, startPoint: Boolean = false, position: Long? = null) {
        if (data.isEmpty()) return
        lock.withLock {
            if (closed) return
            chunks.addLast(Chunk(nextSeq++, data, startPoint, System.nanoTime(), position))
            bytes += data.size
            written.addAndGet(data.size.toLong())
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

    /** Where a reader that has not started (or fell behind) begins: the latest start point fresh enough, or -1. */
    private fun startSeq(now: Long): Long {
        val c = chunks.lastOrNull { it.start } ?: return -1
        val maxAge = freshStartMs ?: return c.seq
        return if (now - c.atNs <= maxAge * 1_000_000) c.seq else -1
    }

    override fun get(exchange: HttpExchange) {
        val h = mapOf("Content-Type" to mimeType, "Cache-Control" to "no-cache") + headers
        if (exchange.request.isHead) {
            exchange.sendStream(200, h, chunked = framing == LiveFraming.Chunked) {}
            return
        }
        readers.incrementAndGet()
        val stats = LiveReaderStats(System.nanoTime())
        lastReader = stats
        if (padding != null) {
            stats.floorBytesPerSecond = padding.floorBytesPerSecond
            runCatching { exchange.socket.sendBufferSize = SEND_BUFFER_BYTES }
        }
        try {
            onReaderJoined?.invoke()
            exchange.sendStream(200, h, chunked = framing == LiveFraming.Chunked) { out ->
                preamble?.let { out.write(it); out.flush() }
                var cursor = -1L
                var pacer: Pacer? = null
                while (true) {
                    // A chunk to send, or null when filler is due.
                    val next: Chunk? = lock.withLock {
                        while (true) {
                            if (closed) return@sendStream
                            val now = System.nanoTime()
                            val first = chunks.peekFirst()
                            if (cursor < 0 || (first != null && cursor < first.seq)) {
                                // Not started yet, or fell behind: (re)start at the latest start point, or wait for
                                // the next one.
                                if (cursor >= 0) stats.skipCount.incrementAndGet()
                                cursor = startSeq(now)
                            }
                            if (cursor >= 0) {
                                val c = chunks.firstOrNull { it.seq == cursor }
                                if (c != null) return@withLock c
                            }
                            val p = pacer
                            if (p == null || !p.active) {
                                changed.await()
                            } else {
                                val wait = p.nanosUntilDue(now)
                                if (wait <= 0) return@withLock null
                                changed.awaitNanos(wait)
                            }
                        }
                        @Suppress("UNREACHABLE_CODE") error("unreachable")
                    }
                    try {
                        val t0 = System.nanoTime()
                        val n: Long
                        if (next == null) {
                            n = pacer!!.dueBytes(t0)
                            writeFiller(out, n)
                            out.flush()
                            stats.padding.addAndGet(n)
                        } else {
                            out.write(next.data)
                            n = next.data.size.toLong()
                            stats.media.addAndGet(n)
                            cursor = next.seq + 1
                            if (stats.firstChunkAtNs == null) {
                                stats.startPosition = next.position
                                stats.firstChunkAtNs = System.nanoTime()
                                if (padding != null) {
                                    // The burst: right after the first start point, so the stream still begins with
                                    // PAT/PMT and a fresh IDR (a sniffer sees a real table first). Expected to block
                                    // for a while: not counted as the link's saturation.
                                    val burst = (padding.burstBytes.toLong() + padding.fillerSize - 1) / padding.fillerSize * padding.fillerSize
                                    writeFiller(out, burst)
                                    out.flush()
                                    stats.padding.addAndGet(burst)
                                    stats.burstBytes = burst
                                    pacer = Pacer(padding, System.nanoTime(), stats)
                                } else {
                                    out.flush()
                                }
                                stats.pacedAtNs = System.nanoTime()
                                continue
                            }
                            out.flush()
                        }
                        val now = System.nanoTime()
                        pacer?.wrote(n, now - t0, now)
                    } catch (e: IOException) {
                        return@sendStream
                    }
                }
            }
        } finally {
            stats.endedAtNs = System.nanoTime()
            stats.ended = true
            readers.decrementAndGet()
        }
    }

    private fun writeFiller(out: java.io.OutputStream, n: Long) {
        val block = padding!!.block
        var left = n
        while (left > 0) {
            val k = minOf(left, block.size.toLong()).toInt()
            out.write(block, 0, k)
            left -= k
        }
    }

    /**
     * The byte budget of one reader: it earns its floor as time passes and spends what is sent, media included (a busy
     * screen above the floor needs no filler). Clamped both ways to [MAX_SLACK_MS] of the floor: a reader blocked by
     * its TV is not owed a flood afterwards, and a busy second does not buy a silent one.
     *
     * The floor adapts to the link: over periods of [PERIOD_MS], the time spent blocked in writes is measured; once
     * writes have been blocked for more than half the time for [SATURATED_MS] in a row, the floor is halved, to at most
     * half of what was really sent, and padding stops below [MIN_FLOOR_BYTES_PER_SECOND].
     */
    private class Pacer(private val padding: LivePadding, startNs: Long, private val stats: LiveReaderStats) {
        private var rate = padding.floorBytesPerSecond.toDouble()
        private var tickBytes = 0.0
        private var maxCredit = 0.0
        private var credit = 0.0
        private var last = startNs
        private var offered = 0.0
        private var periodStart = startNs
        private var periodBlockedNs = 0L
        private var periodSent = 0L
        private var saturatedNs = 0L

        init { setRate(rate) }

        /** False once padding stopped for this reader (a link too slow for any). */
        val active: Boolean get() = rate > 0

        private fun setRate(r: Double) {
            rate = r
            tickBytes = maxOf(r * padding.tickMs / 1000.0, padding.fillerSize.toDouble())
            maxCredit = r * MAX_SLACK_MS / 1000.0
            credit = minOf(credit, maxCredit)
            stats.floorBytesPerSecond = r.toLong()
        }

        private fun refill(now: Long) {
            if (now > last && rate > 0) {
                val earned = rate * (now - last) / 1e9
                offered += earned
                stats.offered.set(offered.toLong())
                credit = minOf(credit + earned, maxCredit)
            }
            last = now
        }

        /** 0 when filler is due now, else how long until it is. */
        fun nanosUntilDue(now: Long): Long {
            refill(now)
            if (credit >= tickBytes) return 0
            return ((tickBytes - credit) / rate * 1e9).toLong().coerceAtLeast(1_000_000)
        }

        /** Whole fillers worth the credit now. */
        fun dueBytes(now: Long): Long {
            refill(now)
            return (credit / padding.fillerSize).toLong().coerceAtLeast(0) * padding.fillerSize
        }

        /** [n] bytes were written (and flushed) in [tookNs]. */
        fun wrote(n: Long, tookNs: Long, now: Long) {
            refill(now)
            credit = maxOf(credit - n, -maxCredit)
            if (!active) return
            periodBlockedNs += tookNs
            periodSent += n
            val period = now - periodStart
            if (period < PERIOD_MS * 1_000_000) return
            if (periodBlockedNs * 2 > period) saturatedNs += period else saturatedNs = 0
            if (saturatedNs >= SATURATED_MS * 1_000_000) {
                val sentRate = periodSent * 1e9 / period
                val lower = minOf(rate, sentRate) / 2
                setRate(if (lower < MIN_FLOOR_BYTES_PER_SECOND) 0.0 else lower)
                saturatedNs = 0
            }
            periodStart = now
            periodBlockedNs = 0
            periodSent = 0
        }
    }

    companion object {
        private const val MAX_SLACK_MS = 100L
        private const val PERIOD_MS = 1_000L

        /** How long writes must stay mostly blocked before a reader's floor is lowered. */
        const val SATURATED_MS = 2_000L

        /** Below this (1 Mbit/s), padding stops for a reader whose link cannot carry it. */
        const val MIN_FLOOR_BYTES_PER_SECOND = 125_000.0

        /**
         * The send buffer of a padded reader's socket (the kernel doubles it): at most ~0.2 s of the 12 Mbit/s floor
         * queued in the kernel, rather than Android's autotuned megabytes, enough for a LAN's bandwidth-delay product.
         */
        const val SEND_BUFFER_BYTES = 128 * 1024
    }
}
