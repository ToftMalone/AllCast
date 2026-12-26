package com.allcast.protocol.airplay

import com.allcast.model.SyncApply
import com.allcast.cast.Canvas
import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorSource
import com.allcast.cast.RemoteVolume
import com.allcast.cast.SoundSync

import com.allcast.cast.TvVolume
import com.allcast.cast.StreamRequest
import com.allcast.capture.AudioCodec
import com.allcast.model.Protocol
import com.allcast.stream.HlsContainer
import com.allcast.stream.HlsLiveStream
import com.allcast.stream.HttpLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * An open AirPlay session as the core sees it: the screen live ([LiveScreen], when [first] is a mirroring session) or
 * as a live HLS stream 15 to 20 s late, handed to the receiver by URL (play queue or `/play`).
 *
 * [reopen] opens a new session on the same receiver (pairing kept in memory, so no code): the HLS stream after a
 * live screen that failed goes on a session of its own.
 */
class AirPlayConnection internal constructor(
    first: AirPlaySession,
    private val scope: CoroutineScope,
    private val reopen: suspend () -> AirPlaySession,
    private val lease: suspend () -> CastResult<HttpLease>,
    private val log: AirPlayLog = AirPlayLog.None,
    /** When the live screen fails, the HLS stream on a new session; else the failure goes back to the core. */
    private val hlsAfterLive: Boolean = true,
    /**
     * A new mirroring session on the same receiver, as a reconnection opens it (pairing kept in memory: no code, never a
     * new pairing): the live screen once more in H.264 after its HEVC failed. Null: no second try.
     */
    private val reopenLive: (suspend () -> AirPlaySession)? = null,
) : CastConnection {
    override val protocol = Protocol.AirPlay
    private val target = first.target

    /** Null for a receiver taken without a code: a transient pairing, or none, tells nobody apart. */
    override val peerIdentity: String? =
        PairingMemory[target.memoryKey]?.let { keys ->
            MessageDigest.getInstance("SHA-256").digest(keys.publicKey).joinToString("") { "%02x".format(it) }
        }

    override val capabilities: ConnectionCapabilities
        get() = ConnectionCapabilities(delayedMirror = !session.mirror)

    /** The live screen while it runs. */
    @Volatile private var liveScreen: LiveScreen? = null
    /** stopMirroring() came while the live screen was starting: no HLS stream after it. */
    @Volatile private var liveStopped = false
    /** The last live screen failed while it sent HEVC. */
    @Volatile private var lastLiveHevc = false

    /** How long the receiver must keep the live screen before it counts as sent ([LiveScreen.PROOF_MS]; tests shorten it). */
    internal var liveProofMs: Long = LiveScreen.PROOF_MS

    private val _link = MutableStateFlow<LinkState>(LinkState.Connected)
    override val link: StateFlow<LinkState> = _link

    private val lock = Mutex()
    private var session: AirPlaySession = first
    private var item: String? = null
    private var used = false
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
     * then on, this connection's streams go by `/play` (sessions opened later included).
     */
    @Volatile private var queueRefusesUrls = false
    /**
     * The `unhandledURLRequest`s already acted on in this session ([UnhandledUrl.key]): the receiver gets no
     * `unhandledURLResponse` and may send one again, and a repeat of the queue's request must not judge `/play`.
     * Hashes ([UnhandledUrl.key]), [UNHANDLED_SEEN_MAX] at most.
     */
    private val unhandledSeen: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    /**
     * While the queue's item is replaced by `POST /play` ([playInstead]): an `unhandledURLRequest` or a « stopped »
     * that comes before `/play` is answered still belongs to the queue.
     */
    @Volatile private var switching = false
    private var mirroring = false
    @Volatile private var closing = false

    /** The receiver's volume while the live screen sends its sound (the phone's volume keys then drive it). */
    private val _tvVolume = MutableStateFlow<TvVolume?>(null)
    override val tvVolume: StateFlow<TvVolume?> = _tvVolume.asStateFlow()

    /** « Synchro du son » (ms), and the pictures' extra lead the running live screen started with ([SoundSync]). */
    @Volatile private var syncOffsetMs = 0
    @Volatile private var videoDelayMs = 0

    init {
        attach(first)
    }

    /**
     * Listens to [s], the session from now on ([session]): the link is up again, whatever became of the session it
     * replaces (a receiver may drop the mirroring session while its live screen fails, then play the HLS stream).
     */
    private fun attach(s: AirPlaySession) {
        _link.value = LinkState.Connected
        s.listener = object : SessionListener {
            override fun onCommand(command: Map<String, Any?>) {
                if (session !== s) return
                if (s.mirror) { liveScreen?.event(command); return }
                diag?.queueMessage(command)
                if (UnhandledUrl.isRequest(command)) {
                    unhandledUrl(command)
                    return
                }
                proof?.queueMessage(command)
                val r = when (val m = PlaybackParser.queueMessage(command)) {
                    is PlaybackParser.QueueMessage.Report -> m.report
                    is PlaybackParser.QueueMessage.Response -> m.report
                    PlaybackParser.QueueMessage.Other -> null
                } ?: return
                if (r.stoppedByReceiver && unproven()) return
                report(r)
            }

            override fun onEnded(byReceiver: Boolean, error: CastError?) {
                if (session !== s || closing) return
                _link.value = if (byReceiver || error == null) LinkState.Closed else LinkState.Lost(error)
            }
        }
    }

    /**
     * The receiver asked Allcast to fetch the item's URL for it ([UnhandledUrl]): it will not fetch it. While the
     * delayed screen waits for proof, the wait decides ([PlaybackProof.Verdict.Unhandled]); later, nothing does.
     */
    private fun unhandledUrl(command: Map<String, Any?>) {
        val what = UnhandledUrl.describe(command, item)
        fun ignore(why: String) = log.line(CastJournal.Step.Status, CastJournal.Outcome.Ok, "unhandledURL for $what ignored: $why")
        // Sent before /play was answered, or sent again: it answers the queue's item, not /play.
        if (switching) return ignore("/play not answered yet")
        // At most UNHANDLED_SEEN_MAX remembered: past that, every further one counts as a repeat (a receiver
        // that sends them without end must not grow the session's memory).
        if (unhandledSeen.size >= UNHANDLED_SEEN_MAX || !unhandledSeen.add(UnhandledUrl.key(command))) return ignore("a repeat")
        proof?.let { it.unhandled(what); return }
        ignore("nothing of Allcast's waits for it")
    }

    /**
     * Whether nothing is proven to play yet: a « stopped » on the event channel is then not the TV's Stop. It may be the
     * queue's item that never loaded, or the answer to [dropQueueItem]'s own `stop` while `/play` takes over from the
     * queue ([switching]) or a little later. A real Stop leaves the stream without proof, which ends it.
     */
    private fun unproven(): Boolean = switching || proof != null

    /** Removes the play queue's item before `/play` takes over: the queue's `stop`. Its status, or the I/O error. */
    private suspend fun dropQueueItem(s: AirPlaySession): String = try {
        withTimeoutOrNull(AirPlaySession.TEARDOWN_STEP_MS) { s.command(mapOf("type" to "stop")) }?.status?.toString() ?: "timeout"
    } catch (e: IOException) {
        e.javaClass.simpleName
    }

    /** What the receiver reports about the stream once it plays (the wait for proof reads its own copy). */
    private fun report(r: PlaybackReport) {
        // An error is the proof's to judge while it waits (PlaybackProof); later the link says what happens.
        if (r.error != null) return
        if (r.stoppedByReceiver && !closing) {
            // The TV's own Stop (or another sender): the session is over for us.
            if (mirroring || started) _link.value = LinkState.Closed
            return
        }
        if (r.state == PlaybackState.Playing || r.durationMs != null) started = true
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

    /** The session for the stream: the first one, else a fresh one (see the class comment). */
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

    /** Starts the live stream [url] on [s]: the play queue, or `/play`. */
    private suspend fun playUrl(s: AirPlaySession, url: String): CastResult<Unit> {
        return when (s.mode) {
            AirPlayMode.Queue -> {
                val uuid = UUID.randomUUID().toString().uppercase()
                val insert = s.command(mapOf("type" to "insertPlayQueueItem", "item" to QueueItems.item(uuid, url)))
                if (!insert.ok) return CastResult.Err(AirPlayErrors.forStatus(insert.status, "insertPlayQueueItem"))
                s.played = true
                // Pause at the end of the item instead of moving on (iOS, macOS).
                s.command(mapOf("type" to "setProperty", "property" to "actionAtItemEnd", "value" to 1))
                checked(s.command(mapOf("type" to "setRate", "rate" to RATE)), "setRate")
            }
            AirPlayMode.PlayEncrypted -> {
                val play = s.http("POST", "/play", Plist.encodeBinary(PlayRequest.body(url)), ControlChannel.BPLIST, PlayRequest.headers)
                if (!play.ok) return CastResult.Err(AirPlayErrors.forStatus(play.status, "/play"))
                s.played = true
                // What pyatv sends after /play (AirPlayV2.play_url); /rate matters most: without it the item starts paused.
                s.control("PUT", "/setProperty?isInterestedInDateRange", Plist.encodeBinary(mapOf("value" to true)), ControlChannel.BPLIST)
                s.control("PUT", "/setProperty?actionAtItemEnd", Plist.encodeBinary(mapOf("value" to 0)), ControlChannel.BPLIST)
                val r = checked(s.control("POST", "/rate?value=${rateText(RATE)}"), "/rate")
                s.control("PUT", "/setProperty?forwardEndTime", Plist.encodeBinary(mapOf("value" to QueueItems.invalidTime)), ControlChannel.BPLIST)
                s.control("PUT", "/setProperty?reverseEndTime", Plist.encodeBinary(mapOf("value" to QueueItems.invalidTime)), ControlChannel.BPLIST)
                r
            }
            AirPlayMode.PlayPlain -> {
                // Start-Position is a fraction of the duration in AirPlay 1: the live edge's start.
                val text = "Content-Location: $url\nStart-Position: 0.000000\n"
                val play = s.http("POST", "/play", text.toByteArray(), ControlChannel.TEXT_PARAMETERS)
                if (!play.ok) return CastResult.Err(AirPlayErrors.forStatus(play.status, "/play"))
                s.played = true
                CastResult.Done
            }
        }
    }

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

    /**
     * The screen as a live HLS stream (docs/research/airplay.md §4.2). The playlist is handed over only once it has a
     * legal live start point (three target durations of media, [com.allcast.stream.HlsLiveStart]), with the audio
     * track in it from the first segment; then the receiver's requests and reports go to the technical journal.
     * Done only once the receiver shows it plays ([PlaybackProof]: its position moves) within [playProofMs], or
     * [stallProofMs] when it gives no sign of life at all; otherwise the item is stopped on the receiver and the answer
     * is NotSupported (StreamNotSupported when the receiver reported an error), so the core goes on with the next
     * protocol on the same capture. Worst case before that: the live start (12 to 30 s) plus [playProofMs].
     * In the play queue, a receiver that answers the item with `unhandledURLRequest` ([UnhandledUrl]), or one that also
     * has `/play` (feature bit 0) and has not fetched the playlist within [fetchProofMs], gets the same stream by
     * `/play` in the same session ([playInstead]); there, a new `unhandledURLRequest`, a refused `/play` or no fetch
     * within [fetchProofMs] ends it at once (NotSupported). A queue-only receiver (tvOS 18 and later) that has not
     * fetched yet keeps the usual waits.
     */
    override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
        if (session.mirror) {
            var r = startLive(source)
            val again = reopenLive
            if (r is CastResult.Err && lastLiveHevc && again != null && !closing && !liveStopped) {
                // The HEVC live screen failed (HevcMemory now says H.264 for this receiver): once more, in H.264, on a
                // new mirroring session (the receiver may hold the first one's streams), before anything else.
                val error = r.error
                log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Started, "live screen in HEVC failed (${error.detail ?: error}): once more in H.264 on a new session")
                val switched = lock.withLock {
                    guard("mirror") {
                        val old = session
                        old.close()
                        if (closing) return@guard CastResult.Err(CastError.Failed("closed"))
                        val s = again()
                        session = s
                        attach(s)
                        CastResult.Done
                    }
                }
                // A new session that does not open: the HLS stream as after any live screen that failed.
                if (switched is CastResult.Err) r = switched else if (session.mirror) r = startLive(source)
            }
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
        videoDelayMs = SoundSync.videoDelayMs(syncOffsetMs)
        val live = LiveScreen(s, log, videoDelayMs, onVolume = { db ->
            if (session === s && liveScreen != null) _tvVolume.value = RemoteVolume.airPlayVolume(db)
        })
        live.setAudioDelayMs(SoundSync.plan(syncOffsetMs, videoDelayMs).audioDelayMs)
        liveStopped = false
        liveScreen = live
        val r = live.start(source, liveProofMs) { e ->
            // Only once it runs: while it starts, the failure is start()'s answer.
            if (session === s && liveScreen === live && mirroring && !closing) {
                log.line(CastJournal.Step.Link, CastJournal.Outcome.Ended, "live screen: ${if (e is MirrorStream.LocalEnd) "stream ended on the phone: ${e.message}" else "receiver closed the data connection${e?.let { " (${it.javaClass.simpleName})" } ?: ""}"}: ${live.describe() ?: ""}")
                _tvVolume.value = null
                _link.value = if (e == null) LinkState.Closed else LinkState.Lost(AirPlayErrors.forIo(e, "live screen"))
            }
        }
        lastLiveHevc = live.hevcFailed
        if (r is CastResult.Ok) mirroring = true
        else if (liveScreen === live) { liveScreen = null; _tvVolume.value = null }
        return r
    }

    /** The live screen while it sends the phone's sound: the one whose receiver volume the keys drive. */
    private fun liveSound(): LiveScreen? = liveScreen?.takeIf { it.sound != null && !session.control.closed }

    override suspend fun setTvVolume(level: Double): Boolean {
        liveSound() ?: return false
        val db = RemoteVolume.airPlayDb(level)
        val r = try {
            session.control.request("SET_PARAMETER", body = ScreenAudioPolicy.volumeBody(db).toByteArray(), contentType = ControlChannel.TEXT_PARAMETERS)
        } catch (e: IOException) {
            return false
        }
        if (!r.ok) return false
        if (liveScreen != null) _tvVolume.value = RemoteVolume.airPlayVolume(db)
        return true
    }

    override suspend fun refreshTvVolume() {
        if (liveSound()?.volumeReadable != true) return
        val r = try {
            session.control.request("GET_PARAMETER", body = "volume\r\n".toByteArray(), contentType = ControlChannel.TEXT_PARAMETERS)
        } catch (e: IOException) {
            return
        }
        val db = if (r.ok) ScreenAudioPolicy.parseVolume(String(r.body, Charsets.UTF_8)) else null
        if (db != null && liveScreen != null) _tvVolume.value = RemoteVolume.airPlayVolume(db)
    }

    override fun setSoundSync(offsetMs: Int): SyncApply {
        syncOffsetMs = SoundSync.clamp(offsetMs)
        val live = liveScreen
        return when {
            live != null -> {
                val plan = SoundSync.plan(syncOffsetMs, videoDelayMs)
                live.setAudioDelayMs(plan.audioDelayMs)
                if (plan.exact) SyncApply.Live else SyncApply.NextConnection
            }
            // The delayed HLS stream: the TV's own player times it.
            hls != null || (mirroring && !session.mirror) -> SyncApply.Unsupported
            else -> SyncApply.Live
        }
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
            playUrl(s, stream.playlistUrl)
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
        // Watching from before /play: the receiver may fetch while /play is still answered.
        val watch = PlaybackProof(stream.targetDurationS, st.mediaSequence + st.segments - 1)
        proof = watch
        val r = playUrl(s, stream.playlistUrl)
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
                CastResult.Err(if (verdict is PlaybackProof.Verdict.Failed) CastError.StreamNotSupported(detail) else CastError.NotSupported(detail))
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
                // No feedback, and a change of size costs the HLS stream a discontinuity: « Auto » stays at 1080p30.
                adaptive = false,
            ),
        )
        if (opened is CastResult.Err) return@guard opened
        (opened as? CastResult.Ok)?.value?.video?.let { v ->
            log.line(
                CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok,
                "delayed screen video: H.264 ${v.width}×${v.height}@${v.fps} (HLS: at most 1080p30; this path learns nothing of the receiver's screen)",
            )
        }
        // The PMT lists the tracks the stream starts with: a stream started before the AAC encoder's first output
        // would stay video-only.
        if (source.bus.audio.value == null) withTimeoutOrNull(AUDIO_WAIT_MS) { source.bus.audio.first { it != null } }
        val l = when (val r = lease()) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return@guard r
        }
        hls?.close()
        // The stream owns its lease: closing it (stopMirroring, close, a stream dropped) lets the local server go.
        val stream = HlsLiveStream(
            l, source.bus, prefix = "airplay", container = HlsContainer.Ts, targetDurationS = segS,
            onFetch = { f -> diag?.fetch(f); proof?.fetch(f) }, closeLease = true,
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
        _tvVolume.value = null
        liveScreen?.let { live ->
            liveScreen = null
            liveStopped = true
            val sent = live.describe()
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
        _tvVolume.value = null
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
        /** The most `unhandledURLRequest`s a session remembers ([UnhandledUrl.key]). */
        const val UNHANDLED_SEEN_MAX = 64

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

        /** The rate the stream plays at: live, never paused by Allcast. */
        const val RATE = 1.0
    }
}

/**
 * The `/play` request of an encrypted AirPlay 2 session, as pyatv sends it (`AirPlayV2.play_url`, headers of
 * `protocols/raop/protocols/airplayv2.py`), minus what would borrow an Apple device's identity (model, OS build, MAC)
 * and the timing figures it sends « for reference ». The screen's live stream is `streaming`, as in the play queue.
 */
object PlayRequest {
    val headers: List<Pair<String, String>> = listOf("X-Apple-ProtocolVersion" to "1", "X-Apple-Stream-ID" to "1")

    fun body(url: String): Map<String, Any?> = mapOf(
        "Content-Location" to url,
        "Start-Position-Seconds" to 0.0,
        "uuid" to UUID.randomUUID().toString().uppercase(),
        "streamType" to 1,
        "mediaType" to "streaming",
        "playbackRestrictions" to 0,
        "referenceRestrictions" to 3,
        "clientBundleID" to "com.allcast",
        "clientProcName" to SenderIdentity.CLIENT_NAME,
        "volume" to 1.0,
        "rate" to AirPlayConnection.RATE,
    )
}

/** The play-queue items macOS sends (pyatv PR #2941 `_queue_item`, dart_cast `unifiedQueueItem`). */
object QueueItems {
    /** An invalid CMTime (all zeros): « no time » for `timeToPausePlayback` / `timeToPauseBuffering`. */
    val invalidTime: Map<String, Any?> = mapOf("flags" to 0, "value" to 0, "epoch" to 0, "timescale" to 0)

    /**
     * The screen's live HLS stream: « streaming » (a live playlist sent as « file » never starts, PR #2941); receivers
     * built on Apple's receiver web app read the playlist from HLS-Content-Location (dart_cast).
     */
    fun item(uuid: String, url: String): Map<String, Any?> = buildMap {
        put("uuid", uuid)
        put("Content-Location", url)
        put("playbackRestrictions", 0)
        put("referenceRestrictions", 3)
        put("supportsIntegratedTimeline", false)
        put("allowedCommonMediaClientDataKeys", 0)
        put("snapTimeToPausePlayback", false)
        put("clientBundleID", "com.allcast")
        put("mediaType", "streaming")
        put("HLS-Content-Location", url)
        put("timeToPausePlayback", invalidTime)
        put("timeToPauseBuffering", invalidTime)
    }
}
