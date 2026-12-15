package com.allcast.protocol.airplay

import com.allcast.discovery.MiniXml
import com.allcast.discovery.XmlElement
import java.io.ByteArrayOutputStream
import java.util.Base64

/** A plist date: seconds since 2001-01-01 00:00:00 UTC (Apple's reference date). */
data class PlistDate(val secondsSince2001: Double) {
    val epochMs: Long get() = ((secondsSince2001 + EPOCH_2001_S) * 1000).toLong()

    companion object {
        const val EPOCH_2001_S = 978_307_200.0
        fun ofEpochMs(ms: Long) = PlistDate(ms / 1000.0 - EPOCH_2001_S)
    }
}

/**
 * Property lists, the bodies AirPlay exchanges: binary (`bplist00`) both ways, XML read only.
 *
 * Values map to Kotlin as: dict → `Map<String, Any?>` (insertion order kept), array → `List<Any?>`, string → String,
 * integer → Long, real → Double, boolean → Boolean, data → ByteArray, date → [PlistDate], UID → [Uid].
 * Encoding also takes Int, Float and Short.
 */
object Plist {
    data class Uid(val value: Long)

    class Invalid(message: String) : Exception(message)

    private const val MAX_DEPTH = 32
    private const val MAX_OBJECTS = 100_000
    /** The least of the bytes a binary plist may produce (its data and strings): 8 times its size, else this. */
    private const val MIN_OUTPUT_BYTES = 1L shl 20

    fun isBinary(b: ByteArray): Boolean = b.size >= 8 && String(b, 0, 8, Charsets.US_ASCII) == "bplist00"

    /** Reads a binary or XML plist; throws [Invalid] when it is neither. */
    fun decode(b: ByteArray): Any? = if (isBinary(b)) decodeBinary(b) else decodeXml(String(b, Charsets.UTF_8))

    /** Reads a plist when it is one, else null. */
    fun decodeOrNull(b: ByteArray?): Any? = if (b == null || b.isEmpty()) null else runCatching { decode(b) }.getOrNull()

    // ---- binary: writer ----

    fun encodeBinary(root: Any?): ByteArray {
        // Objects in pre-order (a container, its keys, then its values), each with the ids of its children.
        val objects = ArrayList<Any?>()
        val refs = HashMap<Int, IntArray>()
        fun walk(v: Any?, depth: Int): Int {
            if (depth > MAX_DEPTH || objects.size >= MAX_OBJECTS) throw Invalid("too large")
            val me = objects.size
            objects += v
            when (v) {
                is Map<*, *> -> {
                    val ids = IntArray(v.size * 2)
                    var i = 0
                    for (k in v.keys) ids[i++] = walk(k.toString(), depth + 1)
                    for (value in v.values) ids[i++] = walk(value, depth + 1)
                    refs[me] = ids
                }
                is List<*> -> refs[me] = v.map { walk(it, depth + 1) }.toIntArray()
                is Array<*> -> refs[me] = v.map { walk(it, depth + 1) }.toIntArray()
            }
            return me
        }
        walk(root, 0)
        val count = objects.size
        val refSize = sizeFor(count.toLong() - 1)
        val body = ByteArrayOutputStream()
        body.write("bplist00".toByteArray(Charsets.US_ASCII))
        val offsets = LongArray(count)
        for (i in 0 until count) {
            offsets[i] = body.size().toLong()
            writeObject(body, objects[i], refs[i], refSize)
        }
        val tableOffset = body.size().toLong()
        val offSize = sizeFor(tableOffset)
        for (o in offsets) writeSized(body, o, offSize)
        val trailer = ByteArray(32)
        trailer[6] = offSize.toByte()
        trailer[7] = refSize.toByte()
        putLong(trailer, 8, count.toLong())
        putLong(trailer, 16, 0)
        putLong(trailer, 24, tableOffset)
        body.write(trailer)
        return body.toByteArray()
    }

    private fun writeObject(o: ByteArrayOutputStream, v: Any?, refs: IntArray?, refSize: Int) {
        when (v) {
            null -> o.write(0x00)
            is Boolean -> o.write(if (v) 0x09 else 0x08)
            is Long, is Int, is Short, is Byte -> writeInt(o, (v as Number).toLong())
            is Double, is Float -> { o.write(0x23); writeSized(o, java.lang.Double.doubleToRawLongBits((v as Number).toDouble()), 8) }
            is PlistDate -> { o.write(0x33); writeSized(o, java.lang.Double.doubleToRawLongBits(v.secondsSince2001), 8) }
            is ByteArray -> { header(o, 0x40, v.size); o.write(v) }
            is Uid -> { val n = sizeFor(v.value); o.write(0x80 or (n - 1)); writeSized(o, v.value, n) }
            is String -> {
                if (v.all { it.code < 0x80 }) {
                    header(o, 0x50, v.length); o.write(v.toByteArray(Charsets.US_ASCII))
                } else {
                    header(o, 0x60, v.length); o.write(v.toByteArray(Charsets.UTF_16BE))
                }
            }
            is Map<*, *> -> { header(o, 0xD0, v.size); refs!!.forEach { writeSized(o, it.toLong(), refSize) } }
            is List<*>, is Array<*> -> { header(o, 0xA0, refs!!.size); refs.forEach { writeSized(o, it.toLong(), refSize) } }
            else -> throw Invalid("cannot encode ${v::class.java.simpleName}")
        }
    }

    private fun header(o: ByteArrayOutputStream, marker: Int, len: Int) {
        if (len < 15) o.write(marker or len) else { o.write(marker or 0x0F); writeInt(o, len.toLong()) }
    }

    private fun writeInt(o: ByteArrayOutputStream, v: Long) {
        // Negative integers are always 8 bytes (bplist semantics).
        val n = if (v < 0) 8 else when {
            v <= 0xFF -> 1
            v <= 0xFFFF -> 2
            v <= 0xFFFFFFFFL -> 4
            else -> 8
        }
        o.write(0x10 or Integer.numberOfTrailingZeros(n))
        writeSized(o, v, n)
    }

    private fun sizeFor(max: Long): Int = when {
        max <= 0xFF -> 1
        max <= 0xFFFF -> 2
        max <= 0xFFFFFFFFL -> 4
        else -> 8
    }

    private fun writeSized(o: ByteArrayOutputStream, v: Long, n: Int) {
        for (i in n - 1 downTo 0) o.write((v ushr (8 * i)).toInt() and 0xFF)
    }

    private fun putLong(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = (v ushr (8 * (7 - i))).toByte()
    }

    // ---- binary: reader ----

    fun decodeBinary(b: ByteArray): Any? {
        if (!isBinary(b) || b.size < 8 + 32) throw Invalid("not a binary plist")
        val t = b.size - 32
        val offSize = b[t + 6].toInt() and 0xFF
        val refSize = b[t + 7].toInt() and 0xFF
        val count = readLong(b, t + 8, 8)
        val top = readLong(b, t + 16, 8)
        val tableOffset = readLong(b, t + 24, 8)
        if (offSize !in 1..8 || refSize !in 1..8) throw Invalid("bad sizes")
        if (count <= 0 || count > MAX_OBJECTS || top !in 0 until count) throw Invalid("bad object count")
        if (tableOffset < 8 || tableOffset + count * offSize > t) throw Invalid("bad offset table")
        val offsets = LongArray(count.toInt()) { readLong(b, (tableOffset + it * offSize).toInt(), offSize) }
        return Reader(b, offsets, refSize, t).read(top.toInt(), 0)
    }

    private class Reader(val b: ByteArray, val offsets: LongArray, val refSize: Int, val end: Int) {
        /**
         * Objects left to read: references are followed as a tree, so a few hundred bytes of arrays that point twice
         * at the next one would otherwise expand to billions of reads.
         */
        var budget = MAX_OBJECTS
        /**
         * Bytes of data and strings left to produce: each reference to one copies it again, so a wide array that
         * points many times at one long string would otherwise expand to gigabytes within the object budget.
         */
        var bytes = maxOf(b.size.toLong() * 8, MIN_OUTPUT_BYTES)

        fun produce(n: Int) {
            bytes -= n
            if (bytes < 0) throw Invalid("too large")
        }

        fun read(ref: Int, depth: Int): Any? {
            if (depth > MAX_DEPTH) throw Invalid("too deep")
            if (--budget < 0) throw Invalid("too many objects")
            if (ref !in offsets.indices) throw Invalid("bad ref")
            val off = offsets[ref].toInt()
            if (off < 8 || off >= end) throw Invalid("bad offset")
            val marker = b[off].toInt() and 0xFF
            val hi = marker ushr 4
            val lo = marker and 0x0F
            return when (hi) {
                0x0 -> when (lo) {
                    0x0 -> null
                    0x8 -> false
                    0x9 -> true
                    else -> throw Invalid("bad marker $marker")
                }
                0x1 -> {
                    val n = 1 shl lo
                    need(off + 1, n)
                    // 1, 2 and 4 bytes are unsigned, 8 signed, 16 an unsigned 128-bit (its low 64 bits are kept).
                    if (n == 16) readLong(b, off + 9, 8) else readLong(b, off + 1, n)
                }
                0x2 -> {
                    val n = 1 shl lo
                    need(off + 1, n)
                    when (n) {
                        4 -> java.lang.Float.intBitsToFloat(readLong(b, off + 1, 4).toInt()).toDouble()
                        8 -> java.lang.Double.longBitsToDouble(readLong(b, off + 1, 8))
                        else -> throw Invalid("bad real")
                    }
                }
                0x3 -> { need(off + 1, 8); PlistDate(java.lang.Double.longBitsToDouble(readLong(b, off + 1, 8))) }
                0x4 -> { val (len, start) = length(off, lo); need(start, len); produce(len); b.copyOfRange(start, start + len) }
                0x5 -> { val (len, start) = length(off, lo); need(start, len); produce(len); String(b, start, len, Charsets.US_ASCII) }
                0x6 -> { val (len, start) = length(off, lo); need(start, len * 2); produce(len * 2); String(b, start, len * 2, Charsets.UTF_16BE) }
                0x7 -> { val (len, start) = length(off, lo); need(start, len); produce(len); String(b, start, len, Charsets.UTF_8) }
                0x8 -> { need(off + 1, lo + 1); Uid(readLong(b, off + 1, lo + 1)) }
                0xA -> {
                    val (len, start) = length(off, lo)
                    need(start, len * refSize)
                    List(len) { read(readLong(b, start + it * refSize, refSize).toInt(), depth + 1) }
                }
                0xD -> {
                    val (len, start) = length(off, lo)
                    need(start, 2 * len * refSize)
                    val m = LinkedHashMap<String, Any?>()
                    for (i in 0 until len) {
                        val k = read(readLong(b, start + i * refSize, refSize).toInt(), depth + 1)
                        val v = read(readLong(b, start + (len + i) * refSize, refSize).toInt(), depth + 1)
                        m[k?.toString() ?: throw Invalid("null key")] = v
                    }
                    m
                }
                else -> throw Invalid("bad marker $marker")
            }
        }

        fun length(off: Int, lo: Int): Pair<Int, Int> {
            if (lo != 0x0F) return lo to off + 1
            need(off + 1, 1)
            val m = b[off + 1].toInt() and 0xFF
            if (m ushr 4 != 0x1) throw Invalid("bad length")
            val n = 1 shl (m and 0x0F)
            need(off + 2, n)
            val len = readLong(b, off + 2, n)
            if (len < 0 || len > Int.MAX_VALUE / 2) throw Invalid("bad length")
            return len.toInt() to off + 2 + n
        }

        fun need(start: Int, n: Int) {
            if (n < 0 || start < 0 || start.toLong() + n > end) throw Invalid("truncated")
        }
    }

    private fun readLong(b: ByteArray, off: Int, n: Int): Long {
        if (off < 0 || off + n > b.size) throw Invalid("truncated")
        var v = 0L
        for (i in 0 until n) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    // ---- XML: reader ----

    fun decodeXml(xml: String): Any? {
        val root = MiniXml.parse(xml) ?: throw Invalid("not XML")
        val top = if (root.name == "plist") root.children.firstOrNull() ?: return null else root
        return xmlValue(top, 0)
    }

    private fun xmlValue(e: XmlElement, depth: Int): Any? {
        if (depth > MAX_DEPTH) throw Invalid("too deep")
        return when (e.name) {
            "dict" -> {
                val m = LinkedHashMap<String, Any?>()
                var i = 0
                val c = e.children
                while (i < c.size) {
                    if (c[i].name != "key") throw Invalid("dict without key")
                    val key = c[i].text
                    val v = c.getOrNull(i + 1) ?: throw Invalid("key without value")
                    m[key] = xmlValue(v, depth + 1)
                    i += 2
                }
                m
            }
            "array" -> e.children.map { xmlValue(it, depth + 1) }
            "string" -> e.text
            "integer" -> e.text.trim().toLongOrNull() ?: throw Invalid("bad integer")
            "real" -> e.text.trim().toDoubleOrNull() ?: throw Invalid("bad real")
            "true" -> true
            "false" -> false
            "data" -> runCatching { Base64.getMimeDecoder().decode(e.text.filterNot { it.isWhitespace() }) }
                .getOrElse { throw Invalid("bad data") }
            "date" -> runCatching { PlistDate.ofEpochMs(java.time.Instant.parse(e.text.trim()).toEpochMilli()) }
                .getOrElse { throw Invalid("bad date") }
            else -> throw Invalid("unknown element ${e.name}")
        }
    }
}
