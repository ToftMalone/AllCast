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

/** The protocol Allcast picks for a device: a fixed ranking (Device.Ranking), no setting. */
class ProtocolChoiceTest {
    private fun device(vararg e: Endpoint) = Device("d", "TV", DeviceKind.Tv, e.toList())

    private val cast = Endpoint(Protocol.GoogleCast, "10.0.0.2", 8009, setOf(Capability.Mirror))
    private val airplay = Endpoint(Protocol.AirPlay, "10.0.0.2", 7000, setOf(Capability.MirrorDelayed), needsPin = true)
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

    @Test fun miracastIsTheSystemsHandOff() {
        // Allcast does not mirror over Miracast itself: a Miracast-only TV goes to the phone's cast panel.
        assertNull(device(miracast).mirrorProtocol)
        assertTrue(device(miracast).mirrorsThroughSystem)
        assertTrue(device(miracast).mirrorsThroughSystem)
        // With another protocol, that one mirrors (AirPlay's delayed stream rather than nothing).
        assertEquals(Protocol.AirPlay, device(miracast, airplay).mirrorProtocol)
        assertFalse(device(miracast, airplay).mirrorsThroughSystem)
    }

    @Test fun capabilityFiltersProtocols() {
        // A Cast device with no screen (a speaker) cannot mirror: AirPlay's stream does.
        val speaker = cast.copy(capabilities = emptySet())
        assertEquals(Protocol.AirPlay, device(speaker, airplay).best(Capability.Mirror))
        assertNull(device(speaker).best(Capability.Mirror))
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
