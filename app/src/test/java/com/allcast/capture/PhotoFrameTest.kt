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
        val r = detector.detect(f.rgba, f.w, f.h)?.rect
        assertNotNull(r)
        r!!
        assertEquals(0f, r.left, 0.01f)
        assertEquals(1f, r.right, 0.01f)
        assertEquals(80f / 240, r.top, 0.01f)
        assertEquals(160f / 240, r.bottom, 0.01f)
    }

    @Test fun portraitPhotoOnALandscapeScreen() {
        val f = Frame(240, 108).apply { photo(70, 0, 170, 108) }
        val r = detector.detect(f.rgba, f.w, f.h)!!.rect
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
        val r = detector.detect(f.rgba, f.w, f.h)!!.rect
        assertEquals(60f / 240, r.top, 0.01f)
        assertEquals(180f / 240, r.bottom, 0.01f)
    }

    @Test fun galleryToolbarsOverTheBarsAreIgnored() {
        val f = Frame(108, 240).apply {
            photo(0, 70, 108, 170)
            textLines(8, 20, 4, 30) // back arrow and title
            textLines(222, 234, 10, 98) // share, edit, delete
        }
        val r = detector.detect(f.rgba, f.w, f.h)!!.rect
        assertEquals(70f / 240, r.top, 0.01f)
        assertEquals(170f / 240, r.bottom, 0.01f)
    }

    @Test fun aDarkModeListIsNoPhoto() {
        val f = Frame(108, 240).apply { statusBar(7); textLines(12, 232); gestureHandle() }
        assertTrue(detector.detect(f.rgba, f.w, f.h)?.light != true)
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

    private val tall = NormRect(0f, 0.2f, 1f, 0.8f)
    private fun CropTracker.see(r: NormRect?, now: Long, held: Boolean = false, still: Boolean = true, sharp: Boolean = true) =
        offer(r?.let { Finding(it, sharp = sharp) }, now, held, still)

    /** A 16:9 video on a portrait phone, 62 rows of 240, painted by [scene]; [bars]: the gallery's background. */
    private fun video(bar: Int = 0, scene: Frame.() -> Unit) = Frame(110, 240).apply {
        if (bar > 0) for (y in 0 until h) for (x in 0 until w) {
            val o = (y * w + x) * 4
            for (c in 0..2) rgba[o + c] = bar.toByte()
        }
        scene(); statusBar(7); gestureHandle()
    }
    private val frame169 = NormRect(0f, 89f / 240, 1f, 151f / 240)

    private fun assertCovers(frame: NormRect, r: NormRect?) =
        assertTrue("$r cuts into $frame", r != null && r.contains(frame, 0.0045f))

    /** Plays [frames] (one readback every 250 ms) through the detector and the tracker. */
    private class Player {
        val detector = BarDetector()
        val tracker = CropTracker()
        var now = 0L
        fun show(f: Frame, ms: Long = 250): NormRect? {
            val end = now + ms
            while (now < end) {
                now += 250
                val held = tracker.crop?.let { detector.barsHold(f.rgba, f.w, f.h, it) } ?: false
                tracker.offer(detector.detect(f.rgba, f.w, f.h), now, held, detector.still(f.rgba, f.w, f.h))
            }
            return tracker.crop
        }
    }

    @Test fun aDarkSkyThatIsNotFlatIsPicture() {
        // Noise from 3 to 14: darker than any threshold on black, yet not the bars' flat colour.
        val f = video {
            for (y in 89 until 130) for (x in 0 until w) px(x, y, 3 + (x * 7 + y * 13) % 12)
            photo(0, 130, 110, 151)
        }
        assertTrue(detector.detect(f.rgba, f.w, f.h)!!.rect.near(frame169, 0.005f))
    }

    @Test fun aSideLostInBlackGetsTheOtherSidesBar() {
        // The top 20 rows of the video are pure black.
        val f = video { photo(0, 109, 110, 151) }
        assertTrue(detector.detect(f.rgba, f.w, f.h)!!.rect.near(frame169, 0.005f))
    }

    @Test fun aSubjectOnPureBlackIsNotCropped() {
        // An oval subject in the middle of a black 16:9 picture: no edge to be seen, the usual shape around it.
        val f = video {
            for (y in 96 until 144) for (x in 25 until 85) {
                val dx = (x - 55) / 30.0; val dy = (y - 120) / 24.0
                if (dx * dx + dy * dy < 1) px(x, y, 180)
            }
        }
        val r = detector.detect(f.rgba, f.w, f.h)!!
        assertCovers(frame169, r.rect)
        assertTrue(r.rect.near(frame169, 0.01f) && !r.sharp)
    }

    @Test fun aDarkGreyBackgroundIsFoundToo() {
        val f = video(bar = 18) { photo(0, 89, 110, 151) }
        assertTrue(detector.detect(f.rgba, f.w, f.h)!!.rect.near(frame169, 0.005f))
        // And a black scene on it is picture, not bar.
        val g = video(bar = 18) { for (y in 89 until 151) for (x in 0 until w) px(x, y, if (x in 40..70 && y in 100..140) 200 else 0) }
        assertTrue(detector.detect(g.rgba, g.w, g.h)!!.rect.near(frame169, 0.005f))
    }

    @Test fun darkScenesNeverEatIntoAVideo() {
        val p = Player()
        val bright = List(4) { i -> video { photo(0, 89, 110, 151); photo(i * 20, 95, i * 20 + 30, 120) } }
        repeat(12) { p.show(bright[it % 4]) }
        val crop = p.tracker.crop!!
        assertTrue(crop.near(frame169, 0.005f))
        val scenes = listOf(
            video { photo(0, 100, 110, 140) }, // darker at the top and the bottom
            video { photo(40, 105, 70, 135) }, // a spotlight
            video { photo(0, 120, 110, 151) }, // the lower half
            video { photo(0, 89, 50, 151) }, // the left side
            video { textLines(110, 130, 30, 80) }, // credits
            video { }, // black
        )
        for (s in scenes) {
            assertEquals(crop, p.show(s, 3_000))
            assertEquals(crop, p.show(bright[0], 500))
        }
        // Half a minute of black, then the picture again: no move at all.
        assertEquals(crop, p.show(video { }, 30_000))
        assertEquals(crop, p.show(bright[1], 500))
    }

    @Test fun aVideoThatStartsInTheDarkGrowsToItsFrame() {
        val p = Player()
        p.show(video { photo(0, 100, 110, 140) }, 1_000)
        val crop = p.show(video { photo(0, 89, 110, 151) }, 500)
        assertCovers(frame169, crop)
        assertEquals(crop, p.show(video { photo(0, 100, 110, 140) }, 250))
    }

    @Test fun theToolbarsDuringADarkSceneDoNotLoseTheFrame() {
        val p = Player()
        val a = video { photo(0, 89, 110, 151) }
        val crop = p.show(a, 1_000)!!
        val controls = video { photo(30, 100, 80, 140); photo(0, 170, 110, 215) }
        assertNull(p.show(controls, 1_000))
        // A lit part whose own edges are no clear lines.
        val spotlight = video { photo(35, 100, 75, 141); photo(45, 97, 62, 144) }
        assertEquals(crop, p.show(spotlight, 750))
    }

    @Test fun swipingBetweenPhotosFollowsEach() {
        val p = Player()
        val upright = video { photo(0, 47, 110, 193) }
        val wide = video { photo(0, 89, 110, 151) }
        assertTrue(p.show(upright, 750)!!.near(NormRect(0f, 47f / 240, 1f, 193f / 240), 0.005f))
        assertTrue(p.show(wide, 1_000)!!.near(frame169, 0.005f))
        assertTrue(p.show(upright, 500)!!.near(NormRect(0f, 47f / 240, 1f, 193f / 240), 0.005f))
        // The grid: the whole screen.
        assertNull(p.show(Frame(110, 240).apply { photo(0, 30, 110, 240) }, 750))
    }

    @Test fun theCropComesOnlyOnceThePhotoHoldsStill() {
        val t = CropTracker()
        assertNull(t.see(photo, 0))
        assertNull(t.see(photo.copy(top = 0.335f), 250))
        assertEquals(photo, t.see(photo, 500))
        // One pixel of a readback more: the same crop. Two: taken in.
        assertEquals(photo, t.see(photo.copy(bottom = 0.674f), 750))
        val more = photo.copy(bottom = 0.68f)
        t.see(more, 1_000)
        assertEquals(more, t.see(more, 1_300))
    }

    @Test fun findingsThatMoveNeverMakeACrop() {
        val t = CropTracker()
        for (i in 0 until 20) assertNull(t.see(if (i % 2 == 0) photo else NormRect(0.1f, 0.2f, 0.9f, 0.6f), i * 250L))
        // A finding every other readback, nothing between.
        val u = CropTracker()
        for (i in 0 until 20) assertNull(u.see(if (i % 2 == 0) photo else null, i * 250L))
        // Text on black, however long.
        val v = CropTracker()
        for (i in 0 until 20) assertNull(v.offer(Finding(photo, light = false), i * 250L))
    }

    @Test fun theCropGoesAfterHalfASecondOfLightOutside() {
        val t = CropTracker()
        t.see(photo, 0); t.see(photo, 300)
        assertEquals(photo, t.see(null, 500)) // one readback without: kept (a tap shows the toolbars…)
        assertEquals(photo, t.see(photo, 750)) // …back
        assertEquals(photo, t.see(null, 1_000))
        assertEquals(photo, t.see(null, 1_250))
        assertNull(t.see(null, 1_500))
    }

    @Test fun lightOutsideTheBarsIsTold() {
        val grid = Frame(108, 240).apply { photo(0, 10, 108, 230) }
        assertTrue(!detector.barsHold(grid.rgba, grid.w, grid.h, photo))
        val toolbars = Frame(108, 240).apply { photo(0, 80, 108, 160); textLines(8, 20, 4, 30); textLines(222, 234, 10, 98) }
        assertTrue(detector.barsHold(toolbars.rgba, toolbars.w, toolbars.h, photo))
    }

    @Test fun aSmallerPictureTakesTheCropOnlyWithSharpEdges() {
        val t = CropTracker()
        t.see(tall, 0); t.see(tall, 300)
        for (i in 1..40) assertEquals(tall, t.see(photo, 300 + i * 250L, held = true, sharp = false))
        // The next photo: still, sharp.
        assertEquals(tall, t.see(photo, 11_000, held = true))
        assertEquals(photo, t.see(photo, 11_500, held = true))
    }

    @Test fun insideAVideoASmallerPictureWaitsLongerEachTime() {
        val t = CropTracker()
        var now = 0L
        fun play(r: NormRect, ms: Long): NormRect? { val end = now + ms; while (now < end) { now += 250; t.see(r, now, held = true, still = false) }; return t.crop }
        assertEquals(tall, play(tall, 3_000))
        assertEquals(tall, play(photo, 3_750))
        assertEquals(photo, play(photo, 750))
        assertEquals(tall, play(tall, 750))
        assertEquals(tall, play(photo, 7_500))
        assertEquals(photo, play(photo, 1_000))
    }

    @Test fun lightThatComesAndGoesAroundTheCropIsAllTakenIn() {
        val t = CropTracker()
        t.see(photo, 0); t.see(photo, 300)
        t.see(NormRect(0f, 0.3f, 1f, 0.7f), 500)
        t.see(tall, 750)
        assertEquals(tall, t.see(NormRect(0f, 0.3f, 1f, 0.7f), 1_000))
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
