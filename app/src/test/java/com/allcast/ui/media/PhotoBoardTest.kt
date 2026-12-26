package com.allcast.ui.media

import com.allcast.cast.PhotoOnTv
import com.allcast.mockupPhoto
import com.allcast.model.PhotoColor
import com.allcast.model.PhotoScene
import com.allcast.model.PhotoView
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the fingers do on the photo's page, and what the TV is told. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = com.allcast.FakeApp::class)
class PhotoBoardTest {
    private val sent = ArrayList<PhotoScene?>()
    private val taps = ArrayList<Pair<Float, Float>>()
    private var time = 1_000L

    private fun test(tool: PhotoTool = PhotoTool.Zoom, block: suspend TestScope.(PhotoBoard, PhotoTouch) -> Unit) = runTest {
        val board = PhotoBoard(this) { sent += it }
        board.follow(mockupPhoto(4))
        board.use(tool)
        block(board, PhotoTouch(board) { x, y -> taps += x to y })
    }

    private fun PhotoTouch.at(vararg xy: Float, after: Long = 16) {
        time += after
        update(List(xy.size / 2) { PhotoTouch.Finger(it.toLong(), xy[2 * it], xy[2 * it + 1]) }, time)
    }

    @Test fun twoFingersZoomThenMoveThePhoto() = test { board, touch ->
        touch.at(0.4f, 0.5f)
        touch.at(0.4f, 0.5f, 0.6f, 0.5f)
        touch.at(0.3f, 0.5f, 0.7f, 0.5f)
        assertEquals(2f, board.state.value.view.zoom, 1e-3f)
        assertEquals(board.state.value.view, sent.last()!!.view)
        // One finger lifts: the photo does not jump, and the other one goes on moving it.
        val v = board.state.value.view
        time += 16
        touch.update(listOf(PhotoTouch.Finger(1, 0.7f, 0.5f)), time)
        assertEquals(v, board.state.value.view)
        time += 16
        touch.update(listOf(PhotoTouch.Finger(1, 0.6f, 0.5f)), time)
        assertEquals(v.x + 0.05f, board.state.value.view.x, 1e-3f)
    }

    @Test fun aDoubleTapIsTwoShortTapsAtTheSamePlace() = test { _, touch ->
        repeat(2) { touch.at(0.5f, 0.5f, after = 100); touch.at(after = 50) }
        assertEquals(listOf(0.5f to 0.5f), taps)
        // A third one starts anew; two far apart in time or in place are not one.
        touch.at(0.5f, 0.5f, after = 100); touch.at(after = 50)
        touch.at(0.5f, 0.5f, after = 900); touch.at(after = 50)
        touch.at(0.9f, 0.9f, after = 100); touch.at(after = 50)
        assertEquals(1, taps.size)
    }

    @Test fun thePointerLeavesShortlyAfterTheFinger() = test(PhotoTool.Pointer) { board, touch ->
        touch.at(0.25f, 0.75f)
        assertEquals(0.25f, sent.last()!!.pointer!!.x, 1e-5f)
        touch.at(0.3f, 0.7f)
        assertEquals(0.7f, sent.last()!!.pointer!!.y, 1e-5f)
        touch.at()
        assertNotNull(sent.last()!!.pointer)
        advanceTimeBy(PhotoBoard.POINTER_STAYS_MS + 1)
        assertNull(sent.last()!!.pointer)
        assertNull(board.state.value.pointer)
    }

    @Test fun aSecondFingerTakesThePointerAway() = test(PhotoTool.Pointer) { board, touch ->
        touch.at(0.4f, 0.5f)
        touch.at(0.4f, 0.5f, 0.6f, 0.5f)
        assertNull(sent.last()!!.pointer)
        touch.at(0.3f, 0.5f, 0.7f, 0.5f)
        assertEquals(2f, board.state.value.view.zoom, 1e-3f)
        // The one left does not point: it was zooming.
        touch.at(0.3f, 0.5f)
        touch.at(0.2f, 0.5f)
        assertNull(board.state.value.pointer)
    }

    @Test fun aStrokeSticksToThePhotoWhateverTheZoom() = test(PhotoTool.Draw) { board, touch ->
        board.use(PhotoColor.Green)
        board.zoom(PhotoView(), 4f)
        val v = board.state.value.view
        touch.at(0.5f, 0.5f)
        touch.at(0.7f, 0.5f)
        touch.at()
        val s = sent.last()!!.strokes.single()
        assertEquals(PhotoColor.Green, s.color)
        assertEquals(2, s.size)
        assertEquals(v.at(0.7f, 0.5f).x, s.x(1), 1e-6f)
        assertEquals(PhotoBoard.STROKE_RADIUS / 4, s.radius, 1e-6f)
        board.zoom(board.state.value.view, 1f)
        assertTrue(sent.last()!!.strokes.single() === s)
    }

    @Test fun theFirstFingerOfAZoomDrawsNothing() = test(PhotoTool.Draw) { board, touch ->
        touch.at(0.4f, 0.5f)
        touch.at(0.4f, 0.5f, 0.6f, 0.5f)
        assertTrue(board.state.value.strokes.isEmpty())
        touch.at()
        // A real stroke stays when another finger lands late.
        touch.at(0.4f, 0.5f)
        for (i in 1..30) touch.at(0.4f + i * 0.01f, 0.5f)
        touch.at(0.7f, 0.5f, 0.2f, 0.5f)
        assertEquals(1, board.state.value.strokes.size)
    }

    @Test fun undoAndErase() = test(PhotoTool.Draw) { board, touch ->
        repeat(3) { touch.at(0.1f * it, 0.5f); touch.at(0.1f * it, 0.8f); touch.at() }
        val first = board.state.value.strokes[0]
        board.undo()
        assertEquals(2, board.state.value.strokes.size)
        assertTrue(board.state.value.strokes[0] === first)
        board.eraseAll()
        assertTrue(sent.last()!!.strokes.isEmpty())
        board.undo()
        assertTrue(board.state.value.strokes.isEmpty())
    }

    @Test fun aDrawingHasALimitAndSaysSo() = test(PhotoTool.Draw) { board, touch ->
        touch.at(0f, 0f)
        for (i in 1..PhotoBoard.MOST_POINTS + 50) touch.at(if (i % 2 == 0) 0.2f else 0.8f, 0.5f)
        assertTrue(board.state.value.full)
        assertEquals(PhotoBoard.MOST_POINTS, board.state.value.strokes.sumOf { it.size })
        touch.at()
        touch.at(0.1f, 0.1f)
        assertEquals(1, board.state.value.strokes.size)
        touch.at()
        board.undo()
        assertTrue(!board.state.value.full)
        touch.at(0.1f, 0.1f)
        assertEquals(1, board.state.value.strokes.size)
    }

    @Test fun anotherPhotoIsWholeAndPlainAndTheToolStays() = test(PhotoTool.Draw) { board, touch ->
        board.use(PhotoColor.Blue)
        board.zoom(PhotoView(), 3f)
        touch.at(0.5f, 0.5f); touch.at()
        // The same one again (its detail came, or a new capture shows it): nothing is lost.
        board.follow(mockupPhoto(4))
        assertEquals(1, sent.last()!!.strokes.size)
        assertEquals(3f, sent.last()!!.view.zoom, 1e-3f)
        val next: PhotoOnTv = mockupPhoto(5)
        board.follow(next)
        val s = sent.last()!!
        assertTrue(s.view.whole && s.strokes.isEmpty() && s.item == next.item)
        assertEquals(PhotoTool.Draw, board.state.value.tool)
        assertEquals(PhotoColor.Blue, board.state.value.color)
    }

    @Test fun leavingThePageGivesThePlainPhotoBack() = test { board, _ ->
        board.zoom(PhotoView(), 3f)
        board.follow(null)
        assertNull(sent.last())
        assertEquals(PhotoBoardState(), board.state.value)
        val n = sent.size
        // Nothing is on the TV any more: nothing is asked.
        board.move(0f, 0f, 1f, 1f, 2f)
        board.point(0.5f, 0.5f)
        board.follow(null)
        assertEquals(n, sent.size)
    }
}
