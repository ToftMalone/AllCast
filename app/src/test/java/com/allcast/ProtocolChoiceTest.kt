package com.allcast

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The protocol Allcast picks for a device: a fixed ranking per job (Device.Ranking), no setting. */
class ProtocolChoiceTest {
    private val media = setOf(Capability.Video, Capability.Audio, Capability.Photo)

    private fun device(vararg e: Endpoint) = Device("d", "TV", DeviceKind.Tv, e.toList())

    private val cast = Endpoint(Protocol.GoogleCast, "10.0.0.2", 8009, media + Capability.Mirror)
    private val airplay = Endpoint(Protocol.AirPlay, "10.0.0.2", 7000, media + Capability.MirrorDelayed, needsPin = true)
    private val miracast = Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror))

    @Test fun mirroringPrefersCastThenAirPlay() {
        assertEquals(Protocol.GoogleCast, device(airplay, cast).mirrorProtocol)
        assertEquals(Protocol.AirPlay, device(airplay).mirrorProtocol) // its HLS, delayed
    }

    /** AirPlay's live screen (a receiver that takes it without FairPlay) comes before its delayed HLS. */
    @Test fun liveAirPlay() {
        val live = airplay.copy(capabilities = airplay.capabilities + Capability.Mirror)
        assertEquals(Protocol.AirPlay, device(live).mirrorProtocol)
        assertEquals(Protocol.GoogleCast, device(live, cast).mirrorProtocol)
        // Without AirPlay (tried and failed), Google Cast, then nothing more.
        assertEquals(Protocol.GoogleCast, device(live, cast).best(Capability.Mirror) { it != Protocol.AirPlay })
        assertNull(device(live).best(Capability.Mirror) { it != Protocol.AirPlay })
    }

    @Test fun mediaPrefersCastThenAirPlay() {
        assertEquals(Protocol.GoogleCast, device(airplay, cast).best(Capability.Video))
        assertEquals(Protocol.AirPlay, device(airplay, cast).best(Capability.Photo) { it != Protocol.GoogleCast })
        assertEquals(Protocol.AirPlay, device(airplay).best(Capability.Audio))
    }

    @Test fun miracastIsTheSystemsHandOff() {
        // Allcast does not mirror over Miracast itself: a Miracast-only TV goes to the phone's cast panel.
        assertNull(device(miracast).mirrorProtocol)
        assertTrue(device(miracast).miracastOnly)
        assertTrue(device(miracast).mirrorsThroughSystem)
        // With another protocol, that one mirrors (AirPlay's delayed stream rather than nothing).
        assertEquals(Protocol.AirPlay, device(miracast, airplay).mirrorProtocol)
        assertFalse(device(miracast, airplay).miracastOnly)
    }

    @Test fun capabilityFiltersProtocols() {
        val noAudio = cast.copy(capabilities = setOf(Capability.Mirror, Capability.Video))
        assertEquals(Protocol.AirPlay, device(noAudio, airplay).best(Capability.Audio))
        assertNull(device(miracast).best(Capability.Audio))
    }

    @Test fun primaryProtocol() {
        assertEquals(Protocol.GoogleCast, device(airplay, cast).primary)
        assertEquals(Protocol.AirPlay, device(miracast, airplay).primary)
        assertEquals(Protocol.Miracast, device(miracast).primary)
    }

    @Test fun protocolsAreListedOnce() {
        assertEquals(listOf(Protocol.GoogleCast, Protocol.AirPlay), device(cast, airplay, cast.copy(port = 8010)).protocols)
    }
}
