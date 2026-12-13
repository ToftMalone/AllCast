package com.allcast.capture

import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Gallery photos fullscreen on the TV: the bars found in a readback, the hysteresis, where the crop goes. */
class PhotoFrameTest {
    /** A readback (rows top first), black, painted with [paint]. */
    private class Frame(val w: Int, val h: Int) {
        val rgba = ByteArray(w * h * 4).also { b -> for (i in 3 until b.size step 4) b[i] = -1 }
        private val rnd = Random(7)

        fun px(x: Int, y: Int, v: Int) {
            val o = (y * w + x) * 4
            rgba[o] = v.toByte(); rgba[o + 1] = (v * 0.9).toInt().toByte(); rgba[o + 2] = (v * 0.8).toInt().toByte()
        }

        /** A photo: varied light colours, with a few dark pixels as any picture has. */
        fun photo(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0 until y1) for (x in x0 until x1) px(x, y, if (rnd.nextInt(100) < 4) 5 else 60 + rnd.nextInt(190))
        }

        /** The status bar's clock and icons: white bits over a third of the top rows. */
        fun statusBar(rows: Int) {
            for (y in 1 until rows) for (x in 0 until w) if (x % 3 == 0 && (x < w / 4 || x > w * 3 / 4)) px(x, y, 255)
        }

        fun gestureHandle() {
            for (y in h - 4 until h - 2) for (x in w * 35 / 100 until w * 65 / 100) px(x, y, 230)
        }

        /** Light text lines on black from [y0] to [y1] (a dark-mode list). */
        fun textLines(y0: Int, y1: Int, x0: Int = 4, x1: Int = w - 4) {
            for (y in y0 until y1) if ((y / 3) % 2 == 0) for (x in x0 until x1) if (x % 2 == 0) px(x, y, 220)
        }
    }

    private val detector = BarDetector()

    @Test fun landscapePhotoOnAPortraitScreen() {
        val f = Frame(108, 240).apply { photo(0, 80, 108, 160); statusBar(7); gestureHandle() }
        val r = detector.detect(f.rgba, f.w, f.h)
        assertNotNull(r)
        r!!
        assertEquals(0f, r.left, 0.01f)
        assertEquals(1f, r.right, 0.01f)
        assertEquals(80f / 240, r.top, 0.01f)
        assertEquals(160f / 240, r.bottom, 0.01f)
    }

    @Test fun portraitPhotoOnALandscapeScreen() {
        val f = Frame(240, 108).apply { photo(70, 0, 170, 108) }
        val r = detector.detect(f.rgba, f.w, f.h)!!
        assertEquals(70f / 240, r.left, 0.01f)
        assertEquals(170f / 240, r.right, 0.01f)
        assertEquals(0f, r.top, 0.01f)
        assertEquals(1f, r.bottom, 0.01f)
    }

    @Test fun aDarkStripeInsideThePhotoStaysInIt() {
        val f = Frame(108, 240).apply {
            photo(0, 60, 108, 100); photo(0, 130, 108, 180) // black between 100 and 130: a night sky
            statusBar(7)
        }
        val r = detector.detect(f.rgba, f.w, f.h)!!
        assertEquals(60f / 240, r.top, 0.01f)
        assertEquals(180f / 240, r.bottom, 0.01f)
    }

    @Test fun galleryToolbarsOverTheBarsAreIgnored() {
        val f = Frame(108, 240).apply {
            photo(0, 70, 108, 170)
            textLines(8, 20, 4, 30) // back arrow and title
            textLines(222, 234, 10, 98) // share, edit, delete
        }
        val r = detector.detect(f.rgba, f.w, f.h)!!
        assertEquals(70f / 240, r.top, 0.01f)
        assertEquals(170f / 240, r.bottom, 0.01f)
    }

    @Test fun aDarkModeListIsNoPhoto() {
        val f = Frame(108, 240).apply { statusBar(7); textLines(12, 232); gestureHandle() }
        assertNull(detector.detect(f.rgba, f.w, f.h))
    }

    @Test fun contentToOneSideIsNoPhoto() {
        // A dark-mode chat with one picture near the top: the bars are not even.
        val f = Frame(108, 240).apply { statusBar(7); photo(0, 30, 108, 110) }
        assertNull(detector.detect(f.rgba, f.w, f.h))
        // A card in the middle of a page that is not barred on the sides it does not fill.
        val g = Frame(108, 240).apply { photo(30, 60, 108, 180) }
        assertNull(detector.detect(g.rgba, g.w, g.h))
    }

    @Test fun aScreenFullOfPictureOrBlackOrATinyThumbnailIsNoPhoto() {
        val full = Frame(108, 240).apply { photo(0, 0, 108, 240) }
        assertNull(detector.detect(full.rgba, full.w, full.h))
        val black = Frame(108, 240).apply { statusBar(7) }
        assertNull(detector.detect(black.rgba, black.w, black.h))
        val tiny = Frame(108, 240).apply { photo(44, 110, 64, 130) }
        assertNull(detector.detect(tiny.rgba, tiny.w, tiny.h))
    }

    private val photo = NormRect(0f, 0.33f, 1f, 0.67f)

    @Test fun theCropComesOnlyOnceThePhotoHoldsStill() {
        val t = CropTracker()
        assertNull(t.offer(photo, 0))
        assertNull(t.offer(photo.copy(top = 0.335f), 250))
        assertEquals(photo, t.offer(photo, 500))
        // A finding within 2 %: the same crop.
        assertEquals(photo, t.offer(photo.copy(bottom = 0.68f), 750))
    }

    @Test fun findingsThatMoveNeverMakeACrop() {
        val t = CropTracker()
        for (i in 0 until 20) assertNull(t.offer(if (i % 2 == 0) photo else NormRect(0.1f, 0.2f, 0.9f, 0.6f), i * 250L))
        // A finding every other readback, nothing between.
        val u = CropTracker()
        for (i in 0 until 20) assertNull(u.offer(if (i % 2 == 0) photo else null, i * 250L))
    }

    @Test fun theCropGoesAfterHalfASecondWithoutBars() {
        val t = CropTracker()
        t.offer(photo, 0); t.offer(photo, 300)
        assertEquals(photo, t.crop)
        assertEquals(photo, t.offer(null, 500)) // one readback without: kept (a tap shows the toolbars…)
        assertEquals(photo, t.offer(photo, 750)) // …back
        assertEquals(photo, t.offer(null, 1_000))
        assertEquals(photo, t.offer(null, 1_250))
        assertNull(t.offer(null, 1_500))
    }

    @Test fun aDarkSceneKeepsTheCropWhileItsBarsHold() {
        // A video fades to black: nothing is found any more, but the bars stay dark.
        val f = Frame(108, 240).apply { photo(0, 80, 108, 160); statusBar(7); gestureHandle() }
        val t = CropTracker()
        val first = detector.detect(f.rgba, f.w, f.h)!!
        t.offer(first, 0); t.offer(first, 300)
        val crop = t.crop!!
        val black = Frame(108, 240).apply { statusBar(7); gestureHandle() }
        assertNull(detector.detect(black.rgba, black.w, black.h))
        assertTrue(detector.barsHold(black.rgba, black.w, black.h, crop))
        var now = 300L
        while (now < 2_300) {
            now += 250
            assertEquals(crop, t.offer(detector.detect(black.rgba, black.w, black.h), now, detector.barsHold(black.rgba, black.w, black.h, crop)))
        }
        // The light comes back: the same crop, no move.
        assertEquals(crop, t.offer(detector.detect(f.rgba, f.w, f.h), now + 250, true))
        // A dark night shot between its bars holds too, though it would not be found anew.
        val night = Frame(108, 240).apply { photo(0, 150, 108, 160); statusBar(7) }
        assertTrue(detector.barsHold(night.rgba, night.w, night.h, crop))
    }

    @Test fun lightOutsideTheCropEndsItAndBarsHoldOnlySoLong() {
        val t = CropTracker()
        t.offer(photo, 0); t.offer(photo, 300)
        // The gallery's grid comes back: light above and below the crop.
        val grid = Frame(108, 240).apply { photo(0, 10, 108, 230) }
        assertTrue(!detector.barsHold(grid.rgba, grid.w, grid.h, photo))
        val toolbars = Frame(108, 240).apply { photo(0, 80, 108, 160); textLines(8, 20, 4, 30); textLines(222, 234, 10, 98) }
        assertTrue(detector.barsHold(toolbars.rgba, toolbars.w, toolbars.h, photo))
        assertEquals(photo, t.offer(null, 500, false))
        assertNull(t.offer(null, 1_000, false))
        // Bars that hold, but no picture for ten seconds: the crop goes all the same.
        val v = CropTracker()
        v.offer(photo, 0); v.offer(photo, 300)
        assertEquals(photo, v.offer(null, 500, true))
        assertEquals(photo, v.offer(null, 10_000, true))
        assertNull(v.offer(null, 10_500, true))
    }

    @Test fun theNextPhotoReplacesTheCrop() {
        val t = CropTracker()
        t.offer(photo, 0); t.offer(photo, 300)
        val next = NormRect(0.2f, 0f, 0.8f, 1f)
        assertEquals(photo, t.offer(next, 600))
        assertEquals(next, t.offer(next, 900))
    }

    @Test fun findingsThatNeverSettleEndTheCrop() {
        val t = CropTracker()
        t.offer(photo, 0); t.offer(photo, 300)
        var now = 300L
        var i = 0
        while (t.crop != null && now < 5_000) {
            now += 250
            t.offer(NormRect(0f, 0.1f + (i++ % 2) * 0.1f, 1f, 0.9f), now)
        }
        assertNull(t.crop)
        assertTrue(now - 300 in 1_500..2_000)
    }

    @Test fun thePhotoFillsTheFrameAspectKept() {
        // A 3:2 landscape photo across a 1080 × 2400 phone: 1080 × 816, in a 1920 × 1080 frame.
        val crop = NormRect(0f, 792f / 2400, 1f, 1608f / 2400)
        val d = CropMath.destination(crop, 1080, 2400, 1920, 1080)
        assertEquals(1080, d.height)
        assertEquals(1430, d.width)
        assertEquals((1920 - 1430) / 2, d.x)
        assertEquals(0, d.y)
        // A wider than 16:9 picture: letter boxes.
        val wide = CropMath.destination(NormRect(0f, 0.45f, 1f, 0.55f), 1080, 2400, 1920, 1080)
        assertEquals(1920, wide.width)
        assertTrue(wide.y > 0 && wide.y + wide.height <= 1080)
    }

    @Test fun theMoveEasesBetweenTheTwo() {
        assertEquals(0f, CropMath.ease(0f), 0f)
        assertEquals(0.5f, CropMath.ease(0.5f), 1e-6f)
        assertEquals(1f, CropMath.ease(1f), 0f)
        assertEquals(1f, CropMath.ease(3f), 0f)
        assertTrue(CropMath.ease(0.25f) < 0.25f && CropMath.ease(0.75f) > 0.75f)
        assertTrue(NormRect(0f, 0.165f, 1f, 0.835f).near(CropMath.lerp(NormRect.FULL, photo, 0.5f), 1e-5f))
        assertEquals(ContentRect(5, 0, 15, 10), CropMath.lerp(ContentRect(0, 0, 10, 10), ContentRect(10, 0, 20, 10), 0.5f))
    }

    @Test fun textureCoordinatesCountFromTheBottom() {
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f), CropMath.texCoords(NormRect.FULL), 0f)
        assertArrayEquals(
            floatArrayOf(0.25f, 0.25f, 0.75f, 0.25f, 0.25f, 0.9f, 0.75f, 0.9f),
            CropMath.texCoords(NormRect(0.25f, 0.1f, 0.75f, 0.75f)), 1e-6f,
        )
        // The relay's own array, written again for each frame.
        val out = FloatArray(8)
        assertTrue(CropMath.texCoords(NormRect(0.25f, 0.1f, 0.75f, 0.75f), out) === out)
        assertArrayEquals(CropMath.texCoords(NormRect.FULL), CropMath.texCoords(NormRect.FULL, out), 0f)
    }
}
