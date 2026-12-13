package com.allcast.stream

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The local server over loopback: ranges, HEAD, tokens, keep-alive, no CORS, dynamic bodies. */
class HttpServerTest {
    private lateinit var server: HttpServer
    private lateinit var lease: HttpLease
    private val body = Random(7).nextBytes(100_000)

    @Before fun setUp() {
        server = HttpServer(InetAddress.getLoopbackAddress())
        assertTrue(server.start())
        lease = server.lease()
        lease.publish("video.mp4", SeekableResource(ByteArraySource(body), "video/mp4", mapOf("X-Test" to "Streaming")))
    }

    @After fun tearDown() = server.close()

    class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        fun header(n: String) = headers[n.lowercase()]
    }

    private fun connect() = Socket(InetAddress.getLoopbackAddress(), server.port).apply { soTimeout = 5000 }

    private fun request(path: String, method: String = "GET", headers: Map<String, String> = emptyMap(), version: String = "HTTP/1.1"): Response =
        connect().use { s ->
            s.getOutputStream().write(raw(path, method, headers + ("Connection" to "close"), version))
            read(BufferedInputStream(s.getInputStream()), method == "HEAD")
        }

    private fun raw(path: String, method: String, headers: Map<String, String>, version: String = "HTTP/1.1"): ByteArray {
        val sb = StringBuilder("$method $path $version\r\nHost: test\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        return sb.append("\r\n").toString().toByteArray()
    }

    private fun line(i: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0 || c == '\n'.code) break
            sb.append(c.toChar())
        }
        return sb.toString().removeSuffix("\r")
    }

    private fun read(i: InputStream, head: Boolean = false): Response {
        val status = line(i).split(' ')[1].toInt()
        val h = HashMap<String, String>()
        while (true) {
            val l = line(i)
            if (l.isEmpty()) break
            h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
        }
        val out = ByteArrayOutputStream()
        if (!head && status != 204 && status != 101) {
            val len = h["content-length"]?.toInt()
            if (len != null) repeat(len) { out.write(i.read()) }
            else if (h["transfer-encoding"] == "chunked") {
                while (true) {
                    val n = line(i).toInt(16)
                    if (n == 0) { line(i); break }
                    repeat(n) { out.write(i.read()) }
                    line(i)
                }
            } else {
                val buf = ByteArray(8192)
                while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n) }
            }
        }
        return Response(status, h, out.toByteArray())
    }

    private fun url(name: String) = "/${lease.token}/$name"

    @Test fun wholeFile() {
        val r = request(url("video.mp4"))
        assertEquals(200, r.status)
        assertEquals("video/mp4", r.header("Content-Type"))
        assertEquals("100000", r.header("Content-Length"))
        assertEquals("bytes", r.header("Accept-Ranges"))
        // No CORS: only the TVs' own players fetch, never a web page.
        assertNull(r.header("Access-Control-Allow-Origin"))
        assertEquals("Streaming", r.header("X-Test"))
        assertArrayEquals(body, r.body)
    }

    @Test fun head() {
        val r = request(url("video.mp4"), "HEAD")
        assertEquals(200, r.status)
        assertEquals("100000", r.header("Content-Length"))
        assertEquals(0, r.body.size)
    }

    @Test fun ranges() {
        fun range(spec: String) = request(url("video.mp4"), headers = mapOf("Range" to spec))

        range("bytes=0-1").let {
            assertEquals(206, it.status)
            assertEquals("bytes 0-1/100000", it.header("Content-Range"))
            assertArrayEquals(body.copyOfRange(0, 2), it.body)
        }
        range("bytes=99990-").let {
            assertEquals(206, it.status)
            assertEquals("bytes 99990-99999/100000", it.header("Content-Range"))
            assertArrayEquals(body.copyOfRange(99990, 100000), it.body)
        }
        range("bytes=-500").let {
            assertEquals("bytes 99500-99999/100000", it.header("Content-Range"))
            assertEquals(500, it.body.size)
        }
        // An end past the size is clamped; a suffix longer than the file is the whole file.
        range("bytes=99999-200000").let { assertEquals("bytes 99999-99999/100000", it.header("Content-Range")); assertEquals(1, it.body.size) }
        range("bytes=-200000").let { assertEquals("bytes 0-99999/100000", it.header("Content-Range")) }
        // Past the end: 416 with the size.
        range("bytes=100000-").let {
            assertEquals(416, it.status)
            assertEquals("bytes */100000", it.header("Content-Range"))
        }
        // Several ranges, other units, nonsense: the whole file, 200.
        assertEquals(200, range("bytes=0-1,5-9").status)
        assertEquals(200, range("items=0-1").status)
        assertEquals(200, range("bytes=9-2").status)
        assertEquals(200, range("bytes=abc").status)
        // HEAD with a range: the 206 headers, no body.
        request(url("video.mp4"), "HEAD", mapOf("Range" to "bytes=10-19")).let {
            assertEquals(206, it.status)
            assertEquals("10", it.header("Content-Length"))
            assertEquals(0, it.body.size)
        }
    }

    @Test fun rangeParser() {
        assertEquals(ByteRange.Full, ByteRange.parse(null, 10))
        assertEquals(ByteRange.Part(0, 9), ByteRange.parse("bytes=0-", 10))
        assertEquals(ByteRange.Part(5, 9), ByteRange.parse("bytes=-5", 10))
        assertEquals(ByteRange.Unsatisfiable, ByteRange.parse("bytes=-0", 10))
        assertEquals(ByteRange.Unsatisfiable, ByteRange.parse("bytes=0-", 0))
        assertEquals(ByteRange.Part(3, 3), ByteRange.parse("bytes=3-3", 10))
        assertEquals(ByteRange.Part(3, 3), ByteRange.parse("Bytes=3-3", 10))
    }

    @Test fun tokensAndPaths() {
        assertEquals(403, request("/0123456789abcdef/video.mp4").status)
        assertEquals(403, request("/").status)
        assertEquals(404, request(url("nothing.mp4")).status)
        assertEquals(405, request(url("video.mp4"), "DELETE").status)
        // Another lease does not see this one's files.
        val other = server.lease()
        assertEquals(404, request("/${other.token}/video.mp4").status)
        // Once closed, the lease's token is unknown.
        lease.close()
        assertEquals(403, request(url("video.mp4")).status)
    }

    @Test fun rootIsForbidden() {
        assertEquals(403, request("/").status)
    }

    @Test fun noCorsPreflight() {
        val r = request(url("video.mp4"), "OPTIONS", mapOf("Access-Control-Request-Headers" to "range"))
        assertEquals(405, r.status)
        assertNull(r.header("Access-Control-Allow-Origin"))
        assertNull(r.header("Access-Control-Allow-Headers"))
    }

    @Test fun keepAlive() {
        connect().use { s ->
            val input = BufferedInputStream(s.getInputStream())
            s.getOutputStream().write(raw(url("video.mp4"), "GET", mapOf("Range" to "bytes=0-9")))
            val a = read(input)
            assertEquals("keep-alive", a.header("Connection"))
            s.getOutputStream().write(raw(url("video.mp4"), "GET", mapOf("Range" to "bytes=10-19")))
            val b = read(input)
            assertArrayEquals(body.copyOfRange(10, 20), b.body)
        }
    }

    @Test fun http10ClosesAndGetsAnHttp10Answer() {
        connect().use { s ->
            s.getOutputStream().write(raw(url("video.mp4"), "GET", mapOf("Range" to "bytes=0-3"), "HTTP/1.0"))
            val input = BufferedInputStream(s.getInputStream())
            val r = read(input)
            assertEquals(206, r.status)
            assertEquals("close", r.header("Connection"))
            assertEquals(-1, input.read())
        }
    }

    @Test fun nonLanClientsAreRefused() {
        val strict = HttpServer(InetAddress.getLoopbackAddress(), clientFilter = { false })
        strict.start()
        try {
            val l = strict.lease()
            l.publish("x", BytesResource(byteArrayOf(1), "application/octet-stream"))
            Socket(InetAddress.getLoopbackAddress(), strict.port).use { s ->
                s.soTimeout = 5000
                s.getOutputStream().write(raw("/${l.token}/x", "GET", emptyMap()))
                assertEquals(403, read(BufferedInputStream(s.getInputStream())).status)
            }
        } finally {
            strict.close()
        }
    }

    @Test fun dynamicResource() {
        var n = 0
        lease.publish("hls/index.m3u8", DynamicResource(MimeTypes.HLS_PLAYLIST) { if (n++ == 0) null else "#EXTM3U\n".toByteArray() })
        assertEquals(404, request(url("hls/index.m3u8")).status)
        val r = request(url("hls/index.m3u8"))
        assertEquals(200, r.status)
        assertEquals(MimeTypes.HLS_PLAYLIST, r.header("Content-Type"))
        assertEquals("no-cache", r.header("Cache-Control"))
    }
}
