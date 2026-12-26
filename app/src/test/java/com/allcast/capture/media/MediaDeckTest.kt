package com.allcast.capture.media

import android.view.Surface
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.VideoPlayback
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a cast of photos and videos shows: the last choice wins, the TV keeps its picture until the next one is ready. */
class MediaDeckTest {
    private var now = 1_000L
    private val trace = ArrayList<String>()
    private var state = MediaOnTv()

    private inner class FakePlayer(val name: String) : VideoPlayer {
        override val info = VideoInfo(1920, 1080, 60_000, hasSound = true)
        override val playback = MutableStateFlow(VideoPlayback(false, positionMs = 0, at = now, durationMs = 60_000, hasSound = true))
        override val sound = PcmSource { _, _ -> false }
        var closed = false
        fun set(playing: Boolean, at: Long = playback.value.position(now), ended: Boolean = false) {
            playback.value = playback.value.copy(playing = playing, positionMs = at, at = now, ended = ended)
        }
        override fun start(surface: Surface, atMs: Long, playing: Boolean, soundRate: Int, soundChannels: Int, onNote: (String) -> Unit, onFailure: (MediaFailure, String) -> Unit) = error("the stage starts it")
        override fun setSoundFormat(rate: Int, channels: Int) = Unit
        override fun play() { trace += "$name play"; set(true, if (playback.value.ended) 0 else playback.value.position(now)) }
        override fun pause() { trace += "$name pause"; set(false) }
        override fun seekTo(ms: Long) { trace += "$name seek $ms"; set(playback.value.playing, ms) }
        override fun close() { if (!closed) trace += "$name close"; closed = true }
    }

    private inner class FakeStage : MediaDeck.Stage<String> {
        var load: Pair<Int, MediaItem>? = null
        /** The first picture of the player started last came before it could be given up. */
        var firstCame = false
        /** The next photo needs a new encoder. */
        var newEncoder = false
        override fun takesEncoder(photo: String) = newEncoder
        override fun load(ticket: Int, item: MediaItem) { load = ticket to item }
        override fun showChoosing() { trace += "choosing" }
        override fun showPhoto(photo: String) { trace += "photo $photo" }
        override fun showVideo(info: VideoInfo) { trace += "video" }
        override fun start(player: VideoPlayer, atMs: Long, playing: Boolean) {
            trace += "${(player as FakePlayer).name} start $atMs $playing"
            player.set(playing, atMs)
        }
        override fun cancelStart(): Boolean = !firstCame
        override fun publish(state: MediaOnTv) { this@MediaDeckTest.state = state }
    }

    private val stage = FakeStage()
    private val deck = MediaDeck(stage) { now }
    private val p1 = MediaItem(1, MediaType.Photo, "a", "", uri = "u1")
    private val p2 = MediaItem(2, MediaType.Photo, "b", "", uri = "u2")
    private val v1 = MediaItem(3, MediaType.Video, "c", "", uri = "u3")
    private val v2 = MediaItem(4, MediaType.Video, "d", "", uri = "u4")

    private fun ticket() = stage.load!!.first
    private fun photo(item: MediaItem, picture: String) { deck.choose(item); deck.photoReady(ticket(), picture) }
    private fun video(item: MediaItem, name: String, shown: Boolean = true): FakePlayer {
        deck.choose(item)
        val p = FakePlayer(name)
        deck.videoReady(ticket(), p)
        if (shown) deck.videoShown(p)
        return p
    }

    private fun traced(block: () -> Unit): List<String> { trace.clear(); block(); return trace.toList() }

    @Test fun nothingChosenThenTheLastPictureStays() {
        deck.redraw()
        assertEquals(listOf("choosing"), trace)
        photo(p1, "A")
        assertEquals(p1, state.item)
        // Another one is on its way: the TV keeps the first.
        val t = traced { deck.choose(p2) }
        assertTrue(t.isEmpty())
        assertEquals(p1, state.item)
        assertEquals(p2, state.loading)
        assertEquals(p2, state.asked)
        assertEquals(listOf("photo B"), traced { deck.photoReady(ticket(), "B") })
        assertEquals(MediaOnTv(p2), state)
    }

    @Test fun onlyTheLastChoiceShows() {
        deck.choose(p1)
        val old = ticket()
        deck.choose(p2)
        val t = traced {
            deck.photoReady(old, "A")
            deck.failed(old, MediaFailure.Gone)
        }
        assertTrue(t.isEmpty())
        assertNull(state.failure)
        deck.photoReady(ticket(), "B")
        assertEquals(p2, state.item)
        // A video that opens too late is closed.
        deck.choose(v1)
        val late = ticket()
        deck.choose(p1)
        val p = FakePlayer("V")
        deck.videoReady(late, p)
        assertTrue(p.closed)
    }

    @Test fun aPhotoEditedInPlaceIsReadAgain() {
        photo(p1, "A")
        val turned = p1.copy(modified = 5)
        // The TV keeps the picture of before until the new one is ready.
        assertTrue(traced { deck.choose(turned) }.isEmpty())
        assertEquals(turned, state.loading)
        assertEquals(listOf("photo A turned"), traced { deck.photoReady(ticket(), "A turned") })
        assertEquals(MediaOnTv(turned), state)
        // Unchanged since: nothing to read.
        stage.load = null
        deck.choose(turned)
        assertNull(stage.load)
    }

    @Test fun anUnreadableItemIsSaidAndTheTvKeepsItsPicture() {
        photo(p1, "A")
        deck.choose(p2)
        assertTrue(traced { deck.failed(ticket(), MediaFailure.Unreadable) }.isEmpty())
        assertEquals(p1, state.item)
        assertNull(state.loading)
        assertEquals(p2, state.failure?.item)
        assertEquals(p2, state.asked)
        // The same failure again is news again.
        val first = state.failure
        deck.choose(p2)
        assertNull(state.failure)
        deck.failed(ticket(), MediaFailure.Unreadable)
        assertTrue(state.failure != first)
        // The one on the TV chosen again: only the failure goes.
        assertTrue(traced { deck.choose(p1) }.isEmpty())
        assertEquals(MediaOnTv(p1), state)
    }

    @Test fun aVideoTakesThePlaceOfThePhotoWithItsFirstPicture() {
        photo(p1, "A")
        trace.clear()
        val v = video(v1, "V", shown = false)
        assertEquals(listOf("V start 0 true"), trace)
        assertEquals(p1, state.item)
        assertEquals(v1, state.loading)
        assertNull(state.playback)
        assertNull(deck.sound)
        assertEquals(listOf("video"), traced { deck.videoShown(v) })
        assertEquals(v1, state.item)
        assertNull(state.loading)
        assertEquals(true, state.playback?.playing)
        assertNotNull(deck.sound)
        // The photo after it is drawn first, then the video's decoder goes.
        deck.choose(p2)
        assertEquals(listOf("photo B", "V close"), traced { deck.photoReady(ticket(), "B") })
        assertNull(state.playback)
    }

    @Test fun oneDecoderAtATime() {
        val a = video(v1, "A")
        deck.choose(v2)
        assertFalse("goes on until the next one is known to open", a.closed)
        val b = FakePlayer("B")
        assertEquals(listOf("A close", "B start 0 true"), traced { deck.videoReady(ticket(), b) })
        assertEquals(v1, state.item)
        assertEquals(false, state.playback?.playing)
        deck.videoShown(b)
        assertEquals(v2, state.item)
    }

    @Test fun aVideoDroppedAfterItsFirstPictureIsWhatTheTvShows() {
        photo(p1, "A")
        val v = video(v1, "V", shown = false)
        stage.firstCame = true
        assertEquals(listOf("V close", "video"), traced { deck.choose(p2) })
        assertTrue(v.closed)
        assertEquals(v1, state.item)
        assertEquals(p2, state.loading)
        // Told late: nothing more.
        assertTrue(traced { deck.videoShown(v) }.isEmpty())
        deck.failed(ticket(), MediaFailure.Gone)
        assertEquals(v1, state.item)
    }

    @Test fun goingBackToThePhotoOnTheTvWhileAVideoStarts() {
        photo(p1, "A")
        video(v1, "V", shown = false)
        assertEquals(listOf("V close"), traced { deck.choose(p1) })
        assertEquals(MediaOnTv(p1), state)
        // The video's picture had already replaced it: the photo is read again.
        video(v1, "W", shown = false)
        stage.firstCame = true
        deck.choose(p1)
        assertEquals(p1, state.loading)
        assertEquals(listOf("photo A"), traced { deck.photoReady(ticket(), "A") })
        assertEquals(p1, state.item)
    }

    @Test fun choosingTheVideoOnTheTvAgainNeverLosesItsPlace() {
        val v = video(v1, "V")
        assertTrue("it plays", traced { deck.choose(v1) }.isEmpty())
        now += 5_000
        deck.togglePlay()
        assertEquals(listOf("V play"), traced { deck.choose(v1) })
        assertEquals(5_000L, v.playback.value.position(now))
        // Ended: from the start.
        v.set(false, 60_000, ended = true)
        deck.playbackChanged(v)
        assertEquals(true, state.playback?.ended)
        assertEquals(listOf("V play"), traced { deck.choose(v1) })
        assertEquals(0L, v.playback.value.position(now))
    }

    @Test fun aPauseHoldsTheVideoAndGivesItBack() {
        val v = video(v1, "V")
        assertEquals(listOf("V pause"), traced { deck.setHeld(true) })
        assertTrue(state.waiting)
        assertTrue(traced { deck.setOverlay(true) }.isEmpty())
        assertEquals(listOf("video"), traced { deck.setOverlay(false) })
        assertEquals(listOf("V play"), traced { deck.setHeld(false) })
        assertFalse(state.waiting)
        // Paused by the user before: it stays so.
        deck.togglePlay()
        assertTrue(traced { deck.setHeld(true); deck.setHeld(false) }.isEmpty())
        assertFalse(v.playback.value.playing)
        // Ended: nothing starts again.
        deck.togglePlay()
        v.set(false, 60_000, ended = true)
        assertTrue(traced { deck.setHeld(true); deck.setHeld(false) }.isEmpty())
    }

    @Test fun choosingDuringAPauseDoesNotRestartTheVideoBefore() {
        val v = video(v1, "V")
        deck.setHeld(true)
        deck.setOverlay(true)
        trace.clear()
        deck.choose(p1)
        deck.setOverlay(false)
        deck.setHeld(false)
        assertEquals(listOf("video"), trace)
        assertFalse(v.playback.value.playing)
        deck.photoReady(ticket(), "A")
        assertEquals(p1, state.item)
    }

    @Test fun whatIsChosenBehindACardShowsAfterIt() {
        deck.setHeld(true)
        deck.setOverlay(true)
        photo(p1, "A")
        assertTrue(trace.isEmpty())
        assertEquals(p1, state.item)
        // A video too: opened, its first picture behind the card, and playing only after it.
        val v = video(v1, "V")
        assertEquals(listOf("V start 0 false"), trace)
        assertEquals(v1, state.item)
        assertTrue(state.waiting)
        assertEquals(listOf("video", "V play"), traced { deck.setOverlay(false); deck.setHeld(false) })
        assertTrue(v.playback.value.playing)
    }

    @Test fun aVideoThatFailsKeepsItsLastPictureAndOpensAgainWhereItWas() {
        val v = video(v1, "V")
        now += 12_000
        assertEquals(listOf("V close"), traced { deck.playerFailed(v, MediaFailure.NotSupported) })
        assertEquals(v1, state.item)
        assertEquals(MediaFailure.NotSupported, state.failure?.why)
        assertEquals(false, state.playback?.playing)
        assertEquals(12_000L, state.playback?.positionMs)
        deck.playerFailed(v, MediaFailure.NotSupported)
        assertEquals(1, state.failure?.serial)
        deck.seekTo(20_000)
        deck.togglePlay()
        assertEquals(v1, state.loading)
        assertNull(state.failure)
        val w = FakePlayer("W")
        assertEquals(listOf("W start 20000 true"), traced { deck.videoReady(ticket(), w) })
    }

    @Test fun aVideoThatNeverStartsLeavesThePhoto() {
        photo(p1, "A")
        val v = video(v1, "V", shown = false)
        assertEquals(listOf("V close"), traced { deck.playerFailed(v, MediaFailure.Unreadable) })
        assertEquals(p1, state.item)
        assertEquals(v1, state.failure?.item)
        assertNull(state.loading)
        assertFalse(deck.decoding)
    }

    @Test fun theDecoderGivesItsPlaceToANewEncoder() {
        video(v1, "V")
        now += 7_000
        val r = deck.suspendVideo()!!
        assertFalse(deck.decoding)
        assertEquals(7_000L, r.atMs)
        assertTrue(r.play)
        assertNotNull("its last picture stays", deck.video)
        deck.reopen(r)
        assertEquals(listOf("W start 7000 true"), traced { deck.videoReady(ticket(), FakePlayer("W")) })
        // Paused before: opened again paused.
        deck.togglePlay()
        assertEquals(false, deck.suspendVideo()?.play)
        // A photo: nothing to open again.
        photo(p1, "A")
        assertNull(deck.suspendVideo())
    }

    @Test fun aPhotoIsReadAgainForAnotherFrameUnlessSomethingElseComes() {
        photo(p1, "A")
        deck.refreshPhoto()
        assertEquals(p1, stage.load?.second)
        assertNull("not said", state.loading)
        deck.failed(ticket(), MediaFailure.Gone)
        assertNull("nor its failure: the picture is there", state.failure)
        assertEquals(listOf("photo A4k"), traced { deck.photoReady(ticket(), "A4k") })
        deck.refreshPhoto()
        val stale = ticket()
        deck.choose(p2)
        assertTrue(traced { deck.photoReady(stale, "old") }.isEmpty())
    }

    @Test fun closingClosesThePlayers() {
        val v = video(v1, "V")
        deck.choose(v2)
        val next = FakePlayer("W")
        deck.close()
        deck.videoReady(ticket(), next)
        assertTrue(v.closed)
        assertTrue(next.closed)
    }

    @Test fun thePositionRunsWithTheClock() {
        val p = VideoPlayback(true, positionMs = 10_000, at = 5_000, durationMs = 12_000, hasSound = false)
        assertEquals(11_000L, p.position(6_000))
        assertEquals(12_000L, p.position(60_000))
        assertEquals(10_000L, p.copy(playing = false).position(60_000))
        assertEquals(65_000L, p.copy(durationMs = 0).position(60_000))
    }

    @Test fun theDecoderLeavesItsPlaceToAPhotosNewEncoder() {
        // The same encoder: the video stops once the photo took its place.
        video(v1, "V")
        assertEquals(listOf("photo A", "V close"), traced { photo(p1, "A") })
        // Another one: a decoder and two encoders may be one codec too many.
        video(v2, "W")
        stage.newEncoder = true
        assertEquals(listOf("W close", "photo B"), traced { photo(p2, "B") })
        assertEquals(MediaOnTv(p2), state)
        // Under a card nothing is drawn yet: no encoder either.
        video(v1, "X")
        deck.setOverlay(true)
        assertEquals(listOf("X close"), traced { photo(p1, "A") })
        assertEquals(listOf("photo A"), traced { deck.setOverlay(false) })
    }
}
