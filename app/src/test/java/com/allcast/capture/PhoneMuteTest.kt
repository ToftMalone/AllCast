package com.allcast.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's mute while its sound goes to the TV: [VolumeKeeper] (save, mute, give back) and [PhoneMute] (when). */
class PhoneMuteTest {
    /** STREAM_MUSIC as Android behaves: a volume set above 0 unmutes; unmuting keeps the index. */
    private class FakeVolume(var i: Int = 7, var m: Boolean = false, override val fixed: Boolean = false) : MediaVolume {
        val calls = ArrayList<String>()
        /** Android ignores ADJUST_MUTE (as with Do Not Disturb on some builds). */
        var refuseMute = false
        override fun index() = i
        override fun muted() = m
        override fun lowestAudible() = 1
        override fun mute() { calls += "mute"; if (!refuseMute) m = true }
        override fun blocked() = if (refuseMute) "Do Not Disturb is on (priority only)" else null
        override fun unmute() { calls += "unmute"; m = false }
        override fun set(index: Int) { calls += "set $index"; i = index; if (index > 0) m = false }
    }

    private class FakeStore : SavedVolumeStore {
        var saved: SavedVolume? = null
        override fun load() = saved
        override fun save(v: SavedVolume) { saved = v }
        override fun clear() { saved = null }
    }

    private val volume = FakeVolume()
    private val store = FakeStore()
    private val keeper = VolumeKeeper(volume, store)
    private val notes = ArrayList<String>()
    private var t = 0L
    private fun mute() = PhoneMute(keeper, { notes += it }) { t }

    @Test fun muteSavesThenGivesBack() {
        val r = keeper.hold("a", PhoneQuiet.Muted)
        assertTrue(r.detail, r.quiet)
        assertTrue(volume.m)
        assertEquals(SavedVolume(7, false, PhoneQuiet.Muted), store.saved)
        assertTrue(keeper.release("a")!!.startsWith("phone media volume given back: 7"))
        assertFalse(volume.m)
        assertEquals(7, volume.i)
        assertNull(store.saved)
    }

    /** Two captures (one replacing the other): the old one's late release does not unmute the new one's cast. */
    @Test fun holdersAreCounted() {
        keeper.hold("old", PhoneQuiet.Muted)
        keeper.hold("new", PhoneQuiet.Muted)
        assertNull(keeper.release("old"))
        assertTrue(volume.m)
        assertTrue(keeper.release("new") != null)
        assertFalse(volume.m)
        // A second release of the same owner does nothing.
        assertNull(keeper.release("new"))
    }

    @Test fun lowestStepAndBack() {
        keeper.hold("a", PhoneQuiet.Muted)
        val r = keeper.hold("a", PhoneQuiet.Lowest)
        assertTrue(r.detail, r.quiet)
        assertEquals(1, volume.i)
        assertFalse(volume.m)
        assertEquals(PhoneQuiet.Lowest, store.saved!!.mode)
        keeper.release("a")
        assertEquals(7, volume.i)
        assertFalse(volume.m)
    }

    /** A phone already muted by its user stays muted after the cast. */
    @Test fun mutedBeforeStaysMuted() {
        volume.m = true
        keeper.hold("a", PhoneQuiet.Muted)
        keeper.release("a")
        assertTrue(volume.m)
        assertFalse(volume.calls.contains("unmute"))
    }

    /** The user turned the volume up during the cast: Allcast leaves it as it is. */
    @Test fun userChangeIsKept() {
        keeper.hold("a", PhoneQuiet.Muted)
        volume.set(10)
        keeper.release("a")
        assertEquals(10, volume.i)
        assertFalse(volume.m)
    }

    /** A process that died with the phone muted: the next start gives the volume back (the saved copy is persisted). */
    @Test fun crashRestore() {
        keeper.hold("a", PhoneQuiet.Muted)
        val next = VolumeKeeper(volume, store)
        assertTrue(next.restoreSaved() != null)
        assertFalse(volume.m)
        assertNull(next.restoreSaved())
    }

    /** The process going (a crash, the service destroyed): the volume comes back at once, a hold left or not. */
    @Test fun restoreNowGivesTheVolumeBackWhoeverHoldsIt() {
        keeper.hold("a", PhoneQuiet.Muted)
        keeper.hold("b", PhoneQuiet.Muted)
        assertTrue(volume.m)
        assertTrue(keeper.restoreNow() != null)
        assertFalse(volume.m)
        assertFalse(keeper.held())
        assertNull(store.saved)
        // A late release of a hold that is gone does nothing.
        assertNull(keeper.release("a"))
        assertNull(keeper.restoreNow())
    }

    @Test fun fixedVolumeIsNotTouched() {
        val fixed = FakeVolume(fixed = true)
        val k = VolumeKeeper(fixed, store)
        val r = k.hold("a", PhoneQuiet.Muted)
        assertFalse(r.quiet)
        assertTrue(fixed.calls.isEmpty())
        assertNull(store.saved)
    }

    /** No real sound captured (an app that forbids capture, nothing playing): the phone is never muted. */
    @Test fun waitsForRealSound() {
        val m = mute()
        m.update(true, "")
        repeat(100) { m.onFrame(0) }
        assertFalse(volume.m)
        assertEquals(PhoneMute.State.Waiting, m.state)
        m.onFrame(3000)
        assertTrue(volume.m)
        assertEquals(PhoneMute.State.Checking, m.state)
        // The capture's buffers still hold sound from before the mute: it does not prove anything yet.
        t += 100
        m.onFrame(2500)
        assertEquals(PhoneMute.State.Checking, m.state)
        t = PhoneMute.SETTLE_MS
        m.onFrame(2500)
        assertEquals(PhoneMute.State.Quiet, m.state)
        assertTrue(notes.toString(), notes.any { it.startsWith("phone muted, and the capture still hears the sound") })
        m.close()
        assertFalse(volume.m)
        assertTrue(notes.toString(), notes.last().startsWith("phone media volume given back") && notes.last().contains(": cast ended; the phone was made quiet 1×"))
    }

    /** Not wanted (setting off, no permission, no protocol carrying the sound, paused): nothing changes. */
    @Test fun notWantedNeverMutes() {
        val m = mute()
        m.update(false, "no protocol carries the sound")
        m.onFrame(3000)
        assertFalse(volume.m)
        assertTrue(volume.calls.isEmpty())
    }

    /** The sound stops going to the TV (paused, the protocol fell back to one without sound): the volume comes back. */
    @Test fun givenBackWhenNoLongerWanted() {
        val m = mute()
        m.update(true, "")
        m.onFrame(3000)
        t += 50
        m.onFrame(3000)
        m.update(false, "cast paused")
        assertFalse(volume.m)
        assertTrue(notes.last().endsWith(": cast paused"))
        // And again once it is wanted and heard.
        m.update(true, "")
        m.onFrame(3000)
        assertTrue(volume.m)
        m.close()
        assertFalse(volume.m)
    }

    /**
     * A build where the mute silences the capture too: silence for [PhoneMute.CHECK_MS] after muting moves the phone to
     * its lowest step; the capture hears the sound again there, so it stays.
     */
    @Test fun muteThatSilencesTheCaptureFallsBackToTheLowestStep() {
        val m = mute()
        m.update(true, "")
        m.onFrame(3000)
        t += PhoneMute.CHECK_MS - 1
        m.onFrame(0)
        assertTrue(volume.m)
        t += 1
        m.onFrame(0)
        assertFalse(volume.m)
        assertEquals(1, volume.i)
        assertEquals(PhoneMute.State.Checking, m.state)
        t += PhoneMute.SETTLE_MS
        m.onFrame(2000)
        assertEquals(PhoneMute.State.Quiet, m.state)
        m.close()
        assertEquals(7, volume.i)
        assertFalse(volume.m)
    }

    /**
     * Silent at the lowest step too: the volume is given back and tried again at the next real sound (the silence may
     * only have been the sound stopping); after [PhoneMute.MAX_FAILURES] rounds the phone keeps its volume.
     */
    @Test fun givesUpWhenEveryWaySilencesTheCapture() {
        val m = mute()
        m.update(true, "")
        repeat(PhoneMute.MAX_FAILURES) { round ->
            m.onFrame(3000)
            assertTrue(volume.m)
            t += PhoneMute.CHECK_MS
            m.onFrame(0)
            t += PhoneMute.CHECK_MS
            m.onFrame(0)
            assertFalse(volume.m)
            assertEquals(7, volume.i)
            assertEquals(if (round < PhoneMute.MAX_FAILURES - 1) PhoneMute.State.Waiting else PhoneMute.State.GaveUp, m.state)
        }
        assertEquals(PhoneMute.State.GaveUp, m.state)
        assertEquals(7, volume.i)
        assertFalse(volume.m)
        assertNull(store.saved)
        m.onFrame(3000)
        assertFalse(volume.m)
    }

    @Test fun userTurningTheVolumeUpIsNotedOnce() {
        val m = mute()
        m.update(true, "")
        m.onFrame(3000)
        t += PhoneMute.SETTLE_MS
        m.onFrame(3000)
        m.tick()
        assertFalse(notes.any { it.startsWith("phone volume turned up") })
        // Past the grace after the mute: the user's own doing (seen on two ticks in a row).
        t += PhoneMute.GRACE_MS
        volume.unmute()
        m.tick()
        assertFalse(notes.any { it.startsWith("phone volume turned up") })
        m.tick()
        assertEquals(1, notes.count { it.startsWith("phone volume turned up") })
        assertFalse(volume.m)
        assertNull(store.saved)
        // Not made quiet again for the rest of the capture, even after a silence and new sound.
        repeat(10) { t += 1000; m.onFrame(0) }
        m.onFrame(3000)
        assertFalse(volume.m)
        assertFalse(keeper.held())
    }

    /**
     * Sound captured, phone muted, then only silence (an app that forbids capture now plays, or the capture stopped):
     * the volume comes back so that the phone is heard rather than nothing; the next real sound mutes it again.
     */
    @Test fun longSilenceWhileQuietGivesTheVolumeBack() {
        val m = mute()
        m.update(true, "")
        m.onFrame(3000)
        t += PhoneMute.SETTLE_MS
        m.onFrame(3000)
        assertEquals(PhoneMute.State.Quiet, m.state)
        // A short gap keeps it quiet.
        repeat(3) { t += 1000; m.onFrame(0) }
        m.onFrame(3000)
        assertTrue(volume.m)
        t += 1
        m.onFrame(0)
        t += PhoneMute.QUIET_SILENCE_MS
        m.onFrame(0)
        assertFalse(volume.m)
        assertEquals(7, volume.i)
        assertEquals(PhoneMute.State.Waiting, m.state)
        assertTrue(notes.last(), notes.last().startsWith("only silence captured"))
        m.onFrame(3000)
        assertTrue(volume.m)
        m.close()
        assertFalse(volume.m)
    }

    /** Many mute rounds do not flood the journal; the volume given back at the end is still noted. */
    @Test fun linesAreLimited() {
        val m = mute()
        m.update(true, "")
        repeat(100) {
            m.onFrame(3000)
            t += PhoneMute.SETTLE_MS
            m.onFrame(3000)
            t += 1; m.onFrame(0)
            t += PhoneMute.QUIET_SILENCE_MS; m.onFrame(0)
        }
        m.onFrame(3000)
        m.close()
        assertTrue(notes.size.toString(), notes.size <= PhoneMute.MAX_LINES + 2)
        assertTrue(notes.last(), notes.last().startsWith("phone media volume given back"))
        assertFalse(volume.m)
    }

    @Test fun levelLog() {
        val lines = ArrayList<String>()
        val log = SoundLevelLog({ lines += it }) { t }
        t = 0
        repeat(5) { log.onFrame(0); t += 1000 }
        log.onFrame(16384)
        assertEquals(listOf("sound capture: real sound after 5.0 s (peak -6 dBFS)"), lines)
        repeat(12) { t += 1000; log.onFrame(0) }
        log.onFrame(0)
        assertEquals(2, lines.size)
        assertEquals("sound capture: silence for 10 s", lines[1])
        t += 1000
        log.onFrame(100)
        assertTrue(lines.last(), lines.last().startsWith("sound capture: sound again after"))
        assertEquals(byteArrayOf(0, 0x80.toByte(), 0xFF.toByte(), 0x7F).let { SoundLevelLog.peak(it) }, 32767)
    }

    /** Android (or the playing app) unmutes the phone right after Allcast muted it: muted again, not the user's doing. */
    @Test fun unmutedByAndroidAtOnceIsMutedAgain() {
        val m = mute()
        m.update(true, "")
        m.onFrame(3000)
        t += 300
        volume.unmute()
        m.tick()
        assertTrue(volume.m)
        assertTrue(notes.toString(), notes.any { it.startsWith("phone volume came back right after Allcast made it quiet") })
        assertFalse(notes.any { it.startsWith("phone volume turned up") })
        // Again and again: after [MAX_REHOLDS], the lowest step instead.
        repeat(PhoneMute.MAX_REHOLDS) { t += 100; volume.unmute(); m.tick() }
        assertFalse(volume.m)
        assertEquals(1, volume.i)
        assertEquals(PhoneMute.State.Checking, m.state)
        m.close()
        assertEquals(7, volume.i)
    }

    /** A volume key that went to the TV: a phone volume that changes with it is not the user turning the phone up. */
    @Test fun volumeKeysToTheTvNeverCountAsTheUser() {
        val m = mute()
        m.update(true, "")
        m.onFrame(3000)
        t += PhoneMute.SETTLE_MS
        m.onFrame(3000)
        t += 10_000
        m.onTvVolumeKey()
        volume.unmute()
        t += 400
        m.tick()
        m.tick()
        assertTrue(volume.m)
        assertTrue(notes.toString(), notes.any { it.startsWith("phone volume came back with a volume key that went to the TV") })
        assertFalse(notes.any { it.startsWith("phone volume turned up") })
        assertEquals(PhoneMute.State.Quiet, m.state)
    }

    /** Android refuses the mute: the lowest step at once, and the journal says what may stop it. */
    @Test fun refusedMuteGoesToTheLowestStep() {
        volume.refuseMute = true
        val m = mute()
        m.update(true, "")
        m.onFrame(3000)
        assertFalse(volume.m)
        assertEquals(1, volume.i)
        assertEquals(PhoneMute.State.Checking, m.state)
        assertTrue(notes.toString(), notes.any { it.contains("could not be muted") && it.contains("Do Not Disturb is on (priority only)") })
        assertTrue(notes.any { it == "phone mute: the mute did not hold; the lowest step instead" })
        m.close()
        assertEquals(7, volume.i)
    }

    /** The journal says plainly why the phone was not made quiet, once per reason, and at the end. */
    @Test fun journalSaysWhyNot() {
        val m = mute()
        m.update(false, "no protocol carries the sound")
        m.update(false, "no protocol carries the sound")
        assertEquals(listOf("phone mute: not now: no protocol carries the sound"), notes)
        m.close()
        assertEquals("phone mute at the end (cast ended): the phone was never made quiet: no protocol carries the sound", notes.last())

        notes.clear()
        val n = mute()
        n.update(true, "")
        assertTrue(notes.single(), notes.single().startsWith("phone mute: the TV gets the phone's sound"))
        repeat(10) { n.onFrame(2) }
        n.close()
        assertTrue(notes.last(), notes.last().contains("the capture heard no real sound (loudest -84 dBFS"))
    }
}
