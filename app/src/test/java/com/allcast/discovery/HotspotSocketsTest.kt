package com.allcast.discovery

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Collections
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Discovery on the phone's own hotspot: HTTP over a chosen socket, and the Wi-Fi and the hotspot searched as one. */
class HotspotSocketsTest {
    private val closing = ArrayList<AutoCloseable>()

    @After fun end() = closing.forEach { runCatching { it.close() } }

    private val asked: MutableList<String> = Collections.synchronizedList(ArrayList())

    /** A server on the loopback that answers each path with the bytes [answer] gives, then closes. */
    private fun serve(answer: (String) -> String): Int {
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).also { closing += it }
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    s.use {
                        val lines = generateSequence(it.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                        asked += lines
                        it.getOutputStream().write(answer(lines.first().split(' ')[1]).toByteArray())
                    }
                }
            }
        }
        return server.localPort
    }

    private val http = LanHttp(open = { url -> SocketHttpConnection(url) { Socket() } })

    @Test fun aBodyOfKnownLengthChunkedOrUntilTheEnd() {
        val port = serve { path ->
            when (path) {
                "/sized" -> "HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\ncontent-length: 8\r\n\r\n{\"é\":1}left over"
                "/chunked" -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n7;x=y\r\n, world\r\n0\r\n\r\n"
                "/end" -> "HTTP/1.0 200 OK\r\n\r\n<root/>"
                else -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
            }
        }
        val base = "http://127.0.0.1:$port"
        assertEquals("{\"é\":1}", http.get("$base/sized"))
        assertEquals("hello, world", http.get("$base/chunked"))
        assertEquals("<root/>", http.get("$base/end"))
        assertNull(http.get("$base/none"))
        assertTrue("GET /sized HTTP/1.1" in asked)
        assertTrue("Host: 127.0.0.1:$port" in asked)
        assertTrue("Connection: close" in asked)
    }

    @Test fun theRulesOfLanHttpHoldOverIt() {
        var elsewhere = 0
        val other = serve { elsewhere++; "HTTP/1.1 200 OK\r\n\r\nno" }
        val port = serve { path ->
            when (path) {
                "/moved" -> "HTTP/1.1 302 Found\r\nLocation: /here\r\n\r\n"
                "/away" -> "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$other/\r\n\r\n"
                "/here" -> "HTTP/1.1 200 OK\r\n\r\nhere"
                "/huge" -> "HTTP/1.1 200 OK\r\nContent-Length: 99999999\r\n\r\n"
                "/junk" -> "ICY 200 OK\r\n\r\n"
                "/short" -> "HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\nshort"
                else -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\nzz\r\n"
            }
        }
        val base = "http://127.0.0.1:$port"
        assertEquals("here", http.get("$base/moved"))
        for (path in listOf("away", "huge", "junk", "short", "badchunk")) assertNull(path, http.get("$base/$path"))
        assertEquals(0, elsewhere)
        // A path that would write a request of its own is not sent.
        asked.clear()
        assertThrows(IOException::class.java) {
            SocketHttpConnection(URL("http", "127.0.0.1", port, "/here HTTP/1.1\r\nX: y")) { Socket() }.responseCode
        }
        assertTrue(asked.isEmpty())
        assertNull(http.get("http://tv.local:$port/here"))
    }

    @Test fun aNameIsNeverLookedUp() {
        val c = SocketHttpConnection(URL("http://localhost/")) { error("no socket") }
        assertThrows(IOException::class.java) { c.responseCode }
        assertFalse(c.usingProxy())
    }

    private val hotspot = HotspotLink("ap0", InetAddress.getByName("192.168.43.1") as Inet4Address, 24)

    private class Link(override val bindRefused: Boolean = false, override val canQuery: Boolean = true, val broken: Boolean = false) : LanLink {
        val calls = ArrayList<String>()
        private fun call(what: String) {
            if (broken) throw IOException("gone")
            calls += what
        }
        override fun sendMdns(packet: ByteArray) = call("mdns")
        override fun sendSsdp(packet: ByteArray) = call("ssdp")
        override fun sendMdnsTo(ip: String, packet: ByteArray) = call("mdns $ip")
        override fun httpGet(url: String): String? = url.also { call("http $url") }
        override fun airplayInfo(ip: String, port: Int): ByteArray? = null.also { call("airplay $ip") }
        override fun close() { calls += "close" }
    }

    @Test fun questionsGoToBothAndRequestsToTheLinkOfTheirDevice() {
        val wifi = Link()
        val shared = Link()
        val both = WifiAndHotspot(wifi, shared, hotspot)
        both.sendMdns(ByteArray(0))
        both.sendSsdp(ByteArray(0))
        both.sendMdnsTo("192.168.43.20", ByteArray(0))
        both.airplayInfo("192.168.43.20", 7000)
        both.httpGet("http://192.168.43.20:8001/api/v2/")
        both.sendMdnsTo("192.168.1.20", ByteArray(0))
        both.airplayInfo("192.168.1.20", 7000)
        // A TV behind the Wi-Fi's box, on another subnet: the Wi-Fi's.
        both.httpGet("http://10.0.3.7:8001/api/v2/")
        both.close()
        assertEquals(listOf("mdns", "ssdp", "mdns 192.168.43.20", "airplay 192.168.43.20", "http http://192.168.43.20:8001/api/v2/", "close"), shared.calls)
        assertEquals(listOf("mdns", "ssdp", "mdns 192.168.1.20", "airplay 192.168.1.20", "http http://10.0.3.7:8001/api/v2/", "close"), wifi.calls)
    }

    @Test fun oneLinkThatFailsLeavesTheOther() {
        val shared = Link()
        WifiAndHotspot(Link(broken = true), shared, hotspot).sendMdns(ByteArray(0))
        assertEquals(listOf("mdns"), shared.calls)
        // Both gone, the send failed: the network check's probe does not count as sent.
        assertThrows(IOException::class.java) { WifiAndHotspot(Link(broken = true), Link(broken = true), hotspot).sendMdns(ByteArray(0)) }
        fun state(a: Link, b: Link) = WifiAndHotspot(a, b, hotspot).let { it.bindRefused to it.canQuery }
        assertEquals(false to true, state(Link(bindRefused = true, canQuery = false), Link()))
        assertEquals(true to false, state(Link(bindRefused = true, canQuery = false), Link(bindRefused = true, canQuery = false)))
    }

    /** Which addresses a record may announce, through [sink] (the link itself allowing them all). */
    private fun announced(sink: (LanSink) -> LanSink, vararg ips: String): List<String> {
        var allowed: List<String> = emptyList()
        val end = object : LanSink {
            override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String?, announced: (String) -> Boolean) {
                allowed = ips.filter(announced)
            }
        }
        sink(end).onMdns(ByteArray(0), 0, true, "192.168.43.9") { true }
        return allowed
    }

    @Test fun nobodyOnOneLinkSpeaksForADeviceOfTheOther() {
        val ips = arrayOf("192.168.43.20", "192.168.1.20", "10.0.3.7", "fe80::20")
        assertEquals(listOf("192.168.43.20", "fe80::20"), announced({ it.onHotspot(hotspot) }, *ips))
        assertEquals(listOf("192.168.1.20", "10.0.3.7", "fe80::20"), announced({ it.besideHotspot(hotspot) }, *ips))
        // The link's own refusal stays.
        val end = object : LanSink {
            override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String?, announced: (String) -> Boolean) =
                assertFalse(announced("192.168.43.20"))
        }
        end.onHotspot(hotspot).onMdns(ByteArray(0), 0, true, null) { false }
    }

    private val silent = object : LanSink {
        override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String?, announced: (String) -> Boolean) = Unit
    }

    /** The query sockets leave from the hotspot's address, or not at all: without it, none opens. */
    @Test fun theQuerySocketsOpenOnTheHotspotsAddressOnly() {
        fun open(source: String) = LanSockets.open(null, { }, LanHttp(), silent, source = InetAddress.getByName(source)).also { closing += AutoCloseable(it::close) }
        assertTrue(open("127.0.0.1").canQuery)
        // TEST-NET-1 (RFC 5737): never an address of this machine.
        val gone = open("192.0.2.1")
        assertFalse(gone.canQuery)
        // Not « a VPN keeps Allcast off »: nobody refused anything.
        assertFalse(gone.bindRefused)
    }

    @Test fun anInterfaceThatIsGoneOpensNothing() {
        assertNull(openHotspotSockets(hotspot.copy(interfaceName = "ap77"), silent))
    }

    /** Where Android sends what goes to the hotspot's devices elsewhere (a VPN), nothing opens, and it is said. */
    @Test fun routedElsewhereItIsRefusedAsByAVpn() {
        val lo = openHotspotSockets(HotspotLink("lo", InetAddress.getByName("127.0.0.9") as Inet4Address, 8), silent)!!
        closing += AutoCloseable(lo::close)
        assertTrue(lo.bindRefused)
        assertFalse(lo.canQuery)
        assertNull(lo.httpGet("http://127.0.0.1:80/"))
    }
}
