package com.allcast.capture.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The sound that waits for its time: found by it, continuous, never blocking who reads. */
class PcmQueueTest {
    /** 1 kHz, one channel: a sample a millisecond, whose value is its own time. */
    private val q = PcmQueue(1_000, 1, capacityMs = 500).apply { clear(0) }
    private fun ms(from: Int, n: Int) = ShortArray(n) { (from + it).toShort() }
    private fun read(ms: Int, n: Int = 10) = ShortArray(n).also { q.read(ms * 1_000L, it) }

    @Test fun theSoundOfEachMoment() {
        q.write(0, ms(0, 100))
        assertEquals(100L, q.bufferedMs())
        assertArrayEquals(ms(0, 10), read(0))
        assertArrayEquals(ms(10, 10), read(10))
        // The clock jumped: so does the sound.
        assertArrayEquals(ms(50, 10), read(50))
        assertEquals(40L, q.bufferedMs())
    }

    @Test fun roundedTimesMakeNoClick() {
        val stereo = PcmQueue(48_000, 2).apply { clear(0) }
        // Blocks of 1024 samples, their times rounded to the millisecond, as some files have them.
        for (b in 0 until 50) stereo.write(Math.round(b * 1024 / 48.0) * 1_000, ShortArray(2048) { ((b * 1024 + it / 2) % 30_000).toShort() })
        val out = ShortArray(2048)
        for (b in 0 until 50) {
            assertTrue(stereo.read(Math.round(b * 1024 / 48.0 + if (b % 2 == 0) 0.4 else -0.4) * 1_000 + b % 3, out))
            for (i in 0 until 1024) assertEquals(((b * 1024 + i) % 30_000).toShort(), out[i * 2 + 1])
        }
    }

    @Test fun silenceWhereThereIsNoSound() {
        q.write(0, ms(1, 20))
        q.write(60_000, ms(61, 20))
        assertArrayEquals(ShortArray(10) { if (it < 5) (16 + it).toShort() else 0 }, read(15))
        assertArrayEquals(ShortArray(10), read(30))
        assertArrayEquals(ShortArray(10) { if (it < 5) 0 else (61 + it - 5).toShort() }, read(55))
        // Past the end, and before the start.
        assertFalse(q.read(200_000, ShortArray(10)))
        q.clear(1_000_000)
        q.write(1_000_000, ms(1, 50))
        assertArrayEquals(ShortArray(10) { if (it < 4) 0 else (it - 3).toShort() }, read(996))
    }

    @Test fun whatComesTwiceOrTooSoonIsLeftOut() {
        q.clear(30_000)
        // The blocks before the place asked for, then one that overlaps it.
        q.write(0, ms(0, 20))
        q.write(20_000, ms(20, 20))
        assertEquals(10L, q.bufferedMs())
        assertArrayEquals(ShortArray(10) { (30 + it).toShort() }, read(30))
    }

    @Test fun aReaderAheadIsCaughtUpWith() {
        q.write(0, ms(0, 50))
        assertFalse(q.read(300_000, ShortArray(10)))
        q.write(50_000, ms(50, 200))
        assertFalse(q.read(310_000, ShortArray(10)))
        q.write(250_000, ms(250, 150))
        assertArrayEquals(ms(320, 10), read(320))
    }

    @Test fun aPauseGoesBackToItsPlace() {
        q.write(0, ms(0, 100))
        read(0)
        read(10)
        q.still()
        // Stopped at 13 ms, in the middle of the block already sent.
        assertArrayEquals(ms(13, 10), read(13))
    }

    @Test fun aFullQueueWaitsForRoomAndLongSoundGoesThrough() {
        val done = CountDownLatch(1)
        val t = thread {
            for (b in 0 until 30) q.write(b * 100_000L, ms(b * 100, 100))
            done.countDown()
        }
        assertFalse(done.await(100, TimeUnit.MILLISECONDS))
        assertEquals(500L, q.bufferedMs())
        for (b in 0 until 300) {
            val until = System.nanoTime() + 5_000_000_000
            while (q.endUs() < (b + 1) * 10_000L && System.nanoTime() < until) Thread.sleep(1)
            assertArrayEquals(ms(b * 10, 10), read(b * 10))
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        t.join()
    }

    @Test fun unreadSoundMakesRoomAsTimeGoes() {
        val slow = PcmQueue(1_000, 1, capacityMs = 1_000).apply { clear(0) }
        val clock = java.util.concurrent.atomic.AtomicLong(0)
        val done = CountDownLatch(1)
        thread {
            for (b in 0 until 30) slow.write(b * 100_000L, ms(b * 100, 100), clockUs = clock::get)
            done.countDown()
        }
        // The time stands still (a pause): it waits.
        assertFalse(done.await(100, TimeUnit.MILLISECONDS))
        assertEquals(1_000_000L, slow.endUs())
        // Whoever reads again finds the sound of now.
        clock.set(1_500_000)
        val until = System.nanoTime() + 5_000_000_000
        while (slow.endUs() < 2_000_000L && System.nanoTime() < until) Thread.sleep(1)
        assertArrayEquals(ms(1_500, 10), ShortArray(10).also { slow.read(1_500_000, it) })
        clock.set(2_500_000)
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(3_000_000L, slow.endUs())
    }

    @Test fun aWriterThatWaitsIsFreed() {
        q.write(0, ms(0, 500))
        val answers = java.util.concurrent.LinkedBlockingQueue<Boolean>()
        var wanted = true
        thread { answers += q.write(500_000, ms(500, 100)) { synchronized(answers) { wanted } } }
        assertEquals(null, answers.poll(80, TimeUnit.MILLISECONDS))
        synchronized(answers) { wanted = false }
        assertEquals(false, answers.poll(5, TimeUnit.SECONDS))
        thread { answers += q.write(500_000, ms(500, 100)) }
        assertEquals(null, answers.poll(80, TimeUnit.MILLISECONDS))
        q.close()
        assertEquals(false, answers.poll(5, TimeUnit.SECONDS))
    }

    @Test fun startsAndStopsAreSoftened() {
        val e = SoundEdges(1_000, 1)
        assertFalse(e.shape(ShortArray(10), false))
        val first = ShortArray(10) { 1_000 }
        assertTrue(e.shape(first, true))
        assertArrayEquals(shortArrayOf(0, 200, 400, 600, 800, 1_000, 1_000, 1_000, 1_000, 1_000), first)
        val next = ShortArray(10) { 1_000 }
        e.shape(next, true)
        assertArrayEquals(ShortArray(10) { 1_000 }, next)
        val after = ShortArray(10)
        assertTrue(e.shape(after, false))
        assertArrayEquals(shortArrayOf(800, 600, 400, 200, 0, 0, 0, 0, 0, 0), after)
        assertFalse(e.shape(after, false))
    }
}
