package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.model.TvPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TVs with neither Google Cast nor AirPlay, found from their own LAN announcement and joined to their Wi-Fi Direct peer. */
class MiracastTvsTest {
    private val rokuIp = "192.168.1.61"
    private val rokuReply = Ssdp.Reply(Ssdp.Target.Roku, rokuIp, "http://$rokuIp:8060/")

    private fun roku(name: String? = "Roku Chambre", mac: String? = null) = TvPlatforms.sighting(
        rokuReply,
        TvPlatforms.Info(name = name, model = "Roku Express 4K", macs = setOfNotNull(mac), kind = DeviceKind.SetTopBox),
    )

    private fun peer(name: String, address: String) =
        Miracast.toSighting(MiracastPeer(name, address, "7-0050F204-1", WfdRole.PrimarySink, true, 7236))!!

    @Test fun lanOnlyTvIsHandedToTheSystemAndNotListening() {
        val d = DeviceMerger.merge(listOf(roku())).single()
        assertEquals("Roku Chambre", d.name)
        assertEquals(TvPlatform.Roku, d.platform)
        assertEquals(listOf(Protocol.Miracast), d.protocols)
        assertTrue(d.mirrorsThroughSystem)
        assertTrue(d.mirrorsThroughSystem)
        assertNull(d.mirrorProtocol)
        assertEquals(Protocol.Miracast, d.primary)
        assertFalse(d.receiverListening)
        assertEquals(0, DeviceRanker.fitness(d))
    }

    @Test fun samePeerNameJoinsOnceAndTheReceiverListens() {
        val notes = ArrayList<String>()
        val d = DeviceMerger.merge(listOf(roku(), peer("Roku Chambre", "12:34:56:78:9a:bc")), notes = notes).single()
        assertTrue(d.receiverListening)
        assertEquals(setOf(Capability.Mirror), d.endpoint(Protocol.Miracast)!!.capabilities)
        assertEquals(rokuIp, d.endpoint(Protocol.Miracast)!!.host)
        assertTrue(d.mirrorsThroughSystem)
        assertEquals(1, DeviceRanker.fitness(d))
        assertTrue(notes.single(), notes.single().startsWith("name match: "))
    }

    @Test fun twoPeersWithTheNameAreNotGuessed() {
        val notes = ArrayList<String>()
        val devices = DeviceMerger.merge(
            listOf(roku(), peer("Roku Chambre", "12:34:56:78:9a:bc"), peer("Roku Chambre", "12:34:56:78:9a:bd")),
            notes = notes,
        )
        assertEquals(3, devices.size)
        assertFalse(devices.single { it.platform != null }.receiverListening)
        assertTrue(notes.single(), "refused" in notes.single())
    }

    @Test fun anotherLanDeviceWithTheNameStopsTheGuess() {
        val cast = CastTxt.parse(
            MdnsService(
                Mdns.GoogleCast.child("x"), Mdns.GoogleCast, DnsName.of("h.local"), 8009,
                TxtRecord.of("id=aa11", "fn=Roku Chambre", "md=Chromecast"), listOf("192.168.1.80"),
            ),
        )!!.toSighting()!!
        val devices = DeviceMerger.merge(listOf(roku(), cast, peer("Roku Chambre", "12:34:56:78:9a:bc")))
        assertEquals(3, devices.size)
    }

    @Test fun peerJoinsByMacWithoutTheName() {
        val notes = ArrayList<String>()
        val d = DeviceMerger.merge(listOf(roku(mac = "B0:A7:37:00:00:61"), peer("Roku 3940X", "b2:a7:37:00:00:61")), notes = notes).single()
        assertTrue(d.receiverListening)
        assertEquals("mac:B0:A7:37:00:00:61", d.id)
        assertTrue(notes.isEmpty())
    }

    @Test fun peersNeverJoinOtherDevicesByName() {
        // Rule 4 is only towards a TV found from its own LAN announcement: a Samsung keeps its two cards.
        val airplay = AirPlayTxt.parse(
            MdnsService(
                Mdns.AirPlay.child("Salon"), Mdns.AirPlay, DnsName.of("h.local"), 7000,
                TxtRecord.of("deviceid=00:9e:c8:12:34:56", "features=0x7F8AD0,0xB8BCF46", "model=X"), listOf("192.168.1.40"),
            ),
        )!!.toSighting()
        assertEquals(2, DeviceMerger.merge(listOf(airplay, peer("Salon", "12:34:56:78:9a:bc"))).size)
    }

    @Test fun rokuWithAirPlayIsOneDevice() {
        val airplay = AirPlayTxt.parse(
            MdnsService(
                Mdns.AirPlay.child("Roku Chambre"), Mdns.AirPlay, DnsName.of("h.local"), 7000,
                TxtRecord.of("deviceid=b0:a7:37:00:00:61", "features=0x7F8AD0,0xB8BCF46", "model=3940X", "manufacturer=Roku"), listOf(rokuIp),
            ),
        )!!.toSighting()
        val d = DeviceMerger.merge(listOf(roku(), airplay)).single()
        assertEquals(listOf(Protocol.AirPlay, Protocol.Miracast), d.protocols)
        assertEquals(TvPlatform.Roku, d.platform)
        assertFalse(d.mirrorsThroughSystem)
    }

    // The engine: SSDP in, descriptions fetched, notes out.

    private val clock = FakeClock()
    private val engine = DiscoveryEngine(clock.fn, gatewayIp = "192.168.1.254")

    private fun ssdp(st: String, location: String, from: String) {
        val b = "HTTP/1.1 200 OK\r\nST: $st\r\nLOCATION: $location\r\n\r\n".toByteArray()
        engine.onSsdp(b, b.size, from)
    }

    @Test fun engineListsAnSsdpTvThenItsName() {
        ssdp("roku:ecp", "http://$rokuIp:8060/", rokuIp)
        val d = engine.devices().single()
        assertEquals("Roku", d.name)
        assertEquals(TvPlatform.Roku, d.platform)
        val describes = engine.tvDescribes()
        assertEquals(listOf("Roku:$rokuIp" to "http://$rokuIp:8060/query/device-info"), describes)
        // Asked once, not again at the next tick.
        assertTrue(engine.tvDescribes().isEmpty())
        engine.onTvDescription("Roku:$rokuIp", "<device-info><user-device-name>Roku Chambre</user-device-name><power-mode>PowerOn</power-mode></device-info>")
        assertEquals("Roku Chambre", engine.devices().single().name)
        val notes = engine.drainNotes()
        assertTrue(notes.any { it.taken && "reply taken" in it.detail })
        assertTrue(notes.any { it.taken && "description read" in it.detail })
        assertTrue(notes.none { it.detail.contains(rokuIp) })
        // Gone after its TTL without another reply.
        clock.advance(181_000)
        engine.tick()
        assertTrue(engine.devices().isEmpty())
    }

    @Test fun engineRefusesTheGatewayAndBadReplies() {
        ssdp("roku:ecp", "http://192.168.1.254:8060/", "192.168.1.254")
        ssdp("roku:ecp", "http://192.168.1.9:8060/", rokuIp)
        assertTrue(engine.devices().isEmpty())
        val notes = engine.drainNotes()
        assertEquals(2, notes.size)
        assertTrue(notes.none { it.taken })
    }

    @Test fun failedDescriptionKeepsTheTvAndIsAskedAgainLater() {
        ssdp("urn:lge-com:service:webos-second-screen:1", "http://192.168.1.70:1844/d.xml", "192.168.1.70")
        val (key, _) = engine.tvDescribes().single()
        engine.onTvDescription(key, null)
        assertEquals("LG webOS TV", engine.devices().single().name)
        clock.advance(31_000)
        ssdp("urn:lge-com:service:webos-second-screen:1", "http://192.168.1.70:1844/d.xml", "192.168.1.70")
        assertEquals(1, engine.tvDescribes().size)
    }

    @Test fun engineFindsAFireTvOverMdns() {
        engine.onMdnsPacket(response(serviceRecords(Mdns.FireTv, "amzn.dmgr:9A1B:x:1", "fire", 4070, "192.168.1.60", TxtRecord.of("n=Fire TV Stick 4K"))))
        val d = engine.devices().single()
        assertEquals("Fire TV Stick 4K", d.name)
        assertEquals(TvPlatform.FireTv, d.platform)
        assertTrue(d.mirrorsThroughSystem)
        assertFalse(d.receiverListening)
        // Its Wi-Fi Direct peer, once Enable Display Mirroring is open on the TV.
        engine.onMiracastPeers(listOf(MiracastPeer("Fire TV Stick 4K", "aa:bb:cc:dd:ee:60", "10-0050F204-5", WfdRole.PrimarySink, true)))
        assertTrue(engine.devices().single().receiverListening)
    }

    @Test fun fireTvIsInTheBrowseQuery() {
        assertTrue(Mdns.FireTv in Mdns.ServiceTypes)
        val q = DnsCodec.parse(engine.mdnsQueries().first(), engine.mdnsQueries().first().size)!!
        assertTrue(q.questions.any { it.name == Mdns.FireTv })
    }
}
