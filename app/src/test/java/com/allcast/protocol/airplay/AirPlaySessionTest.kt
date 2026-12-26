package com.allcast.protocol.airplay

import android.content.Context
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.cast.LinkState
import com.allcast.data.AppSettings
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.cast.CastJournal
import com.allcast.cast.CaptureStats
import com.allcast.cast.MirrorSource
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.capture.FrameBus
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpServer
import com.allcast.stream.MuxFixtures
import com.allcast.stream.PlaylistRules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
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
 * its fallback, cancel), the encrypted session, the play queue and `/play`, status from the event channel, the TV
 * hanging up.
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
        val journal = CopyOnWriteArrayList<String>()
        var server: HttpServer? = null
        @Volatile var clear = false
        @Volatile var reconnect = false
        override val reconnecting: Boolean get() = reconnect
        override fun cleartext() { clear = true }
        override fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) {
            journal += "${step.name} ${outcome.name} $detail"
        }
        override val android: Context get() = throw UnsupportedOperationException()
        override val settings = AppSettings()
        override val localAddress: String? = null
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? {
            asked += attempt
            return if (pins.isEmpty()) error("no PIN expected (attempt $attempt)") else pins.removeAt(0)
        }
        override suspend fun http(): CastResult<HttpLease> = server?.let { CastResult.Ok(it.lease()) } ?: CastResult.Err(CastError.NoWifi)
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
            capabilities = setOf(Capability.MirrorDelayed),
            attributes = mapOf(
                "features" to "0x" + java.lang.Long.toHexString(com.allcast.discovery.AirPlayTxt.parseFeatures(features)!!),
                "flags" to flags,
                "deviceId" to UUID.randomUUID().toString(),
                "airplayPort" to r.port.toString(),
            ) + extra,
        )
        // The delayed screen's session (as after a live screen the receiver refused): LiveScreenTest has the live one.
        LiveScreenMemory.refuse(e.attributes.getValue("deviceId"), "not under test here")
        return Device("d-" + UUID.randomUUID(), "TV", DeviceKind.Tv, listOf(e)) to e
    }

    private suspend fun connect(d: Pair<Device, Endpoint>, ctx: Ctx): CastResult<CastConnection> =
        AirPlayProtocol().connect(d.first, d.second, ctx)

    private suspend fun <T> eventually(what: String, block: () -> T?): T {
        val end = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < end) {
            block()?.let { return it }
            kotlinx.coroutines.delay(20)
        }
        throw AssertionError("timed out waiting for $what")
    }

    /** Starts the delayed screen on [conn] and waits until [r] reports it plays (its position moves). */
    private suspend fun mirrored(r: FakeReceiver, conn: AirPlayConnection) = kotlinx.coroutines.coroutineScope {
        r.fetchOnPlay = true
        r.queuePosition = 10.0
        r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
        conn.stallProofMs = conn.playProofMs
        val mirroring = async { conn.startMirroring(FakeSource()) }
        // A `/play` receiver fetches the playlist itself; for a play-queue one, fetch it as the TV would.
        val insert = eventually("the TV's fetch or the queue item") {
            if (r.fetched.isNotEmpty()) emptyMap() else r.commands.firstOrNull { it["type"] == "insertPlayQueueItem" }
        }
        (insert["item"] as? Map<*, *>)?.get("Content-Location")?.let { url ->
            kotlinx.coroutines.withContext(Dispatchers.IO) { java.net.URL(url.toString()).readBytes() }
        }
        kotlinx.coroutines.delay(2500)
        r.queuePosition = 11.5
        r.playbackInfo = r.playbackInfo + ("position" to 11.5)
        val result = withTimeout(10_000) { mirroring.await() }
        assertTrue(result.toString(), result is CastResult.Ok)
    }

    @Test fun pinPairingIsRemembered() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        val d = device(r, appleTv, "0x244")
        val c = ctx("0000", "1234")
        val conn = (connect(d, c) as CastResult.Ok).value
        // Wrong code first, then the right one; the TV showed a code for each attempt.
        assertEquals(listOf(1, 2), c.asked)
        assertEquals(2, r.acc.pinStarts)
        assertEquals(listOf(ConnectStep.Found, ConnectStep.Encrypted), c.steps)
        for (m in listOf("POST /pair-verify", "RECORD ")) assertTrue(m, r.requests.any { it.startsWith(m) })
        assertEquals(2, r.requests.count { it.startsWith("SETUP ") })

        conn.close()
        eventually("teardown") { r.requests.firstOrNull { it.startsWith("TEARDOWN") } }

        // Same app run, another connection: the pairing in memory is verified, no code.
        val c2 = ctx()
        val again = connect(d, c2)
        assertTrue(again is CastResult.Ok)
        assertTrue(c2.asked.isEmpty())
        (again as CastResult.Ok).value.close()
    }

    /** The same device as [d], at [r] now, announcing [flags] (its TXT changed: say, no code and transient pairing). */
    private fun reannounced(d: Pair<Device, Endpoint>, r: FakeReceiver, flags: String): Pair<Device, Endpoint> {
        val e = d.second.copy(port = r.port, attributes = d.second.attributes + mapOf("flags" to flags, "airplayPort" to r.port.toString()))
        return d.first.copy(endpoints = listOf(e)) to e
    }

    /** M1 of pair-setup with the transient flag, as [r] received them. */
    private fun transientTries(r: FakeReceiver) =
        r.bodies.count { (k, b) -> k == "POST /pair-setup" && Tlv8.decode(b)[Tlv8.FLAGS] != null }

    /** M3 of pair-setup (the SRP proof made with the code), as [r] received them. */
    private fun proofs(r: FakeReceiver) =
        r.bodies.count { (k, b) -> k == "POST /pair-setup" && Tlv8.decode(b)[Tlv8.STATE]?.firstOrNull()?.toInt() == 3 }

    /** Pairs [d] at [r] with the code 1234 and closes the session. */
    private suspend fun pairedByCode(r: FakeReceiver, d: Pair<Device, Endpoint>) {
        (connect(d, ctx("1234")) as CastResult.Ok).value.close()
        eventually("teardown") { r.requests.firstOrNull { it.startsWith("TEARDOWN") } }
    }

    /**
     * AIRPLAY-2: a TV paired by code in this run that says it forgot us gets a new code, never a transient pairing,
     * even when its TXT now offers one.
     */
    @Test fun aTvPairedByCodeThatForgotUsAsksForACodeAgain() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        val d = device(r, lg, "0x8")
        pairedByCode(r, d)
        r.acc.controllers.clear() // The TV was reset: it answers pair-verify with an authentication error.
        val c = ctx("1234")
        val result = connect(reannounced(d, r, "0x4"), c)
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(listOf(1), c.asked)
        assertEquals(0, transientTries(r))
        (result as CastResult.Ok).value.close()
    }

    /**
     * What a cast needs to wait for the phone's Wi-Fi to come back (CastController.comeBack): a TV paired by code shows
     * the same identity on every connection, one taken without a code shows none.
     */
    @Test fun onlyATvPairedByCodeHasAnIdentity() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        val d = device(r, lg, "0x8")
        val identities = listOf(ctx("1234"), ctx()).map { c ->
            (connect(d, c) as CastResult.Ok).value.let { conn -> conn.peerIdentity.also { conn.close() } }
        }
        assertEquals(64, identities[0]?.length)
        assertEquals(identities[0], identities[1])
        val open = receiver()
        val conn = (connect(device(open, lg, "0x4"), ctx()) as CastResult.Ok).value
        assertEquals(1, transientTries(open))
        assertEquals(null, conn.peerIdentity)
        conn.close()
    }

    /**
     * AIRPLAY-2: another receiver answering for a TV paired by code in this run (same accessory id, another key; or
     * another id) while the cast reconnects is refused: ReceiverChanged, the pinned key kept, no code asked and no
     * transient pairing tried.
     */
    @Test fun anImpostorOfATvPairedByCodeIsRefused() = runBlocking {
        for (sameId in listOf(true, false)) {
            val r = receiver(FakeAccessory(pin = "1234"))
            val d = device(r, lg, "0x8")
            pairedByCode(r, d)
            val key = d.second.attributes.getValue("deviceId")
            val pinned = PairingMemory[key]!!
            val impostor = receiver(if (sameId) FakeAccessory(pin = "1234", id = r.acc.id) else FakeAccessory(pin = "1234", id = "EE:EE:EE:00:00:01".toByteArray()))
            val c = ctx("1234").apply { reconnect = true }
            val result = connect(reannounced(d, impostor, "0x4"), c)
            assertTrue("$sameId $result", (result as? CastResult.Err)?.error is CastError.ReceiverChanged)
            assertTrue(c.asked.isEmpty())
            assertEquals(0, impostor.acc.pinStarts)
            assertEquals(0, transientTries(impostor))
            assertTrue(PairingMemory[key] === pinned)
        }
    }

    /**
     * A TV paired by code, then reset (another key) before the user starts a new cast: a new code is asked (only the TV
     * in front of the user shows it), never a transient pairing, rather than a refusal on every cast until the app
     * is killed.
     */
    @Test fun aTvReKeyedBetweenTwoCastsAsksForACode() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        val d = device(r, lg, "0x8")
        pairedByCode(r, d)
        val reset = receiver(FakeAccessory(pin = "1234", id = r.acc.id))
        val c = ctx("1234")
        val result = connect(reannounced(d, reset, "0x4"), c)
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(listOf(1), c.asked)
        assertEquals(1, reset.acc.pinStarts)
        assertEquals(0, transientTries(reset))
        (result as CastResult.Ok).value.close()
    }

    /**
     * AIRPLAY-2: a receiver that made us forget a TV paired by code (pair-verify refused, no code typed) gets no
     * transient pairing on the next attempt either: a TV paired by code in this run always asks for a code.
     */
    @Test fun aForgottenTvPairedByCodeIsNeverPairedTransiently() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        val d = device(r, lg, "0x8")
        pairedByCode(r, d)
        val impostor = receiver(FakeAccessory(pin = "9999", id = r.acc.id))
        impostor.acc.controllers.clear()
        // Pair-verify refused (it does not know us): the key is forgotten, a code asked, the user leaves.
        val first = connect(reannounced(d, impostor, "0x4"), ctx(null))
        assertTrue(first.toString(), (first as? CastResult.Err)?.error is CastError.PairingCancelled)
        assertTrue(PairingMemory[d.second.attributes.getValue("deviceId")] == null)
        // Again (a reconnection, the user trying again): still a code, never the transient pairing.
        val second = connect(reannounced(d, impostor, "0x4"), ctx(null))
        assertTrue(second.toString(), (second as? CastResult.Err)?.error is CastError.PairingCancelled)
        assertEquals(0, transientTries(impostor))
    }

    /** AIRPLAY-3: a connection dropped after the code's proof went out is not tried again with the same code. */
    @Test fun aCodeIsNotTriedTwiceOnOneEntry() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        r.resetSetupState = 3
        r.resetSetups = 1
        val c = ctx("1234")
        val result = connect(device(r, appleTv, "0x244"), c)
        assertTrue(result.toString(), result is CastResult.Err)
        assertEquals(1, proofs(r))
        assertEquals(listOf(1), c.asked)
    }

    /** A connection dropped before the code was tried (the TV closed it while the code was typed): same code again. */
    @Test fun aCodeIsTriedAgainWhenTheTvDroppedTheConnectionBeforeIt() = runBlocking {
        val r = receiver(FakeAccessory(pin = "1234"))
        r.resetSetupState = 1
        r.resetSetups = 1
        val c = ctx("1234")
        val result = connect(device(r, appleTv, "0x244"), c)
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(1, proofs(r))
        assertEquals(listOf(1), c.asked)
        (result as CastResult.Ok).value.close()
    }

    /**
     * AIRPLAY-1: a receiver that says the TV shows a code but offers only AirPlay 1 in clear is refused before any
     * byte goes to it; one that asks for no code plays in clear, with no « Connexion chiffrée » step.
     */
    @Test fun plainPlayIsRefusedWhenTheTvAsksForACode() = runBlocking {
        val r = receiver()
        val c = ctx()
        val result = connect(device(r, "0x11", "0x8"), c)
        assertTrue(result.toString(), (result as? CastResult.Err)?.error is CastError.PairingFailed)
        assertTrue(r.requests.isEmpty())
        assertTrue(c.steps.isEmpty())

        val plain = ctx()
        val ok = connect(device(r, "0x11", "0x4"), plain)
        assertTrue(ok.toString(), ok is CastResult.Ok)
        assertTrue(plain.clear)
        assertEquals(listOf(ConnectStep.Found), plain.steps)
        (ok as CastResult.Ok).value.close()
    }

    @Test fun transientWhenNoCodeIsAsked() = runBlocking {
        val r = receiver()
        val c = ctx()
        val conn = (connect(device(r, lg, "0x4"), c) as CastResult.Ok).value
        assertTrue(c.asked.isEmpty())
        assertEquals(0, r.acc.pinStarts)
        assertFalse(r.requests.contains("POST /pair-verify"))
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

    /**
     * Cancelled while pairing (Stop, the page left, a reconnection cancelled): the control connection is closed at
     * once, in transient pairing and in the pair-verify of a pairing made earlier, never left open on a TV that
     * serves one sender at a time.
     */
    @Test fun cancelWhilePairingClosesTheConnection() = runBlocking {
        for (known in listOf(false, true)) {
            val r = receiver(FakeAccessory(pin = "1234"))
            val d = if (known) device(r, appleTv, "0x244") else device(r, lg, "0x4")
            if (known) {
                (connect(d, ctx("1234")) as CastResult.Ok).value.close()
                eventually("the first session closed") { r.sendersClosed.takeIf { it > 0 } }
                kotlinx.coroutines.delay(300)
            }
            val closedBefore = r.sendersClosed
            r.pairDelayMs = 400
            val path = if (known) "POST /pair-verify" else "POST /pair-setup"
            val before = r.requests.count { it == path }
            val attempt = async(Dispatchers.IO) { connect(d, ctx()) }
            eventually(path) { r.requests.count { it == path }.takeIf { it > before } }
            attempt.cancelAndJoin()
            eventually("the connection closed (known pairing: $known)") { r.sendersClosed.takeIf { it > closedBefore } }
        }
    }

    @Test fun leavingTheCodeScreenCancels() = runBlocking {
        val r = receiver()
        val result = connect(device(r, appleTv, "0x244"), ctx(null))
        assertEquals(CastError.PairingCancelled, (result as CastResult.Err).error)
    }

    @Test fun tooManyWrongCodes() = runBlocking {
        val r = receiver(FakeAccessory(pin = "9999"))
        val result = connect(device(r, appleTv, "0x244"), ctx("1", "2", "3", "4", "5"))
        assertEquals(CastError.PairingFailed("too many wrong codes", CastError.Why.WrongCodes), (result as CastResult.Err).error)
    }

    @Test fun homeOnlyIsRefusedWithoutConnecting() = runBlocking {
        val r = receiver()
        val result = connect(device(r, appleTv, "0x244", mapOf("homeOnly" to "true")), ctx())
        assertTrue((result as CastResult.Err).error is CastError.Refused)
        assertTrue(r.requests.isEmpty())
        assertFalse(AirPlayProtocol().supports(device(r, appleTv, "0x244", mapOf("homeOnly" to "true")).second, Capability.MirrorDelayed))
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
        r.hangUp()
        val end = withTimeout(8000) { conn.link.first { it !is LinkState.Connected } }
        assertEquals(LinkState.Closed, end)
        conn.close()
    }

    /** A queue receiver that refuses the type-130 stream but has `/play`: the session falls back to `/play`. */
    @Test fun queueRefusedFallsBackToPlay() = runBlocking {
        val r = receiver()
        r.streamSetupStatus = 501
        val c = ctx("1234")
        val conn = (connect(device(r, appleTv, "0x244"), c) as CastResult.Ok).value
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok session PlayEncrypted") })
        conn.close()
    }

    /** bits 0, 4, 9 and 38: `/play` inside an encrypted session, no play queue. */
    private val playOnly = "0x" + java.lang.Long.toHexString((1L shl 0) or (1L shl 4) or (1L shl 9)) + ",0x" + java.lang.Long.toHexString(1L shl (38 - 32))

    /** The `/play` request as pyatv sends it (AirPlayV2.play_url): body, headers, then the properties and the rate. */
    @Test fun playRequestMatchesPyatv() = runBlocking {
        val r = receiver()
        r.playbackInfo = spinning
        withServer { c ->
        val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
        val mirroring = async { conn.startMirroring(FakeSource()) }
        eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
        eventually("the end times") { r.requests.firstOrNull { it == "PUT /setProperty?reverseEndTime" } }
        @Suppress("UNCHECKED_CAST")
        val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<String, Any?>
        assertEquals(
            setOf(
                "Content-Location", "Start-Position-Seconds", "uuid", "streamType", "mediaType", "playbackRestrictions",
                "referenceRestrictions", "clientBundleID", "clientProcName", "volume", "rate",
            ),
            play.keys,
        )
        assertTrue(play["Content-Location"].toString(), play["Content-Location"].toString().endsWith("/index.m3u8"))
        assertEquals(0.0, play["Start-Position-Seconds"])
        assertEquals(1L, (play["streamType"] as Number).toLong())
        assertEquals("streaming", play["mediaType"])
        assertEquals(1.0, play["rate"])
        assertEquals(3L, (play["referenceRestrictions"] as Number).toLong())
        // Nothing borrowed from an Apple device.
        assertFalse(play.keys.any { it in setOf("model", "osBuildVersion", "SenderMACAddress") })
        val h = r.headers.first { it.first == "POST /play" }.second
        assertEquals(ControlChannel.BPLIST, h["Content-Type"])
        assertEquals("1", h["X-Apple-ProtocolVersion"])
        assertEquals("1", h["X-Apple-Stream-ID"])
        assertTrue(h["X-Apple-Session-ID"]!!.matches(Regex("[0-9A-F-]{36}")))
        // Then, in pyatv's order: the properties, the rate (without it the item starts paused), the end times.
        val after = r.requests.dropWhile { it != "POST /play" }.drop(1).take(5)
        assertEquals(
            listOf(
                "PUT /setProperty?isInterestedInDateRange", "PUT /setProperty?actionAtItemEnd", "POST /rate?value=1.000000",
                "PUT /setProperty?forwardEndTime", "PUT /setProperty?reverseEndTime",
            ),
            after,
        )
        mirroring.cancel()
        conn.close()
        }
    }

    /** The end of a session stops the receiver's player (POST /stop), then TEARDOWN, then closes every socket. */
    @Test fun teardownSendsStopThenTeardown() = runBlocking {
        val r = receiver()
        withServer { c ->
        val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
        mirrored(r, conn)
        conn.close()
        val tail = r.requests.filter { it == "POST /stop" || it.startsWith("TEARDOWN") }
        assertEquals(listOf("POST /stop", "TEARDOWN"), tail.map { it.substringBefore(" rtsp") }.map { it.trim() })
        val stop = r.headers.first { it.first == "POST /stop" }.second
        assertTrue(stop["X-Apple-Session-ID"] != null)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Link Ended teardown: stop 200, TEARDOWN 200") })
        }
        // Nothing played: no /stop, TEARDOWN only.
        val r2 = receiver()
        val conn2 = (connect(device(r2, playOnly, "0x200"), ctx("1234")) as CastResult.Ok).value
        conn2.close()
        assertFalse(r2.requests.contains("POST /stop"))
        assertTrue(r2.requests.any { it.startsWith("TEARDOWN") })
    }

    /** The play queue's item is stopped with the queue's own `stop` before TEARDOWN. */
    @Test fun queueTeardownStopsTheItem() = runBlocking {
        val r = receiver()
        withServer { c ->
            val conn = (connect(device(r, lg, "0x4"), c) as CastResult.Ok).value as AirPlayConnection
            mirrored(r, conn)
            conn.close()
            assertTrue(r.commands.any { it["type"] == "stop" })
            assertTrue(r.requests.indexOfFirst { it.startsWith("TEARDOWN") } > r.requests.lastIndexOf("POST /command"))
        }
    }

    /** A receiver that never answers TEARDOWN: the session is closed on time anyway, and the journal says so. */
    @Test fun teardownIsBoundedWhenTheReceiverHangs() = runBlocking {
        val r = receiver()
        r.silentTeardown = true
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            mirrored(r, conn)
            val t0 = System.nanoTime()
            conn.close()
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("closed in $ms ms", ms < AirPlaySession.TEARDOWN_STEP_MS * 2 + 1000)
            assertTrue(c.journal.toString(), c.journal.any { it.contains("teardown: stop 200, TEARDOWN timeout") })
        }
    }

    /**
     * A pair-verify reset right after a previous session (the TV still busy closing it) is tried once more, on a new
     * connection after a short pause, with the keys of this app run: no code asked again.
     */
    @Test fun pairVerifyResetIsRetriedOnce() = runBlocking {
        val r = receiver()
        val d = device(r, appleTv, "0x244")
        (connect(d, ctx("1234")) as CastResult.Ok).value.close()
        r.resetVerifies = 1
        val c = ctx()
        val before = r.requests.count { it == "POST /pair-verify" }
        val again = connect(d, c)
        assertTrue(again.toString(), again is CastResult.Ok)
        assertTrue(c.asked.isEmpty())
        // The reset M1, then M1 and M3 of the retry.
        assertEquals(3, r.requests.count { it == "POST /pair-verify" } - before)
        assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Failed pair-verify:") && it.contains("again in") })
        (again as CastResult.Ok).value.close()

        // Twice in a row: the second failure is final, and the pairing is kept (it was the link, not the keys).
        r.resetVerifies = 2
        val third = connect(d, ctx())
        val e = (third as CastResult.Err).error
        assertTrue(e.toString(), e is CastError.LinkLost || e is CastError.Timeout)
        assertTrue(PairingMemory[d.second.attributes["deviceId"]!!] != null)
    }

    /**
     * A TV paired by code that is only busy at pair-verify (HTTP 503, TLV error 7) is tried once more, then the cast
     * fails: its pairing is kept and no code is asked, on either.
     */
    @Test fun aBusyAnswerAtPairVerifyKeepsThePairing() = runBlocking {
        for ((status, tlvError) in listOf(503 to 0, 200 to Tlv8.ERROR_BUSY)) {
            val what = "status $status, TLV error $tlvError"
            val r = receiver()
            r.refusedVerifyStatus = status
            r.refusedVerifyError = tlvError
            val d = device(r, appleTv, "0x244")
            pairedByCode(r, d)
            r.refusedVerifies = 1
            val c = ctx()
            val again = connect(d, c)
            assertTrue("$what: $again", again is CastResult.Ok)
            assertTrue("$what: ${c.journal}", c.journal.any { it.startsWith("Connect Failed pair-verify:") && it.contains("again in") })
            assertTrue(what, c.asked.isEmpty())
            (again as CastResult.Ok).value.close()

            // Still busy at the second try: this cast fails, the next one needs no code either.
            r.refusedVerifies = 2
            val c2 = ctx()
            val busy = connect(d, c2)
            assertTrue("$what: $busy", busy is CastResult.Err)
            if (tlvError == 0) assertEquals(CastError.Refused("pairing: 503", CastError.Why.Busy), (busy as CastResult.Err).error)
            assertTrue(what, c2.asked.isEmpty())
            assertTrue(what, PairingMemory[d.second.attributes["deviceId"]!!] != null)
        }
    }

    /** Any other error at pair-verify (500 here) may be a TV that forgot us: a new code is asked at once. */
    @Test fun anotherErrorAtPairVerifyAsksForACode() = runBlocking {
        val r = receiver()
        val d = device(r, appleTv, "0x244")
        pairedByCode(r, d)
        r.refusedVerifyStatus = 500
        r.refusedVerifies = 1
        val c = ctx("1234")
        val result = connect(d, c)
        assertTrue(result.toString(), result is CastResult.Ok)
        assertEquals(listOf(1), c.asked)
        (result as CastResult.Ok).value.close()
    }

    /** A new session with a receiver waits for the previous one's teardown (capped). */
    @Test fun newSessionWaitsForTeardown() = runBlocking {
        val done = Teardowns.begin("tv-x")
        val waited = launch(Dispatchers.IO) {
            val t0 = System.nanoTime()
            assertTrue(Teardowns.await("tv-x", 5000))
            assertTrue((System.nanoTime() - t0) / 1_000_000 >= 150)
        }
        kotlinx.coroutines.delay(200)
        Teardowns.end("tv-x", done)
        withTimeout(2000) { waited.join() }
        assertFalse(Teardowns.await("tv-x", 5000))
    }

    /**
     * The phone's screen, faked: 30 s of encoded frames published faster than real time once the stream subscribed
     * (once, also when it is opened again after a live screen that failed).
     */
    private class FakeSource : MirrorSource {
        override val bus = FrameBus()
        var request: StreamRequest? = null
        private val started = java.util.concurrent.atomic.AtomicBoolean(false)
        override val stats = MutableStateFlow(CaptureStats())
        override fun requestKeyFrame() {}
        override fun setBitrateShare(share: Double) {}
        override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
            this.request = request
            bus.setVideoFormat(MuxFixtures.video)
            bus.setAudioFormat(MuxFixtures.audio)
            if (started.compareAndSet(false, true)) kotlin.concurrent.thread(isDaemon = true, name = "fake-capture") {
                while (bus.subscriberCount == 0) Thread.sleep(10)
                MuxFixtures.frames(30.0, gop = 120).forEach { bus.publish(it); Thread.sleep(0, 500_000) }
            }
            return CastResult.Ok(StreamFormat(MuxFixtures.video, MuxFixtures.audio))
        }
    }

    /**
     * The delayed screen on a `/play` TV that is not an Apple TV: 4-second segments, the URL sent only once the
     * playlist has a legal live start point (what the TV then fetches follows RFC 8216), the TV's requests and its
     * `/playback-info` reports in the journal, Ok only once the TV reports it plays, then `/stop` and TEARDOWN.
     */
    @Test fun delayedScreenOnAPlayTv() = runBlocking {
        val r = receiver()
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = conn.playProofMs
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok session PlayEncrypted · features 0x") })
            val source = FakeSource()
            val mirroring = async { conn.startMirroring(source) }
            val playlist = eventually("the TV's fetch") { r.fetched.firstOrNull() }
            assertEquals(emptyList<String>(), PlaylistRules.liveStartViolations(playlist))
            assertTrue(playlist, playlist.contains("#EXT-X-TARGETDURATION:4\n"))
            eventually("journal") { c.journal.firstOrNull { it.startsWith("Serve Ok GET index.m3u8 from 127.0.0.1") } }
            eventually("status") { c.journal.firstOrNull { it.startsWith("Status Started playback-info: ready=false empty=true") } }
            // Still on « Connexion en cours » while the TV only buffers.
            assertFalse(mirroring.isCompleted)
            // Ready with a rate is not enough: only the position moving is.
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
            kotlinx.coroutines.delay(2500)
            assertFalse(mirroring.isCompleted)
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 11.5)
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            assertTrue(c.journal.toString(), c.journal.any { it == "Status Ok receiver plays: position 10.0 -> 11.5 s" })
            assertEquals(AirPlayConnection.SEGMENT_S, source.request!!.keyFrameIntervalS)
            @Suppress("UNCHECKED_CAST")
            val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<String, Any?>
            assertEquals("streaming", play["mediaType"])
            val started = c.journal.first { it.startsWith("StartMirroring Started HLS 127.0.0.1:") }
            assertTrue(started, started.contains("PlayEncrypted · target 4 s") && started.contains("audio yes"))
            assertFalse(started, started.contains("airplay/"))
            assertFalse(r.requests.contains("POST /stop"))
            conn.stopMirroring()
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
            assertEquals(1, r.requests.count { it == "POST /stop" })
            assertTrue(r.requests.any { it.startsWith("TEARDOWN") })
        }
    }

    /**
     * The delayed screen's HLS stream owns its lease on the local server: stopMirroring, or close alone, lets it go,
     * so the server stops once the cast is over and nothing is served under the old token.
     */
    @Test fun delayedScreenLetsItsLeaseGo() = runBlocking {
        for (stop in listOf(true, false)) {
            val r = receiver()
            withServer { c ->
                val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
                mirrored(r, conn)
                assertEquals(1, c.server!!.leaseCount)
                if (stop) {
                    conn.stopMirroring()
                    assertEquals("after stopMirroring", 0, c.server!!.leaseCount)
                }
                conn.close()
                assertEquals("after close (stopMirroring first: $stop)", 0, c.server!!.leaseCount)
            }
        }
    }

    /**
     * A TV that accepts the delayed screen and spins (the Philips 55OLED760): past the deadline the item is stopped on
     * the TV and the answer is NotSupported, which the core takes to the next protocol on the same capture.
     */
    @Test fun delayedScreenNeverPlayedFallsBack() = runBlocking {
        val r = receiver()
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.playProofMs = 2500
            val t0 = System.nanoTime()
            val result = conn.startMirroring(FakeSource())
            val error = (result as CastResult.Err).error
            assertTrue(error.toString(), error is CastError.NotSupported)
            // Short: the core journals it again; the evidence is in the connection's own line.
            assertEquals("AirPlay receiver accepted the stream but never played it: no sign of life in 2.5 s", error.detail)
            val playAt = r.requests.indexOf("POST /play")
            val stopAt = r.requests.indexOf("POST /stop")
            assertTrue(r.requests.toString(), playAt >= 0 && stopAt > playAt)
            assertTrue((System.nanoTime() - t0) / 1_000_000 >= 2500)
            val failed = c.journal.single { it.startsWith("StartMirroring Failed receiver accepted the stream but never played it") }
            assertTrue(failed, failed.contains("(no sign of life in 2.5 s): playback-info ready=false") && failed.contains("fetched playlist x1, segments x0"))
            assertTrue(failed, failed.contains("life: none") && failed.endsWith("stop: 200") && !failed.contains("airplay/"))
            // What the core does next: stopMirroring() then close(); the item is not stopped twice.
            conn.stopMirroring()
            conn.close()
            assertEquals(1, r.requests.count { it == "POST /stop" })
        }
    }

    /** A TV that gives no sign of life is given up on at the stall deadline, not the full one. */
    @Test fun noSignOfLifeGivesUpEarly() = runBlocking {
        val r = receiver()
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 1500
            conn.playProofMs = 30_000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: no sign of life in 1.5 s"), error)
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 20_000)
            conn.close()
        }
    }

    /** A TV that looks alive (ready, rate 1, buffer fine) but whose position never moves: the full deadline, then fallback. */
    @Test fun aliveButStillFallsBackAtTheDeadline() = runBlocking {
        val r = receiver()
        r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 5.0)
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 2500
            conn.playProofMs = 4000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: no moving position in 4 s"), error)
            assertTrue((System.nanoTime() - t0) / 1_000_000 >= 4000)
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed") && it.contains("life: playback-info readyToPlay, rate 1.0") })
            conn.close()
        }
    }

    /** A receiver error ends the wait at once, as a stream error (the stream notice if no protocol is left). */
    @Test fun receiverErrorWhileWaiting() = runBlocking {
        val r = receiver()
        r.playbackInfo = mapOf("error" to mapOf("code" to -12938L, "domain" to "CoreMediaErrorDomain"))
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(
                CastError.StreamNotSupported("AirPlay receiver accepted the stream but never played it: reported playback-info error -12938 CoreMediaErrorDomain"),
                error,
            )
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
        }
    }

    /** Leaving « Connexion en cours » while the TV has not played yet: the item is stopped and the stream closed. */
    @Test fun cancelWhileWaitingForPlayback() = runBlocking {
        val r = receiver()
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
            val mirroring = launch(Dispatchers.IO) { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("a report") { c.journal.firstOrNull { it.startsWith("Status Started playback-info:") } }
            withTimeout(3000) { mirroring.cancelAndJoin() }
            assertTrue(r.requests.toString(), r.requests.contains("POST /stop"))
            assertTrue(c.journal.toString(), c.journal.any { it == "StartMirroring Cancelled cancelled while waiting for playback; stop: 200" })
            conn.close()
            assertEquals(1, r.requests.count { it == "POST /stop" })
        }
    }

    /** stopMirroring() during the wait ends it at once (no deadline to sit out). */
    @Test fun stopWhileWaitingForPlayback() = runBlocking {
        val r = receiver()
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, playOnly, "0x200"), c) as CastResult.Ok).value
            val mirroring = async(Dispatchers.IO) { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            conn.stopMirroring()
            val result = withTimeout(3000) { mirroring.await() }
            assertEquals(CastResult.Err(CastError.Failed("stopped before playback")), result)
            assertEquals(1, r.requests.count { it == "POST /stop" })
            conn.close()
        }
    }

    /** The Philips 55OLED760's features (journal of 2026-12): play queue (33, 49), HAP pairing, HLS, no `/play` bit. */
    private val philips = "0x7F8AD0,0x18BCF46"
    /** The same with bit 0 (`/play`) too: a queue receiver that `/play` can stand in for. */
    private val queueAndPlay = "0x7F8AD1,0x18BCF46"

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    /**
     * The Philips 55OLED760: the play queue's item is answered with `unhandledURLRequest` and the playlist is never
     * fetched. The same stream goes by `/play` in the same session, and the usual proof judges it.
     */
    @Test fun queueUnhandledUrlGoesOnByPlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok session Queue") })
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
            kotlinx.coroutines.delay(1500)
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 11.5)
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            // The queue's item was removed before /play, and /play carries the same playlist.
            val insert = r.commands.first { it["type"] == "insertPlayQueueItem" }
            assertTrue(r.commands.toString(), r.commands.any { it["type"] == "stop" })
            @Suppress("UNCHECKED_CAST")
            val play = Plist.decode(r.bodies.first { it.first == "POST /play" }.second) as Map<String, Any?>
            assertEquals((insert["item"] as Map<*, *>)["Content-Location"], play["Content-Location"])
            assertEquals("streaming", play["mediaType"])
            val switched = c.journal.single { it.contains("-> /play") }
            assertTrue(switched, switched.startsWith("StartMirroring Started queue unhandledURL (asked for http:…/index.m3u8 (Allcast's)) -> /play; queue stop: 200"))
            assertFalse(switched, switched.contains("airplay/"))
            // Playback is proven by the position moving on: from 1.0 or from 10.0, whichever poll saw it first.
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Status Ok receiver plays: position ") })
            // Stopping now takes the /play path.
            conn.stopMirroring()
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
        }
    }

    /** The queue says unhandledURL and so does /play: NotSupported at once, no stall deadline sat out. */
    @Test fun unhandledUrlTwiceFailsFast() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.unhandledOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(
                CastError.NotSupported("AirPlay receiver accepted the stream but never played it: asked Allcast to fetch http:…/index.m3u8 (Allcast's) (unhandledURLRequest)"),
                error,
            )
            assertTrue(ms(t0).toString(), ms(t0) < 10_000)
            assertTrue(r.requests.contains("POST /play") && r.requests.contains("POST /stop"))
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started queue unhandledURL") && it.contains("-> /play") })
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed") && it.contains("fetched playlist x0") })
            conn.close()
        }
    }

    /** The queue says unhandledURL, /play is accepted but the playlist is never fetched: NotSupported at the fetch deadline. */
    @Test fun unhandledUrlThenPlayNeverFetched() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1500
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: playlist not fetched in 1.5 s"), error)
            assertTrue(ms(t0).toString(), ms(t0) < 10_000)
            assertEquals(1, r.requests.count { it == "POST /play" })
            assertTrue(r.requests.contains("POST /stop"))
            conn.close()
        }
    }

    /**
     * A queue receiver that also has `/play` (bit 0) and never fetches the playlist (no unhandledURL either) is tried
     * by /play after the fetch deadline; that alone does not send the connection's later items to /play.
     */
    @Test fun queueNeverFetchedGoesOnByPlay() = runBlocking {
        val r = receiver()
        r.fetchOnPlay = true
        r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
        withServer { c ->
            val conn = (connect(device(r, queueAndPlay, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1000
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            kotlinx.coroutines.delay(1200)
            r.playbackInfo = r.playbackInfo + ("position" to 12.0)
            assertTrue(withTimeout(5000) { mirroring.await() } is CastResult.Ok)
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started queue playlist not fetched in 1 s -> /play") })
            conn.stopMirroring()
            assertEquals(1, r.requests.count { it == "POST /play" })
            conn.close()
        }
    }

    /** The queue says « stopped » for the item it never loaded, before /play: the TV did not end the cast. */
    @Test fun aQueueThatSaysStoppedBeforePlayDoesNotEndTheCast() = runBlocking {
        val r = receiver()
        r.queuePosition = null
        r.fetchOnPlay = true
        r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
        withServer { c ->
            val conn = (connect(device(r, queueAndPlay, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1500
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("the queue item") { r.commands.firstOrNull { it["type"] == "insertPlayQueueItem" } }
            kotlinx.coroutines.delay(500)
            assertFalse(r.requests.contains("POST /play"))
            r.sendEvent(r.stopped)
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            kotlinx.coroutines.delay(1200)
            r.playbackInfo = r.playbackInfo + ("position" to 12.0)
            assertTrue(withTimeout(5000) { mirroring.await() } is CastResult.Ok)
            assertTrue(c.journal.toString(), c.journal.any { it.contains("queue: playbackState stopped") })
            assertEquals(LinkState.Connected, conn.link.value)
            conn.close()
        }
    }

    /**
     * A queue-only receiver (no `/play`, as tvOS 18) whose first playlist fetch comes after the fetch deadline still
     * plays in the queue: it keeps the usual waits, and no /play is sent.
     */
    @Test fun queueOnlySlowFetchStillPlays() = runBlocking {
        val r = receiver()
        r.queuePosition = null
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1000
            val t0 = System.nanoTime()
            val mirroring = async { conn.startMirroring(FakeSource()) }
            val insert = eventually("the queue item") { r.commands.firstOrNull { it["type"] == "insertPlayQueueItem" } }
            kotlinx.coroutines.delay(1500)
            assertFalse(mirroring.isCompleted)
            val url = (insert["item"] as Map<*, *>)["Content-Location"].toString()
            val playlist = kotlinx.coroutines.withContext(Dispatchers.IO) { String(java.net.URL(url).readBytes()) }
            assertTrue(playlist, playlist.startsWith("#EXTM3U"))
            r.queuePosition = 10.0
            kotlinx.coroutines.delay(1500)
            r.queuePosition = 11.5
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            assertTrue(ms(t0).toString(), ms(t0) > 1500)
            assertFalse(r.requests.toString(), r.requests.contains("POST /play"))
            assertFalse(c.journal.toString(), c.journal.any { it.contains("-> /play") })
            conn.close()
        }
    }

    /**
     * The receiver sends the queue's unhandledURLRequest again (same request ID), during the switch and after /play
     * is answered: repeats do not judge /play, which then plays.
     */
    @Test fun queueUnhandledUrlRepeatsDoNotJudgePlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.unhandledSends = 2
        r.unhandledLateOnPlay = true
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
            kotlinx.coroutines.delay(1500)
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 11.5)
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            assertEquals(1, r.requests.count { it == "POST /play" })
            // The second send and the late one after /play: a repeat, or sent before /play was answered.
            eventually("the repeats") { c.journal.filter { it.contains("index.m3u8 (Allcast's) ignored: ") }.takeIf { it.size >= 2 } }
            conn.close()
        }
    }

    /**
     * The receiver reports the stop of the queue's item, which Allcast asked for, before and after /play is answered:
     * the TV did not end the cast. Once /play plays, its Stop does.
     */
    @Test fun theQueuesOwnStopDoesNotEndTheCast() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.reportsQueueStop = true
        r.fetchOnPlay = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            val mirroring = async { conn.startMirroring(FakeSource()) }
            eventually("/play") { r.requests.firstOrNull { it == "POST /play" } }
            eventually("the TV's fetch") { r.fetched.firstOrNull() }
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 10.0)
            kotlinx.coroutines.delay(1500)
            r.playbackInfo = mapOf("readyToPlay" to true, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true, "position" to 11.5)
            val result = withTimeout(5000) { mirroring.await() }
            assertTrue(result.toString(), result is CastResult.Ok)
            assertTrue(c.journal.toString(), c.journal.any { it.contains("queue: playbackState stopped") })
            assertEquals(LinkState.Connected, conn.link.value)
            // The TV's own Stop.
            r.sendEvent(r.stopped)
            withTimeout(5000) { conn.link.first { it == LinkState.Closed } }
            conn.close()
        }
    }

    /**
     * The TV drops the whole mirroring session while the live screen starts, then plays the delayed stream on a session
     * of its own: the link follows the new session, so the cast goes on.
     */
    @Test fun aSessionDroppedWhileTheLiveScreenStartsDoesNotEndTheDelayedOne() = runBlocking {
        val r = receiver()
        r.closeEventsOnScreenSetup = true
        withServer { c ->
            // Another device id than the one device() marks as refusing the live screen.
            val (dev, e) = device(r, philips, "0x244")
            val live = e.copy(attributes = e.attributes + ("deviceId" to UUID.randomUUID().toString()))
            val conn = (connect(dev.copy(endpoints = listOf(live)) to live, c) as CastResult.Ok).value as AirPlayConnection
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("Connect Ok session LiveScreen") })
            val states = CopyOnWriteArrayList<LinkState>()
            val watch = launch(Dispatchers.IO) { conn.link.collect { states += it } }
            mirrored(r, conn)
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started live screen failed") && it.endsWith("the HLS stream instead") })
            assertTrue(states.toString(), LinkState.Closed in states)
            assertEquals(LinkState.Connected, conn.link.value)
            watch.cancel()
            // The end of the new session still ends the link.
            r.hangUp()
            withTimeout(8000) { conn.link.first { it != LinkState.Connected } }
            conn.close()
        }
    }

    /** The queue's request as a bare `{type: unhandledURL}`: /play all the same, and the journal names its keys. */
    @Test fun queueBareUnhandledUrlGoesOnByPlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.unhandledBare = true
        r.playbackInfo = spinning
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            conn.fetchProofMs = 1000
            val error = (withTimeout(10_000) { conn.startMirroring(FakeSource()) } as CastResult.Err).error
            assertEquals(CastError.NotSupported("AirPlay receiver accepted the stream but never played it: playlist not fetched in 1 s"), error)
            assertTrue(r.requests.contains("POST /play"))
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Started queue unhandledURL (asked for no URL (keys: type)) -> /play") })
            conn.close()
        }
    }

    /** The queue says unhandledURL and the TV has no /play: NotSupported at once. */
    @Test fun unhandledUrlAndNoPlay() = runBlocking {
        val r = receiver()
        r.unhandledOnInsert = true
        r.playStatus = 404
        withServer { c ->
            val conn = (connect(device(r, philips, "0x244"), c) as CastResult.Ok).value as AirPlayConnection
            conn.stallProofMs = 30_000
            conn.playProofMs = 30_000
            val t0 = System.nanoTime()
            val error = (conn.startMirroring(FakeSource()) as CastResult.Err).error
            assertTrue(error.toString(), error is CastError.NotSupported && error.detail!!.contains("neither in the play queue (unhandledURL"))
            assertTrue(ms(t0).toString(), ms(t0) < 10_000)
            assertTrue(c.journal.toString(), c.journal.any { it.startsWith("StartMirroring Failed /play after the queue's unhandledURL") && it.contains("404") })
            conn.close()
        }
    }

    /** What a TV that accepted the stream and spins says. */
    private val spinning = mapOf(
        "readyToPlay" to false, "playbackBufferEmpty" to true, "playbackLikelyToKeepUp" to false,
        "loadedTimeRanges" to emptyList<Any>(),
    )

    private suspend fun withServer(block: suspend (Ctx) -> Unit) {
        val server = HttpServer(java.net.InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
        try {
            val c = ctx("1234")
            c.server = server
            block(c)
        } finally {
            server.close()
        }
    }
}
