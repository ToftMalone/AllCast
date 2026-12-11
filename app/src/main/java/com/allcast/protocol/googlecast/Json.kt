package com.allcast.protocol.googlecast

import com.allcast.discovery.MiniJson
import java.math.BigDecimal

/**
 * JSON for the Cast namespaces: written by [JsonOut] from maps, lists and primitives; read with discovery's
 * [MiniJson] (objects as maps, numbers as Double). The accessors below read what the receivers send.
 */
object JsonOut {
    fun write(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> string(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v.toString())
            is Float -> number(sb, v.toDouble())
            is Double -> number(sb, v)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, x) in v) {
                    if (!first) sb.append(',')
                    first = false
                    string(sb, k.toString())
                    sb.append(':')
                    write(sb, x)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (x in v) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, x)
                }
                sb.append(']')
            }
            is IntArray -> write(sb, v.toList())
            is LongArray -> write(sb, v.toList())
            else -> string(sb, v.toString())
        }
    }

    private fun number(sb: StringBuilder, d: Double) {
        if (d.isNaN() || d.isInfinite()) { sb.append("null"); return }
        if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) sb.append(d.toLong()) else sb.append(BigDecimal(d.toString()).toPlainString())
    }

    private fun string(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ' || c == ' ' || c == ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }
}

typealias JsonObject = Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun parseJsonObject(text: String?): JsonObject? = text?.let { MiniJson.parse(it) as? Map<String, Any?> }

@Suppress("UNCHECKED_CAST")
fun JsonObject.obj(key: String): JsonObject? = this[key] as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun JsonObject.objects(key: String): List<JsonObject> = (this[key] as? List<*>)?.mapNotNull { it as? Map<String, Any?> } ?: emptyList()

fun JsonObject.str(key: String): String? = this[key] as? String
fun JsonObject.num(key: String): Double? = (this[key] as? Number)?.toDouble()
fun JsonObject.int(key: String): Int? = num(key)?.takeIf { it == Math.rint(it) }?.toInt()
fun JsonObject.long(key: String): Long? = num(key)?.takeIf { it == Math.rint(it) }?.toLong()
fun JsonObject.bool(key: String): Boolean? = this[key] as? Boolean
fun JsonObject.ints(key: String): List<Int>? = (this[key] as? List<*>)?.map { (it as? Number)?.toInt() ?: return null }
fun JsonObject.longs(key: String): List<Long>? = (this[key] as? List<*>)?.map { (it as? Number)?.toLong() ?: return null }
