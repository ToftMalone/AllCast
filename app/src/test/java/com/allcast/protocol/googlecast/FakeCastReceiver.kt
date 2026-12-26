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
 * receiver and webrtc namespaces like a Cast device running the mirroring app.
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
    /** [otherApp] is the receiver's idle screen, and says so. */
    @Volatile var otherIdle = false
    @Volatile var offer: JsonObject? = null
    @Volatile var answerResult: (JsonObject) -> JsonObject = { o -> defaultAnswer(o) }
    /** OFFERs this says true of go unanswered (a legacy receiver that hangs on an OFFER it cannot read). */
    @Volatile var ignoreOffer: (JsonObject) -> Boolean = { false }
    /**
     * The deviceauth answer to a challenge: the binary DeviceAuthMessage to send back, null for none (silence, what a
     * receiver without device credentials or this handler unset does).
     */
    @Volatile var deviceAuth: ((DeviceAuth.Challenge) -> ByteArray?)? = null
    /** The next deviceauth challenge closes the connection instead of being answered. */
    @Volatile var closeOnChallenge = false
    /** Accepts connections one after the other (a sender that reconnects), not just the first. */
    @Volatile var acceptMany = false
    /** Every OFFER received, in order. */
    val offers = CopyOnWriteArrayList<JsonObject>()
    private val apps = CopyOnWriteArrayList<Map<String, Any?>>()
    private var out: OutputStream? = null
    private var socket: Socket? = null
    private var listening: ServerSocket? = null

    /** Listens on 127.0.0.1; returns the port. */
    fun listen(): Int {
        val s = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        listening = s
        Thread({
            do {
                val c = runCatching { s.accept() }.getOrNull() ?: return@Thread
                socket = c
                serve(c.getInputStream(), c.getOutputStream())
            } while (acceptMany)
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
        otherApp?.let { (id, name) -> list += mapOf("appId" to id, "displayName" to name, "sessionId" to "other", "transportId" to "other", "isIdleScreen" to otherIdle) }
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

    private fun handle(m: CastMessage) {
        if (m.namespace == Ns.DEVICEAUTH) {
            val challenge = m.payloadBinary?.let { runCatching { DeviceAuth.decode(it).challenge }.getOrNull() } ?: return
            if (closeOnChallenge) {
                closeOnChallenge = false
                dropConnection()
                return
            }
            val reply = deviceAuth?.invoke(challenge) ?: return
            val o = out ?: return
            synchronized(this) {
                o.write(CastFraming.frame(CastMessage("receiver-0", m.sourceId, Ns.DEVICEAUTH, payloadBinary = reply)))
                o.flush()
            }
            return
        }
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
            Ns.WEBRTC -> if (type == "OFFER") {
                offers += json
                if (ignoreOffer(json)) return
                offer = json
                send("transport-1", m.sourceId, Ns.WEBRTC, answerResult(json))
            }
        }
    }

    private fun startApp(appId: String) {
        otherApp = null
        apps.clear()
        apps += mapOf(
            "appId" to appId, "displayName" to "Chrome Mirroring", "sessionId" to "session-1",
            "transportId" to "transport-1", "isIdleScreen" to false,
            "namespaces" to listOf(mapOf("name" to Ns.WEBRTC)),
        )
    }

    /**
     * An Open Screen receiver's choice (receiver_session.cc `SelectStream`): the audio stream and the first offered video
     * stream whose codec comes first in [preference] (its `video_codecs`); a codec it does not list is dropped.
     */
    fun answerPreferring(offerMessage: JsonObject, vararg preference: String): JsonObject {
        val streams = offerMessage.obj("offer")!!.objects("supportedStreams")
        val video = preference.firstNotNullOfOrNull { c -> streams.firstOrNull { it.str("type") == "video_source" && it.str("codecName") == c } }
        val chosen = streams.filter { it.str("type") == "audio_source" } + listOfNotNull(video)
        val a = defaultAnswer(offerMessage)
        @Suppress("UNCHECKED_CAST")
        val answer = (a["answer"] as Map<String, Any?>) + mapOf(
            "sendIndexes" to chosen.map { it.int("index") },
            "ssrcs" to chosen.map { (it.long("ssrc") ?: 0) + 1 },
        )
        return a + ("answer" to answer)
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
