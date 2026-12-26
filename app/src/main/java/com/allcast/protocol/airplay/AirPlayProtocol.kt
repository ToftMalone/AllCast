package com.allcast.protocol.airplay

import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastContext
import com.allcast.cast.CastJournal
import com.allcast.cast.CastNetwork
import com.allcast.cast.CastProtocol
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.RunningApp
import com.allcast.cast.TvAnswer
import com.allcast.discovery.AirPlayInfoFetch
import com.allcast.discovery.AirPlayTxt
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * AirPlay for Allcast (docs/research/airplay.md and its skeptic review): the screen live by AirPlay's own screen
 * mirroring on receivers that take it without FairPlay ([LiveScreen]: TVs built on
 * Apple's receiver SDK with CoreUtils pairing), else as a live HLS stream 15 to 20 s late. Receivers that want
 * FairPlay for the live screen (Apple TVs: feature bit 14) only get the HLS stream.
 *
 * Allcast is amnesic: the pairing with a TV lives in memory until the app process ends, then the TV's code is asked
 * again.
 */
class AirPlayProtocol(
    private val sockets: SocketFactory = SocketFactory.Default,
) : CastProtocol {
    override val protocol = Protocol.AirPlay

    /** What discovery read, narrowed to what this implementation does (no FairPlay, no password, no Home-only). */
    override fun supports(endpoint: Endpoint, need: Capability): Boolean {
        if (!super.supports(endpoint, need)) return false
        val t = AirPlayTarget.from("", endpoint)
        if (t.homeOnly || t.passwordRequired) return false
        val byUrl = t.playQueue || t.playV1
        return when (need) {
            Capability.Mirror -> t.liveScreen || (byUrl && t.hls)
            Capability.MirrorDelayed -> byUrl && t.hls
        }
    }

    /** Live when the receiver takes the live screen and has not refused it earlier in this run; else its HLS, delayed. */
    override fun live(device: Device, endpoint: Endpoint): Boolean {
        if (!supports(endpoint, Capability.Mirror)) return false
        val t = AirPlayTarget.from(device.id, endpoint, device.model)
        return t.liveScreen && LiveScreenMemory.refused(t.memoryKey) == null
    }

    /**
     * `GET /info`, which opens no session: its `statusFlags` say whether something plays over AirPlay now (bit 17). A
     * receiver that answers without them is not told apart from one that says nothing.
     */
    override suspend fun inUse(endpoint: Endpoint, network: CastNetwork?): TvAnswer {
        val port = AirPlayTarget.from("", endpoint).port
        val socket = runCatching { network?.tcp() ?: Socket() }.getOrNull() ?: return TvAnswer.Silent
        val body = suspendCancellableCoroutine<ByteArray?> { cont ->
            cont.invokeOnCancellation { runCatching { socket.close() } }
            Thread({
                val r = runCatching { socket.use { AirPlayInfoFetch.get(it, InetSocketAddress(endpoint.host, port)) } }.getOrNull()
                cont.resume(r) { _, _, _ -> }
            }, "airplay-info").apply { isDaemon = true; start() }
        }
        val info = AirPlayTxt.fromInfo(endpoint.host, Plist.decodeOrNull(body), port)
        return when {
            info?.flags == null -> TvAnswer.Silent
            info.sessionActive -> TvAnswer.Runs(RunningApp())
            else -> TvAnswer.Free
        }
    }

    override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
        val target = AirPlayTarget.from(device.id, endpoint, device.model)
        val local = context.localAddress?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
        // Every socket of the session on the receiver's network (Wi-Fi without internet, mobile data on).
        val sockets = context.network?.let { SocketFactory.on(it) } ?: sockets
        val pins = PinSource { attempt -> context.requestPin(attempt) }
        val log = AirPlayLog { step, outcome, detail -> context.journal(step, outcome, detail) }
        // A reopen within this connection (the HLS stream after the live screen) belongs to the same cast.
        suspend fun open(mirror: Boolean = false, reconnecting: Boolean = context.reconnecting, found: () -> Unit) =
            AirPlaySession.open(target, pins, context.scope, local, sockets, found, log, mirror, reconnecting)
        // The HLS stream after a live screen that failed: no protocol comes after AirPlay's in the mirroring ranking
        // (Google Cast, live, is always tried before it), so the delayed stream is the last way left.
        val hlsAfterLive = target.hls && (target.playQueue || target.playV1)
        val refused = if (target.liveScreen) LiveScreenMemory.refused(target.memoryKey) else null
        if (refused != null && !hlsAfterLive) {
            context.journal(CastJournal.Step.Connect, CastJournal.Outcome.Failed, "live screen refused earlier in this run ($refused): the next protocol")
            return CastResult.Err(CastError.NotSupported("AirPlay live screen refused earlier: $refused"))
        }
        val live = target.liveScreen && refused == null
        // Without HAP pairing the session is AirPlay 1's plain HTTP (AirPlaySession.open): no encryption step to show.
        if (!target.hapPairing) context.cleartext()
        var found = false
        val onFound = { if (!found) { found = true; context.progress(ConnectStep.Found) } }
        val first = try {
            try {
                open(mirror = live, found = onFound)
            } catch (e: LiveScreenRefused) {
                // Remembered only when refused outright; a busy TV (453, 503) gets the live screen again next time.
                if (e.remember) LiveScreenMemory.refuse(target.memoryKey, e.error.detail ?: e.error.toString())
                if (!hlsAfterLive) return CastResult.Err(CastError.NotSupported("AirPlay live screen: ${e.error.detail ?: e.error}", e.error.why))
                open(mirror = false, found = onFound)
            }
        } catch (e: AirPlayFailure) {
            return CastResult.Err(e.error)
        }
        // Encrypted (HAP), not « secure »: a transient pairing authenticates nobody. A session in clear says nothing.
        if (first.mode != AirPlayMode.PlayPlain) context.progress(ConnectStep.Encrypted)
        // Which way the screen goes to this receiver, for hardware reports.
        context.journal(
            CastJournal.Step.Connect, CastJournal.Outcome.Ok,
            "session ${if (first.mirror) "LiveScreen" else first.mode.toString()} · features 0x${java.lang.Long.toHexString(target.features)}" +
                " · flags 0x${java.lang.Long.toHexString(target.flags)} · model ${target.model ?: "?"}",
        )
        return CastResult.Ok(
            AirPlayConnection(
                first = first,
                scope = context.scope,
                reopen = { open(mirror = false, reconnecting = true) {} },
                hlsAfterLive = hlsAfterLive,
                lease = { context.http() },
                log = log,
                reopenLive = { open(mirror = true, reconnecting = true) {} },
            ),
        )
    }
}
