package com.allcast.protocol.googlecast

import com.allcast.capture.EncodedFrame
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import com.allcast.stream.Aac
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Google Cast's pause with the TV card (MirrorSession.showCard): the card's pictures and the sound's silence keep
 * going for as long as it shows (a receiver given one key frame then nothing keeps the last picture of the screen); the
 * receiver's acknowledgement of the card's key frame is only for the journal; a plain pause (no card) as before.
 */
class MirrorSessionPauseTest {
    private val key = ByteArray(16) { it.toByte() }
    private val mask = ByteArray(16) { (it * 3).toByte() }
    private val ntp = NtpClock(wallBaseUs = 1_700_000_000_000_000, monoBaseUs = 0)
    private var now = 0L
    private val videoPackets = ArrayList<ByteArray>()
    private val audioPackets = ArrayList<ByteArray>()
    private var keyRequests = 0
    private val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
    private val video = StreamSender(1, 2, 96, FrameCrypto(key, mask), 90_000, 100, ntp, { videoPackets += it }, Random(1))
    private val audio = StreamSender(3, 4, 97, FrameCrypto(key, mask), 48_000, 100, ntp, { audioPackets += it }, Random(2))
    private val session = MirrorSession(
        FrameBus(), socket, video, audio, Aac.Config(2, 48_000, 3, 2), { keyRequests++ }, {}, nowUs = { now },
    )

    @After fun close() = socket.close()

    private fun v(pts: Long, key: Boolean = false) = session.onFrame(EncodedFrame(Track.Video, ByteArray(200), pts, key))
    private fun a(pts: Long) = session.onFrame(EncodedFrame(Track.Audio, ByteArray(20), pts, true))

    /** The receiver's Cast feedback for the video stream: every frame up to [checkpoint] received. */
    private fun ack(checkpoint: Int) {
        val b = listOf(0x80 or 15, 206, 0, 4, 0, 0, 0, 2, 0, 0, 0, 1, 'C'.code, 'A'.code, 'S'.code, 'T'.code, checkpoint, 0, 0, 100)
        session.onRtcp(ByteArray(b.size) { b[it].toByte() })
    }

    /** The same for the sound stream (a receiver acknowledges it too: unacknowledged, it stops at 300 ms in flight). */
    private fun ackAudio() {
        val cp = audio.lastFrameId.toInt() and 0xFF
        val b = listOf(0x80 or 15, 206, 0, 4, 0, 0, 0, 4, 0, 0, 0, 3, 'C'.code, 'A'.code, 'S'.code, 'T'.code, cp, 0, 0, 100)
        session.onRtcp(ByteArray(b.size) { b[it].toByte() })
    }

    @Test fun theCardKeepsComingAfterItsKeyFrameIsAcknowledged() {
        v(0, key = true)
        v(33_000)
        a(10_000)
        val done = session.showCard(100_000)
        assertFalse(done.isCompleted)
        assertTrue(session.cardShowing)
        assertFalse(session.isPaused)
        // The sound (the pause's silence) still goes: a receiver's clock follows it.
        val audioBefore = audioPackets.size
        a(70_000)
        assertTrue(audioPackets.size > audioBefore)
        v(66_000)
        assertEquals(2L, video.lastFrameId)
        // The card's key frame goes, as frame 3.
        v(100_000, key = true)
        assertEquals(3L, video.lastFrameId)
        ack(2)
        assertFalse(done.isCompleted)
        ack(3)
        assertTrue(kotlinx.coroutines.runBlocking { done.await() })
        // Acknowledged is only « received »: the card's pictures and the silence keep going, each one decodable after
        // the card's key frame (one frame after the other, none skipped).
        assertFalse(session.isPaused)
        for (i in 1..20) {
            val sent = videoPackets.size
            v(100_000 + i * 100_000L)
            assertTrue("card picture $i", videoPackets.size > sent)
            assertEquals(3L + i, video.lastFrameId)
            ack(video.lastFrameId.toInt() and 0xFF)
            val sound = audioPackets.size
            a(100_000 + i * 100_000L + 10_000)
            assertTrue("silence $i", audioPackets.size > sound)
            ackAudio()
        }
        assertEquals(keyRequests, 0)
    }

    @Test fun aKeyFrameOlderThanTheCardIsNotTheCard() {
        v(0, key = true)
        val done = session.showCard(100_000)
        v(50_000, key = true)
        ack(1)
        assertFalse(done.isCompleted)
        v(120_000, key = true)
        ack(2)
        assertTrue(kotlinx.coroutines.runBlocking { done.await() })
    }

    @Test fun aCardAlreadySentBeforeTheReceiverWasToldCounts() {
        v(0, key = true)
        // The card's key frame leaves before the controller tells the connection (frame 1).
        v(100_000, key = true)
        v(133_000)
        val done = session.showCard(100_000)
        assertFalse(done.isCompleted)
        ack(1)
        assertTrue(kotlinx.coroutines.runBlocking { done.await() })
    }

    @Test fun theDeadlineOnlyEndsTheWaitNotThePictures() {
        v(0, key = true)
        val done = session.showCard(100_000)
        v(100_000, key = true)
        now = MirrorSession.PAUSE_DEADLINE_US - 1
        ack(0)
        assertFalse(done.isCompleted)
        now = MirrorSession.PAUSE_DEADLINE_US
        ack(0)
        assertTrue(done.isCompleted)
        assertFalse(kotlinx.coroutines.runBlocking { done.await() })
        assertFalse(session.isPaused)
        val sent = videoPackets.size
        v(200_000)
        assertTrue(videoPackets.size > sent)
    }

    @Test fun aCardWithoutAKnownKeyFrameStillGoes() {
        v(0, key = true)
        val done = session.showCard(null)
        assertTrue(done.isCompleted)
        assertFalse(kotlinx.coroutines.runBlocking { done.await() })
        val sent = videoPackets.size
        v(33_000)
        assertTrue(videoPackets.size > sent)
    }

    @Test fun aResumeFromTheCardGoesOnWithoutWaiting() {
        v(0, key = true)
        val done = session.showCard(100_000)
        val keys = keyRequests
        session.setPaused(false)
        assertTrue(done.isCompleted)
        assertFalse(session.cardShowing)
        assertFalse(session.isPaused)
        assertEquals(keys, keyRequests)
        // The stream never stopped: the next picture goes on the same chain.
        val sent = videoPackets.size
        v(33_000)
        assertTrue(videoPackets.size > sent)
        val audioBefore = audioPackets.size
        a(40_000)
        assertTrue(audioPackets.size > audioBefore)
    }

    @Test fun aCardAfterAPlainPauseStartsFromAKeyFrame() {
        v(0, key = true)
        session.setPaused(true)
        val keys = keyRequests
        session.showCard(100_000)
        assertFalse(session.isPaused)
        assertEquals(keys + 1, keyRequests)
        // Nothing the receiver could not decode: the frames before a key frame are not sent.
        val sent = videoPackets.size
        v(66_000)
        assertEquals(sent, videoPackets.size)
        v(100_000, key = true)
        assertTrue(videoPackets.size > sent)
    }

    @Test fun aPlainPauseIsAsBefore() {
        v(0, key = true)
        session.setPaused(true)
        assertTrue(session.isPaused)
        val sent = videoPackets.size
        v(33_000, key = true)
        a(40_000)
        assertEquals(sent, videoPackets.size)
        val keys = keyRequests
        session.setPaused(false)
        assertFalse(session.isPaused)
        assertEquals(keys + 1, keyRequests)
        v(66_000)
        assertEquals(sent, videoPackets.size)
        v(100_000, key = true)
        assertTrue(videoPackets.size > sent)
    }
}
