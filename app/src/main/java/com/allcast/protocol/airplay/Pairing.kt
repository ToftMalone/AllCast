package com.allcast.protocol.airplay

import com.allcast.protocol.airplay.crypto.ChaCha20Poly1305
import com.allcast.protocol.airplay.crypto.Ed25519
import com.allcast.protocol.airplay.crypto.Hkdf
import com.allcast.protocol.airplay.crypto.SrpClient
import com.allcast.protocol.airplay.crypto.X25519
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Who Allcast is to AirPlay receivers during this app run: a pairing identifier and an Ed25519 key pair, made when
 * first needed and kept in memory only. Allcast is amnesic: nothing here is ever written, so after the app restarts
 * the TV shows a new code and the user types it again.
 */
class ControllerIdentity(val pairingId: String, private val seed: ByteArray) {
    val publicKey: ByteArray = Ed25519.publicKey(seed)
    val idBytes: ByteArray get() = pairingId.toByteArray(Charsets.UTF_8)

    fun sign(message: ByteArray): ByteArray = Ed25519.sign(seed, message)

    companion object {
        fun random() = ControllerIdentity(UUID.randomUUID().toString().uppercase(), Ed25519.newSeed())
    }
}

/** A receiver's long-term identity, learnt at pair-setup M6 and checked at every pair-verify. */
class AccessoryKeys(val id: ByteArray, val publicKey: ByteArray)

/**
 * The pairings of this process: the controller identity and, per receiver, its long-term key. Memory only, for the
 * life of the process (docs/cast-core.md §1: Allcast remembers no device).
 */
object PairingMemory {
    val identity: ControllerIdentity by lazy { ControllerIdentity.random() }
    private val accessories = ConcurrentHashMap<String, AccessoryKeys>()

    operator fun get(receiver: String): AccessoryKeys? = accessories[receiver]
    operator fun set(receiver: String, keys: AccessoryKeys) { accessories[receiver] = keys }

    /** Forgets the receiver's key; not that it was paired by code ([pairedByCode]). */
    fun forget(receiver: String) { accessories.remove(receiver) }

    /** Receivers paired by code in this run: never paired transiently again, even once [forget] dropped their key. */
    private val byCode: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun markPairedByCode(receiver: String) { byCode += receiver }
    fun pairedByCode(receiver: String): Boolean = receiver in byCode
}

/** Why pairing stopped. */
sealed class PairingException(message: String) : Exception(message) {
    /** The SRP proof failed: the code typed is not the one on the TV. */
    class WrongPin : PairingException("wrong PIN")
    /** The receiver refuses for now (too many attempts, back-off, busy pairing someone else, no room left). */
    class Refused(val code: Int) : PairingException("pairing refused, error $code")
    /** Pair-verify failed: the receiver no longer knows this controller (or never did), as it says itself. */
    class NotPaired(detail: String) : PairingException(detail)
    /**
     * Pair-verify found another receiver than the one paired: another accessory id, or a signature its pinned key
     * does not verify. Not « the TV forgot us »: something else answers in its place.
     */
    class IdentityChanged(detail: String) : PairingException(detail)
    /** Not HAP, or not what HAP says (bad signature, missing item). */
    class Protocol(detail: String) : PairingException(detail)
    /** The receiver answered the HTTP request itself with an error status (470: pairing needed, 404…). */
    class Status(val status: Int) : PairingException("status $status")

    /**
     * The receiver only says « later »: busy (HTTP 453 or 503, TLV error busy), an HTTP timeout (408) or a TLV back-off.
     * Nothing about the pairing itself, which may still stand.
     */
    val temporary: Boolean
        get() = when (this) {
            is Refused -> code == Tlv8.ERROR_BACK_OFF || code == Tlv8.ERROR_BUSY
            is Status -> status == 408 || status == 453 || status == 503
            else -> false
        }
}

/** Sends one pairing request (`POST <path>`, TLV8 body, `X-Apple-HKP: <hkp>`) and returns the response. */
fun interface PairExchange {
    suspend fun post(path: String, body: ByteArray, hkp: Int): RtspResponse
}

/**
 * HAP pair-setup as AirPlay receivers run it (pyatv `auth/hap.py`, `hap_srp.py`, OwnTone `pair_homekit.c`):
 * - [pinStart]: `POST /pair-pin-start`, the TV shows a 4-digit code;
 * - [setup]: M1 … M6, SRP-6a (3072-bit group, SHA-512, user `Pair-Setup`, the code as password), then the
 *   exchange of Ed25519 long-term keys, encrypted with ChaCha20-Poly1305 under HKDF keys of the SRP session key;
 * - [transient]: M1 … M4 with the Transient flag and the fixed code 3939, for receivers that take it (speakers,
 *   some TVs); the SRP session key is then the shared secret of the session.
 */
class PairSetup(private val identity: ControllerIdentity, private val exchange: PairExchange) {
    /**
     * M3 (the SRP proof made with the code) went out: from then on the receiver could test the code, so a failure is
     * not retried with the same code (a fake receiver would get a second guess).
     */
    @Volatile var proofSent = false
        private set

    suspend fun pinStart() {
        // Some receivers answer an error yet show the code, others need nothing more: the outcome is in M4.
        runCatching { exchange.post("/pair-pin-start", ByteArray(0), HKP_NORMAL) }
    }

    /** Runs M1 to M6 with [pin]; returns the receiver's keys, checked against its signature. */
    suspend fun setup(pin: String): AccessoryKeys {
        val srp = srpRounds(pin, transient = false)
        val k = srp.sessionKey!!
        // M5: our identity, signed, encrypted.
        val controllerX = Hkdf.sha512(k, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info")
        val encKey = Hkdf.sha512(k, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info")
        val signature = identity.sign(controllerX + identity.idBytes + identity.publicKey)
        val inner = Tlv8.encode(
            Tlv8.IDENTIFIER to identity.idBytes,
            Tlv8.PUBLIC_KEY to identity.publicKey,
            Tlv8.SIGNATURE to signature,
        )
        val m5 = Tlv8.encode(
            Tlv8.STATE to Tlv8.byte(5),
            Tlv8.ENCRYPTED_DATA to ChaCha20Poly1305.seal(encKey, ChaCha20Poly1305.labelNonce("PS-Msg05"), inner),
        )
        val m6 = step(m5, HKP_NORMAL, expectState = 6)
        val sealed = m6[Tlv8.ENCRYPTED_DATA] ?: throw PairingException.Protocol("M6 without data")
        val plain = ChaCha20Poly1305.open(encKey, ChaCha20Poly1305.labelNonce("PS-Msg06"), sealed)
            ?: throw PairingException.Protocol("M6 does not decrypt")
        val acc = Tlv8.decode(plain)
        val accId = acc[Tlv8.IDENTIFIER] ?: throw PairingException.Protocol("M6 without identifier")
        val accKey = acc[Tlv8.PUBLIC_KEY]?.takeIf { it.size == 32 } ?: throw PairingException.Protocol("M6 without key")
        val accSig = acc[Tlv8.SIGNATURE] ?: throw PairingException.Protocol("M6 without signature")
        val accessoryX = Hkdf.sha512(k, "Pair-Setup-Accessory-Sign-Salt", "Pair-Setup-Accessory-Sign-Info")
        if (!Ed25519.verify(accKey, accessoryX + accId + accKey, accSig)) throw PairingException.Protocol("M6 signature")
        return AccessoryKeys(accId, accKey)
    }

    /** Transient pairing; returns the SRP session key (64 bytes), the session's shared secret. */
    suspend fun transient(): ByteArray = srpRounds(TRANSIENT_PIN, transient = true).sessionKey!!

    private suspend fun srpRounds(pin: String, transient: Boolean): SrpClient {
        val hkp = if (transient) HKP_TRANSIENT else HKP_NORMAL
        val m1 = Tlv8.encode(
            buildList {
                add(Tlv8.METHOD to Tlv8.byte(0))
                add(Tlv8.STATE to Tlv8.byte(1))
                if (transient) add(Tlv8.FLAGS to Tlv8.byte(Tlv8.FLAG_TRANSIENT))
            },
        )
        val m2 = step(m1, hkp, expectState = 2)
        val salt = m2[Tlv8.SALT] ?: throw PairingException.Protocol("M2 without salt")
        val b = m2[Tlv8.PUBLIC_KEY] ?: throw PairingException.Protocol("M2 without key")
        val srp = SrpClient(USER, pin)
        val proof = try {
            srp.process(salt, b)
        } catch (e: IllegalArgumentException) {
            throw PairingException.Protocol(e.message ?: "SRP")
        }
        val m3 = Tlv8.encode(
            Tlv8.STATE to Tlv8.byte(3),
            Tlv8.PUBLIC_KEY to srp.publicKeyBytes,
            Tlv8.PROOF to proof,
        )
        proofSent = true
        val m4 = step(m3, hkp, expectState = 4)
        val m2Proof = m4[Tlv8.PROOF] ?: throw PairingException.Protocol("M4 without proof")
        if (!srp.verifyServer(m2Proof)) throw PairingException.Protocol("M4 proof")
        return srp
    }

    private suspend fun step(body: ByteArray, hkp: Int, expectState: Int): Map<Int, ByteArray> =
        checkedStep(exchange.post("/pair-setup", body, hkp), expectState, setup = true)

    companion object {
        const val USER = "Pair-Setup"
        const val TRANSIENT_PIN = "3939"
        const val HKP_NORMAL = 3
        const val HKP_TRANSIENT = 4
    }
}

/**
 * HAP pair-verify (pyatv `hap_srp.verify1`): an X25519 exchange signed with both long-term keys. Returns the shared
 * secret the session keys are derived from.
 */
class PairVerify(private val identity: ControllerIdentity, private val exchange: PairExchange) {
    suspend fun verify(accessory: AccessoryKeys): ByteArray {
        val priv = X25519.newPrivateKey()
        val pub = X25519.publicKey(priv)
        val m2 = checkedStep(
            exchange.post("/pair-verify", Tlv8.encode(Tlv8.STATE to Tlv8.byte(1), Tlv8.PUBLIC_KEY to pub), PairSetup.HKP_NORMAL),
            expectState = 2,
            setup = false,
        )
        val accPub = m2[Tlv8.PUBLIC_KEY]?.takeIf { it.size == 32 } ?: throw PairingException.Protocol("verify M2 without key")
        val sealed = m2[Tlv8.ENCRYPTED_DATA] ?: throw PairingException.Protocol("verify M2 without data")
        val shared = try {
            X25519.sharedSecret(priv, accPub)
        } catch (e: IllegalArgumentException) {
            throw PairingException.Protocol("verify M2 key")
        }
        val key = Hkdf.sha512(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")
        val inner = ChaCha20Poly1305.open(key, ChaCha20Poly1305.labelNonce("PV-Msg02"), sealed)
            ?.let { runCatching { Tlv8.decode(it) }.getOrNull() }
            ?: throw PairingException.Protocol("verify M2 does not decrypt")
        val accId = inner[Tlv8.IDENTIFIER] ?: throw PairingException.Protocol("verify M2 without identifier")
        val accSig = inner[Tlv8.SIGNATURE] ?: throw PairingException.Protocol("verify M2 without signature")
        if (!MessageDigest.isEqual(accId, accessory.id)) throw PairingException.IdentityChanged("another accessory id")
        if (!Ed25519.verify(accessory.publicKey, accPub + accId + pub, accSig)) throw PairingException.IdentityChanged("verify M2 signature")
        val signature = identity.sign(pub + identity.idBytes + accPub)
        val m3Inner = Tlv8.encode(Tlv8.IDENTIFIER to identity.idBytes, Tlv8.SIGNATURE to signature)
        val m3 = Tlv8.encode(
            Tlv8.STATE to Tlv8.byte(3),
            Tlv8.ENCRYPTED_DATA to ChaCha20Poly1305.seal(key, ChaCha20Poly1305.labelNonce("PV-Msg03"), m3Inner),
        )
        checkedStep(exchange.post("/pair-verify", m3, PairSetup.HKP_NORMAL), expectState = 4, setup = false)
        return shared
    }
}

/** Reads a pairing response: HTTP errors, TLV errors, the expected state. */
private fun checkedStep(r: RtspResponse, expectState: Int, setup: Boolean): Map<Int, ByteArray> {
    // Some receivers put a TLV error in a 4xx/5xx body: read it first.
    val tlv = runCatching { Tlv8.decode(r.body) }.getOrNull()
    val err = tlv?.get(Tlv8.ERROR)?.firstOrNull()?.toInt()?.and(0xFF)
    if (err != null) {
        throw when {
            setup && err == Tlv8.ERROR_AUTHENTICATION -> PairingException.WrongPin()
            !setup && err == Tlv8.ERROR_AUTHENTICATION -> PairingException.NotPaired("verify refused")
            else -> PairingException.Refused(err)
        }
    }
    if (!r.ok) throw PairingException.Status(r.status)
    if (tlv == null) throw PairingException.Protocol("not TLV8")
    val state = tlv[Tlv8.STATE]?.firstOrNull()?.toInt()
    if (state != expectState) throw PairingException.Protocol("state $state, expected $expectState")
    return tlv
}
