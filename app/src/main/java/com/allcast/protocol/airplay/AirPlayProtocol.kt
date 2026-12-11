package com.allcast.protocol.airplay

import android.os.SystemClock
import com.allcast.cast.CastConnection
import com.allcast.cast.CastError
import com.allcast.cast.CastContext
import com.allcast.cast.CastJob
import com.allcast.cast.CastJournal
import com.allcast.cast.CastProtocol
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * AirPlay for Allcast (docs/research/airplay.md and its skeptic review): photos, videos and music by URL; the screen
 * live by AirPlay's own screen mirroring on receivers that take it without FairPlay ([LiveScreen]: TVs built on
 * Apple's receiver SDK with CoreUtils pairing), else as a live HLS stream 15 to 20 s late. Receivers that want
 * FairPlay for the live screen (Apple TVs: feature bit 14) only get the HLS stream.
 *
 * Allcast is amnesic: the pairing with a TV lives in memory until the app process ends, then the TV's code is asked
 * again.
 */
class AirPlayProtocol(
    private val sockets: SocketFactory = SocketFactory.Default,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
) : CastProtocol {
    override val protocol = Protocol.AirPlay
    override val jobs = setOf(CastJob.Mirror, CastJob.Media)

    /** What discovery read, narrowed to what this implementation does (no FairPlay, no password, no Home-only). */
    override fun supports(endpoint: Endpoint, need: Capability): Boolean {
        if (!super.supports(endpoint, need)) return false
        val t = AirPlayTarget.from("", endpoint)
        if (t.homeOnly || t.passwordRequired) return false
        val byUrl = t.playQueue || t.playV1
        return when (need) {
            Capability.Mirror -> t.liveScreen || (byUrl && t.hls)
            Capability.MirrorDelayed -> byUrl && t.hls
            Capability.Photo -> byUrl && t.photo
            Capability.Video, Capability.Audio -> byUrl
        }
    }

    override suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection> {
        val target = AirPlayTarget.from(device.id, endpoint, device.model)
        val local = context.localAddress?.let { runCatching { InetAddress.getByName(it) }.getOrNull() }
        val pins = PinSource { attempt -> context.requestPin(attempt) }
        val log = AirPlayLog { step, outcome, detail -> context.journal(step, outcome, detail) }
        suspend fun open(mirror: Boolean = false, found: () -> Unit) =
            AirPlaySession.open(target, pins, context.scope, local, sockets, found, log, mirror)
        val mirrorJob = context.job == CastJob.Mirror
        // The HLS stream after a live screen that failed, only when no other protocol of the device mirrors: DLNA's
        // live MPEG-TS is 15 s ahead of the HLS stream, and the core tries it next.
        val hlsAfterLive = target.hls && (target.playQueue || target.playV1) && !otherMirror(device)
        val refused = if (mirrorJob && target.liveScreen) LiveScreenMemory.refused(target.memoryKey) else null
        if (refused != null && !hlsAfterLive) {
            context.journal(CastJournal.Step.Connect, CastJournal.Outcome.Failed, "live screen refused earlier in this run ($refused): the next protocol")
            return CastResult.Err(CastError.NotSupported("AirPlay live screen refused earlier: $refused"))
        }
        val live = mirrorJob && target.liveScreen && refused == null
        var found = false
        val onFound = { if (!found) { found = true; context.progress(ConnectStep.Found) } }
        val first = try {
            try {
                open(mirror = live, onFound)
            } catch (e: LiveScreenRefused) {
                LiveScreenMemory.refuse(target.memoryKey, e.error.detail ?: e.error.toString())
                if (!hlsAfterLive) return CastResult.Err(CastError.NotSupported("AirPlay live screen: ${e.error.detail ?: e.error}"))
                open(mirror = false, onFound)
            }
        } catch (e: AirPlayFailure) {
            return CastResult.Err(e.error)
        }
        context.progress(ConnectStep.Secured)
        // Which way media goes to this receiver, for hardware reports.
        context.journal(
            CastJournal.Step.Connect, CastJournal.Outcome.Ok,
            "session ${if (first.mirror) "LiveScreen" else first.mode.toString()} · features 0x${java.lang.Long.toHexString(target.features)}" +
                " · flags 0x${java.lang.Long.toHexString(target.flags)} · model ${target.model ?: "?"}",
        )
        val volume = if (context.job == CastJob.Media) readVolume(first) else null
        return CastResult.Ok(
            AirPlayConnection(
                first = first,
                scope = context.scope,
                reopen = { open(mirror = false) {} },
                hlsAfterLive = hlsAfterLive,
                lease = { context.http() },
                volumeDb = volume,
                clock = clock,
                log = log,
            ),
        )
    }

    /** Another protocol of [device] that Allcast mirrors with (DLNA's stream, Google Cast). */
    private fun otherMirror(device: Device): Boolean = device.endpoints.any {
        it.protocol != Protocol.AirPlay && it.protocol in Device.Ranking.Mirror &&
            (Capability.Mirror in it.capabilities || Capability.MirrorDelayed in it.capabilities)
    }

    /** `GET_PARAMETER volume` (RAOP): the receiver's volume in dB when it exposes one, else null. Changes nothing. */
    private suspend fun readVolume(s: AirPlaySession): Double? {
        if (s.mode == AirPlayMode.PlayPlain) return null
        return try {
            val r = s.control.request("GET_PARAMETER", null, "volume\r\n".toByteArray(), ControlChannel.TEXT_PARAMETERS)
            if (!r.ok) null else PlaybackParser.parameters(String(r.body, Charsets.UTF_8))["volume"]?.toDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= -144.0 && it <= 0.0 }
        } catch (e: IOException) {
            null
        }
    }
}

/** Reads a file the core serves on the phone's own HTTP server (a photo for `PUT /photo`): plain HTTP/1.0 GET. */
internal object LocalFetch {
    fun get(url: String, maxBytes: Int): ByteArray? = runCatching {
        val u = URI(url)
        if (u.scheme != "http") return null
        Socket().use { s ->
            s.connect(InetSocketAddress(u.host, if (u.port > 0) u.port else 80), 5000)
            s.soTimeout = 10_000
            val path = (u.rawPath ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
            s.getOutputStream().write("GET $path HTTP/1.0\r\nHost: ${u.host}\r\n\r\n".toByteArray(Charsets.US_ASCII))
            val all = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            val input = s.getInputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                all.write(buf, 0, n)
                if (all.size() > maxBytes + 16384) return null
            }
            val bytes = all.toByteArray()
            val p = RtspCodec.parse(bytes, bytes.size) ?: return null
            val status = p.startLine.getOrNull(1)?.toIntOrNull()
            if (status != 200) return null
            // HTTP/1.0 without Content-Length: the body runs to the end.
            if (p.headers["Content-Length"] == null) bytes.copyOfRange(headerLength(bytes), bytes.size) else p.body
        }
    }.getOrNull()

    private fun headerLength(b: ByteArray): Int {
        for (i in 0 until b.size - 3) if (b[i] == 13.toByte() && b[i + 1] == 10.toByte() && b[i + 2] == 13.toByte() && b[i + 3] == 10.toByte()) return i + 4
        return b.size
    }
}
