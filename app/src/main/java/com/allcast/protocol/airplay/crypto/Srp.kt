package com.allcast.protocol.airplay.crypto

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** HKDF (RFC 5869) with HMAC-SHA-512, as HAP derives every key. */
object Hkdf {
    fun sha512(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray =
        expand(extract(salt, ikm, "HmacSHA512"), info, length, "HmacSHA512")

    fun sha512(ikm: ByteArray, salt: String, info: String, length: Int = 32): ByteArray =
        sha512(ikm, salt.toByteArray(Charsets.UTF_8), info.toByteArray(Charsets.UTF_8), length)

    /** Any HMAC (the RFC's own vectors use SHA-256). */
    fun derive(algorithm: String, ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray =
        expand(extract(salt, ikm, algorithm), info, length, algorithm)

    private fun extract(salt: ByteArray, ikm: ByteArray, algorithm: String): ByteArray {
        val mac = Mac.getInstance(algorithm)
        val s = if (salt.isEmpty()) ByteArray(mac.macLength) else salt
        mac.init(SecretKeySpec(s, algorithm))
        return mac.doFinal(ikm)
    }

    private fun expand(prk: ByteArray, info: ByteArray, length: Int, algorithm: String): ByteArray {
        val mac = Mac.getInstance(algorithm)
        mac.init(SecretKeySpec(prk, algorithm))
        require(length <= 255 * mac.macLength)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var done = 0
        var i = 1
        while (done < length) {
            mac.update(t); mac.update(info); mac.update(i.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - done)
            System.arraycopy(t, 0, out, done, n)
            done += n
            i++
        }
        return out
    }
}

/** An SRP group: the prime N and generator g (RFC 5054 Appendix A). */
class SrpGroup(val n: BigInteger, val g: BigInteger) {
    /** Bytes of N: the width numbers are padded to (PAD() in RFC 5054). */
    val width: Int = (n.bitLength() + 7) / 8

    companion object {
        val RFC5054_1024 = SrpGroup(
            BigInteger(
                "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2314C9C256576D674DF7496EA81D3383B4813D692C6E0E0D5D8E250B98BE4" +
                    "8E495C1D6089DAD15DC7D7B46154D6B6CE8EF4AD69B15D4982559B297BCF1885C529F566660E57EC68EDBC3C05726CC02FD4CBF4976EAA9A" +
                    "FD5138FE8376435B9FC61D2FC0EB06E3",
                16,
            ),
            BigInteger.valueOf(2),
        )

        /** The group HAP pair-setup uses (g = 5). */
        val RFC5054_3072 = SrpGroup(
            BigInteger(
                "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B" +
                    "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6" +
                    "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
                    "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
                    "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D" +
                    "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
                    "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
                16,
            ),
            BigInteger.valueOf(5),
        )
    }
}

/**
 * SRP-6a, as HomeKit (HAP) pair-setup uses it (OwnTone `pair_homekit.c`, srptools as pyatv drives it):
 * - `k = H(N | PAD(g))`, `u = H(PAD(A) | PAD(B))`, `x = H(s | H(I ":" P))`;
 * - `K = H(S)`;
 * - `M1 = H(H(N) xor H(g) | H(I) | s | A | B | K)`, `M2 = H(A | M1 | K)`;
 * numbers without PAD are their minimal big-endian bytes. The hash is SHA-512 for HAP, SHA-1 for RFC 5054's vectors.
 */
class SrpMath(val group: SrpGroup, val hash: String = "SHA-512") {
    fun h(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance(hash)
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun pad(v: BigInteger): ByteArray = bytes(v).let { b -> if (b.size >= group.width) b else ByteArray(group.width - b.size) + b }

    val k: BigInteger get() = num(h(bytes(group.n), pad(group.g)))

    fun u(a: BigInteger, b: BigInteger): BigInteger = num(h(pad(a), pad(b)))

    fun x(salt: ByteArray, user: String, password: String): BigInteger =
        num(h(bytes(num(salt)), h("$user:$password".toByteArray(Charsets.UTF_8))))

    fun verifier(x: BigInteger): BigInteger = group.g.modPow(x, group.n)

    fun key(s: BigInteger): ByteArray = h(bytes(s))

    fun m1(user: String, salt: ByteArray, a: BigInteger, b: BigInteger, key: ByteArray): ByteArray {
        val hn = h(bytes(group.n))
        val hg = h(bytes(group.g))
        val xor = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
        return h(xor, h(user.toByteArray(Charsets.UTF_8)), bytes(num(salt)), bytes(a), bytes(b), key)
    }

    fun m2(a: BigInteger, m1: ByteArray, key: ByteArray): ByteArray = h(bytes(a), m1, key)

    companion object {
        /** Minimal unsigned big-endian bytes. */
        fun bytes(v: BigInteger): ByteArray {
            val b = v.toByteArray()
            return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
        }

        fun num(b: ByteArray): BigInteger = BigInteger(1, b)
    }
}

/** The client (controller) side of SRP-6a. [a] is the private value (random unless a test fixes it). */
class SrpClient(
    private val user: String,
    private val password: String,
    val math: SrpMath = SrpMath(SrpGroup.RFC5054_3072),
    private val a: BigInteger = BigInteger(1, ByteArray(32).also { SecureRandom().nextBytes(it) }),
) {
    private val group = math.group

    /** A = g^a mod N. */
    val publicKey: BigInteger = group.g.modPow(a, group.n)
    val publicKeyBytes: ByteArray get() = SrpMath.bytes(publicKey)

    var sessionKey: ByteArray? = null
        private set
    var proof: ByteArray? = null
        private set
    var premaster: BigInteger? = null
        private set

    /** Processes the server's salt and B; returns M1 to send. Throws on an invalid B. */
    fun process(salt: ByteArray, serverPublic: ByteArray): ByteArray {
        val b = SrpMath.num(serverPublic)
        require(b.mod(group.n).signum() != 0) { "SRP: B is 0 mod N" }
        val u = math.u(publicKey, b)
        require(u.signum() != 0) { "SRP: u is 0" }
        val x = math.x(salt, user, password)
        val kgx = math.k.multiply(group.g.modPow(x, group.n))
        val s = b.subtract(kgx).mod(group.n).modPow(a.add(u.multiply(x)), group.n)
        premaster = s
        val key = math.key(s)
        sessionKey = key
        return math.m1(user, salt, publicKey, b, key).also { proof = it }
    }

    /** Whether the server's M2 proves it knows the same key. */
    fun verifyServer(m2: ByteArray): Boolean {
        val key = sessionKey ?: return false
        val m1 = proof ?: return false
        return MessageDigest.isEqual(math.m2(publicKey, m1, key), m2)
    }
}
