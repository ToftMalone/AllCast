package com.allcast.discovery

import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DeviceMergerTest {
    private val samsungIp = "192.168.1.93"
    private val samsungLocation = "http://$samsungIp:9197/dmr"

    private fun mdns(type: DnsName, instance: String, port: Int, ip: String, vararg txt: String) =
        MdnsService(type.child(instance), type, DnsName.of("h.local"), port, TxtRecord.of(*txt), listOf(ip))

    private fun samsungDlna(transport: TransportState? = TransportState.NoMediaPresent): Sighting {
        val d = Upnp.parseDescription(Samples.SAMSUNG_DMR, samsungLocation)!!
        return Upnp.toSighting(d, d.renderers.single(), transport)
    }

    private fun samsungRest(json: String = Samples.SAMSUNG_ON) = SamsungRest.parse(json)!!.toSighting(samsungIp)

    private fun samsungAirPlay(deviceId: String = "BC:45:5B:AE:0A:4C") = AirPlayTxt.parse(
        mdns(Mdns.AirPlay, "[TV] Samsung QN90CA 50", 7000, samsungIp, "deviceid=$deviceId", "features=0x7F8AD0,0xB8BCF46", "flags=0x4", "manufacturer=Samsung", "model=QN50QN90CA"),
    )!!.toSighting()

    private fun samsungRaop() = AirPlayTxt.parse(mdns(Mdns.Raop, "BC455BAE0A4C@[TV] Samsung QN90CA 50", 7000, samsungIp, "am=QN50QN90CA", "ft=0x7F8AD0,0xB8BCF46", "sf=0x4"))!!.toSighting()

    private fun samsungP2p(address: String = "BE:45:5B:AE:0A:4C", name: String = "[TV] Samsung QN90CA 50", available: Boolean? = true) =
        Miracast.toSighting(MiracastPeer(name, address, "7-0050F204-1", WfdRole.PrimarySink, available, 7236))!!

    private fun freeboxCast(st: String = "0") = CastTxt.parse(
        mdns(Mdns.GoogleCast, "Freebox-Player-POP-6a7b8c9d", 8009, "192.168.1.20", "id=6a7b8c9d00001111aaaa222233334444", "fn=Freebox Player", "md=Freebox Player POP", "ca=231941", "st=$st"),
    )!!.toSighting()!!

    private fun freeboxDlna(): Sighting {
        val d = Upnp.parseDescription(Samples.FREEBOX_PLAYER, "http://192.168.1.20:54243/device.xml")!!
        return Upnp.toSighting(d, d.renderers.single())
    }

    private fun philips(flags: String = "0x44") = AirPlayTxt.parse(
        mdns(Mdns.AirPlay, "Philips OLED 55", 7000, "192.168.1.40", "deviceid=00:9e:c8:12:34:56", "features=0x7F8AD0,0xB8BCF46", "flags=$flags", "manufacturer=Philips", "model=55OLED806"),
    )!!.toSighting()

    @Test fun samsungSeenFiveWaysIsOneCard() {
        val all = listOf(samsungDlna(), samsungRest(), samsungAirPlay(), samsungRaop(), samsungP2p())
        val d = DeviceMerger.merge(all).single()
        assertEquals("mac:BC:45:5B:AE:0A:4C", d.id)
        assertEquals("Samsung QN90CA 50", d.name) // Samsung REST's name: no Cast name
        assertEquals(DeviceKind.Tv, d.kind)
        assertEquals(listOf(Protocol.AirPlay, Protocol.Dlna, Protocol.Miracast), d.protocols)
        assertEquals("QN50QN90CAFXZC", d.model)
        assertEquals("Samsung Electronics", d.manufacturer)
        assertEquals(setOf("BC:45:5B:AE:0A:4C"), d.macs)
        assertEquals(DeviceState.Idle, d.state) // PowerState on, DLNA no media
        val airplay = d.endpoint(Protocol.AirPlay)!!
        assertEquals(7000, airplay.port)
        assertEquals("7000", airplay.attributes["airplayPort"])
        assertEquals("7000", airplay.attributes["raopPort"])
        assertEquals(samsungIp, d.address)
        // AirPlay's live screen (screen bit, CoreUtils pairing, no FairPlay) before DLNA's delayed stream.
        assertEquals(Protocol.AirPlay, d.mirrorProtocol)
    }

    @Test fun samsungWiredWithAnotherAirPlayMacStillMergesByAddress() {
        val d = DeviceMerger.merge(listOf(samsungDlna(), samsungRest(), samsungAirPlay("F4:7B:09:00:11:22"))).single()
        assertEquals(setOf("BC:45:5B:AE:0A:4C", "F4:7B:09:00:11:22"), d.macs)
        assertEquals("mac:BC:45:5B:AE:0A:4C", d.id)
    }

    @Test fun samsungInStandbyEvenIfDlnaSaysNoMedia() {
        val standby = samsungRest(Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"standby\""))
        assertEquals(DeviceState.Standby, DeviceMerger.merge(listOf(samsungDlna(), standby, samsungAirPlay())).single().state)
        // Miracast offering a session says the TV is on: not standby.
        assertEquals(DeviceState.Idle, DeviceMerger.merge(listOf(samsungDlna(), standby, samsungP2p())).single().state)
    }

    @Test fun samsungWithoutPowerStateIsUnknownNotStandby() {
        val d = DeviceMerger.merge(listOf(samsungRest(Samples.SAMSUNG_NO_POWER), samsungAirPlay())).single()
        assertEquals(DeviceState.Unknown, d.state)
        assertEquals("Salon", d.name)
    }

    @Test fun samsungRestAloneIsNoDevice() {
        assertTrue(DeviceMerger.merge(listOf(samsungRest())).isEmpty())
    }

    @Test fun freeboxPlayerSeenByCastAndDlna() {
        val d = DeviceMerger.merge(listOf(freeboxDlna(), freeboxCast())).single()
        assertEquals("cast:6a7b8c9d00001111aaaa222233334444", d.id)
        assertEquals("Freebox Player", d.name)
        assertEquals(DeviceKind.SetTopBox, d.kind)
        assertEquals(listOf(Protocol.GoogleCast, Protocol.Dlna), d.protocols)
        assertEquals(Protocol.GoogleCast, d.mirrorProtocol)
        assertEquals(DeviceState.Idle, d.state)
        assertEquals("Freebox Player POP", d.model)
        assertEquals("Freebox SAS", d.manufacturer)
    }

    @Test fun busyCastNamesWhatPlays() {
        val cast = CastTxt.parse(
            mdns(Mdns.GoogleCast, "fbx", 8009, "192.168.1.20", "id=6a7b", "fn=Freebox Player", "md=Freebox Player POP", "st=1", "rs=YouTube"),
        )!!.toSighting()!!
        val d = DeviceMerger.merge(listOf(cast, freeboxDlna())).single()
        assertEquals(DeviceState.Busy, d.state)
        assertEquals("YouTube", d.activity)
    }

    @Test fun philipsAirPlayOnly() {
        val d = DeviceMerger.merge(listOf(philips())).single()
        assertEquals("mac:00:9E:C8:12:34:56", d.id)
        assertEquals("Philips OLED 55", d.name)
        assertEquals(DeviceKind.Tv, d.kind)
        assertEquals(listOf(Protocol.AirPlay), d.protocols)
        assertEquals(DeviceState.Unknown, d.state) // AirPlay never says on or standby
        assertNull(d.activity)
        assertEquals(DeviceState.Busy, DeviceMerger.merge(listOf(philips("0x20044"))).single().state)
    }

    @Test fun castGroupOnTheLeadersAddressAddsNothing() {
        val group = CastTxt.parse(
            mdns(Mdns.GoogleCast, "Google-Cast-Group-77", 32187, "192.168.1.20", "id=77", "fn=Toute la maison", "md=Google Cast Group", "ca=2084"),
        )!!
        assertNull(group.toSighting())
        val d = DeviceMerger.merge(listOfNotNull(freeboxCast(), freeboxDlna(), group.toSighting())).single()
        assertEquals("Freebox Player", d.name)
    }

    @Test fun twoTvsWithTheSameNameStayTwo() {
        fun salon(ip: String, mac: String) = AirPlayTxt.parse(mdns(Mdns.AirPlay, "Salon", 7000, ip, "deviceid=$mac", "features=0x7F8AD0,0xB8BCF46", "manufacturer=LG Electronics"))!!.toSighting()
        val peer = samsungP2p(address = "12:34:56:78:9A:BC", name = "Salon")
        val devices = DeviceMerger.merge(listOf(salon("192.168.1.50", "A8:23:FE:00:00:01"), salon("192.168.1.51", "A8:23:FE:00:00:09"), peer))
        assertEquals(3, devices.size) // and the Miracast « Salon » with an unrelated address is a card of its own
        assertEquals(listOf("Salon", "Salon", "Salon"), devices.map { it.name })
    }

    @Test fun miracastJoinsOnlyOnAConfidentKey() {
        // ±1 on the last octet and the same name: joins.
        val near = DeviceMerger.merge(listOf(samsungRest(), samsungAirPlay(), samsungP2p(address = "BE:45:5B:AE:0A:4D")))
        assertEquals(1, near.size)
        // ±1 but another name: stays apart.
        assertEquals(2, DeviceMerger.merge(listOf(samsungRest(), samsungAirPlay(), samsungP2p(address = "BE:45:5B:AE:0A:4D", name = "Chambre"))).size)
        // ±3: stays apart even with the same name.
        assertEquals(2, DeviceMerger.merge(listOf(samsungRest(), samsungAirPlay(), samsungP2p(address = "BE:45:5B:AE:0A:4F"))).size)
        // The exact LAN MAC: joins whatever the name.
        assertEquals(1, DeviceMerger.merge(listOf(samsungAirPlay(), samsungP2p(address = "BC:45:5B:AE:0A:4C", name = "Autre"))).size)
    }

    @Test fun miracastJoinsThroughTheP2pAddressTheRendererPublishes() {
        val xml = Samples.SAMSUNG_DMR.replace("ScreenMirroringP2PMAC=be:45:5b:ae:0a:4c", "ScreenMirroringP2PMAC=02:11:22:33:44:55")
        val d = Upnp.parseDescription(xml, samsungLocation)!!
        val dlna = Upnp.toSighting(d, d.renderers.single())
        assertEquals(1, DeviceMerger.merge(listOf(dlna, samsungP2p(address = "02:11:22:33:44:55", name = "x"))).size)
    }

    @Test fun ambiguousMiracastPeerJoinsNothing() {
        fun tv(ip: String, mac: String) = AirPlayTxt.parse(mdns(Mdns.AirPlay, "Salon", 7000, ip, "deviceid=$mac", "manufacturer=Samsung"))!!.toSighting()
        // Both LAN TVs are "near" the peer's address and carry its name.
        val devices = DeviceMerger.merge(listOf(tv("192.168.1.50", "BC:45:5B:AE:0A:4C"), tv("192.168.1.51", "BC:45:5B:AE:0A:4E"), samsungP2p("BE:45:5B:AE:0A:4D", "Salon")))
        assertEquals(3, devices.size)
    }

    @Test fun theGatewayIsNeverMergedByAddress() {
        val gw = "192.168.1.254"
        val server = AirPlayTxt.parse(mdns(Mdns.AirPlay, "Freebox Server", 7000, gw, "features=0x7F8AD0,0xB8BCF46"))!!.toSighting()
        val renderer = freeboxDlna().copy(host = gw, ipv4 = setOf(gw), key = "uuid:gw")
        assertEquals(1, DeviceMerger.merge(listOf(server, renderer)).size)
        assertEquals(2, DeviceMerger.merge(listOf(server, renderer), gatewayIp = gw).size)
    }

    @Test fun orderOfSightingsDoesNotMatter() {
        val all = listOf(samsungDlna(), samsungRest(), samsungAirPlay(), samsungRaop(), samsungP2p(), freeboxCast(), freeboxDlna(), philips())
        val expected = DeviceMerger.merge(all)
        assertEquals(3, expected.size)
        val r = Random(7)
        repeat(20) { assertEquals(expected, DeviceMerger.merge(all.shuffled(r))) }
    }

    @Test fun stateRules() {
        val castIdle = freeboxCast("0")
        val castBusy = freeboxCast("1")
        val standby = samsungRest(Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"standby\""))
        assertEquals(DeviceState.Busy, DeviceMerger.state(listOf(castBusy, standby))) // busy wins
        assertEquals(DeviceState.Standby, DeviceMerger.state(listOf(castIdle, standby))) // st=0 is no power signal
        assertEquals(DeviceState.Idle, DeviceMerger.state(listOf(castIdle)))
        assertEquals(DeviceState.Idle, DeviceMerger.state(listOf(samsungRest())))
        assertEquals(DeviceState.Unknown, DeviceMerger.state(listOf(philips())))
        assertEquals(DeviceState.Busy, DeviceMerger.state(listOf(samsungDlna(TransportState.Playing), samsungRest())))
        assertEquals(DeviceState.Busy, DeviceMerger.state(listOf(samsungP2p(available = false))))
        assertEquals(DeviceState.Unknown, DeviceMerger.state(listOf(samsungDlna(null))))
    }
}
