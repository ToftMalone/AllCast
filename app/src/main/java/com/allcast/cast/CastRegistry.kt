package com.allcast.cast

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.Protocol

/** The protocols implemented so far (cast/Protocols.kt), and which does what on a device. */
class CastRegistry(protocols: List<CastProtocol>) {
    private val byProtocol: Map<Protocol, CastProtocol> = protocols.associateBy { it.protocol }

    operator fun get(p: Protocol): CastProtocol? = byProtocol[p]

    val protocols: Collection<CastProtocol> get() = byProtocol.values

    /**
     * The protocol that does [need] best on [device] (Device.Ranking) among those implemented, or null: then the app
     * says it is not available yet. [except]: protocols already tried and failed for this cast; the next
     * one in the same ranking comes back (the controller's fallback, docs/cast-core.md §3).
     */
    fun best(device: Device, need: Capability, except: Set<Protocol> = emptySet()): CastProtocol? {
        val p = device.best(need) { candidate ->
            if (candidate in except) return@best false
            val impl = byProtocol[candidate]
            val e = device.endpoint(candidate)
            impl != null && e != null && impl.supports(e, need)
        } ?: return null
        return byProtocol[p]
    }
}
