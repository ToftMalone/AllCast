package com.allcast.cast

import com.allcast.cast.TvInUse.Decision
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.Protocol.AirPlay
import com.allcast.model.Protocol.GoogleCast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether a cast that starts asks before it takes the TV, and what it names. */
class TvInUseTest {
    private val youtube = RunningApp("YouTube", "233637DE")
    private val something = RunningApp()

    private fun device(vararg busy: Protocol, activity: String? = null) = Device(
        "tv", "TV du salon", DeviceKind.Tv,
        Protocol.entries.map { Endpoint(it, "192.168.1.20", 1, setOf(Capability.Mirror), busy = it in busy) },
        state = if (busy.isEmpty()) DeviceState.Idle else DeviceState.Busy, activity = activity,
    )

    @Test fun whatTheTvAnnounced() {
        assertTrue(TvInUse.announced(device()).isEmpty())
        assertEquals(mapOf(GoogleCast to RunningApp("YouTube")), TvInUse.announced(device(GoogleCast, activity = "YouTube")))
        assertEquals(mapOf(GoogleCast to something), TvInUse.announced(device(GoogleCast)))
        // AirPlay never names it, even when something else on the device does.
        assertEquals(mapOf(AirPlay to something), TvInUse.announced(device(AirPlay, activity = "YouTube")))
        assertTrue(TvInUse.announced(device(AirPlay), withoutAirPlay = true).isEmpty())
        // Miracast: nothing is known of what a TV shows.
        assertTrue(TvInUse.announced(device(Protocol.Miracast)).isEmpty())
    }

    @Test fun nothingAnnouncedStarts() {
        assertEquals(Decision.Start, TvInUse.decide(emptyMap(), emptyMap(), GoogleCast))
    }

    @Test fun theFreshAnswerWins() {
        val old = mapOf(GoogleCast to RunningApp("Netflix"))
        assertEquals(Decision.Start, TvInUse.decide(old, mapOf(GoogleCast to TvAnswer.Free), GoogleCast))
        assertEquals(Decision.Ask(youtube), TvInUse.decide(old, mapOf(GoogleCast to TvAnswer.Runs(youtube)), GoogleCast))
    }

    @Test fun withoutAnAnswerTheConnectionAsksWhenItCan() {
        val said = mapOf(GoogleCast to youtube)
        val silent = mapOf(GoogleCast to TvAnswer.Silent)
        assertEquals(Decision.LetConnectionAsk(youtube), TvInUse.decide(said, silent, GoogleCast))
        // AirPlay first: nothing reads Google Cast's status again, the announcement stands.
        assertEquals(Decision.Ask(youtube), TvInUse.decide(said, silent, null))
        assertEquals(Decision.Ask(youtube), TvInUse.decide(said, emptyMap(), null))
    }

    @Test fun theNameIsPreferred() {
        val both = mapOf(GoogleCast to something, AirPlay to something)
        assertEquals(Decision.Ask(youtube), TvInUse.decide(both, mapOf(AirPlay to TvAnswer.Runs(something), GoogleCast to TvAnswer.Runs(youtube)), GoogleCast))
        // One is free, the other plays: it is in use.
        assertEquals(Decision.Ask(something), TvInUse.decide(both, mapOf(GoogleCast to TvAnswer.Free, AirPlay to TvAnswer.Runs(something)), GoogleCast))
        assertEquals(Decision.Ask(something), TvInUse.decide(both, mapOf(GoogleCast to TvAnswer.Silent, AirPlay to TvAnswer.Runs(something)), GoogleCast))
    }

    @Test fun whatTheUserAgreedTo() {
        assertTrue(TvInUse.covers(youtube, youtube))
        assertTrue(TvInUse.covers(RunningApp("YouTube"), youtube)) // the announcement gives no id
        assertTrue(TvInUse.covers(youtube, RunningApp("YouTube TV", "233637DE")))
        assertTrue(TvInUse.covers(something, youtube))
        assertFalse(TvInUse.covers(youtube, RunningApp("Netflix", "CA5E8412")))
        assertFalse(TvInUse.covers(youtube, something))
        // Android TV's own apps share one id.
        assertFalse(TvInUse.covers(RunningApp("Kodi", TvInUse.NATIVE_APP), RunningApp("Spotify", TvInUse.NATIVE_APP)))
        assertTrue(TvInUse.covers(RunningApp("Kodi", TvInUse.NATIVE_APP), RunningApp("Kodi", TvInUse.NATIVE_APP)))
    }

    @Test fun theName() {
        assertEquals("YouTube", TvInUse.appName(" YouTube "))
        assertEquals("Netflix", TvInUse.appName("Casting: Netflix"))
        assertNull(TvInUse.appName("Casting: "))
        // Whatever a device on the network sends: one line, a bounded length, nothing that turns the sentence around.
        assertEquals("You Tube", TvInUse.appName("You\n\n\u202ETube\u0000"))
        assertEquals("x".repeat(39) + "…", TvInUse.appName("x".repeat(5_000)))
        assertNull(TvInUse.appName(" "))
        assertNull(TvInUse.appName(null))
    }
}
