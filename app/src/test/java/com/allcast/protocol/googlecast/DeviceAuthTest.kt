package com.allcast.protocol.googlecast

import com.allcast.cast.CastError
import com.allcast.protocol.googlecast.DeviceAuth.Verdict
import com.allcast.protocol.googlecast.TestCerts.Chain
import com.allcast.protocol.googlecast.TestCerts.DAY
import com.allcast.protocol.googlecast.TestCerts.YEAR
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Google Cast device authentication against a test root (DeviceAuth, CastCertPath): never Google's keys. */
class DeviceAuthTest {
    private val nonce = ByteArray(16) { (it * 7 + 3).toByte() }

    private fun verify(c: Chain, r: DeviceAuth.Response = c.response(nonce), at: Long = c.now): Verdict =
        DeviceAuth.verify(r, c.tls.der, nonce, at, c.roots)

    private fun forged(v: Verdict, containing: String) {
        assertTrue("$v", v is Verdict.Forged && containing in v.reason)
    }

    @Test fun aGenuineChainWithSha256IsOk() {
        val c = Chain()
        val v = verify(c) as Verdict.Ok
        assertEquals(listOf("Test Device 1234", "Test Cast ICA", "Test Cast Root"), v.chain)
        assertEquals("sha256", v.hash)
        assertTrue(v.nonceEchoed)
        assertFalse(v.audioOnly)
        assertFalse(v.graced)
        assertEquals(CastRoots.sha256Hex(c.leaf.cert.publicKey.encoded), v.deviceKey)
        assertEquals("Test Device 1234 ← Test Cast ICA ← Test Cast Root, sha256, nonce echoed", DeviceAuth.describe(v))
    }

    @Test fun sha1IsOkAndAnAbsentHashMeansSha1() {
        val c = Chain()
        assertEquals("sha1", (verify(c, c.response(nonce, hash = DeviceAuth.HASH_SHA1)) as Verdict.Ok).hash)
        assertEquals("sha1", (verify(c, c.response(nonce, hash = null)) as Verdict.Ok).hash)
    }

    @Test fun aMissingNonceIsOkAsInChrome() {
        val c = Chain()
        val v = verify(c, c.response(null)) as Verdict.Ok
        assertFalse(v.nonceEchoed)
        assertTrue(DeviceAuth.describe(v).endsWith("nonce missing"))
        // An empty nonce is a missing one too.
        assertFalse((verify(c, c.response(ByteArray(0))) as Verdict.Ok).nonceEchoed)
    }

    @Test fun aSignatureOverAnotherTlsCertificateIsForged() {
        val c = Chain()
        val other = TestCerts.make("Other TLS", null, c.now - DAY, c.now + DAY)
        forged(verify(c, c.response(nonce, signedTls = other.der)), "signature")
    }

    @Test fun anotherNonceIsForged() {
        val c = Chain()
        val theirs = ByteArray(16) { 9 }
        forged(verify(c, c.response(theirs)), "nonce")
    }

    @Test fun aTamperedSignatureIsForged() {
        val c = Chain()
        val r = c.response(nonce)
        r.signature[10] = (r.signature[10].toInt() xor 1).toByte()
        forged(verify(c, r), "signature")
    }

    @Test fun aSignatureByAnotherKeyIsForged() {
        val c = Chain()
        forged(verify(c, c.response(nonce, signer = TestCerts.keys("intruder"))), "signature")
    }

    @Test fun aDeviceCertificateWithoutDigitalSignatureIsForged() {
        forged(verify(Chain(leafKeyUsage = setOf(TestCerts.KEY_CERT_SIGN))), "digitalSignature")
        forged(verify(Chain(leafKeyUsage = null)), "no key usage")
    }

    @Test fun anIssuerThatIsNoCaIsForged() {
        forged(verify(Chain(icaCa = false)), "not a CA")
        forged(verify(Chain(icaCa = null)), "not a CA")
    }

    @Test fun anRsa1024DeviceKeyIsForged() {
        val c = Chain(leafBits = 1024)
        forged(verify(c), "2048")
    }

    @Test fun aChainToAnUnknownRootIsForged() {
        val c = Chain()
        // Same name, another key: the intermediate's signature does not verify with it.
        val stranger = TestCerts.make(
            "Test Cast Root", null, c.now - YEAR, c.now + YEAR, ca = true, keyUsage = setOf(TestCerts.KEY_CERT_SIGN),
            keys = TestCerts.keys("stranger"),
        )
        forged(DeviceAuth.verify(c.response(nonce), c.tls.der, nonce, c.now, listOf(stranger.cert)), "does not verify")
        val elsewhere = Chain(rootName = "Another Root")
        forged(DeviceAuth.verify(c.response(nonce), c.tls.der, nonce, c.now, elsewhere.roots), "no path")
        // The real Cast roots do not vouch for the test chain either.
        forged(DeviceAuth.verify(c.response(nonce), c.tls.der, nonce, c.now, CastRoots.ALL), "no path")
    }

    @Test fun anUnknownCriticalExtensionIsForged() {
        forged(verify(Chain(icaUnknownCritical = true)), "unknown critical extension")
    }

    @Test fun nameConstraintsAreUncheckedNotRefused() {
        val v = verify(Chain(icaNameConstraints = true))
        assertTrue("$v", v is Verdict.Unverified && "name constraints" in v.reason)
    }

    @Test fun aTlsCertificateValidForMoreThanFourDaysIsForged() {
        val now = System.currentTimeMillis()
        forged(verify(Chain(now = now, tlsValid = now - 3_600_000..now + 5 * DAY)), "more than 4 days")
    }

    @Test fun anExpiredOrNotYetValidTlsCertificateIsUnverified() {
        val now = System.currentTimeMillis()
        val expired = verify(Chain(now = now, tlsValid = now - 3 * DAY..now - DAY))
        assertTrue("$expired", expired is Verdict.Unverified && expired.clock && "expired" in expired.reason)
        val early = verify(Chain(now = now, tlsValid = now + DAY..now + 2 * DAY))
        assertTrue("$early", early is Verdict.Unverified && early.clock && "not valid yet" in early.reason)
    }

    @Test fun anExpiredShortLivedDeviceChainIsUnverified() {
        val now = System.currentTimeMillis()
        val v = verify(Chain(now = now, icaValid = now - 2 * YEAR..now - YEAR, leafValid = now - 2 * YEAR..now - YEAR))
        assertTrue("$v", v is Verdict.Unverified && v.clock)
    }

    @Test fun longTermCertificatesExpiredWithinTheGraceAreOk() {
        val now = System.currentTimeMillis()
        // 6-year certificates that expired a year ago: checked at their earliest notAfter minus 7 days.
        val c = Chain(now = now, icaValid = now - 7 * YEAR..now - YEAR, leafValid = now - 7 * YEAR..now - YEAR)
        val v = verify(c) as Verdict.Ok
        assertTrue(v.graced)
        assertTrue(DeviceAuth.describe(v).contains("grace"))
        // 2-year certificates that expired: no grace.
        val short = verify(Chain(now = now, icaValid = now - 3 * YEAR..now - YEAR, leafValid = now - 3 * YEAR..now - YEAR))
        assertTrue("$short", short is Verdict.Unverified)
        // Past 15 years after the device certificate's notAfter: no grace either.
        val old = verify(Chain(now = now, rootValid = now - 40 * YEAR..now + YEAR, icaValid = now - 23 * YEAR..now - 16 * YEAR, leafValid = now - 23 * YEAR..now - 16 * YEAR))
        assertTrue("$old", old is Verdict.Unverified)
    }

    @Test fun theIntermediatesAreFoundWhateverTheirOrder() {
        val c = Chain()
        val unrelated = TestCerts.make("Unrelated ICA", c.root, c.now - YEAR, c.now + YEAR, ca = true, keyUsage = setOf(TestCerts.KEY_CERT_SIGN))
        val r = c.response(nonce)
        val shuffled = DeviceAuth.Response(r.signature, r.clientAuthCertificate, listOf(unrelated.der, c.ica.der), senderNonce = nonce, hashAlgorithm = r.hashAlgorithm)
        assertEquals(listOf("Test Device 1234", "Test Cast ICA", "Test Cast Root"), (verify(c, shuffled) as Verdict.Ok).chain)
        // Without its intermediate the device certificate leads nowhere.
        val bare = DeviceAuth.Response(r.signature, r.clientAuthCertificate, emptyList(), senderNonce = nonce, hashAlgorithm = r.hashAlgorithm)
        forged(verify(c, bare), "no path")
    }

    @Test fun anExpiredIntermediateIsUnverifiedNotForged() {
        val now = System.currentTimeMillis()
        val v = verify(Chain(now = now, icaValid = now - 3 * YEAR..now - DAY))
        assertTrue("$v", v is Verdict.Unverified && v.clock && "Test Cast ICA" in v.reason)
    }

    @Test fun theAudioOnlyPolicyIsSeen() {
        val v = verify(Chain(icaPolicies = listOf(TestCerts.AUDIO_ONLY))) as Verdict.Ok
        assertTrue(v.audioOnly)
        assertFalse((verify(Chain(icaPolicies = listOf("1.3.6.1.4.1.11129.2.5.1"))) as Verdict.Ok).audioOnly)
    }

    @Test fun protoRoundTripAndDefaults() {
        val challenge = DeviceAuth.decode(DeviceAuth.challenge(nonce)).challenge!!
        assertArrayEquals(nonce, challenge.senderNonce)
        assertEquals(DeviceAuth.HASH_SHA256, challenge.hashAlgorithm)
        assertNull(challenge.signatureAlgorithm) // Unset: PKCS#1 v1.5, as Chrome.
        // Chrome's bytes: challenge { sender_nonce, hash_algorithm = SHA256 }.
        assertArrayEquals(byteArrayOf(0x0A, 0x14, 0x12, 0x10) + nonce + byteArrayOf(0x18, 0x01), DeviceAuth.challenge(nonce))

        val c = Chain()
        val r = DeviceAuth.decode(DeviceAuth.encode(DeviceAuth.Message(response = c.response(nonce)))).response!!
        assertArrayEquals(c.leaf.der, r.clientAuthCertificate)
        assertArrayEquals(c.ica.der, r.intermediateCertificates.single())
        assertArrayEquals(nonce, r.senderNonce)
        assertEquals(DeviceAuth.HASH_SHA256, r.hash)
        // Absent fields mean their defaults: SHA1, PKCS#1 v1.5.
        val bare = DeviceAuth.decode(DeviceAuth.encode(DeviceAuth.Message(response = DeviceAuth.Response(byteArrayOf(1), byteArrayOf(2))))).response!!
        assertEquals(DeviceAuth.HASH_SHA1, bare.hash)
        assertNull(bare.signatureAlgorithm)
        assertNull(bare.senderNonce)
        assertEquals(DeviceAuth.ERR_SIGNATURE_ALGORITHM_UNAVAILABLE, DeviceAuth.decode(DeviceAuth.encode(DeviceAuth.Message(errorType = 2))).errorType)
    }

    @Test fun repliesThatAreNoAnswerAreUnverified() {
        val c = Chain()
        fun reply(payload: ByteArray?, text: String? = null) =
            CastMessage("receiver-0", "sender-0", DeviceAuth.NAMESPACE, payloadUtf8 = text, payloadBinary = payload)
        val error = DeviceAuth.check(reply(DeviceAuth.encode(DeviceAuth.Message(errorType = 2))), c.tls.der, nonce, c.now, c.roots)
        assertEquals(Verdict.Unverified("AuthError SIGNATURE_ALGORITHM_UNAVAILABLE"), error)
        assertTrue(DeviceAuth.check(reply(null, "{}"), c.tls.der, nonce, c.now, c.roots) is Verdict.Unverified)
        assertTrue(DeviceAuth.check(reply(byteArrayOf(0x12, 0x05, 1)), c.tls.der, nonce, c.now, c.roots) is Verdict.Unverified)
        assertTrue(DeviceAuth.check(reply(ByteArray(0)), c.tls.der, nonce, c.now, c.roots) is Verdict.Unverified)
        val ok = DeviceAuth.check(reply(DeviceAuth.encode(DeviceAuth.Message(response = c.response(nonce)))), c.tls.der, nonce, c.now, c.roots)
        assertTrue("$ok", ok is Verdict.Ok)
    }

    @Test fun thePolicy() {
        val ok = Verdict.Ok("key-a", listOf("Dev", "ICA", "Root"), "sha256", true, audioOnly = false, graced = false)
        val forged = Verdict.Forged("bad signature")
        val unverified = Verdict.Unverified("no answer")

        // Enforced.
        assertNull(DeviceAuth.policy(ok, true, null).error)
        assertEquals("key-a", DeviceAuth.policy(ok, true, null).deviceKey)
        assertTrue(DeviceAuth.policy(forged, true, null).error is CastError.NotAuthentic)
        assertNull(DeviceAuth.policy(unverified, true, null).error)
        assertNull(DeviceAuth.policy(ok, true, "key-a").error)
        assertTrue(DeviceAuth.policy(ok, true, "key-b").error is CastError.ReceiverChanged)
        assertTrue(DeviceAuth.policy(forged, true, "key-a").error is CastError.ReceiverChanged)
        // Unverified after a restart: no definite failure, the attempt is retried (a timeout), never ReceiverChanged.
        for (u in listOf(unverified, Verdict.Unverified("expired", clock = true), Verdict.Unverified("closed", closed = true))) {
            val d = DeviceAuth.policy(u, true, "key-a")
            assertTrue("$u", d.error is CastError.Timeout && d.error!!.retryable)
            assertNull(d.deviceKey)
        }
        assertTrue(DeviceAuth.policy(ok.copy(audioOnly = true), true, null).error is CastError.NotSupported)

        // Not enforced: nothing is refused, everything is written.
        for (v in listOf(ok, forged, unverified, ok.copy(audioOnly = true))) {
            for (expected in listOf(null, "key-b")) assertNull(DeviceAuth.policy(v, false, expected).error)
        }
        assertEquals("deviceauth WOULD REFUSE (not enforced): bad signature", DeviceAuth.policy(forged, false, null).line)
        // Another device than before the restart: written, but its key never becomes the cast's reference.
        assertNull(DeviceAuth.policy(ok, false, "key-b").deviceKey)
        assertEquals("key-a", DeviceAuth.policy(ok, false, "key-a").deviceKey)
        // An audio-only device would be refused for what it is, not for being another: its own key stays.
        assertEquals("key-a", DeviceAuth.policy(ok.copy(audioOnly = true), false, null).deviceKey)
        assertEquals("deviceauth ok: Dev ← ICA ← Root, sha256, nonce echoed", DeviceAuth.policy(ok, false, null).line)
        assertTrue(DeviceAuth.policy(unverified, false, null).line.startsWith("deviceauth unverified: no answer"))
        assertTrue(DeviceAuth.policy(Verdict.Unverified("expired", clock = true), false, null).line.contains("check the phone's date"))
    }

    @Test fun theCnOfANameWithEscapes() {
        assertEquals("A\\, B", DeviceAuth.commonName(javax.security.auth.x500.X500Principal("CN=A\\, B,O=Google Inc")))
        assertEquals("Cast Root CA", DeviceAuth.commonName(CastRoots.ALL[0].subjectX500Principal))
    }
}
