package com.allcast.discovery

import kotlin.random.Random

/** A DNS-SD service instance resolved from the cache: PTR → SRV (host, port) → A/AAAA, plus its TXT. */
data class MdnsService(
    /** Full instance name (`Salon._googlecast._tcp.local`); [name] is its first label. */
    val instance: DnsName,
    /** Service type (`_googlecast._tcp.local`). */
    val type: DnsName,
    /** SRV target (`Chromecast-1234.local`). */
    val host: DnsName,
    val port: Int,
    val txt: TxtRecord,
    /** IPv4 addresses first, then IPv6, each in the order received. */
    val addresses: List<String>,
) {
    val name: String get() = instance.first
    val ipv4: List<String> get() = addresses.filter { ':' !in it }
}

sealed class ServiceEvent {
    data class Found(val service: MdnsService) : ServiceEvent()

    /** Its TXT (a state change: Cast `st`, AirPlay `flags`), port or addresses changed. */
    data class Updated(val service: MdnsService) : ServiceEvent()

    /** Goodbye received, or its records expired. */
    data class Lost(val instance: DnsName, val type: DnsName) : ServiceEvent()
}

/**
 * The records heard from mDNS responses, kept for their TTL, turned into services of the [types] browsed
 * (RFC 6762 §10): a record expires TTL seconds after it was received; a goodbye (TTL 0) expires one second later; a
 * record with the cache-flush bit expires, one second later, the records of the same name and type received more than
 * one second before it. [clock] is in milliseconds (elapsedRealtime in the app, a fake in tests).
 *
 * [ingest] and [tick] return what changed for the services. Nothing here sends anything: [knownAnswers] and
 * [followUps] are for the querier to put in its next packets. [followUps] also keeps the records of the services found
 * alive (RFC 6762 §5.2): each record is asked again at 80, 85, 90 and 95 % of its TTL (plus 0–2 % of jitter), once per
 * point, so a service is not lost when responders suppress their answers to browse queries that carry known answers.
 */
class MdnsCache(
    private val types: Collection<DnsName> = Mdns.ServiceTypes,
    private val clock: () -> Long,
    /**
     * Least TTL given to records of legacy-unicast replies (replies to a query sent from a port other than 5353),
     * whose TTL responders cap at 10 s (RFC 6762 §6.7): without it, services would vanish between two queries.
     */
    private val legacyTtlFloorSeconds: Long = 120,
    private val random: Random = Random.Default,
) {
    /** [ttlMs]: the TTL the cache uses (legacy-unicast TTLs raised); [refreshAt]: the §5.2 refresh points, in order. */
    private class Entry(val record: DnsRecord, val receivedAt: Long, val ttlMs: Long, val refreshAt: List<Long>) {
        var expiresAt: Long = receivedAt + ttlMs
        /** Index of the next refresh point not asked yet. */
        var nextRefresh = 0

        /** Neither a goodbye nor flushed: still due to live its whole TTL. */
        val intact: Boolean get() = expiresAt == receivedAt + ttlMs

        /** More than half the TTL left (RFC 6762 §7.1). */
        fun healthy(now: Long) = (expiresAt - now) * 2 > ttlMs
    }

    private data class Key(val name: DnsName, val type: Int, val data: String)

    private val entries = LinkedHashMap<Key, Entry>()
    private val published = LinkedHashMap<DnsName, MdnsService>()

    private fun key(r: DnsRecord) = Key(
        r.name, r.type,
        when (r) {
            is DnsRecord.A -> r.address
            is DnsRecord.Aaaa -> r.address
            is DnsRecord.Ptr -> r.target.toString().lowercase()
            // One SRV and one TXT per instance: a new one replaces the old.
            else -> ""
        },
    )

    /**
     * Takes the records of a response. Queries (other hosts' known answers) are ignored. [legacyUnicast]: the message
     * answers our query from an ephemeral port (its TTLs are capped by the responder, see [legacyTtlFloorSeconds]).
     */
    fun ingest(message: DnsMessage, legacyUnicast: Boolean = false): List<ServiceEvent> {
        if (!message.isResponse) return emptyList()
        val now = clock()
        for (r in message.answers + message.authorities + message.additionals) {
            if (r is DnsRecord.Other) continue
            val k = key(r)
            if (r.isGoodbye) {
                entries[k]?.let { it.expiresAt = minOf(it.expiresAt, now + 1000) }
                continue
            }
            if (r.cacheFlush) {
                for ((ok, e) in entries) {
                    if (ok.name == k.name && ok.type == k.type && ok != k && e.receivedAt < now - 1000) {
                        e.expiresAt = minOf(e.expiresAt, now + 1000)
                    }
                }
            }
            val ttlMs = (if (legacyUnicast) maxOf(r.ttl, legacyTtlFloorSeconds) else r.ttl) * 1000
            val jitter = random.nextDouble(0.0, 0.02)
            entries[k] = Entry(r, now, ttlMs, RefreshPoints.map { now + (ttlMs * (it + jitter)).toLong() })
        }
        return refresh(now)
    }

    /** Drops what expired; call it every second or so while discovery runs. */
    fun tick(): List<ServiceEvent> = refresh(clock())

    /** The services resolved now. */
    fun services(): List<MdnsService> = published.values.toList()

    /**
     * Known answers for the next browse query (RFC 6762 §7.1): the PTRs of the browsed types with more than half their
     * TTL left, their TTL set to the time left. A PTR is left out while its instance's SRV, TXT or address records are
     * missing or past half their TTL: the responder then answers in full, additionals included.
     */
    fun knownAnswers(): List<DnsRecord.Ptr> {
        val now = clock()
        return live(now).mapNotNull { e ->
            val r = e.record as? DnsRecord.Ptr ?: return@mapNotNull null
            if (r.name !in types || !e.healthy(now) || !instanceHealthy(r.target, now)) return@mapNotNull null
            r.copy(ttl = (e.expiresAt - now) / 1000, cacheFlush = false)
        }
    }

    private fun instanceHealthy(instance: DnsName, now: Long): Boolean {
        val srv = findEntry<DnsRecord.Srv>(instance, now) ?: return false
        val txt = findEntry<DnsRecord.Txt>(instance, now) ?: return false
        val addresses = addressEntries((srv.record as DnsRecord.Srv).target, now)
        return srv.healthy(now) && txt.healthy(now) && addresses.isNotEmpty() && addresses.all { it.healthy(now) }
    }

    /**
     * Questions for the next packet. With [missing]: what browse answers left out (RFC 6763 §12), SRV and TXT of an
     * instance seen only by its PTR, A and AAAA of an SRV target with no address. Always: the records of the services
     * found that reached a refresh point (RFC 6762 §5.2), each point asked once.
     */
    fun followUps(unicastResponse: Boolean = true, missing: Boolean = true): List<DnsQuestion> {
        val now = clock()
        val qs = LinkedHashSet<DnsQuestion>()
        if (missing) for (ptr in ptrs(now)) {
            val srv = find<DnsRecord.Srv>(ptr.target, now)
            if (srv == null) qs += DnsQuestion(ptr.target, DnsType.SRV, unicastResponse)
            if (find<DnsRecord.Txt>(ptr.target, now) == null) qs += DnsQuestion(ptr.target, DnsType.TXT, unicastResponse)
            if (srv != null && addresses(srv.target, now).isEmpty()) {
                qs += DnsQuestion(srv.target, DnsType.A, unicastResponse)
                qs += DnsQuestion(srv.target, DnsType.AAAA, unicastResponse)
            }
        }
        for (s in published.values) {
            val records = listOfNotNull(
                live(now).firstOrNull { (it.record as? DnsRecord.Ptr)?.let { p -> p.name == s.type && p.target == s.instance } == true },
                findEntry<DnsRecord.Srv>(s.instance, now),
                findEntry<DnsRecord.Txt>(s.instance, now),
            ) + addressEntries(s.host, now)
            for (e in records) {
                if (!e.intact || e.nextRefresh >= e.refreshAt.size || now < e.refreshAt[e.nextRefresh]) continue
                while (e.nextRefresh < e.refreshAt.size && now >= e.refreshAt[e.nextRefresh]) e.nextRefresh++
                qs += DnsQuestion(if (e.record is DnsRecord.Ptr) s.type else e.record.name, e.record.type, unicastResponse)
            }
        }
        return qs.toList()
    }

    private fun live(now: Long) = entries.values.filter { it.expiresAt > now }

    private fun ptrs(now: Long) = live(now).mapNotNull { (it.record as? DnsRecord.Ptr)?.takeIf { p -> p.name in types } }

    private inline fun <reified T : DnsRecord> find(name: DnsName, now: Long): T? = findEntry<T>(name, now)?.record as T?

    private inline fun <reified T : DnsRecord> findEntry(name: DnsName, now: Long): Entry? =
        entries.values.lastOrNull { it.expiresAt > now && it.record is T && it.record.name == name }

    private fun addressEntries(host: DnsName, now: Long): List<Entry> =
        live(now).filter { it.record.name == host && (it.record is DnsRecord.A || it.record is DnsRecord.Aaaa) }

    private fun addresses(host: DnsName, now: Long): List<String> {
        val all = live(now).map { it.record }.filter { it.name == host }
        return all.filterIsInstance<DnsRecord.A>().map { it.address } + all.filterIsInstance<DnsRecord.Aaaa>().map { it.address }
    }

    private fun refresh(now: Long): List<ServiceEvent> {
        entries.values.removeAll { it.expiresAt <= now }
        val current = LinkedHashMap<DnsName, MdnsService>()
        for (ptr in ptrs(now)) {
            val instance = ptr.target
            if (instance in current || !instance.endsWith(ptr.name)) continue
            val srv = find<DnsRecord.Srv>(instance, now) ?: continue
            val addresses = addresses(srv.target, now)
            if (addresses.isEmpty()) continue
            val txt = find<DnsRecord.Txt>(instance, now)?.txt ?: TxtRecord.Empty
            current[instance] = MdnsService(instance, ptr.name, srv.target, srv.port, txt, addresses)
        }
        val events = ArrayList<ServiceEvent>()
        for ((k, old) in published) if (k !in current) events += ServiceEvent.Lost(old.instance, old.type)
        for ((k, s) in current) {
            val old = published[k]
            when {
                old == null -> events += ServiceEvent.Found(s)
                old != s -> events += ServiceEvent.Updated(s)
            }
        }
        published.clear()
        published.putAll(current)
        return events
    }

    private companion object {
        /** RFC 6762 §5.2: when a record still wanted is asked again, as fractions of its TTL. */
        val RefreshPoints = listOf(0.80, 0.85, 0.90, 0.95)
    }
}
