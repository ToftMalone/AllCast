package com.allcast.discovery

import com.allcast.model.Device
import com.allcast.protocol.airplay.Plist
import java.util.Locale

/**
 * Everything discovery knows, fed by the Android layer and turned into devices. It owns no socket, thread or timer:
 * the caller hands it what arrives (mDNS datagrams, SSDP datagrams, fetched descriptions, SOAP and REST answers, Wi-Fi
 * Direct peers), asks it what to send or fetch next, calls [tick] about once a second, and reads [devices]. Not
 * thread-safe: call it from one thread (or under one lock). Nothing is kept beyond the current network: [reset] on a
 * network change, and nothing is ever written anywhere.
 *
 * The caller's loop, while the device list is visible:
 * - mDNS: send [mdnsQueries] at 0, 1, 3, 7, 15… s, and [mdnsFollowUps] every second (`missing` after a burst of
 *   answers or a change); pass every
 *   datagram to [onMdnsPacket] (`legacyUnicast` true for those received on the ephemeral-port query socket);
 * - SSDP: send [Ssdp.mSearch] for each of [Ssdp.SearchTargets] 2–3 times; pass every datagram to [onSsdpPacket]; GET
 *   each URL of [descriptionsToFetch] and pass the body to [onUpnpDescription] (or call [onUpnpDescriptionFailed]);
 * - DLNA state: for each of [transportInfoTargets], POST [Upnp.getTransportInfo] and pass the reply to
 *   [onTransportInfo];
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
        /** Age after which a polled state signal (DLNA transport, Samsung power, Cast status, Miracast session) no longer counts. */
        val signalMaxAgeMs: Long = 60_000,
        /** Interval between two REST reads of one Samsung TV. */
        val samsungRefreshMs: Long = 10_000,
        /** How long a Samsung REST answer describes the TV after it was read. */
        val samsungInfoTtlMs: Long = 120_000,
        /** Delay before fetching again a description that failed or never came. */
        val descriptionRetryMs: Long = 30_000,
        /** How long the peers of the last Wi-Fi Direct scan stay listed. */
        val miracastTtlMs: Long = 300_000,
        /** SSDP max-age assumed when a device gives none (UDA's recommended minimum). */
        val defaultSsdpMaxAgeS: Int = 1800,
        /** How long a screen found by Cast or DLNA must have been seen before its AirPlay is probed. */
        val airplayProbeDelayMs: Long = 3_000,
        /** Interval between two AirPlay probes of one address. */
        val airplayProbeMs: Long = 30_000,
        /** How long a `GET /info` answer describes the receiver after it was read. */
        val airplayInfoTtlMs: Long = 120_000,
    )

    data class TransportTarget(val udn: String, val controlUrl: String, val serviceType: String)

    private class SsdpEntry(var location: String, var host: String, var expiresAt: Long, var bootId: Long?, var renderer: Boolean, var samsung: Boolean)

    private class DescriptionState(var description: UpnpDescription? = null, var requestedAt: Long? = null)

    private class Timed<T>(val value: T, val at: Long)

    private var mdns = MdnsCache(Mdns.ServiceTypes, clock)
    private val ssdp = LinkedHashMap<String, SsdpEntry>()
    private val descriptions = HashMap<String, DescriptionState>()
    private val transport = HashMap<String, Timed<TransportState>>()
    private val samsung = HashMap<String, Timed<SamsungInfo>>()
    private val samsungAttempts = HashMap<String, Long>()
    private val castStatus = HashMap<String, Timed<CastReceiverStatus>>()
    private var peers: Timed<List<MiracastPeer>>? = null
    private val airplayInfo = HashMap<String, Timed<AirPlayInfo>>()
    private val airplaySeen = HashMap<String, Long>()
    private val airplayAttempts = HashMap<String, Long>()

    /** Forgets everything (the phone changed networks). */
    fun reset() {
        mdns = MdnsCache(Mdns.ServiceTypes, clock)
        ssdp.clear(); descriptions.clear(); transport.clear(); samsung.clear(); samsungAttempts.clear(); castStatus.clear()
        peers = null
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

    fun mdnsServices(): List<MdnsService> = mdns.services()

    // SSDP and UPnP.

    /** A datagram received on an SSDP socket, from [sourceIp]. */
    fun onSsdpPacket(text: String, sourceIp: String) {
        val m = Ssdp.parse(text) ?: return
        val now = clock()
        val key = m.udn?.lowercase(Locale.ROOT) ?: m.location ?: return
        when (m.kind) {
            SsdpMessage.Kind.Search -> return
            SsdpMessage.Kind.ByeBye -> {
                ssdp.remove(key)
                return
            }
            else -> Unit
        }
        val location = m.location ?: return
        val expires = now + (m.maxAgeSeconds ?: config.defaultSsdpMaxAgeS) * 1000L
        val e = ssdp[key]
        if (e == null) {
            ssdp[key] = SsdpEntry(location, sourceIp, expires, m.bootId, Ssdp.isRendererTarget(m.target), m.looksSamsung)
            return
        }
        if (e.location != location || (m.bootId != null && e.bootId != null && m.bootId != e.bootId)) {
            descriptions.remove(e.location)
            descriptions.remove(location)
        }
        e.location = location
        e.host = sourceIp
        e.expiresAt = maxOf(e.expiresAt, expires)
        e.bootId = m.bootId ?: e.bootId
        e.renderer = e.renderer || Ssdp.isRendererTarget(m.target)
        e.samsung = e.samsung || m.looksSamsung
    }

    private fun liveSsdp(now: Long) = ssdp.values.filter { it.expiresAt > now }

    /** Description URLs to GET now (each one returned again only after [Config.descriptionRetryMs] without an answer). */
    fun descriptionsToFetch(): List<String> {
        val now = clock()
        return liveSsdp(now).filter { it.renderer }.map { it.location }.distinct().filter { loc ->
            val d = descriptions.getOrPut(loc) { DescriptionState() }
            val due = d.description == null && (d.requestedAt?.let { now - it >= config.descriptionRetryMs } ?: true)
            if (due) d.requestedAt = now
            due
        }
    }

    fun onUpnpDescription(location: String, xml: String) {
        val parsed = Upnp.parseDescription(xml, location)
        descriptions.getOrPut(location) { DescriptionState() }.apply {
            description = parsed
            if (parsed == null) requestedAt = clock()
        }
    }

    fun onUpnpDescriptionFailed(location: String) {
        descriptions.getOrPut(location) { DescriptionState() }.requestedAt = clock()
    }

    private fun liveDescriptions(now: Long): List<UpnpDescription> =
        liveSsdp(now).filter { it.renderer }.mapNotNull { descriptions[it.location]?.description }.distinctBy { it.location }

    /** The renderers whose `GetTransportInfo` tells whether another controller uses them. */
    fun transportInfoTargets(): List<TransportTarget> = liveDescriptions(clock()).flatMap { d ->
        d.renderers.mapNotNull { r ->
            val av = r.avTransport ?: return@mapNotNull null
            TransportTarget(r.udn ?: return@mapNotNull null, av.controlUrl ?: return@mapNotNull null, av.serviceType)
        }
    }.distinctBy { it.udn.lowercase(Locale.ROOT) }

    /** The reply to `GetTransportInfo` sent to the renderer [udn]. */
    fun onTransportInfo(udn: String, xml: String) {
        val state = Upnp.parseTransportInfo(xml)
        if (state == null) transport.remove(udn.lowercase(Locale.ROOT))
        else transport[udn.lowercase(Locale.ROOT)] = Timed(state, clock())
    }

    // Samsung.

    /** Addresses where something says « Samsung »: SSDP, a UPnP description, AirPlay's `manufacturer`, Cast's model. */
    private fun samsungHosts(now: Long): Set<String> = buildSet {
        liveSsdp(now).filter { it.samsung }.forEach { add(it.host) }
        liveDescriptions(now).filter { d -> d.root.all().any { it.manufacturer?.contains("samsung", true) == true } }.forEach { add(it.host) }
        for (s in mdns.services()) {
            val maker = AirPlayTxt.parse(s)?.manufacturer ?: CastTxt.parse(s)?.model
            if (maker?.contains("samsung", ignoreCase = true) == true) s.ipv4.firstOrNull()?.let { add(it) }
        }
    }.filter { it.isIpv4() }.toSet()

    /** Samsung TVs to read the REST answer of now (each one again after [Config.samsungRefreshMs]). */
    fun samsungProbes(): List<String> {
        val now = clock()
        return samsungHosts(now).filter { ip ->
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
     * Screens found by Google Cast or DLNA whose AirPlay is not heard (yet). A TV that has both (a Philips, Sony or TCL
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
            liveDescriptions(now).filter { it.renderers.isNotEmpty() }.forEach { add(it.host) }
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
     * The peers of the latest Wi-Fi Direct scan, all of them (the list replaces the previous one), received at [at]
     * (now by default; earlier when a new run is handed the peers an earlier one received).
     */
    fun onMiracastPeers(list: List<MiracastPeer>, at: Long = clock()) {
        peers = Timed(list, at)
    }

    // Results.

    /** Drops what expired. */
    fun tick(): List<ServiceEvent> {
        val now = clock()
        ssdp.values.removeAll { it.expiresAt <= now }
        val liveLocations = ssdp.values.map { it.location }.toSet()
        descriptions.keys.retainAll(liveLocations)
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
        val renderers = HashSet<String>()
        for (d in liveDescriptions(now)) for (r in d.renderers) {
            val key = r.udn?.lowercase(Locale.ROOT) ?: d.location
            if (!renderers.add(key)) continue
            out += Upnp.toSighting(d, r, transport[key].fresh(now))
        }
        for ((ip, t) in samsung) if (now - t.at <= config.samsungInfoTtlMs) {
            val x = t.value.toSighting(ip)
            out += if (now - t.at <= config.signalMaxAgeMs) x else x.copy(power = Power.Unknown)
        }
        peers?.takeIf { now - it.at <= config.miracastTtlMs }?.let { p ->
            val fresh = now - p.at <= config.signalMaxAgeMs
            for (peer in p.value) Miracast.toSighting(peer)?.let {
                out += if (fresh) it else it.copy(power = Power.Unknown, activity = Activity.Unknown)
            }
        }
        return out
    }

    /** The devices, one per physical screen, unordered (rank them with [DeviceRanker]). */
    fun devices(): List<Device> = DeviceMerger.merge(sightings(), gatewayIp)
}
