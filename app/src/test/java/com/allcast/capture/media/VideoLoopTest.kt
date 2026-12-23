package com.allcast.capture.media

import com.allcast.capture.media.PictureSource.Out
import com.allcast.model.MediaFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pictures' thread with a decoder and a clock of the test's own: which picture shows, and when. */
class VideoLoopTest {
    private var now = 0L
    private val shows = ArrayList<Pair<Long, Long>>()
    /** What the user does, when (ms). */
    private val plan = java.util.TreeMap<Long, () -> Unit>()
    private var failure: Pair<MediaFailure, String>? = null
    private val notes = ArrayList<String>()

    /** Pictures at [times] (ms), a key one each [gop]; [costMs] to decode one. [breaks]: what happens instead of the picture at that place. */
    private inner class Fake(
        val times: List<Long>, val gop: Int = 1, val costMs: Double = 0.0, var silent: Boolean = false, val breaks: Int = -1,
    ) : PictureSource {
        var at = 0
        var closed = false
        val seeks = ArrayList<Long>()
        val out = HashSet<Int>()
        override fun seek(us: Long) {
            assertTrue("given back before a seek", out.isEmpty())
            seeks += us
            at = times.indices.lastOrNull { it % gop == 0 && times[it] * 1_000 <= us } ?: 0
        }
        override fun next(): Out {
            advance((costMs * 1_000_000).toLong())
            if (silent) { advance(10_000_000); return Out.None }
            if (at == breaks) throw IllegalStateException("codec")
            if (at >= times.size) return Out.End
            return Out.Picture(at, times[at] * 1_000).also { out += at++ }
        }
        override fun skipTo(us: Long): Boolean {
            val key = times.indices.last { it % gop == 0 && times[it] * 1_000 <= us }
            return (key > at).also { if (it) at = key }
        }
        override fun show(picture: Out.Picture, atNs: Long) {
            assertTrue(out.remove(picture.index))
            assertTrue("never ahead of its time", atNs <= now)
            shows += picture.us / 1_000 to atNs / 1_000_000
        }
        override fun drop(picture: Out.Picture) { assertTrue(out.remove(picture.index)) }
        override fun close() { closed = true }
    }

    private fun advance(ns: Long) {
        val to = now + ns
        while (plan.isNotEmpty() && plan.firstKey() * 1_000_000 <= to) plan.pollFirstEntry()!!.let { now = maxOf(now, it.key * 1_000_000); it.value() }
        now = to
    }

    /** A change ends the wait. */
    private fun sleep(ns: Long) = advance(minOf(ns, plan.firstKey() * 1_000_000 - now).coerceAtLeast(0))

    private val state by lazy { PlayerState(durationMs * 1_000, false, { now }, waiter = ::sleep) }
    private var durationMs = 1_000L

    private fun run(vararg sources: PictureSource, untilMs: Long) {
        val left = ArrayDeque(sources.toList())
        plan[untilMs] = { state.over() }
        VideoLoop(state, { now }, { left.removeFirstOrNull() }, notes::add) { why, detail -> failure = why to detail; state.over() }.run()
    }

    private fun steady(ms: Long, count: Int) = List(count) { it * ms }

    @Test fun eachPictureAtItsTime() {
        val f = Fake(steady(40, 25))
        state.begin(0, true)
        run(f, untilMs = 1_500)
        // The first at once, the clock 20 ms later, and each one when due.
        assertEquals(steady(40, 25).map { it to if (it == 0L) 0 else it + 20 }, shows)
        assertTrue(state.told().ended)
        assertTrue(f.closed)
        assertNull(failure)
    }

    @Test fun aPauseHoldsTheNextPicture() {
        state.begin(0, true)
        plan[310] = { state.pause() }
        plan[60_310] = { state.play() }
        run(Fake(steady(40, 25)), untilMs = 62_000)
        // 290 ms were played; the minute of pause is not taken for a decoder that hangs.
        assertEquals(280L to 300L, shows[7])
        assertEquals(320L to 60_360L, shows[8])
        assertTrue(notes.none { "given up" in it })
    }

    @Test fun aSeekShowsThePictureOfThatMomentOnly() {
        val f = Fake(steady(40, 25), gop = 25)
        state.begin(0, false)
        plan[100] = { state.seek(500_000) }
        run(f, untilMs = 800)
        // Decoded from the key picture; nothing on the way is shown, and paused, nothing after.
        assertEquals(listOf(0L, 480L), shows.map { it.first })
        assertEquals(listOf(0L, 500_000L), f.seeks)
        assertEquals(500_000L, state.told().positionUs)
    }

    @Test fun aScreenRecordingKeepsItsPictureUntilTheNext() {
        durationMs = 12_000
        state.begin(5_000_000, true)
        run(Fake(listOf(0, 2_000, 10_000)), untilMs = 6_000)
        // The one of 2 s still stands at 5 s; the next is not shown before its time.
        assertEquals(listOf(2_000L to 0L, 10_000L to 5_020L), shows)
    }

    @Test fun pastTheLastPicture() {
        durationMs = 2_000
        state.begin(1_900_000, false)
        run(Fake(steady(40, 25)), untilMs = 500)
        assertEquals(listOf(960L), shows.map { it.first })
        assertNull(failure)
    }

    @Test fun aFileThatStartsLate() {
        state.begin(0, true)
        run(Fake(listOf(200, 240)), untilMs = 1_500)
        assertEquals(listOf(200L to 0L, 240L to 260L), shows)
    }

    @Test fun latePicturesAreDroppedButTheTvNeverStops() {
        // 25 pictures a second, 60 ms to decode one, and a single key picture: it falls behind for good.
        durationMs = 10_000
        state.begin(0, true)
        run(Fake(steady(40, 250), gop = 250, costMs = 60.0), untilMs = 14_000)
        val gaps = shows.map { it.second }.zipWithNext { a, b -> b - a }
        assertTrue("${gaps.max()} ms without a picture", gaps.max() <= 11 * 60 + 50)
        assertTrue(shows.size < 250)
        assertTrue(notes.any { it.startsWith("pictures: ") && "dropped" in it })
        assertEquals("times only go forward", shows.map { it.second }.sorted(), shows.map { it.second })
    }

    @Test fun aDecoderTooSlowGoesOnFromTheNextKeyPicture() {
        durationMs = 40_000
        state.begin(0, true)
        run(Fake(steady(40, 1_000), gop = 25, costMs = 60.0), untilMs = 38_000)
        val late = shows.maxOf { (us, at) -> at - 20 - us }
        // A second and what is decoded meanwhile, not a third of the film.
        assertTrue("$late ms behind", late < 2_000)
        assertTrue(shows.last().first > 35_000)
        assertTrue(notes.any { "jumps ahead" in it })
    }

    @Test fun aBrokenDecoderLeavesItsPlace() {
        val a = Fake(steady(40, 25), breaks = 10)
        val b = Fake(steady(40, 25))
        state.begin(0, true)
        run(a, b, untilMs = 1_500)
        assertTrue(a.closed)
        // From where it was, not from the start.
        assertEquals(1, b.seeks.size)
        assertTrue(b.seeks[0] in 340_000L..400_000L)
        assertTrue(state.told().ended)
        assertNull(failure)
    }

    @Test fun aDecoderThatGivesNothingLeavesItsPlaceThenTheVideoFails() {
        state.begin(0, true)
        run(Fake(steady(40, 25), silent = true), Fake(steady(40, 25), silent = true), untilMs = 60_000)
        assertEquals(MediaFailure.NotSupported, failure?.first)
        assertTrue("${now / 1_000_000} ms", now in 16_000_000_000..17_000_000_000)
        assertTrue(shows.isEmpty())
    }

    @Test fun aFileWithoutAPictureIsDamaged() {
        val f = Fake(emptyList())
        state.begin(0, true)
        run(f, untilMs = 1_000)
        assertEquals(MediaFailure.Unreadable, failure?.first)
        assertTrue(f.closed)
    }

    @Test fun noDecoderAtAll() {
        state.begin(0, true)
        run(untilMs = 1_000)
        assertEquals(MediaFailure.NotSupported, failure?.first)
    }

    @Test fun manySeeksInARow() {
        val f = Fake(steady(40, 250), gop = 50, costMs = 5.0)
        durationMs = 10_000
        state.begin(0, true)
        for (i in 1..10) plan[100L + i * 20] = { state.seek(i * 900_000L) }
        run(f, untilMs = 1_500)
        // Those overtaken while still decoding show nothing; the last one does, then goes on.
        assertTrue(shows.any { it.first == 9_000L })
        assertEquals(shows.last().first * 1_000.0, state.told().positionUs.toDouble(), 45_000.0)
        assertFalse(state.told().seeking)
    }

    @Test fun startsOverOnceEnded() {
        val f = Fake(steady(40, 5))
        durationMs = 200
        state.begin(0, true)
        plan[600] = { state.play() }
        run(f, untilMs = 1_200)
        assertEquals(steady(40, 5) + steady(40, 5), shows.map { it.first })
    }
}
