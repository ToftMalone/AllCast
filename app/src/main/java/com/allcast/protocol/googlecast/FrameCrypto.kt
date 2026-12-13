package com.allcast.protocol.googlecast

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Cast Streaming frame encryption (Open Screen `cast/streaming/impl/frame_crypto.cc`): AES-128 in counter mode over
 * the whole encoded frame. The initial counter block is 16 zero bytes with the frame id's lower 32 bits written
 * big-endian at bytes 8..11, XOR-ed with the stream's `aesIvMask`; the counter then increments as a 128-bit
 * big-endian integer (OpenSSL `AES_ctr128_encrypt`, Java's `AES/CTR/NoPadding`). Encryption and decryption are the
 * same operation.
 */
class FrameCrypto(key: ByteArray, private val ivMask: ByteArray) {
    private val key = SecretKeySpec(key.copyOf(), "AES")

    init {
        require(key.size == 16 && ivMask.size == 16) { "AES-128 key and IV mask are 16 bytes" }
    }

    fun nonce(frameId: Long): ByteArray {
        val n = ByteArray(16)
        val low = frameId.toInt()
        n[8] = (low ushr 24).toByte()
        n[9] = (low ushr 16).toByte()
        n[10] = (low ushr 8).toByte()
        n[11] = low.toByte()
        for (i in 0 until 16) n[i] = (n[i].toInt() xor ivMask[i].toInt()).toByte()
        return n
    }

    /** One cipher for the stream, set up again with each frame's counter block (no provider lookup per frame). */
    private val cipher = Cipher.getInstance("AES/CTR/NoPadding")

    @Synchronized
    fun crypt(frameId: Long, data: ByteArray): ByteArray {
        if (data.isEmpty()) return data
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(nonce(frameId)))
        return cipher.doFinal(data)
    }
}
