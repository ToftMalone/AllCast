package com.allcast.protocol.airplay.crypto

import java.math.BigInteger

/**
 * ChaCha20-Poly1305 AEAD (RFC 8439), in plain Kotlin: the same code on every Android version and on the JVM tests
 * (the platform Cipher's nonce-reuse checks and provider quirks differ between them). Used by HAP pairing, the
 * encrypted AirPlay channels and the live screen's frames (MirrorStream.kt).
 */
object ChaCha20Poly1305 {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16

    /** Ciphertext followed by its 16-byte tag. */
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray = EMPTY): ByteArray {
        check(key, nonce)
        val out = ByteArray(plaintext.size + TAG_BYTES)
        ChaCha20.xor(key, nonce, 1, plaintext, 0, plaintext.size, out, 0)
        val tag = Poly1305.mac(oneTimeKey(key, nonce), macData(aad, out, plaintext.size))
        System.arraycopy(tag, 0, out, plaintext.size, TAG_BYTES)
        return out
    }

    /** The plaintext, or null when [sealed] (ciphertext and tag) does not authenticate. */
    fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray = EMPTY): ByteArray? {
        check(key, nonce)
        if (sealed.size < TAG_BYTES) return null
        val n = sealed.size - TAG_BYTES
        val tag = Poly1305.mac(oneTimeKey(key, nonce), macData(aad, sealed, n))
        var diff = 0
        for (i in 0 until TAG_BYTES) diff = diff or (tag[i].toInt() xor sealed[n + i].toInt())
        if (diff != 0) return null
        val out = ByteArray(n)
        ChaCha20.xor(key, nonce, 1, sealed, 0, n, out, 0)
        return out
    }

    /** A 12-byte nonce: 4 zero bytes, then [label] (8 ASCII bytes, `PS-Msg05`) or a little-endian 64-bit counter. */
    fun labelNonce(label: String): ByteArray {
        val b = label.toByteArray(Charsets.US_ASCII)
        require(b.size <= 8)
        return ByteArray(NONCE_BYTES).also { System.arraycopy(b, 0, it, NONCE_BYTES - b.size, b.size) }
    }

    fun counterNonce(counter: Long): ByteArray = ByteArray(NONCE_BYTES).also { n ->
        for (i in 0 until 8) n[4 + i] = (counter ushr (8 * i)).toByte()
    }

    private fun check(key: ByteArray, nonce: ByteArray) {
        require(key.size == KEY_BYTES) { "key ${key.size}" }
        require(nonce.size == NONCE_BYTES) { "nonce ${nonce.size}" }
    }

    private fun oneTimeKey(key: ByteArray, nonce: ByteArray): ByteArray = ChaCha20.block(key, nonce, 0).copyOf(32)

    private fun macData(aad: ByteArray, ct: ByteArray, ctLen: Int): ByteArray {
        val aadPad = (16 - aad.size % 16) % 16
        val ctPad = (16 - ctLen % 16) % 16
        val m = ByteArray(aad.size + aadPad + ctLen + ctPad + 16)
        System.arraycopy(aad, 0, m, 0, aad.size)
        System.arraycopy(ct, 0, m, aad.size + aadPad, ctLen)
        val lens = aad.size + aadPad + ctLen + ctPad
        putLe64(m, lens, aad.size.toLong())
        putLe64(m, lens + 8, ctLen.toLong())
        return m
    }

    private fun putLe64(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = (v ushr (8 * i)).toByte()
    }

    private val EMPTY = ByteArray(0)
}

/** The ChaCha20 stream cipher (RFC 8439 §2.3, §2.4). */
object ChaCha20 {
    /** One 64-byte key-stream block. */
    fun block(key: ByteArray, nonce: ByteArray, counter: Int): ByteArray {
        val s = IntArray(16)
        s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
        for (i in 0 until 8) s[4 + i] = le32(key, 4 * i)
        s[12] = counter
        for (i in 0 until 3) s[13 + i] = le32(nonce, 4 * i)
        val w = s.copyOf()
        repeat(10) {
            quarter(w, 0, 4, 8, 12); quarter(w, 1, 5, 9, 13); quarter(w, 2, 6, 10, 14); quarter(w, 3, 7, 11, 15)
            quarter(w, 0, 5, 10, 15); quarter(w, 1, 6, 11, 12); quarter(w, 2, 7, 8, 13); quarter(w, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = w[i] + s[i]
            out[4 * i] = v.toByte(); out[4 * i + 1] = (v ushr 8).toByte()
            out[4 * i + 2] = (v ushr 16).toByte(); out[4 * i + 3] = (v ushr 24).toByte()
        }
        return out
    }

    /** XORs [len] bytes of [input] with the key stream starting at block [counter]. */
    fun xor(key: ByteArray, nonce: ByteArray, counter: Int, input: ByteArray, inOff: Int, len: Int, out: ByteArray, outOff: Int) {
        var done = 0
        var c = counter
        while (done < len) {
            val ks = block(key, nonce, c++)
            val n = minOf(64, len - done)
            for (i in 0 until n) out[outOff + done + i] = (input[inOff + done + i].toInt() xor ks[i].toInt()).toByte()
            done += n
        }
    }

    private fun quarter(x: IntArray, a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }

    internal fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
}

/**
 * The Poly1305 one-time authenticator (RFC 8439 §2.5) in 26-bit limbs (the « donna » layout): fast enough for the
 * live screen's frames (a megabyte a second), with no allocation per block. [reference] is the plain BigInteger
 * form, kept to check it.
 */
object Poly1305 {
    private const val M26 = 0x3FFFFFFL

    fun mac(key: ByteArray, msg: ByteArray): ByteArray = mac(key, msg, 0, msg.size)

    fun mac(key: ByteArray, msg: ByteArray, off: Int, len: Int): ByteArray {
        require(key.size == 32)
        val r0 = u32(key, 0) and 0x3FFFFFFL
        val r1 = (u32(key, 3) ushr 2) and 0x3FFFF03L
        val r2 = (u32(key, 6) ushr 4) and 0x3FFC0FFL
        val r3 = (u32(key, 9) ushr 6) and 0x3F03FFFL
        val r4 = (u32(key, 12) ushr 8) and 0x00FFFFFL
        val s1 = r1 * 5; val s2 = r2 * 5; val s3 = r3 * 5; val s4 = r4 * 5
        var h0 = 0L; var h1 = 0L; var h2 = 0L; var h3 = 0L; var h4 = 0L
        val last = ByteArray(16)
        var p = off
        val end = off + len
        while (p < end) {
            val n = minOf(16, end - p)
            val b: ByteArray
            val o: Int
            val hibit: Long
            if (n == 16) {
                b = msg; o = p; hibit = 1L shl 24
            } else {
                // A short last block: the message bytes, then 1, then zeros (no 2^128 bit).
                java.util.Arrays.fill(last, 0)
                System.arraycopy(msg, p, last, 0, n)
                last[n] = 1
                b = last; o = 0; hibit = 0L
            }
            h0 += u32(b, o) and M26
            h1 += (u32(b, o + 3) ushr 2) and M26
            h2 += (u32(b, o + 6) ushr 4) and M26
            h3 += (u32(b, o + 9) ushr 6) and M26
            h4 += (u32(b, o + 12) ushr 8) or hibit
            val d0 = h0 * r0 + h1 * s4 + h2 * s3 + h3 * s2 + h4 * s1
            var d1 = h0 * r1 + h1 * r0 + h2 * s4 + h3 * s3 + h4 * s2
            var d2 = h0 * r2 + h1 * r1 + h2 * r0 + h3 * s4 + h4 * s3
            var d3 = h0 * r3 + h1 * r2 + h2 * r1 + h3 * r0 + h4 * s4
            var d4 = h0 * r4 + h1 * r3 + h2 * r2 + h3 * r1 + h4 * r0
            var c = d0 ushr 26; h0 = d0 and M26
            d1 += c; c = d1 ushr 26; h1 = d1 and M26
            d2 += c; c = d2 ushr 26; h2 = d2 and M26
            d3 += c; c = d3 ushr 26; h3 = d3 and M26
            d4 += c; c = d4 ushr 26; h4 = d4 and M26
            h0 += c * 5; c = h0 ushr 26; h0 = h0 and M26
            h1 += c
            p += n
        }
        // Full carry, then h mod 2^130 - 5.
        var c = h1 ushr 26; h1 = h1 and M26
        h2 += c; c = h2 ushr 26; h2 = h2 and M26
        h3 += c; c = h3 ushr 26; h3 = h3 and M26
        h4 += c; c = h4 ushr 26; h4 = h4 and M26
        h0 += c * 5; c = h0 ushr 26; h0 = h0 and M26
        h1 += c
        var g0 = h0 + 5; c = g0 ushr 26; g0 = g0 and M26
        var g1 = h1 + c; c = g1 ushr 26; g1 = g1 and M26
        var g2 = h2 + c; c = g2 ushr 26; g2 = g2 and M26
        var g3 = h3 + c; c = g3 ushr 26; g3 = g3 and M26
        val g4 = h4 + c - (1L shl 26)
        if (g4 >= 0) { h0 = g0; h1 = g1; h2 = g2; h3 = g3; h4 = g4 }
        val w0 = (h0 or (h1 shl 26)) and 0xFFFFFFFFL
        val w1 = ((h1 ushr 6) or (h2 shl 20)) and 0xFFFFFFFFL
        val w2 = ((h2 ushr 12) or (h3 shl 14)) and 0xFFFFFFFFL
        val w3 = ((h3 ushr 18) or (h4 shl 8)) and 0xFFFFFFFFL
        val out = ByteArray(16)
        var f = w0 + u32(key, 16); put32(out, 0, f)
        f = w1 + u32(key, 20) + (f ushr 32); put32(out, 4, f)
        f = w2 + u32(key, 24) + (f ushr 32); put32(out, 8, f)
        f = w3 + u32(key, 28) + (f ushr 32); put32(out, 12, f)
        return out
    }

    private fun u32(b: ByteArray, off: Int): Long = ChaCha20.le32(b, off).toLong() and 0xFFFFFFFFL

    private fun put32(b: ByteArray, off: Int, v: Long) {
        b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte(); b[off + 2] = (v ushr 16).toByte(); b[off + 3] = (v ushr 24).toByte()
    }

    private val P: BigInteger = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
    private val CLAMP = BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16)
    private val MASK128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    /** The same tag with BigInteger, as RFC 8439 writes it: slow, the yardstick of [mac] in the tests. */
    fun reference(key: ByteArray, msg: ByteArray): ByteArray {
        require(key.size == 32)
        val r = leNumber(key, 0, 16).and(CLAMP)
        val s = leNumber(key, 16, 16)
        var acc = BigInteger.ZERO
        var off = 0
        while (off < msg.size) {
            val n = minOf(16, msg.size - off)
            val block = ByteArray(n + 1)
            System.arraycopy(msg, off, block, 0, n)
            block[n] = 1
            acc = acc.add(leNumber(block, 0, n + 1)).multiply(r).mod(P)
            off += n
        }
        val tag = acc.add(s).and(MASK128)
        val be = tag.toByteArray()
        val out = ByteArray(16)
        // big-endian magnitude (maybe with a sign byte) to 16 little-endian bytes
        for (i in 0 until 16) {
            val j = be.size - 1 - i
            out[i] = if (j >= 0) be[j] else 0
        }
        return out
    }

    private fun leNumber(b: ByteArray, off: Int, len: Int): BigInteger {
        val be = ByteArray(len + 1)
        for (i in 0 until len) be[len - i] = b[off + i]
        return BigInteger(be)
    }
}
