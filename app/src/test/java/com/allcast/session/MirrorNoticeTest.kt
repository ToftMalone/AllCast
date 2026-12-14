package com.allcast.session

import com.allcast.model.ConnectState
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The notification is posted on a change only; the tile's modes; the Wi-Fi lock while the TV is lost. */
class MirrorNoticeTest {
    private val live = ScreenSession("tv", Protocol.GoogleCast, ScreenSource.WholeScreen, startedAt = 1_000)

    @Test fun postsOnlyWhenWhatItShowsChanges() = runTest {
        val sessions = MutableSharedFlow<ScreenSession?>()
        val posted = ArrayList<MirrorNotice>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { MirrorNotice.follow(sessions) { listOf("TV") }.toList(posted) }
        runCurrent()
        // A minute of figures, once a second: one post.
        for (i in 1..60) sessions.emit(live.copy(stats = SessionStats(1080, i % 31, 4.0)))
        // Protected content shows the same.
        sessions.emit(live.copy(status = SessionStatus.Protected))
        assertEquals(1, posted.size)
        assertEquals(1_000L, posted[0].clockBase)
        // Paused for a call: one post, the time frozen.
        val call = live.copy(status = SessionStatus.Paused, pauseReason = PauseReason.Call, pausedSince = 11_000)
        sessions.emit(call)
        sessions.emit(call.copy(stats = SessionStats(fps = 0)))
        assertEquals(2, posted.size)
        assertNull(posted[1].clockBase)
        assertEquals(10_000L, posted[1].frozenMs)
        // Resumed after 5 s: the clock counts from 5 s later.
        sessions.emit(live.copy(pausedTotalMs = 5_000))
        assertEquals(3, posted.size)
        assertEquals(6_000L, posted[2].clockBase)
        // Lost: one post; then the reconnection attempts (« Reconnexion… »): one more, whatever their number.
        for (r in 0..5) sessions.emit(live.copy(status = SessionStatus.Lost, pausedTotalMs = 5_000).updateTv("tv") { it.copy(link = com.allcast.model.TvLinkState.Lost, retry = r) })
        assertEquals(5, posted.size)
        assertFalse(posted[3].retrying)
        assertTrue(posted[4].retrying)
        // No session: nothing posted (the service takes the notification down).
        sessions.emit(null)
        assertEquals(5, posted.size)
        job.cancel()
    }

    @Test fun actionsFollowTheState() {
        assertTrue(MirrorNotice.of(live, "TV").canToggle)
        for (r in listOf(PauseReason.User, PauseReason.Call)) {
            assertTrue(MirrorNotice.of(live.copy(status = SessionStatus.Paused, pauseReason = r, pausedSince = 2_000), "TV").canToggle)
        }
        for (r in listOf(PauseReason.Locked, PauseReason.Heat, PauseReason.Hidden)) {
            assertFalse(MirrorNotice.of(live.copy(status = SessionStatus.Paused, pauseReason = r, pausedSince = 2_000), "TV").canToggle)
        }
        assertFalse(MirrorNotice.of(live.copy(status = SessionStatus.Lost), "TV").canToggle)
    }

    @Test fun theHighPerformanceWifiLockGoesOnlyOnceTheAttemptsAreOver() {
        assertTrue(MirrorNotice.wifiHighPerf(live))
        assertTrue(MirrorNotice.wifiHighPerf(live.copy(status = SessionStatus.Paused)))
        assertTrue(MirrorNotice.wifiHighPerf(live.copy(status = SessionStatus.Lost).updateTv("tv") { it.copy(link = com.allcast.model.TvLinkState.Lost, retry = 3) }))
        assertFalse(MirrorNotice.wifiHighPerf(live.copy(status = SessionStatus.Lost).updateTv("tv") { it.copy(link = com.allcast.model.TvLinkState.Lost, retry = 0) }))
    }

    @Test fun tileModes() {
        assertEquals(TileMode.Idle, TileMode.of(null, null))
        assertEquals(TileMode.Connecting, TileMode.of(ConnectState("tv", Protocol.GoogleCast, 1), null))
        assertEquals(TileMode.Casting, TileMode.of(null, live))
        assertEquals(TileMode.Casting, TileMode.of(null, live.copy(status = SessionStatus.Paused)))
        assertEquals(TileMode.Lost, TileMode.of(null, live.copy(status = SessionStatus.Lost)))
    }

    @Test fun aPrivateAppIsNamedOnlyWhileItHoldsThePause() {
        val private = live.copy(status = SessionStatus.Paused, pauseReason = PauseReason.Private, pausedSince = 2_000, privateApp = "Ma Banque")
        val n = MirrorNotice.of(private, "TV")
        assertEquals("Ma Banque", n.privateApp)
        assertFalse(n.canToggle)
        // Another reason shown (the heat first): the name is not carried.
        assertNull(MirrorNotice.of(private.copy(pauseReason = PauseReason.Heat), "TV").privateApp)
        assertNull(MirrorNotice.of(live.copy(privateApp = "Ma Banque"), "TV").privateApp)
    }

    @Test fun theReasonShownPutsThePrivateAppAfterTheHeat() {
        assertEquals(PauseReason.Heat, PauseReason.shown(setOf(PauseReason.Private, PauseReason.Heat)))
        assertEquals(PauseReason.Private, PauseReason.shown(setOf(PauseReason.Private, PauseReason.Call, PauseReason.Locked, PauseReason.User)))
        assertEquals(PauseReason.Call, PauseReason.shown(setOf(PauseReason.Call, PauseReason.Hidden, PauseReason.User)))
        assertNull(PauseReason.shown(emptySet()))
    }

    @Test fun everyPauseHasItsCard() {
        assertEquals(com.allcast.model.TvCard.Paused, com.allcast.model.TvCard.forPause(PauseReason.User))
        assertEquals(com.allcast.model.TvCard.Paused, com.allcast.model.TvCard.forPause(PauseReason.Call))
        assertEquals(com.allcast.model.TvCard.Locked, com.allcast.model.TvCard.forPause(PauseReason.Locked))
        assertEquals(com.allcast.model.TvCard.Hidden, com.allcast.model.TvCard.forPause(PauseReason.Hidden))
        assertEquals(com.allcast.model.TvCard.Heat, com.allcast.model.TvCard.forPause(PauseReason.Heat))
        assertEquals(com.allcast.model.TvCard.Private, com.allcast.model.TvCard.forPause(PauseReason.Private))
    }

    @Test fun twoTvsAreNamedAndOneLostIsSaid() {
        val two = ScreenSession(
            listOf(com.allcast.model.SessionTv("tv", Protocol.GoogleCast), com.allcast.model.SessionTv("kitchen", Protocol.AirPlay)),
            ScreenSource.WholeScreen, 1_000,
        )
        val n = MirrorNotice.of(two, listOf("TV du salon – Philips", "Cuisine"))
        assertEquals(listOf("TV du salon – Philips", "Cuisine"), n.names)
        assertEquals(null, n.oneLost)
        val lost = two.updateTv("kitchen") { it.copy(link = com.allcast.model.TvLinkState.Lost, retry = 2) }
        val l = MirrorNotice.of(lost, listOf("TV du salon", "Cuisine"))
        assertEquals("Cuisine", l.oneLost)
        assertTrue(l.oneRetrying)
        assertTrue(l.canToggle)
        val forGood = MirrorNotice.of(lost.updateTv("kitchen") { it.copy(retry = 0) }, listOf("TV du salon", "Cuisine"))
        assertFalse(forGood.oneRetrying)
        // Both lost: the session's own Lost, not « one lost ».
        val both = lost.updateTv("tv") { it.copy(link = com.allcast.model.TvLinkState.Lost) }.copy(status = SessionStatus.Lost)
        assertEquals(null, MirrorNotice.of(both, listOf("TV du salon", "Cuisine")).oneLost)
        assertTrue(MirrorNotice.of(both, listOf("TV du salon", "Cuisine")).retrying)
    }
}
