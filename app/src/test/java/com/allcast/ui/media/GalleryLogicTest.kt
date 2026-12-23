package com.allcast.ui.media

import com.allcast.data.MediaAccess
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The gallery's plain logic: previous and next, what the grid is made of, and Android's permission. */
class GalleryLogicTest {
    private fun item(id: Long, date: Long, type: MediaType = MediaType.Photo, section: String = "s$date") =
        MediaItem(id, type, "t", "s", uri = "content://$id", dateMs = date, section = section)

    private val a = item(5, 50)
    private val b = item(4, 40, MediaType.Video)
    private val c = item(3, 30)
    private val d = item(2, 20, MediaType.Video)
    private val e = item(1, 10)
    private val state = GalleryState(true, true, MediaAccess.Full, MediaAccess.Full, listOf(a, b, c, d, e))

    // Previous and next.

    @Test fun nextIsTheOlderTilePreviousTheNewer() {
        assertEquals(d, neighbour(state.items, c, older = true))
        assertEquals(b, neighbour(state.items, c, older = false))
        // The same photo after the gallery was read again.
        assertEquals(d, neighbour(state.items, c.copy(section = "Hier", title = "x"), older = true))
    }

    @Test fun theEndsHaveNoNeighbour() {
        assertNull(neighbour(state.items, a, older = false))
        assertNull(neighbour(state.items, e, older = true))
        assertNull(neighbour(state.items, null, older = true))
        assertNull(neighbour(emptyList(), c, older = true))
    }

    @Test fun anItemDeletedSinceKeepsItsPlace() {
        val items = state.items - c
        assertEquals(d, neighbour(items, c, older = true))
        assertEquals(b, neighbour(items, c, older = false))
        assertNull(neighbour(state.items - a, a, older = false))
        assertEquals(b, neighbour(state.items - a, a, older = true))
    }

    @Test fun theFilterIsWhatNextGoesThrough() {
        val videos = state.shown(GalleryFilter.Videos)
        assertEquals(listOf(b, d), videos)
        // A photo on the TV, the videos shown: the video just older, just newer.
        assertEquals(d, neighbour(videos, c, older = true))
        assertEquals(b, neighbour(videos, c, older = false))
        assertEquals(listOf(a, c, e), state.shown(GalleryFilter.Photos))
    }

    @Test fun twoOfTheSameInstantAreOrderedByTheirId() {
        val x = item(9, 30)
        val items = listOf(a, b, x, c, d, e)
        assertEquals(c, neighbour(items, x, older = true))
        assertEquals(c, neighbour(items - x, x, older = true))
        assertEquals(b, neighbour(items - x, x, older = false))
    }

    @Test fun anUnreadableItemIsPassedOver() {
        val n = MediaOnTv(item = b, failure = MediaOnTv.Failed(c, MediaFailure.Unreadable, 1))
        assertEquals(d, neighbour(state.items, n.asked, older = true))
        assertEquals(b, neighbour(state.items, n.asked, older = false))
        // One on its way counts before what the TV shows.
        assertEquals(e, neighbour(state.items, MediaOnTv(item = b, loading = d).asked, older = true))
    }

    // The grid.

    @Test fun theGridHasAHeaderPerSectionAndEndsOnWhatItCanShow() {
        val items = listOf(item(3, 30, section = "Hier"), item(2, 29, section = "Hier"), item(1, 10, section = "Août"))
        val entries = galleryEntries(items, AccessLimit.Partial)
        assertEquals(
            listOf(
                GalleryEntry.Access(AccessLimit.Partial), GalleryEntry.Header("Hier", 2), GalleryEntry.Tile(items[0]),
                GalleryEntry.Tile(items[1]), GalleryEntry.Header("Août", 1), GalleryEntry.Tile(items[2]), GalleryEntry.OnlyPhone,
            ),
            entries,
        )
        assertEquals(5, entries.indexOf(items[2]))
        assertEquals(-1, entries.indexOf(item(8, 1)))
        assertEquals(-1, entries.indexOf(null))
        assertEquals("Hier", entries.sectionAt(3))
        assertEquals("Août", entries.sectionAt(6))
        assertEquals("Hier", entries.sectionAt(0))
        assertEquals(listOf(GalleryEntry.OnlyPhone), galleryEntries(emptyList(), null))
        assertNull(galleryEntries(emptyList(), null).sectionAt(0))
    }

    @Test fun whereAnItemIs() {
        val m = MediaOnTv(item = a, loading = b)
        assertEquals(ItemState.OnTv, m.stateOf(a, delayed = false, lost = false))
        assertEquals(ItemState.Sent, m.stateOf(a, delayed = true, lost = false))
        assertEquals(ItemState.Loading, m.stateOf(b, delayed = true, lost = false))
        assertEquals(ItemState.None, m.stateOf(c, delayed = false, lost = false))
        // Nothing is said to be on a TV that does not answer.
        assertEquals(ItemState.None, m.stateOf(a, delayed = false, lost = true))
        assertEquals(ItemState.None, null.stateOf(a, delayed = false, lost = false))
    }

    // The permission.

    private fun access(photos: MediaAccess, videos: MediaAccess = photos) = state.copy(photos = photos, videos = videos)
    private val none = access(MediaAccess.None)

    @Test fun neverAskedItAsksAtOnceAndSaysNothingMeanwhile() {
        assertTrue(asksAtOnce(askedBefore = false, none))
        assertEquals(AccessStep.Pending, accessStep(none, GalleryFilter.All, pending = true, refusedForGood = false))
        // Before Android was asked what is granted, nothing says « refused » either.
        assertEquals(AccessStep.Pending, accessStep(GalleryState(), GalleryFilter.All, pending = false, refusedForGood = false))
        assertFalse(asksAtOnce(askedBefore = false, access(MediaAccess.Partial)))
        assertFalse(asksAtOnce(askedBefore = false, access(MediaAccess.Full)))
    }

    @Test fun aClosedDialogLeavesTheButtonAsking() {
        // However many times: closed, it is not refused.
        assertFalse(refusedForGood(refusedOnce = false, rationaleBefore = false, rationaleAfter = false, tookMs = 1_500))
        assertEquals(AccessStep.Ask, accessStep(none, GalleryFilter.All, pending = false, refusedForGood = false))
        // Reopened later: only the button asks.
        assertFalse(asksAtOnce(askedBefore = true, none))
    }

    @Test fun refusedOnceTheButtonStillAsks() {
        assertFalse(refusedForGood(refusedOnce = false, rationaleBefore = false, rationaleAfter = true, tookMs = 1_500))
        assertFalse(refusedForGood(refusedOnce = true, rationaleBefore = true, rationaleAfter = true, tookMs = 1_500))
    }

    @Test fun refusedTwiceTheWayIsAndroidsSettings() {
        assertTrue(refusedForGood(refusedOnce = true, rationaleBefore = true, rationaleAfter = false, tookMs = 1_500))
        assertTrue(refusedForGood(refusedOnce = false, rationaleBefore = true, rationaleAfter = false, tookMs = 1_500))
        // Refused for good in an earlier run: the button finds it out.
        assertTrue(refusedForGood(refusedOnce = true, rationaleBefore = false, rationaleAfter = false, tookMs = 1_500))
        // Or without Allcast knowing (Android's settings): no dialog showed.
        assertTrue(refusedForGood(refusedOnce = false, rationaleBefore = false, rationaleAfter = false, tookMs = 40))
        assertEquals(AccessStep.Refused, accessStep(none, GalleryFilter.All, pending = false, refusedForGood = true))
    }

    @Test fun partialAccessShowsThePickedItemsAndOffersMore() {
        val s = access(MediaAccess.Partial)
        assertEquals(AccessStep.Open, accessStep(s, GalleryFilter.All, pending = false, refusedForGood = false))
        assertEquals(AccessLimit.Partial, accessLimit(s, GalleryFilter.Videos))
        // The dialog up again to pick more: the grid stays.
        assertEquals(AccessStep.Open, accessStep(s, GalleryFilter.All, pending = true, refusedForGood = false))
    }

    @Test fun photosWithoutVideosSaysWhatIsMissing() {
        val s = access(MediaAccess.Full, MediaAccess.None)
        assertEquals(AccessStep.Open, accessStep(s, GalleryFilter.All, pending = false, refusedForGood = false))
        assertEquals(AccessLimit.NoVideos, accessLimit(s, GalleryFilter.All))
        assertNull(accessLimit(s, GalleryFilter.Photos))
        assertEquals(AccessStep.Ask, accessStep(s, GalleryFilter.Videos, pending = false, refusedForGood = false))
        assertEquals(AccessLimit.NoPhotos, accessLimit(access(MediaAccess.None, MediaAccess.Full), GalleryFilter.All))
    }

    @Test fun fullAccessHasNothingToSay() {
        assertNull(accessLimit(access(MediaAccess.Full), GalleryFilter.All))
        assertEquals(AccessStep.Open, accessStep(access(MediaAccess.Full), GalleryFilter.All, pending = false, refusedForGood = false))
    }
}
