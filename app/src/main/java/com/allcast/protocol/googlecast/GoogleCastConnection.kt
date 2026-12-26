package com.allcast.protocol.googlecast

import com.allcast.model.SyncApply
import com.allcast.capture.AudioCodec
import com.allcast.capture.VideoFormat
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.Canvas
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkHealth
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorLinkStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.PauseCard
import com.allcast.cast.PhotoLimits
import com.allcast.cast.SoundSync
import com.allcast.cast.StreamRequest
import com.allcast.cast.CastJournal
import com.allcast.cast.HevcMemory
import com.allcast.cast.TvVolume
import com.allcast.cast.VideoMode
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.Protocol
import com.allcast.model.VideoCodec
import com.allcast.stream.Aac
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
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
 * Link: Lost when the TLS channel drops or the heartbeat stops (or, while mirroring, the receiver's RTCP stops or its
 * UDP port stays closed); Closed when the receiver ends the app (its own remote, another sender's app) or closes our
 * virtual connection.
 */
class GoogleCastConnection internal constructor(
    private val channel: CastChannel,
    private val app: ReceiverApp,
    private val context: CastContext,
    private val host: String,
    private val timing: GoogleCastProtocol.Timing,
    /** The SHA-256 of the receiver's TLS certificate ([CastStreams.peerCertificate]). */
    override val peerIdentity: String? = null,
    /** The device key the receiver proved by deviceauth ([DeviceAuth.Verdict.Ok.deviceKey]), null when it proved none. */
    override val deviceIdentity: String? = null,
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
        noteHevcDrop(e)
        if (_link.value == LinkState.Connected) _link.value = LinkState.Lost(e)
        mirror?.close()
    }

    /**
     * This receiver in [HevcMemory] (its key: [receiverKey]), the device key it proved first, else its TLS
     * certificate, else its address; the device key stays the same when it restarts with a new certificate.
     */
    private val receiverKey: String get() = deviceIdentity ?: peerIdentity ?: host

    /**
     * The running stream when it is HEVC, and when it or its latest encoder started ([System.nanoTime]): [noteHevcDrop].
     * [hevcAckedFrom]: the receiver's checkpoint then, a frame acknowledged past it is one of that encoder's.
     */
    @Volatile private var hevcStream: MirrorSession? = null
    @Volatile private var hevcSinceNs = 0L
    @Volatile private var hevcAckedFrom = -1L
    private var hevcFormatJob: Job? = null

    /**
     * The link lost ([e]: no RTCP from the receiver, the channel down) while an HEVC stream runs, within
     * [HEVC_DROP_WINDOW_MS] of its start or of a new encoder's (« Auto » climbing to a new size and level, a rotation,
     * the heat), or before the receiver acknowledged any of that encoder's frames: maybe the receiver's
     * HEVC decoder stalled or crashed. The reconnection then offers H.264 only, for the rest of this run ([HevcMemory]),
     * rather than HEVC again on every reconnection. A Wi-Fi drop looks the same from here: it costs only HEVC.
     */
    private fun noteHevcDrop(e: CastError) {
        val m = hevcStream ?: return
        hevcStream = null
        if (m !== mirror || closing.get()) return
        val ranMs = (System.nanoTime() - hevcSinceNs) / 1_000_000
        val acked = m.videoCheckpoint() > hevcAckedFrom
        if (ranMs >= HEVC_DROP_WINDOW_MS && acked) return
        val why = "receiver dropped the stream after ${ranMs / 1000} s (${e.detail ?: e})" + if (acked) "" else ", no frame acknowledged"
        HevcMemory.receiverFailed(receiverKey, why)
        CastLog.w("mirroring: HEVC $why")
        context.journal(CastJournal.Step.Link, CastJournal.Outcome.Failed, "HEVC: $why: H.264 only with this receiver in this run")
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
        // HEVC next to H.264 in every quality, with the phone's hardware HEVC encoder, unless it failed with this receiver
        // (or on this phone) earlier in this run.
        val receiverKey = receiverKey
        val (hevc, why) = hevcOffer(offered, source.hevcCeiling, source.hevcNote, HevcMemory.receiverFailure(receiverKey))
        context.journal(CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok, why)
        // More lines for the photos alone, in the first OFFER only: a receiver that refuses it gets the one without them
        // before anything is held against its HEVC. (One that never answers an OFFER with HEVC gets H.264 at once.)
        var photos = CastStreaming.PhotoModes(
            source.photoCeiling(VideoCodec.H264), if (hevc != null) source.photoCeiling(VideoCodec.Hevc) else null,
        ).takeIf { it.h264 != null || it.hevc != null }
        suspend fun negotiate(hevc: VideoMode?): Attempt {
            val asked = photos ?: return negotiate(source, offered, hevc, null)
            val r = negotiate(source, offered, hevc, asked)
            val refused = when (r) {
                Attempt.Done -> null
                is Attempt.Failed -> r.refused
                is Attempt.HevcFailed -> r.refused
            } ?: return r
            photos = null
            context.journal(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "photos: the OFFER with their larger sizes was refused ($refused): offered again without them")
            return negotiate(source, offered, hevc, null)
        }
        if (hevc != null) {
            when (val r = negotiate(hevc)) {
                Attempt.Done -> return CastResult.Done
                is Attempt.Failed -> return CastResult.Err(r.error)
                is Attempt.HevcFailed -> {
                    // H.264 once more in this same attempt: the OFFER exactly as without HEVC. A receiver that cannot take
                    // HEVC gets H.264 only for the rest of this run; a phone whose encoder failed, too.
                    if (r.receiver) HevcMemory.receiverFailed(receiverKey, r.why) else HevcMemory.encoderFailed(r.why)
                    photos = null
                    CastLog.w("mirroring: HEVC ${r.why}")
                    context.journal(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "HEVC: ${r.why}: re-offered H.264 only (H.264 only with this ${if (r.receiver) "receiver" else "phone"} in this run)")
                    stopMirroring()
                }
            }
        }
        return when (val r = negotiate(null)) {
            Attempt.Done -> CastResult.Done
            is Attempt.Failed -> CastResult.Err(r.error)
            is Attempt.HevcFailed -> CastResult.Err(CastError.Failed(r.why))
        }
    }

    /** How one negotiation ended: streaming, a failure to report, or a failure of HEVC itself (H.264 is offered next). */
    private sealed interface Attempt {
        data object Done : Attempt
        /** [refused]: how the receiver answered an OFFER it did not take, null for any other failure. */
        data class Failed(val error: CastError, val refused: String? = null) : Attempt
        /** [receiver]: the receiver did not take it (else the phone's encoder could not make it). [refused]: as [Failed]'s. */
        data class HevcFailed(val why: String, val receiver: Boolean, val refused: String? = null) : Attempt
    }

    /**
     * One OFFER and ANSWER, then the stream: H.264 up to [offered], and an HEVC stream up to [hevc] when not null, first
     * (the receiver picks; when it names both, HEVC). An error ANSWER to an H.264 OFFER with audio: once more with video only (a receiver that takes no
     * AAC). With HEVC, every failure before the first frame is sent is an [Attempt.HevcFailed]. [photos]: larger sizes
     * for the photos next to each stream's own; what the receiver allows of them goes to the capture apart
     * ([StreamRequest.photo]), everything else is as without them.
     */
    private suspend fun negotiate(source: MirrorSource, offered: VideoMode, hevc: VideoMode?, photos: CastStreaming.PhotoModes?): Attempt {
        val (width, height, fps) = offered
        val offerBitrate = if (offered.lines > 1080) MAX_VIDEO_BITRATE_UHD else MAX_VIDEO_BITRATE
        val hevcBitrate = if (hevc != null && hevc.lines > 1080) MAX_VIDEO_BITRATE_UHD else MAX_VIDEO_BITRATE
        var withAudio = true
        var offer: CastStreaming.Offer
        var answer: CastStreaming.Answer
        // A receiver that hangs on an OFFER it cannot read costs less time when HEVC, or the photos' sizes, are in it.
        val answerTimeoutMs = if (hevc != null || photos != null) minOf(timing.answerTimeoutMs, HEVC_ANSWER_TIMEOUT_MS) else timing.answerTimeoutMs
        while (true) {
            val seq = offerSeq.getAndIncrement()
            offer = CastStreaming.offer(seq, width, height, fps, offerBitrate, audio = withAudio, hevc = hevc, hevcBitRate = hevcBitrate, photos = photos, photoBitRate = MAX_VIDEO_BITRATE_UHD)
            val reply = channel.exchange(transportId, Ns.WEBRTC, offer.toJson(), answerTimeoutMs) { m ->
                m.namespace == Ns.WEBRTC && m.type?.uppercase() == "ANSWER" && (m.json?.int("seqNum") ?: seq) == seq
            }
            answer = when (reply) {
                is CastChannel.Reply.Got -> when (val a = CastStreaming.parseAnswer(reply.inbound.json ?: emptyMap())) {
                    is CastStreaming.AnswerResult.Accepted -> a.answer
                    is CastStreaming.AnswerResult.Error -> {
                        val error = answerError(a, withAudio)
                        if (hevc != null) return Attempt.HevcFailed("the OFFER with HEVC was answered ${error.detail}", receiver = true, refused = error.detail)
                        CastLog.w("mirroring: $error")
                        if (photos != null) return Attempt.Failed(error, refused = error.detail)
                        if (withAudio && error is CastError.NotSupported) { withAudio = false; continue }
                        return Attempt.Failed(error)
                    }
                    CastStreaming.AnswerResult.Invalid ->
                        return if (hevc != null) Attempt.HevcFailed("invalid ANSWER to the OFFER with HEVC", receiver = true, refused = "invalid ANSWER")
                        else Attempt.Failed(CastError.Failed("invalid ANSWER"), refused = "invalid ANSWER")
                }
                CastChannel.Reply.TimedOut ->
                    return if (hevc != null) Attempt.HevcFailed("no ANSWER to the OFFER with HEVC in ${answerTimeoutMs / 1000} s", receiver = true)
                    else Attempt.Failed(CastError.Timeout("ANSWER"), refused = "no ANSWER")
                CastChannel.Reply.Down -> return Attempt.Failed(CastError.LinkLost("ANSWER"))
            }
            break
        }
        val videoOffer = offer.selectedVideo(answer)
            ?: return if (hevc != null) Attempt.HevcFailed("the ANSWER to the OFFER with HEVC took no video stream", receiver = true, refused = "no video stream taken")
            else Attempt.Failed(CastError.NotSupported("the receiver took no H.264 video stream"), refused = "no video stream taken")
        val videoReceiverSsrc = answer.selected.getValue(videoOffer.index)
        val codec = videoOffer.videoCodec ?: VideoCodec.H264
        val audioOffer = offer.audio?.takeIf { answer.selected.containsKey(it.index) }
        val c = answer.constraints
        // The quality's own size and bits, whatever the photos were offered.
        val streamBitrate = if (codec == VideoCodec.Hevc) hevcBitrate else offerBitrate
        fun bounded(bitrate: Int) = minOf(bitrate, c?.videoMaxBitRate?.takeIf { it > 0 } ?: bitrate)
        val maxBitrate = bounded(streamBitrate)
        val streamMode = (if (codec == VideoCodec.Hevc) hevc else null) ?: offered
        val allowed = CastVideoLimits.of(answer, streamMode, codec)
        val photo = (if (codec == VideoCodec.Hevc) photos?.hevc else photos?.h264)?.let { CastVideoLimits.of(answer, it, codec).mode }
            ?.takeIf { it.lines > allowed.mode.lines }
            ?.let { PhotoLimits(it.width, it.height, bounded(MAX_VIDEO_BITRATE_UHD)) }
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
            videoCodec = codec,
            photo = photo,
        )
        val format = when (val r = source.open(request)) {
            is CastResult.Ok -> r.value
            is CastResult.Err ->
                return if (codec == VideoCodec.Hevc) Attempt.HevcFailed("the receiver took HEVC but the phone's encoder did not start (${r.error.detail ?: r.error})", receiver = false)
                else Attempt.Failed(r.error)
        }
        val v = format.video
        val took = if (hevc == null) "" else {
            val other = offer.streams.filter { !it.audio && it !== videoOffer && answer.selected.containsKey(it.index) }
            "HEVC up to $hevc (${offer.hevc?.codecParameter}) and H.264 up to $offered; receiver took ${codec.label} (stream ${videoOffer.index})" +
                (if (other.isNotEmpty()) ", it named ${other.joinToString { it.codecName }} too" else "") +
                (c?.videoCodecName?.let { ", its video limits for $it" } ?: "")
        }
        context.journal(
            CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok,
            "video: offered ${if (hevc != null) "" else "H.264 up to $offered"}$took; receiver allows ${allowed.mode} (${allowed.why}); " +
                (if (photo != null) "a photo may take ${photo.maxWidth}×${photo.maxHeight} at ${photo.maxBitrate / 1000} kbit/s; " else "") +
                "capture sends ${if (v.codec == VideoCodec.Hevc) "HEVC " else ""}${v.width}×${v.height}@${v.fps} (${context.settings.quality}, " +
                if (context.settings.quality == Quality.Max) "the most the phone and the receiver allow)" else "max ${context.settings.maxResolution.lines} lines)",
        )
        if (v.codec != codec) {
            // The capture would put another codec in the frames than the receiver took: never sent.
            return if (codec == VideoCodec.Hevc) Attempt.HevcFailed("the capture made ${v.codec.label}, not HEVC", receiver = false)
            else Attempt.Failed(CastError.CaptureFailed("the capture made ${v.codec.label}, not H.264"))
        }
        // Audio is sent only as offered: AAC-LC at the offered rate and channels.
        val aac = format.audio?.takeIf {
            audioOffer != null && MirrorSession.audioUsable(it.codec, it.config) &&
                it.sampleRate == audioOffer.timebase && it.channels == audioOffer.channels
        }?.let { Aac.parseConfig(it.config!!) }

        var made: MirrorSession? = null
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
                // mid-session keeps the share (ScreenCapture.setBitrateShare). The capture survives a reconnection: back
                // to all of it here, where the new stream's control starts, or the share of the lost link would stay.
                source.setBitrateShare(1.0)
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
                    made = it
                    it.setAudioDelayUs(sync.audioDelayMs * 1000L)
                    it.start()
                }
            }
        } catch (e: CancellationException) {
            // Cancelled while the session started: withContext drops it, and nobody else would close it.
            made?.close()
            throw e
        } catch (e: Exception) {
            made?.close()
            return Attempt.Failed(CastError.Unreachable("UDP: ${e.message}"))
        }
        mirror = session
        if (codec == VideoCodec.Hevc) {
            hevcSinceNs = System.nanoTime()
            hevcAckedFrom = -1L
            hevcStream = session
            // Each new encoder (another size or level, as « Auto » climbs on its own) starts the window again: a
            // receiver whose decoder cannot take the new level drops it then, maybe long after the stream started.
            hevcFormatJob?.cancel()
            hevcFormatJob = context.scope.launch(Dispatchers.Default) {
                var last: VideoFormat? = null
                source.bus.video.collect { f ->
                    if (f == null || hevcStream !== session) return@collect
                    val before = last
                    last = f
                    if (before == null || (f.generation == before.generation && f.width == before.width && f.height == before.height)) return@collect
                    hevcSinceNs = System.nanoTime()
                    hevcAckedFrom = session.videoCheckpoint()
                }
            }
        }
        if (syncOffsetMs != 0) {
            context.journal(
                CastJournal.Step.StartMirroring, CastJournal.Outcome.Started,
                "sound sync ${SoundSync.label(syncOffsetMs)}: picture stamped ${videoDelayMs} ms later, sound ${SoundSync.plan(syncOffsetMs, videoDelayMs).audioDelayMs} ms later",
            )
        }
        val notes = LatencyNotes(videoOffer.targetDelayMs, hevc = codec == VideoCodec.Hevc)
        val statsFromMs = System.nanoTime() / 1_000_000
        mirrorStatsJob = context.scope.launch(Dispatchers.Default) {
            session.stats.collect { s ->
                _mirrorStats.value = MirrorLinkStats(latencyMs = s.playoutDelayMs)
                // Adaptive « Auto » reads the link once a second (the session's figures come at that pace).
                if (s.videoFramesSent > 0) source.reportLinkHealth(linkHealth(s))
                for (l in notes.next(s, System.nanoTime() / 1_000_000 - statsFromMs)) {
                    context.journal(CastJournal.Step.Status, if (l.ok) CastJournal.Outcome.Ok else CastJournal.Outcome.Failed, l.text)
                }
            }
        }
        val sent = withContext(Dispatchers.IO) { session.awaitFirstFrame(timing.firstFrameTimeoutMs) }
        if (!sent || mirror !== session) {
            stopMirroring()
            if (_link.value is LinkState.Lost) return Attempt.Failed((_link.value as LinkState.Lost).error)
            if (codec == VideoCodec.Hevc && !closing.get()) return Attempt.HevcFailed("no HEVC picture from the capture in ${timing.firstFrameTimeoutMs / 1000} s", receiver = false)
            return Attempt.Failed(CastError.CaptureFailed("no picture from the capture"))
        }
        return Attempt.Done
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
                    received -> "the receiver received the « Paused » card's key frame: its pictures and silence go on for a while, then the TV keeps it"
                    card.keyFrameUs == null -> "the « Paused » card's key frame was not seen in time: its pictures go on for a while all the same"
                    else -> "the receiver did not acknowledge the « Paused » card's key frame within ${MirrorSession.PAUSE_DEADLINE_US / 1000} ms: its pictures go on for a while all the same"
                },
            )
        }
        return CastResult.Done
    }

    override suspend fun stopMirroring() {
        hevcStream = null
        hevcFormatJob?.cancel()
        hevcFormatJob = null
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
        /** The session's figures as adaptive « Auto » reads them ([MirrorSource.reportLinkHealth]). */
        fun linkHealth(s: MirrorSession.Stats) = LinkHealth(
            lossFraction = s.lossFraction,
            rttMs = s.roundTripMs,
            inFlightMs = s.inFlightMs,
            playoutDelayMs = s.playoutDelayMs,
            refused = s.videoRefused,
            busResets = s.busResets,
            pictureLossRequests = s.pictureLossRequests,
            retransmitted = s.videoRetransmitted,
            packetsSent = s.videoPackets,
            sendDelayAvgMs = s.sendDelayAvgMs,
            sendDelayMaxMs = s.sendDelayMaxMs,
        )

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

        /**
         * Whether to offer HEVC next to H.264 (first, so that a receiver that takes it gets it), and why, for the journal:
         * in every quality and size, when the phone's hardware HEVC encoder ([hevc], [MirrorSource.hevcCeiling]) reaches
         * at least what the H.264 stream offers ([h264]: else HEVC would send less than H.264), and the receiver did not
         * fail HEVC earlier in this run ([receiverFailure]). Everything else gets the H.264 OFFER exactly as before HEVC.
         * With HEVC turned off ([enabled], [HevcMemory.ENABLE]), nothing is offered, but the journal says what would have
         * been.
         */
        fun hevcOffer(
            h264: VideoMode, hevc: VideoMode?, hevcNote: String, receiverFailure: String?, enabled: Boolean = HevcMemory.enabled,
        ): Pair<VideoMode?, String> {
            val (mode, why) = hevcOfferIfEnabled(h264, hevc, hevcNote, receiverFailure)
            return if (mode == null || enabled) mode to why
            else null to "HEVC not offered: turned off in Allcast (HevcMemory.ENABLE; H.264 only; it would be offered up to $mode; $hevcNote)"
        }

        private fun hevcOfferIfEnabled(h264: VideoMode, hevc: VideoMode?, hevcNote: String, receiverFailure: String?): Pair<VideoMode?, String> = when {
            hevc == null -> null to "HEVC not offered: $hevcNote"
            hevc.lines < h264.lines || hevc.fps < h264.fps ->
                null to "HEVC not offered: the phone's HEVC reaches $hevc, less than H.264's $h264 (H.264 only)"
            receiverFailure != null -> null to "HEVC not offered: this receiver did not take it earlier in this run ($receiverFailure)"
            else -> hevc to "HEVC offered first, H.264 next to it: HEVC up to $hevc (${com.allcast.stream.H265.offerCodecParameter(hevc.width, hevc.height, hevc.fps)}), H.264 up to $h264; $hevcNote; the receiver picks (HEVC when it names both)"
        }

        /** An HEVC stream the link loses sooner than this after its start: the receiver gets H.264 in this run. */
        const val HEVC_DROP_WINDOW_MS = 60_000L

        /** The ANSWER wait for an OFFER with HEVC: a receiver that hangs on it costs at most this before H.264 is offered. */
        const val HEVC_ANSWER_TIMEOUT_MS = 8_000L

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
