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
import com.allcast.cast.CastResult
import com.allcast.cast.PauseCard
import com.allcast.cast.ConnectStep
import com.allcast.cast.LinkHealth
import com.allcast.cast.LinkState
import com.allcast.cast.MirrorSource
import com.allcast.cast.PhotoLimits
import com.allcast.cast.RunningApp
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.cast.CastJournal
import com.allcast.cast.TvAnswer
import com.allcast.cast.VideoMode
import com.allcast.data.AppSettings
import com.allcast.discovery.CastReceiverStatus
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.VideoCodec
import com.allcast.cast.HevcMemory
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The whole protocol against a fake receiver on loopback: connect, launch, load, status, stop, mirror, loss. */
class GoogleCastLoopbackTest {
    private val receiver = FakeCastReceiver()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val statuses = CopyOnWriteArrayList<Pair<String, CastReceiverStatus>>()
    /** The connections opened to the receiver. */
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val fastTiming = GoogleCastProtocol.Timing(
        channel = CastChannel.Timing(pingIntervalMs = 100, lostAfterMs = 600, requestTimeoutMs = 2_000),
        availabilityTimeoutMs = 300, launchTimeoutMs = 2_000, authorizationTimeoutMs = 6_000, answerTimeoutMs = 2_000, firstFrameTimeoutMs = 3_000,
        rtcpTimeoutMs = 2_000, cancelledLaunchMs = 1_500,
    )
    private val protocol = protocol(fastTiming)

    private fun protocol(timing: GoogleCastProtocol.Timing) = GoogleCastProtocol(
        opener = { host, port -> Socket(host, port).also { sockets += it }.let { CastStreams(it.getInputStream(), it.getOutputStream(), it) } },
        timing = timing,
        onReceiverStatus = { id, st -> statuses += id to st },
    )

    private inner class Ctx(override val settings: AppSettings = AppSettings()) : CastContext {
        val steps = CopyOnWriteArrayList<ConnectStep>()
        val journal = CopyOnWriteArrayList<String>()
        override fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) { journal += "${step.name} ${outcome.name} $detail" }
        override val android: Context get() = error("no Android context in JVM tests")
        override val scope: CoroutineScope get() = this@GoogleCastLoopbackTest.scope
        override val localAddress: String = "127.0.0.1"
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? = null
        /** What was running when the protocol asked, in order, and the answer. */
        val replacing = CopyOnWriteArrayList<RunningApp?>()
        var answer: suspend (RunningApp?) -> CastError? = { null }
        override suspend fun replacing(app: RunningApp?): CastError? { replacing += app; return answer(app) }
        override suspend fun http(): CastResult<HttpLease> = CastResult.Err(CastError.NoWifi)
    }

    private fun device(port: Int) = Device(
        id = "cast:abc", name = "Freebox", kind = DeviceKind.SetTopBox,
        endpoints = listOf(Endpoint(Protocol.GoogleCast, "127.0.0.1", port, setOf(Capability.Mirror), attributes = mapOf("castId" to "abc"))),
    )

    private suspend fun connect(ctx: Ctx = Ctx(), with: GoogleCastProtocol = protocol): CastConnection {
        val d = device(receiver.listen())
        val r = with.connect(d, d.endpoints[0], ctx)
        assertTrue("connect: $r", r is CastResult.Ok)
        return (r as CastResult.Ok).value
    }

    @org.junit.Before fun forgetHevc() {
        HevcMemory.clear()
    }

    @After fun tearDown() {
        HevcMemory.clear()
        receiver.close()
        scope.cancel()
    }

    @Test fun connectLaunchAndClose() = runBlocking {
        receiver.otherApp = "233637DE" to "YouTube"
        val ctx = Ctx()
        val c = connect(ctx)
        assertEquals(listOf(ConnectStep.Found, ConnectStep.Encrypted), ctx.steps)
        assertEquals(LinkState.Connected, c.link.value)
        // Discovery heard what ran before Allcast launched its app.
        assertEquals("abc", statuses.single().first)
        assertEquals(CastReceiverStatus(standBy = false, appRunning = true, appName = "YouTube"), statuses.single().second)
        // The virtual connections: receiver-0, then the app's transport.
        // (The fake reads on its own thread: wait until the transport's CONNECT has landed.)
        assertNotNull(receiver.next { it.namespace == Ns.CONNECTION && it.destinationId == "transport-1" })
        assertEquals(listOf("receiver-0", "transport-1"), receiver.received.filter { it.namespace == Ns.CONNECTION }.map { it.destinationId })
        val launch = receiver.received.first { parseJsonObject(it.payloadUtf8)?.str("type") == "LAUNCH" }
        assertEquals(CastApps.MIRRORING, parseJsonObject(launch.payloadUtf8)!!.str("appId"))

        c.close()
        assertEquals(LinkState.Closed, c.link.value)
        // The mirroring receiver was stopped, then the virtual connections closed.
        assertNotNull(receiver.next { parseJsonObject(it.payloadUtf8)?.str("type") == "STOP" && it.namespace == Ns.RECEIVER })
        assertNotNull(receiver.next { parseJsonObject(it.payloadUtf8)?.str("type") == "CLOSE" })
        c.close() // Idempotent.
    }

    private fun sent(type: String) = receiver.received.mapNotNull { m -> parseJsonObject(m.payloadUtf8)?.takeIf { it.str("type") == type } }

    private suspend fun connectError(): CastError {
        val d = device(receiver.listen())
        val r = protocol.connect(d, d.endpoints[0], Ctx())
        assertTrue("$r", r is CastResult.Err)
        return (r as CastResult.Err).error
    }

    @Test fun refusedOnTheTvIsRefused() = runBlocking {
        receiver.refuseLaunch = true
        val e = connectError()
        assertTrue("$e", e is CastError.Refused)
        assertEquals("LAUNCH_ERROR USER_NOT_ALLOWED 0F5096E8", e.detail)
    }

    @Test fun asksAvailabilityThenLaunchesLikeChrome() = runBlocking {
        val c = connect()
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
        receiver.unavailableApps = setOf(CastApps.MIRRORING)
        val c = connect()
        assertEquals(LinkState.Connected, c.link.value)
        assertEquals(1, sent("LAUNCH").size)
        c.close()
    }

    /** What somebody watches is not for the journal, a launch turned down included. */
    @Test fun anotherAppsNameIsNotInTheError() = runBlocking {
        receiver.unavailableApps = setOf(CastApps.MIRRORING, CastApps.ANDROID_MIRRORING)
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "NOT_FOUND")
        receiver.otherApp = "233637DE" to "YouTube"
        val e = connectError()
        assertTrue(e.detail!!, e.detail!!.contains("apps=[233637DE]"))
    }

    @Test fun unavailableAndLaunchErrorIsNotSupportedWithBothAnswers() = runBlocking {
        receiver.unavailableApps = setOf(CastApps.MIRRORING, CastApps.ANDROID_MIRRORING)
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "NOT_FOUND")
        receiver.otherApp = "E8C28D3C" to "Backdrop"
        receiver.extraStatus = mapOf("userEq" to emptyMap<String, Any>())
        val e = connectError()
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
        receiver.unavailableApps = setOf(CastApps.MIRRORING)
        receiver.refuseLaunch = true
        val e = connectError()
        assertTrue("$e", e is CastError.NotSupported)
        assertTrue(e.detail!!, e.detail!!.startsWith("0F5096E8 APP_UNAVAILABLE; LAUNCH -> LAUNCH_ERROR USER_NOT_ALLOWED; 674A0243 APP_AVAILABLE; receiver "))
    }

    @Test fun unavailableAppColdStartingIsWaitedFor() = runBlocking {
        // A receiver that called the app unavailable but takes a while to start it: the ordinary launch timeout
        // applies, so the late answer is taken, not left to come up over the protocol the core fell back to.
        receiver.unavailableApps = setOf(CastApps.MIRRORING)
        receiver.launchDelayMs = 1_000
        val c = connect()
        assertEquals(LinkState.Connected, c.link.value)
        assertEquals(1, sent("LAUNCH").size)
        c.close()
    }

    @Test fun unavailableAppNeverAnsweredUsesTheOrdinaryLaunchTimeout() = runBlocking {
        receiver.unavailableApps = setOf(CastApps.MIRRORING)
        receiver.ignoreLaunch = true
        val slow = GoogleCastProtocol(
            opener = { host, port -> Socket(host, port).let { CastStreams(it.getInputStream(), it.getOutputStream(), it) } },
            timing = fastTiming.copy(launchTimeoutMs = 500),
        )
        val d = device(receiver.listen())
        val e = (slow.connect(d, d.endpoints[0], Ctx()) as CastResult.Err).error
        assertTrue("$e", e is CastError.NotSupported)
        assertTrue(e.detail!!, e.detail!!.startsWith("0F5096E8 APP_UNAVAILABLE; LAUNCH -> no answer in 500 ms; 674A0243 "))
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
        val e = connectError()
        assertTrue("$e", e is CastError.NotSupported)
        assertTrue(e.detail!!, e.detail!!.startsWith("LAUNCH_ERROR NOT_FOUND 0F5096E8"))
        assertEquals(1, sent("LAUNCH").size)
    }

    @Test fun unansweredAvailabilityStillLaunches() = runBlocking {
        receiver.answerAvailability = false
        val c = connect()
        assertEquals(1, sent("LAUNCH").size)
        c.close()
    }

    @Test fun cancelledLaunchIsRetriedOnce() = runBlocking {
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "CANCELLED")
        val c = connect()
        assertEquals(2, sent("LAUNCH").size)
        c.close()
    }

    @Test fun cancelledTwiceFails() = runBlocking {
        repeat(2) { receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "CANCELLED") }
        val e = connectError()
        assertTrue("$e", e is CastError.Failed)
        assertEquals(2, sent("LAUNCH").size)
    }

    @Test fun invalidLaunchIsRetriedInTheBareForm() = runBlocking {
        receiver.launchReplies += mapOf("type" to "LAUNCH_ERROR", "reason" to "BAD_PARAMETER")
        val c = connect()
        val launches = sent("LAUNCH")
        assertEquals(2, launches.size)
        assertNotNull(launches[0]["supportedAppTypes"])
        assertEquals(setOf("type", "requestId", "appId"), launches[1].keys)
        c.close()
    }

    @Test fun waitsWhileTheTvAsksItsUser() = runBlocking {
        // Approval comes after launchTimeoutMs (2 s) but within authorizationTimeoutMs.
        receiver.approveAfterMs = 2_600
        val c = connect()
        assertEquals(LinkState.Connected, c.link.value)
        c.close()
    }

    /** Nobody answers the TV's question: told apart from a TV that does not answer, so the message says what to do. */
    @Test fun nobodyAnswersTheTvsQuestion() = runBlocking {
        receiver.approveAfterMs = 10_000
        val impatient = GoogleCastProtocol(
            opener = { host, port -> Socket(host, port).let { CastStreams(it.getInputStream(), it.getOutputStream(), it) } },
            timing = fastTiming.copy(launchTimeoutMs = 500, authorizationTimeoutMs = 700),
        )
        val d = device(receiver.listen())
        val error = (impatient.connect(d, d.endpoints[0], Ctx()) as CastResult.Err).error
        assertEquals(CastError.Timeout("LAUNCH ${CastApps.MIRRORING} USER_PENDING_AUTHORIZATION", CastError.Why.Unanswered), error)
    }

    /** An app that never comes up, without a question on the TV, has no such reason. */
    @Test fun anAppThatNeverComesUpTimesOut() = runBlocking {
        receiver.ignoreLaunch = true
        assertEquals(CastError.Timeout("LAUNCH ${CastApps.MIRRORING}"), connectError())
    }

    // « Annuler » while the TV launches the app.

    /** Connects and cancels once the receiver got LAUNCH ([then]: right after); how long the cancelled connect took to end (ms). */
    private suspend fun cancelDuringLaunch(then: (launch: JsonObject) -> Unit = {}): Long {
        val d = device(receiver.listen())
        val call = scope.async { protocol.connect(d, d.endpoints[0], Ctx()) }
        val launch = receiver.next { parseJsonObject(it.payloadUtf8)?.str("type") == "LAUNCH" }
        assertNotNull(launch)
        val from = System.nanoTime()
        call.cancel()
        then(parseJsonObject(launch!!.payloadUtf8)!!)
        call.join()
        return (System.nanoTime() - from) / 1_000_000
    }

    private val youtube = RunningApp("YouTube", "233637DE")

    /** Somebody's app runs: nothing is launched before the answer, and a no closes the connection, the app untouched. */
    @Test fun nothingIsLaunchedBeforeTheAnswer() = runBlocking {
        receiver.otherApp = "233637DE" to "YouTube"
        val ctx = Ctx()
        var sentBefore: List<String?>? = null
        ctx.answer = {
            delay(200)
            sentBefore = receiver.received.mapNotNull { m -> parseJsonObject(m.payloadUtf8)?.str("type") }.filter { it != "PING" && it != "PONG" }
            CastError.NotReplaced()
        }
        val d = device(receiver.listen())
        assertEquals(CastResult.Err(CastError.NotReplaced()), protocol.connect(d, d.endpoints[0], ctx))
        assertEquals(listOf(youtube), ctx.replacing)
        assertEquals(listOf("CONNECT", "GET_STATUS"), sentBefore)
        assertTrue(sockets.single().isClosed)
        assertEquals(emptyList<Any>(), sent("LAUNCH") + sent("STOP"))
    }

    /** Another app came up while the user was answering about the first one. */
    @Test fun anAppThatCameUpMeanwhileIsAskedAbout() = runBlocking {
        receiver.otherApp = "233637DE" to "YouTube"
        val ctx = Ctx()
        ctx.answer = { receiver.otherApp = "CA5E8412" to "Netflix"; null }
        connect(ctx).close()
        assertEquals(listOf(youtube, RunningApp("Netflix", "CA5E8412")), ctx.replacing)
        assertEquals(1, sent("LAUNCH").size)
    }

    @Test fun theIdleScreenIsNobodys() = runBlocking {
        receiver.otherApp = CastApps.BACKDROP to "Backdrop"
        val ctx = Ctx()
        connect(ctx).close()
        assertEquals(listOf<RunningApp?>(null), ctx.replacing)
    }

    private suspend fun inUse() = protocol.inUse(device(receiver.listen()).endpoints[0], null)

    /** GET_STATUS alone: no challenge, no app joined, launched or stopped. */
    @Test fun askingTheTvInterruptsNothing() = runBlocking {
        receiver.otherApp = "233637DE" to "Casting: YouTube"
        assertEquals(TvAnswer.Runs(youtube), inUse())
        assertTrue(sockets.single().isClosed)
        assertEquals(setOf("receiver-0"), receiver.received.map { it.destinationId }.toSet())
        assertEquals(listOf("CONNECT", "GET_STATUS"), receiver.received.mapNotNull { m -> parseJsonObject(m.payloadUtf8)?.str("type") }.filter { it != "PING" && it != "PONG" })
        assertTrue(receiver.received.none { it.namespace == DeviceAuth.NAMESPACE })
        assertEquals("abc" to true, statuses.single().let { it.first to it.second.appRunning })
    }

    @Test fun aTvWithNothingOrItsIdleScreenIsFree() = runBlocking {
        assertEquals(TvAnswer.Free, inUse())
        receiver.close()
        FakeCastReceiver().use2 { r ->
            r.otherApp = "ABCDEF01" to "Ambient"
            r.otherIdle = true
            assertEquals(TvAnswer.Free, protocol.inUse(device(r.listen()).endpoints[0], null))
        }
    }

    /** Its screen is off: the app left on it is nobody's, and the TV's card says standby rather than in use. */
    @Test fun aTvInStandbyIsFree() = runBlocking {
        receiver.otherApp = "233637DE" to "YouTube"
        receiver.standBy = true
        assertEquals(TvAnswer.Free, inUse())
        assertEquals(CastReceiverStatus(standBy = true, appRunning = false), statuses.single().second)
    }

    @Test fun aTvThatDoesNotAnswerIsSilent() = runBlocking {
        receiver.silent = true
        assertEquals(TvAnswer.Silent, inUse())
        val gone = java.net.ServerSocket(0).use { it.localPort }
        assertEquals(TvAnswer.Silent, protocol.inUse(device(gone).endpoints[0], null))
    }

    private inline fun FakeCastReceiver.use2(body: (FakeCastReceiver) -> Unit) = try { body(this) } finally { close() }

    /** Allcast's own mirroring app still there: not somebody else's. */
    @Test fun whatAllcastLaunchedIsNotSomebodyElses() {
        var now = 0L
        val own = OwnLaunches { now }
        fun status(session: String, app: String = CastApps.MIRRORING) = ReceiverStatus(
            listOf(ReceiverApp(app, "Chrome Mirroring", session, "t", false, emptyList())), isStandBy = false, isActiveInput = true,
            volumeLevel = null, muted = null, volumeControl = null,
        )
        assertNotNull(own.other(status("a"), "tv"))
        own.launching("tv")
        assertNull(own.other(status("a"), "tv"))
        assertNotNull(own.other(status("a"), "elsewhere"))
        assertNotNull(own.other(status("a", "233637DE"), "tv"))
        own.launched("tv", "a")
        assertNull(own.other(status("a"), "tv"))
        assertNotNull(own.other(status("b"), "tv"))
        own.launching("tv")
        now = 61_000
        assertNotNull(own.other(status("b"), "tv"))
        own.launching("tv")
        own.refused("tv")
        assertNotNull(own.other(status("b"), "tv"))
    }

    /** The app comes up after the user gave up: it is stopped, not left on the TV with nobody behind it. */
    @Test fun aCancelledLaunchIsStoppedOnceTheAppComesUp() = runBlocking {
        receiver.launchDelayMs = 400
        cancelDuringLaunch()
        assertEquals(listOf("session-1"), sent("STOP").map { it.str("sessionId") })
        assertEquals(emptyList<Any>(), receiver.receiverStatus().obj("status")!!.objects("applications"))
    }

    /** The mirroring app ran before LAUNCH (another sender's), which joined it: not Allcast's to stop, nor to wait for. */
    @Test fun aCancelledLaunchThatJoinedARunningSessionLeavesIt() = runBlocking {
        receiver.otherApp = CastApps.MIRRORING to "Chrome Mirroring"
        receiver.ignoreLaunch = true
        val ms = cancelDuringLaunch { launch -> receiver.send("receiver-0", "sender-0", Ns.RECEIVER, receiver.receiverStatus(launch.int("requestId"))) }
        assertTrue("$ms ms", ms < fastTiming.cancelledLaunchMs)
        assertEquals(emptyList<Any>(), sent("STOP"))
    }

    @Test fun aCancelledLaunchNeverAnsweredIsWaitedForBriefly() = runBlocking {
        receiver.ignoreLaunch = true
        val ms = cancelDuringLaunch()
        assertTrue("$ms ms", ms in fastTiming.cancelledLaunchMs - 100..fastTiming.cancelledLaunchMs + 1_500)
        assertEquals(emptyList<Any>(), sent("STOP"))
    }

    /** Started again at once: the new LAUNCH waits for the cancelled one's STOP, which would end the app it joins. */
    @Test fun aNewLaunchWaitsUntilTheCancelledOneIsStopped() = runBlocking {
        receiver.launchDelayMs = 700
        FakeCastReceiver().use { second ->
            val d = device(second.listen())
            var stoppedFirst = false
            cancelDuringLaunch {
                scope.launch { protocol.connect(d, d.endpoints[0], Ctx()) }
                assertNotNull(second.next(5_000) { parseJsonObject(it.payloadUtf8)?.str("type") == "LAUNCH" })
                stoppedFirst = sent("STOP").isNotEmpty()
            }
            assertTrue(stoppedFirst)
        }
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
        val d = device(0).copy(endpoints = listOf(Endpoint(Protocol.GoogleCast, "127.0.0.1", closedPort, setOf(Capability.Mirror))))
        val r = protocol.connect(d, d.endpoints[0], Ctx())
        assertTrue("$r", (r as CastResult.Err).error is CastError.Unreachable)
    }

    @Test fun silentReceiverTimesOut() = runBlocking {
        receiver.answerRequests = false
        val d = device(receiver.listen())
        val r = protocol.connect(d, d.endpoints[0], Ctx())
        assertTrue("$r", (r as CastResult.Err).error is CastError.Timeout)
    }

    @Test fun missedPongsLoseTheLink() = runBlocking {
        val c = connect()
        receiver.silent = true
        val st = withTimeout(3_000) { c.link.first { it is LinkState.Lost } }
        assertTrue((st as LinkState.Lost).error is CastError.LinkLost)
        assertTrue(st.error.retryable)
        c.close()
    }

    @Test fun droppedSocketLosesTheLink() = runBlocking {
        val c = connect()
        receiver.dropConnection()
        val st = withTimeout(3_000) { c.link.first { it is LinkState.Lost } }
        assertTrue((st as LinkState.Lost).error is CastError.LinkLost)
    }

    @Test fun theReceiverEndingTheAppClosesTheLink() = runBlocking {
        val c = connect()
        anotherAppRuns()
        withTimeout(2_000) { c.link.first { it == LinkState.Closed } }
        c.close()
    }

    /** Another sender (or the TV's remote) stops the app: RECEIVER_STATUS without our session. */
    private fun anotherAppRuns() {
        receiver.otherApp = "233637DE" to "YouTube"
        receiver.send("receiver-0", "*", Ns.RECEIVER, receiver.receiverStatus(0).let { m ->
            @Suppress("UNCHECKED_CAST")
            val status = (m["status"] as Map<String, Any?>).toMutableMap()
            status["applications"] = listOf(mapOf("appId" to "233637DE", "sessionId" to "other", "transportId" to "other"))
            m + ("status" to status)
        })
    }

    // Mirroring.

    private class FakeSource(
        override val ceiling: VideoMode? = null,
        val sends: VideoMode = VideoMode(1280, 720, 30),
        /** What the phone's hardware HEVC encoder would make; null: none. */
        override val hevcCeiling: VideoMode? = null,
        /** Whether an HEVC encoder starts when asked for. */
        val hevcStarts: Boolean = true,
        /** What a photo's frame may reach beyond the ceilings, in either codec. */
        val photo: VideoMode? = null,
    ) : MirrorSource {
        override fun photoCeiling(codec: VideoCodec) = photo
        override val hevcNote = if (hevcCeiling != null) "HEVC encoder c2.fake.hevc.encoder (hardware)" else "no HEVC hardware encoder: H.264 only"
        override val bus = FrameBus()
        val keyRequests = AtomicInteger()
        val shares = CopyOnWriteArrayList<Double>()
        var request: StreamRequest? = null
        val requests = CopyOnWriteArrayList<StreamRequest>()
        @Volatile var codec = VideoCodec.H264
        private val started = AtomicBoolean(false)
        val vps = byteArrayOf(0x40, 0x01, 0x0c, 0x01)
        val hevcSps = byteArrayOf(0x42, 0x01, 0x01, 0x01)
        val hevcPps = byteArrayOf(0x44, 0x01, 0xc0.toByte())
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
            requests += request
            if (request.videoCodec == VideoCodec.Hevc && !hevcStarts) return CastResult.Err(CastError.CaptureFailed("no encoder"))
            this.request = request
            codec = request.videoCodec
            val hevc = codec == VideoCodec.Hevc
            wantKey = true
            val v = if (hevc) VideoFormat(sends.width, sends.height, sends.fps, 4_000_000, hevcSps, hevcPps, codec = VideoCodec.Hevc, vps = vps)
            else VideoFormat(sends.width, sends.height, sends.fps, 4_000_000, sps, pps)
            val a = AudioFormat(48_000, 2, AudioCodec.Aac, Aac.config(48_000, 2), 128_000)
            bus.setVideoFormat(v)
            bus.setAudioFormat(a)
            if (!started.compareAndSet(false, true)) return CastResult.Ok(StreamFormat(v, a))
            Thread({
                var pts = System.nanoTime() / 1000
                var n = 0
                while (running.get()) {
                    val key = wantKey
                    wantKey = false
                    val body = ByteArray(if (key) 6000 else 800) { (it + n).toByte() }
                    val sc = byteArrayOf(0, 0, 0, 1)
                    val au = when {
                        codec == VideoCodec.Hevc && key -> sc + vps + sc + hevcSps + sc + hevcPps + sc + byteArrayOf(0x28, 0x01) + body
                        codec == VideoCodec.Hevc -> sc + byteArrayOf(0x02, 0x01) + body
                        key -> sc + sps + sc + pps + byteArrayOf(0, 0, 0, 1, 0x65) + body
                        else -> byteArrayOf(0, 0, 0, 1, 0x41) + body
                    }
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
        /** Called with each share, on the caller's thread. */
        @Volatile var onShare: (Double) -> Unit = {}
        override fun setBitrateShare(share: Double) { shares += share; onShare(share) }
        val healths = CopyOnWriteArrayList<LinkHealth>()
        override fun reportLinkHealth(health: LinkHealth) { healths += health }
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

    /**
     * A 4K 60 Hz receiver (its ANSWER's display and H.264 constraints say 3840 × 2160 at 60) and a capture that can make
     * it: 4K and 60 are offered, allowed, asked of the capture, and journaled.
     */
    @Test fun fourKSixtyReceiverGetsFourKSixty() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        receiver.answerResult = { o ->
            val a = receiver.defaultAnswer(o)
            @Suppress("UNCHECKED_CAST")
            val answer = (a["answer"] as Map<String, Any?>) + mapOf(
                "constraints" to mapOf(
                    "audio" to mapOf("maxSampleRate" to 48000, "maxChannels" to 2, "maxBitRate" to 256000),
                    "video" to mapOf("maxDimensions" to mapOf("width" to 3840, "height" to 2160, "frameRate" to "60"), "maxBitRate" to 25_000_000),
                ),
                "display" to mapOf("dimensions" to mapOf("width" to 3840, "height" to 2160, "frameRate" to 60)),
            )
            a + ("answer" to answer)
        }
        val source = FakeSource(ceiling = VideoMode(3840, 2160, 60), sends = VideoMode(3840, 2160, 30))
        try {
            val ctx = Ctx(AppSettings(quality = Quality.High, maxResolution = MaxResolution.P2160))
            val c = connect(ctx)
            assertEquals(CastResult.Done, c.startMirroring(source))
            val video = receiver.offer!!.obj("offer")!!.objects("supportedStreams").first { it.str("type") == "video_source" }
            assertEquals(listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720), video.objects("resolutions").map { it.int("width")!! to it.int("height")!! })
            assertEquals("60000/1000", video.str("maxFrameRate"))
            assertEquals(GoogleCastConnection.MAX_VIDEO_BITRATE_UHD, video.int("maxBitRate"))
            val req = source.request!!
            assertEquals(VideoMode(3840, 2160, 60), VideoMode(req.maxWidth, req.maxHeight, req.maxFps))
            assertEquals(20_000_000, req.maxBitrate)
            assertTrue(ctx.journal.toString(), ctx.journal.any {
                it.startsWith("StartMirroring Ok video: offered H.264 up to 3840×2160@60; receiver allows 3840×2160@60") &&
                    it.contains("capture sends 3840×2160@30 (High, max 2160 lines)")
            })
            c.close()
        } finally {
            source.stop(); udp.close()
        }
    }

    /**
     * « Max » with a 4K60 display whose decoder states 1080p30's pixel rate: the size and the rate stay bounds each, the
     * pixel rate reaches the capture as a budget (it splits it as the quality wants), and the journal says what Max does.
     */
    @Test fun maxGetsTheReceiversPixelRateAsABudget() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        receiver.answerResult = { o ->
            val a = receiver.defaultAnswer(o)
            @Suppress("UNCHECKED_CAST")
            val answer = (a["answer"] as Map<String, Any?>) + mapOf(
                "constraints" to mapOf(
                    "video" to mapOf(
                        "maxDimensions" to mapOf("width" to 3840, "height" to 2160, "frameRate" to 60),
                        "maxPixelsPerSecond" to 1920.0 * 1080 * 30, "maxBitRate" to 20_000_000,
                    ),
                ),
                "display" to mapOf("dimensions" to mapOf("width" to 3840, "height" to 2160, "frameRate" to 60)),
            )
            a + ("answer" to answer)
        }
        val source = FakeSource(ceiling = VideoMode(3840, 2160, 60), sends = VideoMode(1920, 1080, 30))
        try {
            val ctx = Ctx(AppSettings(quality = Quality.Max, maxResolution = MaxResolution.P1080))
            val c = connect(ctx)
            assertEquals(CastResult.Done, c.startMirroring(source))
            val req = source.request!!
            assertEquals(VideoMode(3840, 2160, 60), VideoMode(req.maxWidth, req.maxHeight, req.maxFps))
            assertEquals(1920.0 * 1080 * 30, req.maxPixelsPerSecond!!, 0.0)
            assertTrue(ctx.journal.toString(), ctx.journal.any {
                it.contains("receiver allows 3840×2160@60 (display 3840×2160@60, maxDimensions 3840×2160@60, maxPixelsPerSecond 62208000)") &&
                    it.contains("capture sends 1920×1080@30 (Max, the most the phone and the receiver allow)")
            })
            c.close()
        } finally {
            source.stop(); udp.close()
        }
    }

    /** A 1080p30 receiver: the same capture is asked for 1080p30 at most, whatever it offered. */
    @Test fun hdReceiverBoundsAFourKCapture() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        receiver.answerResult = { o ->
            val a = receiver.defaultAnswer(o)
            @Suppress("UNCHECKED_CAST")
            val answer = (a["answer"] as Map<String, Any?>) + mapOf(
                "constraints" to mapOf("video" to mapOf("maxDimensions" to mapOf("width" to 1920, "height" to 1080, "frameRate" to 30), "maxBitRate" to 10_000_000)),
            )
            a + ("answer" to answer)
        }
        val source = FakeSource(ceiling = VideoMode(3840, 2160, 60), sends = VideoMode(1280, 720, 30))
        try {
            val ctx = Ctx(AppSettings(quality = Quality.Smooth, maxResolution = MaxResolution.P2160))
            val c = connect(ctx)
            assertEquals(CastResult.Done, c.startMirroring(source))
            val req = source.request!!
            assertEquals(VideoMode(1920, 1080, 30), VideoMode(req.maxWidth, req.maxHeight, req.maxFps))
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("receiver allows 1920×1080@30 (maxDimensions 1920×1080@30)") })
            c.close()
        } finally {
            source.stop(); udp.close()
        }
    }

    @Test fun mirrorsWithCastStreaming() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource()
        try {
            val ctx = Ctx()
            val c = connect(ctx)
            assertFalse(c.capabilities.delayedMirror)
            val launch = receiver.received.first { parseJsonObject(it.payloadUtf8)?.str("type") == "LAUNCH" }
            assertEquals(CastApps.MIRRORING, parseJsonObject(launch.payloadUtf8)!!.str("appId"))

            assertEquals(CastResult.Done, c.startMirroring(source))
            // The ANSWER's constraints reached the capture.
            val req = source.request!!
            assertEquals(1280, req.maxWidth); assertEquals(720, req.maxHeight); assertEquals(30, req.maxFps)
            assertEquals(6_000_000, req.maxBitrate); assertEquals(2, req.keyFrameIntervalS); assertEquals(AudioCodec.Aac, req.audio)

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

            // Paused with the TV card: its pictures and the sound go on (a receiver given a lone key frame then
            // nothing keeps the last picture of the screen), each picture on the chain after the one before.
            assertEquals(CastResult.Done, c.setMirrorPaused(true, PauseCard(null)))
            val cardVideo = udp.packets.count { it.ssrc == videoSsrc }
            val cardAudio = udp.packets.count { it.ssrc == audioSsrc }
            Thread.sleep(600)
            assertTrue("card pictures while paused", udp.packets.count { it.ssrc == videoSsrc } > cardVideo + 5)
            assertTrue("sound while paused", udp.packets.count { it.ssrc == audioSsrc } > cardAudio + 5)
            assertEquals(CastResult.Done, c.setMirrorPaused(false))

            c.stopMirroring()
            c.close()
            assertNotNull(receiver.next { it.namespace == Ns.RECEIVER && parseJsonObject(it.payloadUtf8)?.str("type") == "STOP" })
        } finally {
            source.stop()
            udp.close()
        }
    }

    /**
     * Adaptive « Auto » reads the link from the session's figures once a second: the receiver's loss (its Receiver
     * Report), its playout delay and checkpoint (Cast feedback), the packets sent. Fed to AutoQuality, a lossy link
     * steps « Auto » down, as ScreenCapture then does with a new encoder (not runnable on the JVM: MediaCodec).
     */
    @Test fun theLinkHealthReachesTheCaptureAndALossyLinkStepsAutoDown() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource()
        try {
            val c = connect()
            assertEquals(CastResult.Done, c.startMirroring(source))
            val videoSsrc = receiver.offer!!.obj("offer")!!.objects("supportedStreams").first { it.str("type") == "video_source" }.long("ssrc")!!
            waitFor(what = "video frames") { (udp.frames[videoSsrc]?.size ?: 0) >= 5 }
            // A Receiver Report that lost 80/256 (31 %) of the pictures, and the receiver's checkpoint (120 ms playout).
            val rr = ArrayList<Int>().apply {
                addAll(listOf(0x81, 201, 0, 7))
                for (x in listOf(videoSsrc + 1, videoSsrc)) for (sh in listOf(24, 16, 8, 0)) add(((x ushr sh) and 0xFF).toInt())
                addAll(listOf(80, 0, 0, 9, 0, 0, 0, 100, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
            }
            fun lossy() {
                udp.reply(ByteArray(rr.size) { rr[it].toByte() })
                udp.reply(castFeedback(videoSsrc + 1, videoSsrc, udp.packets.last { it.ssrc == videoSsrc }.frameIdLow8))
            }
            lossy()
            waitFor(4_000, "a lossy sample") { source.healths.any { it.lossFraction == 80 && it.playoutDelayMs == 120 } }
            val h = source.healths.last { it.lossFraction == 80 }
            assertTrue("packets counted: $h", (h.packetsSent ?: 0) > 0)
            assertNotNull("in flight measured: $h", h.inFlightMs)

            // The same samples, as the capture's AutoQuality reads them: 1080p60 steps down (paced first). This receiver
            // acknowledges nothing after its one checkpoint, so its media in flight also grows past the playout delay.
            val ladder = listOf(com.allcast.capture.QualityPolicy.Rung(720, 30), com.allcast.capture.QualityPolicy.Rung(1080, 30), com.allcast.capture.QualityPolicy.Rung(1080, 60))
            val auto = com.allcast.capture.AutoQuality(ladder, 2, 0)
            val d = listOf(4_000L, 5_000L).firstNotNullOf { auto.onSample(h, 1.0, it, com.allcast.capture.AutoQuality.Sent(8_000_000, 8_709_120, 60, 60)) } as com.allcast.capture.AutoQuality.Decision.Move
            assertEquals(com.allcast.capture.QualityPolicy.Rung(1080, 30), auto.rung(d.to))
            assertTrue(d.why, d.why.contains("loss 31 %"))
            c.stopMirroring()
            c.close()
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
            val c = connect()
            assertEquals(CastResult.Done, c.startMirroring(source))
            val st = withTimeout(5_000) { c.link.first { it is LinkState.Lost } }
            assertTrue((st as LinkState.Lost).error is CastError.LinkLost)
            c.close()
        } finally {
            source.stop()
            udp.close()
        }
    }

    /**
     * The TV's remote quits the mirroring app: its UDP port closes (every packet comes back « port unreachable ») a
     * moment before the receiver says so. The cast ends, rather than being lost, relaunched over what the user just
     * opened, and held against HEVC.
     */
    @Test fun aPortClosedJustBeforeTheReceiverSaysTheAppEndedClosesTheLink() = runBlocking {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "hevc", "h264") }
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60)
        try {
            val c = connect(with = protocol(fastTiming.copy(rtcpTimeoutMs = 15_000)))
            assertEquals(CastResult.Done, c.startMirroring(source))
            assertEquals(VideoCodec.Hevc, source.request!!.videoCodec)
            udp.close()
            delay(300)
            assertEquals(LinkState.Connected, c.link.value)
            anotherAppRuns()
            assertEquals(LinkState.Closed, withTimeout(2_000) { c.link.first { it != LinkState.Connected } })
            assertEquals(null, HevcMemory.receiverFailure("127.0.0.1"))
            c.close()
        } finally {
            source.stop()
            udp.close()
        }
    }

    /** The port closed and nothing said on the channel (the app crashed): lost, long before the RTCP timeout. */
    @Test fun aPortThatStaysClosedLosesTheLink() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource()
        try {
            val c = connect(with = protocol(fastTiming.copy(rtcpTimeoutMs = 15_000)))
            assertEquals(CastResult.Done, c.startMirroring(source))
            udp.close()
            val st = withTimeout(8_000) { c.link.first { it != LinkState.Connected } }
            val e = (st as LinkState.Lost).error
            assertTrue("$e", e is CastError.LinkLost && e.detail!!.contains("port has been closed"))
            c.close()
        } finally {
            source.stop()
            udp.close()
        }
    }

    /**
     * The capture outlives a lost link, with the share of the bitrate congestion control had left it: the next stream,
     * whose control starts from all of it, gives it back.
     */
    @Test fun aReconnectionGivesTheCaptureItsWholeBitrateBack() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource()
        try {
            val c = connect()
            assertEquals(CastResult.Done, c.startMirroring(source))
            assertEquals(listOf(1.0), source.shares)
            val videoSsrc = videoStreams(receiver.offer!!).first().long("ssrc")!!
            // A Receiver Report that lost 80/256 (31 %) of the pictures.
            val rr = ArrayList<Int>().apply {
                addAll(listOf(0x81, 201, 0, 7))
                for (x in listOf(videoSsrc + 1, videoSsrc)) for (sh in listOf(24, 16, 8, 0)) add(((x ushr sh) and 0xFF).toInt())
                addAll(listOf(80, 0, 0, 9, 0, 0, 0, 100, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0))
            }
            waitFor(what = "a packet of the stream") { udp.sender != null }
            udp.reply(ByteArray(rr.size) { rr[it].toByte() })
            waitFor(what = "a lower share") { source.shares.last() < 1.0 }
            c.close()

            val c2 = connect()
            assertEquals(CastResult.Done, c2.startMirroring(source))
            assertEquals(1.0, source.shares.last(), 0.0)
            c2.close()
        } finally {
            source.stop()
            udp.close()
        }
    }

    /** Cancelled at the very moment the stream's session starts: it is closed, and the cancellation is not a failure. */
    @Test fun aSessionStartedAsTheCallIsCancelledIsClosed() = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource()
        try {
            val c = connect()
            var result: CastResult<Unit>? = null
            val call = scope.launch(start = CoroutineStart.LAZY) { result = c.startMirroring(source) }
            // The share is set while the session is being made, just before it starts.
            source.onShare = { call.cancel() }
            withTimeout(5_000) { call.join() }
            assertEquals(listOf(1.0), source.shares)
            assertEquals(null, result)
            assertEquals("readers of the capture", 0, source.bus.subscriberCount)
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
        val c = connect()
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
        val c = connect()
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
            val c = connect()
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

    // HEVC (H.265) next to H.264, first in the OFFER, in every quality.

    private val uhd60 = VideoMode(3840, 2160, 60)
    private val hd60 = VideoMode(1920, 1080, 60)

    private fun videoStreams(o: JsonObject) = o.obj("offer")!!.objects("supportedStreams").filter { it.str("type") == "video_source" }

    /** Mirrors [source] in [quality] against the receiver as set, checks with [check] while it streams, then closes. */
    private fun hevcRun(source: FakeSource, quality: Quality = Quality.Max, check: (Ctx, UdpReceiver) -> Unit) = runBlocking {
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        try {
            val ctx = Ctx(AppSettings(quality = quality))
            val c = connect(ctx)
            assertEquals(CastResult.Done, c.startMirroring(source))
            check(ctx, udp)
            c.close()
        } finally {
            source.stop(); udp.close()
        }
    }

    /** The first video frame received on [ssrc], decrypted. */
    private fun firstFrame(udp: UdpReceiver, ssrc: Long): ByteArray {
        waitFor(what = "video frames on $ssrc") { udp.frames[ssrc]?.get(0) != null }
        return udp.frames[ssrc]!![0]!!
    }

    @Test fun hevcIsOnInThisBuild() {
        assertEquals(true, HevcMemory.ENABLE)
        assertEquals(true, HevcMemory.enabled)
    }

    /** A receiver that prefers HEVC (Open Screen's standalone receiver with HEVC enabled), 4K in « Max »: HEVC is sent. */
    @Test fun hevcIsSentWhenTheReceiverTakesIt() {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "hevc", "h264") }
        val source = FakeSource(ceiling = VideoMode(2560, 1440, 60), sends = uhd60, hevcCeiling = uhd60)
        hevcRun(source) { ctx, udp ->
            val video = videoStreams(receiver.offers.single())
            // HEVC first, H.264 next to it.
            assertEquals(listOf("hevc", "h264"), video.map { it.str("codecName") })
            assertEquals("hev1.1.6.L153.B0", video[0].str("codecParameter"))
            assertEquals(null, video[1].str("codecParameter"))
            assertEquals(listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720), video[0].objects("resolutions").map { it.int("width")!! to it.int("height")!! })
            assertEquals(listOf(2560 to 1440, 1920 to 1080, 1280 to 720), video[1].objects("resolutions").map { it.int("width")!! to it.int("height")!! })
            val req = source.request!!
            assertEquals(VideoCodec.Hevc, req.videoCodec)
            // HEVC with no stated pixel rate: 4K60 (the default answer's 1280 × 720 bounds the size).
            assertEquals(3840.0 * 2160 * 60, req.maxPixelsPerSecond!!, 0.0)
            val frame = firstFrame(udp, video[0].long("ssrc")!!)
            // The key frame starts with the VPS (HEVC NAL type 32).
            assertEquals(32, (frame[4].toInt() shr 1) and 0x3F)
            assertEquals(null, udp.frames[video[1].long("ssrc")!!])
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("HEVC offered first, H.264 next to it: HEVC up to 3840×2160@60 (hev1.1.6.L153.B0), H.264 up to 2560×1440@60") })
            assertTrue(ctx.journal.toString(), ctx.journal.any {
                it.startsWith("StartMirroring Ok video: offered HEVC up to 3840×2160@60 (hev1.1.6.L153.B0) and H.264 up to 2560×1440@60; receiver took HEVC (stream 1)") &&
                    it.contains("capture sends HEVC 3840×2160@60")
            })
        }
    }

    /** 1080p60 in [quality] to a receiver that takes HEVC: HEVC, whatever the quality. */
    private fun hevcAt1080p(quality: Quality) {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "hevc", "h264") }
        val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60)
        hevcRun(source, quality) { ctx, udp ->
            val video = videoStreams(receiver.offers.single())
            assertEquals(listOf("hevc", "h264"), video.map { it.str("codecName") })
            assertEquals("hev1.1.6.L123.B0", video[0].str("codecParameter"))
            assertEquals(VideoCodec.Hevc, source.request!!.videoCodec)
            firstFrame(udp, video[0].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("receiver took HEVC (stream 1)") && it.contains("capture sends HEVC 1920×1080@60 ($quality,") })
            assertTrue(ctx.journal.toString(), ctx.journal.none { it.contains("not Max") || it.contains("switched off") })
        }
    }

    @Test fun hevcInAuto() = hevcAt1080p(Quality.Auto)
    @Test fun hevcInSmooth() = hevcAt1080p(Quality.Smooth)
    @Test fun hevcInHighQuality() = hevcAt1080p(Quality.High)
    @Test fun hevcInMax() = hevcAt1080p(Quality.Max)

    /** A receiver whose ANSWER names both video streams (as [FakeCastReceiver.defaultAnswer] does): HEVC. */
    @Test fun hevcWinsWhenTheAnswerNamesBoth() {
        val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60)
        hevcRun(source, Quality.Auto) { ctx, udp ->
            val video = videoStreams(receiver.offers.single())
            assertEquals(VideoCodec.Hevc, source.request!!.videoCodec)
            firstFrame(udp, video[0].long("ssrc")!!)
            assertEquals(null, udp.frames[video[1].long("ssrc")!!])
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("receiver took HEVC (stream 1), it named h264 too") })
        }
    }

    /** A receiver that lists H.264 first (Open Screen's default `{kVp8, kH264}`): H.264 as ever, nothing remembered. */
    @Test fun h264IsKeptWhenTheReceiverPrefersIt() {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "h264", "hevc") }
        val source = FakeSource(ceiling = uhd60, sends = VideoMode(3840, 2160, 30), hevcCeiling = uhd60)
        hevcRun(source) { ctx, udp ->
            val video = videoStreams(receiver.offers.single())
            assertEquals(VideoCodec.H264, source.request!!.videoCodec)
            val frame = firstFrame(udp, video[1].long("ssrc")!!)
            assertEquals(0x67, frame[4].toInt() and 0xFF) // The fake capture's H.264 SPS.
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("receiver took H.264 (stream 2)") && it.contains("capture sends 3840×2160@30") })
            // H.264 without a stated pixel rate: 4K30 at most, as before HEVC.
            assertEquals(3840.0 * 2160 * 30, source.request!!.maxPixelsPerSecond!!, 0.0)
        }
        assertEquals(null, HevcMemory.receiverFailure("127.0.0.1"))
    }

    /**
     * A receiver that takes the first video stream it reads, whatever its preference (not Open Screen's way, which goes by
     * its own codec order): HEVC, the first one. The phone sees no more than what it sends and what the receiver
     * acknowledges: if such a receiver decoded HEVC badly, nothing here would tell (the journal's HEVC lines are the clue).
     */
    @Test fun aReceiverThatTakesTheFirstVideoStreamGetsHevc() {
        receiver.answerResult = { o -> receiver.answerPreferring(o, videoStreams(o).first().str("codecName")!!) }
        val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60)
        hevcRun(source, Quality.Auto) { ctx, udp ->
            val video = videoStreams(receiver.offers.single())
            assertEquals(listOf("hevc", "h264"), video.map { it.str("codecName") })
            assertEquals(VideoCodec.Hevc, source.request!!.videoCodec)
            firstFrame(udp, video[0].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("receiver took HEVC (stream 1);") && !it.contains("named") })
        }
        assertEquals(null, HevcMemory.receiverFailure("127.0.0.1"))
    }

    /**
     * A receiver that takes HEVC, acknowledges its first frame, then goes silent (its HEVC decoder stalled): the link is
     * lost, the receiver is remembered, and the reconnection offers H.264 only.
     */
    @Test fun aReceiverThatDropsTheHevcStreamGetsH264OnTheReconnection() = runBlocking {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "hevc", "h264") }
        val udp = UdpReceiver { receiver.offer }
        receiver.udpPort = udp.socket.localPort
        val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60)
        val again = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60)
        try {
            val ctx = Ctx()
            val c = connect(ctx)
            assertEquals(CastResult.Done, c.startMirroring(source))
            val hevcSsrc = videoStreams(receiver.offers.single())[0].long("ssrc")!!
            assertEquals(VideoCodec.Hevc, source.request!!.videoCodec)
            firstFrame(udp, hevcSsrc)
            udp.reply(castFeedback(hevcSsrc + 1, hevcSsrc, 0))
            // Then nothing more from the receiver: no RTCP for rtcpTimeoutMs.
            val st = withTimeout(6_000) { c.link.first { it is LinkState.Lost } }
            assertTrue((st as LinkState.Lost).error is CastError.LinkLost)
            val why = HevcMemory.receiverFailure("127.0.0.1")
            assertTrue("$why", why != null && why.startsWith("receiver dropped the stream after ") && !why.contains("no frame acknowledged"))
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Link Failed HEVC: receiver dropped the stream after ") && it.endsWith(": H.264 only with this receiver in this run") })
            c.close()

            // The reconnection: H.264 alone.
            val ctx2 = Ctx()
            val c2 = connect(ctx2)
            assertEquals(CastResult.Done, c2.startMirroring(again))
            assertEquals(listOf("h264"), videoStreams(receiver.offers.last()).map { it.str("codecName") })
            assertEquals(VideoCodec.H264, again.request!!.videoCodec)
            assertTrue(ctx2.journal.toString(), ctx2.journal.any { it.contains("HEVC not offered: this receiver did not take it earlier in this run (receiver dropped the stream after") })
            c2.close()
        } finally {
            source.stop(); again.stop(); udp.close()
        }
    }

    /** A Cast feedback RTCP packet from [receiverSsrc] about [senderSsrc]: checkpoint [cp] (low 8 bits), playout delay 120 ms. */
    private fun castFeedback(receiverSsrc: Long, senderSsrc: Long, cp: Int): ByteArray {
        val b = ArrayList<Int>()
        b += listOf(0x80 or 15, 206, 0, 4)
        for (x in listOf(receiverSsrc, senderSsrc)) for (sh in listOf(24, 16, 8, 0)) b += ((x ushr sh) and 0xFF).toInt()
        b += listOf('C'.code, 'A'.code, 'S'.code, 'T'.code, cp, 0, 0, 120)
        return ByteArray(b.size) { b[it].toByte() }
    }

    /** A receiver that does not know HEVC drops that stream (Open Screen « unknown codec ») and takes H.264: it works. */
    @Test fun aReceiverThatOnlyTakesH264StillWorks() {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "h264") }
        val source = FakeSource(ceiling = hd60, sends = VideoMode(1920, 1080, 30), hevcCeiling = hd60)
        hevcRun(source, Quality.Auto) { ctx, udp ->
            val video = videoStreams(receiver.offers.single())
            assertEquals(listOf("hevc", "h264"), video.map { it.str("codecName") })
            assertEquals(VideoCodec.H264, source.request!!.videoCodec)
            firstFrame(udp, video[1].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("receiver took H.264 (stream 2)") })
        }
    }

    /** A receiver that answers an error to the OFFER with HEVC: H.264 alone is offered at once, and in the rest of this run. */
    @Test fun anErrorToTheHevcOfferFallsBackToH264() {
        receiver.answerResult = { o ->
            if (videoStreams(o).any { it.str("codecName") == "hevc" }) mapOf("type" to "ANSWER", "seqNum" to o.int("seqNum"), "result" to "error",
                "error" to mapOf("code" to 3, "description" to "Failed to parse OFFER"))
            else receiver.defaultAnswer(o)
        }
        val source = FakeSource(ceiling = hd60, sends = VideoMode(1920, 1080, 30), hevcCeiling = uhd60)
        hevcRun(source, Quality.Auto) { ctx, udp ->
            assertEquals(listOf(listOf("hevc", "h264"), listOf("h264")), receiver.offers.map { o -> videoStreams(o).map { it.str("codecName") } })
            // The H.264 OFFER keeps its audio.
            assertTrue(receiver.offers[1].obj("offer")!!.objects("supportedStreams").any { it.str("type") == "audio_source" })
            assertEquals(VideoCodec.H264, source.request!!.videoCodec)
            firstFrame(udp, videoStreams(receiver.offers[1])[0].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("StartMirroring Failed HEVC: the OFFER with HEVC was answered ANSWER error 3: Failed to parse OFFER") && it.contains("re-offered H.264 only") })
        }
        assertTrue(HevcMemory.receiverFailure("127.0.0.1")!!.contains("Failed to parse OFFER"))
        // The next cast in this run offers H.264 alone.
        assertEquals(null, GoogleCastConnection.hevcOffer(hd60, hd60, "enc", HevcMemory.receiverFailure("127.0.0.1")).first)
    }

    /** A receiver that never answers an OFFER with HEVC: after the wait, H.264 alone. */
    @Test fun noAnswerToTheHevcOfferFallsBackToH264() {
        receiver.ignoreOffer = { o -> videoStreams(o).any { it.str("codecName") == "hevc" } }
        val source = FakeSource(ceiling = hd60, sends = VideoMode(1920, 1080, 30), hevcCeiling = hd60)
        hevcRun(source, Quality.Smooth) { ctx, _ ->
            assertEquals(2, receiver.offers.size)
            assertEquals(listOf("h264"), videoStreams(receiver.offers[1]).map { it.str("codecName") })
            assertEquals(VideoCodec.H264, source.request!!.videoCodec)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("HEVC: no ANSWER to the OFFER with HEVC in 2 s: re-offered H.264 only") })
        }
    }

    /** A receiver whose ANSWER to the OFFER with HEVC takes no video stream: H.264 alone next. */
    @Test fun anAnswerWithNoVideoFallsBackToH264() {
        receiver.answerResult = { o ->
            if (videoStreams(o).any { it.str("codecName") == "hevc" }) receiver.answerPreferring(o) else receiver.defaultAnswer(o)
        }
        val source = FakeSource(ceiling = hd60, sends = VideoMode(1920, 1080, 30), hevcCeiling = hd60)
        hevcRun(source, Quality.High) { ctx, udp ->
            assertEquals(listOf(listOf("hevc", "h264"), listOf("h264")), receiver.offers.map { o -> videoStreams(o).map { it.str("codecName") } })
            assertEquals(VideoCodec.H264, source.request!!.videoCodec)
            firstFrame(udp, videoStreams(receiver.offers[1])[0].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("HEVC: the ANSWER to the OFFER with HEVC took no video stream: re-offered H.264 only") })
        }
    }

    /** The receiver took HEVC but the phone's encoder does not start: H.264 alone, in the same attempt; the phone remembers it. */
    @Test fun anHevcEncoderThatDoesNotStartFallsBackToH264() {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "hevc", "h264") }
        val source = FakeSource(ceiling = hd60, sends = VideoMode(1920, 1080, 30), hevcCeiling = hd60, hevcStarts = false)
        hevcRun(source, Quality.Auto) { ctx, udp ->
            assertEquals(listOf(VideoCodec.Hevc, VideoCodec.H264), source.requests.map { it.videoCodec })
            assertEquals(listOf("h264"), videoStreams(receiver.offers[1]).map { it.str("codecName") })
            firstFrame(udp, videoStreams(receiver.offers[1])[0].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("HEVC: the receiver took HEVC but the phone's encoder did not start") && it.contains("H.264 only with this phone in this run") })
        }
        assertTrue(HevcMemory.encoderFailure() != null)
        assertEquals(null, HevcMemory.receiverFailure("127.0.0.1"))
    }

    /** No hardware HEVC encoder on the phone: the OFFER is H.264 alone, as before HEVC. */
    @Test fun noHevcEncoderOffersH264Only() {
        val source = FakeSource(ceiling = hd60, sends = VideoMode(1920, 1080, 30), hevcCeiling = null)
        hevcRun(source, Quality.Auto) { ctx, udp ->
            val video = videoStreams(receiver.offers.single())
            assertEquals(listOf("h264"), video.map { it.str("codecName") })
            assertEquals(null, receiver.offers.single().obj("offer")!!.objects("supportedStreams").firstNotNullOfOrNull { it.str("codecParameter") })
            assertEquals(VideoCodec.H264, source.request!!.videoCodec)
            firstFrame(udp, video[0].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("HEVC not offered: no HEVC hardware encoder: H.264 only") })
        }
    }

    /** When HEVC is offered: every quality; never without an encoder, below H.264's reach, or after a failure; not when off. */
    @Test fun whenHevcIsOffered() {
        for (h264 in listOf(VideoMode(1280, 720, 60), hd60, VideoMode(1920, 1080, 30), uhd60)) {
            assertEquals(h264, GoogleCastConnection.hevcOffer(h264, h264, "enc", null).first)
        }
        assertEquals(uhd60, GoogleCastConnection.hevcOffer(hd60, uhd60, "enc", null).first)
        assertEquals("HEVC not offered: no HEVC hardware encoder: H.264 only", GoogleCastConnection.hevcOffer(hd60, null, "no HEVC hardware encoder: H.264 only", null).second)
        // The phone's HEVC reaches less than H.264 (fewer lines, or a lower rate): H.264 alone.
        assertEquals(null, GoogleCastConnection.hevcOffer(uhd60, hd60, "enc", null).first)
        assertEquals(null, GoogleCastConnection.hevcOffer(hd60, VideoMode(1920, 1080, 30), "enc", null).first)
        assertTrue(GoogleCastConnection.hevcOffer(uhd60, hd60, "enc", null).second.contains("less than H.264's 3840×2160@60"))
        assertEquals(null, GoogleCastConnection.hevcOffer(hd60, hd60, "enc", "error 3").first)
        // Turned off (HevcMemory.ENABLE false): nothing offered, the journal says what would have been.
        val off = GoogleCastConnection.hevcOffer(hd60, hd60, "enc", null, enabled = false)
        assertEquals(null, off.first)
        assertEquals("HEVC not offered: turned off in Allcast (HevcMemory.ENABLE; H.264 only; it would be offered up to 1920×1080@60; enc)", off.second)
        for (s in listOf(GoogleCastConnection.hevcOffer(hd60, hd60, "enc", null).second, GoogleCastConnection.hevcOffer(hd60, null, "enc", null).second)) {
            assertTrue(s, !s.contains("Max") && !s.contains("switched off"))
        }
    }

    // The photos' larger sizes, in a cast of photos and videos.

    private val photo4k = VideoMode(3840, 2160, 30)

    /** What a 4K TV answers: its decoder's size, 20 Mbit/s. */
    private fun answer4k(o: JsonObject, vararg preference: String): JsonObject {
        val a = receiver.answerPreferring(o, *preference)
        @Suppress("UNCHECKED_CAST")
        val answer = (a["answer"] as Map<String, Any?>) + mapOf(
            "constraints" to mapOf(
                "audio" to mapOf("maxSampleRate" to 48000, "maxChannels" to 2, "maxBitRate" to 256000),
                "video" to mapOf("maxDimensions" to mapOf("width" to 3840, "height" to 2160, "frameRate" to "60"), "maxBitRate" to 20_000_000),
            ),
        )
        return a + ("answer" to answer)
    }

    private fun sizes(stream: JsonObject) = stream.objects("resolutions").map { it.int("width")!! to it.int("height")!! }

    @Test fun aTvThatTakes4kSaysSoForThePhotosAlone() {
        for (codec in listOf("hevc", "h264")) {
            receiver.offers.clear()
            receiver.answerResult = { o -> answer4k(o, codec) }
            val alone = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60)
            hevcRun(alone, Quality.Auto) { _, _ -> }
            val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60, photo = photo4k)
            hevcRun(source, Quality.Auto) { ctx, _ ->
                val (before, with) = receiver.offers.map(::videoStreams)
                for (i in before.indices) {
                    assertEquals(listOf(3840 to 2160, 2560 to 1440) + sizes(before[i]), sizes(with[i]))
                    // The stream itself is the same: its rate, its HEVC level.
                    for (key in listOf("codecName", "codecParameter", "maxFrameRate")) assertEquals(key, before[i].str(key), with[i].str(key))
                    assertEquals(20_000_000, with[i].int("maxBitRate"))
                }
                val r = source.request!!
                assertEquals(PhotoLimits(3840, 2160, 20_000_000), r.photo)
                // What a video gets does not move.
                assertEquals(alone.request, r.copy(photo = null))
                assertEquals(1080, r.maxHeight)
                assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("a photo may take 3840×2160 at 20000 kbit/s") })
            }
        }
    }

    @Test fun aTvThatStopsAt1080GetsNoLargerPhoto() {
        receiver.answerResult = { o -> receiver.answerPreferring(o, "hevc", "h264") }
        val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60, photo = photo4k)
        hevcRun(source, Quality.Auto) { ctx, _ ->
            assertEquals(1, receiver.offers.size)
            assertNull(source.request!!.photo)
            assertTrue(ctx.journal.none { it.contains("a photo may take") })
        }
    }

    /** A receiver that cannot take the OFFER with the larger sizes: the one of before, HEVC included, and nothing remembered. */
    @Test fun anOfferRefusedForThePhotosIsMadeAgainWithoutThem() {
        receiver.answerResult = { o ->
            if (videoStreams(o).any { 3840 to 2160 in sizes(it) }) mapOf("type" to "ANSWER", "seqNum" to o.int("seqNum"), "result" to "error",
                "error" to mapOf("code" to 3, "description" to "Failed to parse OFFER"))
            else receiver.answerPreferring(o, "hevc", "h264")
        }
        val source = FakeSource(ceiling = hd60, sends = hd60, hevcCeiling = hd60, photo = photo4k)
        hevcRun(source, Quality.Auto) { ctx, udp ->
            assertEquals(2, receiver.offers.size)
            val video = videoStreams(receiver.offers[1])
            assertEquals(listOf("hevc", "h264"), video.map { it.str("codecName") })
            assertEquals(listOf(1920 to 1080, 1280 to 720), sizes(video[0]))
            assertEquals(VideoCodec.Hevc, source.request!!.videoCodec)
            assertNull(source.request!!.photo)
            firstFrame(udp, video[0].long("ssrc")!!)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("photos: the OFFER with their larger sizes was refused") })
        }
        assertNull(HevcMemory.receiverFailure("127.0.0.1"))
    }
}
