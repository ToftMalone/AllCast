package com.allcast.protocol.airplay.crypto

import java.math.BigInteger

/**
 * ChaCha20-Poly1305 AEAD (RFC 8439), in plain Kotlin: the same code on every Android version and on the JVM tests
 * (the platform Cipher's nonce-reuse checks and provider quirks differ between them). Used by HAP pairing and the
 * encrypted AirPlay channels, a few kilobytes per second at most.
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

/** The Poly1305 one-time authenticator (RFC 8439 §2.5), with BigInteger: messages here are small. */
object Poly1305 {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
    private val CLAMP = BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", 16)
    private val MASK128 = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)

    fun mac(key: ByteArray, msg: ByteArray): ByteArray {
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
