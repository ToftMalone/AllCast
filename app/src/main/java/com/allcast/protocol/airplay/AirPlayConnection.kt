package com.allcast.protocol.airplay

import com.allcast.cast.Canvas
import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.RemoteStatus
import com.allcast.cast.StreamRequest
import com.allcast.capture.AudioCodec
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.HlsContainer
import com.allcast.stream.HlsLiveStream
import com.allcast.stream.HttpLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.UUID

/**
 * An open AirPlay session as the core sees it: media by URL (play queue or `/play`), the screen as a live HLS stream
 * a few seconds late, volume when the receiver answers `GET_PARAMETER volume`.
 *
 * [reopen] opens a new session on the same receiver (pairing kept in memory, so no code): the play queue has no
 * « replace the item », and `stop` only pauses on tvOS, so a second file is played on a fresh session.
 */
class AirPlayConnection internal constructor(
    first: AirPlaySession,
    private val scope: CoroutineScope,
    private val reopen: suspend () -> AirPlaySession,
    private val lease: suspend () -> CastResult<HttpLease>,
    volumeDb: Double?,
    private val clock: () -> Long,
) : CastConnection {
    override val protocol = Protocol.AirPlay
    private val target = first.target

    override val capabilities = ConnectionCapabilities(
        media = buildSet {
            add(MediaType.Video)
            add(MediaType.Audio)
            if (target.photo) add(MediaType.Photo)
        },
        mirror = target.hls,
        pause = true,
        seek = true,
        volume = volumeDb != null,
        delayedMirror = true,
    )

    private val _link = MutableStateFlow<LinkState>(LinkState.Connected)
    override val link: StateFlow<LinkState> = _link
    private val _status = MutableStateFlow(RemoteStatus(volume = volumeDb?.let { PlaybackParser.dbToVolume(it) }))
    override val status: StateFlow<RemoteStatus> = _status

    private val lock = Mutex()
    private var session: AirPlaySession = first
    private var item: String? = null
    private var used = false
    private var rate = 1.0
    private var seekId = 1L
    private var messageId = 1L
    private var started = false
    private var poll: Job? = null
    private var hls: HlsLiveStream? = null
    private var mirroring = false
    @Volatile private var closing = false

    init {
        attach(first)
    }

    private fun attach(s: AirPlaySession) {
        s.listener = object : SessionListener {
            override fun onCommand(command: Map<String, Any?>) {
                if (session !== s) return
                when (val m = PlaybackParser.queueMessage(command)) {
                    is PlaybackParser.QueueMessage.Report -> report(m.report)
                    is PlaybackParser.QueueMessage.Response -> m.report?.let { report(it) }
                    PlaybackParser.QueueMessage.Other -> Unit
                }
            }

            override fun onEnded(byReceiver: Boolean, error: CastError?) {
                if (session !== s || closing) return
                _link.value = if (byReceiver || error == null) LinkState.Closed else LinkState.Lost(error)
            }
        }
    }

    private fun report(r: PlaybackReport) {
        if (r.error != null) {
            _status.update { it.copy(state = PlaybackState.Idle, error = r.error, at = clock()) }
            return
        }
        if (r.stoppedByReceiver && !closing) {
            // The TV's own Stop (or another sender): the session is over for us.
            if (mirroring || started) _link.value = LinkState.Closed
            return
        }
        if (r.state == PlaybackState.Playing || r.durationMs != null) started = true
        _status.update {
            it.copy(
                state = r.state,
                positionMs = r.positionMs ?: it.positionMs.takeIf { r.state != PlaybackState.Ended },
                durationMs = r.durationMs ?: it.durationMs,
                at = if (r.positionMs != null) clock() else it.at,
                url = item ?: it.url,
            )
        }
    }

    private inline fun <T> guard(what: String, block: () -> CastResult<T>): CastResult<T> = try {
        block()
    } catch (e: AirPlayFailure) {
        CastResult.Err(e.error)
    } catch (e: IOException) {
        CastResult.Err(AirPlayErrors.forIo(e, what))
    }

    private fun checked(r: RtspResponse, what: String): CastResult<Unit> =
        if (r.ok) CastResult.Done else CastResult.Err(AirPlayErrors.forStatus(r.status, what))

    /** A fresh session for a second item (see the class comment). */
    private suspend fun freshSession(): AirPlaySession {
        if (!used) { used = true; return session }
        poll?.cancel()
        val old = session
        val s = reopen()
        session = s
        attach(s)
        old.close()
        started = false
        return s
    }

    override suspend fun load(media: RemoteMedia): CastResult<Unit> = lock.withLock {
        guard("load") {
            if (media.type == MediaType.Photo) return@guard showPhoto(media)
            val s = freshSession()
            item = media.url
            _status.value = RemoteStatus(PlaybackState.Buffering, positionMs = media.startMs, durationMs = media.durationMs, at = clock(), url = media.url, volume = _status.value.volume)
            val r = playUrl(s, media.url, media.startMs, media.durationMs, live = false, autoplay = media.autoplay)
            if (r is CastResult.Ok) startPolling(s)
            r
        }
    }

    /** Starts [url] on [s]: the play queue, or `/play`. */
    private suspend fun playUrl(s: AirPlaySession, url: String, startMs: Long, durationMs: Long?, live: Boolean, autoplay: Boolean): CastResult<Unit> {
        rate = if (autoplay) 1.0 else 0.0
        return when (s.mode) {
            AirPlayMode.Queue -> {
                val uuid = UUID.randomUUID().toString().uppercase()
                val insert = s.command(mapOf("type" to "insertPlayQueueItem", "item" to QueueItems.item(uuid, url, startMs, live)))
                if (!insert.ok) return CastResult.Err(AirPlayErrors.forStatus(insert.status, "insertPlayQueueItem"))
                itemUuid = uuid
                // Pause at the end of the item instead of moving on (iOS, macOS).
                s.command(mapOf("type" to "setProperty", "property" to "actionAtItemEnd", "value" to 1))
                checked(s.command(mapOf("type" to "setRate", "rate" to rate)), "setRate")
            }
            AirPlayMode.PlayEncrypted -> {
                val body = mapOf(
                    "Content-Location" to url,
                    "Start-Position-Seconds" to startMs / 1000.0,
                    "uuid" to UUID.randomUUID().toString().uppercase(),
                    "streamType" to 1,
                    "mediaType" to if (live) "streaming" else "file",
                    "rate" to rate,
                    "volume" to 1.0,
                )
                val play = s.http("POST", "/play", Plist.encodeBinary(body), ControlChannel.BPLIST)
                if (!play.ok) return CastResult.Err(AirPlayErrors.forStatus(play.status, "/play"))
                s.control("PUT", "/setProperty?actionAtItemEnd", Plist.encodeBinary(mapOf("value" to 0)), ControlChannel.BPLIST)
                checked(s.control("POST", "/rate?value=${rateText(rate)}"), "/rate")
            }
            AirPlayMode.PlayPlain -> {
                // Start-Position is a fraction of the duration in AirPlay 1.
                val fraction = if (durationMs != null && durationMs > 0) (startMs.toDouble() / durationMs).coerceIn(0.0, 1.0) else 0.0
                val text = "Content-Location: $url\nStart-Position: ${"%.6f".format(Locale.ROOT, fraction)}\n"
                val play = s.http("POST", "/play", text.toByteArray(), ControlChannel.TEXT_PARAMETERS)
                if (!play.ok) return CastResult.Err(AirPlayErrors.forStatus(play.status, "/play"))
                if (!autoplay) s.control("POST", "/rate?value=0.000000")
                CastResult.Done
            }
        }
    }

    private var itemUuid: String? = null

    private fun startPolling(s: AirPlaySession) {
        poll?.cancel()
        poll = scope.launch {
            while (isActive && session === s) {
                delay(POLL_MS)
                try {
                    pollOnce(s)
                } catch (e: IOException) {
                    if (session === s && !closing) _link.value = LinkState.Lost(AirPlayErrors.forIo(e, "status"))
                    return@launch
                }
            }
        }
    }

    private suspend fun pollOnce(s: AirPlaySession) {
        when (s.mode) {
            // The answer comes back on the event channel (onCommand); playbackState events come there too.
            AirPlayMode.Queue -> s.command(mapOf("type" to "playbackInfo", "kind" to "request", "messageID" to messageId++))
            else -> {
                val r = s.playbackInfo()
                @Suppress("UNCHECKED_CAST")
                val info = r.plist() as? Map<String, Any?>
                if (r.ok && info != null) report(PlaybackParser.playbackInfo(info, started))
            }
        }
    }

    private suspend fun showPhoto(media: RemoteMedia): CastResult<Unit> {
        if (!target.photo) return CastResult.Err(CastError.NotSupported("photo"))
        val jpeg = withContext(Dispatchers.IO) { LocalFetch.get(media.url, MAX_PHOTO_BYTES) }
            ?: return CastResult.Err(CastError.Failed("photo not readable"))
        val r = session.http(
            "PUT", "/photo", jpeg, "image/jpeg",
            listOf("X-Apple-AssetKey" to UUID.randomUUID().toString().uppercase(), "X-Apple-Transition" to "Dissolve"),
        )
        used = true
        if (!r.ok) return CastResult.Err(AirPlayErrors.forStatus(r.status, "/photo"))
        item = media.url
        _status.value = RemoteStatus(PlaybackState.Playing, at = clock(), url = media.url, volume = _status.value.volume)
        return CastResult.Done
    }

    override suspend fun play(): CastResult<Unit> = setRate(1.0)

    override suspend fun pause(): CastResult<Unit> = setRate(0.0)

    private suspend fun setRate(r: Double): CastResult<Unit> = lock.withLock {
        guard("rate") {
            val s = session
            rate = r
            val result = if (s.mode == AirPlayMode.Queue) checked(s.command(mapOf("type" to "setRate", "rate" to r)), "setRate")
            else checked(s.control("POST", "/rate?value=${rateText(r)}"), "/rate")
            if (result is CastResult.Ok) {
                _status.update { it.copy(state = if (r > 0) PlaybackState.Playing else PlaybackState.Paused) }
            }
            result
        }
    }

    override suspend fun seek(positionMs: Long): CastResult<Unit> = lock.withLock {
        guard("seek") {
            val s = session
            val result = if (s.mode == AirPlayMode.Queue) {
                val r = checked(
                    s.command(
                        mapOf(
                            "type" to "seek",
                            "time" to QueueItems.cmTime(positionMs),
                            "item" to mapOf("uuid" to itemUuid),
                            "SeekID" to seekId++,
                        ),
                    ),
                    "seek",
                )
                // Without the rate again, some receivers stay in `loading` after a seek (dart_cast).
                if (r is CastResult.Ok && rate > 0) s.command(mapOf("type" to "setRate", "rate" to rate))
                r
            } else {
                checked(s.control("POST", "/scrub?position=${"%.6f".format(Locale.ROOT, positionMs / 1000.0)}"), "/scrub")
            }
            if (result is CastResult.Ok) _status.update { it.copy(positionMs = positionMs, at = clock()) }
            result
        }
    }

    override suspend fun stop(): CastResult<Unit> = lock.withLock {
        guard("stop") {
            val s = session
            poll?.cancel()
            // On tvOS the queue's `stop` only pauses: the session's end (close) is what really stops it.
            val r = if (s.mode == AirPlayMode.Queue) {
                s.command(mapOf("type" to "setRate", "rate" to 0.0))
                checked(s.command(mapOf("type" to "stop")), "stop")
            } else checked(s.http("POST", "/stop"), "/stop")
            _status.update { it.copy(state = PlaybackState.Idle) }
            r
        }
    }

    override suspend fun setVolume(level: Float): CastResult<Unit> = lock.withLock {
        guard("volume") {
            if (!capabilities.volume) return@guard CastResult.Err(CastError.NotSupported("volume"))
            val db = PlaybackParser.volumeToDb(level)
            val r = session.control.request(
                "SET_PARAMETER", null, "volume: ${"%.6f".format(Locale.ROOT, db)}\r\n".toByteArray(), ControlChannel.TEXT_PARAMETERS,
            )
            if (r.ok) _status.update { it.copy(volume = level.coerceIn(0f, 1f), muted = level <= 0f) }
            checked(r, "SET_PARAMETER volume")
        }
    }

    override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> = lock.withLock {
        guard("mirror") {
            if (!target.hls) return@guard CastResult.Err(CastError.NotSupported("no HLS"))
            val opened = source.open(
                StreamRequest(
                    maxWidth = 1920, maxHeight = 1080, maxFps = 30, maxBitrate = 8_000_000,
                    keyFrameIntervalS = SEGMENT_S, canvas = Canvas.Landscape, audio = AudioCodec.Aac,
                ),
            )
            if (opened is CastResult.Err) return@guard opened
            val l = when (val r = lease()) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> return@guard r
            }
            val stream = HlsLiveStream(l, source.bus, prefix = "airplay", container = HlsContainer.Ts, targetDurationS = SEGMENT_S).start()
            hls = stream
            // The receiver must find a segment at once (a 404 playlist ends the item).
            if (!withContext(Dispatchers.IO) { stream.awaitReady(READY_TIMEOUT_MS) }) {
                stream.close(); hls = null
                return@guard CastResult.Err(CastError.CaptureFailed("no HLS segment"))
            }
            val s = freshSession()
            mirroring = true
            item = stream.playlistUrl
            val r = playUrl(s, stream.playlistUrl, 0, null, live = true, autoplay = true)
            if (r is CastResult.Ok) startPolling(s) else { stream.close(); hls = null; mirroring = false }
            r
        }
    }

    override suspend fun stopMirroring() {
        lock.withLock {
            mirroring = false
            poll?.cancel()
            hls?.close()
            hls = null
        }
    }

    override suspend fun close() {
        if (closing) return
        closing = true
        withContext(NonCancellable) {
            poll?.cancel()
            hls?.close()
            hls = null
            runCatching { session.close() }
        }
    }

    private fun rateText(r: Double) = "%.6f".format(Locale.ROOT, r)

    companion object {
        const val POLL_MS = 1000L
        /** HLS segment length: ~8-10 s behind the phone (3 segments of hold-back, research §4.2). */
        const val SEGMENT_S = 2
        const val READY_TIMEOUT_MS = 15_000L
        const val MAX_PHOTO_BYTES = 32 * 1024 * 1024
    }
}

/** The play-queue items macOS sends (pyatv PR #2941 `_queue_item`, dart_cast `unifiedQueueItem`). */
object QueueItems {
    /** A valid CMTime of [ms] (flags 1 = valid). */
    fun cmTime(ms: Long): Map<String, Any?> = mapOf("flags" to 1, "value" to ms * 1_000_000L, "epoch" to 0, "timescale" to 1_000_000_000L)

    /** An invalid CMTime (all zeros): « no time » for `timeToPausePlayback` / `timeToPauseBuffering`. */
    val invalidTime: Map<String, Any?> = mapOf("flags" to 0, "value" to 0, "epoch" to 0, "timescale" to 0)

    fun isHls(url: String): Boolean = runCatching { URI(url).path.lowercase(Locale.ROOT) }.getOrDefault(url.lowercase(Locale.ROOT))
        .let { it.endsWith(".m3u8") || it.endsWith(".m3u") }

    fun item(uuid: String, url: String, startMs: Long, live: Boolean): Map<String, Any?> = buildMap {
        put("uuid", uuid)
        put("Content-Location", url)
        put("playbackRestrictions", 0)
        put("referenceRestrictions", 3)
        put("supportsIntegratedTimeline", false)
        put("allowedCommonMediaClientDataKeys", 0)
        put("snapTimeToPausePlayback", false)
        put("clientBundleID", "com.allcast")
        if (live || isHls(url)) {
            // HLS is « streaming » (a live playlist sent as « file » never starts, PR #2941); receivers built on
            // Apple's receiver web app read the playlist from HLS-Content-Location (dart_cast).
            put("mediaType", "streaming")
            put("HLS-Content-Location", url)
            put("timeToPausePlayback", invalidTime)
            put("timeToPauseBuffering", invalidTime)
            if (!live && startMs > 0) put("Start-Position", cmTime(startMs))
        } else {
            put("mediaType", "file")
            put("Start-Position", cmTime(startMs))
        }
    }
}
