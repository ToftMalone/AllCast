package com.allcast.cast

import com.allcast.stream.BytesResource
import com.allcast.stream.HttpServer
import com.allcast.stream.HttpResource
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a TV fetches from the local server, in the technical journal: every kind once, then a summary. */
class ServeJournalTest {
    private val server = HttpServer(InetAddress.getLoopbackAddress(), clientFilter = { true }).apply { start() }
    private val lease = server.lease()
    private var now = 0L
    private val lines = java.util.concurrent.CopyOnWriteArrayList<Pair<CastJournal.Outcome, String>>()
    private val journal = ServeJournal({ o, d -> lines += o to d }, { now })

    init {
        lease.requestListener = journal::offer
        lease.publish("airplay/index.m3u8", BytesResource("#EXTM3U\n".toByteArray(), "application/vnd.apple.mpegurl"))
        repeat(5) { i -> lease.publish("airplay/seg$i.ts", BytesResource(ByteArray(1_500) { i.toByte() }, "video/mp2t")) }
    }

    @After fun tearDown() = server.close()

    /** GET [name] in the lease; waits until the server has told the journal (it does after the response). */
    private fun get(name: String, range: String? = null): Int {
        val before = served
        val status = Socket(InetAddress.getLoopbackAddress(), server.port).use { s ->
            s.soTimeout = 5_000
            val req = "GET /${lease.token}/$name HTTP/1.1\r\nHost: t\r\nUser-Agent: AppleCoreMedia/1.0.0.21A (Philips)\r\n" +
                (range?.let { "Range: $it\r\n" } ?: "") + "Connection: close\r\n\r\n"
            s.getOutputStream().write(req.toByteArray())
            val input = s.getInputStream()
            val status = line(input).split(' ')[1].toInt()
            input.readBytes()
            status
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (served == before && System.currentTimeMillis() < deadline) Thread.sleep(5)
        return status
    }

    @Volatile private var served = 0

    init {
        val inner = lease.requestListener!!
        lease.requestListener = { inner(it); served++ }
    }

    private fun line(i: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0 || c == '\n'.code) break
            sb.append(c.toChar())
        }
        return sb.toString().trimEnd('\r')
    }

    @Test fun firstOfEachKindInFullThenASummary() {
        assertEquals(200, get("airplay/index.m3u8"))
        assertEquals(1, lines.size)
        assertEquals(CastJournal.Outcome.Ok, lines[0].first)
        val first = lines[0].second
        assertTrue(first, first.startsWith("127.0.0.1 GET airplay/index.m3u8 · 200 · 8 B · "))
        assertTrue(first, first.endsWith(" ms · HTTP/1.1 · AppleCoreMedia/1.0.0.21A (Philips)"))
        // The playlist again, and every segment: one line for the first segment of each status only.
        now = 2_000
        get("airplay/index.m3u8")
        repeat(5) { get("airplay/seg$it.ts", range = if (it == 0) "bytes=0-" else null) }
        assertEquals(3, lines.size)
        assertTrue(lines[1].second, lines[1].second.startsWith("127.0.0.1 GET airplay/seg0.ts Range bytes=0- · 206 · 1.5 kB"))
        assertTrue(lines[2].second, lines[2].second.startsWith("127.0.0.1 GET airplay/seg1.ts · 200 · 1.5 kB"))
        // A missing segment is a failure of its own kind, written once.
        get("airplay/seg9.ts")
        get("airplay/seg9.ts")
        assertEquals(4, lines.size)
        assertEquals(CastJournal.Outcome.Failed, lines[3].first)
        assertTrue(lines[3].second, lines[3].second.startsWith("127.0.0.1 GET airplay/seg9.ts · 404"))
        // Ten seconds on, the next request brings the summary of what was only counted.
        now = 10_000
        get("airplay/index.m3u8")
        assertEquals(5, lines.size)
        val summary = lines[4].second
        assertTrue(summary, summary.startsWith("then in 10 s: "))
        assertTrue(summary, "GET airplay/index.m#u# 200 ×2 16 B" in summary)
        assertTrue(summary, "GET airplay/seg#.ts 200 ×3 4.5 kB" in summary && "last airplay/seg4.ts" in summary)
        assertTrue(summary, "GET airplay/seg#.ts 404 ×1" in summary)
        // The lease closes: what was counted since is written.
        get("airplay/seg1.ts")
        journal.flush()
        assertEquals(6, lines.size)
        assertTrue(lines[5].second, "GET airplay/seg#.ts 200 ×1 1.5 kB" in lines[5].second)
        // Nothing counted: no line.
        journal.flush()
        assertEquals(6, lines.size)
    }

    @Test fun aLiveBodyIsWrittenWhenItOpensAndWhenItEnds() {
        val go = java.util.concurrent.CountDownLatch(1)
        lease.publish("live.ts", HttpResource { x ->
            x.sendStream(200, mapOf("Content-Type" to "video/mp2t"), chunked = true) { out ->
                out.write(ByteArray(100))
                out.flush()
                go.await(5, java.util.concurrent.TimeUnit.SECONDS)
                out.write(ByteArray(50))
            }
        })
        val t = Thread { get("live.ts") }.apply { start() }
        val deadline = System.currentTimeMillis() + 5_000
        while (lines.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue(lines.toString(), lines.single().second.startsWith("127.0.0.1 GET live.ts · 200 · streaming · HTTP/1.1"))
        go.countDown()
        t.join(5_000)
        assertEquals(2, lines.size)
        assertTrue(lines[1].second, lines[1].second.startsWith("127.0.0.1 GET live.ts · 200 · 150 B · "))
    }

    @Test fun aLiveStreamPublishesManySegmentsButTheJournalNamesEachKindOnce() {
        val urls = java.util.ArrayList<String>()
        val j = ServeJournal({ _, d -> urls += d }, { now })
        lease.publishListener = { name, url -> j.published(name, ServeJournal.redact(url, lease)) }
        lease.publish("airplay/index.m3u8", BytesResource(ByteArray(1), "application/vnd.apple.mpegurl"))
        lease.publish("airplay/init.mp4", BytesResource(ByteArray(1), "video/mp4"))
        repeat(20) { i -> lease.publish("airplay/seg$i.ts", BytesResource(ByteArray(1), "video/mp2t")) }
        lease.publish("airplay/index.m3u8", BytesResource(ByteArray(1), "application/vnd.apple.mpegurl"))
        assertEquals(urls.toString(), 3, urls.size)
        assertTrue(urls[0], urls[0].startsWith("url http://127.0.0.1:") && urls[0].endsWith("/…/airplay/index.m3u8"))
        assertTrue(urls[2], urls[2].endsWith("/…/airplay/seg0.ts"))
        assertTrue(urls.none { lease.token in it })
    }

    /** Sends [raw] as is and returns the status of the answer. */
    private fun raw(raw: String): Int {
        val before = served
        val status = Socket(InetAddress.getLoopbackAddress(), server.port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(raw.toByteArray())
            val input = s.getInputStream()
            val status = line(input).split(' ')[1].toInt()
            input.readBytes()
            status
        }
        val deadline = System.currentTimeMillis() + 5_000
        while (served == before && System.currentTimeMillis() < deadline) Thread.sleep(5)
        return status
    }

    @Test fun requestsNoLeaseAnsweredAreWrittenWithoutTheirPath() {
        val other = HttpServer.newToken()
        assertEquals(403, raw("GET /$other/airplay/index.m3u8 HTTP/1.1\r\nUser-Agent: Philips\r\nConnection: close\r\n\r\n"))
        assertEquals(1, lines.size)
        assertEquals(CastJournal.Outcome.Failed, lines[0].first)
        assertEquals("127.0.0.1 GET (no path of this cast) · 403 · 0 B · ", lines[0].second.substringBefore(" ms").dropLastWhile { it.isDigit() })
        // A stranger's User-Agent is left out.
        assertTrue(lines[0].second, lines[0].second.endsWith(" · HTTP/1.1") && other !in lines[0].second && "Philips" !in lines[0].second)
        // The same again is only counted.
        raw("GET /$other/x HTTP/1.1\r\nConnection: close\r\n\r\n")
        assertEquals(1, lines.size)
        // `/` with no lease claiming it, a method the lease does not answer (no CORS preflight), an unreadable request:
        // each a kind of its own.
        assertEquals(403, raw("GET / HTTP/1.1\r\nConnection: close\r\n\r\n"))
        assertEquals(405, raw("OPTIONS /${lease.token}/airplay/index.m3u8 HTTP/1.1\r\nConnection: close\r\n\r\n"))
        assertEquals(400, raw("NONSENSE\r\n\r\n"))
        assertEquals(3, lines.size)
        assertTrue(lines[1].second, lines[1].second.startsWith("127.0.0.1 OPTIONS airplay/index.m3u8 · 405"))
        assertTrue(lines[2].second, lines[2].second.startsWith("127.0.0.1 ? (no path of this cast) · 400 · 0 B · 0 ms"))
        now = 10_000
        journal.flush()
        assertTrue(lines[3].second, "127.0.0.1 (no path of this cast) 403 ×2" in lines[3].second)
    }

    private fun log(method: String, name: String, ua: String?, range: String? = null, stray: Boolean = false) = com.allcast.stream.HttpLog(
        InetAddress.getLoopbackAddress(), method, name, range, 200, 10, 1, ua, "HTTP/1.1", open = false, stray = stray,
    )

    /** A client's User-Agent and Range: printable ASCII only, cut short; a stray request's never written. */
    @Test fun aClientsTextIsSanitised() {
        journal.offer(log("GET", "airplay/index.m3u8", "Evil\r2026-01-01 Fake line\u202E" + "x".repeat(200), range = "bytes=0-\u001b[2J"))
        val l = lines.single().second
        assertTrue(l, "Evil?2026-01-01 Fake line?" in l && "\r" !in l && "\u202E" !in l && "\u001b" !in l)
        assertTrue(l, l.endsWith("…") && !l.contains("x".repeat(81)))
        assertTrue(l, "Range bytes=0-?[2J" in l)
        journal.offer(log("GET", "", "Stranger", range = "bytes=0-1", stray = true))
        assertTrue(lines[1].second, "Stranger" !in lines[1].second && "Range" !in lines[1].second)
    }

    /** A host that varies its requests: past MAX_KINDS kinds, they are only counted, and memory stays bounded. */
    @Test fun kindsAreCapped() {
        // A stray request's method is not a kind of its own.
        repeat(10) { journal.offer(log("M$it", "", null, stray = true)) }
        assertEquals(1, lines.size)
        repeat(1_000) { journal.offer(log("GET", "p${'a' + it % 26}${it}x/${'a' + it / 26 % 26}", null)) }
        assertEquals(ServeJournal.MAX_KINDS, lines.size)
        now = 10_000
        journal.flush()
        assertTrue(lines.last().second, "other requests ×" in lines.last().second)
    }

    @Test fun aBodyTheClientLeftEarlySaysHowMuchOfItWentOut() {
        val r = com.allcast.stream.HttpLog(
            InetAddress.getLoopbackAddress(), "GET", "airplay/seg1.ts", null, 200, 2_100_000, 700, "TV", "HTTP/1.1",
            open = false, length = 4_000_000,
        )
        journal.offer(r)
        assertEquals("127.0.0.1 GET airplay/seg1.ts · 200 · 2.1 MB of 4.0 MB · 700 ms · 3.0 MB/s · HTTP/1.1 · TV", lines.single().second)
        assertEquals("1.0 MB/s", ServeJournal.rate(1_000_000, 1_000))
        assertEquals("1.0 MB/s", ServeJournal.rate(1_000, 0))
    }

    @Test fun folding() {
        assertEquals("airplay/seg#.ts", ServeJournal.fold("airplay/seg123.ts"))
        assertEquals("1.5 kB", ServeJournal.size(1_500))
        assertEquals("999 B", ServeJournal.size(999))
        assertEquals("8.0 MB", ServeJournal.size(8_000_000))
        assertEquals("http://192.168.1.10:8080/…/a.m3u8", ServeJournal.redact("http://192.168.1.10:8080/${lease.token}/a.m3u8", lease))
    }
}
