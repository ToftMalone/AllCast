package com.allcast.protocol.airplay

import com.allcast.stream.HlsFetch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

    /** readyToPlay and a rate are what a spinning player reports too: a sign of life at most, never proof. */
    @Test fun readyWithRateIsNotProof() {
        val p = proof()
        p.playbackInfo(mapOf("readyToPlay" to false, "rate" to 1.0))
        p.playbackInfo(mapOf("readyToPlay" to true, "rate" to 0.0))
        assertNull(p.alive)
        // The owner's symptom: ready, rate 1, an empty buffer that will not keep up.
        p.playbackInfo(mapOf("readyToPlay" to true, "rate" to 1.0, "playbackBufferEmpty" to true, "playbackLikelyToKeepUp" to false))
        assertNull(p.alive)
        assertNull(p.verdict.value)
        p.playbackInfo(mapOf("readyToPlay" to true, "rate" to 1.0, "playbackBufferEmpty" to false, "playbackLikelyToKeepUp" to true))
        assertEquals("playback-info readyToPlay, rate 1.0", p.alive)
        assertNull(p.verdict.value)
    }

    @Test fun advancingPositionIsProof() {
        val p = proof()
        p.playbackInfo(mapOf("position" to 10.0, "rate" to 1.0))
        p.playbackInfo(mapOf("position" to 10.5, "rate" to 1.0))
        assertNull(p.verdict.value)
        p.playbackInfo(mapOf("position" to 11.2, "rate" to 1.0))
        assertEquals(PlaybackProof.Verdict.Playing("position 10.0 -> 11.2 s"), p.verdict.value)
    }

    /** A player that downloads but cannot render grows its loaded ranges too. */
    @Test fun loadedRangesGrowingIsOnlyLife() {
        val p = proof()
        p.playbackInfo(mapOf("loadedTimeRanges" to listOf(range(0.0, 4.0))))
        p.playbackInfo(mapOf("loadedTimeRanges" to listOf(range(0.0, 6.0))))
        assertNull(p.alive)
        p.playbackInfo(mapOf("loadedTimeRanges" to listOf(range(0.0, 8.0))))
        assertEquals("loaded 4.0 -> 8.0 s", p.alive)
        assertNull(p.verdict.value)
    }

    /** The start window is what a stalled player fetches; past it is a sign of life, not proof of rendering. */
    @Test fun fetchingPastTheHandOffIsOnlyLife() {
        val p = proof()
        listOf("index.m3u8", "seg1.ts", "seg2.ts", "seg3.ts").forEach { p.fetch(fetch(it)) }
        p.fetch(fetch("seg4.ts", error = "SocketException"))
        assertNull(p.alive)
        p.fetch(fetch("seg4.ts"))
        assertEquals("fetched seg4.ts, past the hand-off's seg3", p.alive)
        p.fetch(fetch("seg9.ts"))
        assertNull(p.verdict.value)
    }

    /** A queue that says playing proves nothing until its position moves. */
    @Test fun queuePlayingNeedsAMovingPosition() {
        val p = proof()
        p.queueMessage(mapOf("type" to "playbackState", "name" to "loading", "params" to mapOf("playbackState" to "loading")))
        assertNull(p.alive)
        p.queueMessage(mapOf("type" to "playbackState", "name" to "playing", "params" to mapOf("playbackState" to "playing", "position" to cmTime(1.0))))
        assertEquals("play queue reports playing", p.alive)
        assertNull(p.verdict.value)
        p.queueMessage(mapOf("type" to "playbackState", "name" to "playing", "params" to mapOf("playbackState" to "playing", "position" to cmTime(1.0))))
        assertNull(p.verdict.value)
        p.queueMessage(mapOf("type" to "playbackState", "name" to "playing", "params" to mapOf("playbackState" to "playing", "position" to cmTime(2.5))))
        assertEquals(PlaybackProof.Verdict.Playing("position 1.0 -> 2.5 s"), p.verdict.value)
    }

    @Test fun receiverErrorSettlesAtOnce() {
        val p = proof()
        p.playbackInfo(mapOf("error" to mapOf("code" to -12938L, "domain" to "CoreMediaErrorDomain")))
        assertEquals(PlaybackProof.Verdict.Failed("playback-info error -12938 CoreMediaErrorDomain"), p.verdict.value)
        // The first verdict stays.
        p.playbackInfo(mapOf("position" to 1.0))
        p.playbackInfo(mapOf("position" to 5.0))
        assertTrue(p.verdict.value is PlaybackProof.Verdict.Failed)
    }

    @Test fun describesWhatTheReceiverDid() {
        val p = proof()
        p.fetch(fetch("index.m3u8"))
        p.fetch(fetch("seg1.ts"))
        p.playbackInfo(mapOf("readyToPlay" to false, "rate" to 1.0))
        assertEquals(
            "playback-info ready=false empty=null full=null keepUp=null rate=1.0 duration=no loaded=none seekable=none; " +
                "fetched playlist x?, segments x1, newest seg1 (hand-off at seg3); life: none",
            p.describe(null),
        )
    }

    @Test fun segmentNames() {
        assertEquals(12L, PlaybackProof.segmentSequence("seg12.ts"))
        assertNull(PlaybackProof.segmentSequence("index.m3u8"))
        assertNull(PlaybackProof.segmentSequence("init1.mp4"))
    }

    /** `unhandledURLRequest` settles it (the receiver will not fetch), and the journal never gets the URL's token. */
    @Test fun unhandledUrlRequest() {
        val ours = "http://192.168.1.119:8080/SECRET/airplay/index.m3u8"
        val m = mapOf("type" to "unhandledURLRequest", "request" to mapOf("FCUP_Response_URL" to ours, "FCUP_Response_RequestID" to 1L))
        assertTrue(UnhandledUrl.isRequest(m))
        assertFalse(UnhandledUrl.isRequest(mapOf("type" to "unhandledURLResponse")))
        assertFalse(UnhandledUrl.isRequest(mapOf("type" to "playbackState")))
        assertEquals("http:…/index.m3u8 (Allcast's)", UnhandledUrl.describe(m, ours))
        assertEquals("http:…/index.m3u8", UnhandledUrl.describe(m, "http://192.168.1.119:9090/x"))
        // The type the Philips' journal showed, with no request dictionary: still a request, its keys journalled.
        val bare = mapOf("type" to "unhandledURL", "params" to mapOf("sessionID" to 1L, "token" to "SECRET"))
        assertTrue(UnhandledUrl.isRequest(bare))
        assertNull(UnhandledUrl.url(bare))
        assertEquals("no URL (keys: params{sessionID, token}, type)", UnhandledUrl.describe(bare, ours))
        assertEquals("no URL (keys: type)", UnhandledUrl.describe(mapOf("type" to "unhandledURL"), ours))
        // A request sent again is told by its ID, or by the whole message.
        // As a SHA-256: the same ID gives the same key whatever else the message holds, another ID another key.
        assertEquals(64, UnhandledUrl.key(m).length)
        assertEquals(UnhandledUrl.key(m), UnhandledUrl.key(m + ("extra" to ByteArray(1_000_000))))
        val other = mapOf("type" to "unhandledURLRequest", "request" to mapOf("FCUP_Response_URL" to ours, "FCUP_Response_RequestID" to 2L))
        assertNotEquals(UnhandledUrl.key(m), UnhandledUrl.key(other))
        assertEquals(UnhandledUrl.key(bare), UnhandledUrl.key(mapOf("params" to mapOf("token" to "SECRET", "sessionID" to 1L), "type" to "unhandledURL")))
        // Without an ID, a big body still gives 64 characters, and another body another key.
        val big = mapOf("type" to "unhandledURL", "data" to ByteArray(1_000_000) { 1 })
        assertEquals(64, UnhandledUrl.key(big).length)
        assertNotEquals(UnhandledUrl.key(big), UnhandledUrl.key(mapOf("type" to "unhandledURL", "data" to ByteArray(1_000_000) { 2 })))
        val p = proof()
        p.queueMessage(m)
        assertNull(p.verdict.value)
        p.unhandled("http:…/index.m3u8")
        assertEquals(PlaybackProof.Verdict.Unhandled("http:…/index.m3u8"), p.verdict.value)
        assertFalse(p.playlistFetched)
        p.fetch(fetch("index.m3u8", error = "reset"))
        assertFalse(p.playlistFetched)
        p.fetch(fetch("index.m3u8"))
        assertTrue(p.playlistFetched)
    }
}
