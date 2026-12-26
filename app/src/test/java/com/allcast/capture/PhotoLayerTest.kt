package com.allcast.capture

import com.allcast.model.FrameArea
import com.allcast.model.PhotoColor
import com.allcast.model.PhotoStroke
import com.allcast.model.PhotoView
import com.allcast.model.TV_ASPECT
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Where the photo and the strokes go on the TV, and what of the strokes is worked out again (the GL itself needs a GPU). */
class PhotoLayerTest {
    private fun stroke(vararg xy: Float) = PhotoStroke(PhotoColor.Red, 0.01f).apply { for (i in xy.indices step 2) add(xy[i], xy[i + 1]) }

    @Test fun theWholePhotoFillsTheScreen() {
        val q = FloatArray(8)
        PhotoGeometry.quad(FrameArea.FULL, PhotoView(), q)
        assertArrayEquals(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f), q, 1e-6f)
        PhotoGeometry.quad(FrameArea(0.25f, 0.25f, 0.5f, 0.5f), PhotoView(2f), q)
        assertArrayEquals(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f), q, 1e-6f)
    }

    @Test fun aStrokeIsWhereThePhotoIs() {
        val v = PhotoView(3f, 0.4f, 0.6f)
        val u = FloatArray(4)
        PhotoGeometry.view(v, u)
        val q = FloatArray(8)
        // The corner of an area and the same point as a stroke's.
        PhotoGeometry.quad(FrameArea(0.35f, 0.55f, 0.1f, 0.1f), v, q)
        assertEquals(q[4], 0.35f * TV_ASPECT * u[0] + u[2], 1e-5f)
        assertEquals(q[5], 0.55f * u[1] + u[3], 1e-5f)
    }

    @Test fun onlyWhatIsNewIsWorkedOut() {
        val m = StrokeMesh()
        val a = stroke(0f, 0f, 1f, 0f, 1f, 1f)
        assertEquals(0, m.update(listOf(a)))
        assertEquals(2, m.count(0))
        assertEquals(m.floats, m.update(listOf(a)))
        a.add(2f, 2f)
        assertEquals(2 * StrokeMesh.SEGMENT, m.update(listOf(a)))
        assertEquals(3, m.count(0))
        val b = stroke(0.5f, 0.5f)
        assertEquals(3 * StrokeMesh.SEGMENT, m.update(listOf(a, b)))
        assertEquals(1, m.count(1))
        // A dot, then a line: its only segment is another one.
        b.add(0.6f, 0.5f)
        assertEquals(3 * StrokeMesh.SEGMENT, m.update(listOf(a, b)))
        assertEquals(1, m.count(1))
        assertEquals(0.6f * TV_ASPECT, m.data[3 * StrokeMesh.SEGMENT + 2], 1e-6f)
        assertEquals(3 * StrokeMesh.SEGMENT, m.update(listOf(a)))
        assertEquals(1, m.strokes)
        assertEquals(0, m.update(emptyList()))
        assertEquals(0, m.strokes)
    }

    @Test fun anotherDrawingAfterAnUndoTakesItsPlace() {
        val m = StrokeMesh()
        val a = stroke(0f, 0f, 1f, 0f)
        m.update(listOf(a, stroke(0f, 0f, 1f, 1f, 0f, 1f)))
        val c = stroke(0.2f, 0.3f, 0.4f, 0.5f)
        assertEquals(StrokeMesh.SEGMENT, m.update(listOf(a, c)))
        assertEquals(0.3f, m.data[StrokeMesh.SEGMENT + 1], 0f)
        assertEquals(2 * StrokeMesh.SEGMENT, m.floats)
    }

    @Test fun manyStrokesAndPointsFit() {
        val m = StrokeMesh()
        val all = List(100) { i -> stroke(*FloatArray(200) { (it + i) / 300f }) }
        m.update(all)
        assertEquals(100, m.strokes)
        assertEquals(99 * 99, m.start(99))
        assertEquals(all[99].x(98) * TV_ASPECT, m.data[(m.start(99) + 98) * StrokeMesh.SEGMENT], 0f)
    }
}
