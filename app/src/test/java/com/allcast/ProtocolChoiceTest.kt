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

/** The protocol Allcast picks for a device, following the priority order of the settings. */
class ProtocolChoiceTest {
    private val media = setOf(Capability.Video, Capability.Audio, Capability.Photo)

    private fun device(vararg e: Endpoint) = Device("d", "TV", null, DeviceKind.Tv, e.toList())

    private val cast = Endpoint(Protocol.GoogleCast, "10.0.0.2", 8009, media + Capability.Mirror)
    private val dlna = Endpoint(Protocol.Dlna, "10.0.0.2", 49152, media + Capability.MirrorDelayed)
    private val airplay = Endpoint(Protocol.AirPlay, "10.0.0.2", 7000, media + Capability.MirrorDelayed, needsPin = true)
    private val miracast = Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror))

    @Test fun firstProtocolOfTheOrderWins() {
        val d = device(dlna, cast)
        assertEquals(Protocol.GoogleCast, d.best(Protocol.DefaultOrder, Capability.Video))
        assertEquals(Protocol.Dlna, d.best(listOf(Protocol.Dlna, Protocol.GoogleCast), Capability.Video))
    }

    @Test fun capabilityFiltersProtocols() {
        val d = device(miracast, dlna)
        // Miracast cannot play a video file: DLNA does, though it comes later in the order.
        assertEquals(Protocol.Dlna, d.best(listOf(Protocol.Miracast, Protocol.Dlna), Capability.Video))
        // Mirroring: live Miracast first, else DLNA's delayed stream counts.
        assertEquals(Protocol.Miracast, d.best(listOf(Protocol.Miracast, Protocol.Dlna), Capability.Mirror))
        assertEquals(Protocol.Dlna, device(dlna).best(Protocol.DefaultOrder, Capability.Mirror))
    }

    @Test fun noProtocolCanDoIt() {
        assertNull(device(miracast).best(Protocol.DefaultOrder, Capability.Audio))
    }

    @Test fun incompleteOrderFallsBackToDefault() {
        // A stored order missing a protocol (older version) still finds it.
        assertEquals(Protocol.AirPlay, device(airplay).best(listOf(Protocol.GoogleCast), Capability.Photo))
    }

    @Test fun primaryAndMiracastOnly() {
        assertEquals(Protocol.GoogleCast, device(dlna, cast).primary(Protocol.DefaultOrder))
        assertTrue(device(miracast).miracastOnly)
        assertFalse(device(miracast, dlna).miracastOnly)
        // No endpoint known yet (added by hand): shown with the browser's colours.
        assertEquals(Protocol.Browser, device().primary(Protocol.DefaultOrder))
    }

    @Test fun protocolsAreListedOnce() {
        assertEquals(listOf(Protocol.GoogleCast, Protocol.Dlna), device(cast, dlna, cast.copy(port = 8010)).protocols)
    }
}
