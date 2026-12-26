package com.allcast.protocol.airplay

import com.allcast.cast.Canvas
import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
import com.allcast.cast.CastResult
import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.cast.MirrorSource
import com.allcast.cast.StreamRequest
import com.allcast.cast.HevcMemory
import com.allcast.model.VideoCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Receivers that refused the live screen in this app run, and why (memory only, like [PairingMemory]): the next
 * mirroring of the same receiver does not try it again: its HLS stream starts at once (or, without one, the cast
 * fails at once). Only explicit refusals are kept ([LiveScreen.refusal]): a Wi-Fi drop, a TV that reboots or says it
 * is busy fails that attempt only.
 */
object LiveScreenMemory {
    private val refused = ConcurrentHashMap<String, String>()

    fun refuse(key: String, why: String) { refused[key] = why }

    /** Why the receiver refused it, null when it has not. */
    fun refused(key: String): String? = refused[key]

    fun forget(key: String) { refused.remove(key) }

    /** The receivers noted now, and forgetting those noted since (« Tester ma TV »: cast/TvTest.kt). */
    internal fun keys(): Set<String> = refused.keys.toSet()
    internal fun keepOnly(keys: Set<String>) { refused.keys.retainAll(keys) }

    internal fun clear() = refused.clear()
}

/**
 * The live screen failed: [error] for the core; [refused] when the receiver explicitly refused it (remembered in
 * [LiveScreenMemory]), false for what may pass (a dropped connection, a busy receiver, our own stop).
 */
internal class LiveScreenFailure(val error: CastError, val refused: Boolean)

/**
 * The phone's screen by AirPlay's own screen mirroring (stream type 110), on a receiver that takes it without
 * FairPlay ([AirPlayTarget.liveScreen]): the pictures' times carry a [LEAD_MS] lead, so it targets about a tenth of a
 * second late instead of the HLS stream's 15 to 20 s (not measured on a TV; the journal gives the capture-to-send age).
 * Written from the protocol facts of docs/research/airplay.md §4.1; doubletake (omarroth/doubletake at 3c768321,
 * LGPL-3.0, not copied) is the sender these facts were read from, `internal/airplay/mirror.go`
 * `setupMirrorSessionAttempt` lines 670-1580.
 *
 * On the session [session] (a mirroring session: pair-verify, the HAP-encrypted control connection, the control
 * SETUP of [AirPlaySession.setUpMirror]):
 * 1. the screen audio stream (type 96, ALAC 44.1 kHz unless the receiver lists only PCM: [ScreenAudioPolicy.choose],
 *    its own random `shk`, our RTCP port), whose answer gives the receiver's audio `dataPort` and `controlPort`. A
 *    receiver that refuses its layout gets the other one once; one that refuses both gets the pictures only;
 * 2. the screen stream (type 110: `streamConnectionID`, `latencyMs`, `shk`, `shiv`, `timestampInfo`), whose answer
 *    gives the `dataPort`;
 * 3. the data connection to that port, then RECORD (unless the receiver said `skipRecord`, or it already went right
 *    after the control SETUP, as doubletake does in the control-first order: [AirPlaySession.recordOnce]), then the
 *    receiver's volume for the sound ([setVolume]);
 * 4. the pictures ([MirrorStream]), sealed with the key derived from the pair-verify secret ([MirrorFraming.key]);
 * 5. once the first picture is out, the phone's sound ([MirrorAudio]): the capture's PCM at 44.1 kHz as uncompressed
 *    ALAC frames (each sent with the two before it), sealed with the audio stream's `shk`, timed on the pictures'
 *    clock. It is silence when « Son sur la
 *    TV » is off or the sound cannot be captured, and nothing that goes wrong with it stops the pictures.
 *
 * The receiver says nothing about what it shows. What Allcast takes as sent (not as shown): the first picture written,
 * then [proofMs] with the data connection still open, `/feedback` answered 2xx, and the receiver asking our NTP clock
 * at least once (it uses our timing, so it can place the pictures' times). Only a receiver that explicitly refuses
 * it is remembered in [LiveScreenMemory]: a SETUP or RECORD answered with a refusal ([refusal]), a screen SETUP
 * without a data port, or the data connection closed cleanly by the receiver while it starts. A connection that
 * breaks (reset, timeout), a busy answer (453, 503), a session the receiver closes or a clock it never asks fail
 * this attempt only: the next cast tries the live screen again.
 */
internal class LiveScreen(
    private val session: AirPlaySession,
    private val log: AirPlayLog,
    /** « Synchro du son »: the pictures' extra lead for the whole stream (a negative sync offset, [SoundSync]). */
    private val videoDelayMs: Int = 0,
    /** The receiver's volume (dB) once the sound is sent: what was set after RECORD. */
    private val onVolume: (Double) -> Unit = {},
) {
    /** The pictures' lead: [LEAD_MS] and the sync's share. */
    private val leadMs: Long = LEAD_MS + videoDelayMs
    /** The sound's share of « Synchro du son » (ms), applied once it is sent ([setAudioDelayMs]). */
    @Volatile private var audioDelayMs = 0
    /** The volume set on the receiver after RECORD (dB), told by [onVolume] once the sound is sent. */
    @Volatile private var volumeDb: Double? = null

    /**
     * The receiver answered `GET_PARAMETER volume` with a volume after RECORD: it may be asked again during the stream
     * (one that was not asked is not: a receiver that breaks the connection on it would end the screen).
     */
    @Volatile var volumeReadable = false
        private set
    private val random = SecureRandom()
    /** The screen stream's id: a random positive 63-bit number (the key's salt, the TEARDOWN's target). */
    val streamConnectionId: Long = (random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
    private val audioConnectionId: Long = (random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
    /** The screen's sound codec ([ScreenAudioPolicy.choose]). */
    @Volatile private var codec = ScreenAudioCodec.Alac
    @Volatile private var rtcp: DatagramSocket? = null
    /** The socket the sound's packets leave from (the sync and resend ones use [rtcp], the port the SETUP names). */
    @Volatile private var audioData: DatagramSocket? = null
    @Volatile private var mirrorAudio: MirrorAudio? = null
    /** The screen audio stream's key (`shk`): the sound's packets are sealed with it. */
    private val audioKey = ByteArray(32).also { random.nextBytes(it) }
    @Volatile private var data: Socket? = null
    @Volatile private var stream: MirrorStream? = null
    /** The receiver accepted the type-110 SETUP: the stream needs its TEARDOWN, whoever stops it. */
    @Volatile private var streamSetUp = false
    private val teardownSent = AtomicBoolean(false)
    @Volatile private var stopped = false
    private var events = 0
    /** The pictures are HEVC: a failure is then HEVC's ([HevcMemory]), never remembered as a refusal of the live screen. */
    @Volatile private var hevcSent = false

    /** [start] returned Ok: a later end is the link's ([onLost]), not [start]'s failure. */
    @Volatile private var started = false

    /** [start] failed while it sent HEVC: the receiver gets H.264 from now on ([HevcMemory]). */
    @Volatile var hevcFailed = false
        private set

    /** The stream once it runs. */
    val running: MirrorStream? get() = stream

    /** The sound once it is sent. */
    val sound: MirrorAudio? get() = mirrorAudio

    /** What was sent, for the journal: the pictures, then the sound; null before the stream runs. */
    fun describe(): String? = stream?.describe()?.let { v -> mirrorAudio?.let { "$v · ${it.describe()}" } ?: v }

    /**
     * Sets the streams up and sends [source]; Ok once the receiver kept the pictures for [proofMs], else the failure
     * (whatever was set up is undone: the stream's TEARDOWN, the sockets). [onLost]: the receiver closed the data
     * connection later (null) or it failed (the error).
     */
    suspend fun start(source: MirrorSource, proofMs: Long, onLost: (IOException?) -> Unit): CastResult<Unit> {
        val t0 = System.nanoTime()
        return try {
            when (val f = run(source, proofMs, t0, onLost)) {
                null -> CastResult.Done.also { started = true }
                else -> {
                    withContext(NonCancellable) { undo() }
                    if (hevcSent && !stopped) {
                        // Maybe the receiver's HEVC, maybe not: H.264 from the next cast on, and the live screen not
                        // remembered as refused (H.264 may well go through).
                        val why = f.error.detail ?: f.error.toString()
                        HevcMemory.receiverFailed(session.target.memoryKey, why)
                        hevcFailed = true
                        log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: HEVC failed ($why): H.264 only with this receiver in this run, not remembered as a refusal")
                    } else if (f.refused) {
                        LiveScreenMemory.refuse(session.target.memoryKey, f.error.detail ?: f.error.toString())
                    }
                    CastResult.Err(f.error)
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { undo() }
            throw e
        } catch (e: IOException) {
            withContext(NonCancellable) { undo() }
            val error = AirPlayErrors.forIo(e, "live screen")
            // The control connection broke (a Wi-Fi drop, the TV restarting): this attempt only, nothing remembered.
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: ${e.javaClass.simpleName} ${e.message ?: ""} (not remembered)")
            // Not a protocol the core retries as such.
            CastResult.Err(CastError.NotSupported("AirPlay live screen: ${error.detail ?: error}"))
        }
    }

    private suspend fun run(source: MirrorSource, proofMs: Long, t0: Long, onLost: (IOException?) -> Unit): LiveScreenFailure? {
        val shared = session.shared ?: return LiveScreenFailure(CastError.NotSupported("live screen: no pair-verify secret"), false)
        // The receiver's display, from the control SETUP's info (none yet in the media-first order: 1080p30). HEVC for a
        // receiver that advertises it (bit 42), in every quality; nothing else changes (the pairing, the SETUPs, the
        // key): the codec packet and the pictures' units only.
        val features = session.target.features
        val (wantHevc, codecWhy) = AirPlayVideoLimits.hevc(
            session.display, features, source.hevcCeiling, source.hevcNote, HevcMemory.receiverFailure(session.target.memoryKey),
            h264Ceiling = source.ceiling,
        )
        fun request(a: AirPlayVideoLimits.Result, codec: VideoCodec) = StreamRequest(
            maxWidth = a.mode.width, maxHeight = a.mode.height, maxFps = a.mode.fps,
            maxBitrate = if (codec == VideoCodec.Hevc && a.mode.lines > AirPlayVideoLimits.H264_MAX_LINES) HEVC_MAX_BITRATE else 10_000_000,
            keyFrameIntervalS = 2, canvas = Canvas.Landscape,
            audio = AudioCodec.Pcm16, audioSampleRate = AudioFraming.RATE, audioChannels = AudioFraming.CHANNELS,
            videoCodec = codec,
        )
        var allowed = AirPlayVideoLimits.of(session.display, features, hevc = wantHevc)
        var opened = source.open(request(allowed, if (wantHevc) VideoCodec.Hevc else VideoCodec.H264))
        var fellBack = ""
        if (wantHevc && (opened !is CastResult.Ok || opened.value.video.codec != VideoCodec.Hevc)) {
            // The phone's HEVC encoder did not start: H.264 at 1080 lines, in this same attempt.
            val why = (opened as? CastResult.Err)?.error?.let { it.detail ?: it.toString() } ?: "the capture made H.264"
            HevcMemory.encoderFailed("the HEVC encoder did not start ($why)")
            fellBack = "; HEVC did not start ($why): H.264 instead"
            allowed = AirPlayVideoLimits.of(session.display, features, hevc = false)
            opened = source.open(request(allowed, VideoCodec.H264))
        }
        val format = when (opened) {
            is CastResult.Err -> return LiveScreenFailure(opened.error, false)
            is CastResult.Ok -> opened.value
        }
        val v = format.video
        hevcSent = v.codec == VideoCodec.Hevc
        log.line(
            CastJournal.Step.StartMirroring, CastJournal.Outcome.Ok,
            "live screen video: receiver allows ${allowed.mode} (${allowed.why}); capture sends ${v.codec.label} ${v.width}×${v.height}@${v.fps}; $codecWhy$fellBack",
        )
        val pcm = format.audio
        if (stopped) return STOPPED

        // 1. Screen audio.
        // Held as soon as made, so that any way out (stop, failure, cancellation) closes them.
        val control = withContext(Dispatchers.IO) { session.datagram().also { rtcp = it } }
        withContext(Dispatchers.IO) { audioData = session.datagram() }
        if (stopped) return STOPPED
        var sessionKeys: Map<String, Any?>? = if (session.mediaFirst) session.mirrorKeys(session.timingResponder?.port ?: 0) else null
        val choice = ScreenAudioPolicy.choose(session.screenAudioFormats, session.target.features)
        codec = choice.codec
        // The layout the receiver's features call for; a receiver that refuses it gets the other one once (doubletake
        // `mirror.go` lines 1238-1255).
        var connections = session.target.feature(59)
        var audio = session.control.plist("SETUP", null, (sessionKeys ?: emptyMap()) + ("streams" to listOf(audioStream(control.localPort, connections))))
        var tries = "${layout(connections)} ${audio.status}"
        if (!audio.ok && audio.status >= 400 && !session.control.closed && !stopped) {
            connections = !connections
            audio = session.control.plist("SETUP", null, (sessionKeys ?: emptyMap()) + ("streams" to listOf(audioStream(control.localPort, connections))))
            tries += ", then ${layout(connections)} ${audio.status}"
        }
        val audioSeen = if (audio.ok) session.streamAnswer(audio.plistDict()) else ""
        val ports = if (audio.ok) audioPorts(audio.plistDict()) else null
        log.line(
            CastJournal.Step.StartMirroring,
            if (ports != null) CastJournal.Outcome.Started else CastJournal.Outcome.Failed,
            "live screen sound SETUP: type 96, ${choice.describe()}, spf ${AudioFraming.SPF}, sr ${AudioFraming.RATE}, " +
                "latencyMax ${AUDIO_LATENCY_MS * AudioFraming.RATE / 1000}, redundantAudio ${MirrorAudio.REDUNDANT_COPIES}, " +
                "our RTCP port ${control.localPort}; answered $tries" +
                if (audio.ok) ": ${audioAnswer(audio.plistDict())}" else "",
        )
        if (audio.ok) {
            if (sessionKeys != null) session.startFeedback()
            sessionKeys = null
        }
        if (stopped) return STOPPED

        // 2. The screen stream.
        val video = session.control.plist("SETUP", null, (sessionKeys ?: emptyMap()) + ("streams" to listOf(screenStream())))
        val setups = "audio SETUP ${audio.status}$audioSeen · screen SETUP ${video.status}"
        if (!video.ok) {
            val refused = refusal(video.status)
            log.line(
                CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed,
                "live screen: $setups${if (session.mediaFirst) " (media first)" else ""}" + if (refused) "" else " (not a refusal: this attempt only)",
            )
            return LiveScreenFailure(AirPlayErrors.forStatus(video.status, "AirPlay live screen SETUP").let { CastError.NotSupported(it.detail, it.why) }, refused)
        }
        streamSetUp = true
        if (stopped) return STOPPED
        if (sessionKeys != null) session.startFeedback()
        val d = video.plistDict()
        val videoSeen = session.streamAnswer(d)
        val dataPort = dataPort(d)
            ?: return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: no dataPort").also {
                log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $setups$videoSeen · no dataPort in ${d?.keys}")
            }, true)

        // 3. The data connection, then RECORD.
        val socket = try {
            session.connectData(dataPort)
        } catch (e: IOException) {
            // A connection that did not open may pass (a Wi-Fi drop, a slow TV): this attempt only.
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $setups$videoSeen · data port $dataPort: ${e.javaClass.simpleName}")
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: data port ${e.javaClass.simpleName}"), false)
        }
        // Held here until the MirrorStream owns it, so that any way out (stop, failure, cancellation) closes it.
        data = socket
        if (stopped) return STOPPED
        val record = session.recordOnce()
        if (stopped) return STOPPED
        val ready = "$setups$videoSeen · dataPort $dataPort · RECORD $record"
        if (!session.skipRecord && !session.recordSent) {
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $ready")
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: RECORD $record"), session.recordStatus?.let(::refusal) == true)
        }
        log.line(
            CastJournal.Step.StartMirroring, CastJournal.Outcome.Started,
            "live screen: $ready · lead $leadMs ms" + if (videoDelayMs > 0) " (sound sync: pictures $videoDelayMs ms later)" else "",
        )
        if (ports != null) setVolume()
        if (stopped) return STOPPED

        // 4. The pictures.
        val end = AtomicReference<Any?>(null)
        lateinit var s: MirrorStream
        s = MirrorStream(socket, MirrorFraming.key(shared, streamConnectionId), source.bus, leadMs * 1_000_000L, v.codec, source::reportLinkHealth) { e ->
            end.compareAndSet(null, e ?: Unit)
            // The sound goes with the pictures.
            mirrorAudio?.close()
            if (!stopped) {
                noteHevcDrop(e, s.firstPictureAtNs, s.codecAtNs)
                onLost(e)
            }
        }
        fun closed() = end.get() != null
        fun closedBy() = end.get() as? IOException
        fun ourEnd() = end.get() as? MirrorStream.LocalEnd
        // The receiver closed the data connection itself, cleanly: it refuses the pictures (a reset or a timeout may pass).
        fun closedCleanly() = closed() && closedBy().let { it == null || it is java.io.EOFException }
        fun ended() = ourEnd()?.let { "stream ended on the phone: ${it.message}" } ?: "receiver closed the data connection"
        stream = s
        if (stopped) return STOPPED
        withContext(Dispatchers.IO) { s.start() }
        source.requestKeyFrame()
        val first = withTimeoutOrNull(FIRST_PICTURE_MS) {
            while (s.firstPictureAtNs == 0L && !closed() && !stopped) delay(20)
            s.firstPictureAtNs != 0L
        }
        if (stopped) return STOPPED
        if (first != true) {
            val why = if (closed()) "${ended()} before the first picture" else "no picture from the capture in ${FIRST_PICTURE_MS / 1000} s"
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $why: ${s.describe(t0)}${closedBy()?.let { " (${it.javaClass.simpleName})" } ?: ""}")
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: $why"), closedCleanly())
        }

        // 5. The sound, once the pictures flow (doubletake `StreamAudio` waits for the first picture too).
        startSound(source, pcm, ports, audio.status, closed())
        if (stopped) return STOPPED
        val until = System.nanoTime() + proofMs * 1_000_000L
        while (System.nanoTime() < until && !closed() && !session.control.closed && !stopped) delay(50)
        if (stopped) return STOPPED
        val feedback = session.lastFeedback
        val asked = session.timingResponder?.requests?.get() ?: 0
        val timing = session.timingResponder?.let { "timing: TV asked ×${it.requests.get()}, answered our probes ×${it.answers.get()}" } ?: "no timing"
        val seen = "${s.describe(t0)}${mirrorAudio?.let { " · ${it.describe()}" } ?: ""} · $timing · feedback ${feedback ?: "none yet"} ×${session.feedbacks}"
        // What failed the proof, and whether it is the receiver's refusal (remembered) or may pass (this attempt only).
        val (why, refused) = when {
            closed() -> "${ended()}${closedBy()?.takeIf { ourEnd() == null }?.let { " (${it.javaClass.simpleName})" } ?: ""}" to closedCleanly()
            session.control.closed -> "receiver closed the session" to false
            feedback != null && feedback !in 200..299 -> "/feedback answered $feedback" to refusal(feedback)
            // A receiver that never asked our clock cannot place the pictures' times: it took the NTP session but
            // does not use it (one on PTP only, say), so whatever it shows is not timed by us. Its one request may
            // also have been lost on the Wi-Fi: not remembered.
            asked == 0 -> "receiver never asked our clock (NTP timing unused)" to false
            else -> null to false
        }
        if (why != null) {
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $why within ${seconds(proofMs)} s: $seen")
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: $why"), refused)
        }
        log.line(
            CastJournal.Step.Status, CastJournal.Outcome.Ok,
            "live screen: sent, not confirmed shown: the receiver kept the stream ${seconds(proofMs)} s and asked our clock " +
                "(data connection open, no error; it does not report what it shows): $seen",
        )
        return null
    }

    /**
     * The receiver ended an HEVC live screen that had started ([started]; before, [start] itself remembers it), within
     * [HEVC_DROP_WINDOW_MS] of its first picture or of a new encoder's parameter sets ([codecAtNs]: « Auto » climbing to
     * another size and level on its own, a rotation, the heat): maybe its HEVC decoder stalled or crashed. H.264 only with this
     * receiver for the rest of this run ([HevcMemory]), so that the reconnection does not send HEVC again. Not when the
     * phone ended it ([MirrorStream.LocalEnd]). A Wi-Fi drop looks the same from here: it costs only HEVC.
     */
    private fun noteHevcDrop(e: IOException?, firstPictureAtNs: Long, codecAtNs: Long) {
        if (!hevcSent || !started || stopped || e is MirrorStream.LocalEnd || firstPictureAtNs == 0L) return
        val ranMs = (System.nanoTime() - maxOf(firstPictureAtNs, codecAtNs)) / 1_000_000
        if (ranMs >= HEVC_DROP_WINDOW_MS) return
        val how = if (e == null) "closed the data connection" else "broke the data connection (${e.javaClass.simpleName})"
        val why = "receiver $how ${ranMs / 1000} s after " + if (codecAtNs > firstPictureAtNs) "a new encoder's first picture" else "the first picture"
        HevcMemory.receiverFailed(session.target.memoryKey, why)
        log.line(CastJournal.Step.Link, CastJournal.Outcome.Failed, "live screen: HEVC: $why: H.264 only with this receiver in this run")
    }

    /** « Synchro du son »: the sound [ms] later (never sooner than captured), now if it is sent, else when it starts. */
    fun setAudioDelayMs(ms: Int) {
        audioDelayMs = maxOf(0, ms)
        mirrorAudio?.setShiftUs(audioDelayMs * 1000L)
    }

    /** A play-queue style message on the event channel: the first few go to the journal (what the TV says). */
    fun event(cmd: Map<String, Any?>) {
        if (events++ >= MAX_EVENT_LINES) return
        val what = cmd["type"] ?: cmd.keys.joinToString(",")
        log.line(CastJournal.Step.Status, CastJournal.Outcome.Ok, "live screen: receiver event $what")
    }

    /**
     * Stops the screen, also while [start] is still setting it up (its steps check [stopped] and give up): the
     * sockets, then (once the receiver accepted the stream) its TEARDOWN, within [AirPlaySession.TEARDOWN_STEP_MS].
     * Its status, « timeout », or null when nothing was set up yet ([start] then sends it if the SETUP is accepted).
     */
    suspend fun stop(): String? {
        stopped = true
        return undo()
    }

    /** Closes whatever is open (again if need be: [start] may have opened more since) and sends the TEARDOWN once. */
    private suspend fun undo(): String? {
        release()
        return teardown()
    }

    private fun release() {
        mirrorAudio?.close()
        stream?.close()
        data?.let { runCatching { it.close() } }
        rtcp?.close()
        audioData?.close()
    }

    /**
     * Starts the sound ([MirrorAudio]) when everything it needs is there: the audio stream accepted with its ports, the
     * capture's PCM at 44.1 kHz stereo. Otherwise, or if it cannot start, the pictures go on alone; the journal says
     * which.
     */
    private fun startSound(source: MirrorSource, pcm: AudioFormat?, ports: Pair<Int, Int>?, setup: Int, closed: Boolean) {
        val control = rtcp
        val dataSocket = audioData
        val why = when {
            closed -> return
            ports == null -> if (setup in 200..299) "no audio dataPort/controlPort in the SETUP answer" else "audio SETUP $setup"
            pcm == null -> "no sound from the capture"
            pcm.codec != AudioCodec.Pcm16 || pcm.sampleRate != AudioFraming.RATE || pcm.channels != AudioFraming.CHANNELS ->
                "the capture gives ${pcm.codec} ${pcm.sampleRate} Hz ×${pcm.channels}"
            control == null || dataSocket == null -> return
            else -> null
        }
        if (why != null) {
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen sound: not sent ($why), pictures only")
            return
        }
        val latency = AUDIO_LATENCY_MS * AudioFraming.RATE / 1000
        val a = try {
            MirrorAudio(
                dataSocket!!, control!!,
                InetSocketAddress(session.target.host, ports!!.first), InetSocketAddress(session.target.host, ports.second),
                audioKey, source.bus, latency, codec,
            )
        } catch (e: IllegalArgumentException) {
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen sound: not sent (${e.javaClass.simpleName}), pictures only")
            return
        }
        // Held before it starts, so that a stop meanwhile ([release]) closes it.
        mirrorAudio = a
        if (stopped) { a.close(); return }
        a.setShiftUs(audioDelayMs * 1000L)
        a.start()
        volumeDb?.let(onVolume)
        log.line(
            CastJournal.Step.StartMirroring, CastJournal.Outcome.Started,
            "live screen sound: ${if (codec == ScreenAudioCodec.Alac) "ALAC 44.1 kHz stereo, uncompressed frames" else "PCM 44.1 kHz stereo, 16-bit big-endian"} " +
                "of ${AudioFraming.SPF} samples, ChaCha20-Poly1305 (shk), each packet sent with the ${MirrorAudio.REDUNDANT_COPIES} before it, " +
                "to dataPort ${ports.first}, sync to controlPort ${ports.second} from ${control.localPort}, " +
                "latency $AUDIO_LATENCY_MS ms ($latency samples)" + if (audioDelayMs > 0) ", sound sync +$audioDelayMs ms" else "",
        )
    }

    /** The receiver's audio `dataPort` and `controlPort` (also as doubletake's `streamConnections` layout). */
    private fun audioPorts(d: Map<String, Any?>?): Pair<Int, Int>? {
        val streams = (d?.get("streams") as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return null
        val a = streams.firstOrNull { (it["type"] as? Number)?.toInt() == AUDIO_STREAM } ?: streams.firstOrNull() ?: return null
        var dataPort = (a["dataPort"] as? Number)?.toInt() ?: 0
        var controlPort = (a["controlPort"] as? Number)?.toInt() ?: 0
        (a["streamConnections"] as? Map<*, *>)?.let { c ->
            ((c["streamConnectionTypeRTP"] as? Map<*, *>)?.get("streamConnectionKeyPort") as? Number)?.toInt()?.takeIf { it > 0 }?.let { dataPort = it }
            ((c["streamConnectionTypeRTCP"] as? Map<*, *>)?.get("streamConnectionKeyPort") as? Number)?.toInt()?.takeIf { it > 0 }?.let { controlPort = it }
        }
        return if (dataPort > 0 && controlPort > 0) dataPort to controlPort else null
    }

    private fun layout(connections: Boolean) = if (connections) "streamConnections" else "controlPort"

    /** What the audio SETUP's answer holds, for the journal: the type-96 stream's keys and their values. */
    private fun audioAnswer(d: Map<String, Any?>?): String {
        val streams = (d?.get("streams") as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?: return "no streams in ${d?.keys ?: "an empty answer"}"
        val a = streams.firstOrNull { (it["type"] as? Number)?.toInt() == AUDIO_STREAM } ?: streams.firstOrNull() ?: return "empty streams"
        return a.entries.joinToString(", ") { (k, v) -> "$k ${if (v is ByteArray) "(${v.size} bytes)" else v}" }
    }

    /**
     * The receiver's volume for the new sound stream, after RECORD (doubletake `mirror.go` lines 1395-1460): its
     * `initialVolume`, else `GET_PARAMETER volume`, then always `SET_PARAMETER volume` with
     * [ScreenAudioPolicy.initialVolume]: a stream whose gain was never set can play at nothing. Neither answer stops
     * the screen; both go to the journal. A connection that breaks on them (no answer within the read timeout, or the
     * receiver closing it) cannot carry the screen either: that is said in the journal, then thrown as any other.
     */
    private suspend fun setVolume() {
        var step = "GET_PARAMETER volume"
        try {
            exchangeVolume { step = it }
        } catch (e: IOException) {
            log.line(
                CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed,
                "live screen sound: receiver volume: $step broke the control connection (${listOfNotNull(e.javaClass.simpleName, e.message).joinToString(" ")})",
            )
            throw e
        }
    }

    private suspend fun exchangeVolume(step: (String) -> Unit) {
        var reported = session.initialVolume
        val got = if (reported != null) "initialVolume $reported dB" else {
            val r = session.control.request("GET_PARAMETER", body = "volume\r\n".toByteArray(), contentType = ControlChannel.TEXT_PARAMETERS)
            reported = if (r.ok) ScreenAudioPolicy.parseVolume(String(r.body, Charsets.UTF_8)) else null
            volumeReadable = reported != null
            "GET_PARAMETER volume ${r.status}${reported?.let { " ($it dB)" } ?: if (r.ok) " (no volume in the answer)" else ""}"
        }
        if (stopped) return
        val (db, why) = ScreenAudioPolicy.initialVolume(reported, ScreenAudioPolicy.thirdPartyTv(session.target.features))
        step("SET_PARAMETER volume")
        val set = session.control.request(
            "SET_PARAMETER", body = ScreenAudioPolicy.volumeBody(db).toByteArray(), contentType = ControlChannel.TEXT_PARAMETERS,
        )
        volumeDb = if (set.ok) db else reported
        log.line(
            CastJournal.Step.StartMirroring, if (set.ok) CastJournal.Outcome.Started else CastJournal.Outcome.Failed,
            "live screen sound: receiver volume: $got · SET_PARAMETER volume ${String.format(Locale.ROOT, "%.1f", db)} dB ($why) ${set.status}",
        )
    }

    /** The type-110 stream's TEARDOWN, once, when the receiver accepted its SETUP. */
    private suspend fun teardown(): String? {
        if (!streamSetUp || session.control.closed || !teardownSent.compareAndSet(false, true)) return null
        return withContext(NonCancellable) {
            try {
                withTimeoutOrNull(AirPlaySession.TEARDOWN_STEP_MS) {
                    session.control.plist(
                        "TEARDOWN", null,
                        mapOf("streams" to listOf(mapOf("type" to SCREEN_STREAM, "streamConnectionID" to streamConnectionId))),
                        abortOnCancel = true,
                    )
                }?.status?.toString() ?: "timeout"
            } catch (e: IOException) {
                e.javaClass.simpleName
            }
        }
    }

    /**
     * The screen audio stream's descriptor (doubletake `mirror.go` lines 1187-1200 and `addScreenAudioStreamFields`
     * lines 1584-1632): ALAC (`ct` 2, 352 samples a packet, `audioFormat` 0x40000: 44.1 kHz, 16-bit stereo), at most
     * 170 ms of latency ([AUDIO_LATENCY_MS], which the sync packets announce), its own random 32-byte key ([audioKey]), our RTCP
     * port, in the `streamConnections` layout when the receiver advertises feature bit 59, else the older
     * `controlPort` one.
     */
    internal fun audioStream(controlPort: Int, connections: Boolean = session.target.feature(59)): Map<String, Any?> = buildMap {
        put("type", AUDIO_STREAM)
        put("streamConnectionID", audioConnectionId)
        put("ct", codec.ct)
        put("spf", AudioFraming.SPF)
        put("sr", AudioFraming.RATE)
        put("audioFormat", codec.audioFormat)
        put("audioMode", "default")
        put("usingScreen", true)
        put("latencyMin", 0)
        put("latencyMax", AUDIO_LATENCY_MS * 44_100 / 1000)
        put("redundantAudio", MirrorAudio.REDUNDANT_COPIES)
        put("shk", audioKey)
        if (connections) {
            put("isMedia", false)
            put("supportsDynamicStreamID", true)
            put(
                "streamConnections",
                mapOf(
                    "streamConnectionTypeRTP" to mapOf("streamConnectionKeyUseStreamEncryptionKey" to true),
                    "streamConnectionTypeRTCP" to mapOf("streamConnectionKeyPort" to controlPort),
                ),
            )
        } else {
            put("controlPort", controlPort)
        }
    }

    /**
     * The screen stream's descriptor (doubletake `mirror.go` lines 1326-1346): random 16-byte `shk` and `shiv` (the
     * pictures' key does not come from them on these receivers, see [MirrorFraming]), the playout lead, and the five
     * timestamp names Apple's senders list.
     */
    private fun screenStream(): Map<String, Any?> = mapOf(
        "type" to SCREEN_STREAM,
        "streamConnectionID" to streamConnectionId,
        "latencyMs" to leadMs,
        "shk" to ByteArray(16).also { random.nextBytes(it) },
        "shiv" to ByteArray(16).also { random.nextBytes(it) },
        "timestampInfo" to listOf("SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc").map { mapOf("name" to it) },
    )

    /** The screen stream's `dataPort`; null when the answer has none, or one no connection can have. */
    private fun dataPort(d: Map<String, Any?>?): Int? {
        val streams = d?.get("streams") as? List<*> ?: return (d?.get("dataPort") as? Number)?.toInt()?.takeIf { it in 1..65535 }
        val maps = streams.filterIsInstance<Map<*, *>>()
        val screen = maps.firstOrNull { (it["type"] as? Number)?.toInt() == SCREEN_STREAM } ?: maps.firstOrNull()
        return (screen?.get("dataPort") as? Number)?.toInt()?.takeIf { it in 1..65535 }
    }

    private fun seconds(ms: Long) = "%.1f".format(Locale.ROOT, ms / 1000.0)

    companion object {
        const val SCREEN_STREAM = 110
        const val AUDIO_STREAM = 96
        /**
         * The playout lead (`latencyMs`, and what each picture's time is ahead of its capture): doubletake's profile
         * for a Wi-Fi route (`latency.go` lines 21-26: 100 ms video, 170 ms audio).
         */
        const val LEAD_MS = 100L
        const val AUDIO_LATENCY_MS = 170
        /** The HEVC live screen above 1080 lines: as Google Cast's 4K offer (H.264 keeps its 10 Mbit/s). */
        const val HEVC_MAX_BITRATE = 20_000_000
        /** The capture's first key frame. */
        const val FIRST_PICTURE_MS = 5000L
        /** How long the receiver must keep the stream before the screen counts as sent. */
        const val PROOF_MS = 3000L
        /** An HEVC live screen the receiver ends sooner than this after its first picture: H.264 in this run. */
        const val HEVC_DROP_WINDOW_MS = 60_000L
        const val MAX_EVENT_LINES = 3
        private val STOPPED get() = LiveScreenFailure(CastError.Failed("stopped before the live screen started"), false)

        /**
         * Whether a receiver's answer [status] to the live screen's SETUPs or RECORD refuses it outright: forbidden
         * (403), or a request it does not take (400 its shape or layout, 404, 405, 406, 415, 455, 501). Not a busy or
         * failing receiver (453 not enough bandwidth, 503 busy, 500, timeouts), nor a pairing answer (401, 470).
         */
        fun refusal(status: Int): Boolean = status in REFUSALS

        private val REFUSALS = setOf(400, 403, 404, 405, 406, 415, 455, 501)
    }
}
