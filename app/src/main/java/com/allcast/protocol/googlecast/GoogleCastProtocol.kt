package com.allcast.protocol.googlecast

import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastJournal
import com.allcast.cast.CastError
import com.allcast.cast.CastProtocol
import com.allcast.cast.CastResult
import com.allcast.cast.CastNetwork
import com.allcast.cast.ConnectStep
import com.allcast.cast.TvAnswer
import com.allcast.cast.TvInUse
import com.allcast.discovery.CastReceiverStatus
import com.allcast.discovery.CastTxt
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Google Cast without any Google SDK (docs/research/google-cast.md): Allcast's own CASTV2 client over TLS to port
 * 8009, and Cast Streaming to Google's mirroring receiver (`0F5096E8`) for the screen. The receiver app is asked for
 * with GET_APP_AVAILABILITY before LAUNCH, as Chrome does. Unlike Chrome, an app called unavailable is still launched once: an Android TV receiver may answer
 * availability wrongly for a sender that is not Chrome. When that LAUNCH fails too, the answer
 * is NotSupported (both answers and the receiver's own status in the detail), and the core then goes on with the
 * device's next protocol (AirPlay on a Google TV that also does it).
 *
 * Device authentication ([DeviceAuth]): right after TLS, before any other message, Allcast sends Chrome's deviceauth
 * challenge on every connection of a cast (first and reconnections) and checks the answer: a chain to a Google Cast root, a
 * signature over its nonce and the TLS certificate of this very connection. [DeviceAuth.policy] decides what the verdict
 * does: with [DeviceAuth.ENFORCE] on, a definite failure refuses the receiver, while no answer or an AuthError goes on
 * and is written to the journal (off, every refusal is only written: « deviceauth WOULD REFUSE »). It proves a genuine Google Cast device, not the user's TV: « Connexion en cours » still says the
 * connection is encrypted ([ConnectStep.Encrypted]), never secure. A cast's reconnections require the certificate its
 * first connection met ([CastContext.expectedPeer]), or, after signs that the TV restarted, the device key it proved
 * ([CastContext.expectedDevice]).
 */
class GoogleCastProtocol(
    /**
     * Opens the byte streams to a receiver, blocking. Null: TLS through the connection's Wi-Fi network
     * (CastContext.network); tests inject plain sockets.
     */
    private val opener: ((host: String, port: Int) -> CastStreams)? = null,
    private val timing: Timing = Timing(),
    /**
     * What the receiver said about itself (standby, running app) when Allcast connected, for discovery
     * (DiscoveryRunner.onCastStatus). Keyed by the Cast device id of the endpoint (`castId`).
     */
    private val onReceiverStatus: ((castId: String, status: CastReceiverStatus) -> Unit)? = null,
    /** The roots a deviceauth chain must lead to: Google's ([CastRoots]); tests inject their own. */
    private val authRoots: List<X509Certificate> = CastRoots.ALL,
    /** Whether a failed deviceauth refuses the receiver ([DeviceAuth.policy]). */
    private val enforceAuth: Boolean = DeviceAuth.ENFORCE,
    /** Wall clock (ms since the epoch) the certificates' dates are checked at. */
    private val clock: () -> Long = System::currentTimeMillis,
) : CastProtocol {
    data class Timing(
        val channel: CastChannel.Timing = CastChannel.Timing(),
        /** The deviceauth challenge: without an answer, the receiver is unverified (and the cast goes on). */
        val authTimeoutMs: Long = 5_000,
        /** GET_APP_AVAILABILITY: without an answer, Allcast launches anyway. */
        val availabilityTimeoutMs: Long = 5_000,
        /**
         * Also for an app GET_APP_AVAILABILITY called APP_UNAVAILABLE: a receiver that means it answers LAUNCH_ERROR
         * at once, so the wait only lasts when the receiver says nothing, which is when it may be cold-starting the
         * app. Giving up sooner would leave that app to come up over the protocol the core fell back to.
         */
        val launchTimeoutMs: Long = 30_000,
        /**
         * How long a launch waits once the TV asks its user to allow the sender (LAUNCH_STATUS
         * USER_PENDING_AUTHORIZATION): Chromium kLaunchMaxTimeout.
         */
        val authorizationTimeoutMs: Long = 120_000,
        /**
         * A connection cancelled after LAUNCH stays open this long at most, in the background, for the app to come up
         * and be stopped ([stopLaunched]). Not after a launch that timed out: it had its [launchTimeoutMs] already, and
         * the core waits there to go on with the device's next protocol, which this would only delay.
         */
        val cancelledLaunchMs: Long = 3_000,
        val answerTimeoutMs: Long = 15_000,
        val firstFrameTimeoutMs: Long = 8_000,
        /** No RTCP for this long while mirroring: the receiver is gone. */
        val rtcpTimeoutMs: Long = 15_000,
    )

    override val protocol: Protocol = Protocol.GoogleCast

    override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
        val port = endpoint.port.takeIf { it > 0 } ?: CastTxt.PORT
        var streams = when (val o = openStreams(endpoint.host, port, context)) {
            is CastResult.Ok -> o.value
            is CastResult.Err -> return o
        }
        var channel = CastChannel(streams, timing.channel)
        var watch: LaunchWatch? = null
        try {
            channel.start()
            // Device authentication first, as Chrome: nothing else is sent before it.
            val verdict = authenticate(channel, streams)
            val decision = DeviceAuth.policy(verdict, enforceAuth, context.expectedDevice)
            if (verdict != DeviceAuth.Verdict.Skipped) {
                CastLog.w(decision.line)
                context.journal(CastJournal.Step.Connect, if (decision.failed) CastJournal.Outcome.Failed else CastJournal.Outcome.Ok, decision.line)
            }
            decision.error?.let { return fail(channel, it) }
            if (verdict is DeviceAuth.Verdict.Unverified && verdict.closed) {
                // A receiver that closes the connection on the challenge: once more without it, as before the check.
                channel.close()
                context.journal(CastJournal.Step.Connect, CastJournal.Outcome.Started, "deviceauth: the receiver closed the connection after the challenge; reopened once without it")
                streams = when (val o = openStreams(endpoint.host, port, context)) {
                    is CastResult.Ok -> o.value
                    is CastResult.Err -> return o
                }
                channel = CastChannel(streams, timing.channel)
                channel.start()
            }
            if (!channel.send(CastChannel.RECEIVER_0, Ns.CONNECTION, connectMessage(CONN_STRONG))) {
                return fail(channel, CastError.LinkLost("CONNECT"))
            }
            var status = when (val r = status(channel)) {
                is CastResult.Ok -> r.value
                is CastResult.Err -> return fail(channel, r.error)
            }
            tellDiscovery(endpoint, status)
            context.progress(ConnectStep.Found)

            // A launch cancelled just before on this TV (a new attempt right after « Annuler », « Réessayer » during one)
            // is stopped first: its STOP would end the app this LAUNCH joins. Bounded by [Timing.cancelledLaunchMs].
            launchStops[endpoint.host]?.let { stop ->
                stop.await()
                status = when (val r = status(channel)) {
                    is CastResult.Ok -> r.value
                    is CastResult.Err -> return fail(channel, r.error)
                }
            }
            // Somebody's app runs there: the user agrees to replace it first. Read again after the answer, which may
            // take a while: another app may have come up since.
            while (true) {
                val other = own.other(status, endpoint.host)
                context.replacing(other)?.let { return fail(channel, it) }
                if (other == null) break
                status = when (val r = status(channel)) {
                    is CastResult.Ok -> r.value
                    is CastResult.Err -> return fail(channel, r.error)
                }
                if (own.other(status, endpoint.host)?.let { TvInUse.covers(other, it) } != false) break
            }
            val launch = LaunchWatch(status).also { watch = it }
            channel.addListener(launch)
            val app = when (val l = launchFor(channel, status, launch, endpoint.host)) {
                is CastResult.Ok -> l.value
                is CastResult.Err -> return fail(channel, l.error)
            }
            if (!channel.send(app.transportId!!, Ns.CONNECTION, connectMessage(CONN_STRONG))) return fail(channel, CastError.LinkLost("CONNECT app"))
            context.progress(ConnectStep.Encrypted)
            val connection = GoogleCastConnection(
                channel = channel,
                app = app,
                context = context,
                host = endpoint.host,
                timing = timing,
                peerIdentity = streams.peerCertificate,
                deviceIdentity = decision.deviceKey,
            )
            connection.start()
            channel.removeListener(launch) // The app is the connection's to stop from here on.
            return CastResult.Ok(connection)
        } catch (e: CancellationException) {
            watch?.let { stopLaunched(channel, it, context, endpoint.host) }
            channel.close()
            throw e
        } catch (e: Throwable) {
            return fail(channel, CastError.Failed(e.message ?: e.javaClass.simpleName))
        }
    }

    /** The receiver's own status (GET_STATUS), which interrupts nothing. */
    private suspend fun status(channel: CastChannel): CastResult<ReceiverStatus> =
        when (val r = channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "GET_STATUS"))) {
            is CastChannel.Reply.Got -> ReceiverStatus.of(r.inbound)?.let { CastResult.Ok(it) } ?: CastResult.Err(CastError.Failed("GET_STATUS: ${r.inbound.type}"))
            CastChannel.Reply.TimedOut -> CastResult.Err(CastError.Timeout("GET_STATUS"))
            CastChannel.Reply.Down -> CastResult.Err(CastError.Unreachable("closed before RECEIVER_STATUS"))
        }

    private fun tellDiscovery(endpoint: Endpoint, status: ReceiverStatus) {
        endpoint.attributes["castId"]?.let { id -> runCatching { onReceiverStatus?.invoke(id, status.toDiscovery()) } }
    }

    /** What Allcast launched itself in this run: never taken for somebody else's app. */
    private val own = OwnLaunches()

    override val asksBeforeTakingOver get() = true

    /**
     * A connection of its own, for GET_STATUS alone: no challenge, no app joined or launched, closed at once. Only read
     * to decide whether to ask; the cast that follows opens another one and authenticates the receiver.
     */
    override suspend fun inUse(endpoint: Endpoint, network: CastNetwork?): TvAnswer {
        val port = endpoint.port.takeIf { it > 0 } ?: CastTxt.PORT
        val streams = try {
            blocking { opener?.invoke(endpoint.host, port) ?: CastTls.open(endpoint.host, port, network) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return TvAnswer.Silent
        }
        val channel = CastChannel(streams, timing.channel)
        try {
            channel.start()
            if (!channel.send(CastChannel.RECEIVER_0, Ns.CONNECTION, connectMessage(CONN_STRONG))) return TvAnswer.Silent
            val status = (status(channel) as? CastResult.Ok)?.value ?: return TvAnswer.Silent
            tellDiscovery(endpoint, status)
            return own.other(status, endpoint.host)?.let { TvAnswer.Runs(it) } ?: TvAnswer.Free
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { channel.close() }
        }
    }

    /** The byte streams to the receiver: TLS through the connection's network (tests: [opener]). */
    private suspend fun openStreams(host: String, port: Int, context: CastContext): CastResult<CastStreams> = try {
        val network = context.network
        CastResult.Ok(blocking { opener?.invoke(host, port) ?: CastTls.open(host, port, network, context.expectedPeer) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        CastResult.Err(CastTls.error(e))
    }

    /**
     * Sends the deviceauth challenge with a fresh nonce and checks the reply ([DeviceAuth.check]). Other messages that
     * come meanwhile are left to the channel (its heartbeat answers the receiver's PINGs). [DeviceAuth.Verdict.Skipped]
     * without a TLS certificate to bind to (tests' plain sockets).
     */
    private suspend fun authenticate(channel: CastChannel, streams: CastStreams): DeviceAuth.Verdict {
        val tls = streams.peerCertificateDer ?: return DeviceAuth.Verdict.Skipped
        val nonce = ByteArray(DeviceAuth.NONCE_SIZE).also { random.nextBytes(it) }
        val r = channel.exchangeBinary(CastChannel.RECEIVER_0, Ns.DEVICEAUTH, DeviceAuth.challenge(nonce), timing.authTimeoutMs) {
            it.namespace == Ns.DEVICEAUTH
        }
        return when (r) {
            is CastChannel.Reply.Got -> DeviceAuth.check(r.inbound.message, tls, nonce, clock(), authRoots)
            CastChannel.Reply.TimedOut -> DeviceAuth.Verdict.Unverified("no answer to the challenge in ${timing.authTimeoutMs} ms")
            CastChannel.Reply.Down -> DeviceAuth.Verdict.Unverified("the receiver closed the connection after the challenge", closed = true)
        }
    }

    private val random = SecureRandom()

    private fun fail(channel: CastChannel, e: CastError): CastResult.Err {
        CastLog.w("connect failed: $e")
        channel.close()
        return CastResult.Err(e)
    }

    /** The receivers (their address) where a cancelled launch is being stopped ([stopLaunched]), until it is. */
    private val launchStops = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * « Annuler » while the TV launches the app: closing the socket does not undo a LAUNCH the receiver accepted, and
     * the app would come up with nobody behind it. Waits for its session, [Timing.cancelledLaunchMs] at most, and stops
     * it; a session that ran before LAUNCH (another sender's mirroring, which this one joined) is left alone.
     */
    private suspend fun stopLaunched(channel: CastChannel, watch: LaunchWatch, context: CastContext, receiver: String) {
        if (watch.found.value == LaunchWatch.Found.None) return
        val done = CompletableDeferred<Unit>()
        launchStops[receiver] = done
        withContext(NonCancellable) {
            val stopped = try {
                withTimeoutOrNull(timing.cancelledLaunchMs) {
                    // The channel down: the receiver cannot be told any more.
                    val found = combine(watch.found, channel.state) { f, s -> if (s == CastChannel.State.Open) f else LaunchWatch.Found.None }
                        .first { it !is LaunchWatch.Found.Awaited }
                    found is LaunchWatch.Found.Started && channel.request(
                        CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "STOP", "sessionId" to found.sessionId),
                    ) is CastChannel.Reply.Got
                }
            } finally {
                launchStops.remove(receiver, done)
                done.complete(Unit)
            }
            context.journal(
                CastJournal.Step.Connect, CastJournal.Outcome.Cancelled,
                when (stopped) {
                    true -> "cancelled during LAUNCH: the app was stopped on the TV"
                    false -> "cancelled during LAUNCH: nothing of Allcast's to stop on the TV"
                    null -> "cancelled during LAUNCH: no answer from the TV in ${timing.cancelledLaunchMs} ms, the app may still come up"
                },
            )
        }
    }

    /**
     * What a connection's LAUNCH put on the receiver, from the receiver's messages: what a cancellation takes off the TV
     * ([stopLaunched]). A listener of its own, from before LAUNCH until the connection owns the app: a wait that is
     * cancelled may lose the very message that names the session. [status]: the receiver's, before LAUNCH.
     */
    private class LaunchWatch(status: ReceiverStatus) : (Inbound) -> Unit {
        sealed interface Found {
            /** Nothing to stop: no LAUNCH sent, or it was turned down, or it joined a session that ran before it. */
            data object None : Found
            /** LAUNCH sent, the app not listed yet. */
            data class Awaited(val requestId: Int, val appId: String) : Found
            /** The app came up for this LAUNCH. */
            data class Started(val sessionId: String) : Found
        }

        private val _found = MutableStateFlow<Found>(Found.None)
        val found: StateFlow<Found> = _found.asStateFlow()

        /** The sessions the receiver ran before LAUNCH. */
        private var earlier = sessions(status)

        private fun sessions(status: ReceiverStatus): Set<String> = status.applications.mapNotNullTo(HashSet()) { it.sessionId }

        /** LAUNCH is about to leave. */
        @Synchronized fun launching(requestId: Int, appId: String) { _found.value = Found.Awaited(requestId, appId) }

        @Synchronized override fun invoke(m: Inbound) {
            if (m.namespace != Ns.RECEIVER) return
            val status = ReceiverStatus.of(m)
            val f = _found.value
            if (f !is Found.Awaited) {
                if (f == Found.None && status != null) earlier = sessions(status)
                return
            }
            val session = status?.app(f.appId)?.sessionId
            val answers = (m.requestId ?: m.json?.int("launchRequestId")) == f.requestId
            when {
                session != null && session !in earlier -> _found.value = Found.Started(session)
                session != null -> if (answers) _found.value = Found.None // Joined.
                status != null || m.type == "LAUNCH_STATUS" -> Unit // Not listed yet, or the TV asks its user.
                answers -> _found.value = Found.None // Turned down.
            }
        }
    }

    /**
     * Launches the first mirroring receiver app the receiver offers ([CastApps.candidates]), asking it first with
     * GET_APP_AVAILABILITY as Chrome does. An app called APP_UNAVAILABLE is still launched once, with the ordinary
     * [Timing.launchTimeoutMs], since an Android TV receiver may answer availability wrongly for a sender that is not
     * Chrome; if that fails too, the app is NotSupported whatever the receiver said (the core goes on with
     * the device's next protocol). The detail keeps both answers (`0F5096E8 APP_UNAVAILABLE; LAUNCH -> LAUNCH_ERROR
     * NOT_FOUND`) and, on failure, a summary of the receiver's own [status] (standby, input, running apps).
     */
    private suspend fun launchFor(channel: CastChannel, status: ReceiverStatus, watch: LaunchWatch, host: String): CastResult<ReceiverApp> {
        val notes = ArrayList<String>()
        for (appId in CastApps.candidates) {
            if (availability(channel, appId) == AppAvailability.Unavailable) {
                when (val r = launch(channel, appId, watch, host)) {
                    is CastResult.Ok -> {
                        CastLog.w("$appId APP_UNAVAILABLE; LAUNCH -> ok")
                        return r
                    }
                    is CastResult.Err -> {
                        notes += "$appId APP_UNAVAILABLE; LAUNCH -> ${unavailableLaunchNote(r.error, appId)}"
                        continue
                    }
                }
            }
            when (val r = launch(channel, appId, watch, host)) {
                is CastResult.Ok -> return r
                is CastResult.Err -> if (r.error is CastError.NotSupported) notes += r.error.detail.orEmpty() else return r
            }
        }
        // None offered: say what the receiver has of the other known receivers, without launching them.
        for (probe in CastApps.probes) notes += "$probe ${availability(channel, probe).wire}"
        notes += status.summary()
        return CastResult.Err(CastError.NotSupported(notes.joinToString("; ")))
    }

    /** What a LAUNCH of an app called unavailable got, for the error detail (`LAUNCH_ERROR NOT_FOUND`). */
    private fun unavailableLaunchNote(error: CastError, appId: String): String = when (error) {
        is CastError.Timeout ->
            if (error.detail.orEmpty().endsWith("USER_PENDING_AUTHORIZATION")) "USER_PENDING_AUTHORIZATION, not approved in time"
            else "no answer in ${timing.launchTimeoutMs} ms"
        is CastError.LinkLost -> "connection lost"
        else -> error.detail.orEmpty().removeSuffix(" $appId").ifBlank { error.toString() }
    }

    /** GET_APP_AVAILABILITY for one app (Chromium `CreateGetAppAvailabilityRequest`: `appId` is a list). */
    private suspend fun availability(channel: CastChannel, appId: String): AppAvailability {
        val r = channel.request(
            CastChannel.RECEIVER_0, Ns.RECEIVER,
            linkedMapOf("type" to "GET_APP_AVAILABILITY", "appId" to listOf(appId)),
            timing.availabilityTimeoutMs,
        )
        return if (r is CastChannel.Reply.Got) availabilityOf(r.inbound.json, appId) else AppAvailability.Unknown
    }

    /**
     * LAUNCH [appId] and wait until the receiver lists it with a transport id (or says no). Retries once when the
     * receiver cancels the launch (pychromecast does), and once in the bare form (no language, no app types) when
     * it calls the request invalid.
     */
    private suspend fun launch(channel: CastChannel, appId: String, watch: LaunchWatch, host: String): CastResult<ReceiverApp> {
        var bare = false
        var cancelled = false
        while (true) {
            own.launching(host)
            val r = launchOnce(channel, appId, bare, watch)
            when (r) {
                is LaunchReply.Launched -> r.app.sessionId?.let { own.launched(host, it) }
                is LaunchReply.Error -> own.refused(host)
                else -> Unit
            }
            if (r !is LaunchReply.Error) return when (r) {
                is LaunchReply.Launched -> CastResult.Ok(r.app)
                is LaunchReply.TimedOut -> CastResult.Err(
                    if (r.awaitingUser) CastError.Timeout("LAUNCH $appId USER_PENDING_AUTHORIZATION", CastError.Why.Unanswered)
                    else CastError.Timeout("LAUNCH $appId"),
                )
                else -> CastResult.Err(CastError.LinkLost("LAUNCH $appId"))
            }
            when {
                r.reason == "CANCELLED" && !cancelled -> cancelled = true
                !bare && (r.reason == "BAD_PARAMETER" || r.type == "INVALID_REQUEST") -> bare = true
                else -> return CastResult.Err(launchError(r.type, r.reason, r.extendedError, r.error, appId))
            }
        }
    }

    private sealed interface LaunchReply {
        data class Launched(val app: ReceiverApp) : LaunchReply
        data class Error(val type: String?, val reason: String?, val extendedError: String?, val error: String?) : LaunchReply
        data class TimedOut(val awaitingUser: Boolean) : LaunchReply
        data object Down : LaunchReply
    }

    @OptIn(ExperimentalCoroutinesApi::class) // select onTimeout
    private suspend fun launchOnce(channel: CastChannel, appId: String, bare: Boolean, watch: LaunchWatch): LaunchReply {
        val id = channel.nextRequestId()
        val inbox = Channel<Inbound>(Channel.UNLIMITED)
        val listener: (Inbound) -> Unit = { if (it.namespace == Ns.RECEIVER) inbox.trySend(it) }
        channel.addListener(listener)
        try {
            watch.launching(id, appId)
            if (!channel.send(CastChannel.RECEIVER_0, Ns.RECEIVER, launchMessage(id, appId, bare))) return LaunchReply.Down
            val start = System.nanoTime() / 1_000_000
            var deadline = start + timing.launchTimeoutMs
            var awaitingUser = false
            while (true) {
                val left = deadline - System.nanoTime() / 1_000_000
                if (left <= 0) return LaunchReply.TimedOut(awaitingUser)
                if (channel.state.value != CastChannel.State.Open) return LaunchReply.Down
                // select is atomic: a message is either taken or left in the inbox, never dropped on the timeout
                // (withTimeoutOrNull { receive() } can lose one that lands as the timeout fires).
                val m = select<Inbound?> {
                    inbox.onReceive { it }
                    onTimeout(minOf(left, 200L)) { null }
                } ?: continue
                val app = ReceiverStatus.of(m)?.app(appId)
                if (app?.transportId != null && app.sessionId != null) return LaunchReply.Launched(app)
                // LAUNCH_STATUS carries `launchRequestId` (Chromium GetRequestIdFromResponse).
                if ((m.requestId ?: m.json?.int("launchRequestId")) != id) continue
                when (m.type) {
                    "RECEIVER_STATUS" -> Unit // Not listed yet: its broadcast follows.
                    "LAUNCH_STATUS" -> if (m.json?.str("status") == "USER_PENDING_AUTHORIZATION" && !awaitingUser) {
                        // The TV asks its user to allow Allcast: wait as long as Chrome does.
                        awaitingUser = true
                        deadline = maxOf(deadline, start + timing.authorizationTimeoutMs)
                        CastLog.w("LAUNCH $appId: waiting for approval on the TV")
                    }
                    else -> return LaunchReply.Error(m.type, m.json?.str("reason"), m.json?.str("extendedError"), m.json?.str("error"))
                }
            }
        } finally {
            channel.removeListener(listener)
            inbox.close()
        }
    }

    companion object {
        /** `connType` strong: LAUNCH is not accepted from invisible connections (Chromium GetConnectionType). */
        const val CONN_STRONG = 0

        /** The virtual-connection CONNECT (what pychromecast and Chrome send, minus the browser details). */
        fun connectMessage(connType: Int = CONN_STRONG): JsonObject = linkedMapOf(
            "type" to "CONNECT",
            "connType" to connType,
            "origin" to emptyMap<String, Any?>(),
            "userAgent" to "Allcast",
            "senderInfo" to linkedMapOf(
                "sdkType" to 2,
                "version" to "1",
                "platform" to 4,
                "connectionType" to 1,
            ),
        )

        /**
         * The LAUNCH request as Chrome and Open Screen's sender send it (Chromium CreateLaunchRequest): with the
         * sender's `language` and `supportedAppTypes` (WEB, CastMediaSource's default). [bare]: the minimal form
         * pychromecast sends, for a receiver that calls the full one invalid.
         */
        fun launchMessage(requestId: Int, appId: String, bare: Boolean = false): JsonObject {
            val m = linkedMapOf<String, Any?>("type" to "LAUNCH", "requestId" to requestId, "appId" to appId)
            if (!bare) {
                m["language"] = Locale.getDefault().toLanguageTag()
                m["supportedAppTypes"] = listOf("WEB")
            }
            return m
        }

        /** The `availability` of [appId] in a GET_APP_AVAILABILITY reply. */
        fun availabilityOf(reply: JsonObject?, appId: String): AppAvailability =
            when (reply?.obj("availability")?.str(appId)) {
                "APP_AVAILABLE" -> AppAvailability.Available
                "APP_UNAVAILABLE" -> AppAvailability.Unavailable
                else -> AppAvailability.Unknown
            }

        private val AppAvailability.wire: String
            get() = when (this) {
                AppAvailability.Available -> "APP_AVAILABLE"
                AppAvailability.Unavailable -> "APP_UNAVAILABLE"
                AppAvailability.Unknown -> "availability unknown"
            }

        /**
         * A launch the receiver turned down, as an error whose detail keeps its words (`LAUNCH_ERROR NOT_FOUND
         * 0F5096E8`). Reasons from the Cast receiver protocol (BAD_PARAMETER, CANCELLED, NOT_ALLOWED, NOT_FOUND,
         * CAST_INIT_TIMEOUT) and Chromium GetLaunchSessionResponse (extendedError USER_NOT_ALLOWED,
         * USER_NOTIFICATIONS_DISABLED).
         *
         * - The TV's user said no, or the TV cannot ask them: Refused.
         * - The app does not exist on this receiver or is not offered to this sender, or the receiver will not take
         *   the request: NotSupported (the core goes on with the device's next protocol).
         * - The app did not start in time: Timeout. Cancelled twice: Failed.
         */
        fun launchError(type: String?, reason: String?, extendedError: String?, error: String?, appId: String): CastError {
            val detail = (listOfNotNull(type ?: "LAUNCH", reason, extendedError, error?.takeIf { it.isNotBlank() }) + appId).joinToString(" ")
            return when {
                extendedError == "USER_NOT_ALLOWED" || extendedError == "USER_NOTIFICATIONS_DISABLED" -> CastError.Refused(detail)
                reason == "NOT_FOUND" || reason == "NOT_ALLOWED" || reason == "BAD_PARAMETER" -> CastError.NotSupported(detail)
                type == "INVALID_REQUEST" -> CastError.NotSupported(detail)
                reason == "CAST_INIT_TIMEOUT" -> CastError.Timeout(detail)
                reason == "CANCELLED" -> CastError.Failed(detail)
                else -> CastError.Refused(detail)
            }
        }

        /**
         * Runs a blocking call on its own thread; cancelling the caller abandons it: a result that comes after the
         * cancellation, or with it, is closed (never left open with nobody to close it).
         */
        internal suspend fun <T> blocking(block: () -> T): T = suspendCancellableCoroutine { cont ->
            val t = Thread({
                val r = runCatching(block)
                r.fold(
                    onSuccess = { value -> cont.resume(value) { _, late, _ -> closeQuietly(late) } },
                    onFailure = { e -> cont.resumeWith(Result.failure(e)) },
                )
            }, "cast-open")
            t.isDaemon = true
            t.start()
        }

        private fun closeQuietly(value: Any?) {
            (value as? AutoCloseable)?.let { runCatching { it.close() } }
        }
    }
}
