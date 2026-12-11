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
 * A screen Allcast can reach. One device seen through several protocols is one device: its [endpoints] list each
 * protocol it answers to.
 *
 * The user picks a device, never a protocol, and has no order to set: Allcast takes the protocol that does the job
 * best, by a fixed ranking per capability ([Ranking]):
 * - mirroring the screen: Google Cast (Cast Streaming, live, low latency), then AirPlay (HLS, a few seconds late),
 *   then DLNA (an MPEG-TS or HLS stream, a few seconds late). A device that only answers to Miracast is handed to the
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
    /** When Allcast last cast to it (epoch ms), its own record: the « Recommandé » card favours it. */
    val lastUsedAt: Long? = null,
    /** Added by hand (by IP address). */
    val manual: Boolean = false,
) {
    val protocols: List<Protocol> get() = endpoints.map { it.protocol }.distinct()

    val address: String? get() = endpoints.firstOrNull { it.host.isNotEmpty() }?.host

    fun endpoint(p: Protocol): Endpoint? = endpoints.firstOrNull { it.protocol == p }

    /**
     * The protocol Allcast uses for [need] ([Ranking]), or null when none of the device's protocols can do it. Without
     * [need], the device's best protocol whatever the job (its card colour and shape).
     */
    fun best(need: Capability? = null): Protocol? {
        val ranking = when (need) {
            Capability.Mirror, Capability.MirrorDelayed -> Ranking.Mirror
            Capability.Video, Capability.Audio, Capability.Photo -> Ranking.Media
            null -> Ranking.Display
        }
        return ranking.firstOrNull { p ->
            val e = endpoint(p) ?: return@firstOrNull false
            need == null || need in e.capabilities ||
                (need == Capability.Mirror && Capability.MirrorDelayed in e.capabilities)
        }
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
        /** Mirroring the screen: live Cast Streaming first, then the delayed streams. Miracast is the system's. */
        val Mirror = listOf(Protocol.GoogleCast, Protocol.AirPlay, Protocol.Dlna)

        /** Playing a file (video, photo, music). */
        val Media = listOf(Protocol.GoogleCast, Protocol.Dlna, Protocol.AirPlay)

        /** The protocol a device is shown with: the one it does the most with, Miracast last. */
        val Display = listOf(Protocol.GoogleCast, Protocol.AirPlay, Protocol.Dlna, Protocol.Miracast)
    }
}
