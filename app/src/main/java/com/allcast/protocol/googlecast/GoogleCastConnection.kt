package com.allcast.protocol.googlecast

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
import com.allcast.cast.StreamRequest
import com.allcast.cast.CastJournal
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
) : CastConnection {
    private val transportId = app.transportId!!
    private val sessionId = app.sessionId!!

    override val protocol: Protocol = Protocol.GoogleCast

    override val capabilities: ConnectionCapabilities = ConnectionCapabilities(delayedMirror = false)

    private val _link = MutableStateFlow<LinkState>(LinkState.Connected)
    override val link: StateFlow<LinkState> = _link.asStateFlow()

    private val _mirrorStats = MutableStateFlow(MirrorLinkStats())
    override val mirrorStats: StateFlow<MirrorLinkStats> = _mirrorStats.asStateFlow()

    private val closing = AtomicBoolean(false)
    @Volatile private var mirror: MirrorSession? = null
    private var mirrorStatsJob: Job? = null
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
            Ns.RECEIVER -> ReceiverStatus.of(m)?.let { st -> if (st.session(sessionId) == null) endedByReceiver() }
            Ns.CONNECTION -> if (m.type == "CLOSE" && m.source == transportId) endedByReceiver()
        }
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
        val v = format.video
        context.journal(
            CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok,
            "video: offered H.264 up to $offered; receiver allows ${allowed.mode} (${allowed.why}); " +
                "capture sends ${v.width}×${v.height}@${v.fps} (${context.settings.quality}, max ${context.settings.maxResolution.lines} lines)",
        )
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
        /** Above 1080 lines: twice the bits (Open Screen scales its maximum with the size, `effective_bit_rate`). */
        const val MAX_VIDEO_BITRATE_UHD = 20_000_000

        /** What is offered when the capture does not say what it can make: the settings alone, at most 1080p. */
        internal fun fallbackCeiling(settings: AppSettings): VideoMode {
            val (w, h) = if (settings.maxResolution.lines >= 1080) 1920 to 1080 else 1280 to 720
            return VideoMode(w, h, if (settings.quality == Quality.Smooth) 60 else 30)
        }
        const val MIN_VIDEO_BITRATE = 1_000_000
    }
}
