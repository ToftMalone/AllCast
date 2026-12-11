package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpnpSamsungMiracastTest {
    // SSDP.

    @Test fun searchRequest() {
        assertEquals(
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\nUSER-AGENT: Android UPnP/1.1 Allcast/1.0\r\n\r\n",
            Ssdp.mSearch(Ssdp.ST_MEDIA_RENDERER),
        )
        val unicast = Ssdp.mSearch(Ssdp.ST_SAMSUNG_TV, mx = null, host = "192.168.1.93:1900")
        assertTrue("HOST: 192.168.1.93:1900\r\n" in unicast)
        assertFalse("MX:" in unicast)
        assertTrue("MX: 5\r\n" in Ssdp.mSearch(Ssdp.ST_DIAL, mx = 9))
    }

    @Test fun searchResponse() {
        val m = Ssdp.parse(Samples.ssdpResponse("http://192.168.1.93:9197/dmr", "uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0"))!!
        assertEquals(SsdpMessage.Kind.SearchResponse, m.kind)
        assertEquals("http://192.168.1.93:9197/dmr", m.location)
        assertEquals("uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0", m.udn)
        assertEquals(Ssdp.ST_MEDIA_RENDERER, m.target)
        assertEquals(1800, m.maxAgeSeconds)
        assertTrue(m.looksSamsung)
        assertTrue(Ssdp.isRendererTarget(m.target))
    }

    @Test fun oddHeaderCaseAndBareLineFeeds() {
        val m = Ssdp.parse(
            "HTTP/1.1 200 OK\ncache-control:max-age = 900\nlocation:http://192.168.1.20:54243/device.xml\n" +
                "st: urn:schemas-upnp-org:device:MediaRenderer:1\nusn: uuid:abc\nServer: Linux UPnP/1.0 Freebox/1.0\n\n",
        )!!
        assertEquals(900, m.maxAgeSeconds)
        assertEquals("http://192.168.1.20:54243/device.xml", m.location)
        assertEquals("uuid:abc", m.udn)
        assertFalse(m.looksSamsung)
    }

    @Test fun notifyAliveAndByeBye() {
        val alive = Ssdp.parse(
            "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nCACHE-CONTROL: no-cache=\"Ext\", max-age=1800\r\n" +
                "LOCATION: http://192.168.1.93:9197/dmr\r\nNT: urn:schemas-upnp-org:service:AVTransport:1\r\nNTS: ssdp:alive\r\n" +
                "SERVER: SHP, UPnP/1.0, Samsung UPnP SDK/1.0\r\nUSN: uuid:dmr::urn:schemas-upnp-org:service:AVTransport:1\r\nBOOTID.UPNP.ORG: 17\r\n\r\n",
        )!!
        assertEquals(SsdpMessage.Kind.Alive, alive.kind)
        assertEquals(1800, alive.maxAgeSeconds)
        assertEquals(17L, alive.bootId)
        assertEquals("urn:schemas-upnp-org:service:AVTransport:1", alive.target)
        val bye = Ssdp.parse("NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: upnp:rootdevice\r\nNTS: ssdp:byebye\r\nUSN: uuid:dmr::upnp:rootdevice\r\n\r\n")!!
        assertEquals(SsdpMessage.Kind.ByeBye, bye.kind)
        assertNull(bye.location)
        assertEquals("uuid:dmr", bye.udn)
    }

    @Test fun notSsdp() {
        assertNull(Ssdp.parse(""))
        assertNull(Ssdp.parse("HTTP/1.1 404 Not Found\r\n\r\n"))
        assertNull(Ssdp.parse("NOTIFY * HTTP/1.1\r\nNTS: ssdp:weird\r\n\r\n"))
        assertNull(Ssdp.parse("\u0000\u0001garbage"))
        assertEquals(SsdpMessage.Kind.Search, Ssdp.parse(Ssdp.mSearch(Ssdp.ST_DIAL))!!.kind)
    }

    // UPnP descriptions.

    @Test fun samsungRendererWithRelativeUrls() {
        val d = Upnp.parseDescription(Samples.SAMSUNG_DMR, "http://192.168.1.93:9197/dmr")!!
        val r = d.renderers.single()
        assertEquals("[TV] Samsung QN90CA 50", r.friendlyName)
        assertEquals("Samsung Electronics", r.manufacturer)
        assertEquals("QN50QN90CA", r.modelName)
        assertEquals("uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0", r.udn)
        assertEquals("http://192.168.1.93:9197/AVTransport/control", r.avTransport!!.controlUrl)
        assertEquals("http://192.168.1.93:9197/RenderingControl/control", r.renderingControl!!.controlUrl)
        assertEquals("BE:45:5B:AE:0A:4C", r.p2pMac)
        assertEquals("192.168.1.93", d.host)
        val s = Upnp.toSighting(d, r, TransportState.NoMediaPresent)
        assertEquals("Samsung QN90CA 50", s.name)
        assertEquals(Protocol.Dlna, s.protocol)
        assertEquals(DeviceKind.Tv, s.kind)
        assertEquals(9197, s.port)
        assertEquals(Activity.Idle, s.activity)
        assertTrue(Capability.MirrorDelayed in s.capabilities)
        assertEquals("http://192.168.1.93:9197/AVTransport/control", s.attributes["avTransportControlUrl"])
    }

    @Test fun freeboxPlayerEmbeddedRendererAndUrlBase() {
        val d = Upnp.parseDescription(Samples.FREEBOX_PLAYER, "http://192.168.1.20:54243/device.xml")!!
        assertEquals("urn:schemas-upnp-org:device:Basic:1", d.root.deviceType)
        val r = d.renderers.single()
        assertEquals("uuid:6a7b8c9d-0000-1111-2222-aabbccddeeff", r.udn)
        assertEquals("http://192.168.1.20:54243/AVTransport/control", r.avTransport!!.controlUrl)
        assertEquals("http://192.168.1.20:54243/RenderingControl/control", r.renderingControl!!.controlUrl)
        assertEquals(DeviceKind.SetTopBox, Upnp.kind(r))
    }

    @Test fun mediaServerIsNoRenderer() {
        val d = Upnp.parseDescription(Samples.FREEBOX_SERVER, "http://192.168.1.254:52424/desc.xml")!!
        assertTrue(d.renderers.isEmpty())
    }

    @Test fun rendererWithoutAvTransportIsNoTarget() {
        val xml = Samples.SAMSUNG_DMR.replace("urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:Other:1")
        assertTrue(Upnp.parseDescription(xml, "http://192.168.1.93:9197/dmr")!!.renderers.isEmpty())
    }

    @Test fun externalEntitiesAreNeverRead() {
        val xml = """<?xml version="1.0"?>
<!DOCTYPE root [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> <!ENTITY lol "lol"> <!ENTITY lol2 "&lol;&lol;&lol;"> ]>
<root xmlns="urn:schemas-upnp-org:device-1-0"><device>
<deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType><friendlyName>&xxe;&lol2; &amp; &#233;&#x41;</friendlyName>
<UDN>uuid:x</UDN><serviceList><service><serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
<controlURL>/c</controlURL></service></serviceList></device></root>"""
        val r = Upnp.parseDescription(xml, "http://10.0.0.2:80/d.xml")!!.renderers.single()
        assertEquals("&xxe;&lol2; & éA", r.friendlyName)
        assertEquals("http://10.0.0.2:80/c", r.avTransport!!.controlUrl)
    }

    @Test fun malformedDescriptions() {
        assertNull(Upnp.parseDescription("", "http://h/"))
        assertNull(Upnp.parseDescription("not xml at all", "http://h/"))
        assertNull(Upnp.parseDescription("<html><body>404</body></html>", "http://h/"))
        // Cut in the middle: whatever was read stays readable, no exception.
        for (n in 0..Samples.SAMSUNG_DMR.length step 7) Upnp.parseDescription(Samples.SAMSUNG_DMR.substring(0, n), "http://h/")
        val deep = "<root>" + "<a>".repeat(200) + "</root>"
        assertNull(Upnp.parseDescription(deep, "http://h/"))
    }

    @Test fun urlResolution() {
        assertEquals("http://h:1/x", Upnp.resolve("http://h:1", "x"))
        assertEquals("http://h:1/a/x", Upnp.resolve("http://h:1/a/desc.xml", "x"))
        assertEquals("http://h:1/x", Upnp.resolve("http://h:1/a/desc.xml", "/x"))
        assertEquals("http://other:2/y", Upnp.resolve("http://h:1/", "http://other:2/y"))
        assertNull(Upnp.resolve("http://h:1/", "  "))
        assertNull(Upnp.resolve("not a url", "x"))
    }

    @Test fun transportInfo() {
        assertEquals(TransportState.Playing, Upnp.parseTransportInfo(Samples.transportInfo("PLAYING")))
        assertEquals(Activity.Busy, TransportState.PausedPlayback.activity)
        assertEquals(TransportState.NoMediaPresent, Upnp.parseTransportInfo(Samples.transportInfo("NO_MEDIA_PRESENT")))
        assertEquals(Activity.Idle, TransportState.Stopped.activity)
        assertEquals(TransportState.Other, Upnp.parseTransportInfo(Samples.transportInfo("VENDOR_THING")))
        val fault = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault><faultcode>s:Client</faultcode>
            <detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>718</errorCode></UPnPError></detail></s:Fault></s:Body></s:Envelope>"""
        assertNull(Upnp.parseTransportInfo(fault))
        assertNull(Upnp.parseTransportInfo("garbage"))
        val (action, body) = Upnp.getTransportInfo()
        assertEquals("\"urn:schemas-upnp-org:service:AVTransport:1#GetTransportInfo\"", action)
        assertTrue("<u:GetTransportInfo xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\"><InstanceID>0</InstanceID>" in body)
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
}
