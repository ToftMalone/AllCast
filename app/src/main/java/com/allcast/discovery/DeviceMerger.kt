package com.allcast.discovery

import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.Protocol

/**
 * Turns sightings from every source into devices, one per physical screen (docs/research/discovery.md §6.2).
 * Deterministic: the same sightings give the same devices, whatever their order.
 *
 * Merge keys, strongest first:
 * 1. a MAC address a protocol publishes (Samsung `wifiMac`, AirPlay `deviceid`, the hex of a `_raop` name), unless the
 *    two sightings' IPv4 addresses are known and have none in common: a MAC is only what a TXT record says, and anyone
 *    on the network can publish another device's (two cards then, never one card pointing at the copy);
 * 2. an IPv4 address, except the gateway's ([gatewayIp]: the box that routes the network is never merged by address);
 * neither key joins two groups in which one source sees the device at two different addresses;
 * 3. for a Wi-Fi Direct peer (which has no IP address), only a confident link to one device: its P2P address equal to
 *    a MAC of the device, or that MAC with the locally-administered bit (0x02 of the first octet) flipped; or, when the
 *    names also match ([Names.normalize]), the same address but for the last octet 1 or 2 apart. A peer that
 *    could join several devices joins none.
 * 4. for a Wi-Fi Direct peer still unjoined, and only towards a Miracast TV known from its own LAN announcement
 *    (a Roku, a Fire TV, an LG or Panasonic TV: [Sighting.platform]): the same name ([Names.normalize]), when exactly
 *    one such TV and exactly one peer carry it. Each such match, made or refused, is a note ([merge]'s `notes`) for
 *    the technical journal.
 * Otherwise names alone never merge: two TVs both called « Salon » stay two cards. Cast groups never get here ([CastInfo]
 * drops them). A group of sightings with no protocol Allcast casts with (a Samsung REST answer alone) is no device.
 *
 * Per device:
 * - id: `cast:<id>`, else `mac:<lowest MAC>`, else `ip:<lowest IPv4>`, else `airplay:<instance>`,
 *   else `p2p:<address>`. Cast's id comes first because a Cast receiver publishes no MAC: a Google TV that also does
 *   AirPlay would otherwise be `cast:…` before its AirPlay records arrive, `mac:…` while they last, and `cast:…` again
 *   once they expire, and the screens that hold it by id (the device page, the selection) would lose it;
 * - name: Cast `fn`, else Samsung's name, else the AirPlay name, else the RAOP one, else the
 *   P2P name (in [Source] order), `[TV] ` removed;
 * - kind, model: the first known in the order Samsung, Cast, AirPlay, RAOP, the TV's own LAN announcement (Roku,
 *   Fire TV, LG, Panasonic), Wi-Fi Direct; manufacturer: AirPlay, RAOP, Samsung, then that announcement;
 * - platform: the first [Sighting.platform] (in [Source] order);
 * - one endpoint per protocol, listed in [Device.Ranking.Display] order: AirPlay and RAOP of one receiver make one
 *   AirPlay endpoint (the `_airplay` one's address), capabilities joined;
 * - state: [state].
 */
object DeviceMerger {
    /** [notes]: where the name matches of rule 4 are written, made or refused (null: nowhere). */
    fun merge(sightings: List<Sighting>, gatewayIp: String? = null, notes: MutableList<String>? = null): List<Device> {
        val s = sightings.sortedWith(compareBy({ it.source }, { it.key }))
        val uf = UnionFind(s.size)
        // Per group (by its root): the address each source sees it at. One source never sees one screen at two
        // addresses: two groups that disagree on one are two devices, whatever MAC or address joins them (an instance
        // announcing a TV's address next to its own, a MAC copied from a TXT record).
        val hosts = Array(s.size) { mapOf(s[it].source to s[it].host) }
        fun join(a: Int, b: Int) {
            val ra = uf.find(a)
            val rb = uf.find(b)
            if (ra == rb) return
            val ha = hosts[ra]
            val hb = hosts[rb]
            if (ha.any { (source, host) -> hb[source].let { it != null && it != host } }) return
            uf.union(ra, rb)
            hosts[uf.find(ra)] = ha + hb
        }

        val byMac = HashMap<String, MutableList<Int>>()
        val byIp = HashMap<String, MutableList<Int>>()
        s.forEachIndexed { i, x ->
            if (x.source == Source.Miracast) return@forEachIndexed
            for (m in x.macs) {
                val same = byMac.getOrPut(m) { ArrayList() }
                for (j in same) if (!disjoint(s[j].ipv4, x.ipv4)) join(j, i)
                same += i
            }
            for (ip in x.ipv4) {
                if (ip == gatewayIp) continue
                val same = byIp.getOrPut(ip) { ArrayList() }
                for (j in same) join(j, i)
                same += i
            }
        }

        // Wi-Fi Direct peers: against the groups formed so far by the LAN sightings.
        val lanGroups = s.indices.filter { s[it].source != Source.Miracast }.groupBy { uf.find(it) }
        s.forEachIndexed { i, peer ->
            val p2p = peer.p2pAddress ?: return@forEachIndexed
            val peerName = Names.normalize(peer.name)
            fun matches(members: List<Int>, close: Boolean): Boolean {
                val macs = members.flatMap { s[it].macs }
                return if (!close) macs.any { Macs.sameOrLocal(p2p, it) }
                else peerName.isNotEmpty() && macs.any { Macs.nearby(p2p, it) } &&
                    members.any { Names.normalize(s[it].name) == peerName }
            }
            val sure = lanGroups.filter { (_, m) -> matches(m, close = false) }.keys
            val target = when {
                sure.size == 1 -> sure.first()
                sure.isEmpty() -> lanGroups.filter { (_, m) -> matches(m, close = true) }.keys.singleOrNull()
                else -> null
            }
            if (target != null) uf.union(target, i)
        }

        // Rule 4: a peer still alone, towards a TV found by its own LAN announcement, by its name only when both
        // sides hold exactly one candidate (two TVs or two peers with that name: no guess), one peer per TV.
        // Every group of LAN sightings now (a Wi-Fi Direct peer joined to one included), by its root.
        val groups = s.indices.groupBy { uf.find(it) }.filterValues { m -> m.any { s[it].source != Source.Miracast } }
        val platformTvs = groups.filterValues { m -> m.any { s[it].platform != null } && m.none { s[it].source == Source.Miracast } }
        if (platformTvs.isNotEmpty()) {
            val alone = s.indices.filter { i -> s[i].p2pAddress != null && groups[uf.find(i)] == null }
            val peersByName = alone.groupBy { Names.normalize(s[it].name) }.filterKeys { it.isNotEmpty() }
            val joined = HashSet<Int>()
            for ((name, peers) in peersByName.toSortedMap()) {
                val named = groups.filterValues { m -> m.any { s[it].source != Source.Miracast && Names.normalize(s[it].name) == name } }.keys
                if (named.none { it in platformTvs }) continue
                val shown = s[peers.first()].name
                if (named.size == 1 && peers.size == 1 && joined.add(named.first())) {
                    uf.union(named.first(), peers.first())
                    notes?.add("name match: Wi-Fi Direct peer \"$shown\" joined the ${platformOf(platformTvs.getValue(named.first()).map { s[it] })} TV of that name")
                } else {
                    notes?.add("name match refused for \"$shown\": ${named.size} device(s) on the LAN and ${peers.size} Wi-Fi Direct peer(s) carry it")
                }
            }
        }

        return s.indices.groupBy { uf.find(it) }.values
            .map { members -> members.map { s[it] } }
            .filter { group -> group.any { it.protocol != null } }
            .map(::device)
            .sortedBy { it.id }
    }

    private fun device(group: List<Sighting>): Device {
        val bySource = group.sortedBy { it.source }
        val macs = group.flatMap { it.macs }.toSortedSet()
        val ipv4 = group.flatMap { it.ipv4 }.toSortedSet()
        val id = group.filter { it.source == Source.GoogleCast }.minOfOrNull { it.key }?.let { "cast:$it" }
            ?: macs.firstOrNull()?.let { "mac:$it" }
            ?: ipv4.firstOrNull()?.let { "ip:$it" }
            ?: group.filter { it.source == Source.AirPlay || it.source == Source.Raop }.minOfOrNull { it.key }
            ?: group.firstNotNullOfOrNull { it.p2pAddress }?.let { "p2p:$it" }
            ?: "key:${group.minOf { it.key }}"
        val trait = listOf(
            Source.Samsung, Source.GoogleCast, Source.AirPlay, Source.Raop,
            Source.Roku, Source.FireTv, Source.WebOs, Source.Panasonic, Source.Miracast,
        )
            .flatMap { src -> group.filter { it.source == src } }
        val name = bySource.firstNotNullOfOrNull { it.name }
            ?: trait.firstNotNullOfOrNull { it.model }
            ?: ipv4.firstOrNull() ?: ""
        val endpoints = group.filter { it.protocol != null }.groupBy { it.protocol!! }
            .map { (protocol, xs) -> endpoint(protocol, xs.sortedBy { it.source }) }
            .sortedBy { Device.Ranking.Display.indexOf(it.protocol).let { i -> if (i < 0) Int.MAX_VALUE else i } }
        val state = state(group)
        return Device(
            id = id,
            name = name,
            kind = trait.map { it.kind }.firstOrNull { it != DeviceKind.Unknown } ?: DeviceKind.Unknown,
            endpoints = endpoints,
            state = state,
            activity = if (state == DeviceState.Busy) bySource.firstNotNullOfOrNull { it.activityText } else null,
            model = trait.firstNotNullOfOrNull { it.model },
            manufacturer = listOf(Source.AirPlay, Source.Raop, Source.Samsung, Source.Roku, Source.FireTv, Source.WebOs, Source.Panasonic)
                .flatMap { src -> group.filter { it.source == src } }.firstNotNullOfOrNull { it.manufacturer },
            macs = macs,
            platform = bySource.firstNotNullOfOrNull { it.platform },
        )
    }

    private fun platformOf(group: List<Sighting>) = group.firstNotNullOfOrNull { it.platform }?.name ?: "?"

    /** Both sets known and nothing in common. */
    private fun disjoint(a: Set<String>, b: Set<String>) = a.isNotEmpty() && b.isNotEmpty() && a.none { it in b }

    /**
     * One endpoint from the sightings of one protocol, the first source (in [Source] order) giving the address: of its
     * sightings (all at one address, see [merge]), the strictest ([strictness]), so that a weaker copy (no PIN, no
     * pairing) never decides how Allcast connects. Its attributes win over the others'.
     */
    private fun endpoint(protocol: Protocol, xs: List<Sighting>): Endpoint {
        val first = xs.first().source
        val main = xs.filter { it.source == first }.sortedByDescending(::strictness).first()
        val ordered = listOf(main) + (xs - main)
        return Endpoint(
            protocol = protocol,
            host = main.host,
            port = main.port,
            capabilities = xs.flatMap { it.capabilities }.toSet(),
            needsPin = xs.any { it.needsPin },
            attributes = ordered.reversed().fold(emptyMap()) { acc, x -> acc + x.attributes },
            busy = xs.any { it.activity == Activity.Busy },
        )
    }

    /** How much a sighting asks of Allcast: a PIN, then AirPlay's HAP pairing (features bit 38, 43, 46 or 48). */
    private fun strictness(x: Sighting): Int {
        val features = x.attributes["features"]?.removePrefix("0x")
            ?.let { runCatching { java.lang.Long.parseUnsignedLong(it, 16) }.getOrNull() } ?: 0L
        val hap = listOf(38, 43, 46, 48).any { features and (1L shl it) != 0L }
        return (if (x.needsPin) 2 else 0) + (if (hap) 1 else 0)
    }

    /**
     * The device's state from its sightings (the rules of [DeviceState]): any busy → Busy; else a standby power signal
     * with no "on" power signal → Standby; else an idle activity or an "on" power signal → Idle; else Unknown. Activity
     * that says idle does not contradict standby: a Cast dongle reports `st=0` while the TV behind it is off.
     */
    fun state(group: List<Sighting>): DeviceState = when {
        group.any { it.activity == Activity.Busy } -> DeviceState.Busy
        group.any { it.power == Power.Standby } && group.none { it.power == Power.On } -> DeviceState.Standby
        group.any { it.activity == Activity.Idle || it.power == Power.On } -> DeviceState.Idle
        else -> DeviceState.Unknown
    }

    private class UnionFind(n: Int) {
        private val parent = IntArray(n) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != r) { val n = parent[c]; parent[c] = r; c = n }
            return r
        }

        /** Joins two groups; the lower index stays the root, so the result does not depend on call order. */
        fun union(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) if (ra < rb) parent[rb] = ra else parent[ra] = rb
        }
    }
}
