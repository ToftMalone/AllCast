package com.allcast

import com.allcast.cast.Protocols
import com.allcast.discovery.AirPlayTxt
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The protocols are registered (Google Cast and AirPlay; Miracast is the system's): every device the mockup shows on the Wi-Fi can be cast to, by the right one. */
class ProtocolsTest {
    private val registry = Protocols.registry()
    private val devices = MockupData.devices().associateBy { it.id }

    private fun mirrorsWith(id: String) = registry.best(devices.getValue(id), Capability.Mirror)?.protocol

    @Test fun mirroringPicksTheBestRegisteredProtocol() {
        assertEquals(Protocol.GoogleCast, mirrorsWith("tv-salon"))
        // The mockup's Apple TV publishes no AirPlay features: AirPlay does not take a receiver it knows nothing of.
        assertNull(mirrorsWith("appletv-chambre"))
        assertEquals(Protocol.GoogleCast, mirrorsWith("chromecast-bureau"))
        assertEquals(Protocol.GoogleCast, mirrorsWith("freebox"))
        // Miracast goes through the system's panel, not through a protocol of Allcast.
        assertNull(mirrorsWith("tv-cuisine"))
    }

    @Test fun airPlayMirrorsAnAppleTvThatSaysWhatItDoes() {
        val e = Endpoint(
            Protocol.AirPlay, "192.168.1.42", 7000, setOf(Capability.MirrorDelayed),
            attributes = mapOf(
                "features" to "0x" + java.lang.Long.toHexString(AirPlayTxt.parseFeatures("0x4A7FDFD5,0x3C155FDE")!!),
                "flags" to "0x244",
                "deviceId" to "AA:BB:CC:DD:EE:FF",
            ),
        )
        val d = Device("appletv", "Apple TV", DeviceKind.SetTopBox, listOf(e))
        assertEquals(Protocol.AirPlay, registry.best(d, Capability.Mirror)?.protocol)
    }

    /** What the device page offers (« Diffuser avec »): the recommended protocol first, live before delayed, refusals of this run included. */
    @Test fun mirrorOptionsRankLiveFirstAndRememberRefusalsThisRun() {
        val salon = devices.getValue("tv-salon")
        fun options() = registry.mirrorOptions(salon).map { it.protocol to it.live }
        com.allcast.protocol.airplay.LiveScreenMemory.clear()
        try {
            assertEquals(listOf(Protocol.GoogleCast to true, Protocol.AirPlay to true), options())
            // The TV refused AirPlay's live screen earlier in this run: AirPlay is offered as delayed now.
            com.allcast.protocol.airplay.LiveScreenMemory.refuse("AA:BB:CC:00:00:31", "test")
            assertEquals(listOf(Protocol.GoogleCast to true, Protocol.AirPlay to false), options())
            // Without Google Cast, the delayed AirPlay is still the best left.
            assertEquals(Protocol.AirPlay, registry.best(salon, Capability.Mirror, setOf(Protocol.GoogleCast))?.protocol)
        } finally {
            com.allcast.protocol.airplay.LiveScreenMemory.clear()
        }
    }

    @Test fun onlyGoogleCastAndAirPlayAreRegistered() {
        assertEquals(setOf(Protocol.GoogleCast, Protocol.AirPlay), registry.protocols.map { it.protocol }.toSet())
    }
}
