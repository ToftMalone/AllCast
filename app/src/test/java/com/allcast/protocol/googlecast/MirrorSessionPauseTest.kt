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
 * Google Cast's pause after the TV card (MirrorSession.setPaused with the card's key frame time): the video goes on
 * until the card's key frame is sent and acknowledged, the sound stops at once, then nothing; a deadline; a resume
 * that cancels it.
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

    @Test fun theCardIsSentAndAcknowledgedThenNothing() {
        v(0, key = true)
        v(33_000)
        a(10_000)
        val audioBefore = audioPackets.size
        val done = session.setPaused(true, afterKeyUs = 100_000)
        assertFalse(done.isCompleted)
        // Still sending the pictures; the sound is the pause's already.
        v(66_000)
        a(70_000)
        assertEquals(audioBefore, audioPackets.size)
        assertEquals(2L, video.lastFrameId)
        // The card's key frame goes, as frame 3.
        v(100_000, key = true)
        assertEquals(3L, video.lastFrameId)
        ack(2)
        assertFalse(done.isCompleted)
        assertFalse(session.isPaused)
        ack(3)
        assertTrue(done.isCompleted)
        assertTrue(kotlinx.coroutines.runBlocking { done.await() })
        assertTrue(session.isPaused)
        assertTrue(video.isAcked(3))
        // Nothing more.
        val sent = videoPackets.size
        v(133_000)
        v(166_000, key = true)
        assertEquals(sent, videoPackets.size)
    }

    @Test fun aKeyFrameOlderThanTheCardIsNotTheCard() {
        v(0, key = true)
        val done = session.setPaused(true, afterKeyUs = 100_000)
        v(50_000, key = true)
        ack(1)
        assertFalse(done.isCompleted)
        v(120_000, key = true)
        ack(2)
        assertTrue(kotlinx.coroutines.runBlocking { done.await() })
    }

    @Test fun aCardAlreadySentBeforeThePauseCounts() {
        v(0, key = true)
        // The card's key frame leaves before the controller asks for the pause (frame 1).
        v(100_000, key = true)
        v(133_000)
        val done = session.setPaused(true, afterKeyUs = 100_000)
        assertFalse(done.isCompleted)
        ack(1)
        assertTrue(kotlinx.coroutines.runBlocking { done.await() })
        assertTrue(session.isPaused)
    }

    @Test fun theDeadlinePausesWithoutTheAcknowledgement() {
        v(0, key = true)
        val done = session.setPaused(true, afterKeyUs = 100_000)
        v(100_000, key = true)
        now = MirrorSession.PAUSE_DEADLINE_US - 1
        ack(0)
        assertFalse(done.isCompleted)
        now = MirrorSession.PAUSE_DEADLINE_US
        ack(0)
        assertTrue(done.isCompleted)
        assertFalse(kotlinx.coroutines.runBlocking { done.await() })
        assertTrue(session.isPaused)
    }

    @Test fun aResumeWhilePausingCancelsThePause() {
        v(0, key = true)
        val done = session.setPaused(true, afterKeyUs = 100_000)
        val keys = keyRequests
        val resumed = session.setPaused(false)
        assertTrue(done.isCompleted)
        assertTrue(resumed.isCompleted)
        assertFalse(session.isPaused)
        assertEquals(keys + 1, keyRequests)
        // As after any resume: from a key frame on, and the sound again.
        val sent = videoPackets.size
        v(33_000)
        assertEquals(sent, videoPackets.size)
        v(66_000, key = true)
        assertTrue(videoPackets.size > sent)
        val audioBefore = audioPackets.size
        a(70_000)
        assertTrue(audioPackets.size > audioBefore)
    }

    @Test fun aPlainPauseIsAsBefore() {
        v(0, key = true)
        val done = session.setPaused(true)
        assertTrue(done.isCompleted)
        assertTrue(session.isPaused)
        val sent = videoPackets.size
        v(33_000, key = true)
        assertEquals(sent, videoPackets.size)
        val keys = keyRequests
        session.setPaused(false)
        assertFalse(session.isPaused)
        assertEquals(keys + 1, keyRequests)
        v(66_000, key = true)
        assertTrue(videoPackets.size > sent)
    }
}
