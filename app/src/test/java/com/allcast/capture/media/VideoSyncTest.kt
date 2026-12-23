package com.allcast.capture.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.exp

/**
 * A video's pictures and sound together, with its real threads, clock, resampler and queue: only the decoders are the
 * test's. The sound claps every half second; each clap must be sent for the very moment of its picture.
 */
class VideoSyncTest {
    private var lengthUs = 8_000_000L
    private val shows = Collections.synchronizedList(ArrayList<Pair<Long, Long>>())

    /** 25 pictures a second, a key one each second. */
    private inner class Pictures : PictureSource {
        private var next = 0
        override fun seek(us: Long) { next = (us / 1_000_000 * 25).toInt() }
        override fun next(): PictureSource.Out =
            if (next * 40_000L >= lengthUs) PictureSource.Out.End else PictureSource.Out.Picture(next, next * 40_000L).also { next++ }
        override fun skipTo(us: Long) = false
        override fun show(picture: PictureSource.Out.Picture, atNs: Long) { shows += picture.us to atNs }
        override fun drop(picture: PictureSource.Out.Picture) = Unit
        override fun close() = Unit
    }

    /** 44.1 kHz mono, 1024 samples at a time: a short bump at 0.25 s, 0.75 s… */
    private inner class Claps : SoundSource {
        private var block = 0L
        override fun seek(us: Long) { block = us * 44_100 / 1_000_000 / 1024 }
        override fun next(): SoundSource.Out {
            if (block * 1024 * 1_000_000 / 44_100 >= lengthUs) return SoundSource.Out.End
            val pcm = ByteBuffer.allocate(2048).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 1024) {
                val t = (block * 1024 + i) / 44_100.0
                val d = (t % 0.5 - 0.25) * 1000
                pcm.putShort((30_000 * exp(-d * d * 8)).toInt().toShort())
            }
            pcm.flip()
            return SoundSource.Out.Sound(block * 1024 * 1_000_000 / 44_100, pcm, PcmFormat(44_100, 1)).also { block++ }
        }
        override fun close() = Unit
    }

    /** When each clap is sent (its loudest sample, ns), as the session's sound reads and stamps its blocks. */
    private fun listen(track: SoundTrack, claps: MutableList<Long>, on: () -> Boolean) {
        val anchor = System.nanoTime() / 1000
        val out = ShortArray(2048)
        var done = 0L
        while (on()) {
            val pts = anchor + done * 1_000_000 / 48_000
            (pts - System.nanoTime() / 1000).let { if (it > 0) Thread.sleep(it / 1000, (it % 1000 * 1000).toInt()) }
            if (track.read(pts, out)) {
                for (i in 1 until 1023) {
                    val v = out[i * 2]
                    if (v > 25_000 && v >= out[i * 2 - 2] && v > out[i * 2 + 2]) claps += pts * 1000 + i * 1_000_000_000L / 48_000
                    assertEquals("both sides", v, out[i * 2 + 1])
                }
            }
            done += 1024
        }
    }

    /** « Son de la vidéo sur la TV » off, or a TV that takes no sound: nobody reads it, and the video ends all the same. */
    @Test fun aVideoWhoseSoundNobodyReadsEnds() {
        lengthUs = 4_000_000
        val state = PlayerState(lengthUs, true)
        val track = SoundTrack(state.clock).apply { setFormat(48_000, 2) }
        val problems = Collections.synchronizedList(ArrayList<String>())
        state.begin(0, true)
        val threads = listOf(
            thread { VideoLoop(state, open = { Pictures() }) { why, d -> problems += "$why $d" }.run() },
            thread { SoundLoop(state, Claps(), track, { if ("given up" in it) problems += it }).run() },
        )
        // Turned on again late in the video: heard at once, not once the decoder has caught up.
        val late = System.nanoTime() + 10_000_000_000
        while (state.told().positionUs < 3_200_000 && System.nanoTime() < late) Thread.sleep(5)
        assertTrue("sound at 3.2 s", track.line!!.queue.read(state.clockUs(), ShortArray(2048)))
        val until = System.nanoTime() + 10_000_000_000
        while (!state.told().ended && System.nanoTime() < until) Thread.sleep(10)
        assertTrue(state.told().ended)
        assertFalse(state.told().playing)
        state.over()
        threads.forEach { it.join(2_000) }
        assertTrue(problems.toString(), problems.isEmpty())
    }

    @Test fun eachClapGoesWithItsPicture() {
        val state = PlayerState(lengthUs, true)
        val track = SoundTrack(state.clock).apply { setFormat(48_000, 2) }
        val claps = Collections.synchronizedList(ArrayList<Long>())
        val problems = Collections.synchronizedList(ArrayList<String>())
        state.begin(0, true)
        val threads = listOf(
            thread { VideoLoop(state, open = { Pictures() }) { why, d -> problems += "$why $d" }.run() },
            thread { SoundLoop(state, Claps(), track, { if ("given up" in it) problems += it }).run() },
            thread { runCatching { listen(track, claps) { state.job() != null } }.onFailure { problems += it.toString() } },
        )
        Thread.sleep(1_500)
        state.pause()
        Thread.sleep(300)
        state.play()
        Thread.sleep(700)
        state.seek(5_100_000)
        Thread.sleep(1_200)
        // Another protocol, then back: the sound starts again where the pictures are.
        track.setFormat(44_100, 2)
        Thread.sleep(50)
        track.setFormat(48_000, 2)
        val until = System.nanoTime() + 10_000_000_000
        while (!state.told().ended && System.nanoTime() < until) Thread.sleep(10)
        assertTrue(state.told().ended)
        assertEquals(lengthUs, state.told().positionUs)
        state.over()
        threads.forEach { it.join(2_000) }
        assertTrue(problems.toString(), problems.isEmpty())
        assertTrue("${claps.size} claps", claps.size >= 6)
        var checked = 0
        for (c in claps.toList()) {
            // The pictures shown around it, and where each says the clap should be: at 250 ms of a half second.
            val near = shows.toList().filter { abs(it.second - c) < 45_000_000 }
            if (near.isEmpty()) continue
            val off = near.minOf { (us, ns) ->
                val media = us + (c - ns) / 1000
                abs(Math.floorMod(media, 500_000L) - 250_000)
            }
            assertTrue("a clap $off µs away from its picture", off < 200)
            checked++
        }
        assertTrue("$checked claps checked", checked >= 5)
    }
}
