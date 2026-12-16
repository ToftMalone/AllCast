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

/** The REST fetcher (Samsung's answer) and its address checks, against a loopback HTTP server. */
class LanHttpTest {
    private lateinit var server: HttpServer
    private val hits = AtomicInteger()
    private val base get() = "http://127.0.0.1:${server.address.port}"
    private val http = LanHttp(connectTimeoutMs = 500, readTimeoutMs = 500, maxBytes = 64 * 1024)

    @Before fun startServer() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        fun reply(path: String, code: Int, body: String, headers: Map<String, String> = emptyMap()) =
            server.createContext(path) { ex ->
                hits.incrementAndGet()
                headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) } else ex.close()
            }
        reply("/api/v2/", 200, Samples.SAMSUNG_ON, mapOf("Content-Type" to "application/json; charset=\"utf-8\""))
        reply("/missing", 404, "no")
        reply("/hop", 302, "", mapOf("Location" to "/api/v2/"))
        reply("/away", 302, "", mapOf("Location" to "http://93.184.216.34/api/v2/"))
        reply("/big", 200, "x".repeat(100 * 1024))
        server.start()
    }

    @After fun stopServer() = server.stop(0)

    @Test fun readsAnAnswerTheParserTakes() {
        val json = http.get("$base/api/v2/")
        assertNotNull(json)
        assertEquals("BC:45:5B:AE:0A:4C", SamsungRest.parse(json!!)!!.wifiMac)
    }

    @Test fun failuresAreNull() {
        assertNull(http.get("$base/missing"))
        assertNull(http.get("$base/big")) // over the cap
        assertNull(http.get("http://127.0.0.1:1/nothing")) // refused
    }

    @Test fun redirectsStayOnTheLocalNetwork() {
        assertEquals(Samples.SAMSUNG_ON, http.get("$base/hop"))
        val before = hits.get()
        assertNull(http.get("$base/away")) // the public address is never contacted
        assertEquals(before + 1, hits.get())
    }

    /** DISC-03: a redirect never leads to another device or another port, local as it may be. */
    @Test fun redirectsStayOnTheSameHostAndPort() {
        val other = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val otherHits = AtomicInteger()
        other.createContext("/") { ex -> otherHits.incrementAndGet(); ex.sendResponseHeaders(200, -1); ex.close() }
        other.start()
        try {
            server.createContext("/port") { ex ->
                ex.responseHeaders.add("Location", "http://127.0.0.1:${other.address.port}/api/v2/")
                ex.sendResponseHeaders(302, -1); ex.close()
            }
            server.createContext("/host") { ex ->
                ex.responseHeaders.add("Location", "http://192.168.1.1/admin?reboot=1")
                ex.sendResponseHeaders(302, -1); ex.close()
            }
            assertNull(http.get("$base/port"))
            assertNull(http.get("$base/host"))
            assertEquals(0, otherHits.get())
        } finally {
            other.stop(0)
        }
    }

    @Test fun neverContactsAnAddressOutsideTheLan() {
        assertNull(http.get("http://93.184.216.34/dmr"))
        assertNull(http.get("http://example.com/dmr")) // a name is never resolved
        assertNull(http.get("https://127.0.0.1:${server.address.port}/dmr")) // http only
        assertNull(http.get("file:///etc/passwd"))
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
