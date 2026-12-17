package com.allcast.discovery

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.Locale

/*
 * DNS messages as Multicast DNS uses them (RFC 1035 §4, RFC 6762 §18, RFC 6763 §6): the codec of Allcast's own mDNS
 * querier (docs/research/discovery.md §1). Pure Kotlin: the sockets live in the Android layer, which feeds the bytes
 * of each datagram to [DnsCodec.parse].
 */

/** Record and question types Allcast reads. */
object DnsType {
    const val A = 1
    const val PTR = 12
    const val TXT = 16
    const val AAAA = 28
    const val SRV = 33
    const val NSEC = 47
    const val ANY = 255
}

/**
 * A DNS name as its labels, the first one possibly holding dots and spaces (an instance name such as « Salon.TV »).
 * Equality ignores case, as DNS does.
 */
class DnsName(val labels: List<String>) {
    private val key = labels.joinToString("\u0000") { it.lowercase(Locale.ROOT) }

    /** The first label: an instance's name (« Salon »), a host's name. */
    val first: String get() = labels.firstOrNull() ?: ""

    /** The name without its first label: the service type of an instance. */
    val parent: DnsName get() = DnsName(labels.drop(1))

    fun child(label: String) = DnsName(listOf(label) + labels)

    fun endsWith(suffix: DnsName): Boolean =
        labels.size >= suffix.labels.size && DnsName(labels.takeLast(suffix.labels.size)) == suffix

    override fun equals(other: Any?) = other is DnsName && other.key == key
    override fun hashCode() = key.hashCode()

    /** Presentation format: dots inside a label escaped. */
    override fun toString() = labels.joinToString(".") { it.replace("\\", "\\\\").replace(".", "\\.") }

    companion object {
        /** A name from its dotted form, without escapes (`_googlecast._tcp.local`). */
        fun of(dotted: String) = DnsName(dotted.trimEnd('.').split('.').filter { it.isNotEmpty() })
    }
}

data class DnsQuestion(
    val name: DnsName,
    val type: Int,
    /** The QU bit (top bit of the class): asks responders for a unicast reply (RFC 6762 §5.4). */
    val unicastResponse: Boolean = false,
)

/**
 * A TXT record's strings as key/value pairs (RFC 6763 §6): keys compare without case and only the first occurrence of
 * a key counts; a key alone (no `=`) is a boolean attribute with no value ([has] true, [string] null); `key=` has an
 * empty value. Values are raw bytes, read as UTF-8 by [string]. Strings with an empty key (`=x`) are dropped.
 */
class TxtRecord(val entries: List<Pair<String, ByteArray?>>) {
    private fun find(key: String) = entries.firstOrNull { it.first.equals(key, ignoreCase = true) }

    fun has(key: String) = find(key) != null

    fun bytes(key: String): ByteArray? = find(key)?.second

    fun string(key: String): String? = bytes(key)?.toString(Charsets.UTF_8)

    /** The first occurrence of each key, as text (null for a boolean key). */
    fun toMap(): Map<String, String?> {
        val m = LinkedHashMap<String, String?>()
        for ((k, v) in entries) if (m.keys.none { it.equals(k, ignoreCase = true) }) m[k] = v?.toString(Charsets.UTF_8)
        return m
    }

    override fun equals(other: Any?) = other is TxtRecord && other.entries.size == entries.size &&
        entries.indices.all { i ->
            val (k1, v1) = entries[i]
            val (k2, v2) = other.entries[i]
            k1 == k2 && (v1 == null && v2 == null || v1 != null && v2 != null && v1.contentEquals(v2))
        }

    override fun hashCode() = entries.fold(0) { h, (k, v) -> 31 * h + k.hashCode() + (v?.contentHashCode() ?: 0) }

    override fun toString() = toMap().toString()

    companion object {
        val Empty = TxtRecord(emptyList())

        /** Builds one from its strings (`"id=abc"`, `"flag"`), for the encoder and tests. */
        fun of(vararg strings: String) = TxtRecord(strings.mapNotNull { entry(it.toByteArray(Charsets.UTF_8)) })

        /** One TXT string → key and value; null for an empty string or an empty key. */
        internal fun entry(s: ByteArray): Pair<String, ByteArray?>? {
            if (s.isEmpty()) return null
            val eq = s.indexOf('='.code.toByte())
            return when {
                eq == 0 -> null
                eq < 0 -> s.toString(Charsets.UTF_8) to null
                else -> s.copyOfRange(0, eq).toString(Charsets.UTF_8) to s.copyOfRange(eq + 1, s.size)
            }
        }
    }
}

/** A resource record. A record with TTL 0 is a goodbye (RFC 6762 §10.1). */
sealed class DnsRecord {
    abstract val name: DnsName
    abstract val ttl: Long

    /** Cache-flush bit (top bit of the class): this record replaces older ones of the same name and type (§10.2). */
    abstract val cacheFlush: Boolean
    abstract val type: Int

    val isGoodbye: Boolean get() = ttl == 0L

    data class A(override val name: DnsName, override val ttl: Long, override val cacheFlush: Boolean, val address: String) : DnsRecord() {
        override val type get() = DnsType.A
    }

    data class Aaaa(override val name: DnsName, override val ttl: Long, override val cacheFlush: Boolean, val address: String) : DnsRecord() {
        override val type get() = DnsType.AAAA
    }

    data class Ptr(override val name: DnsName, override val ttl: Long, override val cacheFlush: Boolean, val target: DnsName) : DnsRecord() {
        override val type get() = DnsType.PTR
    }

    data class Srv(
        override val name: DnsName,
        override val ttl: Long,
        override val cacheFlush: Boolean,
        val priority: Int,
        val weight: Int,
        val port: Int,
        val target: DnsName,
    ) : DnsRecord() {
        override val type get() = DnsType.SRV
    }

    data class Txt(override val name: DnsName, override val ttl: Long, override val cacheFlush: Boolean, val txt: TxtRecord) : DnsRecord() {
        override val type get() = DnsType.TXT
    }

    /** NSEC and every other type, or a known type whose data is malformed: skipped, kept only as a marker. */
    data class Other(override val name: DnsName, override val ttl: Long, override val cacheFlush: Boolean, override val type: Int) : DnsRecord()
}

data class DnsMessage(
    val id: Int,
    val flags: Int,
    val questions: List<DnsQuestion> = emptyList(),
    val answers: List<DnsRecord> = emptyList(),
    val authorities: List<DnsRecord> = emptyList(),
    val additionals: List<DnsRecord> = emptyList(),
    /** False when the packet was cut or malformed and only the records before the fault were read. */
    val complete: Boolean = true,
) {
    val isResponse: Boolean get() = flags and 0x8000 != 0

    /** TC bit: in a query, more known answers follow in the next packets. */
    val truncated: Boolean get() = flags and 0x0200 != 0

    /** The answer and additional records (what a cache keeps from a response). */
    val records: List<DnsRecord> get() = answers + additionals
}

object DnsCodec {
    const val FLAGS_RESPONSE = 0x8400

    /**
     * The header alone says it is a response (QR bit set): any responder's answer, whatever it answers. False for a
     * query and for a datagram shorter than a header.
     */
    fun isResponse(data: ByteArray, length: Int = data.size): Boolean =
        length >= 12 && data.size >= 12 && (data[2].toInt() and 0x80) != 0

    /** Reads a DNS message. Never throws: null when even the 12-byte header is missing, a partial message otherwise. */
    fun parse(data: ByteArray, length: Int = data.size): DnsMessage? =
        try {
            Reader(data, length.coerceIn(0, data.size)).message()
        } catch (_: Exception) {
            null
        }

    /** Writes a message, names compressed. Labels longer than 63 bytes are refused (IllegalArgumentException). */
    fun encode(m: DnsMessage): ByteArray {
        val w = Writer()
        w.u16(m.id); w.u16(m.flags)
        w.u16(m.questions.size); w.u16(m.answers.size); w.u16(m.authorities.size); w.u16(m.additionals.size)
        for (q in m.questions) {
            w.name(q.name); w.u16(q.type); w.u16(1 or if (q.unicastResponse) 0x8000 else 0)
        }
        for (r in m.answers + m.authorities + m.additionals) w.record(r)
        return w.bytes()
    }

    private object Malformed : Exception() {
        private fun readResolve(): Any = Malformed
    }

    private class Reader(val b: ByteArray, val end: Int) {
        var pos = 0

        fun u8(): Int {
            if (pos >= end) throw Malformed
            return b[pos++].toInt() and 0xFF
        }

        fun u16() = (u8() shl 8) or u8()
        fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()

        fun message(): DnsMessage? {
            if (end < 12) return null
            val id = u16()
            val flags = u16()
            val counts = IntArray(4) { u16() }
            val questions = ArrayList<DnsQuestion>()
            val sections = List(3) { ArrayList<DnsRecord>() }
            var complete = true
            try {
                repeat(counts[0]) {
                    val name = name()
                    val type = u16()
                    val cls = u16()
                    questions += DnsQuestion(name, type, cls and 0x8000 != 0)
                }
                for (s in 0..2) repeat(counts[s + 1]) { sections[s] += record() }
            } catch (_: Malformed) {
                complete = false
            }
            return DnsMessage(id, flags, questions, sections[0], sections[1], sections[2], complete)
        }

        fun name(): DnsName {
            val (n, next) = nameAt(pos)
            pos = next
            return n
        }

        /**
         * The name at [start] and the offset just after it. Pointers must point backwards from where they are, and at
         * most 128 are followed; the whole name stays within 255 bytes: a loop or a forward pointer is a malformed
         * packet.
         */
        fun nameAt(start: Int): Pair<DnsName, Int> {
            val labels = ArrayList<String>()
            var p = start
            var after = -1
            var hops = 0
            var total = 1
            while (true) {
                if (p >= end) throw Malformed
                val len = b[p].toInt() and 0xFF
                when (len and 0xC0) {
                    0x00 -> {
                        if (len == 0) {
                            if (after < 0) after = p + 1
                            return DnsName(labels) to after
                        }
                        if (p + 1 + len > end) throw Malformed
                        total += len + 1
                        if (total > 255) throw Malformed
                        val label = String(b, p + 1, len, Charsets.UTF_8)
                        // Bytes that are not UTF-8 decode to U+FFFD (3 bytes): a label that no longer fits in 63 bytes
                        // could not be written back (known answers, follow-up questions), so the record is dropped.
                        if (label.toByteArray(Charsets.UTF_8).size > 63) throw Malformed
                        labels += label
                        p += 1 + len
                    }
                    0xC0 -> {
                        if (p + 1 >= end) throw Malformed
                        val target = ((len and 0x3F) shl 8) or (b[p + 1].toInt() and 0xFF)
                        if (after < 0) after = p + 2
                        if (target >= p || ++hops > 128) throw Malformed
                        p = target
                    }
                    else -> throw Malformed
                }
            }
        }

        fun record(): DnsRecord {
            val name = name()
            val type = u16()
            val cls = u16()
            val ttl = u32()
            val len = u16()
            val start = pos
            val rend = start + len
            if (rend > end) throw Malformed
            val flush = cls and 0x8000 != 0
            val other = DnsRecord.Other(name, ttl, flush, type)
            val r = try {
                when (type) {
                    DnsType.A -> if (len != 4) other else
                        DnsRecord.A(name, ttl, flush, (0..3).joinToString(".") { (b[start + it].toInt() and 0xFF).toString() })
                    DnsType.AAAA -> if (len != 16) other else
                        DnsRecord.Aaaa(name, ttl, flush, InetAddress.getByAddress(b.copyOfRange(start, rend)).hostAddress ?: "")
                    DnsType.PTR -> {
                        val (target, after) = nameAt(start)
                        if (after > rend) other else DnsRecord.Ptr(name, ttl, flush, target)
                    }
                    DnsType.SRV -> {
                        if (len < 7) other else {
                            pos = start
                            val priority = u16()
                            val weight = u16()
                            val port = u16()
                            val (target, after) = nameAt(pos)
                            if (after > rend) other else DnsRecord.Srv(name, ttl, flush, priority, weight, port, target)
                        }
                    }
                    DnsType.TXT -> {
                        val entries = ArrayList<Pair<String, ByteArray?>>()
                        var p = start
                        var ok = true
                        while (p < rend) {
                            val l = b[p].toInt() and 0xFF
                            if (p + 1 + l > rend) { ok = false; break }
                            TxtRecord.entry(b.copyOfRange(p + 1, p + 1 + l))?.let { entries += it }
                            p += 1 + l
                        }
                        if (ok) DnsRecord.Txt(name, ttl, flush, TxtRecord(entries)) else other
                    }
                    else -> other
                }
            } catch (_: Malformed) {
                other
            }
            pos = rend
            return r
        }
    }

    private class Writer {
        private val out = ByteArrayOutputStream()
        private val names = HashMap<DnsName, Int>()

        fun u8(v: Int) = out.write(v and 0xFF)
        fun u16(v: Int) { u8(v shr 8); u8(v) }
        fun u32(v: Long) { u16((v shr 16).toInt()); u16(v.toInt()) }
        fun bytes(): ByteArray = out.toByteArray()

        fun name(n: DnsName, compress: Boolean = true) {
            for (i in n.labels.indices) {
                val suffix = DnsName(n.labels.subList(i, n.labels.size))
                val at = names[suffix]
                if (compress && at != null) {
                    u16(0xC000 or at)
                    return
                }
                if (compress && out.size() < 0x3FFF) names[suffix] = out.size()
                val l = n.labels[i].toByteArray(Charsets.UTF_8)
                require(l.size in 1..63) { "Label of ${l.size} bytes" }
                u8(l.size)
                out.write(l)
            }
            u8(0)
        }

        fun record(r: DnsRecord) {
            name(r.name)
            u16(r.type)
            u16(1 or if (r.cacheFlush) 0x8000 else 0)
            u32(r.ttl)
            val lenAt = out.size()
            u16(0)
            when (r) {
                is DnsRecord.A -> r.address.split('.').forEach { u8(it.toInt()) }
                is DnsRecord.Aaaa -> out.write(InetAddress.getByName(r.address).address)
                is DnsRecord.Ptr -> name(r.target)
                is DnsRecord.Srv -> { u16(r.priority); u16(r.weight); u16(r.port); name(r.target, compress = false) }
                is DnsRecord.Txt -> {
                    if (r.txt.entries.isEmpty()) u8(0)
                    for ((k, v) in r.txt.entries) {
                        val s = k.toByteArray(Charsets.UTF_8) + (v?.let { "=".toByteArray() + it } ?: ByteArray(0))
                        require(s.size <= 255)
                        u8(s.size); out.write(s)
                    }
                }
                is DnsRecord.Other -> Unit
            }
            val raw = out.toByteArray()
            val len = raw.size - lenAt - 2
            raw[lenAt] = (len shr 8).toByte()
            raw[lenAt + 1] = len.toByte()
            out.reset()
            out.write(raw)
        }
    }
}

/** Multicast DNS constants and the queries Allcast sends (docs/research/discovery.md §1.2–1.3). */
object Mdns {
    const val GROUP = "224.0.0.251"
    const val PORT = 5353

    val GoogleCast = DnsName.of("_googlecast._tcp.local")
    val AirPlay = DnsName.of("_airplay._tcp.local")
    val Raop = DnsName.of("_raop._tcp.local")

    /**
     * Amazon's WhisperPlay, which Fire TV devices announce (community captures, no Amazon document): only to list a
     * Fire TV whose Miracast receiver is closed (TvPlatforms.fireTv); Allcast never talks to it.
     */
    val FireTv = DnsName.of("_amzn-wplay._tcp.local")

    /** The service types Allcast browses. */
    val ServiceTypes = listOf(GoogleCast, AirPlay, Raop, FireTv)

    /**
     * DNS-SD's service type enumeration (RFC 6763 §9): every responder that advertises any service answers it. Asked
     * only to learn whether multicast reaches anyone on the Wi-Fi (the home screen's network check); never browsed.
     */
    val ServicesEnumeration = DnsName.of("_services._dns-sd._udp.local")

    /** The network check's probe: one PTR question for [ServicesEnumeration], QU bit set, no known answers. */
    fun probeQuery(id: Int): ByteArray = query(listOf(ServicesEnumeration), unicastResponse = true, id = id).single()

    /** Largest query datagram: an Ethernet MTU less the IP and UDP headers, rounded down. */
    const val MAX_PACKET = 1440

    /**
     * The datagrams of one browse query: a PTR question per type of [types] (QU bit set when [unicastResponse]), and
     * [knownAnswers] (Known-Answer Suppression, RFC 6762 §7.1: the PTRs already held with more than half their TTL
     * left, their TTL being the time left). Known answers that do not fit continue in further packets, all but the
     * last with the TC bit (§7.2). [id] is 0 for a query from port 5353, any value from another port (the reply
     * echoes it).
     */
    fun query(
        types: List<DnsName> = ServiceTypes,
        unicastResponse: Boolean = true,
        knownAnswers: List<DnsRecord> = emptyList(),
        id: Int = 0,
        maxSize: Int = MAX_PACKET,
    ): List<ByteArray> = questions(types.map { DnsQuestion(it, DnsType.PTR, unicastResponse) }, knownAnswers, id, maxSize)

    /** Like [query], for any questions (the SRV, TXT and A follow-ups of [MdnsCache.followUps]). */
    fun questions(questions: List<DnsQuestion>, knownAnswers: List<DnsRecord> = emptyList(), id: Int = 0, maxSize: Int = MAX_PACKET): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        var qs = questions
        var i = 0
        do {
            val from = i
            val q = qs
            fun build(n: Int) = DnsCodec.encode(
                DnsMessage(id, if (from + n < knownAnswers.size) 0x0200 else 0, q, knownAnswers.subList(from, from + n)),
            )
            var n = knownAnswers.size - from
            var bytes = build(n)
            while (bytes.size > maxSize && n > 1) bytes = build(--n)
            // Questions and one known answer too large together: the questions go alone, the answer next.
            if (bytes.size > maxSize && n == 1 && q.isNotEmpty()) { n = 0; bytes = build(0) }
            packets += bytes
            i += n
            qs = emptyList()
        } while (i < knownAnswers.size)
        return packets
    }
}
