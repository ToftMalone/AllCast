package com.allcast.protocol.airplay

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pair-setup and pair-verify, controller (main code) against the test's own accessory, message by message. */
class PairingTest {
    private class Wire(val acc: FakeAccessory) : PairExchange {
        val log = ArrayList<Pair<String, Int>>()
        var status = 200
        override suspend fun post(path: String, body: ByteArray, hkp: Int): RtspResponse {
            log += path to hkp
            if (status != 200) return RtspResponse("HTTP/1.1", status, "Error")
            val out = when (path) {
                "/pair-pin-start" -> { acc.pinStart(); ByteArray(0) }
                "/pair-setup" -> acc.pairSetup(body)
                "/pair-verify" -> acc.pairVerify(body)
                else -> return RtspResponse("HTTP/1.1", 404, "Not Found")
            }
            return RtspResponse("HTTP/1.1", 200, "OK", Headers(listOf("Content-Type" to "application/octet-stream")), out)
        }
    }

    @Test fun pinSetupThenVerify() = runBlocking {
        val acc = FakeAccessory(pin = "4821")
        val wire = Wire(acc)
        val me = ControllerIdentity.random()
        val setup = PairSetup(me, wire)
        setup.pinStart()
        val keys = setup.setup("4821")
        assertArrayEquals(acc.id, keys.id)
        assertArrayEquals(acc.publicKey, keys.publicKey)
        assertArrayEquals(me.publicKey, acc.controllers[me.pairingId])
        assertEquals(1, acc.pinStarts)
        assertEquals(listOf("/pair-pin-start" to 3, "/pair-setup" to 3, "/pair-setup" to 3, "/pair-setup" to 3), wire.log)

        val shared = PairVerify(me, wire).verify(keys)
        assertArrayEquals(acc.consumeEstablished(), shared)
        // Both sides derive matching control ciphers from it.
        val ours = HapCipher.control(shared)
        val theirs = HapCipher.controlAccessory(shared)
        assertArrayEquals("RECORD".toByteArray(), theirs.open(ours.seal("RECORD".toByteArray())))
    }

    @Test fun wrongPinIsReported() = runBlocking {
        val acc = FakeAccessory(pin = "1111")
        try {
            PairSetup(ControllerIdentity.random(), Wire(acc)).setup("2222")
            fail("accepted a wrong PIN")
        } catch (e: PairingException.WrongPin) {
            // expected
        }
    }

    @Test fun transientGivesTheSrpKey() = runBlocking {
        val acc = FakeAccessory()
        val wire = Wire(acc)
        val k = PairSetup(ControllerIdentity.random(), wire).transient()
        assertEquals(64, k.size)
        assertArrayEquals(acc.consumeEstablished(), k)
        assertTrue(wire.log.all { it.second == 4 })
        assertEquals(2, wire.log.size)
    }

    @Test fun transientRefused() = runBlocking {
        val acc = FakeAccessory(acceptTransient = false)
        try {
            PairSetup(ControllerIdentity.random(), Wire(acc)).transient()
            fail("transient accepted")
        } catch (e: PairingException.Refused) {
            assertEquals(Tlv8.ERROR_UNAVAILABLE, e.code)
        }
        val wire = Wire(acc).also { it.status = 470 }
        try {
            PairSetup(ControllerIdentity.random(), wire).transient()
            fail("470 accepted")
        } catch (e: PairingException.Status) {
            assertEquals(470, e.status)
        }
    }

    @Test fun verifyWithUnknownControllerFails() = runBlocking {
        val acc = FakeAccessory()
        val wire = Wire(acc)
        val keys = PairSetup(ControllerIdentity.random(), wire).setup("1234")
        // Another controller that never paired presents itself with these accessory keys.
        try {
            PairVerify(ControllerIdentity.random(), wire).verify(keys)
            fail("verified an unknown controller")
        } catch (e: PairingException.NotPaired) {
            // expected: the accessory answers Authentication
        }
    }

    @Test fun verifyDetectsAnotherAccessory() = runBlocking {
        val me = ControllerIdentity.random()
        val real = FakeAccessory()
        val keys = PairSetup(me, Wire(real)).setup("1234")
        // Same id, other key (an impostor at that address): the signature check fails.
        val impostor = FakeAccessory(id = real.id)
        PairSetup(me, Wire(impostor)).setup("1234")
        try {
            PairVerify(me, Wire(impostor)).verify(keys)
            fail("impostor verified")
        } catch (e: PairingException.IdentityChanged) {
            // Not « the TV forgot us » (NotPaired): another receiver answers with the paired TV's id.
            assertNotNull(e.message)
        }
    }

    /** The answers that only say « later », and so say nothing of the pairing. */
    @Test fun temporaryAnswers() {
        assertEquals(listOf(408, 453, 503), (400..599).filter { PairingException.Status(it).temporary })
        assertEquals(listOf(Tlv8.ERROR_BACK_OFF, Tlv8.ERROR_BUSY), (1..7).filter { PairingException.Refused(it).temporary })
    }
}
