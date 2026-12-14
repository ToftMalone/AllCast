package com.allcast.model

/** What a protocol endpoint of a device can receive: the phone's screen, live or delayed. */
enum class Capability {
    /** Live mirroring of the phone's screen with low latency (Cast Streaming, AirPlay's screen mirroring, Miracast). */
    Mirror,
    /** Mirroring with several seconds of delay (AirPlay's HLS). */
    MirrorDelayed,
}

/** What the device is, for its glyph. */
enum class DeviceKind { Tv, Dongle, SetTopBox, Speaker, Computer, Unknown }

/**
 * Whether the device can take a cast now, merged from what each of its protocols reports (discovery/DeviceMerger.kt):
 * - [Busy] when any protocol says something already plays on it (Cast `st=1` or `rs`, AirPlay session flag, a
 *   Miracast sink with no session available);
 * - else [Standby] when a power signal says so (Samsung `PowerState`, Cast `isStandBy`) and no power signal says on;
 * - else [Idle] when a protocol says it is free (Cast `st=0`, Miracast session available) or on;
 * - else [Unknown] (an AirPlay-only TV, which keeps advertising in standby).
 */
enum class DeviceState { Idle, Busy, Standby, Unknown }

/** Where a [WakeTarget]'s MAC comes from: the TV's own Samsung REST answer, or its AirPlay device ID. */
enum class WakeSource { Samsung, AirPlay }

/**
 * How to wake a TV on standby with Wake-on-LAN: its [mac] (read live from discovery's answers, never stored, never
 * logged), the [host] whose subnet the packets go to, and where the MAC came from. Only for a Samsung TV that reports
 * standby, the one case where the result of a wake can be watched (its power state is polled).
 */
data class WakeTarget(val mac: String, val host: String, val source: WakeSource) {
    /** Without the MAC: a target may end up in a log line by accident, its MAC must not. */
    override fun toString() = "WakeTarget(host=$host, source=$source)"
}

/** One protocol a device answers to, and where. */
data class Endpoint(
    val protocol: Protocol,
    val host: String,
    val port: Int = 0,
    val capabilities: Set<Capability>,
    /** Pairing by a code shown on the TV (AirPlay). */
    val needsPin: Boolean = false,
    /** Protocol-specific details (Cast device id, AirPlay features…). */
    val attributes: Map<String, String> = emptyMap(),
)

/**
 * A screen Allcast can reach, as discovery sees it now: Allcast remembers no device (no last used, no favourite, no
 * address typed by hand). One device seen through several protocols is one device: its [endpoints] list each
 * protocol it answers to.
 *
 * The user picks a device, and has no order to set: Allcast recommends and preselects the protocol that does the job
 * best, by a fixed ranking ([Ranking]; CastRegistry.mirrorOptions adds what failed in this run), and the user may pick
 * another of the device's protocols for this selection only (MainViewModel.chosen) before the core falls back to the
 * rest of the ranking: the live protocols first (Google Cast's Cast Streaming, then AirPlay's own
 * screen mirroring on receivers that take it without FairPlay), then the delayed stream: AirPlay's HLS (15 to 20 s
 * late). A device that only answers to Miracast is handed to the phone's own cast panel (Smart View, [miracastOnly]);
 * Allcast does not mirror over Miracast itself. Allcast casts only the screen: a photo goes to the TV by mirroring.
 */
data class Device(
    val id: String,
    val name: String,
    val kind: DeviceKind,
    val endpoints: List<Endpoint>,
    val state: DeviceState = DeviceState.Unknown,
    /** What plays on it when [state] is busy, as the device names it (« YouTube »), when it says. */
    val activity: String? = null,
    /** Model and maker as the device publishes them (`QN50QN90CAFXZC`, `Samsung`), when it does. */
    val model: String? = null,
    val manufacturer: String? = null,
    /** MAC addresses its protocols publish (`AA:BB:CC:DD:EE:FF`): its identity across protocols. */
    val macs: Set<String> = emptySet(),
    /** How to wake it from standby ([WakeTarget]), null when it cannot be (or its result could not be watched). */
    val wake: WakeTarget? = null,
) {
    val protocols: List<Protocol> get() = endpoints.map { it.protocol }.distinct()

    val address: String? get() = endpoints.firstOrNull { it.host.isNotEmpty() }?.host

    fun endpoint(p: Protocol): Endpoint? = endpoints.firstOrNull { it.protocol == p }

    /**
     * The protocol Allcast uses for [need] ([Ranking]), or null when none of the device's protocols can do it. Without
     * [need], the device's best protocol whatever the job (its card colour and shape).
     */
    fun best(need: Capability? = null, among: (Protocol) -> Boolean = { true }): Protocol? {
        val ranking = when (need) {
            Capability.Mirror, Capability.MirrorDelayed -> Ranking.Mirror
            null -> Ranking.Display
        }
        fun pick(live: Boolean) = ranking.firstOrNull { p ->
            if (!among(p)) return@firstOrNull false
            val e = endpoint(p) ?: return@firstOrNull false
            when {
                live -> Capability.Mirror in e.capabilities
                else -> need == null || need in e.capabilities ||
                    (need == Capability.Mirror && Capability.MirrorDelayed in e.capabilities)
            }
        }
        // Mirroring: a protocol that mirrors live comes before any delayed stream, whatever their order.
        return (if (need == Capability.Mirror) pick(live = true) else null) ?: pick(live = false)
    }

    /** The protocol the device is shown with (its card colour and shape). */
    val primary: Protocol get() = best() ?: Protocol.Miracast

    /** The protocol Allcast mirrors the screen with, null when Allcast cannot mirror to it itself (Miracast only). */
    val mirrorProtocol: Protocol? get() = best(Capability.Mirror)

    /** Only reachable through the system's own cast panel (Smart View). */
    val miracastOnly: Boolean get() = protocols == listOf(Protocol.Miracast)

    /**
     * Its screen is mirrored only through the system's own cast panel: Miracast, and no other protocol of the device
     * mirrors (an AirPlay receiver that takes neither its live screen nor HLS, say).
     */
    val mirrorsThroughSystem: Boolean get() = mirrorProtocol == null && Protocol.Miracast in protocols

    /** The fixed rankings of the protocols, best first, per job. */
    object Ranking {
        /**
         * Mirroring the screen: the live protocols first ([best] takes an endpoint with [Capability.Mirror] before
         * any delayed one, so AirPlay's live screen comes before its HLS), then AirPlay's HLS, which can never start
         * before three 4 s segments (RFC 8216 §6.3.3), so 15 to 20 s behind. Miracast is the system's.
         */
        val Mirror = listOf(Protocol.GoogleCast, Protocol.AirPlay)

            /** The protocol a device is shown with: the one it does the most with, Miracast last. */
        val Display = listOf(Protocol.GoogleCast, Protocol.AirPlay, Protocol.Miracast)
    }
}
