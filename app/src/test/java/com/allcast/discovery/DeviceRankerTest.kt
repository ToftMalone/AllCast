package com.allcast.discovery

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
    private val cast = Endpoint(Protocol.GoogleCast, "10.0.0.1", 8009, setOf(Capability.Mirror))
    /** An audio-only Cast device (a speaker): nothing Allcast can cast to. */
    private val castAudio = Endpoint(Protocol.GoogleCast, "10.0.0.2", 8009, emptySet())
    private val airplay = Endpoint(Protocol.AirPlay, "10.0.0.3", 7000, setOf(Capability.MirrorDelayed))
    private val airplayLive = Endpoint(Protocol.AirPlay, "10.0.0.4", 7000, setOf(Capability.Mirror, Capability.MirrorDelayed))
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
        val devices = listOf(d("A Miracast", DeviceState.Idle, miracast), d("B AirPlay", DeviceState.Idle, airplay), d("D Cast", DeviceState.Idle, cast), d("C AirPlay live", DeviceState.Idle, airplayLive))
        // Live (Google Cast, AirPlay's own screen mirroring) by name, then the delayed HLS, then Miracast's hand-off.
        assertEquals(listOf("C AirPlay live", "D Cast", "B AirPlay", "A Miracast"), names(DeviceRanker.rank(devices)))
        assertEquals(3, DeviceRanker.fitness(d("x", DeviceState.Idle, miracast, cast))) // its best protocol counts
    }

    @Test fun thenAlphabeticalIgnoringCaseAndAccents() {
        val devices = listOf(d("salon", DeviceState.Idle, cast), d("Écran bureau", DeviceState.Idle, cast), d("Chambre", DeviceState.Idle, cast))
        assertEquals(listOf("Chambre", "Écran bureau", "salon"), names(DeviceRanker.rank(devices, locale = Locale.FRENCH)))
    }

    @Test fun devicesThatCannotComeLast() {
        val speaker = d("Enceinte", DeviceState.Idle, castAudio)
        val tv = d("TV", DeviceState.Standby, cast)
        assertEquals(listOf("TV", "Enceinte"), names(DeviceRanker.rank(listOf(speaker, tv))))
    }

    @Test fun recommendedIsTheTopDevice() {
        assertNull(DeviceRanker.recommended(emptyList()))
        // Nothing can mirror: the top device is still the hero.
        assertEquals("Enceinte", DeviceRanker.recommended(listOf(d("Enceinte", DeviceState.Idle, castAudio)))?.name)
        val top = DeviceRanker.recommended(listOf(d("Busy", DeviceState.Busy, cast), d("Unknown AirPlay", DeviceState.Unknown, airplay)))
        assertEquals("Unknown AirPlay", top?.name)
    }

    @Test fun anIdleSpeakerDoesNotOutrankACastTv() {
        val speaker = Device("speaker", "Enceinte", DeviceKind.Speaker, listOf(castAudio), DeviceState.Idle)
        val tv = d("TV", DeviceState.Unknown, cast)
        assertEquals(0, DeviceRanker.fitness(speaker))
        assertEquals(listOf("TV", "Enceinte"), names(DeviceRanker.rank(listOf(speaker, tv))))
        assertEquals("TV", DeviceRanker.recommended(listOf(speaker, tv))?.name)
    }

    @Test fun sameNamesKeepAStableOrder() {
        val a = Device("a", "Salon", DeviceKind.Tv, listOf(cast), DeviceState.Idle)
        val b = Device("b", "Salon", DeviceKind.Tv, listOf(cast), DeviceState.Idle)
        assertEquals(listOf("a", "b"), DeviceRanker.rank(listOf(b, a)).map { it.id })
    }
}
