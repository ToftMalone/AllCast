package com.allcast.capture.media

import com.allcast.capture.media.PlayerState.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A video's states: when its clock starts, stops and ends. */
class PlayerStateTest {
    private var now = 1_000_000_000L
    private val told = ArrayList<PlayerState.Told>()
    private fun state(sound: Boolean = true, durationUs: Long = 10_000_000) =
        PlayerState(durationUs, sound, { now }).also { it.onChange = told::add }
    private fun ms(n: Long) { now += n * 1_000_000 }
    private fun PlayerState.settled() = apply {
        val n = job()!!.number
        pictureShown(n)
        soundReady(n)
    }

    @Test fun theClockWaitsForThePictureAndTheSound() {
        val s = state()
        s.begin(0, true)
        assertTrue(s.told().run { playing && seeking })
        val n = s.job()!!.number
        s.soundReady(n)
        ms(300)
        s.tick()
        assertNull(s.clock.dueNs(0))
        s.pictureShown(n)
        // Both together, 20 ms later.
        assertEquals(now + 20_000_000, s.clock.dueNs(0))
        assertFalse(s.told().seeking)
        ms(1_020)
        assertEquals(1_000_000L, s.told().positionUs)
    }

    @Test fun theSoundIsWaitedForHalfASecondAtMost() {
        val s = state()
        s.begin(0, true)
        s.pictureShown(s.job()!!.number)
        ms(499)
        s.tick()
        assertNull(s.clock.dueNs(0))
        ms(1)
        s.tick()
        assertEquals(now + 20_000_000, s.clock.dueNs(0))
        // None to wait for: at once. Nor when it is lost, or has already ended.
        assertEquals(false, state(sound = false).run { begin(0, true); pictureShown(job()!!.number); told().seeking })
        assertEquals(false, state().run { begin(0, true); pictureShown(job()!!.number); soundLost(); told().seeking })
        assertEquals(false, state().run { begin(0, true); soundEnded(job()!!.number, 0); pictureShown(job()!!.number); told().seeking })
    }

    @Test fun pausedAndGoingOn() {
        val s = state()
        s.begin(0, true)
        s.settled()
        ms(2_020)
        s.pause()
        ms(60_000)
        assertEquals(2_000_000L, s.told().positionUs)
        assertFalse(s.told().playing)
        assertEquals(Turn.Later, s.turn(s.job()!!.number, 0))
        s.play()
        ms(520)
        assertEquals(2_500_000L, s.told().positionUs)
        // Twice changes nothing.
        s.play()
        ms(500)
        assertEquals(3_000_000L, s.told().positionUs)
    }

    @Test fun aVideoOpenedDuringAPauseShowsItsPictureAndStands() {
        val s = state()
        s.begin(4_000_000, false)
        assertEquals(4_000_000L, s.job()!!.atUs)
        s.settled()
        ms(5_000)
        s.tick()
        assertEquals(PlayerState.Told(playing = false, seeking = false, ended = false, positionUs = 4_000_000, hasSound = true), s.told())
        s.play()
        ms(1_020)
        assertEquals(5_000_000L, s.told().positionUs)
    }

    @Test fun theLastOfTenSeeksWins() {
        val s = state()
        s.begin(0, true)
        val old = s.job()!!.number
        for (i in 1..10) s.seek(i * 500_000L)
        val j = s.job()!!
        assertEquals(5_000_000L, j.atUs)
        // What is still said of the ones before is not heard.
        s.pictureShown(old)
        s.soundReady(old)
        s.picturesEnded(j.number - 1, 0)
        assertTrue(s.told().seeking)
        assertEquals(Turn.Never, s.turn(j.number - 1, 0))
        assertEquals(5_000_000L, s.told().positionUs)
        s.settled()
        ms(1_020)
        assertEquals(6_000_000L, s.told().positionUs)
        assertTrue(s.told().playing)
    }

    @Test fun seeksStayInTheVideo() {
        val s = state()
        s.begin(0, false)
        s.seek(-5)
        assertEquals(0L, s.job()!!.atUs)
        s.seek(99_000_000)
        assertEquals(10_000_000L, s.job()!!.atUs)
        // A length the file does not say sets no end.
        assertEquals(99_000_000L, state(durationUs = 0).run { begin(0, false); seek(99_000_000); job()!!.atUs })
    }

    @Test fun pausedDuringASeekItStaysThere() {
        val s = state()
        s.begin(0, true)
        s.settled()
        s.seek(3_000_000)
        s.pause()
        s.settled()
        ms(1_000)
        s.tick()
        assertEquals(3_000_000L, s.told().positionUs)
        assertFalse(s.told().playing)
        // And the other way round.
        s.seek(6_000_000)
        s.play()
        s.settled()
        ms(1_020)
        assertEquals(7_000_000L, s.told().positionUs)
    }

    @Test fun endedOnceBothRanOutThenFromTheStart() {
        val s = state()
        s.begin(9_000_000, true)
        val n = s.job()!!.number
        s.settled()
        s.picturesEnded(n, 9_500_000)
        ms(900)
        s.tick()
        assertFalse("the sound goes on", s.told().ended)
        s.soundEnded(n, 9_900_000)
        s.tick()
        assertFalse(s.told().ended)
        ms(30)
        s.tick()
        assertEquals(PlayerState.Told(playing = false, seeking = false, ended = true, positionUs = 10_000_000, hasSound = true), s.told())
        s.play()
        assertEquals(0L, s.job()!!.atUs)
        assertTrue(s.told().run { playing && !ended })
        // Ended, then moved: it stands there until played.
        s.seek(9_950_000)
        s.settled()
        s.job()!!.number.let { s.picturesEnded(it, 9_990_000); s.soundEnded(it, 9_990_000) }
        ms(100)
        s.tick()
        assertTrue(s.told().ended)
        s.seek(2_000_000)
        assertTrue(s.told().run { !playing && !ended })
        s.play()
        assertEquals(2_000_000L, s.job()!!.atUs)
    }

    @Test fun anotherDecoderTakesItWhereItIs() {
        val s = state()
        s.begin(0, true)
        s.settled()
        ms(3_020)
        s.again()
        assertEquals(3_000_000L, s.job()!!.atUs)
        assertTrue(s.told().run { playing && seeking })
    }

    @Test fun toldNowAndThenWhileItPlays() {
        val s = state(durationUs = 60_000_000)
        s.begin(0, true)
        s.settled()
        told.clear()
        repeat(100) { ms(100); s.tick() }
        assertEquals(2, told.size)
        s.pause()
        told.clear()
        repeat(100) { ms(100); s.tick() }
        assertTrue(told.isEmpty())
    }

    @Test fun overFromEveryState() {
        val states = listOf<PlayerState.() -> Unit>(
            {}, { begin(0, true) }, { begin(0, true); settled() }, { begin(0, true); settled(); pause() }, { begin(0, true); settled(); seek(5) },
            { begin(9_990_000, true); settled(); picturesEnded(1, 0); soundEnded(1, 0); ms(500); tick() },
        )
        for (go in states) {
            val s = state()
            s.go()
            assertTrue(s.over())
            assertFalse("once", s.over())
            told.clear()
            s.play()
            s.seek(1)
            s.tick()
            s.pictureShown(1)
            // Nothing is waited for.
            s.await(s.serial())
            assertNull(s.job())
            assertNull(s.clock.dueNs(0))
            assertTrue(told.isEmpty())
        }
    }
}
