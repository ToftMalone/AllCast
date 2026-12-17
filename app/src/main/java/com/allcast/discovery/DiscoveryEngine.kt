package com.allcast.discovery

import com.allcast.model.Device
import com.allcast.protocol.airplay.Plist
import java.util.Locale

/**
 * Everything discovery knows, fed by the Android layer and turned into devices. It owns no socket, thread or timer:
 * the caller hands it what arrives (mDNS datagrams, REST answers, Wi-Fi Direct peers), asks it what to send or fetch next, calls [tick] about once a second, and reads [devices]. Not
 * thread-safe: call it from one thread (or under one lock). Nothing is kept beyond the current network: [reset] on a
 * network change, and nothing is ever written anywhere.
 *
 * The caller's loop, while the device list is visible:
 * - mDNS: send [mdnsQueries] at 0, 1, 3, 7, 15… s, and [mdnsFollowUps] every second (`missing` after a burst of
 *   answers or a change); pass every
 *   datagram to [onMdnsPacket] (`legacyUnicast` true for those received on the ephemeral-port query socket);
 * - Samsung: GET [SamsungRest.url] for each of [samsungProbes], pass the body to [onSamsungInfo] (or call
 *   [onSamsungFailed]);
 * - AirPlay on a screen found another way: for each of [airplayProbes], send [airplayProbeQueries] straight to
 *   `ip:5353` and GET `http://ip:7000/info`, passing the body to [onAirPlayInfo] (or calling [onAirPlayInfoFailed]);
 * - Cast: [onCastStatus] when a CASTV2 `RECEIVER_STATUS` is read;
 * - Wi-Fi Direct: [onMiracastPeers] with the peers of each `requestPeers`;
 * - Miracast TVs on the LAN (Roku, LG webOS, Panasonic): send [ssdpSearches] now and then, pass each reply to
 *   [onSsdp]; for each of [tvDescribes], GET its URL and pass the body to [onTvDescription] (null when it failed).
 *   Fire TVs come from mDNS. What was taken or refused, and why, comes out of [drainNotes] for the technical journal.
 */
class DiscoveryEngine(
    private val clock: () -> Long,
    /** The network's gateway (its default route): never merged with other sightings by address. */
    var gatewayIp: String? = null,
    private val config: Config = Config(),
) {
    data class Config(
        /** Age after which a polled state signal (Samsung power, Cast status, Miracast session) no longer counts. */
        val signalMaxAgeMs: Long = 60_000,
        /** Interval between two REST reads of one Samsung TV. */
        val samsungRefreshMs: Long = 10_000,
        /** How long a Samsung REST answer describes the TV after it was read. */
        val samsungInfoTtlMs: Long = 120_000,
        /**
         * How long a Wi-Fi Direct peer stays listed after the last list that held it: Wi-Fi Direct is scanned every
         * minute (DeviceDiscovery), so a screen missed by one or two scans stays, one gone leaves within this.
         */
        val miracastTtlMs: Long = 150_000,
        /** How long a screen found by Cast must have been seen before its AirPlay is probed. */
        val airplayProbeDelayMs: Long = 3_000,
        /** Interval between two AirPlay probes of one address. */
        val airplayProbeMs: Long = 30_000,
        /** How long a `GET /info` answer describes the receiver after it was read. */
        val airplayInfoTtlMs: Long = 120_000,
        /** How long a TV that answered an SSDP search stays listed after its last reply (searched every minute). */
        val ssdpTtlMs: Long = 180_000,
        /** Interval between two reads of one TV's description, and how long one describes it. */
        val tvDescribeMs: Long = 120_000,
        /** Interval before a failed description is asked again. */
        val tvDescribeRetryMs: Long = 30_000,
    )

    /** One line for the technical journal (Step.LanTv): about [device], [taken] or left out, and why. Never an address. */
    data class LanTvNote(val device: String, val taken: Boolean, val detail: String)

    private class Timed<T>(val value: T, val at: Long)

    private var mdns = MdnsCache(Mdns.ServiceTypes, clock)
    private val samsung = HashMap<String, Timed<SamsungInfo>>()
    private val samsungAttempts = HashMap<String, Long>()
    private val castStatus = HashMap<String, Timed<CastReceiverStatus>>()
    /** Wi-Fi Direct peers by P2P address (lower case), each with the time of the last list that held it. */
    private val peers = LinkedHashMap<String, Timed<MiracastPeer>>()
    private val airplayInfo = HashMap<String, Timed<AirPlayInfo>>()
    private val airplaySeen = HashMap<String, Long>()
    private val airplayAttempts = HashMap<String, Long>()
    /** SSDP replies taken, by `<target>:<ip>`, each with when it last came. */
    private val ssdp = LinkedHashMap<String, Timed<Ssdp.Reply>>()
    private val tvInfo = HashMap<String, Timed<TvPlatforms.Info>>()
    private val tvAttempts = HashMap<String, Long>()
    private val notes = ArrayList<LanTvNote>()

    /** Forgets everything (the phone changed networks). */
    fun reset() {
        mdns = MdnsCache(Mdns.ServiceTypes, clock)
        samsung.clear(); samsungAttempts.clear(); castStatus.clear()
        peers.clear()
        airplayInfo.clear(); airplaySeen.clear(); airplayAttempts.clear()
        ssdp.clear(); tvInfo.clear(); tvAttempts.clear(); notes.clear()
    }

    // mDNS.

    /**
     * A datagram received from an mDNS responder at [source] (null: unknown); [announced] says which announced
     * addresses may be taken ([MdnsCache.ingest]). Returns what changed for the services (empty for junk).
     */
    fun onMdnsPacket(
        data: ByteArray,
        length: Int = data.size,
        legacyUnicast: Boolean = false,
        source: String? = null,
        announced: (String) -> Boolean = { true },
    ): List<ServiceEvent> {
        val m = DnsCodec.parse(data, length) ?: return emptyList()
        return mdns.ingest(m, legacyUnicast, source, announced)
    }

    /** The datagrams of a browse query for Cast, AirPlay and RAOP, with the known answers. */
    fun mdnsQueries(unicastResponse: Boolean = true, id: Int = 0): List<ByteArray> =
        Mdns.query(Mdns.ServiceTypes, unicastResponse, mdns.knownAnswers(), id)

    /**
     * Questions for the records of the services found that are due for a refresh (RFC 6762 §5.2) and, with [missing],
     * for the SRV, TXT and addresses that answers left out; empty when nothing is due.
     */
    fun mdnsFollowUps(unicastResponse: Boolean = true, id: Int = 0, missing: Boolean = true): List<ByteArray> =
        mdns.followUps(unicastResponse, missing).takeIf { it.isNotEmpty() }?.let { Mdns.questions(it, id = id) } ?: emptyList()

    /**
     * The questions settling contested names ([MdnsCache.challengeQueries]): the holder's address and the datagram to
     * ask it, straight and to the group.
     */
    fun mdnsChallenges(id: Int = 0): List<Pair<String, ByteArray>> =
        mdns.challengeQueries().flatMap { (ip, q) -> Mdns.questions(listOf(q), id = id).map { ip to it } }

    // Samsung.

    /**
     * Addresses where something says « Samsung »: AirPlay's `manufacturer`, Cast's model. Its REST answer gives the
     * power state an AirPlay receiver does not (a Samsung TV keeps advertising AirPlay in standby) and its MAC (the
     * merge with its Wi-Fi Direct peer); alone it is no device ([DeviceMerger]).
     */
    private fun samsungHosts(): Set<String> = buildSet {
        for (s in mdns.services()) {
            val maker = AirPlayTxt.parse(s)?.manufacturer ?: CastTxt.parse(s)?.model
            if (maker?.contains("samsung", ignoreCase = true) == true) s.ipv4.firstOrNull()?.let { add(it) }
        }
    }.filter { it.isIpv4() }.toSet()

    /** Samsung TVs to read the REST answer of now (each one again after [Config.samsungRefreshMs]). */
    fun samsungProbes(): List<String> {
        val now = clock()
        return samsungHosts().filter { ip ->
            val due = samsungAttempts[ip]?.let { now - it >= config.samsungRefreshMs } ?: true
            if (due) samsungAttempts[ip] = now
            due
        }.sorted()
    }

    fun onSamsungInfo(ip: String, json: String) {
        val info = SamsungRest.parse(json) ?: return
        samsung[ip] = Timed(info, clock())
    }

    /** No answer: the last one keeps describing the TV until it is too old ([Config.samsungInfoTtlMs]). */
    fun onSamsungFailed(ip: String) {
        samsungAttempts[ip] = clock()
    }

    // AirPlay on a screen another protocol found.

    /** IPv4 addresses that have an `_airplay` or `_raop` service now. */
    private fun mdnsAirPlayHosts(): Set<String> =
        mdns.services().filter { it.type == Mdns.AirPlay || it.type == Mdns.Raop }.flatMap { it.ipv4 }.toSet()

    /**
     * Screens found by Google Cast whose AirPlay is not heard (yet). A TV that has both (a Philips, Sony or TCL
     * Google TV with AirPlay 2) may run its AirPlay receiver as an Android app, whose platform responder multicasts its
     * answers instead of replying to our queries (discovery.md, skeptic review #8): if those multicasts never reach
     * the phone, the TV's AirPlay would stay unseen. So it is asked directly: a unicast mDNS query to `ip:5353`
     * (RFC 6762 §5.5) and `GET /info` on 7000 (discovery.md §7 #1 and #4). Each address is probed once it has been
     * seen for [Config.airplayProbeDelayMs] (time for the browse answers to come), then every
     * [Config.airplayProbeMs] while no `_airplay` service is heard for it.
     */
    fun airplayProbes(): List<String> {
        val now = clock()
        val candidates = buildSet {
            for (s in mdns.services()) if (s.type == Mdns.GoogleCast && CastTxt.parse(s)?.toSighting() != null) addAll(s.ipv4)
        }.filter { it.isIpv4() && it != gatewayIp }.toSet()
        airplaySeen.keys.retainAll(candidates)
        val heard = mdnsAirPlayHosts()
        return candidates.filter { ip ->
            val seen = airplaySeen.getOrPut(ip) { now }
            if (ip in heard || now - seen < config.airplayProbeDelayMs) return@filter false
            val due = airplayAttempts[ip]?.let { now - it >= config.airplayProbeMs } ?: true
            if (due) airplayAttempts[ip] = now
            due
        }.sorted()
    }

    /** The unicast mDNS questions of an AirPlay probe: PTR `_airplay` and `_raop`, no known answers. */
    fun airplayProbeQueries(id: Int = 0): List<ByteArray> = Mdns.query(listOf(Mdns.AirPlay, Mdns.Raop), unicastResponse = true, id = id)

    /** The body of `GET http://[ip]:7000/info`. */
    fun onAirPlayInfo(ip: String, body: ByteArray) = onAirPlayInfoDecoded(ip, Plist.decodeOrNull(body))

    /** The same with the body already decoded ([Plist.decodeOrNull]; the runner decodes outside its lock). */
    fun onAirPlayInfoDecoded(ip: String, plist: Any?) {
        val info = AirPlayTxt.fromInfo(ip, plist) ?: return
        airplayInfo[ip] = Timed(info, clock())
    }

    /** No answer: the last one keeps describing the receiver until it is too old ([Config.airplayInfoTtlMs]). */
    fun onAirPlayInfoFailed(ip: String) {
        airplayAttempts[ip] = clock()
    }

    // Cast and Miracast.

    fun onCastStatus(castId: String, status: CastReceiverStatus) {
        castStatus[castId.lowercase(Locale.ROOT)] = Timed(status, clock())
    }

    /**
     * A Wi-Fi Direct peer list (each `requestPeers`), received at [at] (now by default; earlier when a new run is
     * handed the peers an earlier one received). Each peer's state is the latest one; a peer missing from a list
     * stays [Config.miracastTtlMs] after the last list that held it, so that the first, still empty, list of a new
     * scan never empties the screen for a moment.
     */
    fun onMiracastPeers(list: List<MiracastPeer>, at: Long = clock()) {
        for (p in list) {
            val key = p.deviceAddress.lowercase(Locale.ROOT)
            val old = peers[key]
            if (old == null || old.at <= at) peers[key] = Timed(p, at)
        }
    }

    // Miracast TVs on the LAN: SSDP (Roku, LG webOS, Panasonic).

    /** The datagrams of one SSDP search round ([Ssdp.searches]). */
    fun ssdpSearches(): List<ByteArray> = Ssdp.searches()

    private fun note(device: String, taken: Boolean, detail: String) {
        if (notes.size < MAX_NOTES) notes += LanTvNote(device, taken, detail)
    }

    /** What happened since the last call (taken, refused, joined by name), for the technical journal. */
    fun drainNotes(): List<LanTvNote> = notes.toList().also { notes.clear() }

    /**
     * A datagram that came to the SSDP search socket from [from] (an IPv4 address of the Wi-Fi's link: LanSockets).
     * The gateway is never a TV (the box that routes the network: DeviceMerger never joins it by address either).
     */
    fun onSsdp(data: ByteArray, length: Int, from: String) {
        if (from == gatewayIp) { note("SSDP", false, "reply from the gateway, left out"); return }
        val read = Ssdp.read(data, length, from)
        val reply = read.reply
        if (reply == null) { note("SSDP", false, read.why); return }
        val key = "${reply.target.name}:${reply.ip}"
        if (key !in ssdp && ssdp.size >= MAX_TVS) { note("SSDP", false, "too many TVs, ${reply.target.name} left out"); return }
        if (key !in ssdp) note(TvPlatforms.fallbackModel(reply.target.platform), true, read.why)
        ssdp[key] = Timed(reply, clock())
    }

    /** The descriptions to GET now: key and URL ([TvPlatforms.describeUrl]), each again after a while. */
    fun tvDescribes(): List<Pair<String, String>> {
        val now = clock()
        return ssdp.filter { (key, t) ->
            if (now - t.at > config.ssdpTtlMs) return@filter false
            val known = tvInfo[key]?.let { now - it.at < config.tvDescribeMs } == true
            val due = tvAttempts[key]?.let { now - it >= config.tvDescribeRetryMs } ?: true
            if (!known && due) { tvAttempts[key] = now; true } else false
        }.map { (key, t) -> key to TvPlatforms.describeUrl(t.value) }.sortedBy { it.first }
    }

    /** The body fetched for [key] ([tvDescribes]), null when the GET failed. */
    fun onTvDescription(key: String, body: String?) {
        val reply = ssdp[key]?.value ?: return
        val family = TvPlatforms.fallbackModel(reply.target.platform)
        val info = body?.let { TvPlatforms.parse(reply.target, it) }
        when {
            body == null -> note(family, false, "description not read: the TV stays listed under its family's name")
            info == null -> note(family, false, "description unreadable or another maker's: the TV stays listed under its family's name")
            else -> {
                tvInfo[key] = Timed(info, clock())
                note(info.name ?: family, true, buildString {
                    append("description read")
                    info.model?.let { append(", model ").append(it) }
                    info.manufacturer?.let { append(", maker ").append(it) }
                    append(if (info.macs.isEmpty()) ", no MAC" else ", MAC given")
                    if (info.power != Power.Unknown) append(", power ").append(info.power.name)
                })
            }
        }
    }

    // Results.

    /** Drops what expired. */
    fun tick(): List<ServiceEvent> {
        val now = clock()
        samsung.values.removeAll { now - it.at > config.samsungInfoTtlMs }
        airplayInfo.values.removeAll { now - it.at > config.airplayInfoTtlMs }
        ssdp.values.removeAll { now - it.at > config.ssdpTtlMs }
        tvInfo.keys.retainAll(ssdp.keys)
        tvAttempts.keys.retainAll(ssdp.keys)
        return mdns.tick()
    }

    private fun <T> Timed<T>?.fresh(now: Long): T? = this?.takeIf { now - it.at <= config.signalMaxAgeMs }?.value

    /** Every sighting known now, before merging. */
    fun sightings(): List<Sighting> {
        val now = clock()
        val out = ArrayList<Sighting>()
        for (s in mdns.services()) {
            CastTxt.parse(s)?.toSighting()?.let { x ->
                val st = castStatus[x.key].fresh(now)
                out += if (st == null) x else x.copy(
                    power = when (st.standBy) { true -> Power.Standby; false -> Power.On; null -> Power.Unknown },
                    // RECEIVER_STATUS is read after the TXT: it wins.
                    activity = if (st.appRunning) Activity.Busy else Activity.Idle,
                    activityText = if (st.appRunning) st.appName ?: x.activityText else null,
                )
            }
            AirPlayTxt.parse(s)?.let { out += it.toSighting() }
            if (s.type == Mdns.FireTv) {
                val read = TvPlatforms.fireTv(s)
                read.sighting?.let { out += it }
                note(read.sighting?.name ?: "Fire TV", read.sighting != null, read.why)
            }
        }
        for ((key, t) in ssdp) if (now - t.at <= config.ssdpTtlMs) {
            out += TvPlatforms.sighting(t.value, tvInfo[key]?.takeIf { now - it.at <= config.tvDescribeMs * 2 }?.value)
        }
        // `GET /info` only stands in for an AirPlay the TV's mDNS does not show.
        val heard = mdnsAirPlayHosts()
        for ((ip, t) in airplayInfo) if (now - t.at <= config.airplayInfoTtlMs && ip !in heard) out += t.value.toSighting()
        for ((ip, t) in samsung) if (now - t.at <= config.samsungInfoTtlMs) {
            val x = t.value.toSighting(ip)
            out += if (now - t.at <= config.signalMaxAgeMs) x else x.copy(power = Power.Unknown)
        }
        peers.values.removeAll { now - it.at > config.miracastTtlMs }
        for (p in peers.values) {
            val fresh = now - p.at <= config.signalMaxAgeMs
            Miracast.toSighting(p.value)?.let {
                out += if (fresh) it else it.copy(power = Power.Unknown, activity = Activity.Unknown)
            }
        }
        return out
    }

    /** The devices, one per physical screen, unordered (rank them with [DeviceRanker]). */
    fun devices(): List<Device> {
        val merges = ArrayList<String>()
        val list = DeviceMerger.merge(sightings(), gatewayIp, merges)
        for (m in merges) note("Wi-Fi Direct", m.startsWith("name match:"), m)
        return list
    }

    private companion object {
        /** TVs kept from SSDP, and notes kept between two drains: more is noise, or someone flooding the network. */
        const val MAX_TVS = 32
        const val MAX_NOTES = 200
    }
}
