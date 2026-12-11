package com.allcast.protocol.dlna

import com.allcast.capture.AudioCodec
import com.allcast.cast.Canvas
import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorLinkStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.RemoteStatus
import com.allcast.cast.ServeJournal
import com.allcast.cast.StreamRequest
import com.allcast.cast.valueOrNull
import com.allcast.discovery.TransportState
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.HttpLease
import com.allcast.stream.LiveFraming
import com.allcast.stream.LivePadding
import com.allcast.stream.LiveReaderStats
import com.allcast.stream.MimeTypes
import com.allcast.stream.TsLiveOutput
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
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
    /**
     * The live screen's watchdog: how long after Play the renderer has to prove it plays (per framing). The Philips
     * 55OLED760 took about 7 s from its GET to PLAYING without padding (6.8–7.3 s: the journal's Ok at +9.3 s, less
     * the old 2 s confirmation and a 0.5 s poll; dlna-browser.md §2.7); padding should bring that near 1 s, but a
     * renderer that buffers by time rather than bytes gets nothing from it, so the deadline still covers the unpadded
     * ~7 s with room, plus [liveConfirmMs] and the polls: 15 s.
     */
    val liveProbeMs: Long = 15_000,
    /**
     * How long the renderer must stay PLAYING, with its RelTime moving or reading the stream steadily, before the
     * stream counts as accepted. Steady reading is counted on one reader, after its burst, and must hold over the whole
     * window and over its last [DlnaConnection.RECENT_MS] on its own: buffers filled once (the phone's capped send
     * buffer, the TV's socket and queue2) cannot pass for it.
     */
    val liveConfirmMs: Long = 3_000,
    val liveProbePollMs: Long = 500,
    /** Status poll during the live screen. */
    val livePollMs: Long = 2000,
)

/** Lines for the technical journal (CastContext.journal), from the connection's own observations. */
fun interface DlnaLog {
    fun line(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String)

    companion object {
        val None = DlnaLog { _, _, _ -> }
    }
}

/**
 * A connection to one DLNA/UPnP AV MediaRenderer (Samsung Tizen TVs, the Freebox Player, Kodi, LG, Sony…):
 * - media: the file is served again under this connection's lease with DLNA headers ([DlnaMediaResource]), then
 *   `SetAVTransportURI` with a DIDL-Lite and `Play`; the status comes from polling GetTransportInfo and
 *   GetPositionInfo every second while playing;
 * - the screen, a few seconds late: the capture muxed to an endless MPEG-TS ([TsLiveOutput]) that the renderer
 *   fetches like a file, padded with null packets to a floor byte rate (GStreamer TVs buffer a fixed number of
 *   bytes before they play, dlna-browser.md §2.7), if it accepts it: a watchdog wants proof that it plays (PLAYING,
 *   and its RelTime moving or the stream read steadily), else the cast goes on with the next protocol.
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
    private val log: DlnaLog = DlnaLog.None,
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
        try {
            return mirror(source, mime)
        } catch (e: CancellationException) {
            // The user left « Connexion en cours »: the TV is not left fetching a stream nobody feeds.
            withContext(NonCancellable) { stopLive(tellRenderer = true) }
            throw e
        }
    }

    private suspend fun mirror(source: MirrorSource, mime: String): CastResult<Unit> {
        // The HTTP/1.1 framing of an endless body is a per-TV matter (dlna-browser.md, Skeptic review §9): no length
        // and closing the connection first, chunked second. HTTP/1.0 readers always get the former.
        var last: Verdict.NotPlaying? = null
        for (framing in listOf(LiveFraming.CloseDelimited, LiveFraming.Chunked)) {
            val name = "live/${seq.incrementAndGet()}.ts"
            val out = TsLiveOutput(lease, source.bus, name, framing, LIVE_HEADERS, mime, LIVE_PADDING, LIVE_FRESH_START_MS)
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
            val playAt = System.nanoTime()
            val p = renderer.play()
            if (p !is SoapOutcome.Ok && !(p is SoapOutcome.Fault && p.error.code == UpnpError.TRANSITION_NOT_AVAILABLE)) {
                stopLive(tellRenderer = true)
                return p.toResult().unit()
            }
            log.line(
                CastJournal.Step.Status, CastJournal.Outcome.Started,
                "Play sent (${framing.label}): proof of playback wanted within ${secs(timing.liveProbeMs)} " +
                    "(PLAYING, and RelTime moving or the stream read steadily for ${secs(timing.liveConfirmMs)}); " +
                    "padding to ${LIVE_FLOOR_BITS_PER_SECOND / 1_000_000} Mbit/s, burst ${ServeJournal.size(LIVE_BURST_BYTES.toLong())}",
            )
            when (val v = watchdog(out, playAt)) {
                is Verdict.Playing -> {
                    log.line(CastJournal.Step.Status, CastJournal.Outcome.Ok, v.detail)
                    accepted = out
                    watchLive(out)
                    return CastResult.Done
                }
                Verdict.Lost -> {
                    stopLive(tellRenderer = false)
                    return CastResult.Err(CastError.Unreachable("renderer stopped answering"))
                }
                is Verdict.NotPlaying -> {
                    stopLive(tellRenderer = true)
                    last = v
                    // A renderer that never fetched the stream will not fetch it with another framing either.
                    if (!v.fetched) break
                    if (framing == LiveFraming.CloseDelimited) {
                        log.line(CastJournal.Step.Status, CastJournal.Outcome.Failed, "${v.detail}; trying a chunked body")
                    }
                }
            }
        }
        return CastResult.Err(CastError.NotSupported(last?.detail ?: "the renderer did not play the live stream"))
    }

    /** What the watchdog concluded about one attempt. */
    internal sealed interface Verdict {
        data class Playing(val detail: String) : Verdict
        /** No proof by the deadline (or the renderer said ERROR_OCCURRED); [fetched]: it sent a GET for the stream. */
        data class NotPlaying(val detail: String, val fetched: Boolean) : Verdict
        data object Lost : Verdict
    }

    /**
     * The live screen's watchdog (like AirPlay's): after Play, polls GetTransportInfo and GetPositionInfo until the
     * renderer proves it plays, by [DlnaTiming.liveProbeMs] after Play ([playAtNs]). Proof: it fetched the stream
     * (a GET, not a HEAD) and has said PLAYING for [DlnaTiming.liveConfirmMs], with its RelTime moving or the stream
     * read steadily all that time (at least [STEADY_SHARE] of what was offered: the padded floor, or the stream's own
     * bytes without padding, and no skip for falling behind). A PLAYING alone is not proof: a TV can say it and sit
     * on a spinner. Never assumed from a successful Play.
     */
    internal suspend fun watchdog(out: TsLiveOutput, playAtNs: Long): Verdict {
        val deadline = playAtNs + timing.liveProbeMs * 1_000_000
        var failed = 0
        // The confirmation window: one reader, from a poll that found it PLAYING after its burst was out.
        var window: Window? = null
        var firstPlaying: Long? = null
        var playingReader: LiveReaderStats? = null
        var state: TransportState? = null
        var rel: Long? = null
        while (System.nanoTime() < deadline) {
            delay(timing.liveProbePollMs)
            val ti = when (val r = renderer.transportInfo()) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> {
                    if (r.error.retryable && ++failed >= timing.failuresBeforeLost) return Verdict.Lost
                    continue
                }
            }
            failed = 0
            state = ti.state
            val reader = out.resource.lastReader
            if (ti.failed) {
                return Verdict.NotPlaying(notPlaying("the renderer said ERROR_OCCURRED", out, playAtNs, state, rel), reader != null)
            }
            if (reader == null || reader.ended || ti.state != TransportState.Playing) { window = null; continue }
            val now = System.nanoTime()
            if (playingReader !== reader) { playingReader = reader; firstPlaying = now }
            rel = renderer.positionInfo().valueOrNull()?.let { it.relTimeMs ?: it.absTimeMs }
            if (reader.pacedAtNs == null) { window = null; continue }
            val sample = Sample(System.nanoTime(), reader.steadyBytes, reader.offeredBytes, out.resource.writtenBytes)
            val w = window
            if (w == null || w.reader !== reader) {
                // A new window, also when the TV opened another GET between two polls: never two readers' counts.
                window = Window(reader, rel, reader.skips, arrayListOf(sample))
                continue
            }
            w.samples += sample
            val first = w.samples.first()
            val windowNs = sample.atNs - first.atNs
            if (windowNs < timing.liveConfirmMs * 1_000_000) continue
            val moving = rel != null && w.rel0 != null && rel > w.rel0
            // Read steadily over the whole window AND over its last second: socket buffers filled once, whatever
            // their size, cannot pass for the last second's reading.
            val recent = w.samples.lastOrNull { sample.atNs - it.atNs >= RECENT_MS * 1_000_000 } ?: first
            val steady = reader.skips == w.skips0 && steadyBetween(first, sample) && steadyBetween(recent, sample)
            if (moving || steady) {
                val proof = if (moving) {
                    "RelTime moving ${UpnpTime.duration(w.rel0!!)} → ${UpnpTime.duration(rel!!)}"
                } else {
                    "read steadily: ${ServeJournal.size(sample.taken - first.taken)} in ${secs(windowNs / 1_000_000)}, " +
                        "${ServeJournal.rate(sample.taken - recent.taken, (sample.atNs - recent.atNs) / 1_000_000)} " +
                        "over the last ${secs((sample.atNs - recent.atNs) / 1_000_000)}"
                }
                val floor = reader.floorBytesPerSecond
                val lowered = LIVE_PADDING?.let { floor < it.floorBytesPerSecond } == true
                return Verdict.Playing(
                    "playing: TV's GET → PLAYING ${secs((firstPlaying!! - reader.startedAtNs) / 1_000_000)}, " +
                        "Play → PLAYING ${secs((firstPlaying - playAtNs) / 1_000_000)} (±${timing.liveProbePollMs} ms); " +
                        "proof: $proof; ${rates(reader)}" +
                        (if (lowered) "; floor lowered to ${ServeJournal.rate(floor, 1000)} (the link could not carry it)" else ""),
                )
            }
        }
        val why = when {
            out.resource.lastReader == null -> "the renderer never fetched the stream"
            firstPlaying == null -> "the renderer fetched the stream but never said PLAYING"
            else -> "PLAYING, but its RelTime did not move and it did not read the stream steadily"
        }
        return Verdict.NotPlaying(notPlaying(why, out, playAtNs, state, rel), out.resource.lastReader != null)
    }

    /** One poll of the watchdog's window: the reader's bytes after the burst, the floor's offer, the stream's bytes. */
    private class Sample(val atNs: Long, val taken: Long, val offered: Long, val written: Long)

    private class Window(val reader: LiveReaderStats, val rel0: Long?, val skips0: Int, val samples: MutableList<Sample>)

    /**
     * Whether the reader took at least [STEADY_SHARE] of what it was offered between [a] and [b]: the floor (as the
     * pacer offered it, lowered on a slow link) or the stream's own bytes, whichever is more.
     */
    private fun steadyBetween(a: Sample, b: Sample): Boolean {
        val taken = b.taken - a.taken
        val offered = maxOf(b.offered - a.offered, b.written - a.written)
        return taken > 0 && taken >= STEADY_SHARE * offered
    }

    private fun notPlaying(why: String, out: TsLiveOutput, playAtNs: Long, state: TransportState?, rel: Long?): String = buildString {
        append("no proof of playback within ").append(secs(timing.liveProbeMs)).append(": ").append(why)
        append("; state ").append(state?.let(::upnpName) ?: "?")
        rel?.let { append(", RelTime ").append(UpnpTime.duration(it)) }
        out.resource.lastReader?.let { r ->
            append("; GET at +").append(secs((r.startedAtNs - playAtNs) / 1_000_000)).append(" after Play")
            if (r.skips > 0) append(", fell behind ×").append(r.skips)
            append("; ").append(rates(r))
        }
    }

    @Volatile private var accepted: TsLiveOutput? = null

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
        if (out != null && accepted === out) {
            accepted = null
            out.resource.lastReader?.let { r ->
                log.line(CastJournal.Step.Status, CastJournal.Outcome.Ended, "live stream: ${rates(r)}${if (r.skips > 0) ", fell behind ×${r.skips}" else ""}")
            }
        }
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

        /**
         * The floor under the live stream's byte rate, in bits per second, made of null packets: the one place it is
         * set. A GStreamer renderer (the Philips 55OLED760) seems to hold back a fixed number of bytes before it plays:
         * it took ~7 s at a still screen's 220 kB/s, ~1.5–1.6 MB (queue2's byte limit is the LIKELY cause, its size not
         * confirmed: dlna-browser.md §2.7), so the latency it adds is that byte count over the byte rate: about 1–1.4 s
         * at 12 Mbit/s (1.5 MB/s). 12 Mbit/s is 1.5× the encoder's 8 Mbit/s ceiling (a busy screen needs little
         * filler), and a small share of a phone's 5 GHz Wi-Fi uplink (100+ Mbit/s). On a link that cannot carry it,
         * each reader's floor is lowered (LiveResource), so filler never queues ahead of the media.
         */
        const val LIVE_FLOOR_BITS_PER_SECOND = 12_000_000L

        /**
         * Filler sent at once after the stream's first IDR: most of the TV's fill in a fraction of a second. It
         * vanishes in the demuxer, so only the media behind it stays queued: with the ~1.5–1.6 MB observed, ~0.4 s at
         * the floor; with 2 MB, ~0.7 s. Kept well under the smallest estimate on purpose: a burst at the threshold
         * would leave the TV's buffer nearly empty once the filler is gone, under queue2's 1 % low watermark at the
         * slightest hiccup, and the TV would pause to buffer it all again.
         */
        const val LIVE_BURST_BYTES = 1_000_000

        val LIVE_PADDING: LivePadding? = TsLiveOutput.nullPadding(LIVE_FLOOR_BITS_PER_SECOND, LIVE_BURST_BYTES)

        /** A TV starts on an IDR at most this old (else the next one, asked for when it connects): old video is latency. */
        const val LIVE_FRESH_START_MS = 300L

        /** Share of the offered bytes a renderer must take to count as reading steadily. */
        const val STEADY_SHARE = 0.75

        /** The end of the watchdog's window that must be read steadily on its own. */
        const val RECENT_MS = 1_000L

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

private val LiveFraming.label: String
    get() = when (this) {
        LiveFraming.CloseDelimited -> "close-delimited body"
        LiveFraming.Chunked -> "chunked body"
    }

/** `PAUSED_PLAYBACK`: the state as the renderer spells it. */
private fun upnpName(s: TransportState): String = s.name.replace(Regex("(?<=[a-z])(?=[A-Z])"), "_").uppercase(Locale.ROOT)

/** `9.3 s`. */
internal fun secs(ms: Long): String = String.format(Locale.ROOT, "%.1f s", ms / 1000.0)

/**
 * The byte rate a live reader got since its first chunk, with the padding (the burst apart) and without it: what the
 * TV's buffer filled at, and what the stream itself weighs.
 */
internal fun rates(r: LiveReaderStats, now: Long = System.nanoTime()): String {
    val from = r.firstChunkAtNs ?: return "nothing sent yet"
    val ms = (((r.endedAtNs ?: now) - from) / 1_000_000).coerceAtLeast(1)
    val withPadding = r.totalBytes - r.burstBytes
    return buildString {
        append("stream ").append(ServeJournal.rate(withPadding, ms)).append(" with padding")
        if (r.burstBytes > 0) append(" (+ burst ").append(ServeJournal.size(r.burstBytes)).append(')')
        append(", ").append(ServeJournal.rate(r.mediaBytes, ms)).append(" without, over ").append(secs(ms))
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
