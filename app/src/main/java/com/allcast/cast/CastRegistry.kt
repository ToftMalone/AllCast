package com.allcast.cast

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.Protocol

/** The protocols implemented so far (cast/Protocols.kt), and which does what on a device. */
class CastRegistry(protocols: List<CastProtocol>) {
    private val byProtocol: Map<Protocol, CastProtocol> = protocols.associateBy { it.protocol }

    operator fun get(p: Protocol): CastProtocol? = byProtocol[p]

    val protocols: Collection<CastProtocol> get() = byProtocol.values

    /** One implemented protocol that can mirror a device, and whether it would be live now ([CastProtocol.live]). */
    data class MirrorOption(val impl: CastProtocol, val live: Boolean) {
        val protocol: Protocol get() = impl.protocol
    }

    /**
     * The implemented protocols that can mirror [device], best first: the fixed ranking (Device.Ranking.Mirror) with
     * every live one before any delayed one (AirPlay's live screen before its HLS; an AirPlay receiver that refused
     * its live screen earlier in this run counts as delayed). The first is the one Allcast recommends; the home
     * screen offers the others too (docs/cast-core.md §3).
     */
    fun mirrorOptions(device: Device): List<MirrorOption> {
        val all = Device.Ranking.Mirror.mapNotNull { p ->
            val impl = byProtocol[p] ?: return@mapNotNull null
            val e = device.endpoint(p) ?: return@mapNotNull null
            if (!impl.supports(e, Capability.Mirror)) null else MirrorOption(impl, impl.live(device, e))
        }
        return all.filter { it.live } + all.filterNot { it.live }
    }

    /**
     * The protocol that does [need] best on [device] (Device.Ranking) among those implemented, or null: then the app
     * says this device cannot do it. [except]: protocols already tried and failed for this cast; the next
     * one in the same ranking comes back (the controller's fallback, docs/cast-core.md §3).
     */
    fun best(device: Device, need: Capability, except: Set<Protocol> = emptySet()): CastProtocol? {
        if (need == Capability.Mirror) return mirrorOptions(device).firstOrNull { it.protocol !in except }?.impl
        val p = device.best(need) { candidate ->
            if (candidate in except) return@best false
            val impl = byProtocol[candidate]
            val e = device.endpoint(candidate)
            impl != null && e != null && impl.supports(e, need)
        } ?: return null
        return byProtocol[p]
    }
}
