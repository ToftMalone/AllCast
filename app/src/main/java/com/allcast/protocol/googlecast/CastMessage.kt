package com.allcast.protocol.googlecast

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * One CASTV2 message: Open Screen `cast/common/channel/proto/cast_channel.proto`, `CastMessage` (proto2, lite),
 * encoded and decoded by hand for the fields Allcast uses:
 *
 * | # | field | wire type |
 * |---|---|---|
 * | 1 | protocol_version (enum, CASTV2_1_0 = 0) | varint |
 * | 2 | source_id | length-delimited |
 * | 3 | destination_id | length-delimited |
 * | 4 | namespace | length-delimited |
 * | 5 | payload_type (STRING = 0, BINARY = 1) | varint |
 * | 6 | payload_utf8 | length-delimited |
 * | 7 | payload_binary | length-delimited |
 *
 * Other fields (the deprecated chunking ones, 8-9) are skipped when read and never written.
 */
class CastMessage(
    val sourceId: String,
    val destinationId: String,
    val namespace: String,
    val payloadUtf8: String? = null,
    val payloadBinary: ByteArray? = null,
    val protocolVersion: Int = 0,
) {
    /** STRING (0) unless only a binary payload is set. */
    val payloadType: Int get() = if (payloadUtf8 == null && payloadBinary != null) PAYLOAD_BINARY else PAYLOAD_STRING

    fun encode(): ByteArray {
        val out = ByteArrayOutputStream(64 + (payloadUtf8?.length ?: 0) + (payloadBinary?.size ?: 0))
        Proto.varintField(out, 1, protocolVersion.toLong())
        Proto.bytesField(out, 2, sourceId.toByteArray(Charsets.UTF_8))
        Proto.bytesField(out, 3, destinationId.toByteArray(Charsets.UTF_8))
        Proto.bytesField(out, 4, namespace.toByteArray(Charsets.UTF_8))
        Proto.varintField(out, 5, payloadType.toLong())
        if (payloadType == PAYLOAD_STRING) Proto.bytesField(out, 6, (payloadUtf8 ?: "").toByteArray(Charsets.UTF_8))
        else Proto.bytesField(out, 7, payloadBinary!!)
        return out.toByteArray()
    }

    override fun toString(): String =
        "CastMessage($sourceId → $destinationId, $namespace, ${payloadUtf8 ?: "${payloadBinary?.size} bytes"})"

    companion object {
        const val PAYLOAD_STRING = 0
        const val PAYLOAD_BINARY = 1

        /** Reads a message; throws [CastWireException] when it is not one (a required field missing, a bad varint). */
        fun decode(bytes: ByteArray): CastMessage {
            val r = Proto.Reader(bytes)
            var version: Int? = null
            var source: String? = null
            var dest: String? = null
            var ns: String? = null
            var type: Int? = null
            var utf8: String? = null
            var binary: ByteArray? = null
            while (!r.atEnd) {
                val key = r.varint()
                val field = (key ushr 3).toInt()
                val wire = (key and 7).toInt()
                when {
                    field == 1 && wire == 0 -> version = r.varint().toInt()
                    field == 2 && wire == 2 -> source = r.bytes().toString(Charsets.UTF_8)
                    field == 3 && wire == 2 -> dest = r.bytes().toString(Charsets.UTF_8)
                    field == 4 && wire == 2 -> ns = r.bytes().toString(Charsets.UTF_8)
                    field == 5 && wire == 0 -> type = r.varint().toInt()
                    field == 6 && wire == 2 -> utf8 = r.bytes().toString(Charsets.UTF_8)
                    field == 7 && wire == 2 -> binary = r.bytes()
                    else -> r.skip(wire)
                }
            }
            if (version == null || source == null || dest == null || ns == null || type == null) {
                throw CastWireException("CastMessage misses a required field")
            }
            return CastMessage(
                sourceId = source,
                destinationId = dest,
                namespace = ns,
                payloadUtf8 = if (type == PAYLOAD_STRING) utf8 ?: "" else null,
                payloadBinary = if (type == PAYLOAD_BINARY) binary ?: ByteArray(0) else null,
                protocolVersion = version,
            )
        }
    }
}

class CastWireException(message: String) : IOException(message)

/** The few protobuf wire-format pieces CastMessage needs. */
internal object Proto {
    fun varint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    fun varintField(out: ByteArrayOutputStream, field: Int, value: Long) {
        varint(out, (field shl 3).toLong())
        varint(out, value)
    }

    fun bytesField(out: ByteArrayOutputStream, field: Int, value: ByteArray) {
        varint(out, ((field shl 3) or 2).toLong())
        varint(out, value.size.toLong())
        out.write(value)
    }

    class Reader(private val b: ByteArray) {
        private var i = 0
        val atEnd: Boolean get() = i >= b.size

        fun varint(): Long {
            var shift = 0
            var result = 0L
            while (true) {
                if (i >= b.size) throw CastWireException("truncated varint")
                if (shift >= 64) throw CastWireException("varint too long")
                val x = b[i++].toInt() and 0xFF
                result = result or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return result
                shift += 7
            }
        }

        fun bytes(): ByteArray {
            val n = varint()
            if (n < 0 || n > b.size - i) throw CastWireException("truncated field")
            return b.copyOfRange(i, i + n.toInt()).also { i += n.toInt() }
        }

        fun skip(wire: Int) {
            when (wire) {
                0 -> varint()
                1 -> advance(8)
                2 -> bytes()
                5 -> advance(4)
                else -> throw CastWireException("unsupported wire type $wire")
            }
        }

        private fun advance(n: Int) {
            if (n > b.size - i) throw CastWireException("truncated field")
            i += n
        }
    }
}

/** CASTV2 framing: a 4-byte big-endian length, then the CastMessage (Open Screen `message_framer.cc`). */
object CastFraming {
    /** Open Screen `kMaxBodySize`. */
    const val MAX_BODY = 65536

    fun frame(message: CastMessage): ByteArray {
        val body = message.encode()
        if (body.size > MAX_BODY) throw CastWireException("message of ${body.size} bytes over $MAX_BODY")
        val out = ByteArray(4 + body.size)
        out[0] = (body.size ushr 24).toByte()
        out[1] = (body.size ushr 16).toByte()
        out[2] = (body.size ushr 8).toByte()
        out[3] = body.size.toByte()
        System.arraycopy(body, 0, out, 4, body.size)
        return out
    }

    /** The next message, or null at a clean end of stream (between two messages). */
    fun read(input: InputStream): CastMessage? {
        val header = ByteArray(4)
        val first = input.read()
        if (first < 0) return null
        header[0] = first.toByte()
        readFully(input, header, 1, 3)
        val len = ((header[0].toInt() and 0xFF) shl 24) or ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        if (len < 0 || len > MAX_BODY) throw CastWireException("frame length $len")
        val body = ByteArray(len)
        readFully(input, body, 0, len)
        return CastMessage.decode(body)
    }

    private fun readFully(input: InputStream, b: ByteArray, off: Int, len: Int) {
        var n = 0
        while (n < len) {
            val r = input.read(b, off + n, len - n)
            if (r < 0) throw EOFException("stream ended inside a frame")
            n += r
        }
    }
}
