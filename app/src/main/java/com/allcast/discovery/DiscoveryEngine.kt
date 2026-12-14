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
 * - Wi-Fi Direct: [onMiracastPeers] with the peers of each `requestPeers`.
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
    )

    private class Timed<T>(val value: T, val at: Long)

    private var mdns = MdnsCache(Mdns.ServiceTypes, clock)
    private val samsung = HashMap<String, Timed<SamsungInfo>>()
    private val samsungAttempts = HashMap<String, Long>()
    /** Samsung TVs read more often for a while (a wake was sent): IP → (until, interval), by [clock]. */
    private val samsungFast = HashMap<String, Pair<Long, Long>>()
    private val castStatus = HashMap<String, Timed<CastReceiverStatus>>()
    /** Wi-Fi Direct peers by P2P address (lower case), each with the time of the last list that held it. */
    private val peers = LinkedHashMap<String, Timed<MiracastPeer>>()
    private val airplayInfo = HashMap<String, Timed<AirPlayInfo>>()
    private val airplaySeen = HashMap<String, Long>()
    private val airplayAttempts = HashMap<String, Long>()

    /** Forgets everything (the phone changed networks). */
    fun reset() {
        mdns = MdnsCache(Mdns.ServiceTypes, clock)
        samsung.clear(); samsungAttempts.clear(); samsungFast.clear(); castStatus.clear()
        peers.clear()
        airplayInfo.clear(); airplaySeen.clear(); airplayAttempts.clear()
    }

    // mDNS.

    /** A datagram received from an mDNS responder. Returns what changed for the services (empty for junk). */
    fun onMdnsPacket(data: ByteArray, length: Int = data.size, legacyUnicast: Boolean = false): List<ServiceEvent> {
        val m = DnsCodec.parse(data, length) ?: return emptyList()
        return mdns.ingest(m, legacyUnicast)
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

    /**
     * Samsung TVs to read the REST answer of now: each one again after [Config.samsungRefreshMs], or after the
     * interval of [hurrySamsung] while it lasts (then even an address whose mDNS went quiet).
     */
    fun samsungProbes(): List<String> {
        val now = clock()
        samsungFast.values.removeAll { now >= it.first }
        return (samsungHosts() + samsungFast.keys).filter { ip ->
            val every = samsungFast[ip]?.second ?: config.samsungRefreshMs
            val due = samsungAttempts[ip]?.let { now - it >= every } ?: true
            if (due) samsungAttempts[ip] = now
            due
        }.sorted()
    }

    /**
     * A wake was sent to the Samsung TV at [ip]: read its REST answer now, then every [everyMs] until [until] (by
     * [clock]), so that its power state is seen as soon as it changes. In memory, for this run only.
     */
    fun hurrySamsung(ip: String, until: Long, everyMs: Long = 2_000) {
        if (!ip.isIpv4()) return
        samsungFast[ip] = until to everyMs
        samsungAttempts.remove(ip)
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
    fun onAirPlayInfo(ip: String, body: ByteArray) {
        val plist = Plist.decodeOrNull(body)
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

    // Results.

    /** Drops what expired. */
    fun tick(): List<ServiceEvent> {
        val now = clock()
        samsung.values.removeAll { now - it.at > config.samsungInfoTtlMs }
        airplayInfo.values.removeAll { now - it.at > config.airplayInfoTtlMs }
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
    fun devices(): List<Device> = DeviceMerger.merge(sightings(), gatewayIp)
}
