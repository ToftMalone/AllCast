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
    private val dlna = Endpoint(Protocol.Dlna, "10.0.0.2", 49152, media + Capability.MirrorDelayed)
    private val airplay = Endpoint(Protocol.AirPlay, "10.0.0.2", 7000, media + Capability.MirrorDelayed, needsPin = true)
    private val miracast = Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror))

    @Test fun mirroringPrefersCastThenAirPlayThenDlna() {
        assertEquals(Protocol.GoogleCast, device(dlna, airplay, cast).mirrorProtocol)
        assertEquals(Protocol.Dlna, device(dlna, airplay).mirrorProtocol) // the live TS before the HLS
        assertEquals(Protocol.Dlna, device(dlna).mirrorProtocol)
    }

    /** AirPlay's live screen (a receiver that takes it without FairPlay) comes before DLNA's delayed stream. */
    @Test fun liveAirPlayBeforeDelayedDlna() {
        val live = airplay.copy(capabilities = airplay.capabilities + Capability.Mirror)
        assertEquals(Protocol.AirPlay, device(dlna, live).mirrorProtocol)
        assertEquals(Protocol.GoogleCast, device(dlna, live, cast).mirrorProtocol)
        // Without the live protocol (tried and failed), DLNA, then nothing more.
        assertEquals(Protocol.Dlna, device(dlna, live).best(Capability.Mirror) { it != Protocol.AirPlay })
        // Media keep their own ranking.
        assertEquals(Protocol.Dlna, device(dlna, live).best(Capability.Video))
    }

    @Test fun mediaPrefersCastThenDlnaThenAirPlay() {
        assertEquals(Protocol.GoogleCast, device(airplay, dlna, cast).best(Capability.Video))
        assertEquals(Protocol.Dlna, device(airplay, dlna).best(Capability.Photo))
        assertEquals(Protocol.AirPlay, device(airplay).best(Capability.Audio))
    }

    @Test fun miracastIsTheSystemsHandOff() {
        // Allcast does not mirror over Miracast itself: a Miracast-only TV goes to the phone's cast panel.
        assertNull(device(miracast).mirrorProtocol)
        assertTrue(device(miracast).miracastOnly)
        // With another protocol, that one mirrors (delayed DLNA rather than nothing).
        assertEquals(Protocol.Dlna, device(miracast, dlna).mirrorProtocol)
        assertFalse(device(miracast, dlna).miracastOnly)
    }

    @Test fun capabilityFiltersProtocols() {
        val noAudio = cast.copy(capabilities = setOf(Capability.Mirror, Capability.Video))
        assertEquals(Protocol.Dlna, device(noAudio, dlna).best(Capability.Audio))
        assertNull(device(miracast).best(Capability.Audio))
    }

    @Test fun primaryProtocol() {
        assertEquals(Protocol.GoogleCast, device(dlna, cast).primary)
        assertEquals(Protocol.AirPlay, device(dlna, airplay).primary)
        assertEquals(Protocol.Miracast, device(miracast).primary)
        // No endpoint known yet (added by hand): shown with the browser's colours.
        assertEquals(Protocol.Browser, device().primary)
    }

    @Test fun protocolsAreListedOnce() {
        assertEquals(listOf(Protocol.GoogleCast, Protocol.Dlna), device(cast, dlna, cast.copy(port = 8010)).protocols)
    }
}
