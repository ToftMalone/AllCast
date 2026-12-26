package com.allcast.protocol.airplay

import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
import com.allcast.discovery.AirPlayTxt
import com.allcast.model.Endpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException

/** A receiver as discovery described it, and what that says Allcast should do with it. */
data class AirPlayTarget(
    val host: String,
    val port: Int,
    val features: Long,
    val flags: Long,
    /** `deviceid` of the TXT; null on tvOS 18+, which hides it. */
    val deviceId: String?,
    /** Key of its pairing in [PairingMemory] (memory only, this app run). */
    val memoryKey: String,
    val passwordRequired: Boolean = false,
    val homeOnly: Boolean = false,
    /** The model the device publishes (`AppleTV6,2`, a TV's own model), when it does. */
    val model: String? = null,
) {
    fun feature(n: Int) = features and (1L shl n) != 0L

    /** AirPlay 1 video (`/play`), bit 0. */
    val playV1: Boolean get() = feature(0)
    val hls: Boolean get() = feature(4)

    /** The live screen without FairPlay ([AirPlayTxt.liveScreen]: bit 7, CoreUtils pairing, no bit 12 or 14). */
    val liveScreen: Boolean get() = AirPlayTxt.liveScreen(features)

    /** HomeKit-style pairing and encryption: bits 38 (CoreUtils), 43 (system pairing), 46 (HomeKit), 48 (transient). */
    val hapPairing: Boolean get() = feature(38) || feature(43) || feature(46) || feature(48)

    /** Transient pairing may be accepted (pyatv `extract_credentials`: bit 43 or 48). */
    val transientPairing: Boolean get() = feature(43) || feature(48)

    /** The play queue (bit 33 SupportsAirPlayVideoPlayQueue, bit 49 SupportsAirPlayVideoV2), or an AirPlay 2 TV with no `/play`. */
    val playQueue: Boolean get() = feature(33) || feature(49) || (hapPairing && !playV1)

    /** An Apple TV (tvOS's own player), not a TV built on a third-party AirPlay receiver. */
    val apple: Boolean get() = model?.startsWith("AppleTV") == true

    /** The TV shows a code: PIN required (0x8) or one-time pairing (0x200). */
    val needsPin: Boolean get() = flags and 0x8L != 0L || flags and 0x200L != 0L

    companion object {
        fun from(deviceKey: String, e: Endpoint, model: String? = null): AirPlayTarget {
            val a = e.attributes
            val port = a["airplayPort"]?.toIntOrNull() ?: e.port.takeIf { it > 0 } ?: a["raopPort"]?.toIntOrNull() ?: 7000
            return AirPlayTarget(
                host = e.host,
                port = port,
                features = AirPlayTxt.parseHex(a["features"]) ?: 0L,
                flags = AirPlayTxt.parseHex(a["flags"]) ?: 0L,
                deviceId = a["deviceId"],
                memoryKey = a["deviceId"] ?: deviceKey,
                passwordRequired = a["password"] == "true",
                homeOnly = a["homeOnly"] == "true",
                model = model,
            ).let { if (e.needsPin && !it.needsPin) it.copy(flags = it.flags or 0x200L) else it }
        }
    }
}

/** A failure on the way, already in the seam's terms. */
open class AirPlayFailure(val error: CastError) : Exception(error.toString())

/**
 * The receiver did not take the screen-mirroring session itself (its control SETUP): no live screen this time.
 * [remember]: it refused it outright ([LiveScreen.refusal]: forbidden, or a request it does not take), so the live
 * screen is not tried again on it in this app run ([LiveScreenMemory]); a busy or failing receiver (453, 503…) is
 * only skipped for this attempt.
 */
class LiveScreenRefused(error: CastError, val remember: Boolean) : AirPlayFailure(error)

/** How the screen's HLS stream is handed to this receiver (by URL). */
enum class AirPlayMode {
    /** Play queue: a remote-control stream (type 130) and `POST /command` (macOS, pyatv PR #2941/#2846). */
    Queue,
    /** `POST /play` inside an encrypted AirPlay 2 session (pyatv `AirPlayV2.play_url`; tvOS ≤ 17). */
    PlayEncrypted,
    /** AirPlay 1 HTTP `POST /play`, unencrypted (Apple TV 3, older receivers). */
    PlayPlain,
}

/** What the session tells its owner. */
interface SessionListener {
    /** A play-queue message the receiver sent on the event channel. */
    fun onCommand(command: Map<String, Any?>) {}
    /** The receiver closed the session ([byReceiver]: it hung up; else the link failed with [error]). */
    fun onEnded(byReceiver: Boolean, error: CastError?) {}
}

/** Lines for the technical journal (CastContext.journal) from the AirPlay side: local addresses only, no token. */
fun interface AirPlayLog {
    fun line(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String)

    companion object {
        val None = AirPlayLog { _, _, _ -> }
    }
}

/**
 * The sessions being torn down, per receiver. A TV built on a third-party AirPlay receiver serves one sender at a
 * time: a pair-verify that comes while the previous session is still closing stalls until it times out (Philips
 * 55OLED760, journal of 2026-12). A new session with the same receiver waits for the teardown first.
 */
internal object Teardowns {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    fun begin(key: String): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { pending[key] = it }

    fun end(key: String, done: CompletableDeferred<Unit>) {
        done.complete(Unit)
        pending.remove(key, done)
    }

    /** Waits (at most [capMs]) for a teardown of [key] in progress; true when there was one. */
    suspend fun await(key: String, capMs: Long): Boolean {
        val d = pending[key] ?: return false
        withTimeoutOrNull(capMs) { d.await() }
        return true
    }
}

/**
 * Runs the blocking [connect] on the IO dispatcher. A socket that connects just as the caller is cancelled is closed
 * here: withContext drops the result of a block that finishes after the cancel, and a one-sender TV would hold that
 * connection against the next cast.
 */
internal suspend fun connectIo(connect: () -> Socket): Socket {
    val made = AtomicReference<Socket?>(null)
    try {
        return withContext(Dispatchers.IO) { connect().also { made.set(it) } }
    } catch (c: CancellationException) {
        made.get()?.let { runCatching { it.close() } }
        throw c
    }
}

/** Answers the code screen: the 4 digits typed for [attempt] (1, then 2+ after a wrong code), null when cancelled. */
fun interface PinSource {
    suspend fun pin(attempt: Int): String?
}

/**
 * One AirPlay session with a receiver: the paired, encrypted control connection, the session SETUP with its event
 * channel, timing port and `/feedback` keep-alive, and the remote-control stream of the play queue.
 *
 * Pairing (docs/research/airplay.md §3.1): a pairing made earlier in this app run is verified; else, when the TV
 * does not ask for a code and offers it, a transient pairing is tried; else (or when that fails) `/pair-pin-start`
 * shows a code on the TV, the user types it ([PinSource]), pair-setup stores the TV's key in [PairingMemory] (memory
 * only) and pair-verify starts the encrypted session.
 */
class AirPlaySession private constructor(
    val target: AirPlayTarget,
    val control: ControlChannel,
    mode: AirPlayMode,
    private val scope: CoroutineScope,
    private val log: AirPlayLog,
    /**
     * A screen-mirroring session (`isScreenMirroringSession`, no play queue): the live screen's streams are added by
     * [LiveScreen]. Its HLS stream cannot go by URL.
     */
    val mirror: Boolean = false,
) {
    var mode: AirPlayMode = mode
        private set

    /**
     * Goes on with `POST /play` in this same session, after the play queue refused the item: a receiver that answers
     * the queue's item with `unhandledURLRequest` asks the sender to fetch the URL for it (see [UnhandledUrl]).
     * The type-130 stream stays open; polling, rate, seek and stop then take the `/play` path.
     */
    fun usePlay() {
        mode = AirPlayMode.PlayEncrypted
    }

    /** Something was sent to play (`/play` or a queue item): the teardown stops it first. */
    @Volatile var played = false
    @Volatile private var stopSent = false

    private var timing: TimingResponder? = null
    private var events: EventChannel? = null
    private var feedback: Job? = null

    /** The pair-verify secret the session's keys come from (the live screen's key too); null for AirPlay 1. */
    internal var shared: ByteArray? = null
        private set
    private var local: InetAddress? = null
    private var sockets: SocketFactory = SocketFactory.Default

    /** Mirroring session: the receiver refused a session SETUP alone; the first stream SETUP carries its keys. */
    internal var mediaFirst = false
        private set
    /** Mirroring session: the receiver said `skipRecord`. */
    internal var skipRecord = false
    /**
     * The receiver's `info.supportedFormats.screenStream` mask from the control SETUP answer
     * (`combinedGetInfoWithControlSetup`): the codecs it takes for the screen's sound; null when it did not say.
     */
    @Volatile internal var screenAudioFormats: Long? = null
    /** The receiver's screen (`info.displays[0]`: size, `maxFPS`), null when it did not say. */
    @Volatile internal var display: ScreenDisplay? = null
    /** The receiver's `info.initialVolume` (dB), null when it did not say. */
    @Volatile internal var initialVolume: Double? = null
    /** The mirroring session's RECORD was answered 2xx. */
    internal var recordSent = false
        private set
    /** The RECORD's status, and whether it went before the stream SETUPs (control-first order). */
    private var recordNote: String? = null
    /** `/feedback` answers: how many, and the last status. */
    @Volatile internal var feedbacks = 0
        private set
    @Volatile internal var lastFeedback: Int? = null
        private set
    internal val timingResponder: TimingResponder? get() = timing
    private val sessionUuid = UUID.randomUUID().toString().uppercase()
    var streamId: Long? = null
        private set
    @Volatile private var closed = false
    @Volatile var listener: SessionListener? = null

    /** `X-Apple-Session-ID` of the `/play` requests. */
    val playSessionId: String = UUID.randomUUID().toString().uppercase()

    /** A play-queue command (`POST /command`, `params.data` = the command as a binary plist). */
    suspend fun command(cmd: Map<String, Any?>, abortOnCancel: Boolean = false): RtspResponse {
        val id = streamId ?: throw IllegalStateException("no remote-control stream")
        return control.plist(
            "POST", "/command", mapOf("params" to mapOf("data" to Plist.encodeBinary(cmd))),
            headers = listOf("X-Apple-StreamID" to id.toString()),
            abortOnCancel = abortOnCancel,
        )
    }

    /** HTTP/1.1 requests of the `/play` family, with the session id. */
    suspend fun http(
        method: String,
        uri: String,
        body: ByteArray = ByteArray(0),
        contentType: String? = null,
        extra: List<Pair<String, String>> = emptyList(),
        abortOnCancel: Boolean = false,
    ) = control.request(method, uri, body, contentType, listOf("X-Apple-Session-ID" to playSessionId) + extra, RtspRequest.HTTP_1_1, abortOnCancel)

    /** Requests of the `/rate`, `/scrub`, `/setProperty` family: RTSP inside an AirPlay 2 session, HTTP otherwise. */
    suspend fun control(method: String, uri: String, body: ByteArray = ByteArray(0), contentType: String? = null): RtspResponse =
        if (mode == AirPlayMode.PlayPlain) http(method, uri, body, contentType)
        else control.request(method, uri, body, contentType)

    private suspend fun setUp(shared: ByteArray, local: InetAddress?, sockets: SocketFactory) {
        this.shared = shared
        this.local = local
        this.sockets = sockets
        if (mirror) return setUpMirror()
        val t = withContext(Dispatchers.IO) { TimingResponder(sockets.datagram(control.localAddress), peer = control.remoteAddress).also { timing = it }.start() }
        val setup = control.plist(
            "SETUP", null,
            mapOf(
                "deviceID" to SenderIdentity.deviceId,
                "sessionUUID" to UUID.randomUUID().toString().uppercase(),
                "timingPort" to t.port,
                "timingProtocol" to "NTP",
                "name" to SenderIdentity.CLIENT_NAME,
            ),
        )
        if (!setup.ok) throw AirPlayFailure(AirPlayErrors.forStatus(setup.status, "SETUP"))
        val eventPort = (setup.plistDict()?.get("eventPort") as? Number)?.toInt()?.takeIf { it in 1..65535 }
        if (eventPort != null) events = connectEvents(eventPort, shared, local, sockets)
        startFeedback()
        val record = control.request("RECORD")
        if (!record.ok) throw AirPlayFailure(AirPlayErrors.forStatus(record.status, "RECORD"))
        if (mode == AirPlayMode.Queue) {
            val rcs = control.plist(
                "SETUP", null,
                mapOf(
                    "streams" to listOf(
                        mapOf(
                            "type" to REMOTE_CONTROL_STREAM,
                            "controlType" to 1,
                            "channelID" to "${target.deviceId ?: SenderIdentity.deviceId}-RCS-2",
                            "clientUUID" to UUID.randomUUID().toString().uppercase(),
                            "clientTypeUUID" to VIDEO_CLIENT_TYPE_UUID,
                        ),
                    ),
                ),
            )
            val id = ((rcs.plistDict()?.get("streams") as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("streamID") as? Number
            when {
                rcs.ok && id != null -> streamId = id.toLong()
                target.playV1 -> mode = AirPlayMode.PlayEncrypted
                else -> throw AirPlayFailure(AirPlayErrors.forStatus(if (rcs.ok) 500 else rcs.status, "SETUP stream"))
            }
        }
    }

    /**
     * The keys of a screen-mirroring session (doubletake `internal/airplay/mirror.go` `sessionPlist` lines 449-474,
     * commit 3c768321), minus what would borrow an Apple device's identity (its OS build): our random device id as
     * `deviceID` and `macAddress`, timing by NTP on our port (PTP needs UDP 319/320, which an app cannot bind).
     */
    internal fun mirrorKeys(timingPort: Int): Map<String, Any?> = mapOf(
        "deviceID" to SenderIdentity.deviceId,
        "macAddress" to SenderIdentity.deviceId,
        "sessionUUID" to sessionUuid,
        "sourceVersion" to SenderIdentity.SOURCE_VERSION,
        "name" to SenderIdentity.CLIENT_NAME,
        "model" to SenderIdentity.MODEL,
        "isScreenMirroringSession" to true,
        "timingProtocol" to "NTP",
        "timingPort" to timingPort,
    )

    /**
     * The screen-mirroring session's control SETUP (doubletake `controlPlist`, `mirror.go` lines 476-485): the session
     * alone, with `combinedGetInfoWithControlSetup`, before any stream. A receiver that refuses that order (400, 405,
     * 406, 415, 455 or 501, doubletake `setupOrderRejected` lines 524-535) gets the session's keys with the first
     * stream SETUP instead ([mediaFirst]). Its answer: the event port, the receiver's timing port (probed at once),
     * `skipRecord`, and its display.
     *
     * In the control-first order, RECORD follows at once, before the stream SETUPs: doubletake does so for receivers on
     * Apple's receiver kit (`compatibility.go` line 84 `recordBeforeMediaSetup`, `mirror.go` lines 1150-1163), whose
     * media session processes packets only after RECORD. A RECORD refused there (455 among others) is deferred until
     * after the data connection, as in the media-first order ([recordOnce]).
     */
    private suspend fun setUpMirror() {
        val t = withContext(Dispatchers.IO) { TimingResponder(sockets.datagram(control.localAddress), MirrorClock::timingNow, control.remoteAddress).also { timing = it }.start() }
        val r = control.plist(
            "SETUP", null,
            mirrorKeys(t.port) + mapOf("updateSessionRequest" to false, "combinedGetInfoWithControlSetup" to true),
        )
        when {
            r.ok -> {
                val seen = streamAnswer(r.plistDict())
                log.line(CastJournal.Step.Connect, CastJournal.Outcome.Ok, "live screen: control SETUP 200$seen")
                startFeedback()
                if (!skipRecord) {
                    val status = record()
                    recordNote = if (recordSent) "$status before the streams" else null
                    if (!recordSent) log.line(CastJournal.Step.Connect, CastJournal.Outcome.Started, "live screen: RECORD $status before the streams, deferred")
                }
            }
            r.status in SETUP_ORDER_REJECTED -> {
                mediaFirst = true
                log.line(CastJournal.Step.Connect, CastJournal.Outcome.Started, "live screen: control SETUP ${r.status}, the session goes with the first stream")
            }
            else -> {
                val remember = LiveScreen.refusal(r.status)
                log.line(
                    CastJournal.Step.Connect, CastJournal.Outcome.Failed,
                    "live screen: control SETUP ${r.status}" + if (remember) "" else " (not a refusal: this attempt only)",
                )
                throw LiveScreenRefused(AirPlayErrors.forStatus(r.status, "SETUP mirroring session"), remember)
            }
        }
    }

    /**
     * Reads what a SETUP answer of the mirroring session sets up: connects the event channel and probes the timing
     * port the first time they appear, keeps `skipRecord`. What it saw, for the journal (« · eventPort 1234… »).
     */
    internal suspend fun streamAnswer(d: Map<String, Any?>?): String {
        if (d == null) return ""
        val parts = ArrayList<String>()
        (d["eventPort"] as? Number)?.toInt()?.takeIf { it in 1..65535 }?.let { port ->
            parts += "eventPort $port"
            val key = shared
            if (events == null && key != null) events = connectEvents(port, key, local, sockets)
        }
        (d["timingPort"] as? Number)?.toInt()?.takeIf { it > 0 }?.let { port ->
            parts += "timingPort $port"
            timing?.probe(target.host, port)
        }
        if (d["skipRecord"] == true) { skipRecord = true; parts += "skipRecord" }
        val info = d["info"] as? Map<*, *>
        ((info?.get("supportedFormats") as? Map<*, *>)?.get("screenStream") as? Number)?.toLong()?.let {
            screenAudioFormats = it
            parts += "screenStream formats 0x${java.lang.Long.toHexString(it)}"
        }
        (info?.get("initialVolume") as? Number)?.toDouble()?.let {
            initialVolume = it
            parts += "initialVolume $it dB"
        }
        ScreenDisplay.of(info)?.let { disp ->
            display = disp
            disp.describe().takeIf { it.isNotEmpty() }?.let { parts += it }
        }
        return parts.joinToString("") { " · $it" }
    }

    /** A TCP connection to the receiver's [port] (the live screen's data connection), through the Wi-Fi. */
    internal suspend fun connectData(port: Int): Socket = connectIo {
        sockets.connect(target.host, port, local, CONNECT_TIMEOUT_MS).apply {
            runCatching { sendBufferSize = 64 * 1024 }
        }
    }

    /** A UDP socket of this session (the live screen's sound), on the phone's address and the receiver's network. */
    internal fun datagram(): DatagramSocket = sockets.datagram(control.localAddress)

    /**
     * RECORD on the session once the data connection is open, unless the receiver said `skipRecord` or it already went
     * after the control SETUP ([setUpMirror]): the media-first order, or a RECORD deferred there. What it gave, for
     * the journal; [recordSent] says whether it was accepted.
     */
    internal suspend fun recordOnce(): String {
        if (skipRecord) return "skipped"
        recordNote?.let { return it }
        val status = record().toString()
        recordNote = status
        return status
    }

    /** The last RECORD's status (null: none sent yet). */
    @Volatile internal var recordStatus: Int? = null
        private set

    /** RECORD with the session's id (doubletake `recordSession`, `mirror.go` lines 899-925): its status. */
    private suspend fun record(): Int {
        val r = control.request(
            "RECORD",
            headers = listOf("Range" to "npt=0-", "RTP-Info" to "seq=0;rtptime=0", "Session" to sessionUuid),
        )
        if (r.ok) recordSent = true
        recordStatus = r.status
        return r.status
    }

    private suspend fun connectEvents(port: Int, shared: ByteArray, local: InetAddress?, sockets: SocketFactory): EventChannel {
        // The receiver may open the port a moment after answering (pyatv retries 5 times, 1 s apart).
        var last: IOException? = null
        repeat(5) { i ->
            if (i > 0) delay(1000)
            try {
                val s = connectIo { sockets.connect(target.host, port, local, CONNECT_TIMEOUT_MS) }
                return EventChannel(
                    s, HapCipher.events(shared),
                    onRequest = { req -> PlaybackParser.command(req.body)?.let { c -> listener?.onCommand(c) } },
                    onClosed = { e -> ended(e) },
                ).start()
            } catch (e: ConnectException) {
                last = e
            }
        }
        throw AirPlayFailure(AirPlayErrors.forIo(last ?: ConnectException(), "event channel"))
    }

    internal fun startFeedback() {
        if (feedback != null) return
        feedback = scope.launch {
            while (isActive && !closed) {
                delay(FEEDBACK_INTERVAL_MS)
                if (closed) break
                try {
                    val r = control.request("POST", "/feedback")
                    lastFeedback = r.status
                    feedbacks++
                } catch (e: IOException) {
                    ended(e)
                    return@launch
                }
            }
        }
    }

    /** The receiver closed the session or the link failed: what [ended] does, for the live screen's data connection. */
    internal fun lost(e: IOException?) = ended(e)

    /** Reads `/playback-info` (the `/play` modes). */
    suspend fun playbackInfo(): RtspResponse = http("GET", "/playback-info")

    /**
     * Only a clean end (no error, or the end of the stream) is the receiver hanging up. A reset or an aborted
     * connection (`SocketException` after a roam or a short Wi-Fi drop) is a lost link: the core reconnects.
     */
    private fun ended(e: IOException?) {
        if (closed) return
        closed = true
        val error = if (e == null || e is EOFException) null else AirPlayErrors.forIo(e, "link")
        listener?.onEnded(error == null, error)
        release()
    }

    private fun release() {
        feedback?.cancel()
        events?.close()
        timing?.close()
        control.close()
    }

    /**
     * Stops what plays (`POST /stop`, or the queue's `stop`), once, within [TEARDOWN_STEP_MS]. Returns what the
     * receiver answered (« 200 », « timeout »…), null when there was nothing to stop.
     */
    suspend fun stopPlayback(): String? {
        if (!played || stopSent || control.closed) return null
        stopSent = true
        return withContext(NonCancellable) {
            bounded {
                if (mode == AirPlayMode.Queue && streamId != null) command(mapOf("type" to "stop"), abortOnCancel = true)
                else http("POST", "/stop", abortOnCancel = true)
            }
        }
    }

    /**
     * Ends the session and closes every socket, in at most about 2 × [TEARDOWN_STEP_MS] whatever the receiver does:
     * `POST /stop` when something played (pyatv relies on TEARDOWN alone, but a third-party receiver may keep its
     * player and its session until its own timeout), TEARDOWN, then the event, timing and control connections. A
     * request that does not answer in time closes the connection (a blocking read does not see cancellation). The
     * outcome goes to the technical journal. A new session with the same receiver waits for this ([Teardowns]).
     */
    suspend fun close() {
        if (closed) { release(); return }
        closed = true
        val done = Teardowns.begin(target.memoryKey)
        try {
            withContext(NonCancellable) {
                val t0 = System.nanoTime()
                val parts = ArrayList<String>(2)
                stopPlayback()?.let { parts += "stop $it" }
                if (mode != AirPlayMode.PlayPlain) parts += "TEARDOWN " + bounded { control.request("TEARDOWN", abortOnCancel = true) }
                release()
                val ms = (System.nanoTime() - t0) / 1_000_000
                log.line(CastJournal.Step.Link, CastJournal.Outcome.Ended, "teardown: ${parts.joinToString().ifEmpty { "sockets closed" }} ($ms ms)")
            }
        } finally {
            Teardowns.end(target.memoryKey, done)
        }
    }

    /** Runs one teardown request within [TEARDOWN_STEP_MS]: its status, « timeout », or the I/O error's name. */
    private suspend fun bounded(request: suspend () -> RtspResponse): String {
        if (control.closed) return "skipped (closed)"
        val t0 = System.nanoTime()
        return try {
            withTimeoutOrNull(TEARDOWN_STEP_MS) { request() }?.status?.toString() ?: "timeout"
        } catch (e: IOException) {
            // The deadline closed the connection under the read: that is the timeout.
            if ((System.nanoTime() - t0) / 1_000_000 >= TEARDOWN_STEP_MS) "timeout" else e.javaClass.simpleName
        } catch (e: IllegalStateException) {
            "skipped"
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 5000
        /** Each teardown request (`/stop`, TEARDOWN) gets this long, then the connection is closed. */
        const val TEARDOWN_STEP_MS = 1500L
        /** How long a new session waits for the previous one with the same receiver to finish closing. */
        const val TEARDOWN_WAIT_MS = 4000L
        /** Pair-verify is two quick messages: a receiver silent this long is busy, not slow. */
        const val VERIFY_TIMEOUT_MS = 5000
        /** The pause before the one retry of a pair-verify that timed out, was reset or was answered « later ». */
        const val VERIFY_RETRY_DELAY_MS = 1500L
        const val READ_TIMEOUT_MS = 10_000
        const val VERIFY_ATTEMPTS = 2
        const val FEEDBACK_INTERVAL_MS = 2000L
        const val MAX_PIN_ATTEMPTS = 5
        const val REMOTE_CONTROL_STREAM = 130
        const val VIDEO_CLIENT_TYPE_UUID = "A6B27562-B43A-4F2D-B75F-82391E250194"
        /** Statuses that refuse a SETUP's order or shape rather than the sender (doubletake `setupOrderRejected`). */
        val SETUP_ORDER_REJECTED = setOf(400, 405, 406, 415, 455, 501)

        /**
         * Connects, pairs and sets the session up. [onFound] is called once the receiver answered (« TV trouvée »).
         * [mirror]: a screen-mirroring session for the live screen ([LiveScreen]) instead of one for the screen's HLS stream by URL.
         * Throws [AirPlayFailure]; cancellation propagates (sockets are closed).
         */
        suspend fun open(
            target: AirPlayTarget,
            pins: PinSource,
            scope: CoroutineScope,
            local: InetAddress? = null,
            sockets: SocketFactory = SocketFactory.Default,
            onFound: () -> Unit = {},
            log: AirPlayLog = AirPlayLog.None,
            mirror: Boolean = false,
            reconnecting: Boolean = false,
        ): AirPlaySession {
            if (target.homeOnly) throw AirPlayFailure(CastError.Refused("home only (acl=1)"))
            val mode = when {
                mirror && target.liveScreen -> AirPlayMode.Queue
                target.hapPairing && target.playQueue -> AirPlayMode.Queue
                target.hapPairing && target.playV1 -> AirPlayMode.PlayEncrypted
                target.playV1 -> AirPlayMode.PlayPlain
                else -> throw AirPlayFailure(CastError.NotSupported("no video by URL"))
            }
            if (target.passwordRequired && mode != AirPlayMode.PlayPlain) throw AirPlayFailure(CastError.NotSupported("password"))
            // A TV that shows a code pairs with HAP: a receiver that says so but offers only AirPlay 1 in clear (no
            // pairing at all) is not taken at its word. The mDNS record is unauthenticated, and going on would send the
            // screen in clear, with no code, to whoever announced it.
            if (mode == AirPlayMode.PlayPlain && target.needsPin) {
                throw AirPlayFailure(CastError.PairingFailed("the TV asks for a code but offers no pairing (AirPlay 1 in clear)"))
            }
            // The previous session with this receiver may still be closing (Stop, then a new cast right away).
            val t0 = System.nanoTime()
            if (Teardowns.await(target.memoryKey, TEARDOWN_WAIT_MS)) {
                log.line(CastJournal.Step.Connect, CastJournal.Outcome.Started, "waited ${(System.nanoTime() - t0) / 1_000_000} ms for the previous session's teardown")
            }
            val connector = Connector(target, local, sockets)
            if (mode == AirPlayMode.PlayPlain) {
                val ch = connector.connect()
                onFound()
                return AirPlaySession(target, ch, mode, scope, log)
            }
            val (ch, shared) = Pairer(target, connector, pins, onFound, log, reconnecting).pair()
            ch.encrypt(HapCipher.control(shared))
            val session = AirPlaySession(target, ch, mode, scope, log, mirror = mirror && target.liveScreen)
            try {
                session.setUp(shared, local, sockets)
            } catch (t: Throwable) {
                withContext(NonCancellable) { session.release() }
                throw when (t) {
                    is AirPlayFailure -> t
                    is IOException -> AirPlayFailure(AirPlayErrors.forIo(t, "setup"))
                    else -> t
                }
            }
            return session
        }
    }

    private class Connector(val target: AirPlayTarget, val local: InetAddress?, val sockets: SocketFactory) {
        /** The control connection; one that connects just as the caller is cancelled is closed, not left open. */
        suspend fun connect(): ControlChannel {
            val s = try {
                connectIo { sockets.connect(target.host, target.port, local, CONNECT_TIMEOUT_MS) }
            } catch (e: IOException) {
                throw AirPlayFailure(AirPlayErrors.forIo(e, "connect"))
            }
            return try {
                ControlChannel(s)
            } catch (e: IOException) {
                runCatching { s.close() }
                throw AirPlayFailure(AirPlayErrors.forIo(e, "connect"))
            }
        }
    }

    private class Pairer(
        val target: AirPlayTarget,
        val connector: Connector,
        val pins: PinSource,
        val onFound: () -> Unit,
        val log: AirPlayLog,
        /** A cast's reconnection ([com.allcast.cast.CastContext.reconnecting]), not a cast the user starts. */
        val reconnecting: Boolean = false,
    ) {
        private val identity = PairingMemory.identity
        private var found = false

        private suspend fun connect(): ControlChannel = connector.connect().also { if (!found) { found = true; onFound() } }

        private fun exchange(ch: ControlChannel) = PairExchange { path, body, hkp ->
            ch.request(
                "POST", path, body, ControlChannel.OCTET_STREAM,
                listOf("X-Apple-HKP" to hkp.toString(), "Connection" to "keep-alive"), RtspRequest.HTTP_1_1,
            )
        }

        /**
         * A channel ready for encryption, and the shared secret its keys come from. A TV paired by code earlier in this
         * run is never downgraded to a transient pairing (its fixed code authenticates nobody), even once its key is
         * forgotten ([PairingMemory.pairedByCode]): when it forgot us, a new code is asked.
         */
        suspend fun pair(): Pair<ControlChannel, ByteArray> {
            val known = PairingMemory[target.memoryKey]
            known?.let { acc -> verifyKnown(acc)?.let { return it } }
            if (known == null && !PairingMemory.pairedByCode(target.memoryKey) && !target.needsPin && target.transientPairing) {
                val ch = connect()
                try {
                    return ch to PairSetup(identity, exchange(ch)).transient()
                } catch (e: PairingException) {
                    ch.close() // 470, or the TV wants its code: go on with the code.
                } catch (e: IOException) {
                    ch.close()
                } catch (t: Throwable) {
                    // Cancelled (Stop, the page left): a one-sender TV would hold this connection against the next cast.
                    ch.close()
                    throw t
                }
            }
            val accessory = pinSetup()
            val ch = connect()
            try {
                return ch to PairVerify(identity, exchange(ch)).verify(accessory)
            } catch (e: PairingException) {
                ch.close()
                PairingMemory.forget(target.memoryKey)
                throw AirPlayFailure(AirPlayErrors.forPairing(e))
            } catch (e: IOException) {
                ch.close()
                throw AirPlayFailure(AirPlayErrors.forIo(e, "pair-verify"))
            } catch (t: Throwable) {
                ch.close()
                throw t
            }
        }

        /**
         * Pair-verify with the keys of this app run. A timeout, a reset or an answer that only says « later »
         * ([PairingException.temporary]) is retried once on a fresh connection after [VERIFY_RETRY_DELAY_MS]: the
         * receiver may still be busy closing the previous session; the second one fails, the pin kept. Null when the TV
         * says it no longer knows us (another TLV error or HTTP status: then a new code is needed). A receiver whose
         * answer does not verify against the key pinned for it (another accessory id, a bad signature) is not the TV
         * paired: on a [reconnecting] cast, [CastError.ReceiverChanged], the pin kept, no new code and no transient
         * pairing; on a cast the user starts (a TV reset or re-keyed since), null too: a new code is asked, which only
         * the TV in front of the user shows. A malformed answer fails, the pin kept.
         */
        private suspend fun verifyKnown(acc: AccessoryKeys): Pair<ControlChannel, ByteArray>? {
            var attempt = 1
            // Waits for the next attempt after [e]; fails with [error] when there is none left.
            suspend fun again(e: Exception, error: CastError) {
                if (attempt >= VERIFY_ATTEMPTS) throw AirPlayFailure(error)
                log.line(
                    CastJournal.Step.Connect, CastJournal.Outcome.Failed,
                    "pair-verify: ${e.javaClass.simpleName} ${e.message ?: ""}; again in ${VERIFY_RETRY_DELAY_MS} ms",
                )
                attempt++
                delay(VERIFY_RETRY_DELAY_MS)
            }
            while (true) {
                val ch = connect()
                ch.readTimeoutMs = VERIFY_TIMEOUT_MS
                try {
                    val shared = PairVerify(identity, exchange(ch)).verify(acc)
                    ch.readTimeoutMs = READ_TIMEOUT_MS
                    return ch to shared
                } catch (e: PairingException) {
                    ch.close()
                    if (e.temporary) {
                        again(e, AirPlayErrors.forPairing(e))
                        continue
                    }
                    when (e) {
                        // The TV forgot us (reset, too many controllers) or refuses: a new code is needed.
                        is PairingException.NotPaired, is PairingException.Refused, is PairingException.Status -> {
                            PairingMemory.forget(target.memoryKey)
                            return null
                        }
                        is PairingException.IdentityChanged -> {
                            if (!reconnecting) {
                                log.line(CastJournal.Step.Connect, CastJournal.Outcome.Failed, "pair-verify: ${e.message}: another key than in this run, a new code")
                                PairingMemory.forget(target.memoryKey)
                                return null
                            }
                            log.line(CastJournal.Step.Connect, CastJournal.Outcome.Failed, "pair-verify: ${e.message}: not the TV paired in this run")
                            throw AirPlayFailure(AirPlayErrors.forPairing(e))
                        }
                        else -> throw AirPlayFailure(AirPlayErrors.forPairing(e))
                    }
                } catch (e: IOException) {
                    ch.close()
                    again(e, AirPlayErrors.forIo(e, "pair-verify"))
                } catch (t: Throwable) {
                    // Cancelled: the connection is not left open on the TV.
                    ch.close()
                    throw t
                }
            }
        }

        private suspend fun pinSetup(): AccessoryKeys {
            var attempt = 1
            while (true) {
                var ch = connect()
                try {
                    PairSetup(identity, exchange(ch)).pinStart()
                    val pin = pins.pin(attempt) ?: throw AirPlayFailure(CastError.PairingCancelled)
                    val first = PairSetup(identity, exchange(ch))
                    val keys = try {
                        first.setup(pin)
                    } catch (e: IOException) {
                        // The TV may drop an idle connection while the code is typed: once more, same code, but only
                        // when the code was not tried yet (no SRP proof sent): else a fake TV would get two guesses.
                        if (first.proofSent) throw e
                        ch.close()
                        ch = connect()
                        PairSetup(identity, exchange(ch)).setup(pin)
                    }
                    PairingMemory[target.memoryKey] = keys
                    PairingMemory.markPairedByCode(target.memoryKey)
                    return keys
                } catch (e: PairingException.WrongPin) {
                    if (++attempt > MAX_PIN_ATTEMPTS) throw AirPlayFailure(CastError.PairingFailed("too many wrong codes", CastError.Why.WrongCodes))
                } catch (e: PairingException) {
                    throw AirPlayFailure(AirPlayErrors.forPairing(e))
                } catch (e: IOException) {
                    throw AirPlayFailure(AirPlayErrors.forIo(e, "pair-setup"))
                } finally {
                    ch.close()
                }
            }
        }
    }
}
