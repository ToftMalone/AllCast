package com.allcast.protocol.googlecast

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A CASTV2 receiver for tests, on a plain loopback socket (or any streams): answers the connection, heartbeat,
 * receiver, media and webrtc namespaces like a Cast device running the Default Media Receiver and the mirroring app.
 */
class FakeCastReceiver(
    /** Port of the UDP « receiver » the ANSWER points to (0: none). */
    var udpPort: Int = 0,
) : AutoCloseable {
    val received = CopyOnWriteArrayList<CastMessage>()
    val inbox = LinkedBlockingQueue<CastMessage>()
    @Volatile var answerPings = true
    @Volatile var answerRequests = true
    /** LAUNCH answered with LAUNCH_ERROR extendedError USER_NOT_ALLOWED (the TV's user said no). */
    @Volatile var refuseLaunch = false
    /** Apps GET_APP_AVAILABILITY calls APP_UNAVAILABLE (every other: APP_AVAILABLE). */
    @Volatile var unavailableApps: Set<String> = emptySet()
    /** false: GET_APP_AVAILABILITY goes unanswered (older receivers). */
    @Volatile var answerAvailability = true
    /** The next LAUNCHes are answered with these (their `requestId` added), in order, before launching normally. */
    val launchReplies = java.util.concurrent.ConcurrentLinkedQueue<JsonObject>()
    /** LAUNCH goes unanswered (a receiver that ignores it). */
    @Volatile var ignoreLaunch = false
    /** LAUNCH is carried out, and answered, only after this many ms (a cold start; null: at once). */
    @Volatile var launchDelayMs: Long? = null
    /** Extra keys of RECEIVER_STATUS.status (vendor fields such as `userEq`). */
    @Volatile var extraStatus: Map<String, Any> = emptyMap()
    /** LAUNCH_STATUS USER_PENDING_AUTHORIZATION first, then the app launches after this many ms (null: off). */
    @Volatile var approveAfterMs: Long? = null
    @Volatile var silent = false
    @Volatile var volume = 0.4
    @Volatile var muted = false
    @Volatile var standBy: Boolean? = false
    @Volatile var otherApp: Pair<String, String>? = null // appId, displayName running before us
    @Volatile var playerState = "IDLE"
    @Volatile var currentTime = 0.0
    @Volatile var mediaSessionId = 0L
    @Volatile var contentId: String? = null
    @Volatile var offer: JsonObject? = null
    @Volatile var answerResult: (JsonObject) -> JsonObject = { o -> defaultAnswer(o) }
    private val apps = CopyOnWriteArrayList<Map<String, Any?>>()
    private var out: OutputStream? = null
    private var socket: Socket? = null
    private var listening: ServerSocket? = null

    /** Listens on 127.0.0.1; returns the port. */
    fun listen(): Int {
        val s = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        listening = s
        Thread({
            val c = runCatching { s.accept() }.getOrNull() ?: return@Thread
            socket = c
            serve(c.getInputStream(), c.getOutputStream())
        }, "fake-receiver").apply { isDaemon = true; start() }
        return s.localPort
    }

    /** Serves already-open streams (TLS test). */
    fun serve(input: InputStream, output: OutputStream) {
        out = output
        try {
            while (true) {
                val m = CastFraming.read(input) ?: break
                received += m
                inbox += m
                if (!silent) handle(m)
            }
        } catch (_: Exception) {
        }
    }

    fun next(timeoutMs: Long = 2000, predicate: (CastMessage) -> Boolean): CastMessage? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) return null
            val m = inbox.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (predicate(m)) return m
        }
    }

    fun send(source: String, destination: String, namespace: String, payload: JsonObject) {
        val o = out ?: return
        synchronized(this) {
            o.write(CastFraming.frame(CastMessage(source, destination, namespace, JsonOut.write(payload))))
            o.flush()
        }
    }

    fun dropConnection() { runCatching { socket?.close() } }

    override fun close() {
        runCatching { socket?.close() }
        runCatching { listening?.close() }
    }

    fun receiverStatus(requestId: Int? = 0): JsonObject {
        val list = ArrayList<Map<String, Any?>>()
        otherApp?.let { (id, name) -> list += mapOf("appId" to id, "displayName" to name, "sessionId" to "other", "transportId" to "other", "isIdleScreen" to false) }
        list += apps
        val status = linkedMapOf(
            "applications" to list,
            "volume" to mapOf("level" to volume, "muted" to muted, "controlType" to "attenuation", "stepInterval" to 0.05),
            "isActiveInput" to true,
        )
        standBy?.let { status["isStandBy"] = it }
        status.putAll(extraStatus)
        return linkedMapOf("type" to "RECEIVER_STATUS", "requestId" to (requestId ?: 0), "status" to status)
    }

    fun mediaStatus(requestId: Int = 0, idleReason: String? = null): JsonObject {
        val s = linkedMapOf<String, Any?>(
            "mediaSessionId" to mediaSessionId,
            "playbackRate" to 1,
            "playerState" to playerState,
            "currentTime" to currentTime,
            "supportedMediaCommands" to 15,
            "volume" to mapOf("level" to 1, "muted" to false),
            "media" to mapOf("contentId" to contentId, "streamType" to "BUFFERED", "contentType" to "video/mp4", "duration" to 120.5),
        )
        idleReason?.let { s["idleReason"] = it }
        return linkedMapOf("type" to "MEDIA_STATUS", "requestId" to requestId, "status" to listOf(s))
    }

    private fun handle(m: CastMessage) {
        val json = parseJsonObject(m.payloadUtf8) ?: return
        val type = json.str("type")
        val rid = json.int("requestId") ?: 0
        when (m.namespace) {
            Ns.HEARTBEAT -> if (type == "PING" && answerPings) send(m.destinationId, m.sourceId, Ns.HEARTBEAT, mapOf("type" to "PONG"))
            Ns.RECEIVER -> {
                if (!answerRequests) return
                when (type) {
                    "GET_STATUS" -> send("receiver-0", m.sourceId, Ns.RECEIVER, receiverStatus(rid))
                    "GET_APP_AVAILABILITY" -> if (answerAvailability) {
                        val ids = (json["appId"] as? List<*>)?.map { it.toString() } ?: emptyList()
                        val availability = ids.associateWith { if (it in unavailableApps) "APP_UNAVAILABLE" else "APP_AVAILABLE" }
                        send("receiver-0", m.sourceId, Ns.RECEIVER, mapOf("responseType" to "GET_APP_AVAILABILITY", "requestId" to rid, "availability" to availability))
                    }
                    "LAUNCH" -> {
                        val appId = json.str("appId")!!
                        if (ignoreLaunch) return
                        if (refuseLaunch) {
                            send("receiver-0", m.sourceId, Ns.RECEIVER, mapOf("type" to "LAUNCH_ERROR", "requestId" to rid, "extendedError" to "USER_NOT_ALLOWED"))
                            return
                        }
                        launchReplies.poll()?.let { send("receiver-0", m.sourceId, Ns.RECEIVER, it + ("requestId" to rid)); return }
                        val approve = approveAfterMs
                        if (approve != null) {
                            // As Chromium's fixture: LAUNCH_STATUS carries launchRequestId, not requestId.
                            send("receiver-0", m.sourceId, Ns.RECEIVER, mapOf("type" to "LAUNCH_STATUS", "launchRequestId" to rid, "status" to "USER_PENDING_AUTHORIZATION"))
                            Thread({
                                Thread.sleep(approve)
                                send("receiver-0", m.sourceId, Ns.RECEIVER, mapOf("type" to "LAUNCH_STATUS", "launchRequestId" to rid, "status" to "USER_ALLOWED"))
                                startApp(appId)
                                send("receiver-0", "*", Ns.RECEIVER, receiverStatus(0))
                            }, "fake-approval").apply { isDaemon = true; start() }
                            return
                        }
                        val delay = launchDelayMs
                        if (delay != null) {
                            Thread({
                                Thread.sleep(delay)
                                startApp(appId)
                                send("receiver-0", m.sourceId, Ns.RECEIVER, receiverStatus(rid))
                            }, "fake-cold-start").apply { isDaemon = true; start() }
                            return
                        }
                        startApp(appId)
                        send("receiver-0", m.sourceId, Ns.RECEIVER, receiverStatus(rid))
                    }
                    "STOP" -> {
                        apps.clear()
                        send("receiver-0", "*", Ns.RECEIVER, receiverStatus(rid))
                    }
                    "SET_VOLUME" -> {
                        json.obj("volume")?.num("level")?.let { volume = it }
                        json.obj("volume")?.bool("muted")?.let { muted = it }
                        send("receiver-0", m.sourceId, Ns.RECEIVER, receiverStatus(rid))
                    }
                }
            }
            Ns.MEDIA -> {
                if (!answerRequests) return
                when (type) {
                    "LOAD" -> {
                        val media = json.obj("media")!!
                        if (media.str("contentType") == "video/x-broken") {
                            send("transport-1", m.sourceId, Ns.MEDIA, mapOf("type" to "LOAD_FAILED", "requestId" to rid))
                            return
                        }
                        // The previous media is interrupted, then the new one plays.
                        if (mediaSessionId > 0) send("transport-1", "*", Ns.MEDIA, mediaStatus(0, "INTERRUPTED").also { playerState = "IDLE" })
                        mediaSessionId++
                        contentId = media.str("contentId")
                        currentTime = json.num("currentTime") ?: 0.0
                        playerState = if (json.bool("autoplay") == false) "PAUSED" else "PLAYING"
                        send("transport-1", m.sourceId, Ns.MEDIA, mediaStatus(rid))
                    }
                    "PLAY" -> { playerState = "PLAYING"; send("transport-1", m.sourceId, Ns.MEDIA, mediaStatus(rid)) }
                    "PAUSE" -> { playerState = "PAUSED"; send("transport-1", m.sourceId, Ns.MEDIA, mediaStatus(rid)) }
                    "SEEK" -> { currentTime = json.num("currentTime") ?: 0.0; send("transport-1", m.sourceId, Ns.MEDIA, mediaStatus(rid)) }
                    "STOP" -> { playerState = "IDLE"; send("transport-1", m.sourceId, Ns.MEDIA, mediaStatus(rid, "CANCELLED")) }
                    "GET_STATUS" -> send("transport-1", m.sourceId, Ns.MEDIA, mediaStatus(rid))
                }
            }
            Ns.WEBRTC -> if (type == "OFFER") {
                offer = json
                send("transport-1", m.sourceId, Ns.WEBRTC, answerResult(json))
            }
        }
    }

    private fun startApp(appId: String) {
        otherApp = null
        apps.clear()
        apps += mapOf(
            "appId" to appId, "displayName" to "Default Media Receiver", "sessionId" to "session-1",
            "transportId" to "transport-1", "isIdleScreen" to false,
            "namespaces" to listOf(mapOf("name" to Ns.MEDIA), mapOf("name" to Ns.WEBRTC)),
        )
    }

    fun defaultAnswer(offerMessage: JsonObject): JsonObject {
        val streams = offerMessage.obj("offer")!!.objects("supportedStreams")
        return linkedMapOf(
            "type" to "ANSWER",
            "seqNum" to offerMessage.int("seqNum"),
            "result" to "ok",
            "answer" to linkedMapOf(
                "udpPort" to udpPort,
                "sendIndexes" to streams.map { it.int("index") },
                "ssrcs" to streams.map { (it.long("ssrc") ?: 0) + 1 },
                "constraints" to mapOf(
                    "audio" to mapOf("maxSampleRate" to 48000, "maxChannels" to 2, "maxBitRate" to 256000),
                    "video" to mapOf("maxDimensions" to mapOf("width" to 1280, "height" to 720, "frameRate" to "30"), "maxBitRate" to 6000000),
                ),
            ),
        )
    }
}
