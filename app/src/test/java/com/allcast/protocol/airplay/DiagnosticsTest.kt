package com.allcast.protocol.airplay

import com.allcast.cast.CastJournal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The receiver's reports in the technical journal (50 lines): bounded per stream, and never a URL. */
class DiagnosticsTest {
    private class World {
        var now = 0L
        val lines = ArrayList<String>()
        val diag = PlaybackDiagnostics({ step, _, detail -> lines += "$step $detail" }, stats = { null }, clock = { now })
    }

    @Test fun pollAnswersAndEventsDoNotLogEachOtherInTurn() {
        val w = World()
        repeat(30) {
            w.diag.queueMessage(mapOf("type" to "response", "params" to mapOf("playbackState" to "playing", "rate" to 1.0)))
            w.diag.queueMessage(mapOf("type" to "notification", "name" to "playbackState", "params" to mapOf("playbackState" to "playing")))
            // A notification that says nothing of the state does not restart the « not playing » summaries.
            w.diag.queueMessage(mapOf("type" to "notification", "name" to "durationChanged"))
            w.now += 1_000
            w.diag.tick()
        }
        assertEquals(w.lines.toString(), 3, w.lines.size)
        assertFalse(w.lines.any { it.contains("not playing") })
    }

    @Test fun aSpinningTvGetsAFewSummariesThenNoMore() {
        val w = World()
        w.diag.playbackInfo(200, mapOf("readyToPlay" to false, "rate" to 0.0))
        repeat(600) { w.now += 1_000; w.diag.tick() }
        assertEquals(1 + PlaybackDiagnostics.STILL_LINES, w.lines.size)
        assertTrue(w.lines.last().startsWith("${CastJournal.Step.Status} not playing yet"))
    }

    @Test fun reportsAreCappedAndCarryNoUrl() {
        val w = World()
        repeat(40) { i ->
            w.diag.queueMessage(
                mapOf(
                    "type" to "response",
                    "params" to mapOf("rate" to i.toDouble(), "item" to mapOf("Content-Location" to "http://192.168.1.10:8080/SECRET/airplay/index.m3u8")),
                ),
            )
        }
        assertEquals(PlaybackDiagnostics.STATUS_LINES, w.lines.size)
        assertTrue(w.lines.last().endsWith("(further reports left out)"))
        assertFalse(w.lines.any { it.contains("SECRET") || it.contains("http") })
        // A failure still gets through.
        w.diag.queueMessage(mapOf("type" to "notification", "name" to "itemFailedToPlayToEnd", "params" to mapOf("error" to mapOf("code" to -12642, "domain" to "CoreMediaErrorDomain"))))
        assertTrue(w.lines.last(), w.lines.last().contains("-12642 CoreMediaErrorDomain"))
    }
}
