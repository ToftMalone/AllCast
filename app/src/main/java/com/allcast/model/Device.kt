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

/**
 * Whether the device can take a cast now, merged from what each of its protocols reports (discovery/DeviceMerger.kt):
 * - [Busy] when any protocol says something already plays on it (Cast `st=1` or `rs`, AirPlay session flag, a DLNA
 *   transport playing, a Miracast sink with no session available);
 * - else [Standby] when a power signal says so (Samsung `PowerState`, Cast `isStandBy`) and no power signal says on;
 * - else [Idle] when a protocol says it is free (Cast `st=0`, DLNA stopped, Miracast session available) or on;
 * - else [Unknown] (an AirPlay-only TV, which keeps advertising in standby).
 */
enum class DeviceState { Idle, Busy, Standby, Unknown }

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
 * A screen Allcast can reach, as discovery sees it now: Allcast remembers no device (no last used, no favourite, no
 * address typed by hand). One device seen through several protocols is one device: its [endpoints] list each
 * protocol it answers to.
 *
 * The user picks a device, never a protocol, and has no order to set: Allcast takes the protocol that does the job
 * best, by a fixed ranking per capability ([Ranking]):
 * - mirroring the screen: the live protocols first (Google Cast's Cast Streaming, then AirPlay's own screen
 *   mirroring on receivers that take it without FairPlay), then the delayed streams: DLNA (an MPEG-TS stream, a few
 *   seconds late), then AirPlay's HLS (15 to 20 s late). A device that only answers to Miracast is handed to the
 *   phone's own cast panel (Smart View, [miracastOnly]); Allcast does not mirror over Miracast itself.
 * - videos, photos and music: Google Cast (its receiver plays the file and reports its state), then DLNA (a UPnP
 *   renderer fetches the file), then AirPlay.
 * The browser mode is not a device endpoint: it has its own card on the home screen.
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
            Capability.Video, Capability.Audio, Capability.Photo -> Ranking.Media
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
    val primary: Protocol get() = best() ?: Protocol.Browser

    /** The protocol Allcast mirrors the screen with, null when Allcast cannot mirror to it itself (Miracast only). */
    val mirrorProtocol: Protocol? get() = best(Capability.Mirror)

    /** Only reachable through the system's own cast panel (Smart View). */
    val miracastOnly: Boolean get() = protocols == listOf(Protocol.Miracast)

    /**
     * Its screen is mirrored only through the system's own cast panel: Miracast, and no other protocol of the device
     * mirrors (a DLNA renderer that plays files but not a screen, say).
     */
    val mirrorsThroughSystem: Boolean get() = mirrorProtocol == null && Protocol.Miracast in protocols

    /** The fixed rankings of the protocols, best first, per job. */
    object Ranking {
        /**
         * Mirroring the screen: the live protocols first ([best] takes an endpoint with [Capability.Mirror] before
         * any delayed one, so AirPlay's live screen comes before DLNA), then the delayed streams by their delay. DLNA's live
         * MPEG-TS (one HTTP body, its clock slowed once the TV plays so the TV catches up) comes before AirPlay's HLS, which can
         * never start before three 4 s segments (RFC 8216 §6.3.3), so 15 to 20 s behind. Miracast is the system's.
         */
        val Mirror = listOf(Protocol.GoogleCast, Protocol.Dlna, Protocol.AirPlay)

        /** Playing a file (video, photo, music). */
        val Media = listOf(Protocol.GoogleCast, Protocol.Dlna, Protocol.AirPlay)

        /** The protocol a device is shown with: the one it does the most with, Miracast last. */
        val Display = listOf(Protocol.GoogleCast, Protocol.AirPlay, Protocol.Dlna, Protocol.Miracast)
    }
}
