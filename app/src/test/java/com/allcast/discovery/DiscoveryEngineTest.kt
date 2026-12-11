package com.allcast.discovery

import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryEngineTest {
    private val clock = FakeClock()
    private val engine = DiscoveryEngine(clock.fn, gatewayIp = "192.168.1.254")

    private val freeboxCast = serviceRecords(
        Mdns.GoogleCast, "Freebox-Player-POP-6a7b", "6a7b", 8009, "192.168.1.20",
        TxtRecord.of("id=6a7b8c9d00001111aaaa222233334444", "fn=Freebox Player", "md=Freebox Player POP", "ca=231941", "st=0"),
    )
    private val group = serviceRecords(
        Mdns.GoogleCast, "Google-Cast-Group-77", "6a7b", 32187, "192.168.1.20",
        TxtRecord.of("id=77", "fn=Toute la maison", "md=Google Cast Group", "ca=2084", "st=0"),
    )
    private val samsungAirPlay = serviceRecords(
        Mdns.AirPlay, "[TV] Samsung QN90CA 50", "Samsung", 7000, "192.168.1.93",
        TxtRecord.of("deviceid=BC:45:5B:AE:0A:4C", "features=0x7F8AD0,0xB8BCF46", "flags=0x4", "manufacturer=Samsung", "model=QN50QN90CA"),
        hostTtl = 4500,
    )

    @Test fun mdnsPacketsBecomeDevicesAndGroupsAreLeftOut() {
        val events = engine.onMdnsPacket(response(freeboxCast + group))
        assertEquals(2, events.size) // the cache sees both services
        val d = engine.devices().single()
        assertEquals("Freebox Player", d.name)
        assertEquals(listOf(Protocol.GoogleCast), d.protocols)
        assertEquals(DeviceState.Idle, d.state)
        assertTrue(engine.onMdnsPacket(ByteArray(5)).isEmpty()) // junk is ignored
    }

    @Test fun knownAnswersGoInTheNextQuery() {
        assertTrue(DnsCodec.parse(engine.mdnsQueries().single())!!.answers.isEmpty())
        engine.onMdnsPacket(response(freeboxCast))
        val q = DnsCodec.parse(engine.mdnsQueries().single())!!
        assertEquals(3, q.questions.size)
        assertEquals(Mdns.GoogleCast.child("Freebox-Player-POP-6a7b"), (q.answers.single() as DnsRecord.Ptr).target)
        assertTrue(engine.mdnsFollowUps().isEmpty())
        engine.reset()
        engine.onMdnsPacket(response(freeboxCast.take(1)))
        assertEquals(2, DnsCodec.parse(engine.mdnsFollowUps().single())!!.questions.size) // SRV and TXT
    }

    @Test fun ssdpThenDescriptionThenTransportState() {
        engine.onSsdpPacket(Samples.ssdpResponse("http://192.168.1.20:54243/device.xml", "uuid:6a7b8c9d-0000-1111-2222-aabbccddeeff", server = "Linux UPnP/1.0 Freebox"), "192.168.1.20")
        // Another control point's search, and a non-renderer notification: no description to read for them.
        engine.onSsdpPacket(Ssdp.mSearch(Ssdp.ST_MEDIA_RENDERER), "192.168.1.66")
        engine.onSsdpPacket(Samples.ssdpResponse("http://192.168.1.254:52424/desc.xml", "uuid:server", st = "urn:schemas-upnp-org:device:MediaServer:1"), "192.168.1.254")
        assertEquals(listOf("http://192.168.1.20:54243/device.xml"), engine.descriptionsToFetch())
        assertTrue(engine.descriptionsToFetch().isEmpty()) // asked already
        assertTrue(engine.devices().isEmpty()) // nothing until the description is read
        engine.onUpnpDescription("http://192.168.1.20:54243/device.xml", Samples.FREEBOX_PLAYER)
        engine.onMdnsPacket(response(freeboxCast))
        val d = engine.devices().single()
        assertEquals(listOf(Protocol.GoogleCast, Protocol.Dlna), d.protocols)

        val target = engine.transportInfoTargets().single()
        assertEquals("http://192.168.1.20:54243/AVTransport/control", target.controlUrl)
        engine.onTransportInfo(target.udn, Samples.transportInfo("PLAYING"))
        assertEquals(DeviceState.Busy, engine.devices().single().state)
        clock.advance(61_000) // the transport state is too old now: Cast's st=0 decides
        assertEquals(DeviceState.Idle, engine.devices().single().state)
    }

    @Test fun failedDescriptionIsAskedAgainLater() {
        engine.onSsdpPacket(Samples.ssdpResponse("http://192.168.1.93:9197/dmr", "uuid:dmr"), "192.168.1.93")
        val loc = engine.descriptionsToFetch().single()
        engine.onUpnpDescriptionFailed(loc)
        clock.advance(10_000)
        assertTrue(engine.descriptionsToFetch().isEmpty())
        clock.advance(20_000)
        assertEquals(listOf(loc), engine.descriptionsToFetch())
    }

    @Test fun byeByeAndMaxAgeRemoveRenderers() {
        engine.onSsdpPacket(Samples.ssdpResponse("http://192.168.1.93:9197/dmr", "uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0"), "192.168.1.93")
        engine.onUpnpDescription("http://192.168.1.93:9197/dmr", Samples.SAMSUNG_DMR)
        assertEquals(1, engine.devices().size)
        engine.onSsdpPacket(
            "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: upnp:rootdevice\r\nNTS: ssdp:byebye\r\n" +
                "USN: uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0::upnp:rootdevice\r\n\r\n",
            "192.168.1.93",
        )
        assertTrue(engine.devices().isEmpty())

        engine.onSsdpPacket(Samples.ssdpResponse("http://192.168.1.93:9197/dmr", "uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0"), "192.168.1.93")
        engine.onUpnpDescription("http://192.168.1.93:9197/dmr", Samples.SAMSUNG_DMR)
        assertEquals(1, engine.devices().size)
        clock.advance(1_800_001)
        engine.tick()
        assertTrue(engine.devices().isEmpty())
    }

    @Test fun samsungIsProbedWhenSomethingSaysSamsung() {
        assertTrue(engine.samsungProbes().isEmpty())
        engine.onMdnsPacket(response(samsungAirPlay))
        assertEquals(listOf("192.168.1.93"), engine.samsungProbes())
        assertTrue(engine.samsungProbes().isEmpty()) // throttled
        clock.advance(10_000)
        assertEquals(listOf("192.168.1.93"), engine.samsungProbes())

        engine.onSamsungInfo("192.168.1.93", Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"standby\""))
        val d = engine.devices().single()
        assertEquals("Samsung QN90CA 50", d.name)
        assertEquals("QN50QN90CAFXZC", d.model)
        assertEquals(DeviceState.Standby, d.state)
        clock.advance(61_000) // the power reading is old: unknown again, the TV stays described
        assertEquals(DeviceState.Unknown, engine.devices().single().state)
        assertEquals("QN50QN90CAFXZC", engine.devices().single().model)
        clock.advance(120_000)
        engine.tick()
        assertEquals("QN50QN90CA", engine.devices().single().model) // REST answer expired: AirPlay's model
    }

    @Test fun samsungSeenOnSsdpIsProbedToo() {
        engine.onSsdpPacket(Samples.ssdpResponse("http://192.168.1.93:7676/rcr", "uuid:rcr", st = Ssdp.ST_SAMSUNG_TV), "192.168.1.93")
        assertEquals(listOf("192.168.1.93"), engine.samsungProbes())
        assertTrue(engine.descriptionsToFetch().isEmpty()) // not a renderer
    }

    @Test fun castReceiverStatusStandby() {
        engine.onMdnsPacket(response(freeboxCast))
        engine.onCastStatus("6A7B8C9D00001111AAAA222233334444", CastReceiverStatus(standBy = true, appRunning = false))
        assertEquals(DeviceState.Standby, engine.devices().single().state)
        engine.onCastStatus("6a7b8c9d00001111aaaa222233334444", CastReceiverStatus(standBy = null, appRunning = true, appName = "Netflix"))
        assertEquals(DeviceState.Busy, engine.devices().single().state)
        assertEquals("Netflix", engine.devices().single().activity)
    }

    @Test fun miracastPeersJoinTheirTv() {
        engine.onMdnsPacket(response(samsungAirPlay))
        engine.onMiracastPeers(
            listOf(
                MiracastPeer("[TV] Samsung QN90CA 50", "be:45:5b:ae:0a:4c", "7-0050F204-1", WfdRole.PrimarySink, true),
                MiracastPeer("Pixel 9", "aa:bb:cc:dd:ee:01", "10-0050F204-5", WfdRole.SourceOrPrimarySink, true),
                MiracastPeer("[TV] Cuisine", "aa:bb:cc:dd:ee:02", "7-0050F204-1", null, null),
            ),
        )
        val devices = engine.devices().sortedBy { it.name }
        assertEquals(listOf("Cuisine", "Samsung QN90CA 50"), devices.map { it.name })
        assertEquals(listOf(Protocol.AirPlay, Protocol.Miracast), devices[1].protocols)
        assertEquals(DeviceState.Idle, devices[1].state)
        assertTrue(devices[0].miracastOnly)
        clock.advance(61_000)
        assertEquals(DeviceState.Unknown, engine.devices().first { it.name.startsWith("Samsung") }.state)
        clock.advance(300_000)
        assertEquals(listOf(Protocol.AirPlay), engine.devices().single().protocols)
    }

    @Test fun mdnsGoodbyeRemovesTheDevice() {
        engine.onMdnsPacket(response(freeboxCast))
        val bye = freeboxCast.map {
            when (it) {
                is DnsRecord.Ptr -> it.copy(ttl = 0)
                else -> it
            }
        }
        engine.onMdnsPacket(response(bye.take(1)))
        clock.advance(1_001)
        assertTrue(engine.tick().single() is ServiceEvent.Lost)
        assertTrue(engine.devices().isEmpty())
    }
}
