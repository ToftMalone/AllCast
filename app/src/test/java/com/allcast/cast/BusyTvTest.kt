package com.allcast.cast

import com.allcast.R
import com.allcast.cast.CastControllerTest.FakeConnection
import com.allcast.cast.CastControllerTest.FakeHost
import com.allcast.cast.CastControllerTest.FakeProtocol
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.ScreenSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A cast that starts on a TV already in use (TvInUse), over the core tests' fake phone and TV. */
@OptIn(ExperimentalCoroutinesApi::class)
class BusyTvTest {
    private val youtube = RunningApp("YouTube", "233637DE")

    private fun tv(castBusy: Boolean = true, airPlayBusy: Boolean? = null, id: String = "tv", ip: String = "192.168.1.20") = Device(
        id, "TV du salon", DeviceKind.Tv,
        listOfNotNull(
            Endpoint(Protocol.GoogleCast, ip, 8009, setOf(Capability.Mirror), busy = castBusy),
            airPlayBusy?.let { Endpoint(Protocol.AirPlay, ip, 7000, setOf(Capability.Mirror), busy = it) },
        ),
        activity = if (castBusy) "YouTube" else null,
    )

    private class World(val test: TestScope) {
        val google = FakeProtocol().apply { asksBeforeTakingOver = true }
        val airPlay = FakeProtocol(Protocol.AirPlay)
        val host = FakeHost { test.testScheduler.currentTime }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val journal = CastJournal(clock = { test.testScheduler.currentTime })
        val cast = CastController(host, CastRegistry(listOf(google, airPlay)), scope, journal = journal)
        val events = ArrayList<CastController.Event>()
        init { scope.launch { cast.events.collect { events += it } } }
        fun notices() = events.filterIsInstance<CastController.Event.Notice>().map { it.message }
        fun start(d: Device, source: ScreenSource = ScreenSource.WholeScreen, protocol: Protocol? = null) {
            assertTrue(cast.startMirroring(d, source, protocol))
            test.runCurrent()
        }
        fun consent() {
            assertTrue(cast.requests.value is CastController.Request.Consent)
            cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
            test.runCurrent()
        }
        fun answer(yes: Boolean) { cast.answerBusy(yes); test.runCurrent() }
        val asked get() = cast.busyQuestion.value
        /** Neither the service, nor Android's consent, nor a connection to the TV. */
        fun nothingStarted() {
            assertEquals(emptyList<String>(), host.calls.filter { !it.startsWith("stop") })
            assertNull(cast.requests.value)
            assertNull(cast.connect.value)
            assertEquals(0, google.connects + airPlay.connects)
        }
    }

    private fun world(body: World.() -> Unit) = runTest { World(this).apply { body(); scope.cancel() } }

    @Test fun asksBeforeAnythingStartsThenGoesOn() = world {
        google.inUse = { TvAnswer.Runs(youtube) }
        start(tv())
        assertEquals(BusyQuestion("tv", "TV du salon", "YouTube"), asked)
        nothingStarted()
        answer(true)
        assertNull(asked)
        consent()
        assertNotNull(cast.session.value)
        assertEquals(1, google.connects)
        // What somebody watches is not written down.
        assertFalse(journal.text().contains("YouTube"))
    }

    @Test fun keepingItStartsNothingAndSaysNothing() = world {
        google.inUse = { TvAnswer.Runs(youtube) }
        start(tv())
        answer(false)
        assertNull(asked)
        assertFalse(cast.casting)
        nothingStarted()
        assertEquals(emptyList<Int>(), notices())
        // And it can be asked again.
        start(tv())
        assertNotNull(asked)
    }

    @Test fun withoutAnAnswerItGivesUpAndSaysSo() = world {
        google.inUse = { TvAnswer.Runs(youtube) }
        start(tv())
        test.advanceTimeBy(CastController.BUSY_LIMIT_MS + 1)
        test.runCurrent()
        assertNull(asked)
        assertFalse(cast.casting)
        nothingStarted()
        assertEquals(listOf(R.string.busy_unanswered), notices())
    }

    @Test fun photosAndVideosAskToo() = world {
        google.inUse = { TvAnswer.Runs(youtube) }
        start(tv(), ScreenSource.Media)
        assertNotNull(asked)
        nothingStarted()
        answer(true)
        assertEquals(listOf("media"), host.calls)
        assertNotNull(cast.session.value)
    }

    @Test fun aTvThatIsFreeNowStartsStraightAway() = world {
        google.inUse = { TvAnswer.Free }
        start(tv())
        assertNull(asked)
        consent()
        assertNotNull(cast.session.value)
    }

    @Test fun aTvThatAnnouncesNothingIsNotEvenAsked() = world {
        start(tv(castBusy = false, airPlayBusy = false))
        assertEquals(0, google.asked + airPlay.asked)
        consent()
        assertNotNull(cast.session.value)
    }

    @Test fun anAirPlayTvIsAskedAboutWithoutAName() = world {
        airPlay.inUse = { TvAnswer.Runs(RunningApp()) }
        start(tv(castBusy = false, airPlayBusy = true))
        assertEquals(BusyQuestion("tv", "TV du salon", null), asked)
    }

    @Test fun aTvThatDoesNotAnswerIsReadAgainByTheConnection() = world {
        google.inUse = { CompletableDeferred<TvAnswer>().await() }
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv())
        assertNull(asked)
        test.advanceTimeBy(CastController.IN_USE_WAIT_MS + 1)
        test.runCurrent()
        assertNull(asked)
        consent()
        assertEquals("YouTube", asked?.app)
        assertNull(cast.session.value)
        answer(true)
        assertNotNull(cast.session.value)
    }

    @Test fun anotherProtocolAsksWhenTheConnectionCouldNot() = world {
        google.behaviour = { CastResult.Err(CastError.Unreachable("x")) }
        start(tv(airPlayBusy = false))
        consent()
        // Google Cast failed before it could read what runs; AirPlay would take the TV without a word.
        assertEquals("YouTube", asked?.app)
        assertEquals(0, airPlay.connects)
        answer(true)
        assertEquals(1, airPlay.connects)
        assertNotNull(cast.session.value)
    }

    @Test fun theSameAppIsNotAskedAboutTwiceAnotherOneIs() = world {
        var now = youtube
        google.inUse = { TvAnswer.Runs(youtube) }
        google.behaviour = { ctx -> ctx.replacing(now)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv())
        answer(true)
        consent()
        assertNull(asked)
        assertNotNull(cast.session.value)
        cast.stopSession(); test.runCurrent()

        now = RunningApp("Netflix", "CA5E8412")
        start(tv())
        answer(true)
        consent()
        assertEquals("Netflix", asked?.app)
    }

    /** Asked while connecting: refusing leaves the service, the capture and the pages as if nothing had started. */
    @Test fun refusingWhileConnectingCleansEverything() = world {
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv(castBusy = false, airPlayBusy = false))
        consent()
        assertNotNull(asked)
        answer(false)
        assertNull(asked)
        assertNull(cast.connect.value)
        assertFalse(cast.casting)
        assertEquals("stop 0", host.calls.last())
        assertTrue(CastController.Event.LeaveCastFlow in events)
        assertEquals(emptyList<Int>(), notices())
        assertEquals("no other protocol takes it", 0, airPlay.connects)
    }

    @Test fun unansweredWhileConnectingCleansEverythingAndSaysSo() = world {
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv(castBusy = false))
        consent()
        test.advanceTimeBy(CastController.BUSY_LIMIT_MS + 1)
        test.runCurrent()
        assertFalse(cast.casting)
        assertEquals("stop 0", host.calls.last())
        assertEquals(listOf(R.string.busy_unanswered), notices())
    }

    /** « Tester ma TV » takes the TV like a cast: it asks too, and goes on without Android's consent. */
    @Test fun theTvTestAsksToo() = world {
        google.inUse = { TvAnswer.Runs(youtube) }
        assertTrue(cast.startTest(tv(), null) { null })
        test.runCurrent()
        assertNotNull(asked)
        nothingStarted()
        assertNull(cast.tvTest.value)
        assertEquals(true, asked?.test)
        // A second tap is the same test.
        assertTrue(cast.startTest(tv(), null) { null })
        answer(true)
        assertNull(cast.requests.value)
        assertEquals(listOf("test"), host.calls)
        test.advanceTimeBy(3_000)
        assertTrue(cast.tvTest.value?.phase is TvTest.Phase.Running)
        cast.cancelTest()
        test.advanceUntilIdle()
        assertFalse(cast.casting)
    }

    @Test fun theTvTestLeftOrKeptDuringTheQuestionNeverStarts() = world {
        google.inUse = { TvAnswer.Runs(youtube) }
        for (leave in listOf({ cast.closeTest() }, { cast.cancelTest(TvTestStop.Background) }, { cast.answerBusy(false) })) {
            assertTrue(cast.startTest(tv(), null) { null })
            test.runCurrent()
            assertNotNull(asked)
            leave()
            test.advanceUntilIdle()
            assertNull(asked)
            assertFalse(cast.casting)
            assertNull(cast.tvTest.value)
            nothingStarted()
        }
        assertEquals(emptyList<Int>(), notices())
    }

    @Test fun theTvTestAskedWhileConnectingIsStoppedNotFailedAndItsTimeIsLeftOut() = world {
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        assertTrue(cast.startTest(tv(castBusy = false), null) { null })
        test.advanceTimeBy(2_000)
        assertNotNull(asked)
        answer(false)
        test.advanceUntilIdle()
        assertEquals(TvTest.Phase.Stopped(TvTestStop.User), cast.tvTest.value?.phase)
        assertFalse(cast.casting)

        assertTrue(cast.startTest(tv(castBusy = false), null) { null })
        test.advanceTimeBy(2_000)
        answer(true)
        test.advanceUntilIdle()
        val done = cast.tvTest.value?.phase as TvTest.Phase.Done
        assertNull(done.result.report.connectMs)
        assertEquals(emptyList<Int>(), notices())
    }

    @Test fun cancelTakesTheQuestionAway() = world {
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv(castBusy = false))
        consent()
        cast.cancelConnect(); test.runCurrent()
        assertNull(asked)
        assertFalse(cast.casting)
        assertEquals("stop 0", host.calls.last())
        assertEquals(emptyList<Int>(), notices())
    }

    @Test fun allcastsOwnCastIsNeverAskedAbout() = world {
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv(castBusy = false))
        consent()
        answer(true)
        assertNotNull(cast.session.value)
        // Discovery now says the TV is in use: by this very cast.
        assertTrue(cast.switchToMedia()); test.runCurrent()
        assertNull(asked)
        assertEquals(true, cast.session.value?.isMedia)
        start(tv())
        assertNull(asked)
        consent()
        assertNull(asked)
        assertEquals(false, cast.session.value?.isMedia)
        assertEquals(0, google.asked)
    }

    /** The question about another TV leaves the cast that runs alone, whatever the answer. */
    @Test fun aRunningCastGoesOnWhileAnotherTvIsAskedAbout() = world {
        start(tv(castBusy = false))
        consent()
        google.inUse = { TvAnswer.Runs(youtube) }
        start(tv(id = "other", ip = "192.168.1.30"))
        assertEquals("other", asked?.deviceId)
        answer(false)
        assertEquals("tv", cast.session.value?.deviceId)
        assertEquals(emptyList<String>(), host.calls.filter { it.startsWith("stop") })
    }

    @Test fun aReconnectionNeverAsks() = world {
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv(castBusy = false))
        consent()
        answer(true)
        google.behaviour = { ctx ->
            assertTrue(ctx.reconnecting)
            ctx.replacing(RunningApp("Netflix", "CA5E8412"))?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection())
        }
        google.connections.last().link.value = LinkState.Lost(CastError.LinkLost("x"))
        test.advanceTimeBy(30_000); test.runCurrent()
        assertEquals(2, google.connects)
        assertNull(asked)
        assertNotNull(cast.session.value)
    }

    /** The AirPlay flag of the session Allcast just closed may linger. */
    @Test fun allcastsOwnAirPlaySessionIsNotTakenForAnother() = world {
        airPlay.inUse = { TvAnswer.Runs(RunningApp()) }
        start(tv(castBusy = false, airPlayBusy = false), protocol = Protocol.AirPlay)
        consent()
        cast.stopSession(); test.runCurrent()
        start(tv(castBusy = false, airPlayBusy = true))
        assertNull(asked)
        cast.cancelConnect(); test.runCurrent()
        test.advanceTimeBy(CastController.OWN_ECHO_MS); test.runCurrent()
        start(tv(castBusy = false, airPlayBusy = true))
        assertNotNull(asked)
    }

    /** Another sender took the TV: the session it says is active is theirs. */
    @Test fun anAirPlaySessionTheTvEndedMayBeAnothers() = world {
        airPlay.inUse = { TvAnswer.Runs(RunningApp()) }
        start(tv(castBusy = false, airPlayBusy = false), protocol = Protocol.AirPlay)
        consent()
        airPlay.connections.last().link.value = LinkState.Closed
        test.runCurrent()
        assertFalse(cast.casting)
        start(tv(castBusy = false, airPlayBusy = true))
        assertNotNull(asked)
    }

    /** A start of Allcast's that the TV did not play leaves its flag up for a while too. */
    @Test fun allcastsOwnFailedAirPlayStartIsNotTakenForAnother() = world {
        airPlay.inUse = { TvAnswer.Runs(RunningApp()) }
        airPlay.behaviour = { CastResult.Ok(FakeConnection(protocol = Protocol.AirPlay, mirrorResult = CastResult.Err(CastError.Failed("x")))) }
        google.behaviour = { CastResult.Err(CastError.Unreachable("x")) }
        start(tv(castBusy = false, airPlayBusy = false), protocol = Protocol.AirPlay)
        consent()
        assertFalse(cast.casting)
        start(tv(castBusy = false, airPlayBusy = true))
        assertNull(asked)
    }

    /** The cast a new start goes on with ends while Android's consent is open: somebody took the TV. */
    @Test fun aCastThatEndsDuringTheConsentNoLongerExcusesTheQuestion() = world {
        google.behaviour = { ctx -> ctx.replacing(null)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        start(tv(castBusy = false))
        consent()
        start(tv(castBusy = false))
        assertTrue(cast.requests.value is CastController.Request.Consent)
        google.behaviour = { ctx -> ctx.replacing(youtube)?.let { CastResult.Err(it) } ?: CastResult.Ok(FakeConnection()) }
        google.connections.last().link.value = LinkState.Closed
        test.runCurrent()
        assertNull(cast.session.value)
        consent()
        assertEquals("YouTube", asked?.app)
    }

    @Test fun aSecondTapWhileTheTvIsAskedChangesNothing() = world {
        google.inUse = { TvAnswer.Runs(youtube) }
        start(tv())
        start(tv())
        assertEquals(1, google.asked)
        answer(true)
        consent()
        assertNotNull(cast.session.value)
    }
}
