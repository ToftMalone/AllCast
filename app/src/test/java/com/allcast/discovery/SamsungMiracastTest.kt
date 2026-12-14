package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SamsungMiracastTest {
    // The XML reader (AirPlay's XML property lists).

    @Test fun externalEntitiesAreNeverRead() {
        val xml = """<?xml version="1.0"?>
<!DOCTYPE root [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> <!ENTITY lol "lol"> <!ENTITY lol2 "&lol;&lol;&lol;"> ]>
<root><name>&xxe;&lol2; &amp; &#233;&#x41;</name></root>"""
        assertEquals("&xxe;&lol2; & éA", MiniXml.parse(xml)!!.children.single().text)
    }

    @Test fun malformedXml() {
        assertNull(MiniXml.parse(""))
        assertNull(MiniXml.parse("not xml at all"))
        val deep = "<root>" + "<a>".repeat(200) + "</root>"
        assertNull(MiniXml.parse(deep))
    }

    // Samsung REST.

    @Test fun samsungOn() {
        val s = SamsungRest.parse(Samples.SAMSUNG_ON)!!
        assertEquals(Power.On, s.power)
        assertEquals("BC:45:5B:AE:0A:4C", s.wifiMac)
        assertEquals("[TV] Samsung QN90CA 50", s.name)
        assertEquals("QN50QN90CAFXZC", s.modelName)
        assertEquals("Samsung SmartTV", s.type)
        assertEquals("192.168.1.93", s.ip)
        assertEquals("Tizen", s.os)
        assertFalse(s.frameTv)
        val x = s.toSighting("192.168.1.93")
        assertNull(x.protocol)
        assertEquals("Samsung QN90CA 50", x.name)
        assertEquals(DeviceKind.Tv, x.kind)
        assertEquals(setOf("BC:45:5B:AE:0A:4C"), x.macs)
    }

    @Test fun samsungStandbyAndOtherPowerStates() {
        assertEquals(Power.Standby, SamsungRest.parse(Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"standby\""))!!.power)
        assertEquals(Power.Unknown, SamsungRest.parse(Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"\""))!!.power)
        assertEquals(Power.Unknown, SamsungRest.parse(Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"something\""))!!.power)
    }

    @Test fun samsungWithoutPowerStateIsNotStandby() {
        val s = SamsungRest.parse(Samples.SAMSUNG_NO_POWER)!!
        assertEquals(Power.Unknown, s.power)
        assertEquals("BC:45:5B:AE:0A:4C", s.wifiMac)
        assertEquals("UE55MU6100", s.modelName)
    }

    @Test fun samsungJunk() {
        assertNull(SamsungRest.parse(""))
        assertNull(SamsungRest.parse("[]"))
        assertNull(SamsungRest.parse("{}"))
        assertNull(SamsungRest.parse("{\"device\": "))
        assertNull(SamsungRest.parse("<html>Not Found</html>"))
        assertEquals(Power.Unknown, SamsungRest.parse("{\"device\":{\"PowerState\":null,\"wifiMac\":42}}")!!.power)
        assertNull(SamsungRest.parse("{\"device\":{\"wifiMac\":42}}")!!.wifiMac)
        assertEquals(mapOf("a" to listOf(1.0, true, null, "é\n")), MiniJson.parse("{\"a\":[1,true,null,\"\\u00e9\\n\"]}"))
        assertNull(MiniJson.parse("[".repeat(100) + "]".repeat(100)))
    }

    // Miracast.

    @Test fun miracastFilter() {
        val tv = MiracastPeer("[TV] Samsung QN90CA 50", "be:45:5b:ae:0a:4c", "7-0050F204-1", WfdRole.PrimarySink, true, 7236)
        assertTrue(Miracast.isScreen(tv))
        assertEquals(DeviceKind.Tv, Miracast.kind(tv))
        assertTrue(Miracast.isScreen(tv.copy(wfdRole = null))) // display category without WFD info
        assertFalse(Miracast.isScreen(tv.copy(wfdRole = WfdRole.Source)))
        assertFalse(Miracast.isScreen(MiracastPeer("Pixel 9", "aa:bb:cc:dd:ee:01", "10-0050F204-5", WfdRole.SourceOrPrimarySink)))
        assertFalse(Miracast.isScreen(MiracastPeer("DIRECT-HP", "aa:bb:cc:dd:ee:02", "3-0050F204-1")))
        assertFalse(Miracast.isScreen(MiracastPeer("Laptop", "aa:bb:cc:dd:ee:03", "1-0050F204-1")))
        assertTrue(Miracast.isScreen(MiracastPeer("Laptop", "aa:bb:cc:dd:ee:03", "1-0050F204-1", WfdRole.PrimarySink)))
        assertTrue(Miracast.isScreen(MiracastPeer("Dongle", "aa:bb:cc:dd:ee:04", null, WfdRole.PrimarySink)))
        assertEquals(WfdRole.SecondarySink, WfdRole.of(2))
    }

    @Test fun miracastSighting() {
        val p = MiracastPeer("[TV] Samsung QN90CA 50", "be:45:5b:ae:0a:4c", "7-0050F204-1", WfdRole.PrimarySink, true, 7236)
        val s = Miracast.toSighting(p)!!
        assertEquals(Protocol.Miracast, s.protocol)
        assertEquals("BE:45:5B:AE:0A:4C", s.p2pAddress)
        assertEquals("", s.host)
        assertEquals(setOf(Capability.Mirror), s.capabilities)
        assertEquals(Activity.Idle, s.activity)
        assertEquals(Power.On, s.power)
        assertEquals(Activity.Busy, Miracast.toSighting(p.copy(sessionAvailable = false))!!.activity)
        assertEquals(Activity.Unknown, Miracast.toSighting(p.copy(sessionAvailable = null))!!.activity)
        assertNull(Miracast.toSighting(p.copy(deviceAddress = "garbage")))
    }

    @Test fun samsungNetworkType() {
        val wireless = SamsungRest.parse(Samples.SAMSUNG_ON)!!
        assertEquals("wireless", wireless.networkType)
        assertEquals("BC:45:5B:AE:0A:4C", wireless.toSighting("192.168.1.93").wakeMac)
        val wired = SamsungRest.parse(Samples.SAMSUNG_NO_POWER)!!
        assertEquals("wired", wired.networkType)
        // On a wired set the Wi-Fi radio's MAC wakes nothing.
        assertNull(wired.toSighting("192.168.1.93").wakeMac)
        assertEquals("wired", wired.toSighting("192.168.1.93").attributes["networkType"])
        val absent = SamsungRest.parse(Samples.SAMSUNG_ON.replace("\"networkType\": \"wireless\", ", ""))!!
        assertNull(absent.networkType)
        assertEquals("BC:45:5B:AE:0A:4C", absent.toSighting("192.168.1.93").wakeMac)
    }
}
