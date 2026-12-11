package com.allcast.stream

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The local server over loopback: ranges, HEAD, tokens, keep-alive, CORS, live bodies, WebSocket. */
class HttpServerTest {
    private lateinit var server: HttpServer
    private lateinit var lease: HttpLease
    private val body = Random(7).nextBytes(100_000)

    @Before fun setUp() {
        server = HttpServer(InetAddress.getLoopbackAddress())
        assertTrue(server.start())
        lease = server.lease()
        lease.publish("video.mp4", SeekableResource(ByteArraySource(body), "video/mp4", mapOf("transferMode.dlna.org" to "Streaming")))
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
        assertEquals("*", r.header("Access-Control-Allow-Origin"))
        assertEquals("Streaming", r.header("transferMode.dlna.org"))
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

    @Test fun rootRedirectsToTheClaimingLease() {
        lease.claimRoot()
        val r = request("/")
        assertEquals(302, r.status)
        assertEquals("/${lease.token}/", r.header("Location"))
    }

    @Test fun corsPreflight() {
        val r = request(url("video.mp4"), "OPTIONS", mapOf("Access-Control-Request-Headers" to "range"))
        assertEquals(204, r.status)
        assertEquals("*", r.header("Access-Control-Allow-Origin"))
        assertEquals("range", r.header("Access-Control-Allow-Headers"))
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

    @Test fun liveChunkedStartsAtAStartPoint() {
        val live = LiveResource("video/mp2t", LiveFraming.Chunked)
        lease.publish("live.ts", live)
        live.write("junk".toByteArray())
        live.write("KEY1".toByteArray(), startPoint = true)
        live.write("data".toByteArray())
        val result = arrayOfNulls<Response>(1)
        val done = CountDownLatch(1)
        Thread {
            result[0] = request(url("live.ts"))
            done.countDown()
        }.start()
        Thread.sleep(300)
        live.write("more".toByteArray())
        Thread.sleep(100)
        live.close()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        val r = result[0]!!
        assertEquals(200, r.status)
        assertEquals("chunked", r.header("Transfer-Encoding"))
        assertNull(r.header("Content-Length"))
        assertEquals("KEY1datamore", String(r.body))
    }

    @Test fun liveCloseDelimitedAndHead() {
        val live = LiveResource("video/mpeg", LiveFraming.CloseDelimited)
        lease.publish("live.ts", live)
        live.write("K".toByteArray(), startPoint = true)
        val head = request(url("live.ts"), "HEAD")
        assertEquals(200, head.status)
        assertEquals(0, live.readerCount)
        val done = CountDownLatch(1)
        var r: Response? = null
        Thread { r = request(url("live.ts")); done.countDown() }.start()
        Thread.sleep(300)
        assertEquals(1, live.readerCount)
        live.write("x".toByteArray())
        Thread.sleep(100)
        live.close()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals("close", r!!.header("Connection"))
        assertNull(r!!.header("Transfer-Encoding"))
        assertEquals("Kx", String(r!!.body))
    }

    @Test fun liveReaderThatFallsBehindSkipsToTheLatestStartPoint() {
        val live = LiveResource("video/mp2t", bufferBytes = 10)
        live.write("AAAA".toByteArray(), startPoint = true)
        live.write("BBBB".toByteArray())
        live.write("CCCC".toByteArray(), startPoint = true)
        live.write("DDDD".toByteArray())
        // The buffer kept the last 10 bytes or so; a new reader starts at C.
        lease.publish("l", live)
        val done = CountDownLatch(1)
        var r: Response? = null
        Thread { r = request(url("l")); done.countDown() }.start()
        Thread.sleep(300)
        live.close()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals("CCCCDDDD", String(r!!.body))
    }

    /** A 188-byte packet on [pid] whose payload starts with [n] (to check order and loss). */
    private fun tsPacket(pid: Int, n: Int): ByteArray = ByteArray(188).also {
        it[0] = 0x47; it[1] = (pid shr 8).toByte(); it[2] = pid.toByte(); it[3] = 0x10
        it[4] = (n shr 8).toByte(); it[5] = n.toByte()
    }

    /**
     * The DLNA live floor over loopback: a still stream (one packet every 40 ms, ~4.7 kB/s) is topped up with null
     * packets to the floor, within 15 %; the burst comes right after the first start point; the media packets all
     * arrive, in order, whole; filler never splits a chunk.
     */
    @Test fun livePaddingKeepsAFloorRateAndBurstsAtTheStart() {
        val floor = 500_000L // bytes per second
        val burst = 500 * 188
        val live = LiveResource("video/mpeg", LiveFraming.CloseDelimited, padding = LivePadding(floor, burst, TsMuxer.nullPacket()))
        lease.publish("live/1.ts", live)
        live.write(tsPacket(0x100, 0) + tsPacket(0x100, 1), startPoint = true)
        val writing = java.util.concurrent.atomic.AtomicBoolean(true)
        val writer = Thread {
            var n = 2
            while (writing.get()) {
                Thread.sleep(40)
                live.write(tsPacket(0x100, n) + tsPacket(0x100, n + 1))
                n += 2
            }
        }.apply { isDaemon = true; start() }
        val got = ByteArrayOutputStream()
        val marks = ArrayList<Pair<Long, Int>>() // (ns since the first byte, bytes so far)
        connect().use { s ->
            s.getOutputStream().write(raw(url("live/1.ts"), "GET", mapOf("Connection" to "close")))
            val input = BufferedInputStream(s.getInputStream())
            while (line(input).isNotEmpty()) { /* headers */ }
            val buf = ByteArray(8192)
            var t0 = 0L
            while (true) {
                val k = input.read(buf)
                if (k < 0) break
                val now = System.nanoTime()
                if (got.size() == 0) t0 = now
                got.write(buf, 0, k)
                marks += (now - t0) to got.size()
                if (now - t0 > 2_200_000_000L) break
            }
        }
        writing.set(false)
        writer.join(1000)
        live.close()
        val body = got.toByteArray()
        val whole = body.size / 188 * 188
        val pids = (0 until whole / 188).map { i ->
            assertEquals(0x47, body[i * 188].toInt())
            ((body[i * 188 + 1].toInt() and 0x1F) shl 8) or (body[i * 188 + 2].toInt() and 0xFF)
        }
        // The start point, then the burst.
        assertEquals(listOf(0x100, 0x100), pids.take(2))
        assertTrue(pids.subList(2, 2 + 500).all { it == TsMuxer.NULL_PID })
        // Media whole and in order; each chunk (two packets) never split by filler.
        val media = (0 until whole / 188).filter { pids[it] == 0x100 }
        val numbers = media.map { ((body[it * 188 + 4].toInt() and 0xFF) shl 8) or (body[it * 188 + 5].toInt() and 0xFF) }
        assertEquals((0 until numbers.size).toList(), numbers)
        media.chunked(2).filter { it.size == 2 }.forEach { (a, b) -> assertEquals(a + 1, b) }
        assertTrue(numbers.size > 60)
        // The floor, measured after the burst: 0.5 s to 2.0 s after the first byte.
        fun at(ns: Long) = marks.last { it.first <= ns }.second
        val rate = (at(2_000_000_000L) - at(500_000_000L)) / 1.5
        assertTrue("rate $rate B/s", rate in floor * 0.85..floor * 1.15)
        val r = live.lastReader!!
        assertEquals(burst.toLong(), r.burstBytes)
        assertEquals(0, r.skips)
        assertTrue(r.paddingBytes > r.mediaBytes * 10)
    }

    /**
     * A link slower than the floor (a reader that takes ~150 kB/s with a 1 MB/s floor): writes stay blocked, so the
     * floor is lowered and padding stops, rather than filler piling up ahead of the media; the media still arrives.
     */
    @Test fun livePaddingBacksOffOnASlowLink() {
        val floor = 1_000_000L
        val live = LiveResource("video/mpeg", LiveFraming.CloseDelimited, padding = LivePadding(floor, 10 * 188, TsMuxer.nullPacket()))
        lease.publish("live/slow.ts", live)
        live.write(tsPacket(0x100, 0), startPoint = true)
        val writing = java.util.concurrent.atomic.AtomicBoolean(true)
        val writer = Thread {
            var n = 1
            while (writing.get()) {
                Thread.sleep(40)
                live.write(tsPacket(0x100, n++))
            }
        }.apply { isDaemon = true; start() }
        var media = 0
        java.net.Socket().use { s ->
            s.receiveBufferSize = 16 * 1024
            s.connect(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), server.port))
            s.getOutputStream().write(raw(url("live/slow.ts"), "GET", mapOf("Connection" to "close")))
            val input = BufferedInputStream(s.getInputStream(), 188)
            while (line(input).isNotEmpty()) { /* headers */ }
            val packet = ByteArray(188)
            val t0 = System.nanoTime()
            while (System.nanoTime() - t0 < 7_000_000_000L) {
                var k = 0
                while (k < 188) { val r = input.read(packet, k, 188 - k); if (r < 0) break; k += r }
                if (k < 188) break
                if ((((packet[1].toInt() and 0x1F) shl 8) or (packet[2].toInt() and 0xFF)) == 0x100) media++
                Thread.sleep(1) // ~150 kB/s at most
            }
        }
        writing.set(false)
        writer.join(1000)
        val r = live.lastReader!!
        live.close()
        assertTrue("floor ${r.floorBytesPerSecond}", r.floorBytesPerSecond < floor)
        assertTrue("media $media", media > 20)
    }

    /** With freshStartMs, a start point older than that is not used: the reader waits for the next one. */
    @Test fun liveFreshStartSkipsAnOldStartPoint() {
        val live = LiveResource("video/mp2t", LiveFraming.Chunked, freshStartMs = 100)
        lease.publish("fresh.ts", live)
        live.write("OLD1".toByteArray(), startPoint = true)
        live.write("old".toByteArray())
        Thread.sleep(250)
        val done = CountDownLatch(1)
        var r: Response? = null
        Thread { r = request(url("fresh.ts")); done.countDown() }.start()
        Thread.sleep(200)
        live.write("NEW2".toByteArray(), startPoint = true)
        live.write("new".toByteArray())
        Thread.sleep(100)
        live.close()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals("NEW2new", String(r!!.body))
    }

    @Test fun webSocket() {
        val received = CountDownLatch(2)
        val got = ArrayList<String>()
        lease.publish("ws", WebSocketResource { ws ->
            ws.listener = object : WebSocket.Listener {
                override fun onText(ws: WebSocket, text: String) { got += text; ws.send("echo:$text"); received.countDown() }
                override fun onBinary(ws: WebSocket, data: ByteArray) { got += "bin${data.size}"; ws.send(data); received.countDown() }
            }
            ws.send(byteArrayOf(1, 2, 3))
        })
        // A plain GET is told to upgrade.
        assertEquals(426, request(url("ws")).status)

        connect().use { s ->
            val key = "dGhlIHNhbXBsZSBub25jZQ=="
            s.getOutputStream().write(
                raw(url("ws"), "GET", mapOf("Upgrade" to "websocket", "Connection" to "Upgrade", "Sec-WebSocket-Key" to key, "Sec-WebSocket-Version" to "13")),
            )
            val input = BufferedInputStream(s.getInputStream())
            val r = read(input)
            assertEquals(101, r.status)
            // RFC 6455 §1.3's example.
            assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", r.header("Sec-WebSocket-Accept"))
            // The server's first frame: unmasked binary 1 2 3.
            assertArrayEquals(byteArrayOf(0x82.toByte(), 3, 1, 2, 3), ByteArray(5) { input.read().toByte() })

            val out = s.getOutputStream()
            out.write(clientFrame(0x1, "hello".toByteArray()))
            assertEquals(0x81, input.read())
            val len = input.read()
            assertEquals("echo:hello", String(ByteArray(len) { input.read().toByte() }))

            // A 70 000-byte message (16-bit... then 64-bit length) in two fragments.
            val big = Random(1).nextBytes(70_000)
            out.write(clientFrame(0x2, big.copyOfRange(0, 1000), fin = false))
            out.write(clientFrame(0x0, big.copyOfRange(1000, big.size)))
            assertEquals(0x82, input.read())
            assertEquals(127, input.read())
            var l = 0L
            repeat(8) { l = (l shl 8) or input.read().toLong() }
            assertEquals(70_000L, l)
            val echoed = ByteArray(70_000) { input.read().toByte() }
            assertArrayEquals(big, echoed)

            // Ping → pong with the same payload.
            out.write(clientFrame(0x9, "p".toByteArray()))
            assertEquals(0x8A, input.read())
            assertEquals(1, input.read())
            assertEquals('p'.code, input.read())

            // Close → close echoed.
            out.write(clientFrame(0x8, byteArrayOf(0x03, 0xE8.toByte())))
            assertEquals(0x88, input.read())
            assertEquals(2, input.read())
            assertEquals(0x03, input.read())
            assertEquals(0xE8, input.read())
        }
        assertTrue(received.await(2, TimeUnit.SECONDS))
        assertEquals(listOf("hello", "bin70000"), got)
    }

    @Test fun webSocketRefusesUnmaskedClientFrames() {
        lease.publish("ws", WebSocketResource { })
        connect().use { s ->
            s.getOutputStream().write(
                raw(url("ws"), "GET", mapOf("Upgrade" to "websocket", "Connection" to "keep-alive, Upgrade", "Sec-WebSocket-Key" to "x3JJHMbDL1EzLkh9GBhXDw==", "Sec-WebSocket-Version" to "13")),
            )
            val input = BufferedInputStream(s.getInputStream())
            assertEquals(101, read(input).status)
            s.getOutputStream().write(byteArrayOf(0x81.toByte(), 1, 'a'.code.toByte()))
            // Close 1002 (protocol error).
            assertEquals(0x88, input.read())
            assertEquals(2, input.read())
            assertEquals(1002, (input.read() shl 8) or input.read())
        }
    }

    @Test fun acceptKey() {
        val key = "x3JJHMbDL1EzLkh9GBhXDw=="
        val expected = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
        )
        assertEquals(expected, WebSockets.accept(key))
        assertEquals("HSmrc0sMlYUkAGmm5OPpG2HaGWk=", WebSockets.accept(key))
    }

    private fun clientFrame(op: Int, payload: ByteArray, fin: Boolean = true): ByteArray {
        val mask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0) or op)
        when {
            payload.size < 126 -> out.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> { out.write(0x80 or 126); out.write(payload.size shr 8); out.write(payload.size and 0xFF) }
            else -> { out.write(0x80 or 127); for (i in 7 downTo 0) out.write(((payload.size.toLong() shr (8 * i)) and 0xFF).toInt()) }
        }
        out.write(mask)
        payload.forEachIndexed { i, b -> out.write(b.toInt() xor mask[i and 3].toInt()) }
        return out.toByteArray()
    }
}
