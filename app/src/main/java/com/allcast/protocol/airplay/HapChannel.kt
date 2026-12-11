package com.allcast.protocol.airplay

import com.allcast.protocol.airplay.crypto.ChaCha20Poly1305
import com.allcast.protocol.airplay.crypto.Hkdf
import java.io.IOException

/**
 * The HAP encrypted framing of an AirPlay connection after pair-verify (pyatv `hap_session.py`, openairplay
 * `pairing/hkp.md`): plaintext is cut into blocks of at most 1024 bytes, each sent as
 * `[length: uint16 LE] [ChaCha20-Poly1305 ciphertext] [16-byte tag]`, the two length bytes being the AAD. The nonce is
 * 4 zero bytes and a 64-bit little-endian counter, one per direction, starting at 0, +1 per block.
 */
class HapCipher(private val outKey: ByteArray, private val inKey: ByteArray) {
    private var outCounter = 0L
    private var inCounter = 0L
    private var pending = ByteArray(0)

    class AuthenticationFailed : IOException("HAP block failed to authenticate")

    /** Encrypts [plain] into whole blocks. */
    @Synchronized
    fun seal(plain: ByteArray): ByteArray {
        if (plain.isEmpty()) return plain
        val blocks = (plain.size + FRAME - 1) / FRAME
        val out = ByteArray(plain.size + blocks * (2 + ChaCha20Poly1305.TAG_BYTES))
        var o = 0
        var i = 0
        while (i < plain.size) {
            val n = minOf(FRAME, plain.size - i)
            val aad = byteArrayOf(n.toByte(), (n ushr 8).toByte())
            val sealed = ChaCha20Poly1305.seal(outKey, ChaCha20Poly1305.counterNonce(outCounter++), plain.copyOfRange(i, i + n), aad)
            out[o] = aad[0]; out[o + 1] = aad[1]
            System.arraycopy(sealed, 0, out, o + 2, sealed.size)
            o += 2 + sealed.size
            i += n
        }
        return out
    }

    /**
     * Takes bytes as they arrive and returns the plaintext of the blocks now complete (empty while a block is
     * partial). Throws [AuthenticationFailed] on a forged or corrupted block, and on a block longer than 1024 bytes.
     */
    @Synchronized
    fun open(data: ByteArray, off: Int = 0, len: Int = data.size): ByteArray {
        val buf = if (pending.isEmpty()) data.copyOfRange(off, off + len) else pending + data.copyOfRange(off, off + len)
        var p = 0
        val out = java.io.ByteArrayOutputStream()
        while (buf.size - p >= 2) {
            val n = (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8)
            if (n > FRAME) throw AuthenticationFailed()
            val total = 2 + n + ChaCha20Poly1305.TAG_BYTES
            if (buf.size - p < total) break
            val aad = buf.copyOfRange(p, p + 2)
            val plain = ChaCha20Poly1305.open(inKey, ChaCha20Poly1305.counterNonce(inCounter), buf.copyOfRange(p + 2, p + total), aad)
                ?: throw AuthenticationFailed()
            inCounter++
            out.write(plain)
            p += total
        }
        pending = buf.copyOfRange(p, buf.size)
        return out.toByteArray()
    }

    companion object {
        const val FRAME = 1024

        const val CONTROL_SALT = "Control-Salt"
        const val CONTROL_WRITE = "Control-Write-Encryption-Key"
        const val CONTROL_READ = "Control-Read-Encryption-Key"
        const val EVENTS_SALT = "Events-Salt"
        const val EVENTS_WRITE = "Events-Write-Encryption-Key"
        const val EVENTS_READ = "Events-Read-Encryption-Key"

        /** The control connection's cipher, from the pair-verify (or transient SRP) shared secret: we write with Write. */
        fun control(shared: ByteArray) = HapCipher(
            Hkdf.sha512(shared, CONTROL_SALT, CONTROL_WRITE),
            Hkdf.sha512(shared, CONTROL_SALT, CONTROL_READ),
        )

        /** The event connection's cipher: the receiver's names are its own view, so the sender writes with Read. */
        fun events(shared: ByteArray) = HapCipher(
            Hkdf.sha512(shared, EVENTS_SALT, EVENTS_READ),
            Hkdf.sha512(shared, EVENTS_SALT, EVENTS_WRITE),
        )

        /** The accessory's side of [control] (tests, the fake receiver). */
        fun controlAccessory(shared: ByteArray) = HapCipher(
            Hkdf.sha512(shared, CONTROL_SALT, CONTROL_READ),
            Hkdf.sha512(shared, CONTROL_SALT, CONTROL_WRITE),
        )

        fun eventsAccessory(shared: ByteArray) = HapCipher(
            Hkdf.sha512(shared, EVENTS_SALT, EVENTS_WRITE),
            Hkdf.sha512(shared, EVENTS_SALT, EVENTS_READ),
        )
    }
}
