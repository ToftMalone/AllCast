package com.allcast.discovery

import com.allcast.model.DeviceKind
import java.util.Locale

/**
 * A small JSON reader (RFC 8259) for Samsung's REST answer: objects as maps, arrays as lists, strings, numbers as
 * Double, booleans, null. Returns null rather than throwing; nesting is capped.
 */
object MiniJson {
    private const val MAX_DEPTH = 32

    fun parse(s: String): Any? = try {
        Parser(s).run { val v = value(0); ws(); if (i != s.length) null else v }
    } catch (_: Exception) {
        null
    }

    private class Parser(val s: String) {
        var i = 0

        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

        fun value(depth: Int): Any? {
            require(depth < MAX_DEPTH)
            ws()
            return when (s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }

        fun lit(word: String, v: Any?): Any? {
            require(s.startsWith(word, i)); i += word.length; return v
        }

        fun num(): Double {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(st, i).toDouble()
        }

        fun obj(depth: Int): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws()
                val k = str()
                ws(); require(s[i] == ':'); i++
                m.putIfAbsent(k, value(depth + 1))
                ws()
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> error("Bad object")
                }
            }
        }

        fun arr(depth: Int): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                l += value(depth + 1)
                ws()
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> error("Bad array")
                }
            }
        }

        fun str(): String {
            require(s[i] == '"'); i++
            val b = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> when (val e = s[i++]) {
                        'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r')
                        'b' -> b.append('\b'); 'f' -> b.append('\u000C')
                        'u' -> { b.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> b.append(e)
                    }
                    else -> b.append(c)
                }
            }
        }
    }
}

/** What a Samsung TV says of itself at `GET http://<ip>:8001/api/v2/` (docs/research/discovery.md §4.1). */
data class SamsungInfo(
    val name: String?,
    /** `modelName` (`QN50QN90CAFXZC`). */
    val modelName: String?,
    /** `model` (`23_PONTUSM_QTV`). */
    val model: String?,
    /** `type` (`Samsung SmartTV`). */
    val type: String?,
    /** `wifiMac`, normalised: the TV's MAC, also on wired sets. */
    val wifiMac: String?,
    /** `ip` as the TV reports it. */
    val ip: String?,
    /** `PowerState`: Unknown when absent (older models, some firmware), never taken for standby. */
    val power: Power,
    val os: String?,
    val udn: String?,
    val frameTv: Boolean,
    /** `networkType`, lower case (`wireless`, `wired`), null when absent: on a wired set [wifiMac] wakes nothing. */
    val networkType: String? = null,
) {
    val kind: DeviceKind get() = DeviceKind.Tv

    /** As a sighting of the TV at [host] (the address the answer came from). */
    fun toSighting(host: String) = Sighting(
        source = Source.Samsung,
        key = host,
        protocol = null,
        host = host,
        port = SamsungRest.PORT,
        attributes = buildMap {
            udn?.let { put("udn", it) }
            model?.let { put("samsungModel", it) }
            networkType?.let { put("networkType", it) }
        },
        name = Names.display(name),
        model = modelName ?: model,
        manufacturer = "Samsung",
        kind = kind,
        macs = setOfNotNull(wifiMac),
        power = power,
        // The Wi-Fi radio's MAC wakes the TV only when it is on the Wi-Fi (or does not say).
        wakeMac = wifiMac?.takeIf { networkType != "wired" },
    )
}

object SamsungRest {
    const val PORT = 8001

    /** The URL to GET for the TV at [ip] (no token, no pairing, does not turn the TV on). */
    fun url(ip: String) = "http://$ip:$PORT/api/v2/"

    /**
     * Reads the JSON answer; null when it is not one (not an object, or neither `device` nor `name`/`type`). Missing
     * fields are null. `PowerState`: `on` → On; `standby` or `off` → Standby; absent or anything else → Unknown.
     */
    fun parse(json: String): SamsungInfo? {
        @Suppress("UNCHECKED_CAST")
        val root = MiniJson.parse(json) as? Map<String, Any?> ?: return null
        @Suppress("UNCHECKED_CAST")
        val d = root["device"] as? Map<String, Any?> ?: emptyMap()
        fun str(m: Map<String, Any?>, k: String) = (m[k] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (d.isEmpty() && str(root, "name") == null && str(root, "type") == null) return null
        val power = when (str(d, "PowerState")?.lowercase(Locale.ROOT)) {
            "on" -> Power.On
            "standby", "off" -> Power.Standby
            else -> Power.Unknown
        }
        return SamsungInfo(
            name = str(d, "name") ?: str(root, "name"),
            modelName = str(d, "modelName"),
            model = str(d, "model"),
            type = str(d, "type") ?: str(root, "type"),
            wifiMac = Macs.normalize(str(d, "wifiMac")),
            ip = str(d, "ip"),
            power = power,
            os = str(d, "OS"),
            udn = str(d, "udn") ?: str(d, "id") ?: str(root, "id"),
            frameTv = str(d, "FrameTVSupport").equals("true", ignoreCase = true),
            networkType = str(d, "networkType")?.lowercase(Locale.ROOT),
        )
    }
}
