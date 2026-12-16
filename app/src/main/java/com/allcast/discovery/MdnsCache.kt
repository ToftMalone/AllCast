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
 *
 * mDNS is not authenticated, so the cache guards what it can: the records of a name (an instance's SRV and TXT, a
 * host's A and AAAA, a PTR) stay bound to the source that first announced them for as long as they live, and another
 * source can neither replace, flush nor say goodbye to them (it may only refresh its own), unless the holder no longer
 * answers for the name when asked ([challengeQueries]: a TV back at another address); an announced address is
 * taken only when it is no loopback or unspecified address and the caller's filter accepts it (the Wi-Fi network's
 * link, not the phone's own). TTLs are capped at [MAX_TTL_SECONDS], the records of one sender at [MAX_PER_SOURCE] (its
 * oldest dropped first) and the cache at [MAX_ENTRIES] (then nothing new is taken), so a flood of records can neither
 * exhaust the app nor push another sender's records out.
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
    private class Entry(
        val record: DnsRecord,
        val receivedAt: Long,
        val ttlMs: Long,
        val refreshAt: List<Long>,
        /** The address that sent it (null: unknown); a PTR follows its instance's name when another source takes it. */
        var source: String? = null,
    ) {
        var expiresAt: Long = receivedAt + ttlMs
        /** Index of the next refresh point not asked yet. */
        var nextRefresh = 0

        /** Neither a goodbye nor flushed: still due to live its whole TTL. */
        val intact: Boolean get() = expiresAt == receivedAt + ttlMs

        /** More than half the TTL left (RFC 6762 §7.1). */
        fun healthy(now: Long) = (expiresAt - now) * 2 > ttlMs
    }

    private data class Key(val name: DnsName, val type: Int, val data: String)

    /** A unique RRset another source contests: an instance's SRV or TXT, a host's addresses (type A for A and AAAA). */
    private data class Contest(val name: DnsName, val type: Int)

    /**
     * Another source ([challenger]) announced, with the cache-flush bit, records of a name bound to [holder] (RFC 6762
     * §9, §10.4): a TV that came back at another address, or someone posing as it. [holder] is asked for the name
     * ([challengeQueries]); if it says nothing within [POOF_MS], it is gone (passive observation of failures, §10.5)
     * and the challenger's records ([pending]) are taken; if it answers, they are not.
     */
    private class Challenge(val holder: String, val challenger: String, val since: Long) {
        var askedAt: Long? = null
        var upheld = false
        val pending = LinkedHashMap<Key, Pair<DnsRecord, Boolean>>()
    }

    private val entries = LinkedHashMap<Key, Entry>()
    private val challenges = LinkedHashMap<Contest, Challenge>()
    /** Contests the holder answered: no new challenge before the time given. */
    private val upheldUntil = HashMap<Contest, Long>()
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
     * [source]: the sender's address (null: unknown), which the records stay bound to; [announced]: whether an address
     * an A or AAAA record announces may be taken.
     */
    fun ingest(
        message: DnsMessage,
        legacyUnicast: Boolean = false,
        source: String? = null,
        announced: (String) -> Boolean = { true },
    ): List<ServiceEvent> {
        if (!message.isResponse) return emptyList()
        val now = clock()
        for (r in message.answers + message.authorities + message.additionals) {
            if (r is DnsRecord.Other) continue
            val address = (r as? DnsRecord.A)?.address ?: (r as? DnsRecord.Aaaa)?.address
            if (address != null && (unusable(address) || !announced(address))) continue
            take(r, legacyUnicast, source, now)
        }
        return refresh(now)
    }

    private fun take(r: DnsRecord, legacyUnicast: Boolean, source: String?, now: Long) {
        val k = key(r)
        // The holder of a contested name speaking for it again: it is still there.
        challenges[contest(k)]?.let { c -> if (c.holder == source && !r.isGoodbye) c.upheld = true }
        if (!ownedBy(k, source, now)) {
            challenge(k, r, legacyUnicast, source, now)
            return
        }
        if (r.isGoodbye) {
            entries[k]?.let { it.expiresAt = minOf(it.expiresAt, now + 1000) }
            return
        }
        if (r.cacheFlush) {
            for ((ok, e) in entries) {
                if (ok.name == k.name && ok.type == k.type && ok != k && e.source == source && e.receivedAt < now - 1000) {
                    e.expiresAt = minOf(e.expiresAt, now + 1000)
                }
            }
        }
        val ttlSeconds = minOf(if (legacyUnicast) maxOf(r.ttl, legacyTtlFloorSeconds) else r.ttl, MAX_TTL_SECONDS)
        val ttlMs = ttlSeconds * 1000
        val jitter = random.nextDouble(0.0, 0.02)
        // Re-inserted at the end: the first entries are the oldest.
        val replacing = entries.remove(k) != null
        if (!replacing && !room(source, now)) return
        entries[k] = Entry(r, now, ttlMs, RefreshPoints.map { now + (ttlMs * (it + jitter)).toLong() }, source)
    }

    /**
     * Makes room for one more record from [source]; false when there is none. A source past [MAX_PER_SOURCE] loses its
     * own oldest record; a cache full of live records takes nothing more: no flood ever evicts another source's live
     * records (which would free its names for the flooder to take).
     */
    private fun room(source: String?, now: Long): Boolean {
        var mine = entries.values.count { it.source == source }
        if (mine >= MAX_PER_SOURCE) {
            val it = entries.values.iterator()
            while (mine >= MAX_PER_SOURCE && it.hasNext()) {
                if (it.next().source == source) { it.remove(); mine-- }
            }
        }
        if (entries.size >= MAX_ENTRIES) entries.values.removeAll { it.expiresAt <= now }
        return entries.size < MAX_ENTRIES
    }

    private fun contest(k: Key) = Contest(k.name, if (isAddress(k.type)) DnsType.A else k.type)

    /**
     * A record of [k] from [source] refused because another source holds its name: with the cache-flush bit (a unique
     * record, RFC 6762 §10.2), it opens a challenge of that holder ([Challenge]); while one is open, the challenger's
     * other records of the name wait in it.
     */
    private fun challenge(k: Key, r: DnsRecord, legacyUnicast: Boolean, source: String?, now: Long) {
        if (k.type == DnsType.PTR || r.isGoodbye || source == null) return
        val c = contest(k)
        challenges[c]?.let { open ->
            if (open.challenger == source && open.pending.size < MAX_PENDING) open.pending[k] = r to legacyUnicast
            return
        }
        if (!r.cacheFlush || (upheldUntil[c] ?: 0L) > now || challenges.size >= MAX_CHALLENGES) return
        val holder = entries.entries.filter { (ok, e) -> e.expiresAt > now && sameRRset(ok, k) && e.source != source }
            .map { it.value.source }.distinct().singleOrNull() ?: return
        challenges[c] = Challenge(holder, source, now).also { it.pending[k] = r to legacyUnicast }
    }

    /**
     * What to ask the holders of contested names, each challenge once: the holder's address and the question, to send
     * it straight (RFC 6762 §5.5) and to the group. Its answer, or [POOF_MS] of silence, settles the challenge.
     */
    fun challengeQueries(): List<Pair<String, DnsQuestion>> {
        val now = clock()
        return challenges.entries.filter { it.value.askedAt == null }.map { (c, ch) ->
            ch.askedAt = now
            ch.holder to DnsQuestion(c.name, c.type, unicastResponse = false)
        }
    }

    /** Settles the challenges whose holder had [POOF_MS] to answer. */
    private fun settle(now: Long) {
        upheldUntil.values.removeAll { it <= now }
        // Never asked (no link to ask on): dropped, the binding stays.
        challenges.values.removeAll { it.askedAt == null && now - it.since > CHALLENGE_STALE_MS }
        val due = challenges.entries.filter { (_, ch) -> ch.askedAt?.let { now - it >= POOF_MS } == true }.map { it.key to it.value }
        for ((c, ch) in due) {
            challenges.remove(c)
            if (ch.upheld) {
                upheldUntil[c] = now + UPHELD_MS
                continue
            }
            // The holder said nothing for its name: gone. Its records of the name expire, its PTRs to it (the same for
            // any sender) follow the name, and the challenger's records are taken.
            for ((ok, e) in entries) {
                if (e.source != ch.holder || e.expiresAt <= now) continue
                if (contest(ok) == c) e.expiresAt = now
                else if (e.record is DnsRecord.Ptr && e.record.target == c.name) e.source = ch.challenger
            }
            for ((r, legacy) in ch.pending.values) take(r, legacy, ch.challenger, now)
        }
    }

    /** A host's A and AAAA count as one set of records for its binding; other records go by name and type. */
    private fun sameRRset(a: Key, b: Key): Boolean = a.name == b.name && (a.type == b.type || isAddress(a.type) && isAddress(b.type))

    private fun isAddress(type: Int) = type == DnsType.A || type == DnsType.AAAA

    /**
     * Whether a record of [k] from [source] may be taken: no live record of its set (the same PTR; the instance's SRV
     * or TXT; the host's addresses) came from another source.
     */
    private fun ownedBy(k: Key, source: String?, now: Long): Boolean {
        if (k.type == DnsType.PTR) return entries[k]?.takeIf { it.expiresAt > now }?.let { it.source == source } ?: true
        return entries.entries.none { (ok, e) -> e.expiresAt > now && sameRRset(ok, k) && e.source != source }
    }

    /** An address no receiver can be at: loopback or unspecified (a literal; anything unreadable counts as unusable). */
    private fun unusable(address: String): Boolean {
        val a = LanAddress.parseLiteral(address) ?: return true
        return a.isLoopbackAddress || a.isAnyLocalAddress || a.isMulticastAddress
    }

    /** Drops what expired; call it every second or so while discovery runs. */
    fun tick(): List<ServiceEvent> = refresh(clock())

    /** How many records are kept (expired ones included until the next [tick]). */
    internal val size: Int get() = entries.size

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
        settle(now)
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

    internal companion object {
        /** RFC 6762 §5.2: when a record still wanted is asked again, as fractions of its TTL. */
        val RefreshPoints = listOf(0.80, 0.85, 0.90, 0.95)

        /** The longest a record is kept without being heard again: 75 minutes, RFC 6762's longest usual TTL. */
        const val MAX_TTL_SECONDS = 4500L

        /** The most records kept: far more than a home network's devices need. */
        const val MAX_ENTRIES = 1024

        /** The most records kept from one sender: a TV announces a few dozen. */
        const val MAX_PER_SOURCE = 128

        /** How long the holder of a contested name has to answer for it (RFC 6762 §10.4 suggests a few seconds). */
        const val POOF_MS = 2_000L

        /** After the holder answered: no new challenge of the name for this long (one query per challenge). */
        const val UPHELD_MS = 30_000L

        /** A challenge never asked (no link) is dropped after this long. */
        const val CHALLENGE_STALE_MS = 10_000L

        const val MAX_CHALLENGES = 32
        const val MAX_PENDING = 16
    }
}
