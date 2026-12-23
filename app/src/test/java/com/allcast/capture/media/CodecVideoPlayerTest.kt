package com.allcast.capture.media

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import com.allcast.FakeApp
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import java.nio.ByteBuffer
import java.util.Collections

/**
 * The player's dealings with MediaCodec, on Robolectric's fake one (it gives back what it is given: nothing is decoded):
 * its calls in a right order, the tracks fed and closed, a decoder refused. Real codecs are for a phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class CodecVideoPlayerTest {
    /** [count] samples [stepUs] apart, each full of [value]. */
    private class Track(val count: Int, val stepUs: Long, val size: Int, val value: Short, val gop: Int = 1) : TrackReader {
        private var at = 0
        @Volatile var closed = false
        val seeks: MutableList<Long> = Collections.synchronizedList(ArrayList())
        override fun seek(us: Long) { seeks += us; at = (us / stepUs).toInt().coerceIn(0, count - 1) / gop * gop }
        override fun read(into: ByteBuffer): Int {
            if (at >= count) return -1
            into.clear()
            repeat(size / 2) { into.put(value.toByte()).put((value.toInt() shr 8).toByte()) }
            return size
        }
        override val us get() = if (at < count) at * stepUs else -1
        override val key get() = at % gop == 0
        override fun advance() { at++ }
        override fun close() { closed = true }
    }

    private val video = MediaFormat.createVideoFormat("video/avc", 1920, 1080)
    private val audio = MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2)
    private val pictures = Track(25, 40_000, 64, 1)
    private val sound = Track(48, 20_833, 4_000, 0x1234)
    private val surface = Surface(SurfaceTexture(0))
    private val notes: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val failures: MutableList<Pair<MediaFailure, String>> = Collections.synchronizedList(ArrayList())

    private fun codec(name: String, refuse: Boolean = false) = ShadowMediaCodec.addDecoder(
        name,
        ShadowMediaCodec.CodecConfig(8_192, 8_192, object : ShadowMediaCodec.CodecConfig.Codec {
            override fun process(i: ByteBuffer, o: ByteBuffer) { o.put(i) }
            override fun onConfigured(f: MediaFormat?, s: Surface?, c: android.media.MediaCrypto?, flags: Int) {
                if (refuse) throw IllegalArgumentException("refused")
            }
        }),
    )

    private fun player(vararg decoders: String) = CodecVideoPlayer(
        VideoInfo(1920, 1080, 1_000, true), 1_000_000, pictures, decoders.map { Decoder(it, video) }, sound, listOf(Decoder("sound", audio)),
    )

    private fun until(what: String, ok: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        while (!ok()) {
            assertTrue("$what; notes $notes, failures $failures", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    @After fun clear() = ShadowMediaCodec.clearCodecs()

    @Test fun playsToTheEndGoesBackAndCloses() {
        listOf("good", "sound").forEach { codec(it) }
        val p = player("good")
        p.start(surface, 0, true, 48_000, 2, notes::add) { why, d -> failures += why to d }
        val block = ShortArray(2_048)
        until("some sound") { p.sound.read(System.nanoTime() / 1000, block) && block[2_047] == 0x1234.toShort() }
        assertTrue(p.playback.value.run { playing && !seeking && hasSound && durationMs == 1_000L })
        until("the end") { p.playback.value.ended }
        assertEquals(1_000L, p.playback.value.positionMs)
        // From the start again, then elsewhere.
        p.play()
        until("playing again") { p.playback.value.run { playing && !seeking } }
        p.pause()
        p.seekTo(600)
        until("moved") { p.playback.value.run { positionMs == 600L && !seeking } && 600_000L in pictures.seeks }
        assertFalse(p.playback.value.playing)
        p.close()
        p.close()
        assertTrue(pictures.closed && sound.closed)
        assertTrue(failures.toString(), failures.isEmpty())
        assertTrue(notes.toString(), notes.any { it.startsWith("decoder: good, video/avc 1920×1080") } && notes.none { "given up" in it })
    }

    @Test fun aRefusedDecoderLeavesItsPlace() {
        codec("bad", refuse = true)
        codec("good")
        codec("sound")
        val p = player("bad", "good")
        p.start(surface, 400, false, 44_100, 2, notes::add) { why, d -> failures += why to d }
        until("a picture") { p.playback.value.run { !seeking && positionMs == 400L } && notes.any { it.startsWith("decoder: good") } }
        p.close()
        assertTrue("decoder: bad refused" in notes)
        assertTrue(failures.isEmpty())
    }

    @Test fun noDecoderFailsOnceAndTheFilesAreClosed() {
        codec("bad", refuse = true)
        codec("sound")
        val p = player("bad")
        p.start(surface, 0, true, 48_000, 2, notes::add) { why, d -> failures += why to d }
        until("a failure") { failures.isNotEmpty() }
        p.close()
        assertEquals(listOf(MediaFailure.NotSupported to "video/avc, no decoder started"), failures.toList())
        assertTrue(pictures.closed && sound.closed)
    }

    @Test fun withoutItsSoundTheVideoPlaysAllTheSame() {
        codec("good")
        codec("sound", refuse = true)
        val p = player("good")
        p.start(surface, 0, true, 48_000, 2, notes::add) { why, d -> failures += why to d }
        until("the end") { p.playback.value.ended }
        assertFalse(p.playback.value.hasSound)
        assertTrue(notes.any { it.startsWith("sound: no decoder started") })
        p.close()
        assertTrue(failures.isEmpty())
    }

    @Test fun closedBeforeItStarts() {
        val p = player("good")
        p.close()
        assertTrue(pictures.closed && sound.closed)
    }

    @Test fun aSeekBeforeAnyOutputGivesTheSetupDataAgain() {
        val given = ArrayList<List<Byte>>()
        ShadowMediaCodec.addDecoder("spy", ShadowMediaCodec.CodecConfig(8_192, 8_192) { i, o ->
            given += ByteArray(minOf(4, i.remaining())).also { i.duplicate().get(it) }.toList()
            o.put(i)
        })
        val f = MediaFormat.createVideoFormat("video/avc", 640, 480).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0, 0, 1, 103)))
            setByteBuffer("csd-1", ByteBuffer.wrap(byteArrayOf(0, 0, 1, 104)))
        }
        fun codec() = MediaCodec.createByCodecName("spy").apply { configure(f, surface, null, 0); start() }
        val setup = listOf(listOf<Byte>(0, 0, 1, 103), listOf<Byte>(0, 0, 1, 104))
        val early = codec()
        val feed = Feed(early, f, pictures)
        // Nothing queued yet: nothing lost.
        feed.seek(0)
        assertTrue(given.isEmpty())
        // The input went in, nothing came out yet.
        feed.fill()
        given.clear()
        feed.seek(40_000)
        assertEquals(setup, given)
        early.release()
        // Once it answered, it has read them.
        val late = CodecPictures(codec(), f, pictures)
        late.seek(0)
        var out = late.next()
        while (out !is PictureSource.Out.Picture) out = late.next()
        given.clear()
        late.drop(out)
        late.seek(0)
        late.next()
        assertTrue(given.none { it in setup })
        late.close()
    }

    @Test fun aJumpAheadOrBackToItsPlace() {
        codec("good")
        val t = Track(60, 40_000, 64, 1, gop = 25)
        val c = CodecPictures(MediaCodec.createByCodecName("good").apply { configure(video, surface, null, 0); start() }, video, t)
        fun next(): Long {
            var out = c.next()
            while (out !is PictureSource.Out.Picture) out = c.next()
            c.drop(out)
            return out.us
        }
        c.seek(0)
        val seen = List(3) { next() }
        assertEquals(listOf(0L, 40_000L, 80_000L), seen)
        // No key picture on the way: it goes on where it was.
        assertFalse(c.skipTo(900_000))
        assertEquals(120_000L, next())
        assertTrue(c.skipTo(1_500_000))
        assertEquals(1_000_000L, next())
        assertEquals(1_040_000L, next())
        c.close()
    }

    @Test fun aFileThatIsGone() {
        val item = MediaItem(1, MediaType.Video, "secret name", "", uri = "content://media/external/video/media/1")
        val r = CodecVideoOpener(RuntimeEnvironment.getApplication().contentResolver).open(item)
        assertTrue(r is VideoOpen.Failed)
        assertEquals(MediaFailure.Gone, (r as VideoOpen.Failed).why)
        assertEquals("FileNotFoundException", r.detail)
    }
}
