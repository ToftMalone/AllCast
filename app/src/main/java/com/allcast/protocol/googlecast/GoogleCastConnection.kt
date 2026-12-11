package com.allcast.protocol.googlecast

import com.allcast.capture.AudioCodec
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastResult
import com.allcast.cast.Canvas
import com.allcast.cast.ConnectionCapabilities
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorLinkStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.RemoteStatus
import com.allcast.cast.StreamRequest
import com.allcast.data.Quality
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.Aac
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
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

/**
 * A connection to one Cast receiver with one receiver app running: the Default Media Receiver ([CastJob.Media]) or
 * the mirroring receiver ([CastJob.Mirror]).
 *
 * Link: Lost when the TLS channel drops or the heartbeat stops (or, while mirroring, the receiver's RTCP stops);
 * Closed when the receiver ends the app (its own remote, another sender's app) or closes our virtual connection.
 */
class GoogleCastConnection internal constructor(
    private val channel: CastChannel,
    private val job: CastJob,
    private val app: ReceiverApp,
    initial: ReceiverStatus,
    private val context: CastContext,
    private val host: String,
    private val clock: () -> Long,
    private val timing: GoogleCastProtocol.Timing,
) : CastConnection {
    private val transportId = app.transportId!!
    private val sessionId = app.sessionId!!

    override val protocol: Protocol = Protocol.GoogleCast

    override val capabilities: ConnectionCapabilities = ConnectionCapabilities(
        media = if (job == CastJob.Media) setOf(MediaType.Photo, MediaType.Video, MediaType.Audio) else emptySet(),
        mirror = job == CastJob.Mirror,
        pause = true,
        seek = job == CastJob.Media,
        volume = initial.volumeControl != "fixed" && initial.volumeLevel != null,
        delayedMirror = false,
    )

    private val _link = MutableStateFlow<LinkState>(LinkState.Connected)
    override val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _status = MutableStateFlow(RemoteStatus(volume = initial.volumeLevel?.toFloat(), muted = initial.muted))
    override val status: StateFlow<RemoteStatus> = _status.asStateFlow()

    private val _mirrorStats = MutableStateFlow(MirrorLinkStats())
    override val mirrorStats: StateFlow<MirrorLinkStats> = _mirrorStats.asStateFlow()

    private val closing = AtomicBoolean(false)
    @Volatile private var mediaSessionId: Long? = null
    @Volatile private var loading = false
    @Volatile private var stoppedByUser = false
    @Volatile private var mirror: MirrorSession? = null
    private var mirrorStatsJob: Job? = null
    private var pollJob: Job? = null
    private val offerSeq = AtomicInteger(1)

    internal fun start() {
        channel.addListener(::onInbound)
        context.scope.launch(Dispatchers.Default) {
            channel.state.collect { s ->
                when (s) {
                    is CastChannel.State.Lost -> if (!closing.get()) lose(CastError.LinkLost(s.reason))
                    CastChannel.State.Closed, CastChannel.State.Open -> Unit
                }
            }
        }
        if (job == CastJob.Media) pollJob = context.scope.launch(Dispatchers.IO) { pollMedia() }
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
                _status.update { it.copy(volume = st.volumeLevel?.toFloat() ?: it.volume, muted = st.muted ?: it.muted) }
                if (st.session(sessionId) == null) endedByReceiver()
            }
            Ns.CONNECTION -> if (m.type == "CLOSE" && m.source == transportId) endedByReceiver()
            Ns.MEDIA -> if (m.source == transportId) MediaStatus.of(m)?.let(::onMediaStatus)
        }
    }

    private fun onMediaStatus(list: List<MediaStatus>) {
        val current = mediaSessionId
        if (current == null || loading) return
        if (list.isEmpty()) {
            // Nothing loaded any more (the receiver unloaded it): idle, unless it ended normally.
            _status.update { if (it.state == PlaybackState.Ended) it else it.copy(state = PlaybackState.Idle, at = clock()) }
            return
        }
        list.firstOrNull { it.mediaSessionId == current }?.let(::apply)
    }

    private fun apply(s: MediaStatus) {
        val error = if (s.playerState == "IDLE" && s.idleReason == "ERROR") {
            CastError.MediaNotSupported("the receiver stopped with an error while playing")
        } else null
        val state = when (s.playerState) {
            "PLAYING" -> PlaybackState.Playing
            "PAUSED" -> PlaybackState.Paused
            "BUFFERING", "LOADING" -> PlaybackState.Buffering
            else -> if (s.idleReason == "FINISHED") PlaybackState.Ended else PlaybackState.Idle
        }
        _status.update {
            it.copy(
                state = state,
                positionMs = s.currentTime?.let { t -> (t * 1000).toLong() } ?: it.positionMs,
                durationMs = s.duration?.let { d -> (d * 1000).toLong() } ?: it.durationMs,
                at = clock(),
                url = s.contentId ?: it.url,
                error = error,
            )
        }
    }

    private suspend fun pollMedia() {
        while (context.scope.isActive && !closing.get()) {
            delay(timing.mediaPollMs)
            val id = mediaSessionId ?: continue
            val st = _status.value.state
            if (st == PlaybackState.Playing || st == PlaybackState.Buffering) {
                channel.send(transportId, Ns.MEDIA, mapOf("type" to "GET_STATUS", "mediaSessionId" to id, "requestId" to channel.nextRequestId()))
            }
        }
    }

    // Media.

    override suspend fun load(media: RemoteMedia): CastResult<Unit> {
        if (job != CastJob.Media) return CastResult.Err(CastError.NotSupported("connection opened for mirroring"))
        MediaMessages.unsupportedReason(media.mimeType)?.let { return CastResult.Err(CastError.MediaNotSupported(it)) }
        loading = true
        mediaSessionId = null
        stoppedByUser = false
        _status.update { it.copy(state = PlaybackState.Buffering, positionMs = media.startMs, durationMs = media.durationMs, at = clock(), url = media.url, error = null) }
        try {
            val reply = channel.request(transportId, Ns.MEDIA, MediaMessages.load(media), timing.loadTimeoutMs)
            return when (reply) {
                is CastChannel.Reply.Got -> {
                    val m = reply.inbound
                    val statuses = MediaStatus.of(m)
                    if (statuses != null) {
                        val s = statuses.firstOrNull { it.contentId == media.url } ?: statuses.firstOrNull()
                            ?: return CastResult.Err(CastError.MediaNotSupported("LOAD answered with no media"))
                        mediaSessionId = s.mediaSessionId
                        loading = false
                        apply(s)
                        CastResult.Done
                    } else {
                        CastResult.Err(loadError(m))
                    }
                }
                CastChannel.Reply.TimedOut -> CastResult.Err(CastError.Timeout("LOAD"))
                CastChannel.Reply.Down -> CastResult.Err(CastError.LinkLost("LOAD"))
            }
        } finally {
            loading = false
        }
    }

    private suspend fun mediaCommand(type: String, extra: Map<String, Any?> = emptyMap()): CastResult<Unit> {
        val id = mediaSessionId ?: return CastResult.Err(CastError.Failed("$type: nothing loaded"))
        val reply = channel.request(transportId, Ns.MEDIA, linkedMapOf<String, Any?>("type" to type, "mediaSessionId" to id) + extra)
        return when (reply) {
            is CastChannel.Reply.Got -> if (MediaStatus.of(reply.inbound) != null) CastResult.Done
            else CastResult.Err(CastError.Failed("$type: ${reply.inbound.type} ${reply.inbound.json?.str("reason").orEmpty()}"))
            CastChannel.Reply.TimedOut -> CastResult.Err(CastError.Timeout(type))
            CastChannel.Reply.Down -> CastResult.Err(CastError.LinkLost(type))
        }
    }

    override suspend fun play(): CastResult<Unit> = mediaCommand("PLAY")
    override suspend fun pause(): CastResult<Unit> = mediaCommand("PAUSE")
    override suspend fun seek(positionMs: Long): CastResult<Unit> =
        mediaCommand("SEEK", mapOf("currentTime" to positionMs.coerceAtLeast(0) / 1000.0))

    override suspend fun stop(): CastResult<Unit> {
        if (job != CastJob.Media) return CastResult.Done
        stoppedByUser = true
        val r = if (mediaSessionId != null) mediaCommand("STOP") else CastResult.Done
        _status.update { it.copy(state = PlaybackState.Idle, at = clock()) }
        return r
    }

    override suspend fun setVolume(level: Float): CastResult<Unit> {
        val l = level.coerceIn(0f, 1f).toDouble()
        val volume = linkedMapOf<String, Any?>("level" to l)
        val reply = channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "SET_VOLUME", "volume" to volume))
        if (reply is CastChannel.Reply.Got && _status.value.muted == true && l > 0) {
            channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "SET_VOLUME", "volume" to mapOf("muted" to false)))
        }
        return when (reply) {
            is CastChannel.Reply.Got -> if (ReceiverStatus.of(reply.inbound) != null) CastResult.Done
            else CastResult.Err(CastError.Failed("SET_VOLUME: ${reply.inbound.type}"))
            CastChannel.Reply.TimedOut -> CastResult.Err(CastError.Timeout("SET_VOLUME"))
            CastChannel.Reply.Down -> CastResult.Err(CastError.LinkLost("SET_VOLUME"))
        }
    }

    // Mirroring (Cast Streaming).

    override suspend fun startMirroring(source: MirrorSource): CastResult<Unit> {
        if (job != CastJob.Mirror) return CastResult.Err(CastError.NotSupported("connection opened for media"))
        stopMirroring()
        val settings = context.settings
        val (width, height) = if (settings.maxResolution.lines >= 1080) 1920 to 1080 else 1280 to 720
        val fps = if (settings.quality == Quality.Smooth) 60 else 30
        // An error ANSWER to the audio and video OFFER: once more with video only (a receiver that takes no AAC).
        var withAudio = true
        var offer: CastStreaming.Offer
        var answer: CastStreaming.Answer
        while (true) {
            val seq = offerSeq.getAndIncrement()
            offer = CastStreaming.offer(seq, width, height, fps, MAX_VIDEO_BITRATE, audio = withAudio)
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
        val maxBitrate = minOf(MAX_VIDEO_BITRATE, c?.videoMaxBitRate?.takeIf { it > 0 } ?: MAX_VIDEO_BITRATE)
        val request = StreamRequest(
            maxWidth = minOf(width, c?.maxWidth?.takeIf { it > 0 } ?: width),
            maxHeight = minOf(height, c?.maxHeight?.takeIf { it > 0 } ?: height),
            maxFps = minOf(fps, c?.maxFps?.toInt()?.takeIf { it > 0 } ?: fps),
            maxBitrate = maxBitrate,
            keyFrameIntervalS = 1,
            canvas = Canvas.Landscape,
            audio = if (audioOffer != null) AudioCodec.Aac else null,
            audioSampleRate = audioOffer?.timebase ?: 48_000,
            audioChannels = audioOffer?.channels ?: 2,
        )
        val format = when (val r = source.open(request)) {
            is CastResult.Ok -> r.value
            is CastResult.Err -> return r
        }
        // Audio is sent only as offered: AAC-LC at the offered rate and channels.
        val aac = format.audio?.takeIf {
            audioOffer != null && MirrorSession.audioUsable(it.codec, it.config) &&
                it.sampleRate == audioOffer.timebase && it.channels == audioOffer.channels
        }?.let { Aac.parseConfig(it.config!!) }

        val session = try {
            withContext(Dispatchers.IO) {
                val socket = MirrorSession.openSocket(context.localAddress, host, answer.udpPort)
                val out = MirrorSession.udpSender(socket)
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
                val rate = RateControl(maxBitrate, source::setBitrate)
                MirrorSession(
                    bus = source.bus, socket = socket, video = video, audio = audio, aacConfig = aac,
                    requestKeyFrame = source::requestKeyFrame,
                    onLost = { reason -> if (!closing.get()) lose(CastError.LinkLost(reason)) },
                    rtcpTimeoutUs = timing.rtcpTimeoutMs * 1000,
                    onBitrateHint = rate::onLoss,
                ).also { it.start() }
            }
        } catch (e: Exception) {
            return CastResult.Err(CastError.Unreachable("UDP: ${e.message}"))
        }
        mirror = session
        mirrorStatsJob = context.scope.launch(Dispatchers.Default) {
            session.stats.collect { s -> _mirrorStats.value = MirrorLinkStats(latencyMs = s.playoutDelayMs) }
        }
        val sent = withContext(Dispatchers.IO) { session.awaitFirstFrame(timing.firstFrameTimeoutMs) }
        if (!sent || mirror !== session) {
            stopMirroring()
            return if (_link.value is LinkState.Lost) CastResult.Err((_link.value as LinkState.Lost).error)
            else CastResult.Err(CastError.CaptureFailed("no picture from the capture"))
        }
        return CastResult.Done
    }

    override suspend fun setMirrorPaused(paused: Boolean): CastResult<Unit> {
        mirror?.setPaused(paused)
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
            pollJob?.cancel()
            if (channel.state.value == CastChannel.State.Open) {
                // Mirroring: the receiver's mirroring screen goes away. Media: only when the user stopped it.
                if (job == CastJob.Mirror || stoppedByUser) {
                    withTimeoutOrNull(2_000) {
                        channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "STOP", "sessionId" to sessionId), 2_000)
                    }
                }
                channel.send(transportId, Ns.CONNECTION, mapOf("type" to "CLOSE"))
                channel.send(CastChannel.RECEIVER_0, Ns.CONNECTION, mapOf("type" to "CLOSE"))
            }
            withContext(Dispatchers.IO) { channel.close() }
            if (_link.value == LinkState.Connected) _link.value = LinkState.Closed
        }
    }

    /**
     * Simple loss-driven rate control on the receiver reports (once a second): over ~10 % loss, 20 % less; under
     * ~2 % for 5 reports in a row, 10 % more, up to the maximum.
     */
    private class RateControl(private val max: Int, private val set: (Int) -> Unit) {
        private var current = max
        private var calm = 0

        fun onLoss(fraction: Int) {
            when {
                fraction > 26 -> {
                    calm = 0
                    val next = maxOf(MIN_VIDEO_BITRATE, current * 4 / 5)
                    if (next != current) { current = next; set(next) }
                }
                fraction < 5 -> if (++calm >= 5 && current < max) {
                    calm = 0
                    current = minOf(max, current * 11 / 10)
                    set(current)
                }
                else -> calm = 0
            }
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
        const val MIN_VIDEO_BITRATE = 1_000_000

        /** A LOAD the receiver refused, as an error (CAF `detailedErrorCode` 100-199: media errors). */
        fun loadError(m: Inbound): CastError {
            val reason = m.json?.str("reason")
            val code = m.json?.int("detailedErrorCode")
            val detail = "${m.type} ${reason.orEmpty()} ${code ?: ""}".trim()
            return when (m.type) {
                "LOAD_FAILED" -> if (code == 103) CastError.Failed(detail) else CastError.MediaNotSupported(detail)
                "LOAD_CANCELLED" -> CastError.Failed(detail)
                "ERROR", "INVALID_REQUEST", "INVALID_PLAYER_STATE" ->
                    if (code != null && code in 100..199 && code != 103) CastError.MediaNotSupported(detail) else CastError.Failed(detail)
                else -> CastError.Failed(detail)
            }
        }
    }
}
