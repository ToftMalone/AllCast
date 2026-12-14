package com.allcast.session

import com.allcast.model.PrivateGuard
import com.allcast.model.Protocol
import com.allcast.model.ProtocolOrigin
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import com.allcast.model.SessionTv
import com.allcast.model.SyncApply
import com.allcast.model.TvLinkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A session of one TV or two: the one-TV constructor, the first TV's fields, one TV changed alone. */
class ScreenSessionTest {
    @Test fun theOneTvConstructorBuildsTheFirstTv() {
        val s = ScreenSession(
            "tv", Protocol.AirPlay, ScreenSource.WholeScreen, 1_000, status = SessionStatus.Lost, retry = 2,
            soundSync = SyncApply.Unsupported, origin = ProtocolOrigin.Picked, stats = SessionStats(latencyMs = 90),
            tvCard = true, privateGuard = PrivateGuard.Watching, privateApp = "Ma Banque",
        )
        assertEquals(1, s.tvs.size)
        val tv = s.tvs.single()
        assertEquals(SessionTv("tv", Protocol.AirPlay, ProtocolOrigin.Picked, TvLinkState.Lost, retry = 2, soundSync = SyncApply.Unsupported, latencyMs = 90), tv)
        assertEquals("tv", s.deviceId)
        assertEquals(Protocol.AirPlay, s.protocol)
        assertEquals(ProtocolOrigin.Picked, s.origin)
        assertEquals(2, s.retry)
        assertEquals(SyncApply.Unsupported, s.soundSync)
        assertTrue(s.retrying)
        assertEquals(true, s.tvCard)
        assertEquals(PrivateGuard.Watching, s.privateGuard)
        assertEquals("Ma Banque", s.privateApp)
    }

    @Test fun oneTvChangesAlone() {
        val s = ScreenSession(
            listOf(SessionTv("tv", Protocol.GoogleCast), SessionTv("kitchen", Protocol.AirPlay, delayed = true)),
            ScreenSource.WholeScreen, 0,
        )
        val t = s.updateTv("kitchen") { it.copy(link = TvLinkState.Lost, retry = 1) }
        assertEquals(TvLinkState.Live, t.tvs[0].link)
        assertEquals(TvLinkState.Lost, t.tvs[1].link)
        // The first TV's fields are the first TV's.
        assertEquals(0, t.retry)
        assertTrue(t.retrying)
        assertSame(s, s.updateTv("other") { it.copy(retry = 3) })
        assertFalse(s.retrying)
        assertEquals(Protocol.AirPlay, s.tv("kitchen")?.protocol)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aSessionHasATv() {
        ScreenSession(emptyList(), ScreenSource.WholeScreen, 0)
    }
}
