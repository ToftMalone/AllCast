package com.allcast.protocol.airplay

import com.allcast.cast.CastError
import com.allcast.discovery.AirPlayTxt
import com.allcast.model.Endpoint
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
import java.net.InetAddress
import java.net.SocketException
import java.util.UUID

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
) {
    fun feature(n: Int) = features and (1L shl n) != 0L

    /** AirPlay 1 video (`/play`), bit 0. */
    val playV1: Boolean get() = feature(0)
    val photo: Boolean get() = feature(1)
    val hls: Boolean get() = feature(4)

    /** HomeKit-style pairing and encryption: bits 38 (CoreUtils), 43 (system pairing), 46 (HomeKit), 48 (transient). */
    val hapPairing: Boolean get() = feature(38) || feature(43) || feature(46) || feature(48)

    /** Transient pairing may be accepted (pyatv `extract_credentials`: bit 43 or 48). */
    val transientPairing: Boolean get() = feature(43) || feature(48)

    /** The play queue (bit 33 SupportsAirPlayVideoPlayQueue, bit 49 SupportsAirPlayVideoV2), or an AirPlay 2 TV with no `/play`. */
    val playQueue: Boolean get() = feature(33) || feature(49) || (hapPairing && !playV1)

    /** The TV shows a code: PIN required (0x8) or one-time pairing (0x200). */
    val needsPin: Boolean get() = flags and 0x8L != 0L || flags and 0x200L != 0L

    companion object {
        fun from(deviceKey: String, e: Endpoint): AirPlayTarget {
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
            ).let { if (e.needsPin && !it.needsPin) it.copy(flags = it.flags or 0x200L) else it }
        }
    }
}

/** A failure on the way, already in the seam's terms. */
class AirPlayFailure(val error: CastError) : Exception(error.toString())

/** How media is sent to this receiver. */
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
) {
    var mode: AirPlayMode = mode
        private set

    private var timing: TimingResponder? = null
    private var events: EventChannel? = null
    private var feedback: Job? = null
    var streamId: Long? = null
        private set
    @Volatile private var closed = false
    @Volatile var listener: SessionListener? = null

    /** `X-Apple-Session-ID` of the `/play` requests. */
    val playSessionId: String = UUID.randomUUID().toString().uppercase()

    /** A play-queue command (`POST /command`, `params.data` = the command as a binary plist). */
    suspend fun command(cmd: Map<String, Any?>): RtspResponse {
        val id = streamId ?: throw IllegalStateException("no remote-control stream")
        return control.plist(
            "POST", "/command", mapOf("params" to mapOf("data" to Plist.encodeBinary(cmd))),
            headers = listOf("X-Apple-StreamID" to id.toString()),
        )
    }

    /** HTTP/1.1 requests of the `/play` family, with the session id. */
    suspend fun http(method: String, uri: String, body: ByteArray = ByteArray(0), contentType: String? = null, extra: List<Pair<String, String>> = emptyList()) =
        control.request(method, uri, body, contentType, listOf("X-Apple-Session-ID" to playSessionId) + extra, RtspRequest.HTTP_1_1)

    /** Requests of the `/rate`, `/scrub`, `/setProperty` family: RTSP inside an AirPlay 2 session, HTTP otherwise. */
    suspend fun control(method: String, uri: String, body: ByteArray = ByteArray(0), contentType: String? = null): RtspResponse =
        if (mode == AirPlayMode.PlayPlain) http(method, uri, body, contentType)
        else control.request(method, uri, body, contentType)

    private suspend fun setUp(shared: ByteArray, local: InetAddress?, sockets: SocketFactory) {
        val t = withContext(Dispatchers.IO) { TimingResponder(control.localAddress).start() }
        timing = t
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
        val eventPort = (setup.plistDict()?.get("eventPort") as? Number)?.toInt() ?: 0
        if (eventPort > 0) events = connectEvents(eventPort, shared, local, sockets)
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

    private suspend fun connectEvents(port: Int, shared: ByteArray, local: InetAddress?, sockets: SocketFactory): EventChannel {
        // The receiver may open the port a moment after answering (pyatv retries 5 times, 1 s apart).
        var last: IOException? = null
        repeat(5) { i ->
            if (i > 0) delay(1000)
            try {
                val s = withContext(Dispatchers.IO) { sockets.connect(target.host, port, local, CONNECT_TIMEOUT_MS) }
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

    private fun startFeedback() {
        feedback = scope.launch {
            while (isActive && !closed) {
                delay(FEEDBACK_INTERVAL_MS)
                try {
                    control.request("POST", "/feedback")
                } catch (e: IOException) {
                    ended(e)
                    return@launch
                }
            }
        }
    }

    /** Reads `/playback-info` (the `/play` modes). */
    suspend fun playbackInfo(): RtspResponse = http("GET", "/playback-info")

    private fun ended(e: IOException?) {
        if (closed) return
        closed = true
        val byReceiver = e == null || e is EOFException || e is SocketException
        listener?.onEnded(byReceiver, if (byReceiver) null else AirPlayErrors.forIo(e!!, "link"))
        release()
    }

    private fun release() {
        feedback?.cancel()
        events?.close()
        timing?.close()
        control.close()
    }

    /** Ends the session (TEARDOWN when it is still up) and closes every socket. Playback stops on the TV. */
    suspend fun close() {
        if (closed) { release(); return }
        closed = true
        feedback?.cancel()
        withContext(NonCancellable) {
            if (mode != AirPlayMode.PlayPlain) withTimeoutOrNull(2000) { runCatching { control.request("TEARDOWN") } }
            release()
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 5000
        const val FEEDBACK_INTERVAL_MS = 2000L
        const val MAX_PIN_ATTEMPTS = 5
        const val REMOTE_CONTROL_STREAM = 130
        const val VIDEO_CLIENT_TYPE_UUID = "A6B27562-B43A-4F2D-B75F-82391E250194"

        /**
         * Connects, pairs and sets the session up. [onFound] is called once the receiver answered (« TV trouvée »).
         * Throws [AirPlayFailure]; cancellation propagates (sockets are closed).
         */
        suspend fun open(
            target: AirPlayTarget,
            pins: PinSource,
            scope: CoroutineScope,
            local: InetAddress? = null,
            sockets: SocketFactory = SocketFactory.Default,
            onFound: () -> Unit = {},
        ): AirPlaySession {
            if (target.homeOnly) throw AirPlayFailure(CastError.Refused("home only (acl=1)"))
            val mode = when {
                target.hapPairing && target.playQueue -> AirPlayMode.Queue
                target.hapPairing && target.playV1 -> AirPlayMode.PlayEncrypted
                target.playV1 -> AirPlayMode.PlayPlain
                else -> throw AirPlayFailure(CastError.NotSupported("no video by URL"))
            }
            val connector = Connector(target, local, sockets)
            if (mode == AirPlayMode.PlayPlain) {
                val ch = connector.connect()
                onFound()
                return AirPlaySession(target, ch, mode, scope)
            }
            if (target.passwordRequired) throw AirPlayFailure(CastError.NotSupported("password"))
            val (ch, shared) = Pairer(target, connector, pins, onFound).pair()
            ch.encrypt(HapCipher.control(shared))
            val session = AirPlaySession(target, ch, mode, scope)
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
        suspend fun connect(): ControlChannel = try {
            withContext(Dispatchers.IO) { ControlChannel(sockets.connect(target.host, target.port, local, CONNECT_TIMEOUT_MS)) }
        } catch (e: IOException) {
            throw AirPlayFailure(AirPlayErrors.forIo(e, "connect"))
        }
    }

    private class Pairer(val target: AirPlayTarget, val connector: Connector, val pins: PinSource, val onFound: () -> Unit) {
        private val identity = PairingMemory.identity
        private var found = false

        private suspend fun connect(): ControlChannel = connector.connect().also { if (!found) { found = true; onFound() } }

        private fun exchange(ch: ControlChannel) = PairExchange { path, body, hkp ->
            ch.request(
                "POST", path, body, ControlChannel.OCTET_STREAM,
                listOf("X-Apple-HKP" to hkp.toString(), "Connection" to "keep-alive"), RtspRequest.HTTP_1_1,
            )
        }

        /** A channel ready for encryption, and the shared secret its keys come from. */
        suspend fun pair(): Pair<ControlChannel, ByteArray> {
            PairingMemory[target.memoryKey]?.let { acc ->
                val ch = connect()
                try {
                    return ch to PairVerify(identity, exchange(ch)).verify(acc)
                } catch (e: PairingException) {
                    // The TV forgot us (reset, too many controllers) or refuses: a new code is needed.
                    PairingMemory.forget(target.memoryKey)
                    ch.close()
                } catch (e: IOException) {
                    ch.close()
                    throw AirPlayFailure(AirPlayErrors.forIo(e, "pair-verify"))
                }
            }
            if (!target.needsPin && target.transientPairing) {
                val ch = connect()
                try {
                    return ch to PairSetup(identity, exchange(ch)).transient()
                } catch (e: PairingException) {
                    ch.close() // 470, or the TV wants its code: go on with the code.
                } catch (e: IOException) {
                    ch.close()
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
            }
        }

        private suspend fun pinSetup(): AccessoryKeys {
            var attempt = 1
            while (true) {
                var ch = connect()
                try {
                    PairSetup(identity, exchange(ch)).pinStart()
                    val pin = pins.pin(attempt) ?: throw AirPlayFailure(CastError.PairingCancelled)
                    val keys = try {
                        PairSetup(identity, exchange(ch)).setup(pin)
                    } catch (e: IOException) {
                        // The TV may drop an idle connection while the code is typed: once more, same code.
                        ch.close()
                        ch = connect()
                        PairSetup(identity, exchange(ch)).setup(pin)
                    }
                    PairingMemory[target.memoryKey] = keys
                    return keys
                } catch (e: PairingException.WrongPin) {
                    if (++attempt > MAX_PIN_ATTEMPTS) throw AirPlayFailure(CastError.PairingFailed("too many wrong codes"))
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
