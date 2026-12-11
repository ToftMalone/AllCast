package com.allcast.protocol.browser

import com.allcast.cast.CastError
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorLinkStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.RemoteStatus
import com.allcast.stream.BytesResource
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpResource
import com.allcast.stream.HttpServer
import com.allcast.stream.WebSocket
import com.allcast.stream.WebSocketResource
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The browsers watching the phone (docs/cast-core.md, « Browser »): every page that opened Allcast's address and its
 * WebSocket, and what they all show: the live screen, a photo, video or song, or the waiting state.
 *
 * Connections of the browser protocol (one for mirroring, one for media) share one hub, so that a photo sent during
 * the mirroring goes to the same browsers. Each connection publishes the page and the WebSocket on its own lease (the
 * newest claims the server's root); the hub lives while one of them is open.
 *
 * Threads: each viewer's messages arrive on its HTTP connection's thread, each live viewer has its pump thread, and a
 * timer pings the viewers every second. Nothing here blocks the caller's thread on the network except [send]s made
 * from the connection, which BrowserConnection runs on the IO dispatcher.
 */
internal class BrowserHub(
    /** elapsedRealtime, for RemoteStatus.at. */
    private val clock: () -> Long,
    private val pingPeriodMs: Long = 1000,
) {
    private val viewers = CopyOnWriteArrayList<Viewer>()
    private val members = ArrayList<BrowserConnection>()
    private val ids = AtomicInteger()
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "allcast-browser-timer").apply { isDaemon = true }
    }

    private val _link = MutableStateFlow<LinkState>(LinkState.Waiting)
    val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _status = MutableStateFlow(RemoteStatus())
    val status: StateFlow<RemoteStatus> = _status.asStateFlow()

    private val _stats = MutableStateFlow(MirrorLinkStats())
    val stats: StateFlow<MirrorLinkStats> = _stats.asStateFlow()

    @Volatile var closed = false
        private set

    /** The screen being mirrored, null when not mirroring. */
    @Volatile private var source: MirrorSource? = null
    @Volatile private var mirrorPaused = false

    /** The media shown instead of the screen. */
    private class Playing(val media: RemoteMedia, val owner: BrowserConnection) {
        @Volatile var play: Boolean = media.autoplay
        @Volatile var positionMs: Long = media.startMs
        @Volatile var volume: Float? = null
    }

    @Volatile private var media: Playing? = null

    init {
        timer.scheduleWithFixedDelay({ runCatching { tick() } }, pingPeriodMs, pingPeriodMs, TimeUnit.MILLISECONDS)
    }

    // Connections.

    /** Publishes the page and the WebSocket on [c]'s lease and makes it the root; false when the hub closed. */
    fun attach(c: BrowserConnection, page: ByteArray): Boolean {
        synchronized(members) {
            if (closed) return false
            members += c
        }
        val lease = c.lease
        val host = "${HttpServer.hostLiteral(lease.address)}:${lease.port}"
        lease.publish("", BytesResource(page, "text/html; charset=utf-8", pageHeaders(host)))
        lease.publish("ws", socketResource())
        lease.claimRoot()
        return true
    }

    /** [c] closed: its media or mirroring ends; the last one out closes the hub (the pages go back to waiting). */
    fun detach(c: BrowserConnection) {
        if (media?.owner === c) stopMedia(c)
        val last: Boolean
        val next: BrowserConnection?
        synchronized(members) {
            members -= c
            last = members.isEmpty()
            next = members.lastOrNull()
            if (last) closed = true
        }
        if (!last) {
            // The typed address now leads to a lease that stays open.
            next?.lease?.takeIf { !it.closed }?.claimRoot()
            return
        }
        source = null
        timer.shutdownNow()
        for (v in viewers) {
            v.stopFeed()
            v.send(BrowserWire.end())
            runCatching { v.ws.close(1001) }
        }
        viewers.clear()
        _link.value = LinkState.Closed
    }

    // Mirroring.

    fun startMirror(s: MirrorSource) {
        source = s
        mirrorPaused = false
        viewers.forEach { refresh(it) }
    }

    fun setMirrorPaused(paused: Boolean) {
        mirrorPaused = paused
        if (media == null) viewers.filter { it.ready }.forEach { it.send(BrowserWire.paused(paused)) }
    }

    fun stopMirror(s: MirrorSource?) {
        if (s != null && source !== s) return
        source = null
        _stats.value = MirrorLinkStats()
        viewers.forEach { refresh(it) }
    }

    // Media.

    fun load(m: RemoteMedia, owner: BrowserConnection) {
        media = Playing(m, owner).also { it.volume = _status.value.volume }
        _status.value = RemoteStatus(PlaybackState.Buffering, m.startMs, m.durationMs, _status.value.volume, at = clock(), url = m.url)
        viewers.forEach { refresh(it) }
        updateLink()
    }

    /** Whether a media is loaded (commands then go to the pages). */
    fun hasMedia(owner: BrowserConnection): Boolean = media?.owner === owner

    fun play(play: Boolean) {
        val p = media ?: return
        p.play = play
        broadcast(if (play) BrowserWire.play() else BrowserWire.pause())
    }

    fun seek(ms: Long) {
        val p = media ?: return
        p.positionMs = ms
        broadcast(BrowserWire.seek(ms))
    }

    fun volume(level: Float) {
        val p = media ?: return
        p.volume = level
        broadcast(BrowserWire.volume(level))
    }

    fun stopMedia(owner: BrowserConnection) {
        if (media?.owner !== owner) return
        media = null
        _status.value = RemoteStatus(PlaybackState.Idle, at = clock())
        broadcast(BrowserWire.stopMedia())
        viewers.forEach { refresh(it) }
        updateLink()
    }

    private fun broadcast(text: String) = viewers.filter { it.ready }.forEach { it.send(text) }

    // Viewers.

    private fun socketResource(): HttpResource {
        val ws = WebSocketResource(maxMessageBytes = 64 * 1024) { socket -> open(socket) }
        return HttpResource { x ->
            // A page of another origin (another site the viewer has open) may not drive this socket.
            val origin = x.request.header("origin")
            val host = x.request.header("host")
            if (origin != null && origin != "null" && !origin.equals("http://$host", ignoreCase = true)) x.send(403)
            else ws.serve(x)
        }
    }

    private fun open(socket: WebSocket) {
        if (closed) {
            socket.close(1001)
            return
        }
        val v = Viewer(socket, ids.incrementAndGet())
        socket.listener = v
        viewers += v
        v.send(BrowserWire.hello())
    }

    private fun refresh(v: Viewer) {
        if (!v.ready) return
        synchronized(v) {
            val m = media
            val s = source
            when {
                m != null -> {
                    v.stopFeed()
                    v.send(BrowserWire.media(m.media, m.positionMs, m.play, m.volume))
                }
                s != null && v.mse -> {
                    v.send(BrowserWire.paused(mirrorPaused))
                    v.startFeed(s)
                }
                else -> {
                    v.stopFeed()
                    v.send(BrowserWire.waiting())
                }
            }
        }
    }

    private fun updateLink() {
        if (closed) return
        val hasMedia = media != null
        // A viewer counts when it can show what is cast: the live screen needs MSE, a photo or a file does not.
        val any = viewers.any { it.ready && (it.mse || hasMedia) }
        _link.value = if (any) LinkState.Connected else LinkState.Waiting
    }

    private fun onMessage(v: Viewer, msg: BrowserWire.In) {
        when (msg) {
            is BrowserWire.In.Hello -> {
                v.mse = msg.mse
                v.ready = true
                refresh(v)
                updateLink()
            }
            is BrowserWire.In.Pong -> pong(v, msg)
            is BrowserWire.In.Status -> status(v, msg)
            BrowserWire.In.Reset -> v.feed?.restart()
            is BrowserWire.In.Error -> Unit
        }
    }

    private fun status(v: Viewer, s: BrowserWire.In.Status) {
        val p = media ?: return
        if (s.url != p.media.url) return
        // The first viewer speaks for all of them (the phone shows one player).
        if (viewers.firstOrNull { it.ready } !== v) return
        s.positionMs?.let { p.positionMs = it }
        when (s.state) {
            PlaybackState.Playing -> p.play = true
            PlaybackState.Paused, PlaybackState.Ended -> p.play = false
            PlaybackState.Buffering, PlaybackState.Idle -> Unit
        }
        s.volume?.let { p.volume = it }
        _status.value = RemoteStatus(
            state = s.state,
            positionMs = s.positionMs,
            durationMs = s.durationMs ?: p.media.durationMs,
            volume = s.volume,
            muted = s.muted,
            error = s.error,
            at = clock(),
            url = p.media.url,
        )
    }

    private fun pong(v: Viewer, p: BrowserWire.In.Pong) {
        val sentNs = v.pings.remove(p.id) ?: return
        val nowNs = System.nanoTime()
        val feed = v.feed ?: return
        val pos = p.positionS ?: return
        if (!p.playing || p.seq != feed.muxer.seq) return
        val latency = latencyMs(sentNs, nowNs, feed.muxer.baseUs, pos) ?: return
        v.latencyMs = v.latencyMs?.let { it * 0.7 + latency * 0.3 } ?: latency
        v.latencyAtNs = nowNs
    }

    /** Every second: pings the live viewers, forgets old pings, publishes the latency. */
    private fun tick() {
        val now = System.nanoTime()
        var worst: Double? = null
        for (v in viewers) {
            if (!v.ready) continue
            v.pings.entries.removeIf { now - it.value > 10_000_000_000L }
            if (v.feed != null && !mirrorPaused) {
                val id = v.nextPing++
                v.pings[id] = System.nanoTime()
                v.send(BrowserWire.ping(id))
            }
            val l = v.latencyMs
            if (l != null && v.feed != null && now - v.latencyAtNs < 5_000_000_000L) worst = maxOf(worst ?: l, l)
        }
        val measured = if (source != null && media == null) worst?.let { Math.round(it).toInt() } else null
        if (_stats.value.latencyMs != measured) _stats.value = MirrorLinkStats(measured)
    }

    private fun gone(v: Viewer) {
        viewers -= v
        v.stopFeed()
        updateLink()
    }

    /** One browser page. */
    private inner class Viewer(val ws: WebSocket, val id: Int) : WebSocket.Listener {
        @Volatile var ready = false
        @Volatile var mse = false
        @Volatile var feed: LiveFeed? = null
        val pings = ConcurrentHashMap<Int, Long>()
        @Volatile var nextPing = 1
        @Volatile var latencyMs: Double? = null
        @Volatile var latencyAtNs = 0L

        /** Sends [text]; a viewer that cannot be written to is dropped. */
        fun send(text: String) {
            try {
                ws.send(text)
            } catch (e: IOException) {
                runCatching { ws.close(1011) }
                gone(this)
            }
        }

        fun startFeed(s: MirrorSource) {
            val f = feed
            if (f != null && !f.isClosed) return
            feed = LiveFeed(s.bus, "allcast-browser-$id", send = { out ->
                when (out) {
                    is Out.Text -> ws.send(out.text)
                    is Out.Binary -> ws.send(out.bytes)
                }
            })
        }

        fun stopFeed() {
            feed?.close()
            feed = null
            latencyMs = null
        }

        override fun onText(ws: WebSocket, text: String) {
            val msg = BrowserWire.parse(text) ?: return
            onMessage(this, msg)
        }

        override fun onClose(ws: WebSocket, code: Int) = gone(this)
    }

    companion object {
        /**
         * Estimated latency of what a viewer shows: the phone's clock when the viewer read its position (the ping's
         * answer, half a round trip ago) minus the capture time of the frame at that position. [baseUs] is the capture
         * time of the stream's decode time 0, [positionS] the video's position in that stream. Null when it makes no
         * sense (negative, or a viewer far behind that will jump).
         */
        fun latencyMs(sentNs: Long, receivedNs: Long, baseUs: Long, positionS: Double): Double? {
            val atUs = (receivedNs - (receivedNs - sentNs) / 2) / 1000
            val shownUs = baseUs + positionS * 1_000_000
            val ms = (atUs - shownUs) / 1000.0
            return ms.takeIf { it in 0.0..30_000.0 }
        }

        fun pageHeaders(host: String): Map<String, String> = mapOf(
            "Cache-Control" to "no-store",
            "Referrer-Policy" to "no-referrer",
            "X-Content-Type-Options" to "nosniff",
            // Everything comes from the phone: the page cannot load or send anything beyond it.
            "Content-Security-Policy" to "default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
                "img-src 'self' data: blob:; media-src 'self' blob:; connect-src 'self' ws://$host; " +
                "base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        )
    }
}
