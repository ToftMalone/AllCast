package com.allcast.discovery

import com.allcast.discovery.DeviceRanker.Action
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class DeviceRankerTest {
    private val cast = Endpoint(Protocol.GoogleCast, "10.0.0.1", 8009, setOf(Capability.Mirror, Capability.Video, Capability.Photo, Capability.Audio))
    private val castAudio = Endpoint(Protocol.GoogleCast, "10.0.0.2", 8009, setOf(Capability.Audio))
    private val airplay = Endpoint(Protocol.AirPlay, "10.0.0.3", 7000, setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio))
    private val dlna = Endpoint(Protocol.Dlna, "10.0.0.4", 9197, setOf(Capability.MirrorDelayed, Capability.Video, Capability.Audio, Capability.Photo))
    private val miracast = Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror))

    private fun d(name: String, state: DeviceState, vararg e: Endpoint) = Device(name.lowercase(), name, DeviceKind.Tv, e.toList(), state)

    private fun names(list: List<Device>) = list.map { it.name }

    @Test fun stateComesFirst() {
        val devices = listOf(
            d("Standby", DeviceState.Standby, cast),
            d("Busy", DeviceState.Busy, cast),
            d("Unknown", DeviceState.Unknown, cast),
            d("Idle", DeviceState.Idle, miracast), // worst fit, best state
        )
        assertEquals(listOf("Idle", "Unknown", "Busy", "Standby"), names(DeviceRanker.rank(devices)))
    }

    @Test fun thenMirroringFitness() {
        val devices = listOf(d("A Miracast", DeviceState.Idle, miracast), d("B AirPlay", DeviceState.Idle, airplay), d("C Cast", DeviceState.Idle, cast), d("D Dlna", DeviceState.Idle, dlna))
        assertEquals(listOf("C Cast", "B AirPlay", "D Dlna", "A Miracast"), names(DeviceRanker.rank(devices, Action.Mirror)))
        assertEquals(3, DeviceRanker.fitness(d("x", DeviceState.Idle, miracast, cast), Action.Mirror)) // its best protocol counts
    }

    @Test fun thenMediaFitness() {
        val devices = listOf(d("A AirPlay", DeviceState.Idle, airplay), d("B Dlna", DeviceState.Idle, dlna), d("C Cast", DeviceState.Idle, cast))
        assertEquals(listOf("C Cast", "B Dlna", "A AirPlay"), names(DeviceRanker.rank(devices, Action.Video)))
        // Photos: AirPlay here cannot, it goes last.
        assertEquals(listOf("C Cast", "B Dlna", "A AirPlay"), names(DeviceRanker.rank(devices, Action.Photo)))
        assertEquals(0, DeviceRanker.fitness(devices[0], Action.Photo))
    }

    @Test fun thenAlphabeticalIgnoringCaseAndAccents() {
        val devices = listOf(d("salon", DeviceState.Idle, cast), d("Écran bureau", DeviceState.Idle, cast), d("Chambre", DeviceState.Idle, cast))
        assertEquals(listOf("Chambre", "Écran bureau", "salon"), names(DeviceRanker.rank(devices, locale = Locale.FRENCH)))
    }

    @Test fun devicesThatCannotComeLast() {
        val speaker = d("Enceinte", DeviceState.Idle, castAudio)
        val tv = d("TV", DeviceState.Standby, cast)
        assertEquals(listOf("TV", "Enceinte"), names(DeviceRanker.rank(listOf(speaker, tv), Action.Mirror)))
        assertEquals(listOf("Enceinte", "TV"), names(DeviceRanker.rank(listOf(speaker, tv), Action.Audio)))
    }

    @Test fun recommendedIsTheTopDevice() {
        assertNull(DeviceRanker.recommended(emptyList()))
        // Nothing can mirror: the top device is still the hero.
        assertEquals("Enceinte", DeviceRanker.recommended(listOf(d("Enceinte", DeviceState.Idle, castAudio)), Action.Mirror)?.name)
        val top = DeviceRanker.recommended(listOf(d("Busy", DeviceState.Busy, cast), d("Unknown AirPlay", DeviceState.Unknown, airplay)))
        assertEquals("Unknown AirPlay", top?.name)
    }

    @Test fun anIdleDlnaSpeakerDoesNotOutrankACastTvForMirroring() {
        val sonos = UpnpDevice(
            "urn:schemas-upnp-org:device:MediaRenderer:1", "Salon", "Sonos, Inc.", "Sonos One", null, "uuid:RINCON_1",
            listOf(UpnpService(Upnp.AV_TRANSPORT_1, null, "http://10.0.0.9:1400/MediaRenderer/AVTransport/Control", null, null)),
            emptyList(),
        )
        val sighting = Upnp.toSighting(UpnpDescription("http://10.0.0.9:1400/xml/device_description.xml", sonos), sonos, TransportState.Stopped)
        val speaker = Device("sonos", "Enceinte", DeviceKind.Speaker, listOf(Endpoint(Protocol.Dlna, "10.0.0.9", 1400, sighting.capabilities)), DeviceState.Idle)
        val tv = d("TV", DeviceState.Unknown, cast)
        assertEquals(0, DeviceRanker.fitness(speaker, Action.Mirror))
        assertEquals(listOf("TV", "Enceinte"), names(DeviceRanker.rank(listOf(speaker, tv), Action.Mirror)))
        assertEquals("TV", DeviceRanker.recommended(listOf(speaker, tv))?.name)
        assertEquals(0, DeviceRanker.fitness(speaker, Action.Video))
        assertEquals(0, DeviceRanker.fitness(speaker, Action.Photo))
        assertEquals(listOf("Enceinte", "TV"), names(DeviceRanker.rank(listOf(speaker, tv), Action.Audio)))
    }

    @Test fun sameNamesKeepAStableOrder() {
        val a = Device("a", "Salon", DeviceKind.Tv, listOf(cast), DeviceState.Idle)
        val b = Device("b", "Salon", DeviceKind.Tv, listOf(cast), DeviceState.Idle)
        assertEquals(listOf("a", "b"), DeviceRanker.rank(listOf(b, a)).map { it.id })
    }
}
