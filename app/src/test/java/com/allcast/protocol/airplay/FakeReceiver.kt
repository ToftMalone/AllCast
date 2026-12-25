package com.allcast.protocol.airplay

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * An AirPlay 2 receiver on localhost, enough of one for the sender's whole path: `/pair-pin-start`, `/pair-setup`,
 * `/pair-verify`, then the HAP-encrypted control connection (SETUP with an event port, RECORD, the type-130 stream,
 * `POST /command`, `/feedback`, `SET_PARAMETER`, `/play`, `/rate`, `/playback-info`, TEARDOWN) and the
 * encrypted event channel, where it reports playback as receivers do.
 */
class FakeReceiver(val acc: FakeAccessory = FakeAccessory()) : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    /** `METHOD uri` of every request, in order, all connections. */
    val requests = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<Pair<String, ByteArray>>()
    val headers = CopyOnWriteArrayList<Pair<String, Headers>>()
    /** What the receiver's player fetched from the `/play` URL (the playlist text), when [fetchOnPlay]. */
    val fetched = CopyOnWriteArrayList<String>()
    val commands = CopyOnWriteArrayList<Map<String, Any?>>()
    val eventReplies = CopyOnWriteArrayList<Int>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val events = Executors.newSingleThreadExecutor()
    @Volatile private var eventStream: MessageStream? = null
    @Volatile var rate = 0.0
    @Volatile private var closed = false
    @Volatile private var acceptor: Thread? = null

    /** Answer to the type-130 SETUP (a receiver without the play queue says 404 or 501). */
    @Volatile var streamSetupStatus = 200
    /** Status of a transient M1 (470: Connection Authorization Required). */
    @Volatile var transientStatus = 200
    /** The next this many pair-verify M1 are answered by closing the connection (a TV still busy with a session). */
    @Volatile var resetVerifies = 0
    /**
     * The next this many pair-verify M1 are answered with [refusedVerifyStatus] and, unless 0, the TLV error
     * [refusedVerifyError], as a busy TV may.
     */
    @Volatile var refusedVerifies = 0
    @Volatile var refusedVerifyStatus = 503
    @Volatile var refusedVerifyError = 0
    /**
     * The next this many pair-setup messages in state [resetSetupState] (1: M1, before the code is tried; 3: M3, the
     * SRP proof made with the code) are answered by closing the connection.
     */
    @Volatile var resetSetups = 0
    @Volatile var resetSetupState = 3
    /** TEARDOWN gets no answer (a receiver that hangs). */
    @Volatile var silentTeardown = false
    /** On `/play`, fetch its Content-Location as a TV's player does. */
    @Volatile var fetchOnPlay = false
    /**
     * Answers a play-queue item with `unhandledURLRequest` for its URL and fetches nothing (the Philips 55OLED760's
     * receiver, journal of 2026-12).
     */
    @Volatile var unhandledOnInsert = false
    /** How many times the queue's `unhandledURLRequest` is sent (the receiver gets no answer and may resend it). */
    @Volatile var unhandledSends = 1
    /** Sends the queue's `unhandledURLRequest` once more right after `/play` is answered (a late repeat). */
    @Volatile var unhandledLateOnPlay = false
    /** The queue's request as `{type: unhandledURL}` alone, no `request` dictionary (the Philips' layout is unknown). */
    @Volatile var unhandledBare = false
    /** Answers `/play` the same way, with a request of its own, once `/play` is answered. */
    @Volatile var unhandledOnPlay = false
    /** The position the play queue reports (`playbackInfo`, `setRate`); null: none (a queue that only loads). */
    @Volatile var queuePosition: Double? = 7.0
    /** Reports [stopped] for the queue's `stop`: at once (before `/play` is answered), and again a moment after it. */
    @Volatile var reportsQueueStop = false
    /** The play queue's `playbackState` once it stopped, whoever asked for it. */
    val stopped: Map<String, Any?> = mapOf("type" to "playbackState", "name" to "stopped", "params" to mapOf("playbackState" to "stopped"))
    /** The status `/play` gets (a TV without `/play` says 404). */
    @Volatile var playStatus = 200
    /** Status of a screen-mirroring session's control SETUP (455: wants the media-first order; 403: refused). */
    @Volatile var mirrorSetupStatus = 200
    /** Status of the screen audio stream's SETUP (type 96). */
    @Volatile var audioSetupStatus = 200
    /** Refuses (400) the audio stream SETUP in this layout only (`streamConnections` or `controlPort`). */
    @Volatile var refuseAudioLayout: String? = null
    /** The `info` dictionary of the mirroring session's control SETUP answer (`combinedGetInfoWithControlSetup`). */
    @Volatile var controlInfo: Map<String, Any?>? = null
    /** The answer to `GET_PARAMETER volume` (text/parameters); null: 404. */
    @Volatile var volumeAnswer: String? = "volume: -11.500000\r\n"
    /** Duplicates of sound packets already received (the sender's redundant copies), dropped as a receiver does. */
    @Volatile var soundDuplicates = 0
    /** Status of the screen stream's SETUP (type 110). */
    @Volatile var screenSetupStatus = 200
    /** How long the screen stream's SETUP takes to answer (a stop can come meanwhile). */
    @Volatile var screenSetupDelayMs = 0L
    /** Whether the timing port asks the sender's clock (false: a receiver that does not use our NTP timing). */
    @Volatile var asksClock = true
    /** Closes the screen's data connection after this many pictures (0: never), as a receiver that dislikes them. */
    @Volatile var closeScreenAfter = 0
    /** Closes the screen's data connection on an HEVC codec packet, as a receiver that cannot decode HEVC. */
    @Volatile var refuseHevcScreen = false
    /** The screen-mirroring session SETUP bodies (`isScreenMirroringSession`). */
    val mirrorSessions = CopyOnWriteArrayList<Map<String, Any?>>()
    /** Stream descriptors of every stream SETUP, in order. */
    val streamSetups = CopyOnWriteArrayList<Map<String, Any?>>()
    /** The screen's codec packets: picture size from the header, SPS and PPS from the `avcC`. */
    val screenCodecs = CopyOnWriteArrayList<ScreenCodec>()
    /** The screen's pictures, decrypted. */
    val screenPictures = CopyOnWriteArrayList<ScreenPicture>()
    /** What went wrong on the data connection (a picture that does not decrypt, a malformed one). */
    val screenErrors = CopyOnWriteArrayList<String>()
    @Volatile var screenHeartbeats = 0
    /** Timing answers the sender gave to our requests, and the sender's own probes. */
    @Volatile var timingAnswers = 0
    @Volatile var timingProbes = 0

    /** The sound's packets, decrypted: RTP fields, the ALAC frame's samples (interleaved, left then right). */
    data class SoundPacket(val seq: Int, val rtp: Long, val samples: ShortArray, val resent: Boolean)
    /** The sound's sync packets: the first flag, the timestamp less the latency, the NTP time, the timestamp. */
    data class SoundSync(val first: Boolean, val rtpLessLatency: Long, val ntp: Long, val rtp: Long)
    val soundPackets = CopyOnWriteArrayList<SoundPacket>()
    val soundSyncs = CopyOnWriteArrayList<SoundSync>()
    /** What went wrong with the sound (a packet that does not decrypt, a malformed frame). */
    val soundErrors = CopyOnWriteArrayList<String>()
    /** Resend answers that said the packet is no longer kept: their sequence numbers. */
    val soundExpired = CopyOnWriteArrayList<Int>()
    /** Drops the sound packet with this sequence number and asks the sender for it again (0: none). */
    @Volatile var dropSoundSeq = 0
    /** Asks also for this sequence number, which the sender no longer keeps (0: none). */
    @Volatile var askExpiredSeq = 0

    data class ScreenCodec(
        val width: Float, val height: Float, val sps: ByteArray, val pps: ByteArray, val ntp: Long,
        /** An HEVC codec packet (option 0x1E, an `hvc1` sample entry) with its VPS. */
        val hevc: Boolean = false, val vps: ByteArray? = null,
    )
    data class ScreenPicture(val idr: Boolean, val ntp: Long, val nalTypes: List<Int>)

    /** The `/playback-info` plist. */
    @Volatile var playbackInfo: Map<String, Any?> = mapOf("duration" to 120.0, "position" to 5.0, "readyToPlay" to true)

    fun start(): FakeReceiver {
        acceptor = thread(isDaemon = true, name = "fake-airplay") {
            while (!closed) {
                val s = try { server.accept() } catch (e: IOException) { break }
                sockets += s
                thread(isDaemon = true, name = "fake-airplay-conn") { serve(s) }
            }
        }
        return this
    }

    /** Closes every control connection (the TV's remote stopped the cast, the TV went to standby). */
    fun hangUp() = sockets.forEach { runCatching { it.close() } }

    /**
     * Resets every connection (an RST, not a clean close), as the phone sees a short Wi-Fi drop or a roam: « Connection
     * reset » on the sender's side. [screenOnly]: the live screen's data connection alone.
     */
    fun reset(screenOnly: Boolean = false) = (if (screenOnly) screenSockets else sockets).forEach { s ->
        runCatching { s.setSoLinger(true, 0) }
        runCatching { s.close() }
    }

    private val screenSockets = CopyOnWriteArrayList<Socket>()
    /** The pairing requests (`/pair-setup`, `/pair-verify`) are answered this late. */
    @Volatile var pairDelayMs = 0L
    /** Control connections the sender closed (the receiver read the end of the stream). */
    @Volatile var sendersClosed = 0
    /** The screen stream's SETUP resets every connection instead of answering (a Wi-Fi drop while it starts). */
    @Volatile var resetOnScreenSetup = false
    /** The screen stream's SETUP names a data port nothing listens on. */
    @Volatile var screenDataPortClosed = false
    /** The data port the screen stream's SETUP names instead of a real one (0: a real one). */
    @Volatile var screenDataPort = 0
    /** The event port the session's SETUP names instead of a real one (0: a real one). */
    @Volatile var eventPort = 0
    /** The screen stream's SETUP closes the event connection (the TV drops the whole session), then answers 503. */
    @Volatile var closeEventsOnScreenSetup = false
    @Volatile private var eventSocket: Socket? = null

    private fun serve(s: Socket) {
        val stream = MessageStream(s.getInputStream(), s.getOutputStream())
        try {
            while (true) {
                val req = stream.readRequest()
                requests += "${req.method} ${req.uri}"
                bodies += "${req.method} ${req.uri}" to req.body
                headers += "${req.method} ${req.uri}" to req.headers
                if (req.uri == "/pair-verify" && Tlv8.decode(req.body)[Tlv8.STATE]?.firstOrNull()?.toInt() == 1 && resetVerifies > 0) {
                    resetVerifies--
                    s.setSoLinger(true, 0)
                    s.close()
                    return
                }
                if (req.uri == "/pair-setup" && Tlv8.decode(req.body)[Tlv8.STATE]?.firstOrNull()?.toInt() == resetSetupState && resetSetups > 0) {
                    resetSetups--
                    s.setSoLinger(true, 0)
                    s.close()
                    return
                }
                if (req.method == "TEARDOWN" && silentTeardown) continue
                if (pairDelayMs > 0 && req.uri.startsWith("/pair-")) Thread.sleep(pairDelayMs)
                var encryptAfter: ByteArray? = null
                val (status, body, type) = when {
                    req.uri == "/pair-pin-start" -> { acc.pinStart(); Triple(200, ByteArray(0), null) }
                    req.uri == "/pair-setup" -> {
                        val transient = Tlv8.decode(req.body)[Tlv8.FLAGS] != null
                        if (transient && transientStatus != 200) Triple(transientStatus, ByteArray(0), null)
                        else {
                            val out = acc.pairSetup(req.body)
                            encryptAfter = acc.consumeEstablished()
                            Triple(200, out, "application/octet-stream")
                        }
                    }
                    req.uri == "/pair-verify" && refusedVerifies > 0 -> {
                        refusedVerifies--
                        val error = refusedVerifyError
                        val out = if (error == 0) ByteArray(0) else Tlv8.encode(Tlv8.STATE to Tlv8.byte(2), Tlv8.ERROR to Tlv8.byte(error))
                        Triple(refusedVerifyStatus, out, "application/octet-stream")
                    }
                    req.uri == "/pair-verify" -> {
                        val out = acc.pairVerify(req.body)
                        encryptAfter = acc.consumeEstablished()
                        Triple(200, out, "application/octet-stream")
                    }
                    req.method == "SETUP" -> setup(req, stream)
                    req.method == "RECORD" || req.method == "TEARDOWN" || req.uri == "/feedback" -> Triple(200, ByteArray(0), null)
                    req.method == "SET_PARAMETER" -> Triple(200, ByteArray(0), null)
                    req.method == "GET_PARAMETER" -> volumeAnswer?.let { Triple(200, it.toByteArray(), ControlChannel.TEXT_PARAMETERS) }
                        ?: Triple(404, ByteArray(0), null)
                    req.uri == "/command" -> command(req)
                    req.uri == "/play" && playStatus != 200 -> Triple(playStatus, ByteArray(0), null)
                    req.uri == "/play" -> {
                        rate = 1.0
                        val url = (Plist.decodeOrNull(req.body) as? Map<*, *>)?.get("Content-Location")?.toString()
                        if (unhandledLateOnPlay) queueUnhandled?.let { events.execute { Thread.sleep(100) }; sendEvent(it) }
                        if (unhandledOnPlay) url?.let { events.execute { Thread.sleep(200) }; sendEvent(unhandledUrlRequest(it, id = 2)) }
                        else if (fetchOnPlay) fetchPlayUrl(req.body)
                        if (reportsQueueStop) {
                            Thread.sleep(200) // The report of the queue's stop gets there first.
                            events.execute { Thread.sleep(300) }
                            sendEvent(stopped)
                        }
                        Triple(200, ByteArray(0), null)
                    }
                    req.uri.startsWith("/rate") -> { rate = req.uri.substringAfter("value=").toDouble(); Triple(200, ByteArray(0), null) }
                    req.uri.startsWith("/setProperty") || req.uri.startsWith("/scrub") || req.uri == "/stop" -> Triple(200, ByteArray(0), null)
                    req.uri == "/playback-info" -> Triple(200, Plist.encodeBinary(playbackInfo + ("rate" to rate)), ControlChannel.BPLIST)
                    else -> Triple(404, ByteArray(0), null)
                }
                val h = Headers()
                req.headers["CSeq"]?.let { h.set("CSeq", it) }
                h.set("Server", "AirTunes/870.14.1")
                if (type != null) h.set("Content-Type", type)
                stream.write(RtspCodec.format(RtspResponse(req.protocol, status, if (status == 200) "OK" else "Error", h, body)))
                encryptAfter?.let { shared ->
                    stream.cipher = HapCipher.controlAccessory(shared)
                    lastShared = shared
                }
            }
        } catch (e: IOException) {
            if (e is java.io.EOFException) sendersClosed++
            runCatching { s.close() }
        }
    }

    @Volatile private var lastShared: ByteArray? = null

    private fun fetchPlayUrl(body: ByteArray) {
        val url = (Plist.decodeOrNull(body) as? Map<*, *>)?.get("Content-Location")?.toString() ?: return
        thread(isDaemon = true, name = "fake-airplay-player") {
            runCatching {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.setRequestProperty("User-Agent", "AppleCoreMedia/1.0.0 (fake)")
                try { fetched += String(c.inputStream.readBytes()) } finally { c.disconnect() }
            }
        }
    }

    private fun setup(req: RtspRequest, control: MessageStream): Triple<Int, ByteArray, String?> {
        @Suppress("UNCHECKED_CAST")
        val body = Plist.decode(req.body) as Map<String, Any?>
        val mirror = body["isScreenMirroringSession"] == true
        if (mirror) mirrorSessions += body
        @Suppress("UNCHECKED_CAST")
        val streams = body["streams"] as? List<Map<String, Any?>>
        if (streams == null && mirror && mirrorSetupStatus != 200) return Triple(mirrorSetupStatus, ByteArray(0), null)
        if (streams != null) {
            val desc = streams.first()
            streamSetups += desc
            val answer: Map<String, Any?> = when ((desc["type"] as Number).toInt()) {
                96 -> {
                    if (audioSetupStatus != 200) return Triple(audioSetupStatus, ByteArray(0), null)
                    val layout = if (desc["streamConnections"] != null) "streamConnections" else "controlPort"
                    if (layout == refuseAudioLayout) return Triple(400, ByteArray(0), null)
                    val (dataPort, controlPort) = sound(desc)
                    mapOf("streams" to listOf(mapOf("type" to 96L, "dataPort" to dataPort.toLong(), "controlPort" to controlPort.toLong())))
                }
                110 -> {
                    if (screenSetupDelayMs > 0) Thread.sleep(screenSetupDelayMs)
                    if (resetOnScreenSetup) { reset(); throw IOException("reset by the test") }
                    if (closeEventsOnScreenSetup) {
                        eventSocket?.close()
                        Thread.sleep(300)
                        return Triple(503, ByteArray(0), null)
                    }
                    if (screenSetupStatus != 200) return Triple(screenSetupStatus, ByteArray(0), null)
                    val port = if (screenDataPort != 0) screenDataPort
                    else if (screenDataPortClosed) ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
                    else screen((desc["streamConnectionID"] as Number).toLong())
                    mapOf("streams" to listOf(mapOf("type" to 110L, "dataPort" to port.toLong())))
                }
                else -> {
                    if (streamSetupStatus != 200) return Triple(streamSetupStatus, ByteArray(0), null)
                    mapOf("streams" to listOf(mapOf("streamID" to 6L, "type" to 130L)))
                }
            }
            // A stream SETUP that also carries the mirroring session's keys (media first) creates the session too.
            if (!mirror) return Triple(200, Plist.encodeBinary(answer), ControlChannel.BPLIST)
            val session = Plist.decode(sessionSetupTriple(body).second) as Map<*, *>
            return Triple(200, Plist.encodeBinary(answer + session.mapKeys { it.key.toString() }), ControlChannel.BPLIST)
        }
        return sessionSetupTriple(body)
    }

    private fun sessionSetupTriple(body: Map<String, Any?>): Triple<Int, ByteArray, String?> {
        val mirror = body["isScreenMirroringSession"] == true
        val es = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val shared = lastShared!!
        thread(isDaemon = true, name = "fake-airplay-events") {
            val c = runCatching { es.accept() }.getOrNull() ?: return@thread
            sockets += c
            es.close()
            eventSocket = c
            eventStream = MessageStream(c.getInputStream(), c.getOutputStream()).also { it.cipher = HapCipher.eventsAccessory(shared) }
        }
        val timingPort = if (mirror) timing((body["timingPort"] as? Number)?.toInt() ?: 0) else 0
        val announced = if (eventPort != 0) eventPort.also { es.close() } else es.localPort
        val answer = mapOf("eventPort" to announced.toLong(), "timingPort" to timingPort.toLong()) +
            (controlInfo?.takeIf { mirror && body["combinedGetInfoWithControlSetup"] == true }?.let { mapOf("info" to it) } ?: emptyMap())
        return Triple(200, Plist.encodeBinary(answer), ControlChannel.BPLIST)
    }

    /**
     * The receiver's timing port: counts the sender's probes, and asks the sender's port [senderPort] for its time
     * once (a 0xD2 request), counting the answer.
     */
    private fun timing(senderPort: Int): Int {
        val u = java.net.DatagramSocket(0, InetAddress.getLoopbackAddress())
        u.soTimeout = 3000
        thread(isDaemon = true, name = "fake-airplay-timing") {
            if (senderPort > 0 && asksClock) runCatching {
                val r = ByteArray(32).also { it[0] = 0x80.toByte(); it[1] = 0xD2.toByte() }
                u.send(java.net.DatagramPacket(r, r.size, InetAddress.getLoopbackAddress(), senderPort))
            }
            val buf = ByteArray(64)
            repeat(8) {
                val p = java.net.DatagramPacket(buf, buf.size)
                if (runCatching { u.receive(p) }.isFailure) return@repeat
                when (buf[1].toInt() and 0xFF) {
                    0xD3 -> timingAnswers++
                    0xD2 -> timingProbes++
                }
            }
            u.close()
        }
        return u.localPort
    }

    /**
     * The screen's data connection, read as a receiver of the live screen does (UxPlay `lib/raop_rtp_mirror.c` for
     * the header; the ChaCha20-Poly1305 key of CoreUtils receivers): codec packets parsed, pictures decrypted with
     * the key from the pair-verify secret and [id], the nonce counting from 0; a picture that does not decrypt
     * closes the connection.
     */
    private fun screen(id: Long): Int {
        val ss = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val key = MirrorFraming.key(lastShared!!, id)
        thread(isDaemon = true, name = "fake-airplay-screen") {
            val c = runCatching { ss.accept() }.getOrNull() ?: return@thread
            ss.close()
            sockets += c
            screenSockets += c
            val input = java.io.DataInputStream(c.getInputStream())
            var counter = 0L
            var hevc = false
            try {
                while (true) {
                    val h = ByteArray(MirrorFraming.HEADER)
                    input.readFully(h)
                    val payload = ByteArray(MirrorFraming.int(h, 0))
                    input.readFully(payload)
                    when (h[4].toInt()) {
                        MirrorFraming.TYPE_CODEC -> if (h[6].toInt() == MirrorFraming.OPTION_HEVC) {
                            // UxPlay raop_rtp_mirror.c: `hvc1` at 4, the hvcC arrays from 0x75 (VPS, SPS, PPS).
                            if (String(payload, 4, 4, Charsets.US_ASCII) != "hvc1") screenErrors += "HEVC codec packet without hvc1"
                            val sets = ArrayList<ByteArray>()
                            var p = 0x75
                            repeat(3) {
                                val len = ((payload[p + 3].toInt() and 0xFF) shl 8) or (payload[p + 4].toInt() and 0xFF)
                                sets += payload.copyOfRange(p + 5, p + 5 + len)
                                p += 5 + len
                            }
                            if (p != payload.size) screenErrors += "hvc1 leftovers"
                            hevc = true
                            screenCodecs += ScreenCodec(
                                java.lang.Float.intBitsToFloat(MirrorFraming.int(h, 16)),
                                java.lang.Float.intBitsToFloat(MirrorFraming.int(h, 20)),
                                sets[1], sets[2], MirrorFraming.long(h, 8), hevc = true, vps = sets[0],
                            )
                            if (refuseHevcScreen) { c.close(); return@thread }
                        } else {
                            hevc = false
                            val spsLen = ((payload[6].toInt() and 0xFF) shl 8) or (payload[7].toInt() and 0xFF)
                            val sps = payload.copyOfRange(8, 8 + spsLen)
                            val p = 8 + spsLen + 1
                            val ppsLen = ((payload[p].toInt() and 0xFF) shl 8) or (payload[p + 1].toInt() and 0xFF)
                            val pps = payload.copyOfRange(p + 2, p + 2 + ppsLen)
                            screenCodecs += ScreenCodec(
                                java.lang.Float.intBitsToFloat(MirrorFraming.int(h, 16)),
                                java.lang.Float.intBitsToFloat(MirrorFraming.int(h, 20)),
                                sps, pps, MirrorFraming.long(h, 8),
                            )
                        }
                        MirrorFraming.TYPE_PICTURE -> {
                            val plain = com.allcast.protocol.airplay.crypto.ChaCha20Poly1305.open(
                                key, com.allcast.protocol.airplay.crypto.ChaCha20Poly1305.counterNonce(counter++), payload, h,
                            )
                            if (plain == null) {
                                screenErrors += "picture ${counter - 1} does not decrypt"
                                c.close()
                                return@thread
                            }
                            val types = ArrayList<Int>()
                            var i = 0
                            while (i + 4 <= plain.size) {
                                val l = MirrorFraming.int(byteArrayOf(plain[i + 3], plain[i + 2], plain[i + 1], plain[i]), 0)
                                if (l <= 0 || i + 4 + l > plain.size) { screenErrors += "bad AVCC length $l"; break }
                                types += if (hevc) (plain[i + 4].toInt() shr 1) and 0x3F else plain[i + 4].toInt() and 0x1F
                                i += 4 + l
                            }
                            if (i != plain.size) screenErrors += "AVCC leftovers"
                            screenPictures += ScreenPicture(h[5].toInt() == 0x10, MirrorFraming.long(h, 8), types)
                            if (closeScreenAfter in 1..screenPictures.size) { c.close(); return@thread }
                        }
                        MirrorFraming.TYPE_HEARTBEAT -> screenHeartbeats++
                        else -> screenErrors += "type ${h[4]}"
                    }
                }
            } catch (e: IOException) {
                runCatching { c.close() }
            }
        }
        return ss.localPort
    }

    /**
     * The sound's two UDP ports, read as shairport-sync reads the AirPlay 2 realtime stream (`rtp.c`
     * `decipher_player_put_packet`, written again here, not with the sender's code): the RTP header, then
     * ChaCha20-Poly1305 with the descriptor's `shk`, the nonce the packet's last 8 bytes after 4 zero bytes, the AAD
     * the header's bytes 4 to 11; the payload read as an uncompressed ALAC frame of 16-bit stereo (`ct` 2) or as
     * big-endian PCM (`ct` 1). A packet already received (the sender's redundant copies) is dropped. The control port
     * keeps the sync packets and the answers to the resend requests ([dropSoundSeq]).
     */
    private fun sound(desc: Map<String, Any?>): Pair<Int, Int> {
        val key = desc["shk"] as ByteArray
        @Suppress("UNCHECKED_CAST")
        val rtcp = ((desc["streamConnections"] as? Map<String, Any?>)?.get("streamConnectionTypeRTCP") as? Map<String, Any?>)
            ?.get("streamConnectionKeyPort") ?: desc["controlPort"]
        val senderControl = java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), (rtcp as Number).toInt())
        val pcm = (desc["ct"] as Number).toInt() == 1
        val seen = java.util.Collections.synchronizedSet(HashSet<Int>())
        val asked = java.util.concurrent.atomic.AtomicBoolean(false)
        val data = java.net.DatagramSocket(0, InetAddress.getLoopbackAddress())
        val control = java.net.DatagramSocket(0, InetAddress.getLoopbackAddress())
        udp += data
        udp += control
        fun decode(p: ByteArray, resent: Boolean) {
            if (p.size < 12 + 16 + 8 || p[0] != 0x80.toByte() || p[1] != 0x60.toByte()) { soundErrors += "header ${p.take(2)}"; return }
            if ((8 until 12).any { p[it].toInt() != 0 }) soundErrors += "SSRC not 0"
            val nonce = ByteArray(12).also { System.arraycopy(p, p.size - 8, it, 4, 8) }
            val plain = com.allcast.protocol.airplay.crypto.ChaCha20Poly1305.open(key, nonce, p.copyOfRange(12, p.size - 8), p.copyOfRange(4, 12))
            if (plain == null) { soundErrors += "packet ${AudioFraming.u16(p, 2)} does not decrypt"; return }
            val samples = (if (pcm) pcm16be(plain) else alac(plain))
                ?: run { soundErrors += "packet ${AudioFraming.u16(p, 2)}: not ${if (pcm) "352 PCM samples" else "an uncompressed ALAC frame"}"; return }
            if (!resent && !seen.add(AudioFraming.u16(p, 2))) { soundDuplicates++; return }
            soundPackets += SoundPacket(AudioFraming.u16(p, 2), AudioFraming.u32(p, 4), samples, resent)
        }
        thread(isDaemon = true, name = "fake-airplay-sound") {
            val buf = ByteArray(2048)
            try {
                while (true) {
                    val dp = java.net.DatagramPacket(buf, buf.size)
                    data.receive(dp)
                    val p = buf.copyOf(dp.length)
                    val seq = AudioFraming.u16(p, 2)
                    if (seq == dropSoundSeq) {
                        // Every copy of it is lost; it is asked for once.
                        if (!asked.compareAndSet(false, true)) continue
                        val ask = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0, 1, (seq ushr 8).toByte(), seq.toByte(), 0, 1)
                        control.send(java.net.DatagramPacket(ask, 8, senderControl))
                        if (askExpiredSeq != 0) {
                            val e = askExpiredSeq
                            val old = byteArrayOf(0x80.toByte(), 0xD5.toByte(), 0, 2, (e ushr 8).toByte(), e.toByte(), 0, 1)
                            control.send(java.net.DatagramPacket(old, 8, senderControl))
                        }
                        continue
                    }
                    decode(p, false)
                }
            } catch (_: IOException) {
            }
        }
        thread(isDaemon = true, name = "fake-airplay-sound-control") {
            val buf = ByteArray(2048)
            try {
                while (true) {
                    val dp = java.net.DatagramPacket(buf, buf.size)
                    control.receive(dp)
                    val p = buf.copyOf(dp.length)
                    when (p[1].toInt() and 0xFF) {
                        0xD4 -> if (p.size == 20) {
                            soundSyncs += SoundSync(p[0] == 0x90.toByte(), AudioFraming.u32(p, 4), (AudioFraming.u32(p, 8) shl 32) or AudioFraming.u32(p, 12), AudioFraming.u32(p, 16))
                        } else soundErrors += "sync of ${p.size} bytes"
                        0xD6 -> if (p.size == 8) soundExpired += AudioFraming.u16(p, 4) else decode(p.copyOfRange(4, p.size), true)
                        else -> soundErrors += "control type ${p[1].toInt() and 0xFF}"
                    }
                }
            } catch (_: IOException) {
            }
        }
        return data.localPort to control.localPort
    }

    /** 352 stereo samples of big-endian 16-bit PCM, or null. */
    private fun pcm16be(f: ByteArray): ShortArray? =
        if (f.size != 352 * 4) null else ShortArray(352 * 2) { (((f[it * 2].toInt() and 0xFF) shl 8) or (f[it * 2 + 1].toInt() and 0xFF)).toShort() }

    /** The samples of an uncompressed ALAC frame of 16-bit stereo (ALACDecoder.cpp's reading), or null. */
    private fun alac(f: ByteArray): ShortArray? {
        var bit = 0
        fun read(n: Int): Long {
            var v = 0L
            repeat(n) {
                if (bit ushr 3 >= f.size) throw IndexOutOfBoundsException()
                v = (v shl 1) or ((f[bit ushr 3].toInt() ushr (7 - (bit and 7))) and 1).toLong()
                bit++
            }
            return v
        }
        return runCatching {
            if (read(3) != 1L) return null // a channel pair
            read(4); read(12)
            val partial = read(1); val shift = read(2); val escape = read(1)
            if (partial != 1L || shift != 0L || escape != 1L) return null
            val n = read(32).toInt()
            val out = ShortArray(n * 2) { read(16).toInt().toShort() }
            if (read(3) != 7L) return null // the end tag
            if ((bit + 7) / 8 != f.size) return null
            out
        }.getOrNull()
    }

    private val udp = CopyOnWriteArrayList<java.net.DatagramSocket>()

    private fun command(req: RtspRequest): Triple<Int, ByteArray, String?> {
        val cmd = PlaybackParser.command(req.body) ?: return Triple(400, ByteArray(0), null)
        commands += cmd
        when (cmd["type"]) {
            "insertPlayQueueItem" -> {
                if (unhandledOnInsert) {
                    val url = ((cmd["item"] as? Map<*, *>)?.get("Content-Location")).toString()
                    sendEvent(mapOf("type" to "notification", "name" to "currentItemChanged"))
                    val m = if (unhandledBare) mapOf("type" to "unhandledURL") else unhandledUrlRequest(url, id = 1)
                    queueUnhandled = m
                    repeat(unhandledSends) { sendEvent(m) }
                }
                sendEvent(mapOf("type" to "playbackState", "name" to "loading", "params" to mapOf("playbackState" to "loading")))
            }
            "setRate" -> {
                rate = (cmd["rate"] as Number).toDouble()
                val state = if (rate > 0) "playing" else "paused"
                sendEvent(
                    mapOf(
                        "type" to "playbackState", "name" to state,
                        "params" to buildMap {
                            put("playbackState", state)
                            if (queuePosition != null) put("position", mapOf("value" to 1_000L, "timescale" to 1000L, "flags" to 1L, "epoch" to 0L))
                            put("duration", 120.0)
                        },
                    ),
                )
            }
            "playbackInfo" -> sendEvent(
                buildMap {
                    put("kind", "response"); put("messageID", cmd["messageID"]); put("rate", rate)
                    put("playbackState", if (rate > 0) "playing" else "paused")
                    queuePosition?.let { put("position", it) }
                    put("duration", 120.0)
                },
            )
            "stop" -> if (reportsQueueStop) sendEvent(stopped)
        }
        return Triple(200, ByteArray(0), null)
    }

    /** The queue's last `unhandledURLRequest`, for [unhandledLateOnPlay]. */
    @Volatile private var queueUnhandled: Map<String, Any?>? = null

    /** What UxPlay's receiver sends to have the sender fetch [url] for it (`lib/fcup_request.h`), as request [id]. */
    fun unhandledUrlRequest(url: String, id: Long): Map<String, Any?> = mapOf(
        "type" to "unhandledURLRequest",
        "sessionID" to 1L,
        "request" to mapOf(
            "FCUP_Response_ClientInfo" to 1L,
            "FCUP_Response_ClientRef" to 40030004L,
            "FCUP_Response_RequestID" to id,
            "FCUP_Response_URL" to url,
            "sessionID" to 1L,
            "FCUP_Response_Headers" to mapOf("X-Playback-Session-Id" to "fake", "User-Agent" to "AppleCoreMedia/1.0.0 (fake)"),
        ),
    )

    /** Sends a play-queue message on the event channel, as the receiver does, and reads the sender's answer. */
    fun sendEvent(cmd: Map<String, Any?>) {
        events.execute {
            // The sender connects the event channel right after SETUP: wait for it.
            var tries = 0
            while (eventStream == null && tries++ < 100) Thread.sleep(20)
            val es = eventStream ?: return@execute
            runCatching {
                val h = Headers(listOf("CSeq" to "1", "Content-Type" to ControlChannel.BPLIST))
                val body = Plist.encodeBinary(mapOf("params" to mapOf("data" to Plist.encodeBinary(cmd))))
                es.write(RtspCodec.format(RtspRequest("POST", "/command", RtspRequest.RTSP_1_0, h, body)))
                eventReplies += es.readResponse().status
            }
        }
    }

    override fun close() {
        closed = true
        udp.forEach { it.close() }
        runCatching { server.close() }
        // The JDK only pre-closes a server socket a thread is blocked in accept() on: the kernel's listening socket
        // lives (and takes connections) until that accept() returns. Once the thread is gone the port is really shut,
        // so a connection after close() is refused, as by a TV that is off; one taken meanwhile is closed below.
        acceptor?.join(5000)
        hangUp()
        events.shutdownNow()
    }
}
