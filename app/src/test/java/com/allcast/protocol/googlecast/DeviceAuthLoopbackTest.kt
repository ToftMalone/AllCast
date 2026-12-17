package com.allcast.protocol.googlecast

import android.content.Context
import com.allcast.cast.CastConnection
import com.allcast.cast.CastContext
import com.allcast.cast.CastError
import com.allcast.cast.CastJournal
import com.allcast.cast.CastResult
import com.allcast.cast.ConnectStep
import com.allcast.data.AppSettings
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.stream.HttpLease
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Device authentication over the whole connection, against the fake receiver on loopback: the TLS certificate is a
 * test one handed to the protocol with the plain socket (CastStreams.peerCertificateDer), the roots a test root.
 */
class DeviceAuthLoopbackTest {
    private val receiver = FakeCastReceiver()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val chain = TestCerts.Chain()
    private val opened = CopyOnWriteArrayList<Int>()
    private val timing = GoogleCastProtocol.Timing(
        channel = CastChannel.Timing(pingIntervalMs = 100, lostAfterMs = 1_500, requestTimeoutMs = 2_000),
        authTimeoutMs = 500, availabilityTimeoutMs = 300, launchTimeoutMs = 2_000, answerTimeoutMs = 2_000,
    )

    private fun protocol(enforce: Boolean) = GoogleCastProtocol(
        opener = { host, port ->
            opened += port
            Socket(host, port).let {
                CastStreams(it.getInputStream(), it.getOutputStream(), it, CastTls.fingerprint(chain.tls.cert), chain.tls.der)
            }
        },
        timing = timing,
        authRoots = chain.roots,
        enforceAuth = enforce,
        clock = { chain.now },
    )

    /** The protocol as the app builds it: [DeviceAuth.ENFORCE] decides. */
    private fun buildsProtocol() = GoogleCastProtocol(
        opener = { host, port ->
            opened += port
            Socket(host, port).let {
                CastStreams(it.getInputStream(), it.getOutputStream(), it, CastTls.fingerprint(chain.tls.cert), chain.tls.der)
            }
        },
        timing = timing,
        authRoots = chain.roots,
        clock = { chain.now },
    )

    private fun connectAsBuilt(ctx: Ctx): CastResult<CastConnection> = runBlocking {
        val d = device(receiver.listen())
        buildsProtocol().connect(d, d.endpoints[0], ctx)
    }

    private inner class Ctx(override val expectedDevice: String? = null) : CastContext {
        val journal = CopyOnWriteArrayList<String>()
        val steps = CopyOnWriteArrayList<ConnectStep>()
        override fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) { journal += "${step.name} ${outcome.name} $detail" }
        override val android: Context get() = error("no Android context in JVM tests")
        override val scope: CoroutineScope get() = this@DeviceAuthLoopbackTest.scope
        override val settings = AppSettings()
        override val localAddress: String = "127.0.0.1"
        override fun progress(step: ConnectStep) { steps += step }
        override suspend fun requestPin(attempt: Int): String? = null
        override suspend fun http(): CastResult<HttpLease> = CastResult.Err(CastError.NoWifi)
    }

    private fun device(port: Int) = Device(
        id = "cast:abc", name = "Freebox", kind = DeviceKind.SetTopBox,
        endpoints = listOf(Endpoint(Protocol.GoogleCast, "127.0.0.1", port, setOf(Capability.Mirror), attributes = mapOf("castId" to "abc"))),
    )

    private fun connect(ctx: Ctx, enforce: Boolean): CastResult<CastConnection> = runBlocking {
        val d = device(receiver.listen())
        protocol(enforce).connect(d, d.endpoints[0], ctx)
    }

    /** A genuine receiver: signs our nonce and its TLS certificate with its device key. */
    private fun genuine(challenge: DeviceAuth.Challenge) =
        DeviceAuth.encode(DeviceAuth.Message(response = chain.response(challenge.senderNonce)))

    private val launched get() = receiver.received.any { parseJsonObject(it.payloadUtf8)?.str("type") == "LAUNCH" }

    @After fun tearDown() {
        receiver.close()
        scope.cancel()
    }

    @Test fun aGenuineReceiverIsAuthenticatedBeforeAnythingElse() {
        receiver.deviceAuth = ::genuine
        val ctx = Ctx()
        val r = connect(ctx, enforce = true)
        assertTrue("$r ${ctx.journal}", r is CastResult.Ok)
        val c = (r as CastResult.Ok).value
        assertEquals(CastRoots.sha256Hex(chain.leaf.cert.publicKey.encoded), c.deviceIdentity)
        assertTrue(ctx.journal.toString(), ctx.journal.contains(
            "Connect Ok deviceauth ok: Test Device 1234 ← Test Cast ICA ← Test Cast Root, sha256, nonce echoed",
        ))
        // The challenge was the first message (heartbeat aside), with a fresh 16-byte nonce and SHA256.
        val first = receiver.received.first { it.namespace != Ns.HEARTBEAT }
        assertEquals(Ns.DEVICEAUTH, first.namespace)
        assertEquals("receiver-0", first.destinationId)
        assertEquals(CastMessage.PAYLOAD_BINARY, first.payloadType)
        val challenge = DeviceAuth.decode(first.payloadBinary!!).challenge!!
        assertEquals(16, challenge.senderNonce!!.size)
        assertEquals(DeviceAuth.HASH_SHA256, challenge.hashAlgorithm)
        assertEquals(listOf(ConnectStep.Found, ConnectStep.Encrypted), ctx.steps)
        runBlocking { c.close() }
    }

    @Test fun eachConnectionHasItsOwnNonce() {
        receiver.deviceAuth = ::genuine
        receiver.acceptMany = true
        val port = receiver.listen()
        val d = device(port)
        val p = protocol(enforce = true)
        val a = runBlocking { p.connect(d, d.endpoints[0], Ctx()) } as CastResult.Ok
        runBlocking { a.value.close() }
        val b = runBlocking { p.connect(d, d.endpoints[0], Ctx()) } as CastResult.Ok
        runBlocking { b.value.close() }
        val nonces = receiver.received.filter { it.namespace == Ns.DEVICEAUTH }.map { DeviceAuth.decode(it.payloadBinary!!).challenge!!.senderNonce!!.toList() }
        assertEquals(2, nonces.size)
        assertTrue(nonces[0] != nonces[1])
    }

    @Test fun aForgedReceiverIsRefusedWhenEnforcedAndNothingIsLaunched() {
        val other = TestCerts.make("Other TLS", null, chain.now - 3_600_000, chain.now + TestCerts.DAY)
        receiver.deviceAuth = { ch -> DeviceAuth.encode(DeviceAuth.Message(response = chain.response(ch.senderNonce, signedTls = other.der))) }
        val ctx = Ctx()
        val r = connect(ctx, enforce = true)
        assertTrue("$r", r is CastResult.Err && r.error is CastError.NotAuthentic)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Connect Failed deviceauth refused: the signature") })
        Thread.sleep(200)
        assertTrue(!launched)
        assertTrue(receiver.received.none { it.namespace == Ns.CONNECTION })
    }

    @Test fun aWrongNonceIsRefusedWhenEnforced() {
        receiver.deviceAuth = { _ -> DeviceAuth.encode(DeviceAuth.Message(response = chain.response(ByteArray(16) { 1 }))) }
        val r = connect(Ctx(), enforce = true)
        assertTrue("$r", r is CastResult.Err && r.error is CastError.NotAuthentic)
    }

    @Test fun aForgedReceiverIsOnlyWrittenWhenNotEnforced() {
        // A chain that leads to no trusted root.
        val stranger = TestCerts.Chain(rootName = "Stranger Root")
        receiver.deviceAuth = { ch -> DeviceAuth.encode(DeviceAuth.Message(response = stranger.response(ch.senderNonce, signedTls = chain.tls.der))) }
        val ctx = Ctx()
        val r = connect(ctx, enforce = false)
        assertTrue("$r", r is CastResult.Ok)
        assertNull((r as CastResult.Ok).value.deviceIdentity)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Connect Failed deviceauth WOULD REFUSE (not enforced): no path to a Google Cast root") })
        assertTrue(launched)
        runBlocking { r.value.close() }
    }

    @Test fun aSilentReceiverIsUnverifiedAndTheCastGoesOn() {
        receiver.deviceAuth = null
        val ctx = Ctx()
        val r = connect(ctx, enforce = true)
        assertTrue("$r", r is CastResult.Ok)
        assertNull((r as CastResult.Ok).value.deviceIdentity)
        assertTrue(ctx.journal.toString(), ctx.journal.contains("Connect Failed deviceauth unverified: no answer to the challenge in 500 ms; encrypted, not authenticated"))
        runBlocking { r.value.close() }
    }

    @Test fun anAuthErrorIsUnverifiedAndWritten() {
        receiver.deviceAuth = { _ -> DeviceAuth.encode(DeviceAuth.Message(errorType = DeviceAuth.ERR_SIGNATURE_ALGORITHM_UNAVAILABLE)) }
        val ctx = Ctx()
        val r = connect(ctx, enforce = true)
        assertTrue("$r", r is CastResult.Ok)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Connect Failed deviceauth unverified: AuthError SIGNATURE_ALGORITHM_UNAVAILABLE") })
        runBlocking { (r as CastResult.Ok).value.close() }
    }

    @Test fun aReceiverThatClosesOnTheChallengeIsReopenedOnceWithoutIt() {
        receiver.closeOnChallenge = true
        receiver.acceptMany = true
        val ctx = Ctx()
        val r = connect(ctx, enforce = false)
        assertTrue("$r ${ctx.journal}", r is CastResult.Ok)
        assertEquals(2, opened.size)
        assertEquals(1, receiver.received.count { it.namespace == Ns.DEVICEAUTH })
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("reopened once without it") })
        runBlocking { (r as CastResult.Ok).value.close() }
    }

    @Test fun aRestartedReceiverMustProveTheSameDeviceKeyWhenEnforced() {
        receiver.deviceAuth = ::genuine
        val same = CastRoots.sha256Hex(chain.leaf.cert.publicKey.encoded)
        val ok = connect(Ctx(expectedDevice = same), enforce = true)
        assertTrue("$ok", ok is CastResult.Ok)
        runBlocking { (ok as CastResult.Ok).value.close() }
        receiver.close()

        val other = FakeCastReceiver().apply { deviceAuth = ::genuine }
        try {
            val d = device(other.listen())
            val ctx = Ctx(expectedDevice = "another device key")
            val r = runBlocking { protocol(enforce = true).connect(d, d.endpoints[0], ctx) }
            assertTrue("$r", r is CastResult.Err && r.error is CastError.ReceiverChanged)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("another device than before the restart") })
        } finally {
            other.close()
        }
    }

    @Test fun aRestartedReceiverWithAnotherKeyIsOnlyWrittenWhenNotEnforced() {
        receiver.deviceAuth = ::genuine
        val ctx = Ctx(expectedDevice = "another device key")
        val r = connect(ctx, enforce = false)
        assertTrue("$r", r is CastResult.Ok)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("WOULD REFUSE") && it.contains("another device than before the restart") })
        // The other device's key is not carried: the cast keeps the key it first proved as its reference.
        assertNull((r as CastResult.Ok).value.deviceIdentity)
        runBlocking { r.value.close() }
    }

    // As built: DeviceAuth.ENFORCE is on (the Freebox Player Pop answered « deviceauth ok »).

    @Test fun enforcedInThisBuild() {
        assertTrue(DeviceAuth.ENFORCE)
    }

    @Test fun asBuiltAGenuineReceiverGoesOnWithItsDeviceKey() {
        receiver.deviceAuth = ::genuine
        val ctx = Ctx()
        val r = connectAsBuilt(ctx)
        assertTrue("$r", r is CastResult.Ok)
        assertEquals(CastRoots.sha256Hex(chain.leaf.cert.publicKey.encoded), (r as CastResult.Ok).value.deviceIdentity)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Connect Ok deviceauth ok: Test Device 1234") })
        runBlocking { r.value.close() }
    }

    @Test fun asBuiltAForgedReceiverIsRefused() {
        val stranger = TestCerts.Chain(rootName = "Stranger Root")
        receiver.deviceAuth = { ch -> DeviceAuth.encode(DeviceAuth.Message(response = stranger.response(ch.senderNonce, signedTls = chain.tls.der))) }
        val ctx = Ctx()
        val r = connectAsBuilt(ctx)
        assertTrue("$r", r is CastResult.Err && r.error is CastError.NotAuthentic)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Connect Failed deviceauth refused: no path to a Google Cast root") })
        assertTrue(ctx.journal.toString(), ctx.journal.none { it.contains("WOULD REFUSE") })
    }

    @Test fun asBuiltASilentReceiverGoesOn() {
        receiver.deviceAuth = null
        val ctx = Ctx()
        val r = connectAsBuilt(ctx)
        assertTrue("$r", r is CastResult.Ok)
        assertNull((r as CastResult.Ok).value.deviceIdentity)
        assertTrue(ctx.journal.toString(), ctx.journal.contains("Connect Failed deviceauth unverified: no answer to the challenge in 500 ms; encrypted, not authenticated"))
        runBlocking { r.value.close() }
    }

    @Test fun asBuiltAnAuthErrorGoesOn() {
        receiver.deviceAuth = { _ -> DeviceAuth.encode(DeviceAuth.Message(errorType = DeviceAuth.ERR_INTERNAL)) }
        val ctx = Ctx()
        val r = connectAsBuilt(ctx)
        assertTrue("$r", r is CastResult.Ok)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Connect Failed deviceauth unverified: AuthError INTERNAL_ERROR") })
        runBlocking { (r as CastResult.Ok).value.close() }
    }

    @Test fun asBuiltAReceiverThatClosesOnTheChallengeIsReopenedWithoutIt() {
        receiver.closeOnChallenge = true
        receiver.acceptMany = true
        val ctx = Ctx()
        val r = connectAsBuilt(ctx)
        assertTrue("$r ${ctx.journal}", r is CastResult.Ok)
        assertEquals(2, opened.size)
        runBlocking { (r as CastResult.Ok).value.close() }
    }

    @Test fun asBuiltARestartedReceiverWithAnotherKeyIsRefused() {
        receiver.deviceAuth = ::genuine
        val ctx = Ctx(expectedDevice = "another device key")
        val r = connectAsBuilt(ctx)
        assertTrue("$r", r is CastResult.Err && r.error is CastError.ReceiverChanged)
        assertTrue(ctx.journal.toString(), ctx.journal.any { it.startsWith("Connect Failed deviceauth refused: another device than before the restart") })
    }

    @Test fun asBuiltARestartedReceiverThatDoesNotAnswerIsRetried() {
        receiver.deviceAuth = null
        val ctx = Ctx(expectedDevice = CastRoots.sha256Hex(chain.leaf.cert.publicKey.encoded))
        val r = connectAsBuilt(ctx)
        // A timeout: the reconnection tries again (CastController.reconnect), it does not end the cast.
        assertTrue("$r", r is CastResult.Err && r.error is CastError.Timeout && r.error.retryable)
        assertTrue(launched.not())
        assertTrue(
            ctx.journal.toString(),
            ctx.journal.contains("Connect Failed deviceauth unverified after a restart: no answer to the challenge in 500 ms; nothing sent, the next attempt challenges again"),
        )
    }

    @Test fun asBuiltARestartedReceiverThatTimesOutOnceThenAnswersReconnects() {
        val key = CastRoots.sha256Hex(chain.leaf.cert.publicKey.encoded)
        receiver.deviceAuth = null
        val first = connectAsBuilt(Ctx(expectedDevice = key))
        assertTrue("$first", first is CastResult.Err && first.error is CastError.Timeout)
        receiver.close()
        val back = FakeCastReceiver().apply { deviceAuth = ::genuine }
        try {
            val d = device(back.listen())
            val ctx = Ctx(expectedDevice = key)
            val r = runBlocking { buildsProtocol().connect(d, d.endpoints[0], ctx) }
            assertTrue("$r", r is CastResult.Ok)
            assertEquals(key, (r as CastResult.Ok).value.deviceIdentity)
            assertTrue(ctx.journal.toString(), ctx.journal.any { it.contains("the same device as before the restart") })
            runBlocking { r.value.close() }
        } finally {
            back.close()
        }
    }

    @Test fun asBuiltARestartedReceiverThatClosesOnTheChallengeIsRetriedNotReopenedWithoutIt() {
        receiver.closeOnChallenge = true
        receiver.acceptMany = true
        val ctx = Ctx(expectedDevice = CastRoots.sha256Hex(chain.leaf.cert.publicKey.encoded))
        val r = connectAsBuilt(ctx)
        assertTrue("$r", r is CastResult.Err && r.error is CastError.Timeout)
        assertEquals(1, opened.size)
    }
}
