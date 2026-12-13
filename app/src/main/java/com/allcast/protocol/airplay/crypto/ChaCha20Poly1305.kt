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
        val out = plaintext.copyOf(plaintext.size + TAG_BYTES)
        ChaChaPoly(key).seal(nonce, aad, 0, aad.size, out, 0, plaintext.size, plaintext.size)
        return out
    }

    /** The plaintext, or null when [sealed] (ciphertext and tag) does not authenticate. */
    fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray = EMPTY): ByteArray? {
        check(key, nonce)
        if (sealed.size < TAG_BYTES) return null
        val n = sealed.size - TAG_BYTES
        val out = sealed.copyOf()
        if (!ChaChaPoly(key).open(nonce, aad, 0, aad.size, out, 0, n, n)) return null
        return out.copyOf(n)
    }

    /** A 12-byte nonce: 4 zero bytes, then [label] (8 ASCII bytes, `PS-Msg05`) or a little-endian 64-bit counter. */
    fun labelNonce(label: String): ByteArray {
        val b = label.toByteArray(Charsets.US_ASCII)
        require(b.size <= 8)
        return ByteArray(NONCE_BYTES).also { System.arraycopy(b, 0, it, NONCE_BYTES - b.size, b.size) }
    }

    fun counterNonce(counter: Long): ByteArray = ByteArray(NONCE_BYTES).also { putCounter(it, counter) }

    /** Writes [counter] into [nonce] as [counterNonce] lays it out (4 zero bytes, then the little-endian counter). */
    fun putCounter(nonce: ByteArray, counter: Long) {
        for (i in 0 until 4) nonce[i] = 0
        for (i in 0 until 8) nonce[4 + i] = (counter ushr (8 * i)).toByte()
    }

    private fun check(key: ByteArray, nonce: ByteArray) {
        require(key.size == KEY_BYTES) { "key ${key.size}" }
        require(nonce.size == NONCE_BYTES) { "nonce ${nonce.size}" }
    }

    private val EMPTY = ByteArray(0)
}

/**
 * ChaCha20-Poly1305 (RFC 8439 §2.8) with one key, for a stream's many messages (the live screen's pictures and sound):
 * its ChaCha20 state, Poly1305 and nonce made once, the message sealed or opened in place, the additional data and the
 * ciphertext read where they are (no copy into a MAC buffer). One thread at a time.
 */
class ChaChaPoly(key: ByteArray) {
    private val chacha = ChaCha20.State(key)
    private val poly = Poly1305.Mac()
    private val oneTimeKey = ByteArray(32)
    private val nonce = ByteArray(ChaCha20Poly1305.NONCE_BYTES)
    private val tag = ByteArray(ChaCha20Poly1305.TAG_BYTES)

    init {
        require(key.size == ChaCha20Poly1305.KEY_BYTES) { "key ${key.size}" }
    }

    /**
     * Encrypts [buf] from [off] for [len] bytes in place and writes the tag at [tagOff]; [aad] from [aadOff] for
     * [aadLen] bytes is authenticated (it may be part of [buf], outside the encrypted bytes).
     */
    fun seal(nonce: ByteArray, aad: ByteArray, aadOff: Int, aadLen: Int, buf: ByteArray, off: Int, len: Int, tagOff: Int) {
        require(nonce.size == ChaCha20Poly1305.NONCE_BYTES) { "nonce ${nonce.size}" }
        chacha.keyStream(nonce, 0, oneTimeKey, 32)
        chacha.xor(nonce, 1, buf, off, len, buf, off)
        mac(aad, aadOff, aadLen, buf, off, len)
        poly.finish(buf, tagOff)
    }

    /** [seal] with the nonce of [ChaCha20Poly1305.counterNonce] ([counter]). */
    fun seal(counter: Long, aad: ByteArray, aadOff: Int, aadLen: Int, buf: ByteArray, off: Int, len: Int, tagOff: Int) {
        ChaCha20Poly1305.putCounter(nonce, counter)
        seal(nonce, aad, aadOff, aadLen, buf, off, len, tagOff)
    }

    /** Checks the tag at [tagOff] and decrypts [buf] in place: false (nothing decrypted) when it does not authenticate. */
    fun open(nonce: ByteArray, aad: ByteArray, aadOff: Int, aadLen: Int, buf: ByteArray, off: Int, len: Int, tagOff: Int): Boolean {
        require(nonce.size == ChaCha20Poly1305.NONCE_BYTES) { "nonce ${nonce.size}" }
        chacha.keyStream(nonce, 0, oneTimeKey, 32)
        mac(aad, aadOff, aadLen, buf, off, len)
        poly.finish(tag, 0)
        var diff = 0
        for (i in 0 until ChaCha20Poly1305.TAG_BYTES) diff = diff or (tag[i].toInt() xor buf[tagOff + i].toInt())
        if (diff != 0) return false
        chacha.xor(nonce, 1, buf, off, len, buf, off)
        return true
    }

    /** RFC 8439 §2.8: aad, pad16, ciphertext, pad16, then both lengths. */
    private fun mac(aad: ByteArray, aadOff: Int, aadLen: Int, ct: ByteArray, off: Int, len: Int) {
        poly.init(oneTimeKey)
        poly.padded(aad, aadOff, aadLen)
        poly.padded(ct, off, len)
        poly.lengths(aadLen.toLong(), len.toLong())
    }
}

/** The ChaCha20 stream cipher (RFC 8439 §2.3, §2.4). */
object ChaCha20 {
    /** One 64-byte key-stream block. */
    fun block(key: ByteArray, nonce: ByteArray, counter: Int): ByteArray =
        ByteArray(64).also { State(key).keyStream(nonce, counter, it, 64) }

    /** XORs [len] bytes of [input] with the key stream starting at block [counter]. */
    fun xor(key: ByteArray, nonce: ByteArray, counter: Int, input: ByteArray, inOff: Int, len: Int, out: ByteArray, outOff: Int) =
        State(key).xor(nonce, counter, input, inOff, len, out, outOff)

    /**
     * The cipher with one key: its state and working words made once and reused for every block (no array per block).
     * One thread at a time.
     */
    class State(key: ByteArray) {
        private val s = IntArray(16)
        private val w = IntArray(16)

        init {
            require(key.size == 32) { "key ${key.size}" }
            s[0] = 0x61707865; s[1] = 0x3320646e; s[2] = 0x79622d32; s[3] = 0x6b206574
            for (i in 0 until 8) s[4 + i] = le32(key, 4 * i)
        }

        /** The block [counter] of [nonce] into [w]. */
        private fun compute(n0: Int, n1: Int, n2: Int, counter: Int) {
            s[12] = counter; s[13] = n0; s[14] = n1; s[15] = n2
            System.arraycopy(s, 0, w, 0, 16)
            repeat(10) {
                quarter(w, 0, 4, 8, 12); quarter(w, 1, 5, 9, 13); quarter(w, 2, 6, 10, 14); quarter(w, 3, 7, 11, 15)
                quarter(w, 0, 5, 10, 15); quarter(w, 1, 6, 11, 12); quarter(w, 2, 7, 8, 13); quarter(w, 3, 4, 9, 14)
            }
            for (i in 0 until 16) w[i] += s[i]
        }

        /** The first [len] bytes (64 at most) of the key-stream block [counter] into [out]. */
        fun keyStream(nonce: ByteArray, counter: Int, out: ByteArray, len: Int) {
            compute(le32(nonce, 0), le32(nonce, 4), le32(nonce, 8), counter)
            for (i in 0 until len) out[i] = (w[i ushr 2] ushr (8 * (i and 3))).toByte()
        }

        /** XORs [len] bytes of [input] with the key stream from block [counter] into [out] (the same array works). */
        fun xor(nonce: ByteArray, counter: Int, input: ByteArray, inOff: Int, len: Int, out: ByteArray, outOff: Int) {
            val n0 = le32(nonce, 0); val n1 = le32(nonce, 4); val n2 = le32(nonce, 8)
            var done = 0
            var c = counter
            while (done < len) {
                compute(n0, n1, n2, c++)
                val n = minOf(64, len - done)
                val i0 = inOff + done
                val o0 = outOff + done
                if (n == 64) {
                    for (k in 0 until 16) {
                        val v = w[k]
                        val p = i0 + 4 * k
                        val q = o0 + 4 * k
                        out[q] = (input[p].toInt() xor v).toByte()
                        out[q + 1] = (input[p + 1].toInt() xor (v ushr 8)).toByte()
                        out[q + 2] = (input[p + 2].toInt() xor (v ushr 16)).toByte()
                        out[q + 3] = (input[p + 3].toInt() xor (v ushr 24)).toByte()
                    }
                } else {
                    for (i in 0 until n) out[o0 + i] = (input[i0 + i].toInt() xor (w[i ushr 2] ushr (8 * (i and 3)))).toByte()
                }
                done += n
            }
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
        val m = Mac()
        m.init(key)
        m.message(msg, off, len)
        return ByteArray(16).also { m.finish(it, 0) }
    }

    /**
     * One tag computed piece by piece over messages where they are ([padded] for the AEAD's pad16 pieces, [message]
     * for a plain message): no copy, no allocation per block. [init] starts a new tag.
     */
    class Mac {
        private var r0 = 0L; private var r1 = 0L; private var r2 = 0L; private var r3 = 0L; private var r4 = 0L
        private var s1 = 0L; private var s2 = 0L; private var s3 = 0L; private var s4 = 0L
        private var h0 = 0L; private var h1 = 0L; private var h2 = 0L; private var h3 = 0L; private var h4 = 0L
        private var p0 = 0L; private var p1 = 0L; private var p2 = 0L; private var p3 = 0L
        private val last = ByteArray(16)

        fun init(key: ByteArray) {
            r0 = u32(key, 0) and 0x3FFFFFFL
            r1 = (u32(key, 3) ushr 2) and 0x3FFFF03L
            r2 = (u32(key, 6) ushr 4) and 0x3FFC0FFL
            r3 = (u32(key, 9) ushr 6) and 0x3F03FFFL
            r4 = (u32(key, 12) ushr 8) and 0x00FFFFFL
            s1 = r1 * 5; s2 = r2 * 5; s3 = r3 * 5; s4 = r4 * 5
            h0 = 0; h1 = 0; h2 = 0; h3 = 0; h4 = 0
            p0 = u32(key, 16); p1 = u32(key, 20); p2 = u32(key, 24); p3 = u32(key, 28)
        }

        /** [len] bytes of [msg] as 16-byte blocks, the last one zero-padded to 16 (RFC 8439 §2.8 pad16). */
        fun padded(msg: ByteArray, off: Int, len: Int) {
            var p = off
            val end = off + len
            while (end - p >= 16) { block(msg, p, 1L shl 24); p += 16 }
            if (p < end) {
                java.util.Arrays.fill(last, 0)
                System.arraycopy(msg, p, last, 0, end - p)
                block(last, 0, 1L shl 24)
            }
        }

        /** [len] bytes of [msg] as a whole message: a short last block gets a 1 after it and no 2^128 bit. */
        fun message(msg: ByteArray, off: Int, len: Int) {
            var p = off
            val end = off + len
            while (end - p >= 16) { block(msg, p, 1L shl 24); p += 16 }
            if (p < end) {
                val n = end - p
                java.util.Arrays.fill(last, 0)
                System.arraycopy(msg, p, last, 0, n)
                last[n] = 1
                block(last, 0, 0L)
            }
        }

        /** The AEAD's last block: both lengths, little-endian 64-bit. */
        fun lengths(aadLen: Long, ctLen: Long) {
            for (i in 0 until 8) {
                last[i] = (aadLen ushr (8 * i)).toByte()
                last[8 + i] = (ctLen ushr (8 * i)).toByte()
            }
            block(last, 0, 1L shl 24)
        }

        private fun block(b: ByteArray, o: Int, hibit: Long) {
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
        }

        /** The 16-byte tag into [out] at [off]. */
        fun finish(out: ByteArray, off: Int) {
            var h0 = h0; var h1 = h1; var h2 = h2; var h3 = h3; var h4 = h4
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
            var f = w0 + p0; put32(out, off, f)
            f = w1 + p1 + (f ushr 32); put32(out, off + 4, f)
            f = w2 + p2 + (f ushr 32); put32(out, off + 8, f)
            f = w3 + p3 + (f ushr 32); put32(out, off + 12, f)
        }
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
