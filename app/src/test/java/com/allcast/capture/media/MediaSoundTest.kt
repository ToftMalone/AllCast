package com.allcast.capture.media

import com.allcast.FakeApp
import com.allcast.capture.AudioCodec
import com.allcast.capture.FrameBus
import com.allcast.capture.Track
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The sound of a cast of photos and videos, as PCM (no codec here): steady blocks, the video's sound or silence. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class MediaSoundTest {
    @Test fun samplesAreLittleEndian() {
        val out = ByteArray(6)
        toBytes(shortArrayOf(1, -2, 0x1234), out)
        assertArrayEquals(byteArrayOf(1, 0, -2, -1, 0x34, 0x12), out)
    }

    @Test fun steadyBlocksOfTheVideosSoundOrSilence() = runBlocking {
        val bus = FrameBus()
        val sound = MediaSound(bus, AudioCodec.Pcm16, 48_000, 2)
        val sub = bus.subscribe("test", setOf(Track.Audio))
        val t0 = System.nanoTime() / 1000
        try {
            sound.start()
            // A photo: silence, block after block.
            val quiet = List(5) { withTimeout(5_000) { sub.receive()!! } }
            assertTrue(quiet.all { f -> f.data.size == 4096 && f.data.all { it == 0.toByte() } })
            assertEquals(48_000, bus.audio.value?.sampleRate)
            // A video: its samples, read for each block's own time.
            val asked = java.util.Collections.synchronizedList(ArrayList<Long>())
            sound.source = PcmSource { pts, out -> asked += pts; out.fill(0x0102); true }
            var f = withTimeout(5_000) { sub.receive()!! }
            while (f.data[0] == 0.toByte()) f = withTimeout(5_000) { sub.receive()!! }
            assertTrue(f.ptsUs in asked)
            assertArrayEquals(byteArrayOf(2, 1, 2, 1), f.data.copyOf(4))
            assertTrue(quiet.first().ptsUs >= t0 && f.ptsUs > quiet.last().ptsUs)
            // « Son » off: silence again.
            sound.on = false
            while (f.data[0] != 0.toByte()) f = withTimeout(5_000) { sub.receive()!! }
        } finally {
            sound.close()
        }
    }
}
