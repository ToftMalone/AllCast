package com.allcast.model

/** What a protocol endpoint of a device can receive. */
enum class Capability {
    /** Live mirroring of the phone's screen with low latency (Cast Streaming, Miracast, browser). */
    Mirror,
    /** Mirroring with several seconds of delay (HLS or MPEG-TS over HTTP: AirPlay, DLNA). */
    MirrorDelayed,
    Video,
    Audio,
    Photo,
}

/** What the device is, for its glyph. */
enum class DeviceKind { Tv, Dongle, SetTopBox, Speaker, Computer, Unknown }

/** One protocol a device answers to, and where. */
data class Endpoint(
    val protocol: Protocol,
    val host: String,
    val port: Int = 0,
    val capabilities: Set<Capability>,
    /** Pairing by a code shown on the TV (AirPlay). */
    val needsPin: Boolean = false,
    /** Protocol-specific details (Cast device id, AirPlay features, UPnP control URLs…). */
    val attributes: Map<String, String> = emptyMap(),
)

/**
 * A screen on the local network. One device seen through several protocols is one device: its [endpoints] list each
 * protocol it answers to.
 */
data class Device(
    val id: String,
    val name: String,
    val room: String?,
    val kind: DeviceKind,
    val endpoints: List<Endpoint>,
    /** When it was last cast to (epoch ms), for the « Recommandé » card. */
    val lastUsedAt: Long? = null,
    val favorite: Boolean = false,
    /** Added by hand (by IP address). */
    val manual: Boolean = false,
) {
    val protocols: List<Protocol> get() = endpoints.map { it.protocol }.distinct()

    val address: String? get() = endpoints.firstOrNull { it.host.isNotEmpty() }?.host

    fun endpoint(p: Protocol): Endpoint? = endpoints.firstOrNull { it.protocol == p }

    /**
     * The protocol used for [need] given the user's [order]: the first in the order that the device answers to with
     * that capability, or null when none can.
     */
    fun best(order: List<Protocol>, need: Capability? = null): Protocol? {
        val ranked = (order + Protocol.DefaultOrder).distinct()
        return ranked.firstOrNull { p ->
            val e = endpoint(p) ?: return@firstOrNull false
            need == null || need in e.capabilities || (need == Capability.Mirror && Capability.MirrorDelayed in e.capabilities)
        }
    }

    /** The protocol the device is shown with (its card colour and shape). */
    fun primary(order: List<Protocol>): Protocol = best(order) ?: Protocol.Browser

    /** Only reachable through the system's own cast panel (Smart View). */
    val miracastOnly: Boolean get() = protocols == listOf(Protocol.Miracast)
}
