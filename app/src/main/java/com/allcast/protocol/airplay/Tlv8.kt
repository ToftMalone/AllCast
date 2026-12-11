package com.allcast.protocol.airplay

import java.io.ByteArrayOutputStream

/**
 * TLV8, the HomeKit pairing format: a type byte, a length byte, the value. A value over 255 bytes is split into
 * consecutive items of the same type, joined again when read (an SRP public key is 384 bytes).
 */
object Tlv8 {
    const val METHOD = 0x00
    const val IDENTIFIER = 0x01
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val ENCRYPTED_DATA = 0x05
    const val STATE = 0x06
    const val ERROR = 0x07
    const val BACK_OFF = 0x08
    const val SIGNATURE = 0x0A
    const val NAME = 0x11
    const val FLAGS = 0x13

    /** Flags value of a transient pair-setup (no stored pairing, PIN 3939). */
    const val FLAG_TRANSIENT = 0x10

    // Error values (HAP §5.6).
    const val ERROR_UNKNOWN = 0x01
    const val ERROR_AUTHENTICATION = 0x02
    const val ERROR_BACK_OFF = 0x03
    const val ERROR_MAX_PEERS = 0x04
    const val ERROR_MAX_TRIES = 0x05
    const val ERROR_UNAVAILABLE = 0x06
    const val ERROR_BUSY = 0x07

    /** Encodes [items] in order (types may repeat; long values are split). */
    fun encode(items: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in items) {
            require(type in 0..255)
            if (value.isEmpty()) {
                out.write(type); out.write(0)
                continue
            }
            var off = 0
            while (off < value.size) {
                val n = minOf(255, value.size - off)
                out.write(type); out.write(n); out.write(value, off, n)
                off += n
            }
        }
        return out.toByteArray()
    }

    fun encode(vararg items: Pair<Int, ByteArray>): ByteArray = encode(items.toList())

    /**
     * Decodes [data] into a map type → value, consecutive fragments of one type joined. Throws on a truncated item.
     * (A type that comes back after another type is also appended; pairing messages never do that.)
     */
    fun decode(data: ByteArray): Map<Int, ByteArray> {
        val out = LinkedHashMap<Int, ByteArray>()
        var i = 0
        while (i < data.size) {
            require(i + 2 <= data.size) { "TLV8: truncated header" }
            val type = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            require(i + 2 + len <= data.size) { "TLV8: truncated value" }
            val v = data.copyOfRange(i + 2, i + 2 + len)
            out[type] = out[type]?.let { it + v } ?: v
            i += 2 + len
        }
        return out
    }

    fun byte(v: Int): ByteArray = byteArrayOf(v.toByte())
}
