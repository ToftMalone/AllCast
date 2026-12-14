package com.allcast.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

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

    /** The consumers that take the sound: what tells the capture a protocol carries it (the phone's mute follows). */
    @Test fun countsAudioConsumers() {
        val bus = FrameBus()
        assertEquals(0, bus.audioConsumers.value)
        val video = bus.subscribe("v", setOf(Track.Video))
        assertEquals(0, bus.audioConsumers.value)
        val sound = bus.subscribe("a", setOf(Track.Audio))
        val both = bus.subscribe("av")
        assertEquals(2, bus.audioConsumers.value)
        sound.close()
        assertEquals(1, bus.audioConsumers.value)
        bus.close()
        assertEquals(0, bus.audioConsumers.value)
        video.close(); both.close()
    }

    @Test fun awaitKeyFrameTakesTheFirstKeyFrameAtOrAfterTheTime() = runBlocking {
        val bus = FrameBus()
        val waiting = async(Dispatchers.Default) { bus.awaitKeyFrame(1_000, 2_000) }
        delay(50)
        // An older key frame, a newer frame that is not one, the sound: still waiting.
        bus.publish(video(500, true))
        bus.publish(video(1_200, false))
        bus.publish(audio(1_300))
        delay(50)
        assertTrue(waiting.isActive)
        bus.publish(video(1_400, true))
        assertEquals(1_400L, waiting.await())
    }

    @Test fun awaitKeyFrameGivesUpAfterItsTimeAndWhenTheBusCloses() = runBlocking {
        val bus = FrameBus()
        assertNull(bus.awaitKeyFrame(0, 30))
        val waiting = async(Dispatchers.Default) { bus.awaitKeyFrame(0, 5_000) }
        delay(50)
        bus.close()
        assertNull(waiting.await())
        // Closed: at once.
        assertNull(bus.awaitKeyFrame(0, 5_000))
    }

    // Two TVs: the encoder's output reaches every TV's bus (BusFanout).

    private fun key(pts: Long) = EncodedFrame(Track.Video, byteArrayOf(0, 0, 0, 1, 0x65), pts, key = true)
    private fun delta(pts: Long) = EncodedFrame(Track.Video, byteArrayOf(0, 0, 0, 1, 0x41), pts, key = false)
    private val format = VideoFormat(1280, 720, 30, 4_000_000, byteArrayOf(0x67), byteArrayOf(0x68))

    @Test fun theFanoutReachesEveryBus() {
        val fan = BusFanout()
        val a = FrameBus()
        val b = FrameBus()
        fan.attach(a)
        fan.attach(b)
        fan.setVideoFormat(format)
        val sa = a.subscribe("a")
        val sb = b.subscribe("b")
        fan.publish(key(1))
        fan.publish(delta(2))
        assertEquals(format, a.video.value)
        assertEquals(format, b.video.value)
        assertEquals(listOf(1L, 2L), listOf(sa.poll(0)!!.ptsUs, sa.poll(0)!!.ptsUs))
        assertEquals(listOf(1L, 2L), listOf(sb.poll(0)!!.ptsUs, sb.poll(0)!!.ptsUs))
    }

    @Test fun aLateBusGetsTheFormatAtOnceAndStartsAtAKeyFrame() {
        val fan = BusFanout()
        fan.attach(FrameBus())
        fan.setVideoFormat(format)
        fan.publish(key(1))
        val late = FrameBus()
        var asked = 0
        late.keyFrameRequester = { asked++ }
        fan.attach(late)
        assertEquals(format, late.video.value)
        val s = late.subscribe("late")
        assertEquals(1, asked)
        fan.publish(delta(2))
        assertNull(s.poll(0))
        fan.publish(key(3))
        assertEquals(3L, s.poll(0)!!.ptsUs)
    }

    @Test fun aDetachedBusGetsNothing() {
        val fan = BusFanout()
        val a = FrameBus()
        fan.attach(a)
        val s = a.subscribe("a")
        fan.detach(a)
        fan.publish(key(1))
        assertNull(s.poll(0))
    }

    @Test fun aSlowTvOnOneBusDoesNotDropTheOthersFrames() {
        val fan = BusFanout()
        val a = FrameBus()
        val b = FrameBus()
        fan.attach(a)
        fan.attach(b)
        val slow = a.subscribe("slow", maxLatencyMs = 100)
        val fast = b.subscribe("fast", maxLatencyMs = 100_000)
        fan.publish(key(0))
        for (i in 1..20) fan.publish(delta(i * 33_000L))
        assertTrue(slow.resets > 0)
        var n = 0
        while (fast.poll(0) != null) n++
        assertEquals(21, n)
        assertEquals(0, fast.resets)
    }

    @Test fun theCardsKeyFrameIsAwaitedOnTheEncodersOutput() = runBlocking {
        val fan = BusFanout()
        val builtIn = FrameBus()
        val other = FrameBus()
        fan.attach(builtIn)
        fan.attach(other)
        // The first TV left: its bus is detached, the wait still works.
        fan.detach(builtIn)
        val waiting = async(Dispatchers.Default) { fan.awaitKeyFrame(1_000, 2_000) }
        Thread.sleep(50)
        fan.publish(key(500))
        fan.publish(delta(1_500))
        fan.publish(key(2_000))
        assertEquals(2_000L, waiting.await())
        fan.close()
        assertNull(fan.awaitKeyFrame(0, 1_000))
    }
}
