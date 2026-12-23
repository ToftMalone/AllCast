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

    @Test fun twoOverflowsInARowStillGetTheirKeyFrame() {
        // An encoder with no periodic key frame (a cast of photos and videos) and a reader held up for a while.
        val bus = FrameBus()
        var asked = 0
        bus.keyFrameRequester = { asked++ }
        val s = bus.subscribe("stalled", maxLatencyMs = 250)
        var us = 0L
        fun send(key: Boolean) { bus.publish(video(us, key)); us += 33_333 }
        send(true)
        // The debounce runs from the subscription's own request.
        Thread.sleep(520)
        while (s.resets == 0) send(false)
        assertEquals(2, asked)
        // The key frame asked for comes, is queued, and is lost with the queue: too soon for the bus to ask again.
        send(true)
        while (s.resets == 1) send(false)
        assertEquals(2, asked)
        // The sound alone asks nothing; the pictures lost since do, as soon as the bus lets them.
        Thread.sleep(520)
        bus.publish(audio(us))
        assertEquals(2, asked)
        send(false)
        send(false)
        assertEquals(3, asked)
        send(true)
        assertEquals(1, s.queued)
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

    @Test fun awaitKeyFrameTakesOnlyTheCardsOwnPicture() = runBlocking {
        // The card drawn at 1 000 µs; the encoder's repeat of the screen's last picture (500 µs + 100 ms) takes the
        // key frame asked for: stamped after the card, it is not the card, and the TV would keep the screen.
        val card = CardPictures().apply { drawn(1_000_000, before = 500_000) }
        val bus = FrameBus()
        val waiting = async(Dispatchers.Default) { bus.awaitKeyFrame(1_000, 2_000, card::contains) }
        delay(50)
        bus.publish(video(100_500, true))
        delay(50)
        assertTrue(waiting.isActive)
        // The card drawn again as a key frame.
        bus.publish(video(250_000, true))
        assertEquals(250_000L, waiting.await())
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
}
