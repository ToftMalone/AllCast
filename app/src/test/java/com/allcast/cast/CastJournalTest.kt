package com.allcast.cast

import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The technical journal: bounded, newest first, the error's name and detail, the copied text. */
class CastJournalTest {
    private var now = 0L
    private val journal = CastJournal(capacity = 3, clock = { now })

    @Test fun keepsTheLastEntriesNewestFirst() {
        repeat(5) { i ->
            now = i * 1_000L
            journal.record("TV $i", Protocol.GoogleCast, CastJob.Mirror, CastJournal.Step.Connect, CastJournal.Outcome.Started)
        }
        assertEquals(listOf("TV 4", "TV 3", "TV 2"), journal.entries.value.map { it.device })
        journal.clear()
        assertTrue(journal.entries.value.isEmpty())
    }

    @Test fun errorNameAndDetail() {
        journal.record(
            "Philips TV", Protocol.GoogleCast, CastJob.Mirror, CastJournal.Step.Connect, CastJournal.Outcome.Failed,
            CastError.Refused("LAUNCH_ERROR reason=NOT_ALLOWED"),
        )
        journal.record("Philips TV", Protocol.AirPlay, CastJob.Mirror, CastJournal.Step.Connect, CastJournal.Outcome.Failed, CastError.PairingCancelled)
        val (cancelled, refused) = journal.entries.value
        assertEquals("Refused", refused.error)
        assertEquals("LAUNCH_ERROR reason=NOT_ALLOWED", refused.detail)
        assertEquals("PairingCancelled", cancelled.error)
        assertEquals(null, cancelled.detail)
        // A detail given replaces the error's; a very long one is cut.
        journal.record("TV", null, null, CastJournal.Step.Begin, CastJournal.Outcome.Started, CastError.Failed("x"), "y".repeat(1000))
        assertEquals(CastJournal.MAX_DETAIL, journal.entries.value.first().detail!!.length)
    }

    @Test fun textForTheClipboard() {
        val zone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        try {
            now = 13 * 3_600_000L + 4 * 60_000L + 5_006L
            journal.record("Philips TV", Protocol.GoogleCast, CastJob.Mirror, CastJournal.Step.Connect, CastJournal.Outcome.Failed, CastError.Refused("LAUNCH_ERROR"))
            journal.record("Philips TV", Protocol.AirPlay, CastJob.Mirror, CastJournal.Step.Connect, CastJournal.Outcome.Started, detail = "192.168.1.30:7000")
            assertEquals(
                "Allcast 1.0\n" +
                    "13:04:05.006 Philips TV · AirPlay · Mirror · Connect · Started · 192.168.1.30:7000\n" +
                    "13:04:05.006 Philips TV · GoogleCast · Mirror · Connect · Failed · Refused: LAUNCH_ERROR",
                journal.text("Allcast 1.0"),
            )
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test fun endpointsOfADevice() {
        val d = Device(
            "tv", "TV", DeviceKind.Tv,
            listOf(
                Endpoint(Protocol.GoogleCast, "192.168.1.30", 8009, setOf(Capability.Video, Capability.Mirror)),
                Endpoint(Protocol.AirPlay, "192.168.1.30", 7000, setOf(Capability.MirrorDelayed), needsPin = true),
            ),
        )
        assertEquals(
            "GoogleCast 192.168.1.30:8009 [Mirror, Video]; AirPlay 192.168.1.30:7000 [MirrorDelayed] pin",
            CastJournal.endpoints(d),
        )
    }

    @Test fun everyErrorHasAName() {
        val all = listOf(
            CastError.Unreachable(), CastError.Refused(), CastError.PairingCancelled, CastError.PairingFailed(),
            CastError.NotSupported(), CastError.MediaNotSupported(), CastError.Timeout(), CastError.LinkLost(),
            CastError.LocalNetworkDenied, CastError.NoWifi, CastError.CaptureFailed(), CastError.Failed(),
        )
        assertEquals(all.map { it::class.simpleName }, all.map { it.code })
    }
}
