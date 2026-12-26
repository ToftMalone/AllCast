package com.allcast.share

import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a share goes to a TV, and when it goes away. */
@OptIn(ExperimentalCoroutinesApi::class)
class ShareDeskTest {
    private val casts = MutableStateFlow(CastNow())
    private val shown = ArrayList<MediaItem>()
    private val held = ArrayList<List<String>>()
    private var released = 0
    private val notes = ArrayList<String>()
    private var gate: CompletableDeferred<Unit>? = null
    private val photo = ShareFacts(MediaType.Photo)

    private fun TestScope.desk() = ShareDesk(
        backgroundScope,
        { uris -> gate?.await(); uris.map { if ("no" in it) null else if ("video" in it) ShareFacts(MediaType.Video, durationMs = 9_000) else photo } },
        object : ShareHolder {
            override fun hold(uris: List<String>) { held += uris }
            override fun release() { released++ }
        },
        casts, { shown += it; true }, { notes += it },
    ).also { runCurrent() }

    private val screen = CastNow(busy = true, screen = true)
    private fun media(at: Long) = CastNow(busy = true, media = at)

    @Test fun aShareAloneStartsNothing() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a", "video", "no"), refused = 2, tooMany = 4)
        runCurrent()
        val s = d.share.value!!
        assertEquals(listOf(MediaType.Photo, MediaType.Video), s.items.map { it.type })
        assertEquals(3 to 4, s.refused to s.tooMany)
        assertFalse(s.used)
        // A cast of the screen does not take it either, and it stays after it.
        casts.value = screen; runCurrent()
        casts.value = CastNow(); advanceTimeBy(5_000)
        assertTrue(shown.isEmpty())
        assertEquals(s, d.share.value)
        // Nothing of the files in the journal.
        assertEquals("shared to Allcast: 1 photo(s), 1 video(s), 3 left out, 4 past the first 100", notes.single())
    }

    @Test fun theCastStartedForItShowsTheFirstAndTakesItAway() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a", "b"), 0, 0); runCurrent()
        casts.value = CastNow(busy = true); runCurrent()
        assertTrue(shown.isEmpty())
        casts.value = media(1); runCurrent()
        assertEquals(listOf(d.share.value!!.items[0]), shown)
        assertTrue(d.share.value!!.used)
        assertEquals(2, held.size)
        casts.value = CastNow(); advanceTimeBy(1_000)
        assertNull(d.share.value)
        assertEquals(1, released)
    }

    @Test fun aFailedConnectionKeepsItForAnotherTv() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a"), 0, 0); runCurrent()
        casts.value = CastNow(busy = true); runCurrent()
        casts.value = CastNow(); advanceTimeBy(5_000)
        assertFalse(d.share.value!!.used)
    }

    @Test fun anotherTvTakesItOver() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a"), 0, 0); casts.value = media(1); runCurrent()
        casts.value = CastNow(); casts.value = CastNow(busy = true); advanceTimeBy(5_000)
        casts.value = media(2); runCurrent()
        assertEquals(2, shown.size)
    }

    @Test fun aCastOfTheScreenAfterItEndsIt() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a"), 0, 0); casts.value = media(1); runCurrent()
        casts.value = screen; runCurrent()
        assertNull(d.share.value)
    }

    @Test fun duringACastOfPhotosItShowsAtOnce() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        casts.value = media(1); runCurrent()
        d.receive(listOf("a", "b"), 0, 0); runCurrent()
        assertEquals(1, shown.size)
        // Shared again, the same file is another item: it shows again.
        d.receive(listOf("a"), 0, 0); runCurrent()
        assertEquals(2, shown.size)
        assertNotEquals(shown[0].id, shown[1].id)
        assertFalse(shown[0].same(shown[1]))
    }

    @Test fun aShareWithNothingLeavesTheOneBefore() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        var nothing = 0
        backgroundScope.launch { d.nothing.collect { nothing++ } }
        d.receive(emptyList(), 3, 0); runCurrent()
        assertEquals(1, nothing)
        d.receive(listOf("a"), 0, 0); runCurrent()
        val s = d.share.value
        d.receive(listOf("no"), 0, 0); runCurrent()
        assertEquals(2, nothing)
        assertEquals(s, d.share.value)
        assertFalse(d.reading.value)
    }

    @Test fun droppedWhileRead() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        gate = CompletableDeferred()
        d.receive(listOf("a"), 0, 0); runCurrent()
        assertTrue(d.reading.value)
        d.drop()
        gate!!.complete(Unit); runCurrent()
        assertNull(d.share.value)
        assertFalse(d.reading.value)
    }

    @Test fun whatIsSharedAsTheCastEndsIsNotLost() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a"), 0, 0); casts.value = media(1); runCurrent()
        gate = CompletableDeferred()
        d.receive(listOf("b"), 0, 0); runCurrent()
        casts.value = CastNow(); advanceTimeBy(1_000)
        assertNull(d.share.value)
        assertTrue(d.reading.value)
        assertEquals("still held", 0, released)
        gate!!.complete(Unit); runCurrent()
        assertEquals("b", d.share.value!!.items.single().uri)
        assertFalse(d.share.value!!.used)
        // Read between the cast's end and the time its share goes.
        casts.value = media(2); runCurrent()
        casts.value = CastNow(); runCurrent()
        d.receive(listOf("c"), 0, 0); advanceTimeBy(1_000)
        assertEquals("c", d.share.value!!.items.single().uri)
        assertEquals(0, released)
    }

    @Test fun theOneBeforeDoesNotShowWhileTheNextIsRead() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a"), 0, 0); runCurrent()
        gate = CompletableDeferred()
        d.receive(listOf("b"), 0, 0); casts.value = media(1); runCurrent()
        assertTrue(shown.isEmpty())
        gate!!.complete(Unit); runCurrent()
        assertEquals(listOf("b"), shown.map { it.uri })
        // The next has nothing to show: the one that waited does.
        casts.value = CastNow(); advanceTimeBy(1_000)
        d.receive(listOf("c"), 0, 0); runCurrent()
        gate = CompletableDeferred()
        d.receive(listOf("no"), 0, 0); casts.value = media(2); runCurrent()
        gate!!.complete(Unit); runCurrent()
        assertEquals(listOf("b", "c"), shown.map { it.uri })
    }

    @Test fun theLastShareWins() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        gate = CompletableDeferred()
        d.receive(listOf("a"), 0, 0); runCurrent()
        d.receive(listOf("b"), 0, 0); runCurrent()
        gate!!.complete(Unit); runCurrent()
        assertEquals("b", d.share.value!!.items.single().uri)
        assertEquals(1, notes.size)
    }

    @Test fun thePageClosedKeepsOnlyWhatACastShowsOrIsAboutTo() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a"), 0, 0); runCurrent()
        d.leave()
        assertNull(d.share.value)
        d.receive(listOf("a"), 0, 0); casts.value = screen; runCurrent()
        d.leave()
        assertNull(d.share.value)
        d.receive(listOf("a"), 0, 0); casts.value = CastNow(busy = true); runCurrent()
        d.leave()
        casts.value = media(1); runCurrent()
        d.leave()
        assertTrue(d.share.value!!.used)
    }

    @Test fun anArrivalIsToldOnce() = runTest(UnconfinedTestDispatcher()) {
        val d = desk()
        d.receive(listOf("a"), 0, 0)
        var first = 0
        val page = backgroundScope.launch { d.arrivals.collect { first++ } }
        runCurrent(); page.cancel()
        var second = 0
        backgroundScope.launch { d.arrivals.collect { second++ } }
        runCurrent()
        assertEquals(1 to 0, first to second)
    }

    // « Précédent » and « Suivant ».

    private fun item(id: Long) = MediaItem(id, MediaType.Photo, "", "", uri = "u$id", dateMs = 1_000 - id)

    @Test fun neighboursStayInTheListOfWhatIsOnTheTv() {
        val shared = listOf(-1L, -2L, -3L).map(::item)
        val gallery = listOf(1L, 2L, 3L).map(::item)
        fun next(i: MediaItem?) = mediaNeighbour(shared, gallery, i, older = true)?.id
        fun previous(i: MediaItem?) = mediaNeighbour(shared, gallery, i, older = false)?.id
        assertEquals(-2L, next(shared[0])); assertNull(previous(shared[0])); assertNull(next(shared[2]))
        assertEquals(2L, next(gallery[0])); assertNull(next(gallery[2]))
        // One of the share before.
        assertEquals(-1L, next(item(-9))); assertNull(previous(item(-9)))
        assertNull(next(null))
        // Never the gallery's, whatever its number.
        assertFalse(item(-1).same(item(1)))
    }
}
