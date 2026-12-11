package com.allcast.protocol.airplay

import android.content.Context
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJob
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.LinkState
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.data.AppSettings
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.HttpLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The whole sender path against [FakeReceiver] over real sockets: pairing (code, wrong code, memory, transient and
 * its fallback, cancel), the encrypted session, the play queue and `/play`, status from the event channel, volume,
 * the TV hanging up.
 */
class AirPlaySessionTest {
    private val receivers = ArrayList<FakeReceiver>()
    private val scopes = ArrayList<CoroutineScope>()

    @After fun tearDown() {
        receivers.forEach { it.close() }
        scopes.forEach { it.cancel() }
    }

    private class Ctx(override val scope: CoroutineScope, val pins: MutableList<String?>) : CastContext {
        val asked = CopyOnWriteArrayList<Int>()
        val steps = CopyOnWriteArrayList<ConnectStep>()
        override val android: Context get() = throw UnsupportedOperationException()
        override val job = CastJob.Media
        override val settings = AppSettings()
        override val localAddress: String? = null
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? {
            asked += attempt
            return if (pins.isEmpty()) error("no PIN expected (attempt $attempt)") else pins.removeAt(0)
        }
        override suspend fun http(): CastResult<HttpLease> = CastResult.Err(CastError.NoWifi)
    }

    private fun receiver(acc: FakeAccessory = FakeAccessory()) = FakeReceiver(acc).start().also { receivers += it }

    private fun ctx(vararg pins: String?) = Ctx(CoroutineScope(SupervisorJob() + Dispatchers.IO).also { scopes += it }, pins.toMutableList())

    /** Apple TV 4K (tvOS 14.7) features from pyatv's docs: bits 0, 4, 9, 33, 38, 48… */
    private val appleTv = "0x4A7FDFD5,0x3C155FDE"
    /** An LG webOS TV (pyatv PR #2942): no bit 0, bits 33, 38, 48, 49. */
    private val lg = "0x7F8AD0,0xB8BCF46"

    private fun device(r: FakeReceiver, features: String, flags: String, extra: Map<String, String> = emptyMap()): Pair<Device, Endpoint> {
        val e = Endpoint(
            protocol = Protocol.AirPlay,
            host = "127.0.0.1",
            port = r.port,
            capabilities = setOf(Capability.Video, Capability.Audio, Capability.MirrorDelayed),
            attributes = mapOf(
                "features" to "0x" + java.lang.Long.toHexString(com.allcast.discovery.AirPlayTxt.parseFeatures(features)!!),
                "flags" to flags,
                "deviceId" to UUID.randomUUID().toString(),
                "airplayPort" to r.port.toString(),
            ) + extra,
        )
        return Device("d-" + UUID.randomUUID(), "TV", DeviceKind.Tv, listOf(e)) to e
    }

    private suspend fun connect(d: Pair<Device, Endpoint>, ctx: Ctx): CastResult<CastConnection> =
        AirPlayProtocol(clock = { 1L }).connect(d.first, d.second, ctx)

    private fun media(url: String = "http://127.0.0.1:9/t/media/1.mp4") =
        RemoteMedia(url = url, mimeType = "video/mp4", type = MediaType.Video, title = "clip", durationMs = 120_000)

    private suspend fun <T> eventually(what: String, block: () -> T?): T {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            block()?.let { return it }
            kotlinx.coroutines.delay(20)
        }
        throw AssertionError("timed out waiting for $what")
    }

    @Test fun pinPairingThenPlayQueue() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        val d = device(r, appleTv, "0x244")
        val c = ctx("0000", "1234")
        val conn = (connect(d, c) as CastResult.Ok).value
        // Wrong code first, then the right one; the TV showed a code for each attempt.
        assertEquals(listOf(1, 2), c.asked)
        assertEquals(2, r.acc.pinStarts)
        assertEquals(listOf(ConnectStep.Found, ConnectStep.Secured), c.steps)
        assertTrue(conn.capabilities.volume)
        assertEquals(0.5f, conn.status.value.volume!!, 0.001f)
        for (m in listOf("POST /pair-verify", "RECORD ", "GET_PARAMETER ")) assertTrue(m, r.requests.any { it.startsWith(m) })
        assertEquals(2, r.requests.count { it.startsWith("SETUP ") })

        assertTrue(conn.load(media()) is CastResult.Ok)
        val insert = r.commands.first { it["type"] == "insertPlayQueueItem" }
        @Suppress("UNCHECKED_CAST")
        val item = insert["item"] as Map<String, Any?>
        assertEquals("http://127.0.0.1:9/t/media/1.mp4", item["Content-Location"])
        assertEquals("file", item["mediaType"])
        assertEquals(1.0, r.commands.last { it["type"] == "setRate" }["rate"])
        // The receiver's playbackState events become the status.
        val playing = withTimeout(5000) { conn.status.first { it.state == PlaybackState.Playing && it.durationMs != null } }
        assertEquals(120_000L, playing.durationMs)
        assertTrue(r.eventReplies.all { it == 200 })

        assertTrue(conn.pause() is CastResult.Ok)
        assertEquals(0.0, r.commands.last { it["type"] == "setRate" }["rate"])
        assertTrue(conn.seek(30_000) is CastResult.Ok)
        val seek = r.commands.last { it["type"] == "seek" }
        assertEquals(30_000_000_000L, (seek["time"] as Map<*, *>)["value"])
        assertTrue(conn.setVolume(0.5f) is CastResult.Ok)
        val vol = r.bodies.last { it.first.startsWith("SET_PARAMETER") }.second
        assertEquals("volume: -15.000000\r\n", String(vol))

        // The status poll asks playbackInfo and reads the answer from the event channel.
        eventually("playbackInfo") { r.commands.firstOrNull { it["type"] == "playbackInfo" } }

        // A second file: a fresh session, verified from memory, no code asked.
        assertTrue(conn.load(media("http://127.0.0.1:9/t/media/2.mp4")) is CastResult.Ok)
        assertEquals(listOf(1, 2), c.asked)
        assertEquals(2, r.commands.count { it["type"] == "insertPlayQueueItem" })
        assertTrue(r.requests.any { it.startsWith("TEARDOWN") })

        conn.close()
        eventually("teardown") { r.requests.count { it.startsWith("TEARDOWN") }.takeIf { it >= 2 } }

        // Same app run, another connection: the pairing in memory is verified, no code.
        val c2 = ctx()
        val again = connect(d, c2)
        assertTrue(again is CastResult.Ok)
        assertTrue(c2.asked.isEmpty())
        (again as CastResult.Ok).value.close()
    }

    @Test fun transientWhenNoCodeIsAsked() = runBlocking {
        val r = receiver()
        val c = ctx()
        val conn = (connect(device(r, lg, "0x4"), c) as CastResult.Ok).value
        assertTrue(c.asked.isEmpty())
        assertEquals(0, r.acc.pinStarts)
        assertFalse(r.requests.contains("POST /pair-verify"))
        assertTrue(conn.load(media()) is CastResult.Ok)
        assertTrue(r.commands.any { it["type"] == "insertPlayQueueItem" })
        conn.close()
    }

    @Test fun transientRefusedFallsBackToCode() = runBlocking {
        val r = receiver()
        r.transientStatus = 470
        val c = ctx("1234")
        val result = connect(device(r, lg, "0x4"), c)
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(listOf(1), c.asked)
        assertEquals(1, r.acc.pinStarts)
        (result as CastResult.Ok).value.close()
    }

    @Test fun leavingTheCodeScreenCancels() = runBlocking {
        val r = receiver()
        val result = connect(device(r, appleTv, "0x244"), ctx(null))
        assertEquals(CastError.PairingCancelled, (result as CastResult.Err).error)
    }

    @Test fun tooManyWrongCodes() = runBlocking {
        val r = receiver(FakeAccessory(pin = "9999"))
        val result = connect(device(r, appleTv, "0x244"), ctx("1", "2", "3", "4", "5"))
        assertTrue((result as CastResult.Err).error is CastError.PairingFailed)
    }

    @Test fun homeOnlyIsRefusedWithoutConnecting() = runBlocking {
        val r = receiver()
        val result = connect(device(r, appleTv, "0x244", mapOf("homeOnly" to "true")), ctx())
        assertTrue((result as CastResult.Err).error is CastError.Refused)
        assertTrue(r.requests.isEmpty())
        assertFalse(AirPlayProtocol().supports(device(r, appleTv, "0x244", mapOf("homeOnly" to "true")).second, Capability.Video))
    }

    @Test fun unreachable() = runBlocking {
        val r = receiver()
        val d = device(r, appleTv, "0x244")
        r.close()
        val result = connect(d, ctx())
        val e = (result as CastResult.Err).error
        assertTrue(e.toString(), e is CastError.Unreachable && e.retryable)
    }

    @Test fun tvHangsUp() = runBlocking {
        val r = receiver()
        val conn = (connect(device(r, lg, "0x4"), ctx()) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        r.hangUp()
        val end = withTimeout(8000) { conn.link.first { it !is LinkState.Connected } }
        assertEquals(LinkState.Closed, end)
        conn.close()
    }

    /** A receiver with `/play` and no play queue (bit 0 and 38 only): POST /play, /rate, /playback-info. */
    @Test fun playInsideAnEncryptedSession() = runBlocking {
        val r = receiver()
        val features = "0x" + java.lang.Long.toHexString((1L shl 0) or (1L shl 4) or (1L shl 9)) + ",0x" + java.lang.Long.toHexString(1L shl (38 - 32))
        val c = ctx("1234")
        val conn = (connect(device(r, features, "0x200"), c) as CastResult.Ok).value
        assertEquals(1, r.requests.count { it.startsWith("SETUP ") })
        assertTrue(conn.load(media()) is CastResult.Ok)
        val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<*, *>
        assertEquals("http://127.0.0.1:9/t/media/1.mp4", play["Content-Location"])
        assertTrue(r.requests.contains("POST /rate?value=1.000000"))
        val st = withTimeout(5000) { conn.status.first { it.positionMs == 5000L } }
        assertEquals(PlaybackState.Playing, st.state)
        assertEquals(120_000L, st.durationMs)
        assertTrue(conn.seek(10_000) is CastResult.Ok)
        assertTrue(r.requests.contains("POST /scrub?position=10.000000"))
        conn.close()
    }

    /** A queue receiver that refuses the type-130 stream but has `/play`: the session falls back to `/play`. */
    @Test fun queueRefusedFallsBackToPlay() = runBlocking {
        val r = receiver()
        r.streamSetupStatus = 501
        val conn = (connect(device(r, appleTv, "0x244"), ctx("1234")) as CastResult.Ok).value
        assertTrue(conn.load(media()) is CastResult.Ok)
        assertTrue(r.requests.contains("POST /play"))
        conn.close()
    }

    @Test fun photosOnlyWithThePhotoBit() = runBlocking {
        val r = receiver()
        val conn = (connect(device(r, lg, "0x4"), ctx()) as CastResult.Ok).value
        assertFalse(MediaType.Photo in conn.capabilities.media)
        val res = conn.load(RemoteMedia("http://127.0.0.1:9/p.jpg", "image/jpeg", MediaType.Photo, "p"))
        assertTrue((res as CastResult.Err).error is CastError.NotSupported)
        conn.close()
    }
}
