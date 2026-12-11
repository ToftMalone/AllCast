package com.allcast.protocol.airplay

import com.allcast.stream.HlsFetch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What counts as proof that an AirPlay receiver plays the delayed screen it accepted. */
class PlaybackProofTest {
    private fun proof() = PlaybackProof(segmentS = 4, baseSequence = 3)

    private fun fetch(name: String, error: String? = null) =
        HlsFetch(name, "GET", "192.168.1.20", "AppleCoreMedia", null, "HTTP/1.1", 3, error)

    private fun cmTime(s: Double) = mapOf("value" to (s * 1000).toLong(), "timescale" to 1000L, "flags" to 1L, "epoch" to 0L)

    private fun range(start: Double, dur: Double) = mapOf("start" to start, "duration" to dur)

    @Test fun readyWithRateIsProof() {
        val p = proof()
        p.playbackInfo(mapOf("readyToPlay" to false, "rate" to 1.0))
        assertNull(p.verdict.value)
        p.playbackInfo(mapOf("readyToPlay" to true, "rate" to 0.0))
        assertNull(p.verdict.value)
        p.playbackInfo(mapOf("readyToPlay" to true, "rate" to 1.0))
        assertEquals(PlaybackProof.Verdict.Playing("playback-info readyToPlay, rate 1.0"), p.verdict.value)
    }

    @Test fun advancingPositionIsProof() {
        val p = proof()
        p.playbackInfo(mapOf("position" to 10.0, "rate" to 1.0))
        p.playbackInfo(mapOf("position" to 10.5, "rate" to 1.0))
        assertNull(p.verdict.value)
        p.playbackInfo(mapOf("position" to 11.2, "rate" to 1.0))
        assertEquals(PlaybackProof.Verdict.Playing("position 10.0 -> 11.2 s"), p.verdict.value)
    }

    @Test fun loadedRangesGrowingBySegmentIsProof() {
        val p = proof()
        p.playbackInfo(mapOf("loadedTimeRanges" to listOf(range(0.0, 4.0))))
        p.playbackInfo(mapOf("loadedTimeRanges" to listOf(range(0.0, 6.0))))
        assertNull(p.verdict.value)
        p.playbackInfo(mapOf("loadedTimeRanges" to listOf(range(0.0, 8.0))))
        assertEquals(PlaybackProof.Verdict.Playing("loaded 4.0 -> 8.0 s"), p.verdict.value)
    }

    /** The start window (and the next segment) is what a stalled player fetches too; two past the hand-off is not. */
    @Test fun fetchingPastTheHandOffIsProof() {
        val p = proof()
        listOf("index.m3u8", "seg1.ts", "seg2.ts", "seg3.ts", "seg4.ts").forEach { p.fetch(fetch(it)) }
        p.fetch(fetch("seg5.ts", error = "SocketException"))
        assertNull(p.verdict.value)
        p.fetch(fetch("seg5.ts"))
        assertTrue(p.verdict.value.toString(), (p.verdict.value as PlaybackProof.Verdict.Playing).why.startsWith("fetched seg5.ts"))
    }

    @Test fun queueReportsPlaying() {
        val p = proof()
        p.queueMessage(mapOf("type" to "playbackState", "name" to "loading", "params" to mapOf("playbackState" to "loading")))
        assertNull(p.verdict.value)
        p.queueMessage(mapOf("type" to "playbackState", "name" to "playing", "params" to mapOf("playbackState" to "playing", "position" to cmTime(1.0))))
        assertEquals(PlaybackProof.Verdict.Playing("play queue reports playing"), p.verdict.value)
    }

    @Test fun receiverErrorSettlesAtOnce() {
        val p = proof()
        p.playbackInfo(mapOf("error" to mapOf("code" to -12938L, "domain" to "CoreMediaErrorDomain")))
        assertEquals(PlaybackProof.Verdict.Failed("playback-info error -12938 CoreMediaErrorDomain"), p.verdict.value)
        // The first verdict stays.
        p.playbackInfo(mapOf("readyToPlay" to true, "rate" to 1.0))
        assertTrue(p.verdict.value is PlaybackProof.Verdict.Failed)
    }

    @Test fun describesWhatTheReceiverDid() {
        val p = proof()
        p.fetch(fetch("index.m3u8"))
        p.fetch(fetch("seg1.ts"))
        p.playbackInfo(mapOf("readyToPlay" to false, "rate" to 1.0))
        assertEquals(
            "playback-info ready=false empty=null full=null keepUp=null rate=1.0 duration=no loaded=none seekable=none; " +
                "fetched playlist x?, segments x1, newest seg1 (hand-off at seg3)",
            p.describe(null),
        )
    }

    @Test fun segmentNames() {
        assertEquals(12L, PlaybackProof.segmentSequence("seg12.ts"))
        assertNull(PlaybackProof.segmentSequence("index.m3u8"))
        assertNull(PlaybackProof.segmentSequence("init1.mp4"))
    }
}
