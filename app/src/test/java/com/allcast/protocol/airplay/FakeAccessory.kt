package com.allcast.protocol.airplay

import com.allcast.protocol.airplay.crypto.ChaCha20Poly1305
import com.allcast.protocol.airplay.crypto.Ed25519
import com.allcast.protocol.airplay.crypto.Hkdf
import com.allcast.protocol.airplay.crypto.SrpGroup
import com.allcast.protocol.airplay.crypto.SrpMath
import com.allcast.protocol.airplay.crypto.X25519
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The accessory (receiver) side of HAP pair-setup and pair-verify, written from the HAP rules independently of the
 * controller code under test: SRP server, Ed25519 identity, X25519 verify. It answers TLV8 bodies with TLV8 bodies.
 */
class FakeAccessory(
    var pin: String = "1234",
    val id: ByteArray = "AA:BB:CC:00:11:22".toByteArray(),
    var acceptTransient: Boolean = true,
) {
    private val seed = Ed25519.newSeed()
    val publicKey: ByteArray = Ed25519.publicKey(seed)
    private val math = SrpMath(SrpGroup.RFC5054_3072)
    private val group = SrpGroup.RFC5054_3072
    private val random = SecureRandom()

    /** Controllers paired with (id → long-term public key). */
    val controllers = HashMap<String, ByteArray>()
    var pinStarts = 0
    var setupAttempts = 0

    // Pair-setup state.
    private var salt = ByteArray(0)
    private var b = BigInteger.ZERO
    private var bPub = BigInteger.ZERO
    private var transient = false
    private var setupPin = ""
    var sessionKey: ByteArray? = null
        private set

    // Pair-verify state.
    private var vPriv = ByteArray(0)
    private var vPub = ByteArray(0)
    private var ctrlPub = ByteArray(0)
    private var vShared = ByteArray(0)

    /** Set when a handshake finished: the shared secret the control keys come from, and whether it was transient. */
    var established: ByteArray? = null
        private set

    fun pinStart() { pinStarts++ }

    fun pairSetup(body: ByteArray): ByteArray {
        val m = Tlv8.decode(body)
        return when (m[Tlv8.STATE]?.get(0)?.toInt()) {
            1 -> {
                setupAttempts++
                transient = (m[Tlv8.FLAGS]?.get(0)?.toInt() ?: 0) and Tlv8.FLAG_TRANSIENT != 0
                if (transient && !acceptTransient) return error(2, Tlv8.ERROR_UNAVAILABLE)
                setupPin = if (transient) "3939" else pin
                salt = ByteArray(16).also(random::nextBytes).also { it[0] = (it[0].toInt() or 0x80).toByte() }
                b = BigInteger(1, ByteArray(32).also(random::nextBytes))
                val x = math.x(salt, "Pair-Setup", setupPin)
                val v = math.verifier(x)
                bPub = math.k.multiply(v).add(group.g.modPow(b, group.n)).mod(group.n)
                Tlv8.encode(Tlv8.STATE to Tlv8.byte(2), Tlv8.SALT to salt, Tlv8.PUBLIC_KEY to math.pad(bPub))
            }
            3 -> {
                val a = SrpMath.num(m[Tlv8.PUBLIC_KEY]!!)
                val m1 = m[Tlv8.PROOF]!!
                val x = math.x(salt, "Pair-Setup", setupPin)
                val v = math.verifier(x)
                val u = math.u(a, bPub)
                val s = a.multiply(v.modPow(u, group.n)).mod(group.n).modPow(b, group.n)
                val k = math.key(s)
                val expected = math.m1("Pair-Setup", salt, a, bPub, k)
                if (!MessageDigest.isEqual(expected, m1)) return error(4, Tlv8.ERROR_AUTHENTICATION)
                sessionKey = k
                if (transient) established = k
                Tlv8.encode(Tlv8.STATE to Tlv8.byte(4), Tlv8.PROOF to math.m2(a, m1, k))
            }
            5 -> {
                val k = sessionKey!!
                val encKey = Hkdf.sha512(k, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info")
                val inner = ChaCha20Poly1305.open(encKey, ChaCha20Poly1305.labelNonce("PS-Msg05"), m[Tlv8.ENCRYPTED_DATA]!!)
                    ?: return error(6, Tlv8.ERROR_AUTHENTICATION)
                val t = Tlv8.decode(inner)
                val cid = t[Tlv8.IDENTIFIER]!!
                val cpk = t[Tlv8.PUBLIC_KEY]!!
                val controllerX = Hkdf.sha512(k, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info")
                if (!Ed25519.verify(cpk, controllerX + cid + cpk, t[Tlv8.SIGNATURE]!!)) return error(6, Tlv8.ERROR_AUTHENTICATION)
                controllers[String(cid)] = cpk
                val accessoryX = Hkdf.sha512(k, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info")
                val reply = Tlv8.encode(
                    Tlv8.IDENTIFIER to id,
                    Tlv8.PUBLIC_KEY to publicKey,
                    Tlv8.SIGNATURE to Ed25519.sign(seed, accessoryX + id + publicKey),
                )
                Tlv8.encode(
                    Tlv8.STATE to Tlv8.byte(6),
                    Tlv8.ENCRYPTED_DATA to ChaCha20Poly1305.seal(encKey, ChaCha20Poly1305.labelNonce("PS-Msg06"), reply),
                )
            }
            else -> error(2, Tlv8.ERROR_UNKNOWN)
        }
    }

    fun pairVerify(body: ByteArray): ByteArray {
        val m = Tlv8.decode(body)
        return when (m[Tlv8.STATE]?.get(0)?.toInt()) {
            1 -> {
                ctrlPub = m[Tlv8.PUBLIC_KEY]!!
                vPriv = X25519.newPrivateKey()
                vPub = X25519.publicKey(vPriv)
                vShared = X25519.sharedSecret(vPriv, ctrlPub)
                val key = Hkdf.sha512(vShared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
                val inner = Tlv8.encode(Tlv8.IDENTIFIER to id, Tlv8.SIGNATURE to Ed25519.sign(seed, vPub + id + ctrlPub))
                Tlv8.encode(
                    Tlv8.STATE to Tlv8.byte(2),
                    Tlv8.PUBLIC_KEY to vPub,
                    Tlv8.ENCRYPTED_DATA to ChaCha20Poly1305.seal(key, ChaCha20Poly1305.labelNonce("PV-Msg02"), inner),
                )
            }
            3 -> {
                val key = Hkdf.sha512(vShared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
                val inner = ChaCha20Poly1305.open(key, ChaCha20Poly1305.labelNonce("PV-Msg03"), m[Tlv8.ENCRYPTED_DATA]!!)
                    ?: return error(4, Tlv8.ERROR_AUTHENTICATION)
                val t = Tlv8.decode(inner)
                val cid = String(t[Tlv8.IDENTIFIER]!!)
                val ltpk = controllers[cid] ?: return error(4, Tlv8.ERROR_AUTHENTICATION)
                if (!Ed25519.verify(ltpk, ctrlPub + cid.toByteArray() + vPub, t[Tlv8.SIGNATURE]!!)) return error(4, Tlv8.ERROR_AUTHENTICATION)
                established = vShared
                Tlv8.encode(Tlv8.STATE to Tlv8.byte(4))
            }
            else -> error(2, Tlv8.ERROR_UNKNOWN)
        }
    }

    fun consumeEstablished(): ByteArray? = established.also { established = null }

    private fun error(state: Int, code: Int) = Tlv8.encode(Tlv8.STATE to Tlv8.byte(state), Tlv8.ERROR to Tlv8.byte(code))
}
