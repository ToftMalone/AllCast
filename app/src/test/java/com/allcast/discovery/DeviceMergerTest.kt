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

    private fun mdns(type: DnsName, instance: String, port: Int, ip: String, vararg txt: String) =
        MdnsService(type.child(instance), type, DnsName.of("h.local"), port, TxtRecord.of(*txt), listOf(ip))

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

    private fun philips(flags: String = "0x44") = AirPlayTxt.parse(
        mdns(Mdns.AirPlay, "Philips OLED 55", 7000, "192.168.1.40", "deviceid=00:9e:c8:12:34:56", "features=0x7F8AD0,0xB8BCF46", "flags=$flags", "manufacturer=Philips", "model=55OLED806"),
    )!!.toSighting()

    @Test fun samsungSeenFourWaysIsOneCard() {
        val all = listOf(samsungRest(), samsungAirPlay(), samsungRaop(), samsungP2p())
        val d = DeviceMerger.merge(all).single()
        assertEquals("mac:BC:45:5B:AE:0A:4C", d.id)
        assertEquals("Samsung QN90CA 50", d.name) // Samsung REST's name: no Cast name
        assertEquals(DeviceKind.Tv, d.kind)
        assertEquals(listOf(Protocol.AirPlay, Protocol.Miracast), d.protocols)
        assertEquals("QN50QN90CAFXZC", d.model)
        assertEquals("Samsung", d.manufacturer)
        assertEquals(setOf("BC:45:5B:AE:0A:4C"), d.macs)
        assertEquals(DeviceState.Idle, d.state) // PowerState on
        val airplay = d.endpoint(Protocol.AirPlay)!!
        assertEquals(7000, airplay.port)
        assertEquals("7000", airplay.attributes["airplayPort"])
        assertEquals("7000", airplay.attributes["raopPort"])
        assertEquals(samsungIp, d.address)
        // AirPlay's live screen (screen bit, CoreUtils pairing, no FairPlay).
        assertEquals(Protocol.AirPlay, d.mirrorProtocol)
    }

    @Test fun samsungWiredWithAnotherAirPlayMacStillMergesByAddress() {
        val d = DeviceMerger.merge(listOf(samsungRest(), samsungAirPlay("F4:7B:09:00:11:22"))).single()
        assertEquals(setOf("BC:45:5B:AE:0A:4C", "F4:7B:09:00:11:22"), d.macs)
        assertEquals("mac:BC:45:5B:AE:0A:4C", d.id)
    }

    /** Samsung's REST answer gives the state its AirPlay does not (a Samsung keeps advertising AirPlay in standby). */
    @Test fun samsungInStandbyThoughItsAirPlayAdvertises() {
        val standby = samsungRest(Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"standby\""))
        assertEquals(DeviceState.Standby, DeviceMerger.merge(listOf(standby, samsungAirPlay())).single().state)
        // Miracast offering a session says the TV is on: not standby.
        assertEquals(DeviceState.Idle, DeviceMerger.merge(listOf(standby, samsungAirPlay(), samsungP2p())).single().state)
    }

    @Test fun samsungWithoutPowerStateIsUnknownNotStandby() {
        val d = DeviceMerger.merge(listOf(samsungRest(Samples.SAMSUNG_NO_POWER), samsungAirPlay())).single()
        assertEquals(DeviceState.Unknown, d.state)
        assertEquals("Salon", d.name)
    }

    @Test fun samsungRestAloneIsNoDevice() {
        assertTrue(DeviceMerger.merge(listOf(samsungRest())).isEmpty())
    }

    @Test fun freeboxPlayerSeenByCast() {
        val d = DeviceMerger.merge(listOf(freeboxCast())).single()
        assertEquals("cast:6a7b8c9d00001111aaaa222233334444", d.id)
        assertEquals("Freebox Player", d.name)
        assertEquals(DeviceKind.SetTopBox, d.kind)
        assertEquals(listOf(Protocol.GoogleCast), d.protocols)
        assertEquals(Protocol.GoogleCast, d.mirrorProtocol)
        assertEquals(DeviceState.Idle, d.state)
        assertEquals("Freebox Player POP", d.model)
    }

    @Test fun busyCastNamesWhatPlays() {
        val cast = CastTxt.parse(
            mdns(Mdns.GoogleCast, "fbx", 8009, "192.168.1.20", "id=6a7b", "fn=Freebox Player", "md=Freebox Player POP", "st=1", "rs=YouTube"),
        )!!.toSighting()!!
        val d = DeviceMerger.merge(listOf(cast)).single()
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
        val d = DeviceMerger.merge(listOfNotNull(freeboxCast(), group.toSighting())).single()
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

    @Test fun ambiguousMiracastPeerJoinsNothing() {
        fun tv(ip: String, mac: String) = AirPlayTxt.parse(mdns(Mdns.AirPlay, "Salon", 7000, ip, "deviceid=$mac", "manufacturer=Samsung"))!!.toSighting()
        // Both LAN TVs are "near" the peer's address and carry its name.
        val devices = DeviceMerger.merge(listOf(tv("192.168.1.50", "BC:45:5B:AE:0A:4C"), tv("192.168.1.51", "BC:45:5B:AE:0A:4E"), samsungP2p("BE:45:5B:AE:0A:4D", "Salon")))
        assertEquals(3, devices.size)
    }

    @Test fun theGatewayIsNeverMergedByAddress() {
        val gw = "192.168.1.254"
        val server = AirPlayTxt.parse(mdns(Mdns.AirPlay, "Freebox Server", 7000, gw, "features=0x7F8AD0,0xB8BCF46"))!!.toSighting()
        val player = freeboxCast().copy(host = gw, ipv4 = setOf(gw))
        assertEquals(1, DeviceMerger.merge(listOf(server, player)).size)
        assertEquals(2, DeviceMerger.merge(listOf(server, player), gatewayIp = gw).size)
    }

    @Test fun orderOfSightingsDoesNotMatter() {
        val all = listOf(samsungRest(), samsungAirPlay(), samsungRaop(), samsungP2p(), freeboxCast(), philips())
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
        assertEquals(DeviceState.Busy, DeviceMerger.state(listOf(samsungP2p(available = false))))
    }

    // Waking a TV on standby: only a Samsung that says standby, with a MAC that can wake it.

    private val standbyJson = Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"standby\"")
    private val wiredStandbyJson = standbyJson.replace("\"networkType\": \"wireless\"", "\"networkType\": \"wired\"")

    @Test fun samsungOnWifiInStandbyWakesByItsWifiMac() {
        val d = DeviceMerger.merge(listOf(samsungRest(standbyJson), samsungAirPlay())).single()
        assertEquals(DeviceState.Standby, d.state)
        assertEquals(com.allcast.model.WakeTarget("BC:45:5B:AE:0A:4C", samsungIp, com.allcast.model.WakeSource.Samsung), d.wake)
    }

    @Test fun samsungOnGetsNoWake() {
        assertNull(DeviceMerger.merge(listOf(samsungRest(), samsungAirPlay())).single().wake)
    }

    @Test fun wiredSamsungWakesByAnotherAirPlayId() {
        val d = DeviceMerger.merge(listOf(samsungRest(wiredStandbyJson), samsungAirPlay("F4:7B:09:00:11:22"))).single()
        assertEquals(com.allcast.model.WakeTarget("F4:7B:09:00:11:22", samsungIp, com.allcast.model.WakeSource.AirPlay), d.wake)
        // The AirPlay ID equal to the Wi-Fi MAC wakes no Ethernet port.
        assertNull(DeviceMerger.merge(listOf(samsungRest(wiredStandbyJson), samsungAirPlay())).single().wake)
    }

    @Test fun wiredSamsungWithoutAirPlayHasNoWake() {
        val d = DeviceMerger.merge(listOf(samsungRest(wiredStandbyJson), samsungP2p())).single()
        assertNull(d.wake)
    }

    @Test fun locallyAdministeredAirPlayIdIsRejected() {
        // 0x02 set in the first octet: a randomised ID, not a network card's.
        val d = DeviceMerger.merge(listOf(samsungRest(wiredStandbyJson), samsungAirPlay("F6:7B:09:00:11:22"))).single()
        assertNull(d.wake)
        assertTrue(Macs.isUniversal("F4:7B:09:00:11:22"))
        assertTrue(!Macs.isUniversal("F6:7B:09:00:11:22"))
        assertTrue(!Macs.isUniversal("01:00:5E:00:00:FB"))
    }

    @Test fun castStandbyAloneGetsNoWake() {
        val cast = freeboxCast().copy(power = Power.Standby)
        val d = DeviceMerger.merge(listOf(cast)).single()
        assertEquals(DeviceState.Standby, d.state)
        assertNull(d.wake)
    }

    @Test fun airPlayOnlyGetsNoWake() {
        assertNull(DeviceMerger.merge(listOf(philips())).single().wake)
    }

    @Test fun aWifiDirectAddressIsNeverTheWakeMac() {
        // Samsung's REST without a Wi-Fi MAC, merged with its Wi-Fi Direct peer by name: nothing to wake it by.
        val rest = samsungRest(standbyJson.replace("\"wifiMac\": \"bc:45:5b:ae:0a:4c\"", "\"wifiMac\": \"\""))
        val d = DeviceMerger.merge(listOf(rest, samsungAirPlay("F6:7B:09:00:11:22"), samsungP2p())).first { it.protocols.contains(Protocol.AirPlay) }
        assertNull(d.wake)
        val wired = DeviceMerger.merge(listOf(samsungRest(wiredStandbyJson), samsungAirPlay(), samsungP2p())).single()
        assertNull(wired.wake)
    }
}
