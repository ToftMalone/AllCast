package com.allcast.protocol.browser

import android.os.SystemClock
import com.allcast.capture.AudioCodec
import com.allcast.cast.Canvas
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastProtocol
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorLinkStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.RemoteMedia
import com.allcast.cast.RemoteStatus
import com.allcast.cast.StreamRequest
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * Browser mode (docs/cast-core.md §3, docs/research/dlna-browser.md §3.2): any browser of the local network opens
 * `http://<phone>:<port>/` and shows the phone's screen live, or the photo, video or song sent to it.
 *
 * - The phone serves one self-contained page (assets/browser/index.html: no CDN, nothing beyond the phone) and a
 *   WebSocket per viewer, under the lease's random token; the typed address redirects to it.
 * - Live screen: H.264 + AAC from the capture, cut into fMP4 fragments (one per frame) for each viewer, which the page
 *   appends with Media Source Extensions (ManagedMediaSource on iPhone, iOS 17.1+), keeping close to the live edge.
 * - Media: the page plays the file from the core's URL (Range requests) and is driven over the same socket.
 * - The link is Waiting until a page that can show the cast connects, Connected while one stays.
 */
class BrowserProtocol internal constructor(
    private val page: (CastContext) -> ByteArray,
    private val clock: () -> Long,
) : CastProtocol {
    constructor() : this({ it.android.assets.open(PAGE_ASSET).use { s -> s.readBytes() } }, { SystemClock.elapsedRealtime() })

    override val protocol: Protocol = Protocol.Browser
    override val jobs: Set<CastJob> = setOf(CastJob.Mirror, CastJob.Media)

    /** Any browser takes the live screen, photos, and what its own media element plays (the page reports failures). */
    override fun supports(endpoint: Endpoint, need: Capability): Boolean =
        endpoint.protocol == Protocol.Browser && need != Capability.MirrorDelayed

    private var hub: BrowserHub? = null

    override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
        val lease = when (val r = context.http()) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r
        }
        val bytes = withContext(Dispatchers.IO) { runCatching { page(context) }.getOrNull() }
            ?: return CastResult.Err(CastError.Failed("browser page missing")).also { lease.close() }
        while (true) {
            val h = synchronized(this) { hub?.takeIf { !it.closed } ?: BrowserHub(clock).also { hub = it } }
            val c = BrowserConnection(h, lease)
            if (h.attach(c, bytes)) return CastResult.Ok(c)
        }
    }

    companion object {
        const val PAGE_ASSET = "browser/index.html"

        /** What the page asks the capture for: the phone's own orientation (a browser fits any aspect). */
        val STREAM_REQUEST = StreamRequest(
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
            keyFrameIntervalS = 2,
            canvas = Canvas.Native,
            audio = AudioCodec.Aac,
        )
    }
}

/** One connection of the browser mode: a lease on the server, and the browsers of the shared [BrowserHub]. */
internal class BrowserConnection(private val hub: BrowserHub, val lease: HttpLease) : CastConnection {
    override val protocol: Protocol = Protocol.Browser
    override val capabilities = ConnectionCapabilities(
        media = setOf(MediaType.Photo, MediaType.Video, MediaType.Audio),
        mirror = true,
        pause = true,
        seek = true,
        volume = true,
    )
    override val link: StateFlow<LinkState> get() = hub.link
    override val status: StateFlow<RemoteStatus> get() = hub.status
    override val mirrorStats: StateFlow<MirrorLinkStats> get() = hub.stats

    /** « 192.168.1.24:8080 »: what the browser page shows and the QR code encodes (with http://). */
    override val viewerAddress: String = "${HttpServer.hostLiteral(lease.address)}:${lease.port}"

    @Volatile private var mirroring: MirrorSource? = null
    @Volatile private var closed = false

    private suspend fun io(block: () -> Unit): CastResult<Unit> {
        if (closed) return CastResult.Err(CastError.LinkLost("closed"))
        withContext(Dispatchers.IO) { block() }
        return CastResult.Done
    }

    override suspend fun load(media: RemoteMedia): CastResult<Unit> = io { hub.load(media, this) }

    private suspend fun command(block: () -> Unit): CastResult<Unit> =
        if (!hub.hasMedia(this)) CastResult.Err(CastError.Failed("no media")) else io(block)

    override suspend fun play(): CastResult<Unit> = command { hub.play(true) }
    override suspend fun pause(): CastResult<Unit> = command { hub.play(false) }
    override suspend fun seek(positionMs: Long): CastResult<Unit> = command { hub.seek(positionMs.coerceAtLeast(0)) }
    override suspend fun setVolume(level: Float): CastResult<Unit> = command { hub.volume(level.coerceIn(0f, 1f)) }
    override suspend fun stop(): CastResult<Unit> = io { hub.stopMedia(this) }

    override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
        if (closed) return CastResult.Err(CastError.LinkLost("closed"))
        when (val r = source.open(BrowserProtocol.STREAM_REQUEST)) {
            is CastResult.Ok -> Unit
            is CastResult.Err -> return r
        }
        mirroring = source
        return io { hub.startMirror(source) }
    }

    override suspend fun setMirrorPaused(paused: Boolean): CastResult<Unit> = io { hub.setMirrorPaused(paused) }

    override suspend fun stopMirroring() {
        val s = mirroring ?: return
        mirroring = null
        withContext(Dispatchers.IO) { hub.stopMirror(s) }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        val s = mirroring
        mirroring = null
        withContext(NonCancellable + Dispatchers.IO) {
            if (s != null) hub.stopMirror(s)
            hub.detach(this@BrowserConnection)
            lease.close()
        }
    }
}
