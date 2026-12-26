package com.allcast.protocol.airplay

import com.allcast.cast.CastError
import com.allcast.protocol.airplay.crypto.hex
import com.allcast.protocol.airplay.crypto.toHex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketTimeoutException

/** TLV8, plists, the HAP framing, RTSP messages, playback reports and error mapping. */
class AirPlayCodecsTest {
    // ---- TLV8 ----

    @Test fun tlvRoundTripAndFragments() {
        val key = ByteArray(384) { it.toByte() }
        val enc = Tlv8.encode(Tlv8.STATE to Tlv8.byte(2), Tlv8.PUBLIC_KEY to key, Tlv8.SALT to ByteArray(16) { 7 })
        // 384 bytes: two fragments of the same type, 255 then 129.
        assertEquals(3 + (2 + 255) + (2 + 129) + (2 + 16), enc.size)
        assertEquals(Tlv8.PUBLIC_KEY, enc[3].toInt())
        assertEquals(255, enc[4].toInt() and 0xFF)
        assertEquals(Tlv8.PUBLIC_KEY, enc[3 + 257].toInt())
        assertEquals(129, enc[3 + 258].toInt() and 0xFF)
        val dec = Tlv8.decode(enc)
        assertArrayEquals(key, dec[Tlv8.PUBLIC_KEY])
        assertEquals(2, dec[Tlv8.STATE]!![0].toInt())
        assertEquals(16, dec[Tlv8.SALT]!!.size)
    }

    @Test fun tlvExactly255AndEmpty() {
        val enc = Tlv8.encode(Tlv8.PROOF to ByteArray(255), Tlv8.METHOD to ByteArray(0))
        assertEquals(2 + 255 + 2, enc.size)
        val dec = Tlv8.decode(enc)
        assertEquals(255, dec[Tlv8.PROOF]!!.size)
        assertEquals(0, dec[Tlv8.METHOD]!!.size)
    }

    @Test fun tlvMatchesPyatvBytes() {
        // pyatv write_tlv({Method: 0x00, SeqNo: 0x01}) == 00 01 00 06 01 01
        assertEquals("000100060101", Tlv8.encode(Tlv8.METHOD to Tlv8.byte(0), Tlv8.STATE to Tlv8.byte(1)).toHex())
    }

    @Test(expected = IllegalArgumentException::class)
    fun tlvTruncated() {
        Tlv8.decode(hex("0605010203"))
    }

    // ---- plists ----

    @Test fun bplistRoundTrip() {
        val v = linkedMapOf<String, Any?>(
            "s" to "hello",
            "u" to "Télé « ok »",
            "i" to 42L,
            "big" to (1L shl 40),
            "neg" to -5L,
            "d" to 1.5,
            "t" to true,
            "f" to false,
            "data" to byteArrayOf(1, 2, 3),
            "date" to PlistDate(123.0),
            "arr" to listOf(1L, "two", mapOf("x" to 3L)),
            "long" to "x".repeat(300),
            "many" to (0 until 20).map { it.toLong() },
        )
        val back = Plist.decode(Plist.encodeBinary(v)) as Map<*, *>
        assertEquals(v.keys.toList(), back.keys.toList())
        for ((k, value) in v) {
            if (value is ByteArray) assertArrayEquals(value, back[k] as ByteArray) else assertEquals(k, value, back[k])
        }
    }

    @Test fun bplistIntWidths() {
        for (n in listOf(0L, 255L, 256L, 65535L, 65536L, 0xFFFFFFFFL, 0x100000000L, Long.MAX_VALUE, -1L, Long.MIN_VALUE)) {
            assertEquals(n, Plist.decode(Plist.encodeBinary(n)))
        }
    }

    /** Python's plistlib wrote this (dict with nested array, UTF-16 string, data, a big and a negative integer, a date). */
    @Test fun bplistFromPlistlib() {
        val b = hex(
            "62706c6973743030d90102030405060708090a10111213141516175773747265616d73596576656e74506f72745472617465546e616d65" +
                "54666c6167546461746153626967536e65675464617465a10bd20c0d0e0f5873747265616d494454747970651006108211c000233ff0" +
                "00000000000064005400e9006c00e90942010213000001000000000013fffffffffffffffb3341c8660ea0000000081b232d32373c41" +
                "45494e50555e6365676a737c7d808992000000000000010100000000000000180000000000000000000000000000009b",
        )
        val m = Plist.decode(b) as Map<*, *>
        assertEquals(listOf(mapOf("streamID" to 6L, "type" to 130L)), m["streams"])
        assertEquals(49152L, m["eventPort"])
        assertEquals(1.0, m["rate"])
        assertEquals("Télé", m["name"])
        assertEquals(true, m["flag"])
        assertArrayEquals(byteArrayOf(1, 2), m["data"] as ByteArray)
        assertEquals(1L shl 40, m["big"])
        assertEquals(-5L, m["neg"])
        // 2026-12-11T12:00:00Z
        assertEquals(1_796_990_400_000L, (m["date"] as PlistDate).epochMs)
    }

    @Test fun bplistGarbageIsRejected() {
        assertNull(Plist.decodeOrNull(hex("62706c6973743030ff")))
        val good = Plist.encodeBinary(mapOf("a" to listOf(1L, 2L), "b" to "text"))
        // Every truncation either fails as Invalid or reads something: never another exception.
        for (n in 0 until good.size) {
            val e = runCatching { Plist.decodeBinary(good.copyOf(n)) }.exceptionOrNull()
            assertTrue("cut at $n: $e", e == null || e is Plist.Invalid)
        }
        // An array that contains itself is stopped by the depth limit.
        val loop = "bplist00".toByteArray() + hex("a100") + hex("08") +
            hex("000000000000" + "0101" + "0000000000000001" + "0000000000000000" + "000000000000000a")
        assertTrue(runCatching { Plist.decodeBinary(loop) }.exceptionOrNull() is Plist.Invalid)
    }

    /** Arrays that each point twice at the next one, 32 deep: a few hundred bytes that must not expand to 2^33 reads. */
    @Test(timeout = 10_000) fun bplistSharedReferencesAreBounded() {
        val o = java.io.ByteArrayOutputStream()
        o.write("bplist00".toByteArray())
        val offsets = ArrayList<Int>()
        for (i in 0 until 32) {
            offsets += o.size()
            o.write(0xA2); o.write(i + 1); o.write(i + 1)
        }
        offsets += o.size()
        o.write(0x00)
        val table = o.size()
        offsets.forEach { o.write(it) }
        o.write(ByteArray(6))
        o.write(1); o.write(1)
        fun long(v: Int) { for (k in 7 downTo 0) o.write((v.toLong() ushr (8 * k)).toInt() and 0xFF) }
        long(offsets.size); long(0); long(table)
        val bomb = o.toByteArray()
        assertTrue(runCatching { Plist.decodeBinary(bomb) }.exceptionOrNull() is Plist.Invalid)
        assertNull(Plist.decodeOrNull(bomb))
    }

    /** One array of 30 000 references to the same 30 KB string: within the object budget, but 900 MB of copies. */
    @Test(timeout = 10_000) fun bplistRepeatedLongStringIsBounded() {
        val o = java.io.ByteArrayOutputStream()
        o.write("bplist00".toByteArray())
        val n = 30_000
        val len = 30_000
        val arrayAt = o.size()
        o.write(0xAF); o.write(0x11); o.write(n ushr 8); o.write(n and 0xFF)
        repeat(n) { o.write(1) }
        val stringAt = o.size()
        o.write(0x5F); o.write(0x11); o.write(len ushr 8); o.write(len and 0xFF)
        o.write(ByteArray(len) { 'a'.code.toByte() })
        val table = o.size()
        fun sized(v: Int, k: Int) { for (i in k - 1 downTo 0) o.write((v ushr (8 * i)) and 0xFF) }
        sized(arrayAt, 4); sized(stringAt, 4)
        o.write(ByteArray(6))
        o.write(4); o.write(1)
        fun long(v: Int) { for (k in 7 downTo 0) o.write((v.toLong() ushr (8 * k)).toInt() and 0xFF) }
        long(2); long(0); long(table)
        val bomb = o.toByteArray()
        assertTrue(runCatching { Plist.decodeBinary(bomb) }.exceptionOrNull() is Plist.Invalid)
        assertNull(Plist.decodeOrNull(bomb))
        // The same array with a handful of references still decodes.
        val small = bomb.copyOf()
        small[arrayAt + 2] = 0; small[arrayAt + 3] = 3
        assertEquals(3, (Plist.decode(small) as List<*>).size)
    }

    @Test fun xmlPlaybackInfoFromSpec() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>duration</key><real>1801</real>
  <key>loadedTimeRanges</key>
  <array>
    <dict>
      <key>duration</key> <real>51.541130402</real>
      <key>start</key> <real>18.118717650000001</real>
    </dict>
  </array>
  <key>playbackBufferEmpty</key> <true/>
  <key>playbackBufferFull</key> <false/>
  <key>playbackLikelyToKeepUp</key> <true/>
  <key>position</key> <real>18.043869775000001</real>
  <key>rate</key> <real>1</real>
  <key>readyToPlay</key> <true/>
  <key>seekableTimeRanges</key>
  <array>
    <dict>
      <key>duration</key>
      <real>1801</real>
      <key>start</key>
      <real>0.0</real>
    </dict>
  </array>
</dict>
</plist>"""
        @Suppress("UNCHECKED_CAST")
        val info = Plist.decode(xml.toByteArray()) as Map<String, Any?>
        assertEquals(1801.0, info["duration"])
        val r = PlaybackParser.playbackInfo(info, started = false)
        assertEquals(PlaybackState.Playing, r.state)
        assertEquals(18_044L, r.positionMs)
        assertEquals(1_801_000L, r.durationMs)
    }

    @Test fun xmlPlistTypes() {
        val xml = "<plist><dict><key>i</key><integer>-3</integer><key>s</key><string>a &amp; b</string>" +
            "<key>d</key><data>AQID</data><key>t</key><date>2001-01-01T00:00:10Z</date><key>a</key><array/></dict></plist>"
        val m = Plist.decode(xml.toByteArray()) as Map<*, *>
        assertEquals(-3L, m["i"])
        assertEquals("a & b", m["s"])
        assertArrayEquals(byteArrayOf(1, 2, 3), m["d"] as ByteArray)
        assertEquals(10.0, (m["t"] as PlistDate).secondsSince2001, 0.001)
        assertEquals(emptyList<Any>(), m["a"])
    }

    // ---- HAP framing ----

    /** pyatv-compatible frames, made with Python's `cryptography` under the same HKDF key. */
    @Test fun hapFramesMatchPython() {
        val shared = ByteArray(32) { 0x11 }
        val c = HapCipher.control(shared)
        val f0 = c.seal("GET /info RTSP/1.0\r\nCSeq: 0\r\n\r\n".toByteArray())
        assertEquals("1f003e9f520260d5d82b44c6873858551bfb89934684f3e72a47c43ddcc48095ec7c455f16f1c129695267bcc37f1fdc4c", f0.toHex())
        assertEquals("0500e81e8b2a63a620fff77a818cfabbffb1b6d95bf224", c.seal("xxxxx".toByteArray()).toHex())
    }

    @Test fun hapRoundTripSplitsAt1024AndReassembles() {
        val shared = ByteArray(32) { it.toByte() }
        val sender = HapCipher.control(shared)
        val receiver = HapCipher.controlAccessory(shared)
        val msg = ByteArray(2500) { (it * 7).toByte() }
        val wire = sender.seal(msg)
        // 1024 + 1024 + 452, each with 2 + 16 bytes of framing.
        assertEquals(2500 + 3 * 18, wire.size)
        assertEquals(1024, (wire[0].toInt() and 0xFF) or ((wire[1].toInt() and 0xFF) shl 8))
        // Fed one byte at a time, the receiver gets it all back.
        val out = ByteArrayOutputStream()
        for (b in wire) out.write(receiver.open(byteArrayOf(b)))
        assertArrayEquals(msg, out.toByteArray())
        // The other direction has its own keys and counters.
        val back = receiver.seal("ok".toByteArray())
        assertArrayEquals("ok".toByteArray(), sender.open(back))
    }

    @Test(expected = HapCipher.AuthenticationFailed::class)
    fun hapTamperedBlockFails() {
        val shared = ByteArray(32) { 3 }
        val wire = HapCipher.control(shared).seal("hello".toByteArray())
        wire[4] = (wire[4].toInt() xor 0x40).toByte()
        HapCipher.controlAccessory(shared).open(wire)
    }

    @Test(expected = HapCipher.AuthenticationFailed::class)
    fun hapReplayedBlockFails() {
        val shared = ByteArray(32) { 3 }
        val wire = HapCipher.control(shared).seal("hello".toByteArray())
        val rx = HapCipher.controlAccessory(shared)
        rx.open(wire)
        rx.open(wire) // the counter moved on: the same block no longer authenticates
    }

    @Test fun eventKeysAreSwapped() {
        val shared = ByteArray(32) { 9 }
        val ours = HapCipher.events(shared)
        val theirs = HapCipher.eventsAccessory(shared)
        assertArrayEquals("x".toByteArray(), theirs.open(ours.seal("x".toByteArray())))
        assertArrayEquals("y".toByteArray(), ours.open(theirs.seal("y".toByteArray())))
    }

    // ---- RTSP / HTTP ----

    @Test fun requestFormatting() {
        val h = Headers()
        h.set("CSeq", "3")
        h.set("X-Apple-StreamID", "6")
        val bytes = RtspCodec.format(RtspRequest("POST", "/command", RtspRequest.RTSP_1_0, h, byteArrayOf(1, 2, 3)))
        val text = String(bytes, Charsets.ISO_8859_1)
        assertTrue(text.startsWith("POST /command RTSP/1.0\r\nCSeq: 3\r\nX-Apple-StreamID: 6\r\nContent-Length: 3\r\n\r\n"))
        assertEquals(3, bytes.size - text.indexOf("\r\n\r\n") - 4)
        val noBody = String(RtspCodec.format(RtspRequest("RECORD", "rtsp://10.0.0.2/1234", headers = Headers(listOf("CSeq" to "4")))))
        assertEquals("RECORD rtsp://10.0.0.2/1234 RTSP/1.0\r\nCSeq: 4\r\n\r\n", noBody)
    }

    @Test fun responseParsingAcrossReads() {
        val wire = "RTSP/1.0 200 OK\r\nCSeq: 1\r\ncontent-length: 5\r\nServer: AirTunes/870.14.1\r\n\r\nhello" +
            "HTTP/1.1 470 Connection Authorization Required\r\nContent-Length: 0\r\n\r\n"
        // An InputStream that returns 3 bytes at a time.
        val input = object : java.io.InputStream() {
            val src = ByteArrayInputStream(wire.toByteArray())
            override fun read() = src.read()
            override fun read(b: ByteArray, off: Int, len: Int) = src.read(b, off, minOf(len, 3))
        }
        val s = MessageStream(input, ByteArrayOutputStream())
        val r1 = s.readResponse()
        assertEquals(200, r1.status)
        assertEquals("AirTunes/870.14.1", r1.headers["server"])
        assertEquals("hello", String(r1.body))
        val r2 = s.readResponse()
        assertEquals(470, r2.status)
        assertFalse(r2.ok)
        assertTrue(runCatching { s.readResponse() }.exceptionOrNull() is EOFException)
    }

    @Test fun requestParsing() {
        val wire = "POST /command RTSP/1.0\r\nCSeq: 9\r\nContent-Length: 2\r\n\r\nhi"
        val r = MessageStream(ByteArrayInputStream(wire.toByteArray()), ByteArrayOutputStream()).readRequest()
        assertEquals("POST", r.method)
        assertEquals("/command", r.uri)
        assertEquals("9", r.headers["cseq"])
        assertEquals("hi", String(r.body))
    }

    // ---- playback reports ----

    @Test fun playbackInfoStates() {
        assertEquals(PlaybackState.Buffering, PlaybackParser.playbackInfo(emptyMap(), started = false).state)
        assertEquals(PlaybackState.Ended, PlaybackParser.playbackInfo(emptyMap(), started = true).state)
        val paused = PlaybackParser.playbackInfo(mapOf("duration" to 10.0, "position" to 2.5, "rate" to 0.0, "readyToPlay" to true), true)
        assertEquals(PlaybackState.Paused, paused.state)
        assertEquals(2500L, paused.positionMs)
        val stalled = PlaybackParser.playbackInfo(
            mapOf("duration" to 10.0, "rate" to 1.0, "playbackBufferEmpty" to true, "playbackLikelyToKeepUp" to false), true,
        )
        assertEquals(PlaybackState.Buffering, stalled.state)
        val err = PlaybackParser.playbackInfo(mapOf("error" to mapOf("code" to -11828L, "domain" to "AVFoundationErrorDomain")), false)
        assertTrue(err.error is CastError.StreamNotSupported)
    }

    @Test fun queueMessages() {
        fun wrap(cmd: Map<String, Any?>) = Plist.encodeBinary(mapOf("params" to mapOf("data" to Plist.encodeBinary(cmd))))
        val playing = PlaybackParser.command(
            wrap(
                mapOf(
                    "type" to "playbackState", "name" to "playing",
                    "params" to mapOf(
                        "playbackState" to "playing",
                        "position" to mapOf("value" to 12_500L, "timescale" to 1000L, "flags" to 1L, "epoch" to 0L),
                        "duration" to 60.0,
                    ),
                ),
            ),
        )!!
        val r = (PlaybackParser.queueMessage(playing) as PlaybackParser.QueueMessage.Report).report
        assertEquals(PlaybackState.Playing, r.state)
        assertEquals(12_500L, r.positionMs)
        assertEquals(60_000L, r.durationMs)

        val ended = PlaybackParser.queueMessage(mapOf("type" to "notification", "name" to "itemPlayedToEnd"))
        assertEquals(PlaybackState.Ended, (ended as PlaybackParser.QueueMessage.Report).report.state)
        val failed = PlaybackParser.queueMessage(mapOf("type" to "notification", "name" to "itemFailedToPlayToEnd"))
        assertTrue((failed as PlaybackParser.QueueMessage.Report).report.error is CastError.StreamNotSupported)
        val stopped = PlaybackParser.queueMessage(mapOf("type" to "playbackState", "name" to "stopped"))
        assertTrue((stopped as PlaybackParser.QueueMessage.Report).report.stoppedByReceiver)
        val stoppedAtEnd = PlaybackParser.queueMessage(mapOf("type" to "playbackState", "name" to "stopped", "reason" to "ended"))
        assertEquals(PlaybackState.Ended, (stoppedAtEnd as PlaybackParser.QueueMessage.Report).report.state)

        val resp = PlaybackParser.queueMessage(
            mapOf("kind" to "response", "messageID" to 4L, "rate" to 0.0, "playbackState" to "paused", "position" to 3.0, "duration" to 9.0),
        ) as PlaybackParser.QueueMessage.Response
        assertEquals(4L, resp.messageId)
        assertEquals(PlaybackState.Paused, resp.report!!.state)
        assertEquals(3000L, resp.report.positionMs)
        // An invalid CMTime (flags 0) is no time at all.
        assertNull(PlaybackParser.seconds(QueueItems.invalidTime))
    }

    @Test fun queueItems() {
        val live = QueueItems.item("U", "http://10.0.0.2:8080/t/airplay/index.m3u8")
        assertEquals("streaming", live["mediaType"])
        assertEquals("http://10.0.0.2:8080/t/airplay/index.m3u8", live["HLS-Content-Location"])
        assertEquals(QueueItems.invalidTime, live["timeToPausePlayback"])
        assertFalse(live.containsKey("Start-Position"))
        // The item goes through bplist as-is.
        assertEquals("streaming", (Plist.decode(Plist.encodeBinary(live)) as Map<*, *>)["mediaType"])
        val play = PlayRequest.body("http://10.0.0.2:8080/t/airplay/index.m3u8")
        assertEquals("streaming", play["mediaType"])
        assertEquals(1.0, play["rate"])
    }

    // ---- errors ----

    @Test fun statusMapping() {
        assertTrue(AirPlayErrors.forStatus(470, "x") is CastError.PairingFailed)
        assertTrue(AirPlayErrors.forStatus(403, "x") is CastError.PairingFailed)
        assertTrue(AirPlayErrors.forStatus(453, "x") is CastError.Refused)
        assertTrue(AirPlayErrors.forStatus(404, "x") is CastError.NotSupported)
        assertTrue(AirPlayErrors.forStatus(415, "x") is CastError.StreamNotSupported)
        assertTrue(AirPlayErrors.forStatus(500, "x") is CastError.Failed)
        assertTrue(AirPlayErrors.forIo(SocketTimeoutException(), "x") is CastError.Timeout)
        assertTrue(AirPlayErrors.forIo(ConnectException(), "x") is CastError.Unreachable)
        assertTrue(AirPlayErrors.forIo(EOFException(), "x").retryable)
        assertTrue(AirPlayErrors.forPairing(PairingException.WrongPin()) is CastError.PairingFailed)
        assertTrue(AirPlayErrors.forPairing(PairingException.Status(453)) is CastError.Refused)
        assertTrue(AirPlayErrors.forPairing(PairingException.IdentityChanged("x")) is CastError.ReceiverChanged)
    }

    /** What the user can do something about is told apart; the error stays what it was (the controller reads that). */
    @Test fun aBusyTvAndTooManyTriesAreToldApart() {
        for (status in listOf(453, 503)) assertEquals(CastError.Refused("x: $status", CastError.Why.Busy), AirPlayErrors.forStatus(status, "x"))
        assertEquals(CastError.Why.Busy, AirPlayErrors.forPairing(PairingException.Status(503)).why)
        val pairing = (1..7).associateWith { AirPlayErrors.forPairing(PairingException.Refused(it)) }
        assertTrue(pairing.values.all { it is CastError.PairingFailed })
        assertEquals(listOf(Tlv8.ERROR_BACK_OFF, Tlv8.ERROR_MAX_TRIES), pairing.filterValues { it.why == CastError.Why.TooManyTries }.keys.toList())
        assertEquals(listOf(Tlv8.ERROR_BUSY), pairing.filterValues { it.why == CastError.Why.Busy }.keys.toList())
        for (status in listOf(403, 404, 415, 470, 500)) assertNull(AirPlayErrors.forStatus(status, "x").why)
    }

    @Test fun timingReply() {
        val req = ByteArray(32)
        req[0] = 0x80.toByte(); req[1] = 0xD2.toByte()
        for (i in 24 until 32) req[i] = i.toByte()
        val r = TimingResponder.reply(req, 1_000_500L)!!
        assertEquals(0xD3, r[1].toInt() and 0xFF)
        assertArrayEquals(req.copyOfRange(24, 32), r.copyOfRange(8, 16))
        // NTP time: seconds since 1900 in the high word, half a second in the low one.
        assertEquals("%08x".format(1000L + 2_208_988_800L), r.copyOfRange(16, 20).toHex())
        assertEquals("80000000", r.copyOfRange(20, 24).toHex())
        assertNull(TimingResponder.reply(ByteArray(10), 0))
    }

    /** LS-5: the timing port answers the session's receiver only, not another host or app that finds the port. */
    @Test fun timingAnswersTheReceiverOnly() {
        val receiver = java.net.InetAddress.getByName("127.0.0.1")
        val stranger = java.net.InetAddress.getByName("127.0.0.2")
        val t = TimingResponder(receiver, peer = receiver).start()
        try {
            val req = ByteArray(32)
            req[0] = 0x80.toByte(); req[1] = 0xD2.toByte()
            fun ask(from: java.net.InetAddress): Boolean = java.net.DatagramSocket(java.net.InetSocketAddress(from, 0)).use { s ->
                s.soTimeout = 500
                s.send(java.net.DatagramPacket(req, req.size, receiver, t.port))
                runCatching { s.receive(java.net.DatagramPacket(ByteArray(64), 64)) }.isSuccess
            }
            val strangerBinds = runCatching { java.net.DatagramSocket(java.net.InetSocketAddress(stranger, 0)).close() }.isSuccess
            if (strangerBinds) assertFalse(ask(stranger))
            assertTrue(ask(receiver))
            assertEquals(1, t.requests.get())
        } finally {
            t.close()
        }
    }
}
