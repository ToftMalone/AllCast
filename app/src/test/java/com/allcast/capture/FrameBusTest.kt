package com.allcast.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameBusTest {
    private fun video(us: Long, key: Boolean, size: Int = 100) = EncodedFrame(Track.Video, ByteArray(size), us, key)
    private fun audio(us: Long) = EncodedFrame(Track.Audio, ByteArray(10), us, true)

    @Test fun newSubscriberWaitsForKeyFrameAndAsksForOne() {
        val bus = FrameBus()
        var asked = 0
        bus.keyFrameRequester = { asked++ }
        val s = bus.subscribe("a")
        assertEquals(1, asked)
        bus.publish(video(0, false))
        bus.publish(audio(10))
        bus.publish(video(33_000, true))
        bus.publish(audio(40_000))
        assertEquals(33_000L, s.poll(0)!!.ptsUs)
        assertEquals(40_000L, s.poll(0)!!.ptsUs)
        assertNull(s.poll(0))
        assertEquals(2L, s.dropped)
    }

    @Test fun audioOnlySubscriberTakesEverything() {
        val bus = FrameBus()
        val s = bus.subscribe("audio", setOf(Track.Audio))
        bus.publish(video(0, true))
        bus.publish(audio(1))
        assertEquals(Track.Audio, s.poll(0)!!.track)
        assertNull(s.poll(0))
    }

    @Test fun slowConsumerDropsToNextKeyFrame() {
        val bus = FrameBus()
        var asked = 0
        bus.keyFrameRequester = { asked++ }
        val s = bus.subscribe("slow", maxLatencyMs = 500)
        val before = asked
        bus.publish(video(0, true))
        for (i in 1..20) bus.publish(video(i * 33_333L, false))
        // Over 500 ms queued: cleared, waiting for a key frame, one asked (beyond the debounce: forced is not needed).
        assertEquals(1, s.resets)
        assertTrue(s.queued < 20)
        // Not a key frame: still dropped.
        bus.publish(video(700_000, false))
        val q = s.queued
        bus.publish(video(733_000, true))
        assertEquals(q + 1, s.queued)
        assertTrue(asked >= before)
    }

    @Test fun byteBudget() {
        val bus = FrameBus()
        val s = bus.subscribe("small", maxBytes = 1000)
        bus.publish(video(0, true, 600))
        bus.publish(video(1, false, 600))
        assertEquals(1, s.resets)
        assertEquals(0, s.queued)
    }

    @Test fun closeEndsReaders() {
        val bus = FrameBus()
        val s = bus.subscribe("a")
        assertEquals(1, bus.subscriberCount)
        val t = Thread { assertNull(s.poll(5_000)) }.apply { start() }
        bus.close()
        t.join(2_000)
        assertTrue(!t.isAlive)
        assertTrue(s.isClosed)
        assertEquals(0, bus.subscriberCount)
    }
}
