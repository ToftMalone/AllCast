package com.allcast.discovery

import com.allcast.cast.CastJournal
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which Wi-Fi Direct peers are Miracast screens (WFD role first, as Android does), and what the journal says. */
class MiracastFilterTest {
    private fun peer(type: String?, role: WfdRole?, name: String = "Peer", available: Boolean? = role?.let { true }) =
        MiracastPeer(name, "aa:bb:cc:dd:ee:10", type, role, available, role?.let { 7236 })

    @Test fun xboxLikeSinksAreListed() {
        // A game console (category 9, Xbox) saying WFD primary sink, or source-or-primary-sink.
        val xbox = peer("9-0050F204-1", WfdRole.PrimarySink, "XboxOne")
        assertTrue(Miracast.isScreen(xbox))
        assertTrue(Miracast.isScreen(xbox.copy(wfdRole = WfdRole.SourceOrPrimarySink)))
        assertEquals(DeviceKind.SetTopBox, Miracast.kind(xbox))
        // Windows' receiver pattern (the Xbox Wireless Display app most likely uses it): 7-0050F200-0.
        val windows = peer("7-0050F200-0", WfdRole.PrimarySink, "XboxOne")
        assertTrue(Miracast.isScreen(windows))
        assertEquals(DeviceKind.SetTopBox, Miracast.kind(windows))
        assertEquals(DeviceKind.Computer, Miracast.kind(windows.copy(deviceName = "DESKTOP-TRNMDS7")))
        assertTrue(Miracast.toSighting(xbox) != null)
    }

    @Test fun dongleBoxesAndAndroidSticksAreListed() {
        assertTrue(Miracast.isScreen(peer("8-0050F204-5", WfdRole.PrimarySink, "Mirascreen")))
        assertEquals(DeviceKind.Dongle, Miracast.kind(peer("8-0050F204-5", WfdRole.PrimarySink)))
        assertEquals(DeviceKind.SetTopBox, Miracast.kind(peer("8-0050F204-4", WfdRole.PrimarySink)))
        // Fire TV: Android's default type (category 10) but a pure primary sink.
        val fire = peer("10-0050F204-5", WfdRole.PrimarySink, "Fire TV Stick 4K")
        assertTrue(Miracast.isScreen(fire))
        assertEquals(DeviceKind.Tv, Miracast.kind(fire))
        // A projector (7-3) and a sink without WPS type.
        assertTrue(Miracast.isScreen(peer("7-0050F204-3", WfdRole.PrimarySink)))
        assertTrue(Miracast.isScreen(peer(null, WfdRole.PrimarySink)))
        // A busy sink is still listed (its state says busy).
        assertTrue(Miracast.isScreen(peer("10-0050F204-5", WfdRole.PrimarySink, available = false)))
    }

    @Test fun phonesPrintersAndSourcesAreNot() {
        assertFalse(Miracast.isScreen(peer("10-0050F204-5", WfdRole.Source, "Pixel 9")))
        assertFalse(Miracast.isScreen(peer("10-0050F204-5", WfdRole.SourceOrPrimarySink, "Galaxy S24")))
        assertFalse(Miracast.isScreen(peer("10-0050F204-5", null, "Galaxy S24")))
        assertFalse(Miracast.isScreen(peer("3-0050F204-1", null, "DIRECT-HP LaserJet")))
        assertFalse(Miracast.isScreen(peer("3-0050F204-5", WfdRole.PrimarySink)))
        assertFalse(Miracast.isScreen(peer("4-0050F204-2", WfdRole.PrimarySink)))
        // A source, whatever its category (a category-8 tablet, a PC).
        assertFalse(Miracast.isScreen(peer("8-0050F204-2", WfdRole.Source)))
        assertFalse(Miracast.isScreen(peer("1-0050F204-1", WfdRole.Source)))
        assertFalse(Miracast.isScreen(peer("9-0050F204-1", WfdRole.Source)))
        // A secondary sink is a coupled speaker.
        assertFalse(Miracast.isScreen(peer("7-0050F204-1", WfdRole.SecondarySink)))
    }

    @Test fun withoutWfdInfo() {
        assertTrue(Miracast.isScreen(peer("7-0050F204-1", null)))
        assertTrue(Miracast.isScreen(peer("9-0050F204-1", null)))
        assertTrue(Miracast.isScreen(peer("9-0050F204-4", null)))
        assertTrue(Miracast.isScreen(peer("8-0050F204-5", null)))
        assertTrue(Miracast.isScreen(peer("8-0050F204-4", null)))
        assertTrue(Miracast.isScreen(peer("7-0050F204-1", null).copy(wfdDisabled = true)))
        assertFalse(Miracast.isScreen(peer("8-0050F204-2", null)))
        for (cat in listOf(1, 2, 4, 5, 6, 10, 11)) assertFalse("$cat", Miracast.isScreen(peer("$cat-0050F204-1", null)))
        assertFalse(Miracast.isScreen(peer(null, null)))
        assertFalse(Miracast.isScreen(peer("garbage", null)))
    }

    @Test fun verdictReasons() {
        assertEquals("WFD source", Miracast.verdict(peer("10-0050F204-5", WfdRole.Source)).reason)
        assertEquals("WPS category 3 (printer)", Miracast.verdict(peer("3-0050F204-1", WfdRole.PrimarySink)).reason)
        assertEquals("no WFD info, WPS category 1 not a screen", Miracast.verdict(peer("1-0050F204-1", null)).reason)
        assertEquals("WFD info disabled, game console (category 9)", Miracast.verdict(peer("9-0050F204-1", null).copy(wfdDisabled = true)).reason)
        assertEquals(
            "type 9-0050F204-1, wfd PrimarySink, available, port 7236, address aa:bb:cc:dd:ee:10",
            Miracast.describe(peer("9-0050F204-1", WfdRole.PrimarySink)),
        )
        assertEquals("type none, wfd none, address none", Miracast.describe(MiracastPeer("", "", null)))
    }

    @Test fun journalWritesEachPeerStateOnce() {
        val journal = CastJournal()
        val j = WifiDirectJournal { journal }
        j.scan("start")
        val xbox = peer("9-0050F204-1", WfdRole.PrimarySink, "XboxOne")
        val phone = peer("10-0050F204-5", WfdRole.Source, "Pixel 9").copy(deviceAddress = "aa:bb:cc:dd:ee:11")
        j.peers(listOf(xbox, phone))
        j.peers(listOf(xbox, phone)) // the same states: nothing new
        j.peers(listOf(xbox.copy(sessionAvailable = false))) // a new state: one line
        j.peers(listOf(xbox.copy(deviceAddress = "garbage")))
        j.failed(2, retrying = true)
        j.failed(2, retrying = true) // repeated: once
        j.failed(2, retrying = false)
        j.skipped("NeedsNearbyPermission")
        j.skipped("NeedsNearbyPermission")
        val lines = journal.entries.value.reversed()
        assertEquals(8, lines.size)
        assertTrue(lines.all { it.step == CastJournal.Step.WifiDirect && it.protocol == Protocol.Miracast })
        assertEquals("Wi-Fi Direct" to "scan (start)", lines[0].device to lines[0].detail)
        assertEquals(CastJournal.Outcome.Ok, lines[1].outcome)
        assertEquals("XboxOne", lines[1].device)
        assertEquals("listed (WFD primary sink); type 9-0050F204-1, wfd PrimarySink, available, port 7236, address aa:bb:cc:dd:ee:10", lines[1].detail)
        assertEquals(CastJournal.Outcome.Ignored, lines[2].outcome)
        assertEquals("not listed (WFD source); type 10-0050F204-5, wfd Source, available, port 7236, address aa:bb:cc:dd:ee:11", lines[2].detail)
        assertTrue(lines[3].detail!!.contains("not available"))
        assertEquals("not listed (unreadable address); type 9-0050F204-1, wfd PrimarySink, available, port 7236, address garbage", lines[4].detail)
        assertEquals(CastJournal.Outcome.Failed, lines[5].outcome)
        assertEquals("discoverPeers failed: BUSY, trying again", lines[5].detail)
        assertEquals("discoverPeers failed: BUSY", lines[6].detail)
        assertEquals("scan not run: NeedsNearbyPermission", lines[7].detail)
        assertEquals(CastJournal.Outcome.Ignored, lines[7].outcome)
        // A lasting BUSY on the periodic scans (a peer list read between them): nothing more.
        repeat(3) {
            j.failed(2, retrying = true)
            j.failed(2, retrying = false)
            j.peers(emptyList())
        }
        assertEquals(8, journal.entries.value.size)
        // The app back in the foreground: the peers are written once more.
        j.reset()
        j.peers(listOf(xbox))
        assertEquals(9, journal.entries.value.size)
        assertTrue(journal.entries.value.first().line().endsWith("XboxOne · Miracast · WifiDirect · Ok · listed (WFD primary sink); type 9-0050F204-1, wfd PrimarySink, available, port 7236, address aa:bb:cc:dd:ee:10"))
    }

    @Test fun aPeerMissingFromOneListStaysUntilItsTtl() {
        var now = 0L
        val engine = DiscoveryEngine(clock = { now })
        val xbox = peer("9-0050F204-1", WfdRole.PrimarySink, "XboxOne")
        engine.onMiracastPeers(listOf(xbox))
        now = 60_000
        engine.onMiracastPeers(emptyList()) // the first list of the next scan
        assertEquals(listOf("XboxOne"), engine.devices().map { it.name })
        now = 151_000
        assertTrue(engine.devices().isEmpty())
    }
}
