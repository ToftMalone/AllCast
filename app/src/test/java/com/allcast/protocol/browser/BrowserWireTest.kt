package com.allcast.protocol.browser

import com.allcast.cast.CastError
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.model.MediaType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The control channel's JSON, the messages both ways, and the live fMP4 stream a viewer gets. */
class BrowserWireTest {
    @Test fun jsonWritesAndReadsFlatObjects() {
        val s = BrowserJson.obj("t" to "media", "title" to "« Été » \"x\"\n\\", "start" to 1500L, "play" to true, "vol" to 0.5f, "none" to null)
        assertEquals("""{"t":"media","title":"« Été » \"x\"\n\\","start":1500,"play":true,"vol":0.5}""", s)
        val m = BrowserJson.read(s)!!
        assertEquals("« Été » \"x\"\n\\", m["title"])
        assertEquals(1500.0, m["start"])
        assertEquals(true, m["play"])
        assertEquals(false, m.containsKey("none"))
    }

    @Test fun jsonReadsWhatBrowsersWrite() {
        val m = BrowserJson.read(""" { "t" : "pong", "id": 3, "pos": 1.25e0, "seq": null, "q": {"a": [1, 2, "é"]} } """)!!
        assertEquals("pong", m["t"])
        assertEquals(1.25, m["pos"])
        assertNull(m["seq"])
        assertEquals(listOf(1.0, 2.0, "é"), (m["q"] as Map<*, *>)["a"])
    }

    @Test fun malformedJsonIsIgnored() {
        assertNull(BrowserJson.read("{\"t\":"))
        assertNull(BrowserJson.read("[1,2]"))
        assertNull(BrowserJson.read("{} trailing"))
        assertNull(BrowserJson.read(""))
        assertNull(BrowserWire.parse("{\"t\":\"nonsense\"}"))
        assertNull(BrowserWire.parse("{\"t\":\"pong\"}")) // no id
    }

    @Test fun phoneMessages() {
        assertEquals("""{"t":"hello","v":1}""", BrowserWire.hello())
        assertEquals("""{"t":"wait"}""", BrowserWire.waiting())
        assertEquals("""{"t":"paused","on":true}""", BrowserWire.paused(true))
        assertEquals("""{"t":"cmd","op":"play"}""", BrowserWire.play())
        assertEquals("""{"t":"cmd","op":"pause"}""", BrowserWire.pause())
        assertEquals("""{"t":"cmd","op":"seek","ms":61000}""", BrowserWire.seek(61_000))
        assertEquals("""{"t":"cmd","op":"volume","level":1}""", BrowserWire.volume(3f))
        assertEquals("""{"t":"stop"}""", BrowserWire.stopMedia())
        assertEquals("""{"t":"end"}""", BrowserWire.end())
        assertEquals("""{"t":"ping","id":7}""", BrowserWire.ping(7))
        val media = RemoteMedia("http://192.168.1.24:8080/tok/media/12.mp4", "video/mp4", MediaType.Video, "Plage", artworkUrl = "http://192.168.1.24:8080/tok/art/12.jpg")
        val m = BrowserJson.read(BrowserWire.media(media, 5000, play = false, volume = 0.25f))!!
        assertEquals("media", m["t"])
        assertEquals("video", m["kind"])
        assertEquals(media.url, m["url"])
        assertEquals("video/mp4", m["mime"])
        assertEquals("Plage", m["title"])
        assertEquals(media.artworkUrl, m["art"])
        assertEquals(5000.0, m["start"])
        assertEquals(false, m["play"])
        assertEquals(0.25, m["vol"])
        assertEquals(false, m.containsKey("subtitle"))
        assertEquals("photo", BrowserWire.kind(MediaType.Photo))
        assertEquals("audio", BrowserWire.kind(MediaType.Audio))
    }

    @Test fun pageMessages() {
        assertEquals(BrowserWire.In.Hello(true), BrowserWire.parse("""{"t":"hello","mse":true,"managed":false}"""))
        assertEquals(BrowserWire.In.Hello(false), BrowserWire.parse("""{"t":"hello","mse":false}"""))
        assertEquals(
            BrowserWire.In.Pong(4, 2, 12.5, 0.08, true),
            BrowserWire.parse("""{"t":"pong","id":4,"seq":2,"pos":12.5,"buf":0.08,"playing":true,"frames":375,"dropped":0}"""),
        )
        assertEquals(BrowserWire.In.Pong(5, null, null, null, false), BrowserWire.parse("""{"t":"pong","id":5,"seq":null,"pos":null}"""))
        val st = BrowserWire.parse("""{"t":"status","url":"u","state":"playing","pos":1234.4,"dur":60000,"vol":0.7,"muted":false,"err":null}""")
        assertEquals(BrowserWire.In.Status("u", PlaybackState.Playing, 1234, 60000, 0.7f, false, null), st)
        val bad = BrowserWire.parse("""{"t":"status","url":"u","state":"idle","err":"unsupported"}""") as BrowserWire.In.Status
        assertTrue(bad.error is CastError.MediaNotSupported)
        val net = BrowserWire.parse("""{"t":"status","url":"u","state":"idle","err":"network"}""") as BrowserWire.In.Status
        assertTrue(net.error is CastError.Failed)
        assertEquals(PlaybackState.Buffering, (BrowserWire.parse("""{"t":"status","state":"buffering","dur":"x"}""") as BrowserWire.In.Status).state)
        assertEquals(PlaybackState.Ended, (BrowserWire.parse("""{"t":"status","state":"ended"}""") as BrowserWire.In.Status).state)
        assertEquals(BrowserWire.In.Reset, BrowserWire.parse("""{"t":"reset"}"""))
        assertEquals(BrowserWire.In.Error("codec"), BrowserWire.parse("""{"t":"error","what":"codec","mime":"x"}"""))
    }

    @Test fun codecStringComesFromTheSps() {
        // profile_idc 0x64 (High), constraint flags 0x00, level_idc 0x1E (3.0); AAC-LC is object type 2.
        val m = LiveMuxer({ TestH264.video }, { TestH264.audio })
        val out = m.write(TestH264.frame(key = true, ptsUs = 1_000_000))
        val live = BrowserJson.read((out[0] as Out.Text).text)!!
        assertEquals("live", live["t"])
        assertEquals("video/mp4; codecs=\"avc1.64001E,mp4a.40.2\"", live["mime"])
        assertEquals(1.0, live["seq"])
        assertEquals(640.0, live["w"])
        assertEquals(360.0, live["h"])
        assertEquals(true, live["audio"])
        val noAudio = LiveMuxer({ TestH264.video }, { null })
        val l2 = BrowserJson.read((noAudio.write(TestH264.frame(true, 0))[0] as Out.Text).text)!!
        assertEquals("video/mp4; codecs=\"avc1.64001E\"", l2["mime"])
        assertEquals(false, l2["audio"])
    }

    private fun boxType(b: ByteArray) = String(b, 4, 4, Charsets.ISO_8859_1)

    @Test fun aStreamStartsAtAKeyFrameWithItsInitSegment() {
        val m = LiveMuxer({ TestH264.video }, { TestH264.audio })
        assertEquals(emptyList<Out>(), m.write(TestH264.audioFrame(0)))
        assertEquals(emptyList<Out>(), m.write(TestH264.frame(key = false, ptsUs = 0)))
        val first = m.write(TestH264.frame(key = true, ptsUs = 100_000))
        assertEquals(2, first.size) // live + init; the key frame waits for its successor (its duration)
        val init = (first[1] as Out.Binary).bytes
        assertEquals("ftyp", boxType(init))
        assertEquals(100_000L, m.baseUs)
        val audio = m.write(TestH264.audioFrame(110_000))
        assertEquals("moof", boxType((audio.single() as Out.Binary).bytes))
        val next = m.write(TestH264.frame(key = false, ptsUs = 133_333))
        val frag = (next.single() as Out.Binary).bytes
        assertEquals("moof", boxType(frag))
        // tfdt of the key frame: decode time 0 (90 kHz) in the stream that started with it.
        val tfdt = indexOf(frag, "tfdt".toByteArray())
        assertTrue(tfdt > 0)
        assertArrayEquals(ByteArray(8), frag.copyOfRange(tfdt + 8, tfdt + 16))
    }

    @Test fun aNewGenerationOrARestartStartsANewStream() {
        var video = TestH264.video
        val m = LiveMuxer({ video }, { TestH264.audio })
        m.write(TestH264.frame(true, 0))
        m.write(TestH264.frame(false, 33_333))
        assertEquals(1, m.seq)
        // The encoder restarted (rotation): frames of generation 1; nothing until its key frame.
        video = TestH264.video.copy(width = 360, height = 640, generation = 1)
        assertEquals(emptyList<Out>(), m.write(TestH264.frame(false, 66_666, generation = 1)))
        val again = m.write(TestH264.frame(true, 100_000, generation = 1))
        val live = BrowserJson.read((again[0] as Out.Text).text)!!
        assertEquals(2.0, live["seq"])
        assertEquals(360.0, live["w"])
        assertEquals(100_000L, m.baseUs)
        // The page reset its pipeline.
        m.restart()
        assertEquals(emptyList<Out>(), m.write(TestH264.frame(false, 133_333, generation = 1)))
        assertEquals(3.0, BrowserJson.read((m.write(TestH264.frame(true, 166_666, generation = 1))[0] as Out.Text).text)!!["seq"])
    }

    @Test fun theAudioTrackAppearingStartsANewStream() {
        var audio: com.allcast.capture.AudioFormat? = null
        val m = LiveMuxer({ TestH264.video }, { audio })
        m.write(TestH264.frame(true, 0))
        assertEquals("video/mp4; codecs=\"avc1.64001E\"", m.mimeType)
        audio = TestH264.audio
        assertEquals(emptyList<Out>(), m.write(TestH264.frame(false, 33_333)))
        m.write(TestH264.frame(true, 66_666))
        assertEquals("video/mp4; codecs=\"avc1.64001E,mp4a.40.2\"", m.mimeType)
        assertEquals(2, m.seq)
    }

    @Test fun latencyIsThePhoneClockMinusTheShownFrame() {
        // Ping sent at 10.000 s, answered at 10.020 s (20 ms round trip): the page read its position at ~10.010 s.
        // The stream started at a frame captured at 9.000 s and the page shows position 0.850 s: captured at 9.850 s.
        val l = BrowserHub.latencyMs(10_000_000_000L, 10_020_000_000L, 9_000_000L, 0.850)!!
        assertEquals(160.0, l, 0.01)
        assertNull(BrowserHub.latencyMs(10_000_000_000L, 10_020_000_000L, 9_000_000L, 2.0)) // ahead of the phone: nonsense
    }

    private fun indexOf(a: ByteArray, b: ByteArray): Int {
        outer@ for (i in 0..a.size - b.size) {
            for (j in b.indices) if (a[i + j] != b[j]) continue@outer
            return i
        }
        return -1
    }
}
