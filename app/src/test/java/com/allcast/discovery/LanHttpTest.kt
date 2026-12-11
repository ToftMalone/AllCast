package com.allcast.discovery

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The description fetcher and its address checks, against a loopback HTTP server. */
class LanHttpTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()
    private var soapAction: String? = null
    private var soapBody: String? = null
    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val http = LanHttp(connectTimeoutMs = 500, readTimeoutMs = 500, maxBytes = 64 * 1024)

    @Before fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        fun reply(path: String, code: Int, body: String, headers: Map<String, String> = emptyMap()) =
            server.createContext(path) { ex ->
                hits.incrementAndGet()
                if (ex.requestMethod == "POST") {
                    soapAction = ex.requestHeaders.getFirst("SOAPACTION")
                    soapBody = ex.requestBody.readBytes().toString(Charsets.UTF_8)
                }
                headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
            }
        reply("/dmr", 200, Samples.SAMSUNG_DMR, mapOf("Content-Type" to "text/xml; charset=\"utf-8\""))
        reply("/missing", 404, "no")
        reply("/hop", 302, "", mapOf("Location" to "/dmr"))
        reply("/away", 302, "", mapOf("Location" to "http://93.184.216.34/dmr"))
        reply("/big", 200, "x".repeat(100 * 1024))
        reply("/upnp/control/AVTransport1", 200, Samples.transportInfo("PLAYING"))
        server.start()
    }

    @After fun stopServer() = server.stop(0)

    @Test fun readsADescriptionTheParserTakes() {
        val xml = http.get("$base/dmr")
        assertNotNull(xml)
        val d = Upnp.parseDescription(xml!!, "$base/dmr")!!
        assertEquals("$base/AVTransport/control", d.renderers.single().avTransport!!.controlUrl)
    }

    @Test fun failuresAreNull() {
        assertNull(http.get("$base/missing"))
        assertNull(http.get("$base/big")) // over the cap
        assertNull(http.get("http://127.0.0.1:1/nothing")) // refused
    }

    @Test fun redirectsStayOnTheLocalNetwork() {
        assertEquals(Samples.SAMSUNG_DMR, http.get("$base/hop"))
        val before = hits.get()
        assertNull(http.get("$base/away")) // the public address is never contacted
        assertEquals(before + 1, hits.get())
    }

    @Test fun neverContactsAnAddressOutsideTheLan() {
        assertNull(http.get("http://93.184.216.34/dmr"))
        assertNull(http.get("http://example.com/dmr")) // a name is never resolved
        assertNull(http.get("https://127.0.0.1:${server.address.port}/dmr")) // http only
        assertNull(http.get("file:///etc/passwd"))
    }

    @Test fun postsSoapActions() {
        val (action, body) = Upnp.getTransportInfo()
        val reply = http.soap("$base/upnp/control/AVTransport1", action, body)
        assertEquals(TransportState.Playing, Upnp.parseTransportInfo(reply!!))
        assertEquals(action, soapAction)
        assertTrue(soapBody!!.contains("GetTransportInfo"))
    }

    @Test fun aSilentServerTimesOut() {
        val silent = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val t = thread { runCatching { silent.accept().use { Thread.sleep(3_000) } } }
        val start = System.nanoTime()
        assertNull(http.get("http://127.0.0.1:${silent.localPort}/dmr"))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_500)
        silent.close(); t.interrupt()
    }

    @Test fun localAddresses() {
        listOf("192.168.1.20", "10.0.0.1", "172.16.5.4", "172.31.255.255", "169.254.1.1", "100.64.0.1", "127.0.0.1")
            .forEach { assertTrue(it, LanAddress.isLocalHost(it)) }
        listOf("8.8.8.8", "172.32.0.1", "100.128.0.1", "93.184.216.34", "224.0.0.251", "example.com", "192.168.1", "192.168.1.300", "localhost")
            .forEach { assertFalse(it, LanAddress.isLocalHost(it)) }
        assertTrue(LanAddress.isLocalHost("[fe80::1]"))
        assertTrue(LanAddress.isLocalHost("fd12:3456::1"))
        assertFalse(LanAddress.isLocalHost("2001:db8::1"))
        assertTrue(LanAddress.isLocalHost("[fe80::1%wlan0]")) // the scope id is ignored
        assertTrue(LanAddress.isLocalUrl("http://192.168.1.20:9197/dmr"))
        assertFalse(LanAddress.isLocalUrl("http://my-tv.local:9197/dmr")) // .local names are not resolved either
        assertFalse(LanAddress.isLocalUrl("ftp://192.168.1.20/x"))
    }
}
