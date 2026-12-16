package com.allcast.protocol.googlecast

import com.allcast.model.SyncApply
import com.allcast.capture.AudioCodec
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.Canvas
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorLinkStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.PauseCard
import com.allcast.cast.SoundSync
import com.allcast.cast.StreamRequest
import com.allcast.cast.CastJournal
import com.allcast.cast.TvVolume
import com.allcast.cast.VideoMode
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Protocol
import com.allcast.stream.Aac
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A connection to one Cast receiver with Google's mirroring receiver running (Cast Streaming).
 *
 * Link: Lost when the TLS channel drops or the heartbeat stops (or, while mirroring, the receiver's RTCP stops);
 * Closed when the receiver ends the app (its own remote, another sender's app) or closes our virtual connection.
 */
class GoogleCastConnection internal constructor(
    private val channel: CastChannel,
    private val app: ReceiverApp,
    private val context: CastContext,
    private val host: String,
    private val timing: GoogleCastProtocol.Timing,
    /** The SHA-256 of the receiver's TLS certificate ([CastStreams.peerCertificate]). */
    override val peerIdentity: String? = null,
) : CastConnection {
    private val transportId = app.transportId!!
    private val sessionId = app.sessionId!!

    override val protocol: Protocol = Protocol.GoogleCast

    // Paused without the TV card, MirrorSession sends nothing: the capture need not encode then. With the card, its
    // pictures and the silence keep going (MirrorSession.showCard), until the capture stops encoding a few seconds later
    // (CastController.CARD_SETTLE_MS): the receiver keeps the card it shows.
    override val capabilities: ConnectionCapabilities = ConnectionCapabilities(delayedMirror = false, framesWhilePaused = false)

    private val _link = MutableStateFlow<LinkState>(LinkState.Connected)
    override val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _mirrorStats = MutableStateFlow(MirrorLinkStats())
    override val mirrorStats: StateFlow<MirrorLinkStats> = _mirrorStats.asStateFlow()

    private val closing = AtomicBoolean(false)
    @Volatile private var mirror: MirrorSession? = null
    private var mirrorStatsJob: Job? = null
    private val offerSeq = AtomicInteger(1)

    private val _tvVolume = MutableStateFlow<TvVolume?>(null)
    override val tvVolume: StateFlow<TvVolume?> = _tvVolume.asStateFlow()
    /** What the receiver said of its volume last, for the journal (once per kind of change). */
    @Volatile private var volumeSaid: String? = null

    /** « Synchro du son » (ms), and the picture's delay the running stream started with ([SoundSync]). */
    @Volatile private var syncOffsetMs = 0
    @Volatile private var videoDelayMs = 0

    internal fun start() {
        channel.addListener(::onInbound)
        // The receiver's volume (RECEIVER_STATUS; it sends one again at each change, its own remote's included).
        context.scope.launch(Dispatchers.IO) {
            channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "GET_STATUS"), VOLUME_TIMEOUT_MS)
        }
        context.scope.launch(Dispatchers.Default) {
            channel.state.collect { s ->
                when (s) {
                    is CastChannel.State.Lost -> if (!closing.get()) lose(CastError.LinkLost(s.reason))
                    CastChannel.State.Closed, CastChannel.State.Open -> Unit
                }
            }
        }
    }

    private fun lose(e: CastError) {
        if (_link.value == LinkState.Connected) _link.value = LinkState.Lost(e)
        mirror?.close()
    }

    private fun endedByReceiver() {
        if (closing.get()) return
        if (_link.value == LinkState.Connected) _link.value = LinkState.Closed
        mirror?.close()
    }

    // Inbound messages (the channel's reader thread).

    private fun onInbound(m: Inbound) {
        when (m.namespace) {
            Ns.RECEIVER -> ReceiverStatus.of(m)?.let { st ->
                onVolume(st)
                if (st.session(sessionId) == null) endedByReceiver()
            }
            Ns.CONNECTION -> if (m.type == "CLOSE" && m.source == transportId) endedByReceiver()
        }
    }

    /** The receiver's volume from its status: none to drive when it is fixed or not reported. */
    private fun onVolume(st: ReceiverStatus) {
        val level = st.volumeLevel
        val v = if (level == null || st.volumeControl.equals("fixed", ignoreCase = true)) null else TvVolume(level, st.muted == true)
        _tvVolume.value = v
        val said = when {
            v == null && st.volumeControl.equals("fixed", ignoreCase = true) -> "fixed"
            v == null -> "none"
            else -> "level"
        }
        if (said != volumeSaid) {
            volumeSaid = said
            context.journal(
                CastJournal.Step.Status, CastJournal.Outcome.Ok,
                when (said) {
                    "fixed" -> "receiver volume fixed (controlType fixed): the phone's volume keys stay on the phone"
                    "none" -> "receiver status without a volume: the phone's volume keys stay on the phone"
                    else -> "receiver volume ${v!!.describe()}${st.volumeControl?.let { " ($it)" } ?: ""}: the phone's volume keys can drive it"
                },
            )
        }
    }

    override suspend fun setTvVolume(level: Double): Boolean {
        val before = _tvVolume.value ?: return false
        val l = level.coerceIn(0.0, 1.0)
        val set = channel.request(
            CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "SET_VOLUME", "volume" to mapOf("level" to l)), VOLUME_TIMEOUT_MS,
        )
        if (set !is CastChannel.Reply.Got) return false
        // A muted receiver stays silent at any level: a key that turns it up unmutes it (as Google's senders do).
        val unmute = if (before.muted && l > 0.0) {
            channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "SET_VOLUME", "volume" to mapOf("muted" to false)), VOLUME_TIMEOUT_MS)
        } else null
        // The answer is a RECEIVER_STATUS (the last one sent wins); without one, what was asked.
        val answer = (unmute as? CastChannel.Reply.Got) ?: set
        ReceiverStatus.of(answer.inbound)?.let { onVolume(it) } ?: run { _tvVolume.value = TvVolume(l, before.muted && l <= 0.0) }
        return true
    }

    override fun setSoundSync(offsetMs: Int): SyncApply {
        syncOffsetMs = SoundSync.clamp(offsetMs)
        val m = mirror ?: return SyncApply.Live
        val plan = SoundSync.plan(syncOffsetMs, videoDelayMs)
        m.setAudioDelayUs(plan.audioDelayMs * 1000L)
        return if (plan.exact) SyncApply.Live else SyncApply.NextConnection
    }

    // Mirroring (Cast Streaming).

    override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
        stopMirroring()
        // The OFFER carries the most the capture could make during the session (any Qualité): the ANSWER bounds it.
        val offered = source.ceiling ?: fallbackCeiling(context.settings)
        val (width, height, fps) = offered
        val offerBitrate = if (offered.lines > 1080) MAX_VIDEO_BITRATE_UHD else MAX_VIDEO_BITRATE
        // An error ANSWER to the audio and video OFFER: once more with video only (a receiver that takes no AAC).
        var withAudio = true
        var offer: CastStreaming.Offer
        var answer: CastStreaming.Answer
        while (true) {
            val seq = offerSeq.getAndIncrement()
            offer = CastStreaming.offer(seq, width, height, fps, offerBitrate, audio = withAudio)
            val reply = channel.exchange(transportId, Ns.WEBRTC, offer.toJson(), timing.answerTimeoutMs) { m ->
                m.namespace == Ns.WEBRTC && m.type?.uppercase() == "ANSWER" && (m.json?.int("seqNum") ?: seq) == seq
            }
            answer = when (reply) {
                is CastChannel.Reply.Got -> when (val a = CastStreaming.parseAnswer(reply.inbound.json ?: emptyMap())) {
                    is CastStreaming.AnswerResult.Accepted -> a.answer
                    is CastStreaming.AnswerResult.Error -> {
                        val error = answerError(a, withAudio)
                        CastLog.w("mirroring: $error")
                        if (withAudio && error is CastError.NotSupported) { withAudio = false; continue }
                        return CastResult.Err(error)
                    }
                    CastStreaming.AnswerResult.Invalid -> return CastResult.Err(CastError.Failed("invalid ANSWER"))
                }
                CastChannel.Reply.TimedOut -> return CastResult.Err(CastError.Timeout("ANSWER"))
                CastChannel.Reply.Down -> return CastResult.Err(CastError.LinkLost("ANSWER"))
            }
            break
        }
        val videoOffer = offer.video!!
        val videoReceiverSsrc = answer.selected[videoOffer.index]
            ?: return CastResult.Err(CastError.NotSupported("the receiver took no H.264 video stream"))
        val audioOffer = offer.audio?.takeIf { answer.selected.containsKey(it.index) }
        val c = answer.constraints
        val maxBitrate = minOf(offerBitrate, c?.videoMaxBitRate?.takeIf { it > 0 } ?: offerBitrate)
        val allowed = CastVideoLimits.of(answer, offered)
        val request = StreamRequest(
            maxWidth = allowed.mode.width,
            maxHeight = allowed.mode.height,
            maxFps = allowed.mode.fps,
            maxBitrate = maxBitrate,
            maxPixelsPerSecond = allowed.pixelsPerSecond,
            keyFrameIntervalS = KEY_FRAME_INTERVAL_S,
            canvas = Canvas.Landscape,
            audio = if (audioOffer != null) AudioCodec.Aac else null,
            audioSampleRate = audioOffer?.timebase ?: 48_000,
            audioChannels = audioOffer?.channels ?: 2,
        )
        val format = when (val r = source.open(request)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r
        }
        val v = format.video
        context.journal(
            CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok,
            "video: offered H.264 up to $offered; receiver allows ${allowed.mode} (${allowed.why}); " +
                "capture sends ${v.width}×${v.height}@${v.fps} (${context.settings.quality}, " +
                if (context.settings.quality == Quality.Max) "the most the phone and the receiver allow)" else "max ${context.settings.maxResolution.lines} lines)",
        )
        // Audio is sent only as offered: AAC-LC at the offered rate and channels.
        val aac = format.audio?.takeIf {
            audioOffer != null && MirrorSession.audioUsable(it.codec, it.config) &&
                it.sampleRate == audioOffer.timebase && it.channels == audioOffer.channels
        }?.let { Aac.parseConfig(it.config!!) }

        val session = try {
            withContext(Dispatchers.IO) {
                val socket = MirrorSession.openSocket(
                    context.localAddress, host, answer.udpPort, context.network, MirrorSession.sendBufferFor(maxBitrate),
                )
                // Sent once the session's lock is let go: a send that waits (a key frame bigger than the room left in
                // the socket's buffer) does not hold up the receiver's acknowledgements and retransmissions.
                val out = HeldSends.wrap(MirrorSession.udpSender(socket))
                val ntp = NtpClock()
                val video = StreamSender(
                    ssrc = videoOffer.ssrc, receiverSsrc = videoReceiverSsrc, payloadType = videoOffer.payloadType,
                    crypto = FrameCrypto(videoOffer.aesKey, videoOffer.aesIvMask), timebase = videoOffer.timebase,
                    targetDelayMs = videoOffer.targetDelayMs, ntp = ntp, sendPacket = out,
                )
                val audio = if (aac != null && audioOffer != null) StreamSender(
                    ssrc = audioOffer.ssrc, receiverSsrc = answer.selected.getValue(audioOffer.index),
                    payloadType = audioOffer.payloadType, crypto = FrameCrypto(audioOffer.aesKey, audioOffer.aesIvMask),
                    timebase = audioOffer.timebase, targetDelayMs = audioOffer.targetDelayMs, ntp = ntp, sendPacket = out,
                ) else null
                // A share of what the capture's quality sends, not a figure: the first loss report lowers what is really
                // sent, a calm link brings it back to the quality's own and no further, and a quality or heat change
                // mid-session keeps the share (ScreenCapture.setBitrateShare).
                val rate = RateControl(source::setBitrateShare)
                videoDelayMs = SoundSync.videoDelayMs(syncOffsetMs)
                val sync = SoundSync.plan(syncOffsetMs, videoDelayMs)
                MirrorSession(
                    bus = source.bus, socket = socket, video = video, audio = audio, aacConfig = aac,
                    requestKeyFrame = source::requestKeyFrame,
                    onLost = { reason -> if (!closing.get()) lose(CastError.LinkLost(reason)) },
                    rtcpTimeoutUs = timing.rtcpTimeoutMs * 1000,
                    onBitrateHint = rate::onLoss,
                    videoDelayUs = sync.videoDelayMs * 1000L,
                ).also {
                    it.setAudioDelayUs(sync.audioDelayMs * 1000L)
                    it.start()
                }
            }
        } catch (e: Exception) {
            return CastResult.Err(CastError.Unreachable("UDP: ${e.message}"))
        }
        mirror = session
        if (syncOffsetMs != 0) {
            context.journal(
                CastJournal.Step.StartMirroring, CastJournal.Outcome.Started,
                "sound sync ${SoundSync.label(syncOffsetMs)}: picture stamped ${videoDelayMs} ms later, sound ${SoundSync.plan(syncOffsetMs, videoDelayMs).audioDelayMs} ms later",
            )
        }
        val notes = LatencyNotes(videoOffer.targetDelayMs)
        val statsFromMs = System.nanoTime() / 1_000_000
        mirrorStatsJob = context.scope.launch(Dispatchers.Default) {
            session.stats.collect { s ->
                _mirrorStats.value = MirrorLinkStats(latencyMs = s.playoutDelayMs)
                for (l in notes.next(s, System.nanoTime() / 1_000_000 - statsFromMs)) {
                    context.journal(CastJournal.Step.Status, if (l.ok) CastJournal.Outcome.Ok else CastJournal.Outcome.Failed, l.text)
                }
            }
        }
        val sent = withContext(Dispatchers.IO) { session.awaitFirstFrame(timing.firstFrameTimeoutMs) }
        if (!sent || mirror !== session) {
            stopMirroring()
            return if (_link.value is LinkState.Lost) CastResult.Err((_link.value as LinkState.Lost).error)
            else CastResult.Err(CastError.CaptureFailed("no picture from the capture"))
        }
        return CastResult.Done
    }

    override suspend fun setMirrorPaused(paused: Boolean, card: PauseCard?): CastResult<Unit> {
        val m = mirror ?: return CastResult.Done
        if (!paused || card == null) {
            m.setPaused(paused)
            return CastResult.Done
        }
        // The TV card: its pictures and the silence keep going; this waits only to tell the journal whether the
        // receiver has its key frame (received, which is not yet shown: the frames after it bring it on screen).
        val received = m.showCard(card.keyFrameUs).await()
        // The card gone meanwhile (a resume): nothing to say.
        if (m.cardShowing) {
            context.journal(
                CastJournal.Step.Status,
                if (received) CastJournal.Outcome.Ok else CastJournal.Outcome.Failed,
                when {
                    received -> "the receiver received the « Paused » card's key frame: its pictures and silence go on for a few seconds, then the TV keeps it"
                    card.keyFrameUs == null -> "the « Paused » card's key frame was not seen in time: its pictures go on for a few seconds all the same"
                    else -> "the receiver did not acknowledge the « Paused » card's key frame within ${MirrorSession.PAUSE_DEADLINE_US / 1000} ms: its pictures go on for a few seconds all the same"
                },
            )
        }
        return CastResult.Done
    }

    override suspend fun stopMirroring() {
        mirrorStatsJob?.cancel()
        mirrorStatsJob = null
        mirror?.let { m -> withContext(Dispatchers.IO) { m.close() } }
        mirror = null
    }

    override suspend fun close() {
        if (!closing.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            stopMirroring()
            if (channel.state.value == CastChannel.State.Open) {
                // The receiver's mirroring screen goes away.
                withTimeoutOrNull(2_000) {
                    channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "STOP", "sessionId" to sessionId), 2_000)
                }
                channel.send(transportId, Ns.CONNECTION, mapOf("type" to "CLOSE"))
                channel.send(CastChannel.RECEIVER_0, Ns.CONNECTION, mapOf("type" to "CLOSE"))
            }
            withContext(Dispatchers.IO) { channel.close() }
            if (_link.value == LinkState.Connected) _link.value = LinkState.Closed
        }
    }

    /**
     * Simple loss-driven rate control on the receiver reports (once a second), as a share of the running quality's own
     * bitrate: over ~10 % loss, 20 % less (down to [MIN_SHARE]; the capture never goes below 1 Mbit/s); under ~2 % for 5
     * reports in a row, 10 % more, up to all of it.
     */
    internal class RateControl(private val set: (Double) -> Unit) {
        var share = 1.0
            private set
        private var calm = 0

        fun onLoss(fraction: Int) {
            when {
                fraction > 26 -> {
                    calm = 0
                    val next = maxOf(MIN_SHARE, share * 0.8)
                    if (next != share) { share = next; set(next) }
                }
                fraction < 5 -> if (++calm >= 5 && share < 1.0) {
                    calm = 0
                    share = minOf(1.0, share * 1.1)
                    set(share)
                }
                else -> calm = 0
            }
        }

        companion object {
            const val MIN_SHARE = 0.1
        }
    }

    internal companion object {
        /**
         * An error ANSWER (Open Screen ReceiverSession: the OFFER did not parse, no stream could be selected,
         * remoting is off, the UDP socket failed, or a newer OFFER interrupted this one), with its code and
         * description in the detail. A receiver that cannot take the offer is NotSupported; an interrupted
         * negotiation is Failed.
         */
        fun answerError(a: CastStreaming.AnswerResult.Error, withAudio: Boolean): CastError {
            val detail = "ANSWER error ${a.code ?: "?"}: ${a.description.orEmpty()} (${if (withAudio) "audio and video" else "video only"} OFFER)"
            val d = a.description.orEmpty().lowercase()
            return if ("interrupt" in d || "new offer" in d) CastError.Failed(detail) else CastError.NotSupported(detail)
        }

        /** Open Screen `kDefaultVideoMaxBitRate`. */
        const val MAX_VIDEO_BITRATE = 10_000_000
        /** Above 1080 lines: twice the bits (Open Screen scales its maximum with the size, `effective_bit_rate`). */
        const val MAX_VIDEO_BITRATE_UHD = 20_000_000

        /**
         * What is offered when the capture does not say what it can make: the settings alone, at most 1080p (« Max »:
         * 1080p60, whatever « Résolution maximale » says).
         */
        internal fun fallbackCeiling(settings: AppSettings): VideoMode {
            val max = settings.quality == Quality.Max
            val (w, h) = if (max || settings.maxResolution.lines >= 1080) 1920 to 1080 else 1280 to 720
            return VideoMode(w, h, if (max || settings.quality == Quality.Smooth) 60 else 30)
        }
        const val MIN_VIDEO_BITRATE = 1_000_000
        /**
         * A key frame every this many seconds, as a safety net: a key frame is a burst several times a frame's size that
         * comes late at the receiver, and receivers built on Open Screen ask for one when they need it (PLI), as a new
         * subscriber, a resume or a refused frame do; older receivers recover by NACK only and may never ask, so a lost
         * frame there freezes the picture until the next one. 2 s: half the old bursts (1 s), a freeze of 2 s at most.
         */
        const val KEY_FRAME_INTERVAL_S = 2
        const val VOLUME_TIMEOUT_MS = 3_000L
    }
}
