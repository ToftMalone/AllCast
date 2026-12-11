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
 * `POST /command`, `/feedback`, `GET_PARAMETER`/`SET_PARAMETER`, `/play`, `/rate`, `/playback-info`, TEARDOWN) and the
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

    /** Answer to the type-130 SETUP (a receiver without the play queue says 404 or 501). */
    @Volatile var streamSetupStatus = 200
    /** Status of a transient M1 (470: Connection Authorization Required). */
    @Volatile var transientStatus = 200
    /** The next this many pair-verify M1 are answered by closing the connection (a TV still busy with a session). */
    @Volatile var resetVerifies = 0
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
    /** The status `/play` gets (a TV without `/play` says 404). */
    @Volatile var playStatus = 200
    /** The `/playback-info` plist. */
    @Volatile var playbackInfo: Map<String, Any?> = mapOf("duration" to 120.0, "position" to 5.0, "readyToPlay" to true)

    fun start(): FakeReceiver {
        thread(isDaemon = true, name = "fake-airplay") {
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
                if (req.method == "TEARDOWN" && silentTeardown) continue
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
                    req.uri == "/pair-verify" -> {
                        val out = acc.pairVerify(req.body)
                        encryptAfter = acc.consumeEstablished()
                        Triple(200, out, "application/octet-stream")
                    }
                    req.method == "SETUP" -> setup(req, stream)
                    req.method == "RECORD" || req.method == "TEARDOWN" || req.uri == "/feedback" -> Triple(200, ByteArray(0), null)
                    req.method == "GET_PARAMETER" -> Triple(200, "volume: -15.000000\r\n".toByteArray(), "text/parameters")
                    req.method == "SET_PARAMETER" -> Triple(200, ByteArray(0), null)
                    req.uri == "/command" -> command(req)
                    req.uri == "/play" && playStatus != 200 -> Triple(playStatus, ByteArray(0), null)
                    req.uri == "/play" -> {
                        rate = 1.0
                        val url = (Plist.decodeOrNull(req.body) as? Map<*, *>)?.get("Content-Location")?.toString()
                        if (unhandledLateOnPlay) queueUnhandled?.let { events.execute { Thread.sleep(100) }; sendEvent(it) }
                        if (unhandledOnPlay) url?.let { events.execute { Thread.sleep(200) }; sendEvent(unhandledUrlRequest(it, id = 2)) }
                        else if (fetchOnPlay) fetchPlayUrl(req.body)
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
        if (body["streams"] != null) {
            if (streamSetupStatus != 200) return Triple(streamSetupStatus, ByteArray(0), null)
            return Triple(200, Plist.encodeBinary(mapOf("streams" to listOf(mapOf("streamID" to 6L, "type" to 130L)))), ControlChannel.BPLIST)
        }
        val es = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val shared = lastShared!!
        thread(isDaemon = true, name = "fake-airplay-events") {
            val c = runCatching { es.accept() }.getOrNull() ?: return@thread
            sockets += c
            es.close()
            eventStream = MessageStream(c.getInputStream(), c.getOutputStream()).also { it.cipher = HapCipher.eventsAccessory(shared) }
        }
        return Triple(200, Plist.encodeBinary(mapOf("eventPort" to es.localPort.toLong(), "timingPort" to 0L)), ControlChannel.BPLIST)
    }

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
        runCatching { server.close() }
        hangUp()
        events.shutdownNow()
    }
}
