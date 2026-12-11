package com.allcast.protocol.googlecast

import android.content.Context
import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import com.allcast.cast.CaptureStats
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorSource
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.data.AppSettings
import com.allcast.discovery.CastReceiverStatus
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.Aac
import com.allcast.stream.HttpLease
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The whole protocol against a fake receiver on loopback: connect, launch, load, status, stop, mirror, loss. */
class GoogleCastLoopbackTest {
    private val receiver = FakeCastReceiver()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val statuses = CopyOnWriteArrayList<Pair<String, CastReceiverStatus>>()
    private var clockMs = 1_000L
    private val fastTiming = GoogleCastProtocol.Timing(
        channel = CastChannel.Timing(pingIntervalMs = 100, lostAfterMs = 600, requestTimeoutMs = 2_000),
        availabilityTimeoutMs = 300, launchTimeoutMs = 2_000, authorizationTimeoutMs = 6_000, loadTimeoutMs = 2_000, answerTimeoutMs = 2_000, firstFrameTimeoutMs = 3_000,
        mediaPollMs = 200, rtcpTimeoutMs = 2_000,
    )
    private val protocol = GoogleCastProtocol(
        opener = { host, port -> Socket(host, port).let { CastStreams(it.getInputStream(), it.getOutputStream(), it) } },
        clock = { clockMs },
        timing = fastTiming,
        onReceiverStatus = { id, st -> statuses += id to st },
    )

    private inner class Ctx(override val job: CastJob) : CastContext {
        val steps = CopyOnWriteArrayList<ConnectStep>()
        override val android: Context get() = error("no Android context in JVM tests")
        override val scope: CoroutineScope get() = this@GoogleCastLoopbackTest.scope
        override val settings = AppSettings()
        override val localAddress: String = "127.0.0.1"
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? = null
        override suspend fun http(): CastResult<HttpLease> = CastResult.Err(CastError.NoWifi)
    }

    private fun device(port: Int) = Device(
        id = "cast:abc", name = "Freebox", kind = DeviceKind.SetTopBox,
        endpoints = listOf(Endpoint(Protocol.GoogleCast, "127.0.0.1", port, setOf(Capability.Mirror, Capability.Video), attributes = mapOf("castId" to "abc"))),
    )

    private suspend fun connect(job: CastJob, ctx: Ctx = Ctx(job)): CastConnection {
        val d = device(receiver.listen())
        val r = protocol.connect(d, d.endpoints[0], ctx)
        assertTrue("connect: $r", r is CastResult.Ok)
        return (r as CastResult.Ok).value
    }

    @After fun tearDown() {
        receiver.close()
        scope.cancel()
    }

    private val media = RemoteMedia(
        url = "http://127.0.0.1:8080/tok/media/1.mp4", mimeType = "video/mp4", type = MediaType.Video, title = "Plage",
        durationMs = 120_500, startMs = 3_000,
    )

    @Test fun connectLaunchLoadControlStop() = runBlocking {
        receiver.otherApp = "233637DE" to "YouTube"
        val ctx = Ctx(CastJob.Media)
        val c = connect(CastJob.Media, ctx)
        assertEquals(listOf(ConnectStep.Found, ConnectStep.Secured), ctx.steps)
        assertEquals(LinkState.Connected, c.link.value)
        assertTrue(c.capabilities.volume)
        assertEquals(setOf(MediaType.Photo, MediaType.Video, MediaType.Audio), c.capabilities.media)
        // Discovery heard what ran before Allcast launched its app.
        assertEquals("abc", statuses.single().first)
        assertEquals(CastReceiverStatus(standBy = false, appRunning = true, appName = "YouTube"), statuses.single().second)
        // The virtual connections: receiver-0, then the app's transport.
        // (The fake reads on its own thread: wait until the transport's CONNECT has landed.)
        assertNotNull(receiver.next { it.namespace == Ns.CONNECTION && it.destinationId == "transport-1" })
        assertEquals(listOf("receiver-0", "transport-1"), receiver.received.filter { it.namespace == Ns.CONNECTION }.map { it.destinationId })
        val launch = receiver.received.first { parseJsonObject(it.payloadUtf8)?.str("type") == "LAUNCH" }
        assertEquals(CastApps.DEFAULT_MEDIA_RECEIVER, parseJsonObject(launch.payloadUtf8)!!.str("appId"))

        assertEquals(CastResult.Done, c.load(media))
        val load = parseJsonObject(receiver.received.first { parseJsonObject(it.payloadUtf8)?.str("type") == "LOAD" }.payloadUtf8)!!
        assertEquals(3.0, load.num("currentTime")!!, 1e-9)
        assertEquals("transport-1", receiver.received.first { parseJsonObject(it.payloadUtf8)?.str("type") == "LOAD" }.destinationId)
        var st = c.status.value
        assertEquals(PlaybackState.Playing, st.state)
        assertEquals(3_000L, st.positionMs)
        assertEquals(120_500L, st.durationMs)
        assertEquals(clockMs, st.at)
        assertEquals(media.url, st.url)
        assertEquals(0.4f, st.volume!!, 1e-6f)

        clockMs = 5_000
        assertEquals(CastResult.Done, c.pause())
        assertEquals(PlaybackState.Paused, c.status.value.state)
        assertEquals(5_000L, c.status.value.at)
        assertEquals(CastResult.Done, c.seek(60_000))
        assertEquals(60_000L, c.status.value.positionMs)
        assertEquals(CastResult.Done, c.play())
        assertEquals(PlaybackState.Playing, c.status.value.state)
        assertEquals(CastResult.Done, c.setVolume(0.8f))
        withTimeout(2_000) { c.status.first { it.volume == 0.8f } }

        // A status the receiver broadcasts on its own: the end of the file.
        receiver.playerState = "IDLE"
        receiver.send("transport-1", "*", Ns.MEDIA, receiver.mediaStatus(0, "FINISHED"))
        withTimeout(2_000) { c.status.first { it.state == PlaybackState.Ended } }

        assertEquals(CastResult.Done, c.stop())
        c.close()
        assertEquals(LinkState.Closed, c.link.value)
        // Stopped by the user: the receiver app was stopped, then the virtual connections closed.
        assertNotNull(receiver.next { parseJsonObject(it.payloadUtf8)?.str("type") == "STOP" && it.namespace == Ns.RECEIVER })
        assertNotNull(receiver.next { parseJsonObject(it.payloadUtf8)?.str("type") == "CLOSE" })
        c.close() // Idempotent.
    }

    @Test fun ignoresTheInterruptedStatusOfThePreviousMedia() = runBlocking {
        val c = connect(CastJob.Media)
        assertEquals(CastResult.Done, c.load(media))
        assertEquals(CastResult.Done, c.load(media.copy(url = "http://127.0.0.1:8080/tok/media/2.mp4", startMs = 0)))
        Thread.sleep(200)
        assertEquals(PlaybackState.Playing, c.status.value.state)
        assertEquals("http://127.0.0.1:8080/tok/media/2.mp4", c.status.value.url)
        c.close()
    }

    @Test fun refusedMediaIsMediaNotSupported() = runBlocking {
        val c = connect(CastJob.Media)
        val r = c.load(media.copy(mimeType = "video/x-broken"))
        assertTrue("$r", (r as CastResult.Err).error is CastError.MediaNotSupported)
        // Known unplayable types are refused without asking the receiver.
        val heic = c.load(media.copy(mimeType = "image/heic", type = MediaType.Photo))
        assertTrue((heic as CastResult.Err).error is CastError.MediaNotSupported)
        assertEquals(1, receiver.received.count { parseJsonObject(it.payloadUtf8)?.str("type") == "LOAD" })
        // A receiver error while playing reaches status.error.
        assertEquals(CastResult.Done, c.load(media))
        receiver.playerState = "IDLE"
        receiver.send("transport-1", "*", Ns.MEDIA, receiver.mediaStatus(0, "ERROR"))
        val st = withTimeout(2_000) { c.status.first { it.error != null } }
        assertTrue(st.error is CastError.MediaNotSupported)
        c.close()
    }

    private fun sent(type: String) = receiver.received.mapNotNull { m -> parseJsonObject(m.payloadUtf8)?.takeIf { it.str("type") == type } }

    private suspend fun connectError(job: CastJob): CastError {
        val d = device(receiver.listen())
        val r = protocol.connect(d, d.endpoints[0], Ctx(job))
        assertTrue("$r", r is CastResult.Err)
        return (r as CastResult.Err).error
    }

    @Test fun refusedOnTheTvIsRefused() = runBlocking {
        receiver.refuseLaunch = true
        val e = connectError(CastJob.Media)
        assertTrue("$e", e is CastError.Refused)
        assertEquals("LAUNCH_ERROR USER_NOT_ALLOWED CC1AD845", e.detail)
    }

    @Test fun asksAvailabilityThenLaunchesLikeChrome() = runBlocking {
        val c = connect(CastJob.Mirror)
        val kinds = receiver.received.filter { it.namespace == Ns.RECEIVER }.mapNotNull { parseJsonObject(it.payloadUtf8)?.str("type") }
        assertEquals(listOf("GET_STATUS", "GET_APP_AVAILABILITY", "LAUNCH"), kinds)
        assertEquals(listOf(CastApps.MIRRORING), sent("GET_APP_AVAILABILITY").single()["appId"])
        val launch = sent("LAUNCH").single()
        assertEquals(CastApps.MIRRORING, launch.str("appId"))
        assertEquals(listOf("WEB"), launch["supportedAppTypes"])
        assertNotNull(launch.str("language"))
        // Strong virtual connections: LAUNCH is not accepted from invisible ones.
        assertTrue(sent("CONNECT").all { it.int("connType") == 0 })
        c.close()
    }

    @Test fun unavailableAppIsStillLaunchedOnce() = runBlocking {
        // Some Android TV receivers call an app unavailable to a sender that is not Chrome, then launch it.
        receiver.unavailableApps = setOf(CastApps.DEFAULT_MEDIA_RECEIVER)
        val c = connect(CastJob.Media)
        assertEquals(LinkState.Connected, c.link.value)
        assertEquals(1, sent("LAUNCH").size)
        assertEquals(CastResult.Done, c.load(media))
        assertEquals(PlaybackState.Playing, c.status.value.state)
        c.close()
    }

    @Test fun unavailableAndLaunchErrorIsNotSupportedWithBothAnswers() = runBlocking {
        receiver.unavailableApps = setOf(CastApps.MIRRORING, CastApps.ANDROID_MIRRORING)
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "NOT_FOUND")
        receiver.otherApp = "E8C28D3C" to "Backdrop"
        receiver.extraStatus = mapOf("userEq" to emptyMap<String, Any>())
        val e = connectError(CastJob.Mirror)
        assertTrue("$e", e is CastError.NotSupported)
        assertEquals(
            "0F5096E8 APP_UNAVAILABLE; LAUNCH -> LAUNCH_ERROR NOT_FOUND; 674A0243 APP_UNAVAILABLE; " +
                "receiver isStandBy=false isActiveInput=true volume=0.4 attenuation apps=[E8C28D3C Backdrop] +userEq",
            e.detail,
        )
        // One LAUNCH of the mirroring app; the Android receiver was only asked about.
        assertEquals(listOf(CastApps.MIRRORING), sent("LAUNCH").map { it.str("appId") })
        assertEquals(listOf(listOf(CastApps.MIRRORING), listOf(CastApps.ANDROID_MIRRORING)), sent("GET_APP_AVAILABILITY").map { it["appId"] })
    }

    @Test fun unavailableAndRefusedOnTheTvStillFallsBack() = runBlocking {
        receiver.unavailableApps = setOf(CastApps.DEFAULT_MEDIA_RECEIVER)
        receiver.refuseLaunch = true
        val e = connectError(CastJob.Media)
        assertTrue("$e", e is CastError.NotSupported)
        assertTrue(e.detail!!, e.detail!!.startsWith("CC1AD845 APP_UNAVAILABLE; LAUNCH -> LAUNCH_ERROR USER_NOT_ALLOWED; receiver "))
    }

    @Test fun unavailableAppColdStartingIsWaitedFor() = runBlocking {
        // A receiver that called the app unavailable but takes a while to start it: the ordinary launch timeout
        // applies, so the late answer is taken, not left to come up over the protocol the core fell back to.
        receiver.unavailableApps = setOf(CastApps.DEFAULT_MEDIA_RECEIVER)
        receiver.launchDelayMs = 1_000
        val c = connect(CastJob.Media)
        assertEquals(LinkState.Connected, c.link.value)
        assertEquals(1, sent("LAUNCH").size)
        assertEquals(CastResult.Done, c.load(media))
        c.close()
    }

    @Test fun unavailableAppNeverAnsweredUsesTheOrdinaryLaunchTimeout() = runBlocking {
        receiver.unavailableApps = setOf(CastApps.DEFAULT_MEDIA_RECEIVER)
        receiver.ignoreLaunch = true
        val slow = GoogleCastProtocol(
            opener = { host, port -> Socket(host, port).let { CastStreams(it.getInputStream(), it.getOutputStream(), it) } },
            clock = { clockMs },
            timing = fastTiming.copy(launchTimeoutMs = 500),
        )
        val d = device(receiver.listen())
        val e = (slow.connect(d, d.endpoints[0], Ctx(CastJob.Media)) as CastResult.Err).error
        assertTrue("$e", e is CastError.NotSupported)
        assertTrue(e.detail!!, e.detail!!.startsWith("CC1AD845 APP_UNAVAILABLE; LAUNCH -> no answer in 500 ms; receiver "))
        assertEquals(1, sent("LAUNCH").size)
    }

    @Test fun receiverStatusSummary() {
        val st = ReceiverStatus.parse(
            mapOf(
                "applications" to listOf(mapOf("appId" to "E8C28D3C", "displayName" to "Backdrop", "isIdleScreen" to true)),
                "isActiveInput" to false,
                "userEq" to emptyMap<String, Any?>(),
            ),
        )
        assertEquals(listOf("userEq"), st.otherKeys)
        assertEquals("receiver isStandBy=? isActiveInput=false apps=[E8C28D3C Backdrop idle] +userEq", st.summary())
    }

    @Test fun launchNotFoundIsNotSupported() = runBlocking {
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "NOT_FOUND")
        val e = connectError(CastJob.Mirror)
        assertTrue("$e", e is CastError.NotSupported)
        assertTrue(e.detail!!, e.detail!!.startsWith("LAUNCH_ERROR NOT_FOUND 0F5096E8"))
        assertEquals(1, sent("LAUNCH").size)
    }

    @Test fun unansweredAvailabilityStillLaunches() = runBlocking {
        receiver.answerAvailability = false
        val c = connect(CastJob.Media)
        assertEquals(1, sent("LAUNCH").size)
        c.close()
    }

    @Test fun cancelledLaunchIsRetriedOnce() = runBlocking {
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "CANCELLED")
        val c = connect(CastJob.Media)
        assertEquals(2, sent("LAUNCH").size)
        c.close()
    }

    @Test fun cancelledTwiceFails() = runBlocking {
        repeat(2) { receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "CANCELLED") }
        val e = connectError(CastJob.Media)
        assertTrue("$e", e is CastError.Failed)
        assertEquals(2, sent("LAUNCH").size)
    }

    @Test fun invalidLaunchIsRetriedInTheBareForm() = runBlocking {
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "BAD_PARAMETER")
        val c = connect(CastJob.Mirror)
        val launches = sent("LAUNCH")
        assertEquals(2, launches.size)
        assertNotNull(launches[0]["supportedAppTypes"])
        assertEquals(setOf("type", "requestId", "appId"), launches[1].keys)
        c.close()
    }

    @Test fun waitsWhileTheTvAsksItsUser() = runBlocking {
        // Approval comes after launchTimeoutMs (2 s) but within authorizationTimeoutMs.
        receiver.approveAfterMs = 2_600
        val c = connect(CastJob.Mirror)
        assertEquals(LinkState.Connected, c.link.value)
        c.close()
    }

    @Test fun launchErrorMapping() {
        fun e(type: String?, reason: String?, ext: String? = null, err: String? = null) =
            GoogleCastProtocol.launchError(type, reason, ext, err, "0F5096E8")
        assertEquals(CastError.NotSupported("LAUNCH_ERROR NOT_FOUND 0F5096E8"), e("LAUNCH_ERROR", "NOT_FOUND"))
        assertEquals(CastError.NotSupported("LAUNCH_ERROR NOT_ALLOWED 0F5096E8"), e("LAUNCH_ERROR", "NOT_ALLOWED"))
        assertEquals(CastError.NotSupported("INVALID_REQUEST INVALID_COMMAND 0F5096E8"), e("INVALID_REQUEST", "INVALID_COMMAND"))
        assertEquals(CastError.Refused("LAUNCH_ERROR USER_NOT_ALLOWED 0F5096E8"), e("LAUNCH_ERROR", null, "USER_NOT_ALLOWED"))
        assertTrue(e("LAUNCH_ERROR", null, "USER_NOTIFICATIONS_DISABLED") is CastError.Refused)
        assertTrue(e("LAUNCH_ERROR", "CAST_INIT_TIMEOUT") is CastError.Timeout)
        assertEquals(CastError.Refused("LAUNCH_ERROR boom 0F5096E8"), e("LAUNCH_ERROR", null, null, "boom"))
        assertEquals(AppAvailability.Unavailable, GoogleCastProtocol.availabilityOf(mapOf("availability" to mapOf("0F5096E8" to "APP_UNAVAILABLE")), "0F5096E8"))
        assertEquals(AppAvailability.Unknown, GoogleCastProtocol.availabilityOf(mapOf("requestId" to 3), "0F5096E8"))
    }

    @Test fun unreachableReceiver() = runBlocking {
        val closedPort = java.net.ServerSocket(0).use { it.localPort }
        val d = device(0).copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "127.0.0.1", closedPort, setOf(Capability.Video))))
        val r = protocol.connect(d, d.endpoints[0], Ctx(CastJob.Media))
        assertTrue("$r", (r as CastResult.Err).error is CastError.Unreachable)
    }

    @Test fun silentReceiverTimesOut() = runBlocking {
        receiver.answerRequests = false
        val d = device(receiver.listen())
        val r = protocol.connect(d, d.endpoints[0], Ctx(CastJob.Media))
        assertTrue("$r", (r as CastResult.Err).error is CastError.Timeout)
    }

    @Test fun missedPongsLoseTheLink() = runBlocking {
        val c = connect(CastJob.Media)
        receiver.silent = true
        val st = withTimeout(3_000) { c.link.first { it is LinkState.Lost } }
        assertTrue((st as LinkState.Lost).error is CastError.LinkLost)
        assertTrue(st.error.retryable)
        c.close()
    }

    @Test fun droppedSocketLosesTheLink() = runBlocking {
        val c = connect(CastJob.Media)
        receiver.dropConnection()
        val st = withTimeout(3_000) { c.link.first { it is LinkState.Lost } }
        assertTrue((st as LinkState.Lost).error is CastError.LinkLost)
    }

    @Test fun theReceiverEndingTheAppClosesTheLink() = runBlocking {
        val c = connect(CastJob.Media)
        // Another sender (or the TV's remote) stops the app: RECEIVER_STATUS without our session.
        receiver.otherApp = "233637DE" to "YouTube"
        receiver.send("receiver-0", "*", Ns.RECEIVER, receiver.receiverStatus(0).let { m ->
            @Suppress("UNCHECKED_CAST")
            val status = (m["status"] as Map<String, Any?>).toMutableMap()
            status["applications"] = listOf(mapOf("appId" to "233637DE", "sessionId" to "other", "transportId" to "other"))
            m + ("status" to status)
        })
        withTimeout(2_000) { c.link.first { it == LinkState.Closed } }
        c.close()
    }

    // Mirroring.

    private class FakeSource : MirrorSource {
        override val bus = FrameBus()
        val keyRequests = AtomicInteger()
        val bitrates = CopyOnWriteArrayList<Int>()
        var request: StreamRequest? = null
        val published = ConcurrentHashMap<Long, ByteArray>() // pts → Annex-B
        private val running = AtomicBoolean(true)
        @Volatile private var wantKey = true
        val sps = byteArrayOf(0x67, 0x42, 0x00, 0x1f)
        val pps = byteArrayOf(0x68, 0xce.toByte(), 0x3c, 0x80.toByte())
        override val stats: StateFlow<CaptureStats> = MutableStateFlow(CaptureStats())

        init {
            bus.keyFrameRequester = { wantKey = true }
        }

        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            this.request = request
            val v = VideoFormat(1280, 720, 30, 4_000_000, sps, pps)
            val a = AudioFormat(48_000, 2, AudioCodec.Aac, Aac.config(48_000, 2), 128_000)
            bus.setVideoFormat(v)
            bus.setAudioFormat(a)
            Thread({
                var pts = System.nanoTime() / 1000
                var n = 0
                while (running.get()) {
                    val key = wantKey
                    wantKey = false
                    val body = ByteArray(if (key) 6000 else 800) { (it + n).toByte() }
                    val au = if (key) byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps + byteArrayOf(0, 0, 0, 1, 0x65) + body
                    else byteArrayOf(0, 0, 0, 1, 0x41) + body
                    published[pts] = au
                    bus.publish(EncodedFrame(Track.Video, au, pts, key))
                    bus.publish(EncodedFrame(Track.Audio, ByteArray(200) { 7 }, pts, true))
                    n++
                    pts += 33_333
                    Thread.sleep(33)
                }
            }, "fake-capture").apply { isDaemon = true; start() }
            return CastResult.Ok(StreamFormat(v, a))
        }

        override fun requestKeyFrame() { keyRequests.incrementAndGet(); wantKey = true }
        override fun setBitrate(bitsPerSecond: Int) { bitrates += bitsPerSecond }
        fun stop() { running.set(false) }
    }

    /** A UDP receiver that reassembles and decrypts the frames of each SSRC. */
    private class UdpReceiver(val offer: () -> JsonObject?) : AutoCloseable {
        val socket = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        val frames = ConcurrentHashMap<Long, MutableMap<Int, ByteArray>>() // ssrc → frame low8 → decrypted
        val packets = CopyOnWriteArrayList<CastRtp.Parsed>()
        val senderReports = AtomicInteger()
        @Volatile var sender: java.net.SocketAddress? = null
        private val parts = HashMap<Pair<Long, Int>, Array<ByteArray?>>()
        private val running = AtomicBoolean(true)

        init {
            Thread({
                val buf = ByteArray(2048)
                while (running.get()) {
                    val p = DatagramPacket(buf, buf.size)
                    try { socket.receive(p) } catch (_: Exception) { return@Thread }
                    sender = p.socketAddress
                    val data = buf.copyOf(p.length)
                    if ((data[1].toInt() and 0xFF) == 200) { senderReports.incrementAndGet(); continue }
                    val r = CastRtp.parse(data) ?: continue
                    packets += r
                    val k = r.ssrc to r.frameIdLow8
                    val arr = parts.getOrPut(k) { arrayOfNulls(r.maxPacketId + 1) }
                    arr[r.packetId] = r.payload
                    if (arr.all { it != null }) {
                        val enc = arr.fold(ByteArray(0)) { a, b -> a + b!! }
                        val stream = offer()!!.obj("offer")!!.objects("supportedStreams").first { it.long("ssrc") == r.ssrc }
                        val crypto = FrameCrypto(hex(stream.str("aesKey")!!), hex(stream.str("aesIvMask")!!))
                        // Frame ids here stay below 256: the low 8 bits are the id.
                        frames.getOrPut(r.ssrc) { ConcurrentHashMap() }[r.frameIdLow8] = crypto.crypt(r.frameIdLow8.toLong(), enc)
                    }
                }
            }, "udp-receiver").apply { isDaemon = true; start() }
        }

        fun reply(b: ByteArray) { sender?.let { socket.send(DatagramPacket(b, b.size, it)) } }

        override fun close() { running.set(false); socket.close() }

        companion object {
            fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }

    private fun waitFor(ms: Long = 3_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > end) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @Test fun mirrorsWithCastStreaming() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource()
        try {
            val ctx = Ctx(CastJob.Mirror)
            val c = connect(CastJob.Mirror, ctx)
            assertTrue(c.capabilities.mirror)
            val launch = receiver.received.first { parseJsonObject(it.payloadUtf8)?.str("type") == "LAUNCH" }
            assertEquals(CastApps.MIRRORING, parseJsonObject(launch.payloadUtf8)!!.str("appId"))

            assertEquals(CastResult.Done, c.startMirroring(source))
            // The ANSWER's constraints reached the capture.
            val req = source.request!!
            assertEquals(1280, req.maxWidth); assertEquals(720, req.maxHeight); assertEquals(30, req.maxFps)
            assertEquals(6_000_000, req.maxBitrate); assertEquals(1, req.keyFrameIntervalS); assertEquals(AudioCodec.Aac, req.audio)

            val streams = receiver.offer!!.obj("offer")!!.objects("supportedStreams")
            val videoSsrc = streams.first { it.str("type") == "video_source" }.long("ssrc")!!
            val audioSsrc = streams.first { it.str("type") == "audio_source" }.long("ssrc")!!
            waitFor(what = "video frames") { (udp.frames[videoSsrc]?.size ?: 0) >= 5 }
            waitFor(what = "audio frames") { (udp.frames[audioSsrc]?.size ?: 0) >= 3 }
            // Frame 0 is the key frame the session started with: byte-identical once decrypted.
            val first = udp.frames[videoSsrc]!![0]!!
            assertTrue(source.published.values.any { it.contentEquals(first) })
            assertEquals(0x67, first[4].toInt()) // SPS first.
            val firstPacket = udp.packets.first { it.ssrc == videoSsrc && it.frameIdLow8 == 0 }
            assertTrue(firstPacket.keyFrame)
            assertEquals(96, firstPacket.payloadType)
            assertEquals(127, udp.packets.first { it.ssrc == audioSsrc }.payloadType)
            // Audio frames carry ADTS headers.
            val audio = udp.frames[audioSsrc]!![0]!!
            assertEquals(0xFF, audio[0].toInt() and 0xFF); assertEquals(207, audio.size)
            waitFor(what = "sender reports") { udp.senderReports.get() >= 2 }

            // The receiver lost packet 1 of frame 0: it is sent again.
            val receiverVideoSsrc = videoSsrc + 1
            fun feedback(cp: Int, nack: Triple<Int, Int, Int>?): ByteArray {
                val b = ArrayList<Int>()
                val words = 4 + if (nack != null) 1 else 0
                b += listOf(0x80 or 15, 206, 0, words)
                for (x in listOf(receiverVideoSsrc, videoSsrc)) for (s in listOf(24, 16, 8, 0)) b += ((x ushr s) and 0xFF).toInt()
                b += listOf('C'.code, 'A'.code, 'S'.code, 'T'.code, cp, if (nack != null) 1 else 0, 0, 120)
                nack?.let { (f, p, bits) -> b += listOf(f, p ushr 8, p and 0xFF, bits) }
                return ByteArray(b.size) { b[it].toByte() }
            }
            val before = udp.packets.count { it.ssrc == videoSsrc && it.frameIdLow8 == 0 && it.packetId == 1 }
            udp.reply(feedback(0xFF, Triple(0, 1, 0)))
            waitFor(what = "retransmission") { udp.packets.count { it.ssrc == videoSsrc && it.frameIdLow8 == 0 && it.packetId == 1 } > before }
            // Feedback with the playout delay becomes the measured latency.
            waitFor(what = "latency") { c.mirrorStats.value.latencyMs == 120 }

            // Picture loss once the key frame is acknowledged: a key frame is asked of the capture.
            val keysBefore = source.keyRequests.get()
            val lastLow8 = udp.packets.last { it.ssrc == videoSsrc }.frameIdLow8
            udp.reply(feedback(lastLow8, null))
            Thread.sleep(50)
            val pli = ArrayList<Int>().apply {
                addAll(listOf(0x81, 206, 0, 2))
                for (x in listOf(receiverVideoSsrc, videoSsrc)) for (s in listOf(24, 16, 8, 0)) add(((x ushr s) and 0xFF).toInt())
            }
            udp.reply(ByteArray(pli.size) { pli[it].toByte() })
            waitFor(what = "key frame request") { source.keyRequests.get() > keysBefore }

            // Paused: no new frame leaves, the reports go on.
            assertEquals(CastResult.Done, c.setMirrorPaused(true))
            Thread.sleep(100)
            val count = udp.packets.size
            val videoCount = udp.packets.count { it.ssrc == videoSsrc }
            val reports = udp.senderReports.get()
            Thread.sleep(1_100)
            assertEquals("no frames while paused", videoCount, udp.packets.count { it.ssrc == videoSsrc })
            assertTrue(udp.senderReports.get() > reports)
            assertEquals(CastResult.Done, c.setMirrorPaused(false))
            waitFor(what = "frames after resume") { udp.packets.size > count + 5 }

            c.stopMirroring()
            c.close()
            assertNotNull(receiver.next { it.namespace == Ns.RECEIVER && parseJsonObject(it.payloadUtf8)?.str("type") == "STOP" })
        } finally {
            source.stop()
            udp.close()
        }
    }

    @Test fun mirroringLinkIsLostWhenTheReceiverStopsAnsweringRtcp() = runBlocking {
        val udp = DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)) // Never answers.
        receiver.udpPort = udp.localPort
        val source = FakeSource()
        try {
            val c = connect(CastJob.Mirror)
            assertEquals(CastResult.Done, c.startMirroring(source))
            val st = withTimeout(5_000) { c.link.first { it is LinkState.Lost } }
            assertTrue((st as LinkState.Lost).error is CastError.LinkLost)
            c.close()
        } finally {
            source.stop()
            udp.close()
        }
    }

    @Test fun answerWithoutVideoIsNotSupported() = runBlocking {
        receiver.answerResult = { o ->
            mapOf("type" to "ANSWER", "seqNum" to o.int("seqNum"), "result" to "ok",
                "answer" to mapOf("udpPort" to 9, "sendIndexes" to listOf(0), "ssrcs" to listOf(1)))
        }
        val c = connect(CastJob.Mirror)
        val r = c.startMirroring(FakeSource())
        assertTrue("$r", (r as CastResult.Err).error is CastError.NotSupported)
        c.close()
    }

    @Test fun errorAnswerIsRetriedVideoOnlyThenNotSupported() = runBlocking {
        val offers = CopyOnWriteArrayList<JsonObject>()
        receiver.answerResult = { o ->
            offers += o
            mapOf("type" to "ANSWER", "seqNum" to o.int("seqNum"), "result" to "error",
                "error" to mapOf("code" to 18, "description" to "Failed to select any streams from OFFER"))
        }
        val c = connect(CastJob.Mirror)
        val r = c.startMirroring(FakeSource())
        val e = (r as CastResult.Err).error
        assertTrue("$e", e is CastError.NotSupported)
        assertEquals("ANSWER error 18: Failed to select any streams from OFFER (video only OFFER)", e.detail)
        assertEquals(2, offers.size)
        assertEquals(listOf("audio_source", "video_source"), offers[0].obj("offer")!!.objects("supportedStreams").mapNotNull { it.str("type") }.sorted())
        assertEquals(listOf("video_source"), offers[1].obj("offer")!!.objects("supportedStreams").map { it.str("type") })
        c.close()
    }

    @Test fun videoOnlyOfferAfterAnAudioRefusal() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        receiver.answerResult = { o ->
            val types = o.obj("offer")!!.objects("supportedStreams").map { it.str("type") }
            if ("audio_source" in types) mapOf("type" to "ANSWER", "seqNum" to o.int("seqNum"), "result" to "error",
                "error" to mapOf("code" to 18, "description" to "Failed to select any streams from OFFER"))
            else receiver.defaultAnswer(o)
        }
        val source = FakeSource()
        try {
            val c = connect(CastJob.Mirror)
            assertEquals(CastResult.Done, c.startMirroring(source))
            assertEquals(null, source.request!!.audio)
            c.close()
        } finally {
            source.stop()
            udp.close()
        }
    }

    @Test fun interruptedAnswerIsFailed() {
        val e = GoogleCastConnection.answerError(CastStreaming.AnswerResult.Error(7, "Received a new OFFER before negotiation could complete."), true)
        assertTrue("$e", e is CastError.Failed)
    }
}
