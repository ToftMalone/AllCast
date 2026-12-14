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

    /** Samsung's REST answer alone (its AirPlay gone) is no device: it only describes a TV another protocol found. */
    @Test fun samsungRestAloneIsNoCard() {
        engine.onMdnsPacket(response(samsungAirPlay))
        engine.onSamsungInfo("192.168.1.93", Samples.SAMSUNG_ON)
        assertEquals(1, engine.devices().size)
        engine.reset()
        engine.onSamsungInfo("192.168.1.93", Samples.SAMSUNG_ON)
        assertTrue(engine.devices().isEmpty())
        assertTrue(engine.samsungProbes().isEmpty())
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

    @Test fun aWokenSamsungIsReadEveryTwoSecondsUntilTheDeadlineEvenWithoutMdns() {
        // No mDNS says Samsung here: only the wake asks for it.
        assertTrue(engine.samsungProbes().isEmpty())
        engine.hurrySamsung("192.168.1.93", until = clock.now + 10_000, everyMs = 2_000)
        assertEquals(listOf("192.168.1.93"), engine.samsungProbes())
        clock.advance(1_000)
        assertTrue(engine.samsungProbes().isEmpty())
        clock.advance(1_000)
        assertEquals(listOf("192.168.1.93"), engine.samsungProbes())
        clock.advance(8_000) // the deadline: back to nothing (no mDNS) …
        assertTrue(engine.samsungProbes().isEmpty())
        // … and a TV heard over mDNS goes back to every 10 s.
        engine.onMdnsPacket(response(samsungAirPlay))
        engine.hurrySamsung("192.168.1.93", until = clock.now + 4_000, everyMs = 2_000)
        assertEquals(listOf("192.168.1.93"), engine.samsungProbes()) // its last attempt cleared at once
        clock.advance(4_000)
        assertTrue(engine.samsungProbes().isEmpty())
        clock.advance(6_000)
        assertEquals(listOf("192.168.1.93"), engine.samsungProbes())
    }
}
