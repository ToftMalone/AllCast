package com.allcast.discovery

import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.WakeSource
import com.allcast.model.WakeTarget

/**
 * Turns sightings from every source into devices, one per physical screen (docs/research/discovery.md §6.2).
 * Deterministic: the same sightings give the same devices, whatever their order.
 *
 * Merge keys, strongest first:
 * 1. a MAC address a protocol publishes (Samsung `wifiMac`, AirPlay `deviceid`, the hex of a `_raop` name);
 * 2. an IPv4 address, except the gateway's ([gatewayIp]: the box that routes the network is never merged by address);
 * 3. for a Wi-Fi Direct peer (which has no IP address), only a confident link to one device: its P2P address equal to
 *    a MAC of the device, or that MAC with the locally-administered bit (0x02 of the first octet) flipped; or, when the
 *    names also match ([Names.normalize]), the same address but for the last octet 1 or 2 apart. A peer that
 *    could join several devices joins none.
 * Names alone never merge: two TVs both called « Salon » stay two cards. Cast groups never get here ([CastInfo]
 * drops them). A group of sightings with no protocol Allcast casts with (a Samsung REST answer alone) is no device.
 *
 * Per device:
 * - id: `cast:<id>`, else `mac:<lowest MAC>`, else `ip:<lowest IPv4>`, else `airplay:<instance>`,
 *   else `p2p:<address>`. Cast's id comes first because a Cast receiver publishes no MAC: a Google TV that also does
 *   AirPlay would otherwise be `cast:…` before its AirPlay records arrive, `mac:…` while they last, and `cast:…` again
 *   once they expire, and the screens that hold it by id (the device page, the selection) would lose it;
 * - name: Cast `fn`, else Samsung's name, else the AirPlay name, else the RAOP one, else the
 *   P2P name (in [Source] order), `[TV] ` removed;
 * - kind, model: the first known in the order Samsung, Cast, AirPlay, RAOP, Wi-Fi Direct; manufacturer: AirPlay,
 *   RAOP, Samsung;
 * - one endpoint per protocol, listed in [Device.Ranking.Display] order: AirPlay and RAOP of one receiver make one
 *   AirPlay endpoint (the `_airplay` one's address), capabilities joined;
 * - state: [state];
 * - wake: [wake].
 */
object DeviceMerger {
    fun merge(sightings: List<Sighting>, gatewayIp: String? = null): List<Device> {
        val s = sightings.sortedWith(compareBy({ it.source }, { it.key }))
        val uf = UnionFind(s.size)

        val byMac = HashMap<String, Int>()
        val byIp = HashMap<String, Int>()
        s.forEachIndexed { i, x ->
            if (x.source == Source.Miracast) return@forEachIndexed
            for (m in x.macs) byMac.putIfAbsent(m, i)?.let { uf.union(it, i) }
            for (ip in x.ipv4) if (ip != gatewayIp) byIp.putIfAbsent(ip, i)?.let { uf.union(it, i) }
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
        val trait = listOf(Source.Samsung, Source.GoogleCast, Source.AirPlay, Source.Raop, Source.Miracast)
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
            manufacturer = listOf(Source.AirPlay, Source.Raop, Source.Samsung)
                .flatMap { src -> group.filter { it.source == src } }.firstNotNullOfOrNull { it.manufacturer },
            macs = macs,
            wake = wake(group, state),
        )
    }

    /**
     * How to wake the device ([WakeTarget]): only a device on standby whose group holds a Samsung REST answer saying
     * standby (the only polled power state, so the only wake whose result can be watched), at that answer's IPv4
     * address, with the Samsung's own Wi-Fi MAC (on a set on Wi-Fi or that does not say), else an AirPlay device ID
     * (universally administered; on a wired set only one that differs from the Wi-Fi MAC). Never a Cast-only, AirPlay-only
     * or Miracast-only device, never a Wi-Fi Direct address (P2P addresses are not the LAN MAC), never [Device.macs].
     */
    private fun wake(group: List<Sighting>, state: DeviceState): WakeTarget? {
        if (state != DeviceState.Standby) return null
        val samsung = group.filter { it.source == Source.Samsung && it.power == Power.Standby && it.host.isIpv4() }
            .minByOrNull { it.key } ?: return null
        val wired = samsung.attributes["networkType"] == "wired"
        samsung.wakeMac?.takeIf { !wired }?.let { return WakeTarget(it, samsung.host, WakeSource.Samsung) }
        val wifiMac = samsung.macs.firstOrNull()
        val airplay = group.filter { it.source == Source.AirPlay || it.source == Source.Raop }
            .mapNotNull { it.wakeMac }.sorted()
            .firstOrNull { !wired || it != wifiMac }
            ?: return null
        return WakeTarget(airplay, samsung.host, WakeSource.AirPlay)
    }

    /** One endpoint from the sightings of one protocol, the first (in [Source] order) giving the address. */
    private fun endpoint(protocol: Protocol, xs: List<Sighting>): Endpoint {
        val main = xs.first()
        return Endpoint(
            protocol = protocol,
            host = main.host,
            port = main.port,
            capabilities = xs.flatMap { it.capabilities }.toSet(),
            needsPin = xs.any { it.needsPin },
            attributes = xs.reversed().fold(emptyMap()) { acc, x -> acc + x.attributes },
        )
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
