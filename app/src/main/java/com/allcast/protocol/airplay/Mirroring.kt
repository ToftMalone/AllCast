package com.allcast.protocol.airplay

import com.allcast.cast.Canvas
import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
import com.allcast.cast.CastResult
import com.allcast.cast.MirrorSource
import com.allcast.cast.StreamRequest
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
 * fails at once).
 */
object LiveScreenMemory {
    private val refused = ConcurrentHashMap<String, String>()

    fun refuse(key: String, why: String) { refused[key] = why }

    /** Why the receiver refused it, null when it has not. */
    fun refused(key: String): String? = refused[key]

    fun forget(key: String) { refused.remove(key) }

    internal fun clear() = refused.clear()
}

/** The live screen failed: [error] for the core, [byReceiver] when the receiver refused it (remembered). */
internal class LiveScreenFailure(val error: CastError, val byReceiver: Boolean)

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
 * 1. the screen audio stream (type 96, ALAC 44.1 kHz, its own random `shk`, our RTCP port), which doubletake sends
 *    even with no sound so that the receiver reaches the same ready state (`compatibility.go` lines 68-74). No audio
 *    packet follows: Allcast does not send the phone's sound this way yet. A receiver that refuses it gets video only;
 * 2. the screen stream (type 110: `streamConnectionID`, `latencyMs`, `shk`, `shiv`, `timestampInfo`), whose answer
 *    gives the `dataPort`;
 * 3. the data connection to that port, then RECORD (unless the receiver said `skipRecord`, or it already went right
 *    after the control SETUP, as doubletake does in the control-first order: [AirPlaySession.recordOnce]);
 * 4. the pictures ([MirrorStream]), sealed with the key derived from the pair-verify secret ([MirrorFraming.key]).
 *
 * The receiver says nothing about what it shows. What Allcast takes as sent (not as shown): the first picture written,
 * then [proofMs] with the data connection still open, `/feedback` answered 2xx, and the receiver asking our NTP clock
 * at least once (it uses our timing, so it can place the pictures' times). A receiver that refuses a SETUP, closes the
 * data connection or the session, never asks our clock, or does not answer, is remembered in [LiveScreenMemory].
 */
internal class LiveScreen(private val session: AirPlaySession, private val log: AirPlayLog) {
    private val random = SecureRandom()
    /** The screen stream's id: a random positive 63-bit number (the key's salt, the TEARDOWN's target). */
    val streamConnectionId: Long = (random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
    private val audioConnectionId: Long = (random.nextLong() and Long.MAX_VALUE).coerceAtLeast(1L)
    @Volatile private var rtcp: DatagramSocket? = null
    @Volatile private var data: Socket? = null
    @Volatile private var stream: MirrorStream? = null
    /** The receiver accepted the type-110 SETUP: the stream needs its TEARDOWN, whoever stops it. */
    @Volatile private var streamSetUp = false
    private val teardownSent = AtomicBoolean(false)
    @Volatile private var stopped = false
    private var events = 0

    /** The stream once it runs. */
    val running: MirrorStream? get() = stream

    /**
     * Sets the streams up and sends [source]; Ok once the receiver kept the pictures for [proofMs], else the failure
     * (whatever was set up is undone: the stream's TEARDOWN, the sockets). [onLost]: the receiver closed the data
     * connection later (null) or it failed (the error).
     */
    suspend fun start(source: MirrorSource, proofMs: Long, onLost: (IOException?) -> Unit): CastResult<Unit> {
        val t0 = System.nanoTime()
        return try {
            when (val f = run(source, proofMs, t0, onLost)) {
                null -> CastResult.Done
                else -> {
                    withContext(NonCancellable) { undo() }
                    if (f.byReceiver) f.error.detail?.let { LiveScreenMemory.refuse(session.target.memoryKey, it) }
                    CastResult.Err(f.error)
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { undo() }
            throw e
        } catch (e: IOException) {
            withContext(NonCancellable) { undo() }
            val error = AirPlayErrors.forIo(e, "live screen")
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: ${e.javaClass.simpleName} ${e.message ?: ""}")
            LiveScreenMemory.refuse(session.target.memoryKey, "I/O: ${e.javaClass.simpleName}")
            // The control connection broke: not a protocol the core retries as such.
            CastResult.Err(CastError.NotSupported("AirPlay live screen: ${error.detail ?: error}"))
        }
    }

    private suspend fun run(source: MirrorSource, proofMs: Long, t0: Long, onLost: (IOException?) -> Unit): LiveScreenFailure? {
        val shared = session.shared ?: return LiveScreenFailure(CastError.NotSupported("live screen: no pair-verify secret"), false)
        val opened = source.open(
            StreamRequest(
                maxWidth = 1920, maxHeight = 1080, maxFps = 30, maxBitrate = 10_000_000,
                keyFrameIntervalS = 2, canvas = Canvas.Landscape, audio = null,
            ),
        )
        if (opened is CastResult.Err) return LiveScreenFailure(opened.error, false)
        if (stopped) return STOPPED

        // 1. Screen audio (no packets yet).
        val control = withContext(Dispatchers.IO) { DatagramSocket(InetSocketAddress(session.control.localAddress, 0)) }
        rtcp = control
        if (stopped) return STOPPED
        var sessionKeys: Map<String, Any?>? = if (session.mediaFirst) session.mirrorKeys(session.timingResponder?.port ?: 0) else null
        val audio = session.control.plist("SETUP", null, (sessionKeys ?: emptyMap()) + ("streams" to listOf(audioStream(control.localPort))))
        val audioSeen = if (audio.ok) session.streamAnswer(audio.plistDict()) else ""
        if (audio.ok) {
            if (sessionKeys != null) session.startFeedback()
            sessionKeys = null
        }
        if (stopped) return STOPPED

        // 2. The screen stream.
        val video = session.control.plist("SETUP", null, (sessionKeys ?: emptyMap()) + ("streams" to listOf(screenStream())))
        val setups = "audio SETUP ${audio.status}$audioSeen · screen SETUP ${video.status}"
        if (!video.ok) {
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $setups${if (session.mediaFirst) " (media first)" else ""}")
            return LiveScreenFailure(AirPlayErrors.forStatus(video.status, "AirPlay live screen SETUP").let { CastError.NotSupported(it.detail) }, true)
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
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $setups$videoSeen · data port $dataPort: ${e.javaClass.simpleName}")
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: data port ${e.javaClass.simpleName}"), true)
        }
        // Held here until the MirrorStream owns it, so that any way out (stop, failure, cancellation) closes it.
        data = socket
        if (stopped) return STOPPED
        val record = session.recordOnce()
        if (stopped) return STOPPED
        val ready = "$setups$videoSeen · dataPort $dataPort · RECORD $record"
        if (!session.skipRecord && !session.recordSent) {
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $ready")
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: RECORD $record"), true)
        }
        log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Started, "live screen: $ready · lead $LEAD_MS ms")

        // 4. The pictures.
        val end = AtomicReference<Any?>(null)
        val s = MirrorStream(socket, MirrorFraming.key(shared, streamConnectionId), source.bus, LEAD_MS * 1_000_000L) { e ->
            end.compareAndSet(null, e ?: Unit)
            if (!stopped) onLost(e)
        }
        fun closed() = end.get() != null
        fun closedBy() = end.get() as? IOException
        fun ourEnd() = end.get() as? MirrorStream.LocalEnd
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
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: $why"), closed() && ourEnd() == null)
        }
        val until = System.nanoTime() + proofMs * 1_000_000L
        while (System.nanoTime() < until && !closed() && !session.control.closed && !stopped) delay(50)
        if (stopped) return STOPPED
        val feedback = session.lastFeedback
        val asked = session.timingResponder?.requests?.get() ?: 0
        val timing = session.timingResponder?.let { "timing: TV asked ×${it.requests.get()}, answered our probes ×${it.answers.get()}" } ?: "no timing"
        val seen = "${s.describe(t0)} · $timing · feedback ${feedback ?: "none yet"} ×${session.feedbacks}"
        val why = when {
            closed() -> "${ended()}${closedBy()?.takeIf { ourEnd() == null }?.let { " (${it.javaClass.simpleName})" } ?: ""}"
            session.control.closed -> "receiver closed the session"
            feedback != null && feedback !in 200..299 -> "/feedback answered $feedback"
            // A receiver that never asked our clock cannot place the pictures' times: it took the NTP session but
            // does not use it (one on PTP only, say), so whatever it shows is not timed by us.
            asked == 0 -> "receiver never asked our clock (NTP timing unused)"
            else -> null
        }
        if (why != null) {
            log.line(CastJournal.Step.StartMirroring, CastJournal.Outcome.Failed, "live screen: $why within ${seconds(proofMs)} s: $seen")
            return LiveScreenFailure(CastError.NotSupported("AirPlay live screen: $why"), ourEnd() == null)
        }
        log.line(
            CastJournal.Step.Status, CastJournal.Outcome.Ok,
            "live screen: sent, not confirmed shown: the receiver kept the stream ${seconds(proofMs)} s and asked our clock " +
                "(data connection open, no error; it does not report what it shows): $seen",
        )
        return null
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
        stream?.close()
        data?.let { runCatching { it.close() } }
        rtcp?.close()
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
     * lines 1584-1632): ALAC (`ct` 2, 352 samples a packet, `audioFormat` 0x40000), its own random 32-byte key, our RTCP
     * port, in the `streamConnections` layout when the receiver advertises feature bit 59, else the older
     * `controlPort` one.
     */
    private fun audioStream(controlPort: Int): Map<String, Any?> = buildMap {
        put("type", AUDIO_STREAM)
        put("streamConnectionID", audioConnectionId)
        put("ct", 2)
        put("spf", 352)
        put("sr", 44_100)
        put("audioFormat", 0x40000)
        put("audioMode", "default")
        put("usingScreen", true)
        put("latencyMin", 0)
        put("latencyMax", AUDIO_LATENCY_MS * 44_100 / 1000)
        put("redundantAudio", 2)
        val key = ByteArray(32).also { random.nextBytes(it) }
        put("shk", key)
        if (session.target.feature(59)) {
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
        "latencyMs" to LEAD_MS,
        "shk" to ByteArray(16).also { random.nextBytes(it) },
        "shiv" to ByteArray(16).also { random.nextBytes(it) },
        "timestampInfo" to listOf("SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc").map { mapOf("name" to it) },
    )

    private fun dataPort(d: Map<String, Any?>?): Int? {
        val streams = d?.get("streams") as? List<*> ?: return (d?.get("dataPort") as? Number)?.toInt()?.takeIf { it > 0 }
        val maps = streams.filterIsInstance<Map<*, *>>()
        val screen = maps.firstOrNull { (it["type"] as? Number)?.toInt() == SCREEN_STREAM } ?: maps.firstOrNull()
        return (screen?.get("dataPort") as? Number)?.toInt()?.takeIf { it > 0 }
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
        /** The capture's first key frame. */
        const val FIRST_PICTURE_MS = 5000L
        /** How long the receiver must keep the stream before the screen counts as sent. */
        const val PROOF_MS = 3000L
        const val MAX_EVENT_LINES = 3
        private val STOPPED get() = LiveScreenFailure(CastError.Failed("stopped before the live screen started"), false)
    }
}
