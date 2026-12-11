package com.allcast.protocol.googlecast

import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastProtocol
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.discovery.CastReceiverStatus
import com.allcast.discovery.CastTxt
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Google Cast without any Google SDK (docs/research/google-cast.md): Allcast's own CASTV2 client over TLS to port
 * 8009, the Default Media Receiver (`CC1AD845`) for photos, videos and music, and Cast Streaming to Google's
 * mirroring receiver (`0F5096E8`) for the screen.
 *
 * Device authentication (the deviceauth namespace) is not done: receivers never authenticate senders, and neither
 * receiver app needs it (Open Screen `protocol_flow.md`; VLC and pychromecast skip it too).
 */
class GoogleCastProtocol(
    /** Opens the byte streams to a receiver (TLS in the app; tests inject plain sockets). Blocking. */
    private val opener: (host: String, port: Int) -> CastStreams = CastTls::open,
    /** elapsedRealtime (RemoteStatus.at). */
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val timing: Timing = Timing(),
    /**
     * What the receiver said about itself (standby, running app) when Allcast connected, for discovery
     * (DiscoveryRunner.onCastStatus). Keyed by the Cast device id of the endpoint (`castId`).
     */
    private val onReceiverStatus: ((castId: String, status: CastReceiverStatus) -> Unit)? = null,
) : CastProtocol {
    data class Timing(
        val channel: CastChannel.Timing = CastChannel.Timing(),
        /** A launch can wait for the user to allow the sender on the TV (USER_PENDING_AUTHORIZATION). */
        val launchTimeoutMs: Long = 30_000,
        /** The receiver fetches the file before it answers a LOAD. */
        val loadTimeoutMs: Long = 30_000,
        val answerTimeoutMs: Long = 15_000,
        val firstFrameTimeoutMs: Long = 8_000,
        /** GET_STATUS while media plays, to keep the position fresh. */
        val mediaPollMs: Long = 5_000,
        /** No RTCP for this long while mirroring: the receiver is gone. */
        val rtcpTimeoutMs: Long = 15_000,
    )

    override val protocol: Protocol = Protocol.GoogleCast
    override val jobs: Set<CastJob> = setOf(CastJob.Mirror, CastJob.Media)

    override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
        val port = endpoint.port.takeIf { it > 0 } ?: CastTxt.PORT
        val streams = try {
            blocking { opener(endpoint.host, port) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return CastResult.Err(CastTls.error(e))
        }
        val channel = CastChannel(streams, timing.channel)
        try {
            channel.start()
            if (!channel.send(CastChannel.RECEIVER_0, Ns.CONNECTION, connectMessage())) {
                return fail(channel, CastError.LinkLost("CONNECT"))
            }
            val status = when (val r = channel.request(CastChannel.RECEIVER_0, Ns.RECEIVER, mapOf("type" to "GET_STATUS"))) {
                is CastChannel.Reply.Got -> ReceiverStatus.of(r.inbound) ?: return fail(channel, CastError.Failed("GET_STATUS: ${r.inbound.type}"))
                CastChannel.Reply.TimedOut -> return fail(channel, CastError.Timeout("GET_STATUS"))
                CastChannel.Reply.Down -> return fail(channel, CastError.Unreachable("closed before RECEIVER_STATUS"))
            }
            endpoint.attributes["castId"]?.let { id -> runCatching { onReceiverStatus?.invoke(id, status.toDiscovery()) } }
            context.progress(ConnectStep.Found)

            val appId = if (context.job == CastJob.Mirror) CastApps.MIRRORING else CastApps.DEFAULT_MEDIA_RECEIVER
            val app = when (val l = launch(channel, appId)) {
                is CastResult.Ok -> l.value
                is CastResult.Err -> return fail(channel, l.error)
            }
            if (!channel.send(app.transportId!!, Ns.CONNECTION, connectMessage())) return fail(channel, CastError.LinkLost("CONNECT app"))
            context.progress(ConnectStep.Secured)
            val connection = GoogleCastConnection(
                channel = channel,
                job = context.job,
                app = app,
                initial = status,
                context = context,
                host = endpoint.host,
                clock = clock,
                timing = timing,
            )
            connection.start()
            return CastResult.Ok(connection)
        } catch (e: CancellationException) {
            channel.close()
            throw e
        } catch (e: Throwable) {
            channel.close()
            return CastResult.Err(CastError.Failed(e.message ?: e.javaClass.simpleName))
        }
    }

    private fun fail(channel: CastChannel, e: CastError): CastResult.Err {
        channel.close()
        return CastResult.Err(e)
    }

    /** LAUNCH [appId] and wait until the receiver lists it with a transport id (or says no). */
    private suspend fun launch(channel: CastChannel, appId: String): CastResult<ReceiverApp> {
        val id = channel.nextRequestId()
        val reply = channel.exchange(
            CastChannel.RECEIVER_0, Ns.RECEIVER,
            mapOf("type" to "LAUNCH", "appId" to appId, "requestId" to id),
            timing.launchTimeoutMs,
        ) { m ->
            m.namespace == Ns.RECEIVER && (
                (m.requestId == id && m.type != "RECEIVER_STATUS") ||
                    ReceiverStatus.of(m)?.app(appId)?.transportId != null
                )
        }
        return when (reply) {
            is CastChannel.Reply.Got -> {
                val m = reply.inbound
                val app = ReceiverStatus.of(m)?.app(appId)
                if (app?.transportId != null && app.sessionId != null) CastResult.Ok(app)
                else CastResult.Err(CastError.Refused("${m.type}: ${m.json?.str("reason")}"))
            }
            CastChannel.Reply.TimedOut -> CastResult.Err(CastError.Timeout("LAUNCH $appId"))
            CastChannel.Reply.Down -> CastResult.Err(CastError.LinkLost("LAUNCH $appId"))
        }
    }

    companion object {
        /** The virtual-connection CONNECT (what pychromecast and Chrome send, minus the browser details). */
        fun connectMessage(): JsonObject = linkedMapOf(
            "type" to "CONNECT",
            "origin" to emptyMap<String, Any?>(),
            "userAgent" to "Allcast",
            "senderInfo" to linkedMapOf(
                "sdkType" to 2,
                "version" to "1",
                "platform" to 4,
                "connectionType" to 1,
            ),
        )

        /** Runs a blocking call on its own thread; cancelling the caller abandons it (the result is closed). */
        internal suspend fun <T> blocking(block: () -> T): T = suspendCancellableCoroutine { cont ->
            val t = Thread({
                val r = runCatching(block)
                if (!cont.isActive) {
                    (r.getOrNull() as? AutoCloseable)?.let { runCatching { it.close() } }
                } else {
                    cont.resumeWith(r)
                }
            }, "cast-open")
            t.isDaemon = true
            t.start()
        }
    }
}
