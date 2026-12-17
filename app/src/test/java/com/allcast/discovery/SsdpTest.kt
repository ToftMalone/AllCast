package com.allcast.discovery

import com.allcast.model.TvPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SsdpTest {
    private fun reply(st: String, location: String, extra: String = "") = (
        "HTTP/1.1 200 OK\r\nCache-Control: max-age=3600\r\nST: $st\r\nUSN: uuid:1234::$st\r\n" +
            "Ext: \r\nServer: Roku/12.0.0 UPnP/1.0 Roku/12.0.0\r\nLOCATION: $location\r\n$extra\r\n"
        ).toByteArray()

    private fun read(bytes: ByteArray, from: String = "192.168.1.61") = Ssdp.read(bytes, bytes.size, from)

    @Test fun searchBytesAreExact() {
        assertEquals(
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: roku:ecp\r\n\r\n",
            String(Ssdp.search(Ssdp.Target.Roku), Charsets.US_ASCII),
        )
        assertEquals(
            listOf("roku:ecp", "urn:lge-com:service:webos-second-screen:1", "urn:panasonic-com:device:p00RemoteController:1"),
            Ssdp.searches().map { String(it, Charsets.US_ASCII).lines()[4].removePrefix("ST: ").trim() },
        )
    }

    @Test fun rokuReplyIsTaken() {
        val r = read(reply("roku:ecp", "http://192.168.1.61:8060/")).reply!!
        assertEquals(Ssdp.Target.Roku, r.target)
        assertEquals(TvPlatform.Roku, r.target.platform)
        assertEquals("192.168.1.61", r.ip)
        assertEquals("http://192.168.1.61:8060/", r.location)
        assertEquals("http://192.168.1.61:8060/query/device-info", TvPlatforms.describeUrl(r))
    }

    @Test fun lgAndPanasonicRepliesAreTaken() {
        val lg = read(reply("urn:lge-com:service:webos-second-screen:1", "http://192.168.1.70:1844/abc/description.xml"), "192.168.1.70").reply!!
        assertEquals(Ssdp.Target.WebOs, lg.target)
        assertEquals("http://192.168.1.70:1844/abc/description.xml", TvPlatforms.describeUrl(lg))
        val pana = read(reply("urn:panasonic-com:device:p00RemoteController:1", "http://192.168.1.71:55000/nrc/ddd.xml"), "192.168.1.71").reply!!
        assertEquals(Ssdp.Target.Panasonic, pana.target)
        assertEquals("http://192.168.1.71:55000/nrc/ddd.xml", pana.location)
    }

    @Test fun locationOnAnotherHostIsRefused() {
        // A reply that would make Allcast fetch from another device (or a service of the phone).
        val r = read(reply("roku:ecp", "http://192.168.1.1:8060/"))
        assertNull(r.reply)
        assertTrue(r.why, "another host" in r.why)
        assertNull(read(reply("roku:ecp", "http://localhost:8060/")).reply)
        assertNull(read(reply("roku:ecp", "http://roku.local:8060/")).reply)
        assertNull(read(reply("roku:ecp", "http://user@192.168.1.61:8060/")).reply)
    }

    @Test fun rokuOnlyOnItsPort() {
        assertNull(read(reply("roku:ecp", "http://192.168.1.61:80/")).reply)
        assertNull(read(reply("roku:ecp", "https://192.168.1.61:8060/")).reply)
    }

    @Test fun publicOrNonIpv4SourceIsRefused() {
        assertNull(read(reply("roku:ecp", "http://8.8.8.8:8060/"), "8.8.8.8").reply)
        assertNull(read(reply("roku:ecp", "http://127.0.0.1:8060/"), "127.0.0.1").reply)
        assertNull(read(reply("roku:ecp", "http://[fe80::1]:8060/"), "fe80::1").reply)
    }

    @Test fun oversizeUnknownOrNotAReplyIsRefused() {
        val big = reply("roku:ecp", "http://192.168.1.61:8060/", "X-Pad: " + "a".repeat(Ssdp.MAX_REPLY) + "\r\n")
        assertTrue("too large" in read(big).why)
        assertNull(read(reply("urn:schemas-upnp-org:device:MediaRenderer:1", "http://192.168.1.61:8060/")).reply)
        assertNull(read(reply("ssdp:all", "http://192.168.1.61:8060/")).reply)
        val notify = "NOTIFY * HTTP/1.1\r\nNT: roku:ecp\r\nST: roku:ecp\r\nLOCATION: http://192.168.1.61:8060/\r\n\r\n".toByteArray()
        assertNull(read(notify).reply)
        assertNull(read("HTTP/1.1 200 OK\r\nST: roku:ecp\r\n\r\n".toByteArray()).reply)
    }

    @Test fun firstLocationCounts() {
        val r = read(reply("roku:ecp", "http://192.168.1.61:8060/", "LOCATION: http://192.168.1.1:8060/\r\n")).reply
        assertNotNull(r)
        assertEquals("http://192.168.1.61:8060/", r!!.location)
    }
}
