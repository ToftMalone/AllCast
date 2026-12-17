package com.allcast.protocol.googlecast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the journal says of the delay: the receiver's playout delay against the one offered, the phone's share, skips. */
class LatencyNotesTest {
    @Test fun saysOnceWhetherTheReceiverTookTheOfferedDelay() {
        val n = LatencyNotes(100)
        assertTrue(n.next(MirrorSession.Stats(), 1_000).isEmpty())
        val first = n.next(MirrorSession.Stats(playoutDelayMs = 100, audioPlayoutDelayMs = 100), 2_000)
        assertEquals(1, first.size)
        assertTrue(first[0].ok)
        assertTrue(first[0].text, first[0].text.contains("100 ms, as offered"))
        assertTrue(n.next(MirrorSession.Stats(playoutDelayMs = 100, audioPlayoutDelayMs = 100), 3_000).isEmpty())

        val other = LatencyNotes(100).next(MirrorSession.Stats(playoutDelayMs = 400, audioPlayoutDelayMs = 300), 1_000)
        assertEquals(2, other.size)
        assertFalse(other[0].ok)
        assertTrue(other[0].text, other[0].text.contains("400 ms, not the 100 ms offered"))
        assertTrue(other[1].text, other[1].text.contains("sound's playout delay is 300 ms"))
    }

    @Test fun givesThePhonesShareAfterFiveSeconds() {
        val n = LatencyNotes(100)
        val s = MirrorSession.Stats(playoutDelayMs = 100, roundTripMs = 8, sendDelayAvgMs = 31, sendDelayMaxMs = 52)
        n.next(s, 1_000)
        assertTrue(n.next(s, 4_000).isEmpty())
        val lines = n.next(s, 5_000)
        assertEquals(1, lines.size)
        assertTrue(lines[0].text, lines[0].text.contains("31 ms on average, 52 ms at most") && lines[0].text.contains("round trip 8 ms"))
        assertTrue(n.next(s, 6_000).isEmpty())
    }

    @Test fun skipsAreToldAtMostEveryTenSeconds() {
        val n = LatencyNotes(100)
        assertTrue(n.next(MirrorSession.Stats(videoRefused = 0), 1_000).isEmpty())
        val first = n.next(MirrorSession.Stats(videoRefused = 3, busResets = 1), 2_000)
        assertEquals(1, first.size)
        assertFalse(first[0].ok)
        assertTrue(first[0].text, first[0].text.contains("3 picture and 0 sound frames refused") && first[0].text.contains("1 skips"))
        assertTrue(n.next(MirrorSession.Stats(videoRefused = 5, busResets = 1), 6_000).isEmpty())
        assertEquals(1, n.next(MirrorSession.Stats(videoRefused = 5, busResets = 1), 12_000).size)
        // Nothing new: nothing said.
        assertTrue(n.next(MirrorSession.Stats(videoRefused = 5, busResets = 1), 30_000).isEmpty())
    }

    @Test fun theFirstRefusalIsToldOnceWithWhatWasFound() {
        val n = LatencyNotes(100)
        val lines = n.next(MirrorSession.Stats(videoRefused = 1, firstRefusal = "520 ms of media in flight"), 2_000)
        assertEquals(2, lines.size)
        assertTrue(lines[0].text, lines[0].text == "first picture frame refused: 520 ms of media in flight")
        assertTrue(n.next(MirrorSession.Stats(videoRefused = 1, firstRefusal = "520 ms of media in flight"), 3_000).isEmpty())
    }

    /** HEVC: what the receiver reported of the stream, at 5 and 30 s; H.264 says nothing of it. */
    @Test fun anHevcStreamSaysWhatTheReceiverReported() {
        val s = MirrorSession.Stats(playoutDelayMs = 100, videoFramesSent = 150, videoCheckpoint = 147, pictureLossRequests = 1)
        assertTrue(LatencyNotes(100).next(s, 5_000).none { it.text.startsWith("HEVC") })
        val n = LatencyNotes(100, hevc = true)
        assertTrue(n.next(s, 4_000).none { it.text.startsWith("HEVC") })
        val at5 = n.next(s, 5_000).single { it.text.startsWith("HEVC") }
        assertTrue(at5.ok)
        assertEquals(
            "HEVC after 5 s: 150 frames sent, 148 acknowledged by the receiver (received, not necessarily decoded), 1 key frames asked (PLI), " +
                "playout delay 100 ms; the phone cannot see a black or garbled picture",
            at5.text,
        )
        assertTrue(n.next(s, 6_000).none { it.text.startsWith("HEVC") })
        val at30 = n.next(s.copy(pictureLossRequests = 9), 30_000).single { it.text.startsWith("HEVC after 30 s") }
        assertFalse(at30.ok)
        assertTrue(n.next(s, 60_000).none { it.text.startsWith("HEVC") })
        // Nothing acknowledged: a problem.
        assertFalse(LatencyNotes(100, hevc = true).next(MirrorSession.Stats(videoFramesSent = 150), 5_000).single { it.text.startsWith("HEVC") }.ok)
    }
}
