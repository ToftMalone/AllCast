package com.allcast.cast

import com.allcast.R
import com.allcast.capture.QualityPolicy.Rung
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.ScreenSource
import com.allcast.model.WifiLink
import com.allcast.protocol.airplay.LiveScreenMemory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** « Tester ma TV » through the casting core: its start, its every end, and that it is never taken for a cast. */
@OptIn(ExperimentalCoroutinesApi::class)
class TvTestControllerTest {
    private val tv = Device("tv", "TV du salon", DeviceKind.Tv, listOf(Endpoint(Protocol.GoogleCast, "192.168.1.20", 8009, setOf(Capability.Mirror))))
    private val wifi = WifiLink(-50, 5500, null, null)

    @After fun forget() { HevcMemory.clear(); LiveScreenMemory.clear() }

    private inner class World(val test: TestScope, val proto: CastControllerTest.FakeProtocol = CastControllerTest.FakeProtocol()) {
        val host = CastControllerTest.FakeHost { test.testScheduler.currentTime }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val journal = CastJournal(clock = { test.testScheduler.currentTime })
        val cast = CastController(host, CastRegistry(listOf(proto)), scope, journal = journal)
        val events = ArrayList<CastController.Event>()
        init { scope.launch { cast.events.collect { events += it } } }

        val phase get() = cast.tvTest.value?.phase
        val stop get() = (phase as? TvTest.Phase.Stopped)?.why

        fun start(run: Boolean = true) {
            assertTrue(cast.startTest(tv, null) { wifi })
            if (run) test.advanceTimeBy(3_000)
        }

        /** Nothing of the test is left: no cast, the capture stopped, the TV told, no page of a cast opened. */
        fun assertClean() {
            test.advanceUntilIdle()
            assertFalse(cast.casting)
            assertNull(cast.session.value)
            assertNull(cast.connect.value)
            assertNull(cast.pin.value)
            assertTrue(host.captures.all { it.closed })
            proto.connections.forEach { assertEquals("closed", it.calls.last()) }
            assertTrue(events.none { it is CastController.Event.ShowSession || it is CastController.Event.ShowConnecting || it is CastController.Event.SessionEnded })
        }
    }

    @Test fun itCastsMeasuresAndEndsByItself() = runTest {
        val w = World(this)
        w.start()
        assertTrue(w.phase is TvTest.Phase.Running)
        // Never a cast for what shows one.
        assertNull(w.cast.session.value)
        assertNull(w.cast.connect.value)
        assertEquals(listOf("test"), w.host.calls)
        assertEquals(listOf("mirror"), w.proto.connections.single().calls)
        w.assertClean()
        val r = (w.phase as TvTest.Phase.Done).result
        assertEquals(TvTestVerdict.VeryGood, r.verdict)
        assertEquals(Rung(1080, 60), r.best)
        assertEquals(wifi, r.report.wifi)
        assertNotNull(r.report.connectMs)
        assertTrue(testScheduler.currentTime in 17_000..22_000)
        assertTrue(w.events.none { it is CastController.Event.Notice })
        assertTrue(w.journal.text().contains("TV test 1080p60: Held"))
        // Gone with its page.
        w.cast.closeTest()
        assertNull(w.cast.tvTest.value)
    }

    @Test fun refusedWhileACastRunsOrATestAlready() = runTest {
        val w = World(this)
        assertTrue(w.cast.startMirroring(tv, ScreenSource.Media))
        advanceTimeBy(2_000)
        assertNotNull(w.cast.session.value)
        assertFalse(w.cast.startTest(tv, null) { null })
        // Closing the test's page leaves the cast alone.
        w.cast.closeTest()
        w.cast.cancelTest(TvTestStop.Background)
        runCurrent()
        assertNotNull(w.cast.session.value)
        w.cast.stopSession()
        advanceUntilIdle()
        w.start()
        assertFalse(w.cast.startTest(tv, null) { null })
        w.cast.cancelTest()
        advanceUntilIdle()
    }

    @Test fun cancelledWhileItRunsOrConnects() = runTest {
        val w = World(this)
        w.start()
        w.cast.cancelTest()
        assertEquals(TvTestStop.User, w.stop)
        w.assertClean()

        val gate = CompletableDeferred<Unit>()
        val slow = World(this, CastControllerTest.FakeProtocol(behaviour = { gate.await(); CastResult.Ok(CastControllerTest.FakeConnection()) }))
        slow.start()
        assertEquals(TvTest.Phase.Connecting, slow.phase)
        slow.cast.cancelTest(TvTestStop.Background)
        assertEquals(TvTestStop.Background, slow.stop)
        slow.assertClean()
    }

    /** The notification's « Arrêter » is the one stop of every cast. */
    @Test fun theNotificationsStopEndsIt() = runTest {
        val w = World(this)
        w.start()
        w.cast.stopSession()
        w.assertClean()
        assertEquals(TvTestStop.User, w.stop)
    }

    /** « Arrêter » too tells the TV first: the connection's coroutines still run when it stops the picture. */
    @Test fun theNotificationsStopTellsTheTvBeforeCuttingTheConnection() = runTest {
        var alive: Boolean? = null
        val w = World(this, CastControllerTest.FakeProtocol(behaviour = { ctx ->
            val c = CastControllerTest.FakeConnection()
            CastResult.Ok(object : CastConnection by c {
                override suspend fun stopMirroring() { alive = ctx.scope.isActive; c.stopMirroring() }
            })
        }))
        w.start()
        assertTrue(w.phase is TvTest.Phase.Running)
        w.cast.stopSession()
        w.assertClean()
        assertEquals(true, alive)
    }

    @Test fun aCallTheLockAndHeatEndIt() = runTest {
        val call = World(this)
        call.start()
        call.host.phone.inCall.value = true
        runCurrent()
        assertEquals(TvTestStop.Call, call.stop)
        call.assertClean()

        val lock = World(this)
        lock.start()
        lock.host.phone.locked.value = true
        runCurrent()
        assertEquals(TvTestStop.Locked, lock.stop)
        lock.assertClean()

        val hot = World(this)
        hot.start()
        advanceTimeBy(6_000)
        hot.host.phone.thermal.value = ThermalGovernor.SEVERE
        hot.assertClean()
        assertEquals(TvTestLimit.Heat, (hot.phase as TvTest.Phase.Done).result.limit)

        val already = World(this)
        already.host.phone.thermal.value = ThermalGovernor.SEVERE
        already.start()
        assertEquals(TvTestStop.Hot, already.stop)
        already.assertClean()
        assertTrue(already.host.calls.none { it == "test" })
    }

    /** No reconnection: what was measured, and that the TV was lost. */
    @Test fun aLinkLostOrClosedByTheTv() = runTest {
        val w = World(this)
        w.start()
        advanceTimeBy(5_000)
        w.proto.connections.single().link.value = LinkState.Lost(CastError.Unreachable("gone"))
        w.assertClean()
        val r = (w.phase as TvTest.Phase.Done).result
        assertEquals(TvTestVerdict.Lost, r.verdict)
        assertEquals(listOf(Rung(720, 30)), r.report.steps.map { it.rung })
        assertEquals(1, w.proto.connects)

        val closed = World(this)
        closed.start()
        closed.proto.connections.single().link.value = LinkState.Closed
        closed.assertClean()
        assertEquals(TvTestStop.ByTv, closed.stop)
    }

    @Test fun aFailureIsSaidOnThePageOnly() = runTest {
        val w = World(this, CastControllerTest.FakeProtocol(behaviour = { CastResult.Err(CastError.Unreachable("no")) }))
        w.start()
        assertEquals(R.string.cast_error_unreachable, (w.phase as TvTest.Phase.Failed).error.message)
        w.assertClean()
        assertTrue(w.events.none { it is CastController.Event.Notice })

        val dead = World(this)
        dead.start()
        dead.host.capture!!.ended.value = CastError.CaptureFailed("encoder")
        runCurrent()
        assertEquals(TvTestStop.Capture, dead.stop)
        advanceUntilIdle()
    }

    @Test fun theTvsCodeThenTheTestGoesOn() = runTest {
        var code: String? = null
        val asks = CastControllerTest.FakeProtocol(behaviour = { ctx ->
            code = ctx.requestPin(1)
            if (code == null) CastResult.Err(CastError.PairingCancelled) else CastResult.Ok(CastControllerTest.FakeConnection())
        })
        val w = World(this, asks)
        w.start()
        assertTrue(CastController.Event.ShowPin("tv") in w.events)
        assertNotNull(w.cast.pin.value)
        assertTrue(w.cast.submitPin("1234"))
        w.assertClean()
        assertEquals("1234", code)
        // The time spent typing is not the TV's.
        assertNull((w.phase as TvTest.Phase.Done).result.report.connectMs)

        // The code screen closed.
        w.start()
        w.cast.cancelConnect()
        w.assertClean()
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertEquals(TvTestStop.User, w.stop)

        // A call while the code is asked: its screen closes too.
        w.events.clear()
        w.start()
        w.host.phone.inCall.value = true
        w.assertClean()
        assertTrue(CastController.Event.LeaveCastFlow in w.events)
        assertEquals(TvTestStop.Call, w.stop)
    }

    /** What the overload of a test teaches is not kept for the next cast; what was known before it is. */
    @Test fun itLeavesNoMarkOnTheNextCast() = runTest {
        HevcMemory.receiverFailed("other", "before")
        LiveScreenMemory.refuse("other", "before")
        val w = World(this)
        w.start()
        HevcMemory.receiverFailed("tv", "too slow")
        HevcMemory.encoderFailed("too slow")
        LiveScreenMemory.refuse("tv", "too slow")
        w.assertClean()
        assertNull(HevcMemory.receiverFailure("tv"))
        assertNull(HevcMemory.encoderFailure())
        assertNull(LiveScreenMemory.refused("tv"))
        assertNotNull(HevcMemory.receiverFailure("other"))
        assertNotNull(LiveScreenMemory.refused("other"))
    }

    /** A cast started right after a test waits until the TV was told of its end. */
    @Test fun theNextCastWaitsForItsTeardown() = runTest {
        val gate = CompletableDeferred<Unit>()
        val w = World(this, CastControllerTest.FakeProtocol(behaviour = { CastResult.Ok(CastControllerTest.FakeConnection(closeGate = gate)) }))
        w.start()
        w.cast.closeTest()
        assertTrue(w.cast.startMirroring(tv, ScreenSource.Media))
        advanceTimeBy(1_000)
        assertEquals(1, w.proto.connects)
        gate.complete(Unit)
        advanceTimeBy(1_000)
        assertEquals(2, w.proto.connects)
        assertNotNull(w.cast.session.value)
        assertNull(w.cast.tvTest.value)
        w.cast.stopSession()
        advanceUntilIdle()
    }
}
