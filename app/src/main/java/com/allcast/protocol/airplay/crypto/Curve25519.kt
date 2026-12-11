package com.allcast.protocol.airplay.crypto

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

// X25519 (RFC 7748) and Ed25519 (RFC 8032) in plain Kotlin. Android has no XDH/Ed25519 before API 33 and Allcast
// starts at API 31, so the pairing math is done here, with BigInteger: a handful of operations per pairing, never
// per frame. Not constant-time; the keys live for one app run, in memory, and the peer sees only public values.

private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
private val TWO = BigInteger.valueOf(2)

private fun leToBig(b: ByteArray): BigInteger {
    val be = ByteArray(b.size + 1)
    for (i in b.indices) be[b.size - i] = b[i]
    return BigInteger(be)
}

private fun bigToLe(v: BigInteger, len: Int = 32): ByteArray {
    val be = v.toByteArray()
    val out = ByteArray(len)
    for (i in 0 until len) {
        val j = be.size - 1 - i
        out[i] = if (j >= 0) be[j] else 0
    }
    return out
}

object X25519 {
    private val A24 = BigInteger.valueOf(121665)

    /** A new private key (32 random bytes; clamped when used). */
    fun newPrivateKey(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    fun publicKey(privateKey: ByteArray): ByteArray = scalarMult(privateKey, BASE)

    /** The shared secret; throws when it is all zeros (a low-order peer key, RFC 7748 §6.1). */
    fun sharedSecret(privateKey: ByteArray, peerPublic: ByteArray): ByteArray {
        val s = scalarMult(privateKey, peerPublic)
        require(s.any { it != 0.toByte() }) { "X25519: low-order point" }
        return s
    }

    /** RFC 7748 §5: `X25519(k, u)`. */
    fun scalarMult(k: ByteArray, u: ByteArray): ByteArray {
        require(k.size == 32 && u.size == 32)
        val kc = k.copyOf()
        kc[0] = (kc[0].toInt() and 248).toByte()
        kc[31] = ((kc[31].toInt() and 127) or 64).toByte()
        val scalar = leToBig(kc)
        val uc = u.copyOf().also { it[31] = (it[31].toInt() and 127).toByte() }
        val x1 = leToBig(uc).mod(P)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0
        for (t in 254 downTo 0) {
            val kt = if (scalar.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap == 1) { val a = x2; x2 = x3; x3 = a; val b = z2; z2 = z3; z3 = b }
            swap = kt
            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            x3 = da.add(cb).pow(2).mod(P)
            z3 = x1.multiply(da.subtract(cb).pow(2)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e))).mod(P)
        }
        if (swap == 1) { x2 = x3; z2 = z3 }
        return bigToLe(x2.multiply(z2.modPow(P.subtract(TWO), P)).mod(P))
    }

    private val BASE = ByteArray(32).also { it[0] = 9 }
}

/** Ed25519 signatures (RFC 8032 §5.1), keys as 32-byte seeds and 32-byte public keys. */
object Ed25519 {
    private val D: BigInteger = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
    private val SQRT_M1: BigInteger = TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

    private class Pt(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val G: Pt = run {
        val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        val x = recoverX(y, 0)!!
        Pt(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }
    private val IDENTITY = Pt(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    fun newSeed(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    fun publicKey(seed: ByteArray): ByteArray {
        require(seed.size == 32)
        val (a, _) = expand(seed)
        return encode(mul(a, G))
    }

    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        val (a, prefix) = expand(seed)
        val pub = encode(mul(a, G))
        val r = leToBig(sha512(prefix, message)).mod(L)
        val rEnc = encode(mul(r, G))
        val h = leToBig(sha512(rEnc, pub, message)).mod(L)
        val s = r.add(h.multiply(a)).mod(L)
        return rEnc + bigToLe(s)
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val a = decode(publicKey) ?: return false
        val rEnc = signature.copyOfRange(0, 32)
        val r = decode(rEnc) ?: return false
        val s = leToBig(signature.copyOfRange(32, 64))
        if (s >= L) return false
        val h = leToBig(sha512(rEnc, publicKey, message)).mod(L)
        return equal(mul(s, G), add(r, mul(h, a)))
    }

    private fun expand(seed: ByteArray): Pair<BigInteger, ByteArray> {
        val h = sha512(seed)
        val a = h.copyOfRange(0, 32)
        a[0] = (a[0].toInt() and 248).toByte()
        a[31] = ((a[31].toInt() and 127) or 64).toByte()
        return leToBig(a) to h.copyOfRange(32, 64)
    }

    private fun add(p: Pt, q: Pt): Pt {
        val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(P)
        val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(P)
        val c = TWO.multiply(p.t).multiply(q.t).multiply(D).mod(P)
        val d = TWO.multiply(p.z).multiply(q.z).mod(P)
        val e = b.subtract(a); val f = d.subtract(c); val g = d.add(c); val h = b.add(a)
        return Pt(e.multiply(f).mod(P), g.multiply(h).mod(P), f.multiply(g).mod(P), e.multiply(h).mod(P))
    }

    private fun mul(s: BigInteger, p: Pt): Pt {
        var q = IDENTITY
        var base = p
        var k = s
        while (k.signum() > 0) {
            if (k.testBit(0)) q = add(q, base)
            base = add(base, base)
            k = k.shiftRight(1)
        }
        return q
    }

    private fun equal(p: Pt, q: Pt): Boolean =
        p.x.multiply(q.z).subtract(q.x.multiply(p.z)).mod(P).signum() == 0 &&
            p.y.multiply(q.z).subtract(q.y.multiply(p.z)).mod(P).signum() == 0

    private fun recoverX(y: BigInteger, sign: Int): BigInteger? {
        if (y >= P) return null
        val x2 = y.multiply(y).subtract(BigInteger.ONE).multiply(D.multiply(y).multiply(y).add(BigInteger.ONE).modInverse(P)).mod(P)
        if (x2.signum() == 0) return if (sign == 1) null else BigInteger.ZERO
        var x = x2.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) x = x.multiply(SQRT_M1).mod(P)
        if (x.multiply(x).subtract(x2).mod(P).signum() != 0) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) x = P.subtract(x)
        return x
    }

    private fun encode(p: Pt): ByteArray {
        val zi = p.z.modInverse(P)
        val x = p.x.multiply(zi).mod(P)
        val y = p.y.multiply(zi).mod(P)
        val out = bigToLe(y)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun decode(b: ByteArray): Pt? {
        val sign = (b[31].toInt() ushr 7) and 1
        val yb = b.copyOf().also { it[31] = (it[31].toInt() and 0x7F).toByte() }
        val y = leToBig(yb)
        val x = recoverX(y, sign) ?: return null
        return Pt(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        parts.forEach { md.update(it) }
        return md.digest()
    }
}
