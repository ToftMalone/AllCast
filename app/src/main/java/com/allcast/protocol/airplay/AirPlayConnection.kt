package com.allcast.protocol.airplay

import com.allcast.cast.Canvas
import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.UUID

/**
 * An open AirPlay session as the core sees it: media by URL (play queue or `/play`), the screen live ([LiveScreen],
 * when [first] is a mirroring session) or as a live HLS stream 15 to 20 s late, volume when the receiver answers
 * `GET_PARAMETER volume`.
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
    private val log: AirPlayLog = AirPlayLog.None,
    /** When the live screen fails, the HLS stream on a new session; else the failure goes back to the core. */
    private val hlsAfterLive: Boolean = true,
) : CastConnection {
    override val protocol = Protocol.AirPlay
    private val target = first.target
    private val hasVolume = volumeDb != null

    override val capabilities: ConnectionCapabilities
        get() = ConnectionCapabilities(
            media = buildSet {
                add(MediaType.Video)
                add(MediaType.Audio)
                if (target.photo) add(MediaType.Photo)
            },
            mirror = target.hls || session.mirror,
            pause = true,
            seek = true,
            volume = hasVolume,
            delayedMirror = !session.mirror,
        )

    /** The live screen while it runs. */
    @Volatile private var liveScreen: LiveScreen? = null
    /** stopMirroring() came while the live screen was starting: no HLS stream after it. */
    @Volatile private var liveStopped = false

    /** How long the receiver must keep the live screen before it counts as sent ([LiveScreen.PROOF_MS]; tests shorten it). */
    internal var liveProofMs: Long = LiveScreen.PROOF_MS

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
    @Volatile private var diag: PlaybackDiagnostics? = null
    /** While startMirroring() waits for the receiver to play (PlaybackProof). */
    @Volatile private var proof: PlaybackProof? = null

    /** How long the receiver has to show it plays the delayed screen ([PlaybackProof.DEADLINE_MS]; tests shorten it). */
    internal var playProofMs: Long = PlaybackProof.DEADLINE_MS
    /** How long a receiver with no sign of life is waited for ([PlaybackProof.STALL_MS]; tests shorten it). */
    internal var stallProofMs: Long = PlaybackProof.STALL_MS
    /**
     * How long the receiver has to fetch the playlist: in the play queue of a receiver that also has `/play`, then in
     * `/play` after the queue ([PlaybackProof.FETCH_MS]; tests shorten it).
     */
    internal var fetchProofMs: Long = PlaybackProof.FETCH_MS
    /**
     * The receiver answered a play-queue item with `unhandledURLRequest` (see [UnhandledUrl]), and only that: from
     * then on, this connection's items go by `/play` (sessions opened later for a second item included).
     */
    @Volatile private var queueRefusesUrls = false
    /**
     * The file being played, for the `/play` retry when the queue refuses it; null once something else is on the
     * receiver (the delayed screen, a photo).
     */
    @Volatile private var lastMedia: RemoteMedia? = null
    /**
     * The `unhandledURLRequest`s already acted on in this session ([UnhandledUrl.key]): the receiver gets no
     * `unhandledURLResponse` and may send one again, and a repeat of the queue's request must not judge `/play`.
     */
    private val unhandledSeen: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    /**
     * While the queue's item is replaced by `POST /play` ([playInstead], [mediaByPlay]): an `unhandledURLRequest`
     * that comes before `/play` is answered still belongs to the queue.
     */
    @Volatile private var switching = false
    private var mirroring = false
    @Volatile private var closing = false

    init {
        attach(first)
    }

    private fun attach(s: AirPlaySession) {
        s.listener = object : SessionListener {
            override fun onCommand(command: Map<String, Any?>) {
                if (session !== s) return
                if (s.mirror) { liveScreen?.event(command); return }
                diag?.queueMessage(command)
                if (UnhandledUrl.isRequest(command)) {
                    unhandledUrl(s, command)
                    return
                }
                proof?.queueMessage(command)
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

    /**
     * The receiver asked Allcast to fetch the item's URL for it ([UnhandledUrl]): it will not fetch it. While the
     * delayed screen waits for proof, the wait decides ([PlaybackProof.Verdict.Unhandled]); for a file in the play
     * queue, the same file goes by `/play` in this session; for an item already sent by `/play`, it cannot play.
     */
    private fun unhandledUrl(s: AirPlaySession, command: Map<String, Any?>) {
        val what = UnhandledUrl.describe(command, item)
        fun ignore(why: String) = log.line(CastJournal.Step.Status, CastJournal.Outcome.Ok, "unhandledURL for $what ignored: $why")
        // Sent before /play was answered, or sent again: it answers the queue's item, not /play.
        if (switching) return ignore("/play not answered yet")
        if (!unhandledSeen.add(UnhandledUrl.key(command))) return ignore("a repeat")
        proof?.let { it.unhandled(what); return }
        // A file waiting for the receiver, and that file (a request with no URL can only be about it).
        val media = lastMedia
        val url = UnhandledUrl.url(command)
        if (mirroring || media == null || item != media.url || (url != null && !UnhandledUrl.sameResource(url, media.url))) {
            return ignore("nothing of Allcast's waits for it")
        }
        if (s.mode == AirPlayMode.Queue) {
            scope.launch { lock.withLock { if (session === s && !closing) mediaByPlay(s, media, what) } }
        } else {
            log.line(CastJournal.Step.Load, CastJournal.Outcome.Failed, "/play unhandledURLRequest for $what")
            report(PlaybackReport(PlaybackState.Idle, error = CastError.NotSupported("AirPlay receiver asked Allcast to fetch $what (unhandledURLRequest)")))
        }
    }

    /** The file [media] the play queue refused ([unhandledUrl]), again by `/play` in session [s] (under [lock]). */
    private suspend fun mediaByPlay(s: AirPlaySession, media: RemoteMedia, what: String) {
        if (s.mode != AirPlayMode.Queue || mirroring || lastMedia !== media || item != media.url) return
        poll?.cancel()
        val result = guard("load") {
            switching = true
            try {
                val stop = dropQueueItem(s)
                s.usePlay()
                queueRefusesUrls = true
                log.line(CastJournal.Step.Load, CastJournal.Outcome.Started, "queue unhandledURL -> /play (asked for $what; queue stop: $stop)")
                playUrl(s, media.url, media.startMs, media.durationMs, live = false, autoplay = media.autoplay)
            } finally {
                switching = false
            }
        }
        when (result) {
            is CastResult.Ok -> {
                log.line(CastJournal.Step.Load, CastJournal.Outcome.Ok, "/play accepted after the queue's unhandledURL")
                startPolling(s)
            }
            is CastResult.Err -> {
                log.line(CastJournal.Step.Load, CastJournal.Outcome.Failed, "/play after the queue's unhandledURL: ${result.error}")
                report(PlaybackReport(PlaybackState.Idle, error = CastError.NotSupported("AirPlay receiver refused the file in the play queue (unhandledURL) and by /play: ${result.error.detail ?: result.error}")))
            }
        }
    }

    /** Removes the play queue's item before `/play` takes over: the queue's `stop`. Its status, or the I/O error. */
    private suspend fun dropQueueItem(s: AirPlaySession): String = try {
        withTimeoutOrNull(AirPlaySession.TEARDOWN_STEP_MS) { s.command(mapOf("type" to "stop")) }?.status?.toString() ?: "timeout"
    } catch (e: IOException) {
        e.javaClass.simpleName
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
        if (!used && !session.mirror) { used = true; return session }
        poll?.cancel()
        val old = session
        val s = reopen()
        session = s
        unhandledSeen.clear()
        attach(s)
        old.close()
        started = false
        return s
    }

    override suspend fun load(media: RemoteMedia): CastResult<Unit> = lock.withLock {
        guard("load") {
            if (media.type == MediaType.Photo) return@guard showPhoto(media)
            val s = freshSession()
            if (queueRefusesUrls && s.mode == AirPlayMode.Queue) s.usePlay()
            lastMedia = media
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
                s.played = true
                itemUuid = uuid
                // Pause at the end of the item instead of moving on (iOS, macOS).
                s.command(mapOf("type" to "setProperty", "property" to "actionAtItemEnd", "value" to 1))
                checked(s.command(mapOf("type" to "setRate", "rate" to rate)), "setRate")
            }
            AirPlayMode.PlayEncrypted -> {
                val play = s.http("POST", "/play", Plist.encodeBinary(PlayRequest.body(url, startMs, rate, live)), ControlChannel.BPLIST, PlayRequest.headers)
                if (!play.ok) return CastResult.Err(AirPlayErrors.forStatus(play.status, "/play"))
                s.played = true
                // What pyatv sends after /play (AirPlayV2.play_url); /rate matters most: without it the item starts paused.
                s.control("PUT", "/setProperty?isInterestedInDateRange", Plist.encodeBinary(mapOf("value" to true)), ControlChannel.BPLIST)
                s.control("PUT", "/setProperty?actionAtItemEnd", Plist.encodeBinary(mapOf("value" to 0)), ControlChannel.BPLIST)
                val r = checked(s.control("POST", "/rate?value=${rateText(rate)}"), "/rate")
                s.control("PUT", "/setProperty?forwardEndTime", Plist.encodeBinary(mapOf("value" to QueueItems.invalidTime)), ControlChannel.BPLIST)
                s.control("PUT", "/setProperty?reverseEndTime", Plist.encodeBinary(mapOf("value" to QueueItems.invalidTime)), ControlChannel.BPLIST)
                r
            }
            AirPlayMode.PlayPlain -> {
                // Start-Position is a fraction of the duration in AirPlay 1.
                val fraction = if (durationMs != null && durationMs > 0) (startMs.toDouble() / durationMs).coerceIn(0.0, 1.0) else 0.0
                val text = "Content-Location: $url\nStart-Position: ${"%.6f".format(Locale.ROOT, fraction)}\n"
                val play = s.http("POST", "/play", text.toByteArray(), ControlChannel.TEXT_PARAMETERS)
                if (!play.ok) return CastResult.Err(AirPlayErrors.forStatus(play.status, "/play"))
                s.played = true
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
                diag?.tick()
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
                diag?.playbackInfo(r.status, info)
                if (r.ok && info != null) proof?.playbackInfo(info)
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
        lastMedia = null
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

    /**
     * The screen as a live HLS stream (docs/research/airplay.md §4.2). The playlist is handed over only once it has a
     * legal live start point (three target durations of media, [com.allcast.stream.HlsLiveStart]), with the audio
     * track in it from the first segment; then the receiver's requests and reports go to the technical journal.
     * Done only once the receiver shows it plays ([PlaybackProof]: its position moves) within [playProofMs], or
     * [stallProofMs] when it gives no sign of life at all; otherwise the item is stopped on the receiver and the answer
     * is NotSupported (MediaNotSupported when the receiver reported an error), so the core goes on with the next
     * protocol on the same capture. Worst case before that: the live start (12 to 30 s) plus [playProofMs].
     * In the play queue, a receiver that answers the item with `unhandledURLRequest` ([UnhandledUrl]), or one that also
     * has `/play` (feature bit 0) and has not fetched the playlist within [fetchProofMs], gets the same stream by
     * `/play` in the same session ([playInstead]); there, a new `unhandledURLRequest`, a refused `/play` or no fetch
     * within [fetchProofMs] ends it at once (NotSupported). A queue-only receiver (tvOS 18 and later) that has not
     * fetched yet keeps the usual waits.
     */
    override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
        if (session.mirror) {
            val r = startLive(source)
            if (r is CastResult.Ok || !hlsAfterLive || closing || liveStopped) return r
            // The live screen failed: the HLS stream on a session of its own, the mirroring session closed first (a
            // TV built on a third-party receiver serves one session at a time).
            val error = (r as CastResult.Err).error
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Started, "live screen failed (${error.detail ?: error}): the HLS stream instead")
            val switched = lock.withLock {
                guard("mirror") {
                    val old = session
                    old.close()
                    if (closing) return@guard CastResult.Err(CastError.Failed("closed"))
                    val s = reopen()
                    session = s
                    unhandledSeen.clear()
                    attach(s)
                    used = false
                    started = false
                    CastResult.Done
                }
            }
            if (switched is CastResult.Err) return switched
        }
        val segS = segmentSeconds(target)
        val stream = when (val r = lock.withLock { openStream(source, segS) }) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r
        }
        // The wait for the live start point (12 to 30 s) holds neither the lock nor a thread, and ends as soon as the
        // caller is cancelled or stopMirroring()/close() closes the stream: a stop while « Connexion en cours » tears
        // the session down at once.
        val legal = try {
            stream.awaitLiveStart(startTimeoutMs(segS))
        } catch (e: kotlinx.coroutines.CancellationException) {
            withContext(NonCancellable) { lock.withLock { dropStream(stream) } }
            throw e
        }
        var watch = when (val r = lock.withLock { handOff(stream, legal) }) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r
        }
        // Accepted is not playing: a receiver may answer /play with 200 and spin forever. « Connexion en cours »
        // stays (the core is still in this call, at « Envoi de l’image ») until the receiver shows it plays, with
        // neither the lock nor a thread held, so stopMirroring()/close() and cancellation end the wait at once.
        val queue = session.mode == AirPlayMode.Queue
        // Only a receiver that also has /play is hurried to it: a queue-only one (tvOS 18+) may be slow to fetch.
        var wait = awaitProof(stream, watch, gated = queue && target.playV1)
        // The play queue refused the item (unhandledURL) or the receiver never fetched the playlist it was given:
        // the same stream by /play in this session (pyatv's play_url), judged the same way, with no second queue wait.
        val unhandled = wait.verdict as? PlaybackProof.Verdict.Unhandled
        if (queue && (unhandled != null || wait.noFetch)) {
            val why = unhandled?.let { "unhandledURL (asked for ${it.what})" } ?: "playlist not fetched in ${seconds(wait.waitedMs)} s"
            watch = when (val r = lock.withLock { playInstead(stream, watch, why, refusesUrls = unhandled != null) }) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> return r
            }
            wait = awaitProof(stream, watch, gated = true)
        }
        return lock.withLock { judge(stream, watch, wait.verdict, wait.waitedMs, wait.noFetch) }
    }

    /**
     * The live screen on the mirroring session ([LiveScreen]): Ok once the receiver kept the pictures for
     * [liveProofMs]. Its data connection closing later ends the link (the TV's own Stop, its input changed).
     */
    private suspend fun startLive(source: MirrorSource): CastResult<Unit> {
        val s = session
        val live = LiveScreen(s, log)
        liveStopped = false
        liveScreen = live
        val r = live.start(source, liveProofMs) { e ->
            // Only once it runs: while it starts, the failure is start()'s answer.
            if (session === s && liveScreen === live && mirroring && !closing) {
                log.line(CastJournal.Step.Link, CastJournal.Outcome.Ended, "live screen: ${if (e is MirrorStream.LocalEnd) "stream ended on the phone: ${e.message}" else "receiver closed the data connection${e?.let { " (${it.javaClass.simpleName})" } ?: ""}"}: ${live.running?.describe() ?: ""}")
                _link.value = if (e == null) LinkState.Closed else LinkState.Lost(AirPlayErrors.forIo(e, "live screen"))
            }
        }
        if (r is CastResult.Ok) mirroring = true
        else if (liveScreen === live) liveScreen = null
        return r
    }

    /** How a wait for proof ended: its [verdict] (null: none), how long it waited, and whether no playlist was fetched. */
    private class Wait(val verdict: PlaybackProof.Verdict?, val waitedMs: Long, val noFetch: Boolean = false)

    /**
     * Waits for [watch]'s verdict: [stallProofMs] for a receiver with no sign of life, [playProofMs] for one that
     * shows some. [gated]: a receiver that has not fetched the playlist within [fetchProofMs] ends the wait at once
     * (noFetch). Cancellation stops the item and the stream.
     */
    private suspend fun awaitProof(stream: HlsLiveStream, watch: PlaybackProof, gated: Boolean): Wait = try {
        suspend fun until(ms: Long) = if (ms <= 0) null else withTimeoutOrNull(ms) { watch.verdict.first { it != null } }
        val stall = minOf(stallProofMs, playProofMs)
        var waited = 0L
        var early: Wait? = null
        if (gated && fetchProofMs < stall) {
            val v = until(fetchProofMs)
            waited = fetchProofMs
            if (v != null) early = Wait(v, waited)
            else if (!watch.playlistFetched) early = Wait(null, waited, noFetch = true)
        }
        early ?: run {
            val v = until(stall - waited)
            when {
                v != null -> Wait(v, stall)
                watch.alive == null || stall >= playProofMs -> Wait(null, stall)
                else -> Wait(until(playProofMs - stall), playProofMs)
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        withContext(NonCancellable) { lock.withLock { abandon(stream, watch, "cancelled while waiting for playback") } }
        throw e
    }

    /**
     * The delayed screen by `/play` after the play queue did not take it ([why]), in the same session (under
     * [lock]): the queue's item is removed, the session goes on in `/play` mode, the same playlist is sent, and a
     * new proof watches it. A `/play` the receiver refuses ends it at once (NotSupported). [refusesUrls]: the queue
     * answered `unhandledURLRequest`, so the connection's later items go by `/play` too ([queueRefusesUrls]).
     */
    private suspend fun playInstead(stream: HlsLiveStream, old: PlaybackProof, why: String, refusesUrls: Boolean): CastResult<PlaybackProof> = guard("mirror") {
        if (proof === old) proof = null
        if (closing || hls !== stream) return@guard CastResult.Err(CastError.Failed("stopped before playback"))
        poll?.cancel()
        val s = session
        val st = stream.stats()
        val watch = PlaybackProof(stream.targetDurationS, st.mediaSequence + st.segments - 1)
        switching = true
        val r = try {
            val stop = dropQueueItem(s)
            s.usePlay()
            if (refusesUrls) queueRefusesUrls = true
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Started, "queue $why -> /play; queue stop: $stop; then ${old.describe(stream.stats())}")
            proof = watch
            playUrl(s, stream.playlistUrl, 0, null, live = true, autoplay = true)
        } finally {
            switching = false
        }
        if (r is CastResult.Ok) {
            startPolling(s)
            CastResult.Ok(watch)
        } else {
            val error = (r as CastResult.Err).error
            abandon(stream, watch, null)
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "/play after the queue's $why: $error")
            CastResult.Err(CastError.NotSupported("AirPlay receiver took the stream neither in the play queue ($why) nor by /play (${error.detail ?: error})"))
        }
    }

    /** Hands the playlist to the receiver once the stream has its live start (under [lock]); the proof to wait for. */
    private suspend fun handOff(stream: HlsLiveStream, legal: Boolean): CastResult<PlaybackProof> = guard("mirror") {
        // Stopped or closed during the wait: no /play for a stream that is gone.
        if (closing || hls !== stream) {
            dropStream(stream)
            return@guard CastResult.Err(CastError.Failed("stopped before the live start"))
        }
        if (!legal && !stream.ready) {
            dropStream(stream)
            return@guard CastResult.Err(CastError.CaptureFailed("no HLS segment"))
        }
        val s = freshSession()
        if (queueRefusesUrls && s.mode == AirPlayMode.Queue) s.usePlay()
        val st = stream.stats()
        log.line(
            CastJournal.Step.StartMirroring, CastJournal.Outcome.Started,
            "HLS ${hostPort(stream.playlistUrl)} · ${s.mode} · ${st.describe()}${if (legal) "" else " · no live start point yet"}",
        )
        mirroring = true
        item = stream.playlistUrl
        lastMedia = null
        // Watching from before /play: the receiver may fetch while /play is still answered.
        val watch = PlaybackProof(stream.targetDurationS, st.mediaSequence + st.segments - 1)
        proof = watch
        val r = playUrl(s, stream.playlistUrl, 0, null, live = true, autoplay = true)
        if (r is CastResult.Ok) {
            startPolling(s)
            CastResult.Ok(watch)
        } else {
            proof = null
            dropStream(stream)
            mirroring = false
            r as CastResult.Err
        }
    }

    /** What the wait for playback ended with ([verdict] null: no proof in [waitedMs]), under [lock]. */
    private suspend fun judge(
        stream: HlsLiveStream,
        watch: PlaybackProof,
        verdict: PlaybackProof.Verdict?,
        waitedMs: Long,
        noFetch: Boolean = false,
    ): CastResult<Unit> {
        if (proof === watch) proof = null
        return when {
            verdict is PlaybackProof.Verdict.Playing -> {
                log.line(CastJournal.Step.Status, CastJournal.Outcome.Ok, "receiver plays: ${verdict.why}")
                CastResult.Done
            }
            // Stopped or closed during the wait: stopMirroring()/close() already ended the item and the stream.
            verdict == PlaybackProof.Verdict.Aborted || closing || hls !== stream ->
                CastResult.Err(CastError.Failed("stopped before playback"))
            else -> {
                val seen = watch.describe(stream.stats())
                val s = seconds(waitedMs)
                val why = when {
                    verdict is PlaybackProof.Verdict.Failed -> "reported ${verdict.why}"
                    verdict is PlaybackProof.Verdict.Unhandled -> "asked Allcast to fetch ${verdict.what} (unhandledURLRequest)"
                    noFetch -> "playlist not fetched in $s s"
                    watch.alive == null -> "no sign of life in $s s"
                    else -> "no moving position in $s s"
                }
                val stop = abandon(stream, watch, null)
                // The whole evidence here; the error the core journals next stays short.
                log.line(
                    CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed,
                    "receiver accepted the stream but never played it ($why): $seen; stop: ${stop ?: "not sent"}",
                )
                val detail = "AirPlay receiver accepted the stream but never played it: $why"
                // A receiver error is about this stream: with no protocol left, the user hears it as such.
                CastResult.Err(if (verdict is PlaybackProof.Verdict.Failed) CastError.MediaNotSupported(detail) else CastError.NotSupported(detail))
            }
        }
    }

    /**
     * Gives up on the delayed screen [stream] (under [lock]): the polling, the item on the receiver (`POST /stop`, or
     * the play queue's `stop`), then the stream. The answer to the stop, if one was sent.
     */
    private suspend fun abandon(stream: HlsLiveStream, watch: PlaybackProof, why: String?): String? {
        if (proof === watch) proof = null
        if (hls !== stream) return null
        poll?.cancel()
        mirroring = false
        val stop = withContext(NonCancellable) { runCatching { session.stopPlayback() }.getOrNull() }
        if (why != null) log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Cancelled, "$why; stop: ${stop ?: "not sent"}")
        dropStream(stream)
        return stop
    }

    /** Opens the capture for HLS and starts the live stream (under [lock]). */
    private suspend fun openStream(source: MirrorSource, segS: Int): CastResult<HlsLiveStream> = guard("mirror") {
        if (!target.hls) return@guard CastResult.Err(CastError.NotSupported("no HLS"))
        if (closing) return@guard CastResult.Err(CastError.Failed("closed"))
        val opened = source.open(
            StreamRequest(
                maxWidth = 1920, maxHeight = 1080, maxFps = 30, maxBitrate = 8_000_000,
                keyFrameIntervalS = segS, canvas = Canvas.Landscape, audio = AudioCodec.Aac,
            ),
        )
        if (opened is CastResult.Err) return@guard opened
        // The PMT lists the tracks the stream starts with: a stream started before the AAC encoder's first output
        // would stay video-only.
        if (source.bus.audio.value == null) withTimeoutOrNull(AUDIO_WAIT_MS) { source.bus.audio.first { it != null } }
        val l = when (val r = lease()) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return@guard r
        }
        hls?.close()
        val stream = HlsLiveStream(
            l, source.bus, prefix = "airplay", container = HlsContainer.Ts, targetDurationS = segS,
            onFetch = { f -> diag?.fetch(f); proof?.fetch(f) },
        )
        diag = PlaybackDiagnostics(log, stats = { stream.stats() })
        hls = stream.start()
        CastResult.Ok(stream)
    }

    /** Ends [stream] and forgets it if it is still the current one (under [lock]). */
    private fun dropStream(stream: HlsLiveStream) {
        stream.close()
        if (hls === stream) { hls = null; diag = null }
    }

    override suspend fun stopMirroring() {
        proof?.abort()
        liveScreen?.let { live ->
            liveScreen = null
            liveStopped = true
            val sent = live.running?.describe()
            live.stop()?.let { log.line(CastJournal.Step.Link, CastJournal.Outcome.Ended, "live screen TEARDOWN: $it${sent?.let { d -> "; sent $d" } ?: ""}") }
        }
        lock.withLock {
            mirroring = false
            poll?.cancel()
            // The receiver's player goes first (POST /stop), then the stream it reads.
            session.stopPlayback()?.let { log.line(CastJournal.Step.Link, CastJournal.Outcome.Ended, "stop: $it") }
            hls?.close()
            hls = null
            diag = null
        }
    }

    override suspend fun close() {
        if (closing) return
        closing = true
        proof?.abort()
        withContext(NonCancellable) {
            liveScreen?.let { liveScreen = null; it.stop() }
            poll?.cancel()
            runCatching { session.close() }
            hls?.close()
            hls = null
            diag = null
        }
    }

    private fun rateText(r: Double) = "%.6f".format(Locale.ROOT, r)

    /** [ms] as seconds for the journal: « 5 », « 2.5 ». */
    private fun seconds(ms: Long) = if (ms % 1000 == 0L) "${ms / 1000}" else "%.1f".format(Locale.ROOT, ms / 1000.0)

    companion object {
        const val POLL_MS = 1000L

        /**
         * HLS segment length on TVs built on a third-party AirPlay receiver (Philips, Sony, TCL, LG…): 4 s. Their
         * receiver SDK buffers forever on 2-second live segments while it plays 4-second ones (Apple Developer Forums
         * thread 750162, receiver SDK 3.3.0.54; the Philips 55OLED760 spun the same way). The screen is then about
         * 15 to 20 s late: 3 segments of hold-back plus the one being made.
         */
        const val SEGMENT_S = 4

        /** On an Apple TV (tvOS's own player): ~8-10 s behind the phone (research §4.2). */
        const val APPLE_SEGMENT_S = 2

        /** How long the audio format may take to appear after the capture opened. */
        const val AUDIO_WAIT_MS = 2000L

        fun segmentSeconds(target: AirPlayTarget) = if (target.apple) APPLE_SEGMENT_S else SEGMENT_S

        /** Enough for the live start point (about 4 segments) and a slow first key frame. */
        fun startTimeoutMs(segS: Int) = segS * 6_000L + 5_000L

        /** `host:port` of [url]: the journal never shows the lease's token. */
        fun hostPort(url: String): String = runCatching { URI(url).let { "${it.host}:${it.port}" } }.getOrDefault("?")

        const val MAX_PHOTO_BYTES = 32 * 1024 * 1024
    }
}

/**
 * The `/play` request of an encrypted AirPlay 2 session, as pyatv sends it (`AirPlayV2.play_url`, headers of
 * `protocols/raop/protocols/airplayv2.py`), minus what would borrow an Apple device's identity (model, OS build, MAC)
 * and the timing figures it sends « for reference ». A live stream is `streaming`, as in the play queue.
 */
object PlayRequest {
    val headers: List<Pair<String, String>> = listOf("X-Apple-ProtocolVersion" to "1", "X-Apple-Stream-ID" to "1")

    fun body(url: String, startMs: Long, rate: Double, live: Boolean): Map<String, Any?> = mapOf(
        "Content-Location" to url,
        "Start-Position-Seconds" to startMs / 1000.0,
        "uuid" to UUID.randomUUID().toString().uppercase(),
        "streamType" to 1,
        "mediaType" to if (live) "streaming" else "file",
        "playbackRestrictions" to 0,
        "referenceRestrictions" to 3,
        "clientBundleID" to "com.allcast",
        "clientProcName" to SenderIdentity.CLIENT_NAME,
        "volume" to 1.0,
        "rate" to rate,
    )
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
