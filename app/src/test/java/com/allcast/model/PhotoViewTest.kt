package com.allcast.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The part of a photo the TV shows: never out of the photo, never lost. */
class PhotoViewTest {
    /** 4:3 in 16:9, and a photo taken upright. */
    private val wide = FrameArea(0.125f, 0f, 0.75f, 1f)
    private val tall = FrameArea(0.34f, 0f, 0.32f, 1f)

    @Test fun theWholePhotoIsTheLeast() {
        val v = PhotoView().moved(wide, 0.2f, 0.2f, 0.8f, 0.8f, factor = 0.3f)
        assertEquals(PhotoView(), v)
        assertTrue(v.whole)
    }

    @Test fun theZoomHasALimit() = assertEquals(PhotoView.MAX_ZOOM, PhotoView().zoomedTo(wide, 50f).zoom, 0f)

    @Test fun whatIsUnderTheFingersStaysThere() {
        val from = PhotoView(2f, 0.5f, 0.5f)
        val p = from.at(0.4f, 0.6f)
        val q = from.moved(wide, 0.4f, 0.6f, 0.45f, 0.55f, factor = 1.5f).at(0.45f, 0.55f)
        assertEquals(p.x, q.x, 1e-5f)
        assertEquals(p.y, q.y, 1e-5f)
    }

    @Test fun aMoveStopsAtThePhotosEdges() {
        val v = PhotoView(4f, 0.5f, 0.5f)
        val a = v.moved(wide, 0f, 0f, 100f, 100f)
        assertEquals(0.125f, a.left, 1e-5f)
        assertEquals(0f, a.top, 1e-5f)
        val b = v.moved(wide, 0f, 0f, -100f, -100f)
        assertEquals(0.875f, b.area.right, 1e-5f)
        assertEquals(1f, b.area.bottom, 1e-5f)
    }

    @Test fun aSideSmallerThanTheScreenStaysInItsMiddle() {
        val v = PhotoView().zoomedTo(tall, 2f, 0.1f, 0.1f)
        assertEquals(0.5f, v.x, 1e-5f)
        assertTrue(v.top >= 0f)
        assertEquals(tall.left, PhotoView().zoomedTo(tall, 4f, 0f, 0.5f).left, 1e-5f)
    }

    @Test fun whatTwoAreasShare() {
        assertEquals(FrameArea(0.125f, 0f, 0.375f, 0.5f), wide.with(FrameArea(0f, 0f, 0.5f, 0.5f)))
        assertNull(wide.with(FrameArea(0f, 0f, 0.1f, 1f)))
    }

    @Test fun aStrokeKeepsItsPointsAsItGrows() {
        val s = PhotoStroke(PhotoColor.Red, 0.01f)
        for (i in 0 until 1000) s.add(i.toFloat(), -i.toFloat())
        assertEquals(1000, s.size)
        for (i in 0 until 1000) { assertEquals(i.toFloat(), s.x(i), 0f); assertEquals(-i.toFloat(), s.y(i), 0f) }
    }
}
