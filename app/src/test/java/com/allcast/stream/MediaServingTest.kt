package com.allcast.stream

import com.allcast.model.MediaType
import com.allcast.protocol.dlna.DlnaFeatures
import com.allcast.protocol.dlna.DlnaMediaResource
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * A phone video as a TV reads it, over loopback: HEAD, a first GET left early, a suffix range for the `moov` box at
 * the end, ranges back to the data on one keep-alive connection, parallel connections, the DLNA headers, what the
 * journal is told, and the throughput of a 50 MB file (directly and under a DLNA connection's lease).
 */
class MediaServingTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var lease: HttpLease
    private lateinit var small: ByteArray
    private lateinit var big: File
    private val logs = CopyOnWriteArrayList<HttpLog>()

    @Before fun setUp() {
        server = HttpServer(InetAddress.getLoopbackAddress())
        assertTrue(server.start())
        lease = server.lease()
        lease.requestListener = { logs += it }
        small = Random(3).nextBytes(1_000_000)
        val smallFile = tmp.newFile("small.mp4").apply { writeBytes(small) }
        big = tmp.newFile("big.mp4")
        big.outputStream().buffered(1 shl 20).use { out ->
            val r = Random(4)
            val chunk = ByteArray(1 shl 20)
            repeat(BIG_MB) { r.nextBytes(chunk); out.write(chunk) }
        }
        lease.publish("media/1.mp4", SeekableResource(FileSource(smallFile), "video/mp4", logEach = true))
        lease.publish("media/2.mp4", SeekableResource(FileSource(big), "video/mp4", logEach = true))
    }

    @After fun tearDown() = server.close()

    private class Head(val status: Int, val headers: Map<String, String>) {
        fun header(n: String) = headers[n.lowercase()]
        val length: Long get() = header("content-length")!!.toLong()
    }

    private fun connect() = Socket(InetAddress.getLoopbackAddress(), server.port).apply { soTimeout = 10_000 }

    private fun ask(s: Socket, path: String, method: String = "GET", headers: Map<String, String> = emptyMap()) {
        val sb = StringBuilder("$method $path HTTP/1.1\r\nHost: t\r\nUser-Agent: TestTV/1.0\r\n")
        headers.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        s.getOutputStream().write(sb.append("\r\n").toString().toByteArray())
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

    private fun head(i: InputStream): Head {
        val status = line(i).split(' ')[1].toInt()
        val h = LinkedHashMap<String, String>()
        while (true) {
            val l = line(i)
            if (l.isEmpty()) break
            h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
        }
        return Head(status, h)
    }

    private fun body(i: InputStream, n: Long): ByteArray {
        val out = ByteArray(n.toInt())
        var off = 0
        while (off < out.size) {
            val r = i.read(out, off, out.size - off)
            check(r >= 0) { "cut short at $off of $n" }
            off += r
        }
        return out
    }

    /** Reads [n] bytes and throws them away; returns how many arrived. */
    private fun drain(i: InputStream, n: Long): Long {
        val buf = ByteArray(256 * 1024)
        var left = n
        while (left > 0) {
            val r = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (r < 0) break
            left -= r
        }
        return n - left
    }

    private fun path(name: String) = "/${lease.token}/$name"

    private fun awaitLogs(count: Int) {
        val end = System.currentTimeMillis() + 5_000
        while (logs.count { !it.open } < count && System.currentTimeMillis() < end) Thread.sleep(5)
        assertTrue("expected $count journal records, got ${logs.size}", logs.count { !it.open } >= count)
    }

    @Test fun aTvReadsAPhoneVideoWithTheMoovAtTheEnd() {
        val size = small.size.toLong()
        // HEAD: the headers of the whole file, its exact length, no body.
        connect().use { s ->
            val i = BufferedInputStream(s.getInputStream())
            ask(s, path("media/1.mp4"), "HEAD", mapOf("getcontentFeatures.dlna.org" to "1"))
            val h = head(i)
            assertEquals(200, h.status)
            assertEquals(size, h.length)
            assertEquals("bytes", h.header("Accept-Ranges"))
            assertEquals("video/mp4", h.header("Content-Type"))
            assertEquals("keep-alive", h.header("Connection"))
            // Still open after HEAD (no body to skip): a GET on the same connection.
            ask(s, path("media/1.mp4"), headers = mapOf("Range" to "bytes=0-99"))
            val g = head(i)
            assertEquals(206, g.status)
            assertArrayEquals(small.copyOfRange(0, 100), body(i, g.length))
        }
        // The first GET (of the big file: a small one would fit whole in loopback's socket buffers): the TV reads the
        // `ftyp` and the `mdat` header, then leaves.
        connect().use { s ->
            ask(s, path("media/2.mp4"))
            val i = s.getInputStream()
            val h = head(i)
            assertEquals(200, h.status)
            assertEquals(big.length(), h.length)
            assertArrayEquals(big.inputStream().use { it.readNBytes(4096) }, body(i, 4096))
        }
        awaitLogs(3)
        // The `moov` at the end, as a suffix range, then ranges back to the data on the same connection.
        connect().use { s ->
            val i = BufferedInputStream(s.getInputStream())
            ask(s, path("media/1.mp4"), headers = mapOf("Range" to "bytes=-5000"))
            val a = head(i)
            assertEquals(206, a.status)
            assertEquals("bytes ${size - 5000}-${size - 1}/$size", a.header("Content-Range"))
            assertEquals(5000L, a.length)
            assertArrayEquals(small.copyOfRange(small.size - 5000, small.size), body(i, a.length))
            ask(s, path("media/1.mp4"), headers = mapOf("Range" to "bytes=4096-"))
            val b = head(i)
            assertEquals(206, b.status)
            assertEquals("bytes 4096-${size - 1}/$size", b.header("Content-Range"))
            assertArrayEquals(small.copyOfRange(4096, small.size), body(i, b.length))
            ask(s, path("media/1.mp4"), headers = mapOf("Range" to "bytes=500000-500999"))
            val c = head(i)
            assertEquals(206, c.status)
            assertArrayEquals(small.copyOfRange(500_000, 501_000), body(i, c.length))
            ask(s, path("media/1.mp4"), headers = mapOf("Range" to "bytes=-0"))
            val d = head(i)
            assertEquals(416, d.status)
            assertEquals("bytes */$size", d.header("Content-Range"))
            assertEquals(0L, d.length)
        }
        // What the journal is told: each request, its Range, what was declared and what went out.
        awaitLogs(7)
        val done = logs.filter { !it.open }
        assertTrue(done.all { it.each })
        assertEquals(listOf("media/1.mp4", "media/1.mp4", "media/2.mp4") + List(4) { "media/1.mp4" }, done.map { it.name })
        assertEquals(listOf(null, "bytes=0-99", null, "bytes=-5000", "bytes=4096-", "bytes=500000-500999", "bytes=-0"), done.map { it.range })
        assertEquals(listOf(200, 206, 200, 206, 206, 206, 416), done.map { it.status })
        assertEquals(size, done[0].length)
        assertEquals(0L, done[0].bytes)
        assertEquals(big.length(), done[2].length)
        assertTrue("the first GET left early: ${done[2].bytes}", done[2].bytes < big.length())
        assertEquals(5000L, done[3].bytes)
        assertEquals(size - 4096, done[4].bytes)
    }

    @Test fun parallelRangesAreServedWhileAnotherConnectionStalls() {
        // A TV holds a GET of the whole file without reading it (DLNA's connection stalling)…
        val stalled = connect()
        ask(stalled, path("media/2.mp4"))
        val h = head(stalled.getInputStream())
        assertEquals(200, h.status)
        // …and asks for the end on another connection, and the start on a third: both answered at once.
        val started = System.nanoTime()
        val size = big.length()
        connect().use { s ->
            ask(s, path("media/2.mp4"), headers = mapOf("Range" to "bytes=-65536"))
            val i = s.getInputStream()
            val a = head(i)
            assertEquals(206, a.status)
            assertEquals("bytes ${size - 65536}-${size - 1}/$size", a.header("Content-Range"))
            assertEquals(65536L, drain(i, a.length))
        }
        connect().use { s ->
            ask(s, path("media/2.mp4"), headers = mapOf("Range" to "bytes=0-1048575"))
            val i = s.getInputStream()
            val a = head(i)
            assertEquals(206, a.status)
            assertEquals(1_048_576L, drain(i, a.length))
        }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("answered in $ms ms while another connection stalls", ms < 15_000)
        stalled.close()
    }

    /** Fetches [path] whole and returns bytes per second. */
    private fun fetchRate(path: String, headers: Map<String, String> = emptyMap()): Pair<Head, Double> = connect().use { s ->
        s.receiveBufferSize = 1 shl 20
        ask(s, path, headers = headers + ("Connection" to "close"))
        val i = s.getInputStream()
        val started = System.nanoTime()
        val h = head(i)
        val got = drain(i, h.length)
        val seconds = (System.nanoTime() - started) / 1e9
        assertEquals(h.length, got)
        h to got / seconds
    }

    @Test fun throughputOfA50MbFile() {
        // Warm-up (class loading, the file in the page cache), then the measure.
        fetchRate(path("media/2.mp4"), mapOf("Range" to "bytes=0-4194303"))
        val (h, rate) = fetchRate(path("media/2.mp4"))
        assertEquals(200, h.status)
        assertEquals(big.length(), h.length)
        println("loopback: ${"%.1f".format(rate / 1e6)} MB/s for ${big.length() / 1_000_000} MB")
        assertTrue("${rate / 1e6} MB/s is below the floor", rate >= FLOOR_BYTES_PER_S)
        awaitLogs(2)
        val last = logs.last { !it.open }
        assertEquals(big.length(), last.bytes)
        assertEquals(big.length(), last.length)
    }

    @Test fun underADlnaLeaseTheFileKeepsItsRangesAndThroughputWithDlnaHeaders() {
        val dlna = server.lease()
        val dlnaLogs = CopyOnWriteArrayList<HttpLog>()
        dlna.requestListener = { dlnaLogs += it }
        val features = DlnaFeatures.forFile("video/mp4", MediaType.Video)
        dlna.publish("m/1.mov", DlnaMediaResource(lease.url("media/2.mp4"), "video/mp4", features, "Streaming", dlna))
        val p = "/${dlna.token}/m/1.mov"
        val size = big.length()
        connect().use { s ->
            val i = BufferedInputStream(s.getInputStream())
            ask(s, p, "HEAD", mapOf("transferMode.dlna.org" to "Streaming", "getcontentFeatures.dlna.org" to "1"))
            val h = head(i)
            assertEquals(200, h.status)
            assertEquals(size, h.length)
            assertEquals("bytes", h.header("Accept-Ranges"))
            assertEquals("video/mp4", h.header("Content-Type"))
            assertEquals("Streaming", h.header("transferMode.dlna.org"))
            assertEquals("DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", h.header("contentFeatures.dlna.org"))
            ask(s, p, headers = mapOf("Range" to "bytes=-100"))
            val a = head(i)
            assertEquals(206, a.status)
            assertEquals("bytes ${size - 100}-${size - 1}/$size", a.header("Content-Range"))
            assertEquals("Streaming", a.header("transferMode.dlna.org"))
            val expected = big.inputStream().use { it.skip(size - 100); it.readBytes() }
            assertArrayEquals(expected, body(i, a.length))
        }
        fetchRate(p, mapOf("Range" to "bytes=0-4194303"))
        val (h, rate) = fetchRate(p)
        assertEquals(200, h.status)
        assertEquals("DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", h.header("contentFeatures.dlna.org"))
        println("loopback under DLNA: ${"%.1f".format(rate / 1e6)} MB/s")
        assertTrue("${rate / 1e6} MB/s is below the floor", rate >= FLOOR_BYTES_PER_S)
        // Served in-process: the core's lease saw none of it (no second fetch by the phone itself), the TV's lease all.
        val end = System.currentTimeMillis() + 5_000
        while (dlnaLogs.count { !it.open } < 4 && System.currentTimeMillis() < end) Thread.sleep(5)
        assertEquals(0, logs.size)
        assertEquals(listOf("HEAD", "GET", "GET", "GET"), dlnaLogs.filter { !it.open }.map { it.method })
        assertTrue(dlnaLogs.all { it.each })
        // Unpublished upstream: 404, still with the DLNA headers; other methods 405.
        lease.unpublish("media/2.mp4")
        connect().use { s ->
            ask(s, p, headers = mapOf("Connection" to "close"))
            val h404 = head(s.getInputStream())
            assertEquals(404, h404.status)
            assertFalse(h404.headers.containsKey("content-type"))
            assertEquals(features, h404.header("contentFeatures.dlna.org"))
        }
        connect().use { s ->
            ask(s, p, "POST", mapOf("Connection" to "close", "Content-Length" to "0"))
            assertEquals(405, head(s.getInputStream()).status)
        }
    }

    @Test fun aSourceOfUnknownSizeIsChunkedDirectlyButCloseDelimitedForDlna() {
        val bytes = Random(5).nextBytes(70_000)
        val unknown = object : SeekableSource {
            override val size: Long = -1
            override fun open(offset: Long): InputStream = bytes.inputStream().also { it.skip(offset) }
        }
        lease.publish("media/3.mp4", SeekableResource(unknown, "video/mp4"))
        connect().use { s ->
            ask(s, path("media/3.mp4"))
            val h = head(s.getInputStream())
            assertEquals(200, h.status)
            assertEquals("chunked", h.header("transfer-encoding"))
        }
        val dlna = server.lease()
        val features = DlnaFeatures.forFile("video/mp4", MediaType.Video)
        dlna.publish("m/1.mp4", DlnaMediaResource(lease.url("media/3.mp4"), "video/mp4", features, "Streaming", dlna))
        connect().use { s ->
            ask(s, "/${dlna.token}/m/1.mp4")
            val i = BufferedInputStream(s.getInputStream())
            val h = head(i)
            assertEquals(200, h.status)
            assertFalse(h.headers.containsKey("transfer-encoding"))
            assertFalse(h.headers.containsKey("content-length"))
            assertEquals("close", h.header("connection")?.lowercase())
            assertArrayEquals(bytes, i.readBytes())
        }
    }

    private companion object {
        const val BIG_MB = 50

        /**
         * Far below what loopback carries (GB/s, printed above), generous for a loaded build machine: only a server
         * that copies byte by byte or sleeps falls under it. The measure itself is printed, not asserted.
         */
        const val FLOOR_BYTES_PER_S = 5e6
    }
}
