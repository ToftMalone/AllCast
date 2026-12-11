package com.allcast.protocol.dlna

import com.allcast.capture.AudioCodec
import com.allcast.cast.Canvas
import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorLinkStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.RemoteStatus
import com.allcast.cast.StreamRequest
import com.allcast.cast.valueOrNull
import com.allcast.discovery.TransportState
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.HttpLease
import com.allcast.stream.LiveFraming
import com.allcast.stream.MimeTypes
import com.allcast.stream.TsLiveOutput
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** How often and how long the connection waits; shortened by the tests. */
data class DlnaTiming(
    /** Status poll while something plays (GetTransportInfo + GetPositionInfo). */
    val pollMs: Long = 1000,
    /** Status poll while paused, stopped or idle. */
    val idlePollMs: Long = 2000,
    /** GetMediaInfo (another controller took the TV?) and GetVolume, every this many polls. */
    val slowEvery: Int = 5,
    /** Failed polls in a row before the link counts as lost. */
    val failuresBeforeLost: Int = 3,
    /** Polls in a row that find the transport stopped, after Play, before the file counts as refused. */
    val stoppedPollsBeforeRefused: Int = 8,
    /** The live screen: how long the renderer has to fetch it and say PLAYING, per attempt. */
    val liveProbeMs: Long = 15_000,
    /** …and how long it must keep doing so before the stream counts as accepted. */
    val liveConfirmMs: Long = 2_000,
    val liveProbePollMs: Long = 500,
    /** Status poll during the live screen. */
    val livePollMs: Long = 2000,
)

/**
 * A connection to one DLNA/UPnP AV MediaRenderer (Samsung Tizen TVs, the Freebox Player, Kodi, LG, Sony…):
 * - media: the file is served again under this connection's lease with DLNA headers ([DlnaMediaResource]), then
 *   `SetAVTransportURI` with a DIDL-Lite and `Play`; the status comes from polling GetTransportInfo and
 *   GetPositionInfo every second while playing;
 * - the screen, a few seconds late: the capture muxed to an endless MPEG-TS ([TsLiveOutput]) that the renderer
 *   fetches like a file, if it accepts it (it is probed, never assumed).
 *
 * [sink] is the renderer's Sink list (null when it did not say); [avInfo] and [rcInfo] its service descriptions.
 */
class DlnaConnection(
    private val renderer: Renderer,
    private val avInfo: ServiceInfo,
    private val rcInfo: ServiceInfo,
    private val sink: SinkProtocols?,
    private val lease: HttpLease,
    private val scope: CoroutineScope,
    /** The title the TV shows for the live screen. */
    private val screenTitle: String,
    private val clock: () -> Long,
    private val timing: DlnaTiming = DlnaTiming(),
) : CastConnection {
    override val protocol: Protocol = Protocol.Dlna

    /** `REL_TIME` when the renderer seeks by it (or does not say), else `ABS_TIME`, else no seek. */
    val seekUnit: String? = when {
        !avInfo.has("Seek") -> null
        else -> avInfo.allowedValues["A_ARG_TYPE_SeekMode"].let { modes ->
            when {
                modes == null -> "REL_TIME"
                modes.any { it.equals("REL_TIME", true) } -> "REL_TIME"
                modes.any { it.equals("ABS_TIME", true) } -> "ABS_TIME"
                else -> null
            }
        }
    }

    private val volumeMax: Long = rcInfo.ranges["Volume"]?.last?.takeIf { it > 0 } ?: 100
    private val canVolume = renderer.renderingControl != null && rcInfo.has("SetVolume")
    @Volatile private var canGetVolume = renderer.renderingControl != null && rcInfo.has("GetVolume")
    @Volatile private var canGetMute = renderer.renderingControl != null && rcInfo.has("GetMute")
    @Volatile private var canPause = avInfo.has("Pause")

    override val capabilities: ConnectionCapabilities = ConnectionCapabilities(
        media = mediaTypes(sink),
        mirror = sink == null || sink.firstAccepted(LIVE_MIMES) != null,
        pause = canPause,
        seek = seekUnit != null,
        volume = canVolume,
        delayedMirror = true,
    )

    private val _link = MutableStateFlow<LinkState>(LinkState.Connected)
    override val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _status = MutableStateFlow(RemoteStatus())
    override val status: StateFlow<RemoteStatus> = _status.asStateFlow()

    private val _mirrorStats = MutableStateFlow(MirrorLinkStats())
    /** Nothing is measured over DLNA: the renderer reports no timing of its own (latency stays « — »). */
    override val mirrorStats: StateFlow<MirrorLinkStats> = _mirrorStats.asStateFlow()

    /** What is loaded on the renderer by this connection. */
    private class Loaded(val media: RemoteMedia, val url: String, val name: String?) {
        @Volatile var playRequested = false
        @Volatile var sawPlaying = false
        @Volatile var stoppedPolls = 0
        @Volatile var pendingSeekMs: Long? = null
    }

    @Volatile private var current: Loaded? = null
    @Volatile private var pollJob: Job? = null
    @Volatile private var closed = false
    private val seq = AtomicInteger()
    private var failures = 0
    private var ticks = 0
    @Volatile private var volume: Float? = null
    @Volatile private var muted: Boolean? = null

    // Media.

    override suspend fun load(media: RemoteMedia): CastResult<Unit> {
        val mime = MimeTypes.normalize(media.mimeType) ?: media.mimeType
        val tvMime = if (sink == null) mime else sink.accepted(mime)
            ?: return CastResult.Err(CastError.MediaNotSupported("$mime is not in the renderer's Sink"))
        val features = DlnaFeatures.forFile(tvMime, media.type)
        val previous = current
        current = null
        val n = seq.incrementAndGet()
        val name = if (originOf(media.url) != null && originOf(media.url) == originOf(lease.baseUrl)) {
            // The renderer's spelling first (.mp4 for a .mov it takes as MP4), else the file's own type.
            "m/$n.${MimeTypes.extension(tvMime).takeIf { it != "bin" } ?: MimeTypes.extension(mime)}"
        } else null
        val url = if (name != null) {
            lease.publish(name, DlnaMediaResource(media.url, tvMime, features, DlnaFeatures.transferMode(media.type), lease))
        } else media.url
        previous?.name?.let { lease.unpublish(it) }
        fun didl(fourth: String) = Didl.item(
            url, protocolInfo(tvMime, fourth), media.type, media.title,
            artist = media.subtitle.takeIf { media.type == MediaType.Audio },
            artworkUrl = media.artworkUrl, sizeBytes = media.sizeBytes, durationMs = media.durationMs,
            width = media.width, height = media.height,
        )
        var r = setUri(url, didl(features))
        if (r is SoapOutcome.Fault && r.error.code in REFUSED_FORMAT) {
            // Some renderers want a wildcard 4th field (async_upnp_client does this when the Sink lists `*`).
            r = setUri(url, didl("*"))
        }
        if (r !is SoapOutcome.Ok) {
            name?.let { lease.unpublish(it) }
            return r.toResult().unit()
        }
        val loaded = Loaded(media, url, name)
        loaded.pendingSeekMs = media.startMs.takeIf { it > 0 && seekUnit != null && media.type != MediaType.Photo }
        current = loaded
        _status.value = RemoteStatus(
            state = if (media.autoplay) PlaybackState.Buffering else PlaybackState.Idle,
            positionMs = media.startMs, durationMs = media.durationMs, volume = volume, muted = muted,
            at = clock(), url = media.url,
        )
        if (media.autoplay) {
            val p = renderer.play()
            // 701: some renderers start on their own after SetAVTransportURI and refuse a Play then.
            if (p !is SoapOutcome.Ok && !(p is SoapOutcome.Fault && p.error.code == UpnpError.TRANSITION_NOT_AVAILABLE)) {
                current = null
                return p.toResult().unit()
            }
            loaded.playRequested = true
        }
        startPolling()
        return CastResult.Done
    }

    /** SetAVTransportURI; a renderer busy with something else (701, 705) is stopped first, once. */
    private suspend fun setUri(url: String, didl: String): SoapOutcome {
        val r = renderer.setAVTransportURI(url, didl)
        if (r is SoapOutcome.Fault && (r.error.code == UpnpError.TRANSITION_NOT_AVAILABLE || r.error.code == UpnpError.TRANSPORT_LOCKED)) {
            renderer.stop()
            return renderer.setAVTransportURI(url, didl)
        }
        return r
    }

    override suspend fun play(): CastResult<Unit> {
        val r = renderer.play().toResult().unit()
        if (r is CastResult.Ok) current?.playRequested = true
        return r
    }

    override suspend fun pause(): CastResult<Unit> {
        if (!canPause) return CastResult.Err(CastError.NotSupported("no Pause"))
        val r = renderer.pause()
        if (r is SoapOutcome.Fault && r.error.code in NOT_THERE) canPause = false
        return r.toResult().unit()
    }

    override suspend fun seek(positionMs: Long): CastResult<Unit> {
        val unit = seekUnit ?: return CastResult.Err(CastError.NotSupported("no seek"))
        val r = renderer.seek(unit, UpnpTime.target(positionMs)).toResult().unit()
        if (r is CastResult.Ok) _status.update { it.copy(positionMs = positionMs, at = clock()) }
        return r
    }

    override suspend fun stop(): CastResult<Unit> {
        current?.playRequested = false
        val r = renderer.stop().toResult().unit()
        if (r is CastResult.Ok) _status.update { it.copy(state = PlaybackState.Idle, at = clock()) }
        return r
    }

    override suspend fun setVolume(level: Float): CastResult<Unit> {
        if (!canVolume) return CastResult.Err(CastError.NotSupported("no SetVolume"))
        val v = (level.coerceIn(0f, 1f) * volumeMax).roundToInt()
        val r = renderer.setVolume(v).toResult().unit()
        if (r !is CastResult.Ok) return r
        if (muted == true && v > 0 && renderer.setMute(false) is SoapOutcome.Ok) muted = false
        volume = v.toFloat() / volumeMax
        _status.update { it.copy(volume = volume, muted = muted) }
        return CastResult.Done
    }

    private fun startPolling() {
        if (pollJob?.isActive == true || closed) return
        failures = 0
        ticks = 0
        pollJob = scope.launch {
            while (isActive && _link.value == LinkState.Connected) {
                pollOnce()
                val s = _status.value.state
                delay(if (s == PlaybackState.Playing || s == PlaybackState.Buffering) timing.pollMs else timing.idlePollMs)
            }
        }
    }

    /** One status poll (public for the tests' sake: they drive it step by step). */
    internal suspend fun pollOnce() {
        val loaded = current ?: return
        val tick = ticks++
        val ti = when (val r = renderer.transportInfo()) {
            is CastResult.Ok -> r.value.also { failures = 0 }
            is CastResult.Err -> {
                if (r.error.retryable && ++failures >= timing.failuresBeforeLost) _link.value = LinkState.Lost(r.error)
                return
            }
        }
        val type = loaded.media.type
        val pos = if (type != MediaType.Photo) renderer.positionInfo().valueOrNull() else null
        if (tick % timing.slowEvery == 0) {
            if (tick > 0 || loaded.sawPlaying) {
                val mi = renderer.mediaInfo().valueOrNull()
                val uri = mi?.currentUri
                if (uri != null && !isOurs(uri, loaded)) {
                    // Another controller (or the TV's own menu) put something else on: our session is over.
                    current = null
                    _link.value = LinkState.Closed
                    return
                }
            }
            readVolume()
        }
        if (current !== loaded) return
        var error: CastError? = null
        val state: PlaybackState = when (ti.state) {
            TransportState.Playing -> {
                loaded.sawPlaying = true
                loaded.stoppedPolls = 0
                loaded.pendingSeekMs?.let { at ->
                    loaded.pendingSeekMs = null
                    seekUnit?.let { renderer.seek(it, UpnpTime.target(at)) }
                }
                PlaybackState.Playing
            }
            TransportState.Transitioning -> PlaybackState.Buffering
            TransportState.PausedPlayback, TransportState.PausedRecording -> {
                loaded.sawPlaying = true
                PlaybackState.Paused
            }
            TransportState.Stopped, TransportState.NoMediaPresent -> when {
                type == MediaType.Photo && loaded.playRequested && ti.state == TransportState.Stopped ->
                    // TVs keep a picture on screen and report STOPPED (dlna-browser.md §1.5): shown is shown.
                    PlaybackState.Playing
                loaded.sawPlaying && ti.state == TransportState.NoMediaPresent -> {
                    // The TV's own player was closed (the remote's Back/Exit).
                    current = null
                    _link.value = LinkState.Closed
                    return
                }
                loaded.sawPlaying -> PlaybackState.Ended
                loaded.playRequested -> {
                    if (++loaded.stoppedPolls >= timing.stoppedPollsBeforeRefused) {
                        error = CastError.MediaNotSupported("stopped without playing")
                    }
                    PlaybackState.Buffering
                }
                else -> PlaybackState.Idle
            }
            else -> _status.value.state
        }
        if (ti.failed && state != PlaybackState.Playing) error = CastError.MediaNotSupported("ERROR_OCCURRED")
        val duration = pos?.trackDurationMs?.takeIf { it > 0 } ?: loaded.media.durationMs
        val position = when (state) {
            PlaybackState.Ended -> duration
            else -> pos?.relTimeMs ?: pos?.absTimeMs
        }
        _status.value = RemoteStatus(
            state = state,
            positionMs = position ?: _status.value.positionMs,
            durationMs = duration,
            volume = volume,
            muted = muted,
            error = error,
            at = clock(),
            url = loaded.media.url,
        )
    }

    private suspend fun readVolume() {
        if (canGetVolume) {
            when (val v = renderer.volume()) {
                is CastResult.Ok -> if (v.value >= 0) volume = (v.value.toFloat() / volumeMax).coerceIn(0f, 1f)
                is CastResult.Err -> if (v.error is CastError.NotSupported) canGetVolume = false
            }
        }
        if (canGetMute) {
            when (val m = renderer.mute()) {
                is CastResult.Ok -> muted = m.value
                is CastResult.Err -> if (m.error is CastError.NotSupported) canGetMute = false
            }
        }
    }

    private fun isOurs(uri: String, loaded: Loaded): Boolean =
        uri.trim() == loaded.url || uri.trim() == loaded.media.url || lease.token in uri

    // The screen, a few seconds late.

    @Volatile private var live: TsLiveOutput? = null
    @Volatile private var liveName: String? = null
    @Volatile private var liveJob: Job? = null

    override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
        val mime = if (sink == null) LIVE_MIMES.first() else sink.firstAccepted(LIVE_MIMES)
            ?: return CastResult.Err(CastError.MediaNotSupported("no MPEG-TS in the renderer's Sink"))
        val format = when (val r = source.open(LIVE_REQUEST)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r
        }
        if (format.audio != null && format.audio.codec != AudioCodec.Aac) return CastResult.Err(CastError.CaptureFailed("audio is not AAC"))
        stopLive(tellRenderer = false)
        // The HTTP/1.1 framing of an endless body is a per-TV matter (dlna-browser.md, Skeptic review §9): no length
        // and closing the connection first, chunked second. HTTP/1.0 readers always get the former.
        for (framing in listOf(LiveFraming.CloseDelimited, LiveFraming.Chunked)) {
            val name = "live/${seq.incrementAndGet()}.ts"
            val out = TsLiveOutput(lease, source.bus, name, framing, LIVE_HEADERS, mime)
            out.start()
            live = out
            liveName = name
            val didl = Didl.item(out.url, protocolInfo(mime, DlnaFeatures.LIVE), MediaType.Video, screenTitle)
            val set = setUri(out.url, didl)
            if (set !is SoapOutcome.Ok) {
                stopLive(tellRenderer = false)
                return set.toResult().unit().mapError { e ->
                    if (set is SoapOutcome.Fault && set.error.code in REFUSED_FORMAT) CastError.MediaNotSupported(e.detail) else e
                }
            }
            val p = renderer.play()
            if (p !is SoapOutcome.Ok && !(p is SoapOutcome.Fault && p.error.code == UpnpError.TRANSITION_NOT_AVAILABLE)) {
                stopLive(tellRenderer = true)
                return p.toResult().unit()
            }
            when (probe(out)) {
                Probe.Playing -> {
                    watchLive(out)
                    return CastResult.Done
                }
                Probe.Lost -> {
                    stopLive(tellRenderer = false)
                    return CastResult.Err(CastError.Unreachable("renderer stopped answering"))
                }
                Probe.Refused -> stopLive(tellRenderer = true)
            }
        }
        return CastResult.Err(CastError.MediaNotSupported("the renderer did not play the live stream"))
    }

    private enum class Probe { Playing, Refused, Lost }

    /**
     * Whether the renderer really plays the live stream: it fetched it (a reader is attached, not a HEAD) and says
     * PLAYING, both still true [DlnaTiming.liveConfirmMs] later. Never assumed from a successful Play alone.
     */
    private suspend fun probe(out: TsLiveOutput): Probe {
        val deadline = clockMs() + timing.liveProbeMs
        var since: Long? = null
        var failed = 0
        while (clockMs() < deadline) {
            delay(timing.liveProbePollMs)
            val ti = when (val r = renderer.transportInfo()) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> {
                    if (r.error.retryable && ++failed >= timing.failuresBeforeLost) return Probe.Lost
                    continue
                }
            }
            failed = 0
            if (ti.failed) return Probe.Refused
            val ok = ti.state == TransportState.Playing && out.resource.readerCount > 0
            if (!ok) { since = null; continue }
            val start = since ?: clockMs().also { since = it }
            if (clockMs() - start >= timing.liveConfirmMs) return Probe.Playing
        }
        return Probe.Refused
    }

    private fun clockMs() = System.nanoTime() / 1_000_000

    /** While live: the renderer stopping (its remote) closes the session; no answer loses the link. */
    private fun watchLive(out: TsLiveOutput) {
        liveJob?.cancel()
        liveJob = scope.launch {
            var failed = 0
            var stopped = 0
            var tick = 0
            while (isActive && live === out && _link.value == LinkState.Connected) {
                delay(timing.livePollMs)
                val ti = when (val r = renderer.transportInfo()) {
                    is CastResult.Ok -> r.value
                    is CastResult.Err -> {
                        if (r.error.retryable && ++failed >= timing.failuresBeforeLost) _link.value = LinkState.Lost(r.error)
                        continue
                    }
                }
                failed = 0
                if (++tick % timing.slowEvery == 0) {
                    val uri = renderer.mediaInfo().valueOrNull()?.currentUri
                    if (uri != null && lease.token !in uri) { _link.value = LinkState.Closed; break }
                }
                stopped = if (ti.state == TransportState.Stopped || ti.state == TransportState.NoMediaPresent) stopped + 1 else 0
                if (stopped >= 2) { _link.value = LinkState.Closed; break }
            }
        }
    }

    private suspend fun stopLive(tellRenderer: Boolean) {
        liveJob?.cancel()
        liveJob = null
        val out = live
        live = null
        if (tellRenderer && out != null) withTimeoutOrNull(STOP_TIMEOUT_MS) { renderer.stop() }
        out?.close()
        liveName?.let { runCatching { lease.unpublish(it) } }
        liveName = null
    }

    /** The capture pauses itself (the last picture is repeated): pausing the renderer would only add buffering. */
    override suspend fun setMirrorPaused(paused: Boolean): CastResult<Unit> = CastResult.Done

    override suspend fun stopMirroring() = withContext(NonCancellable) { stopLive(tellRenderer = true) }

    override suspend fun close() {
        if (closed) return
        closed = true
        pollJob?.cancel()
        liveJob?.cancel()
        live?.close()
        live = null
        current = null
        runCatching { lease.close() }
    }

    companion object {
        /** The live screen's MIME types, preferred first (go2tv and Jellyfin serve TS to DLNA TVs as video/mpeg). */
        val LIVE_MIMES = listOf("video/mpeg", "video/mp2t")

        /** H.264 + AAC, 1080p30 at most, an IDR every second (TVs join and recover at IDRs), landscape. */
        val LIVE_REQUEST = StreamRequest(
            maxWidth = 1920, maxHeight = 1080, maxFps = 30, maxBitrate = 8_000_000, keyFrameIntervalS = 1,
            canvas = Canvas.Landscape, audio = AudioCodec.Aac, audioSampleRate = 48_000, audioChannels = 2,
        )

        val LIVE_HEADERS = mapOf(
            "transferMode.dlna.org" to "Streaming",
            "contentFeatures.dlna.org" to DlnaFeatures.LIVE,
            "realTimeInfo.dlna.org" to "DLNA.ORG_TLAG=*",
        )

        private val REFUSED_FORMAT = setOf(UpnpError.ILLEGAL_MIME, UpnpError.FORMAT_NOT_SUPPORTED)
        private val NOT_THERE = setOf(UpnpError.INVALID_ACTION, UpnpError.NOT_IMPLEMENTED)
        private const val STOP_TIMEOUT_MS = 3000L

        fun mediaTypes(sink: SinkProtocols?): Set<MediaType> {
            if (sink == null || sink.isOpen) return MediaType.entries.toSet()
            val mimes = sink.entries.filter { it.protocol.equals("http-get", true) }.map { it.mime }
            return buildSet {
                if (mimes.any { it.startsWith("image/") }) add(MediaType.Photo)
                if (mimes.any { it.startsWith("video/") }) add(MediaType.Video)
                if (mimes.any { it.startsWith("audio/") }) add(MediaType.Audio)
            }
        }
    }
}

internal fun <T> CastResult<T>.unit(): CastResult<Unit> = when (this) {
    is CastResult.Ok -> CastResult.Done
    is CastResult.Err -> this
}

internal inline fun <T> CastResult<T>.mapError(f: (CastError) -> CastError): CastResult<T> = when (this) {
    is CastResult.Ok -> this
    is CastResult.Err -> CastResult.Err(f(error))
}
