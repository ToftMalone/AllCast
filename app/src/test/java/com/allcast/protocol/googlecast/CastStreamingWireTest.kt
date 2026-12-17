package com.allcast.protocol.googlecast

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cast Streaming wire formats against Open Screen: packet sizes and header bytes (`rtp_packetizer_unittest.cc`),
 * RTCP vectors (`compound_rtcp_parser_unittest.cc`, `sender_report_unittest.cc`), the frame crypto nonce
 * (`frame_crypto.cc`), OFFER and ANSWER (`offer_messages.cc`, `answer_messages.cc`).
 */
class CastStreamingWireTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private val kSender = 1L
    private val kReceiver = 2L

    @Test fun cutsFramesLikeOpenScreen() {
        // rtp_packetizer_unittest: 48269 → 34 packets, 10000 → 7, 38383 → 27, empty → 1 (1449 payload bytes each).
        assertEquals(1449, CastRtp.MAX_PAYLOAD)
        assertEquals(34, CastRtp.packetCount(48269))
        assertEquals(7, CastRtp.packetCount(10000))
        assertEquals(27, CastRtp.packetCount(38383))
        assertEquals(1, CastRtp.packetCount(0))
        assertEquals(-1, CastRtp.packetCount(1449 * 0xFFFF))
    }

    @Test fun writesTheCastRtpHeaderByteForByte() {
        val data = ByteArray(3000) { it.toByte() }
        val p0 = CastRtp.packet(
            payloadType = 96, sequence = 0xFFFF, rtpTimestamp = 0x1_0000_03DBL, ssrc = 0xA1B2C3D4L, keyFrame = true,
            frameId = 0x1_23, referencedFrameId = 0x1_23, packetId = 0, packetCount = 3, data = data,
        )
        assertArrayEquals(
            bytes(
                0x80, 0x60, 0xFF, 0xFF, // V=2; no marker, PT 96; sequence.
                0x00, 0x00, 0x03, 0xDB, // RTP timestamp, lower 32 bits.
                0xA1, 0xB2, 0xC3, 0xD4, // SSRC.
                0xC0, 0x23, 0x00, 0x00, // K=1 R=1 no extension; frame id 0x23; packet 0.
                0x00, 0x02, 0x23, // max packet id 2; reference frame id.
            ),
            p0.copyOf(19),
        )
        assertEquals(19 + 1449, p0.size)
        assertArrayEquals(data.copyOfRange(0, 1449), p0.copyOfRange(19, p0.size))
        val last = CastRtp.packet(127, 1, 90_000, 7, false, 5, 4, 2, 3, data)
        assertEquals(0xFF, last[1].toInt() and 0xFF) // Marker (last packet) + PT 127.
        assertEquals(0x40, last[12].toInt() and 0xFF) // Not a key frame, R bit.
        assertEquals(4, last[18].toInt())
        assertEquals(19 + 3000 - 2 * 1449, last.size)
        // The Adaptive Latency extension, first packet only.
        val withDelay = CastRtp.packet(101, 0, 0, 1, true, 42, 42, 0, 2, data, newPlayoutDelayMs = 543)
        assertEquals(0xC1, withDelay[12].toInt() and 0xFF)
        assertArrayEquals(bytes(0x04, 0x02, 0x02, 0x1F), withDelay.copyOfRange(19, 23))
        assertEquals(543, CastRtp.parse(withDelay)!!.newPlayoutDelayMs)
        val parsed = CastRtp.parse(p0)!!
        assertEquals(0x23, parsed.frameIdLow8); assertEquals(2, parsed.maxPacketId); assertTrue(parsed.keyFrame)
        assertEquals(0x3DBL, parsed.rtpTimestamp)
    }

    @Test fun expandsTruncatedFrameIds() {
        assertEquals(10L, FrameIds.expandLessThanOrEqual(42, 0x0a))
        assertEquals(0x20aL, FrameIds.expandLessThanOrEqual(0x22a, 0x0a))
        assertEquals(0x1ffL, FrameIds.expandLessThanOrEqual(0x205, 0xff))
        assertEquals(11L, FrameIds.expandGreaterThan(10, 0x0b))
        assertEquals(0x105L, FrameIds.expandGreaterThan(0xfe, 0x05))
        assertEquals(0x10aL, FrameIds.expandGreaterThan(10, 0x0a))
    }

    @Test fun buildsTheSenderReportOfOpenScreensVector() {
        val sr = CastRtcp.senderReport(ssrc = 1, ntp = 0xe0732e5480000000uL.toLong(), rtpTimestamp = 0x149970, packetCount = 0x1ff, octetCount = 0x7110d)
        assertArrayEquals(
            bytes(
                0x80, 200, 0x00, 0x06,
                0x00, 0x00, 0x00, 0x01,
                0xe0, 0x73, 0x2e, 0x54, 0x80, 0x00, 0x00, 0x00,
                0x00, 0x14, 0x99, 0x70,
                0x00, 0x00, 0x01, 0xff,
                0x00, 0x07, 0x11, 0x0d,
            ),
            sr,
        )
        assertEquals(0x2e548000L, NtpClock.reportId(0xe0732e5480000000uL.toLong()))
        assertEquals(0xa3b4c5d6L, NtpClock.reportId(0x0192a3b4c5d6e7f8L))
    }

    @Test fun ntpFromTheMonotonicClock() {
        // 2019-04-30 22:21:08.5 UTC is NTP 0xe0732e54.80000000 (Open Screen's vector).
        val unixUs = (0xe0732e54L - NtpClock.NTP_UNIX_OFFSET_S) * 1_000_000 + 500_000
        val c = NtpClock(wallBaseUs = unixUs, monoBaseUs = 1_000)
        assertEquals(0xe0732e5480000000uL.toLong(), c.ntp(1_000))
        assertEquals(0xe0732e55L, c.ntp(501_000) ushr 32)
        assertEquals(0L, c.ntp(501_000) and 0xFFFFFFFFL)
    }

    @Test fun parsesReceiverReportBlockAndPli() {
        val rr = bytes(
            0x81, 201, 0x00, 0x07, 0, 0, 0, 2,
            0, 0, 0, 1, 0x05, 0x01, 0x02, 0x03, 0x09, 0x09, 0x09, 0x02, 0, 0, 0, 0xaa,
            0x0b, 0x0c, 0x8f, 0xed, 0x00, 0x01, 0x00, 0x00,
        )
        val r = CastRtcp.parse(rr, kSender, kReceiver, 0)!!
        val b = r.reportBlock!!
        assertEquals(5, b.fractionLost); assertEquals(0x010203, b.cumulativeLost)
        assertEquals(0x09090902L, b.highestSequence); assertEquals(170L, b.jitter)
        assertEquals(0x0b0c8fedL, b.lastReportId); assertEquals(65536L, b.delaySinceLastReport)

        val pli = bytes(0x81, 206, 0x00, 0x02, 0, 0, 0, 2, 0, 0, 0, 1)
        assertTrue(CastRtcp.parse(pli, kSender, kReceiver, 0)!!.pictureLost)
        val wrong = bytes(0x81, 206, 0x00, 0x02, 0, 0, 0, 3, 0, 0, 0, 1)
        assertFalse(CastRtcp.parse(wrong, kSender, kReceiver, 0)!!.pictureLost)
        // Garbage is refused.
        assertNull(CastRtcp.parse(bytes(0x42, 0x61, 0x16, 0x17, 0x26, 0x73, 0x74, 0x72), kSender, kReceiver, 0))
    }

    @Test fun parsesFeedbackNacksLikeOpenScreen() {
        val packet = bytes(
            0x80 or 15, 206, 0x00, 0x0b, 0, 0, 0, 2, 0, 0, 0, 1,
            'C'.code, 'A'.code, 'S'.code, 'T'.code,
            0x0a, 0x07, 0x02, 0x28,
            0x0b, 0x00, 0x03, 0b00000000,
            0x0b, 0x00, 0x07, 0b10001101,
            0x0d, 0xff, 0xff, 0b00000000,
            0x0b, 0x00, 0x0b, 0b00000000,
            0x0c, 0xff, 0xff, 0b00000000,
            0x0d, 0x00, 0x01, 0b00000000,
            0x0e, 0x00, 0x00, 0b01000010,
        )
        val r = CastRtcp.parse(packet, kSender, kReceiver, 42)!!
        assertEquals(10L, r.checkpointFrameId)
        assertEquals(552, r.playoutDelayMs)
        val all = CastRtp.ALL_PACKETS_LOST
        assertEquals(
            listOf(11L to 3, 11L to 7, 11L to 8, 11L to 10, 11L to 11, 11L to 15, 12L to all, 13L to all, 14L to 0, 14L to 2, 14L to 7),
            r.nacks,
        )
        // Same packet, frame ids near 0x22a.
        val simple = bytes(0x80 or 15, 206, 0x00, 0x04, 0, 0, 0, 2, 0, 0, 0, 1, 'C'.code, 'A'.code, 'S'.code, 'T'.code, 0x0a, 0x00, 0x02, 0x26)
        val r2 = CastRtcp.parse(simple, kSender, kReceiver, 0x22a)!!
        assertEquals(0x20aL, r2.checkpointFrameId)
        assertEquals(550, r2.playoutDelayMs)
    }

    @Test fun parsesFeedbackAcksLikeOpenScreen() {
        val smaller = bytes(
            0x80 or 15, 206, 0x00, 0x07, 0, 0, 0, 2, 0, 0, 0, 1,
            'C'.code, 'A'.code, 'S'.code, 'T'.code, 0x0a, 0x01, 0x01, 0x26,
            0x0b, 0x00, 0x03, 0,
            'C'.code, 'S'.code, 'T'.code, '2'.code, 0x99, 0x02, 0b00000010, 0,
        )
        val r = CastRtcp.parse(smaller, kSender, kReceiver, 100)!!
        assertEquals(listOf(13L), r.acks)
        assertEquals(listOf(11L to 3), r.nacks)
        assertEquals(294, r.playoutDelayMs)
        val larger = bytes(
            0x80 or 15, 206, 0x00, 0x08, 0, 0, 0, 2, 0, 0, 0, 1,
            'C'.code, 'A'.code, 'S'.code, 'T'.code, 0x0a, 0x00, 0x01, 0x26,
            'C'.code, 'S'.code, 'T'.code, '2'.code, 0x99, 0x0a,
            0xff, 0xff, 0, 1, 0, 0, 0, 0, 0, 0x80,
        )
        val r2 = CastRtcp.parse(larger, kSender, kReceiver, 100)!!
        assertEquals((12L..27L).toList() + listOf(36L, 91L), r2.acks)
    }

    @Test fun parsesTheReceiverReferenceTime() {
        val xr = bytes(0x80, 207, 0x00, 0x04, 0, 0, 0, 2, 0x04, 0x00, 0x00, 0x02, 0xe0, 0x73, 0x2e, 0x54, 0x80, 0, 0, 0)
        assertEquals(0xe0732e5480000000uL.toLong(), CastRtcp.parse(xr, kSender, kReceiver, 0)!!.receiverReferenceNtp)
    }

    @Test fun encryptsWithTheFrameIdNonceAndIvMask() {
        val key = ByteArray(16) { (it * 7 + 1).toByte() }
        val mask = ByteArray(16) { (0xF0 + it).toByte() }
        val crypto = FrameCrypto(key, mask)
        // Nonce: frame id's lower 32 bits big-endian at bytes 8..11, XOR the mask.
        val nonce = crypto.nonce(0x1_0A0B0C0DL)
        val expectedNonce = mask.copyOf().also {
            it[8] = (it[8].toInt() xor 0x0A).toByte(); it[9] = (it[9].toInt() xor 0x0B).toByte()
            it[10] = (it[10].toInt() xor 0x0C).toByte(); it[11] = (it[11].toInt() xor 0x0D).toByte()
        }
        assertArrayEquals(expectedNonce, nonce)
        // Independent CTR: AES-ECB of the counter block, incremented as a 128-bit big-endian number.
        val plain = ByteArray(100) { it.toByte() }
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        val counter = nonce.copyOf()
        val expected = ByteArray(plain.size)
        var off = 0
        while (off < plain.size) {
            val ks = ecb.doFinal(counter)
            for (i in 0 until minOf(16, plain.size - off)) expected[off + i] = (plain[off + i].toInt() xor ks[i].toInt()).toByte()
            off += 16
            for (i in 15 downTo 0) { counter[i] = (counter[i] + 1).toByte(); if (counter[i].toInt() != 0) break }
        }
        val enc = crypto.crypt(0x1_0A0B0C0DL, plain)
        assertArrayEquals(expected, enc)
        assertArrayEquals(plain, crypto.crypt(0x1_0A0B0C0DL, enc))
        assertFalse(enc.contentEquals(crypto.crypt(0x1_0A0B0C0EL, plain)))
    }

    @Test fun counterCarriesAcrossTheWholeBlock() {
        // A nonce ending in 0xFF…: the increment carries into byte 11 and beyond, like OpenSSL's ctr128_inc.
        val mask = ByteArray(16).also { for (i in 12..15) it[i] = 0xFF.toByte() }
        val key = ByteArray(16) { 3 }
        val crypto = FrameCrypto(key, mask)
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        val second = crypto.nonce(0).copyOf().also { it[11] = 1; for (i in 12..15) it[i] = 0 }
        val ks = ecb.doFinal(second)
        val enc = crypto.crypt(0, ByteArray(32))
        assertArrayEquals(ks, enc.copyOfRange(16, 32))
    }

    @Test fun offersH264AndAacWithKeysAndAndroidTvPayloadTypes() {
        val offer = CastStreaming.offer(seqNum = 7, width = 1920, height = 1080, maxFps = 30, videoBitRate = 10_000_000, audio = true)
        val json = parseJsonObject(JsonOut.write(offer.toJson()))!!
        assertEquals("OFFER", json.str("type"))
        assertEquals(7, json.int("seqNum"))
        val o = json.obj("offer")!!
        assertEquals("mirroring", o.str("castMode"))
        val streams = o.objects("supportedStreams")
        assertEquals(2, streams.size)
        val a = streams[0]
        assertEquals(0, a.int("index")); assertEquals("audio_source", a.str("type")); assertEquals("aac", a.str("codecName"))
        assertEquals(127, a.int("rtpPayloadType")); assertEquals("1/48000", a.str("timeBase")); assertEquals(2, a.int("channels"))
        assertEquals("cast", a.str("rtpProfile")); assertEquals(100, a.int("targetDelay"))
        assertTrue(a.long("ssrc")!! in 1..50_000)
        assertTrue(Regex("[0-9a-f]{32}").matches(a.str("aesKey")!!))
        assertTrue(Regex("[0-9a-f]{32}").matches(a.str("aesIvMask")!!))
        val v = streams[1]
        assertEquals(1, v.int("index")); assertEquals("video_source", v.str("type")); assertEquals("h264", v.str("codecName"))
        assertEquals(96, v.int("rtpPayloadType")); assertEquals("1/90000", v.str("timeBase"))
        assertEquals("30000/1000", v.str("maxFrameRate")); assertEquals(10_000_000, v.int("maxBitRate"))
        assertEquals(listOf(1920 to 1080, 1280 to 720), v.objects("resolutions").map { it.int("width")!! to it.int("height")!! })
        assertTrue(v.long("ssrc")!! in 50_001..100_000)
        assertFalse(a.str("aesKey") == v.str("aesKey"))
        // Without audio: only video, index 0.
        val silent = CastStreaming.offer(1, 1280, 720, 30, 4_000_000, audio = false)
        assertEquals(1, silent.streams.size); assertEquals(0, silent.video!!.index); assertNull(silent.audio)
    }

    @Test fun readsAnswers() {
        val ok = parseJsonObject(
            """{"type":"ANSWER","seqNum":7,"result":"ok","answer":{"castMode":"mirroring","udpPort":51234,
               "sendIndexes":[0,1],"ssrcs":[40001,90002],"receiverRtcpEventLog":[0,1],
               "constraints":{"audio":{"maxSampleRate":48000,"maxChannels":2,"minBitRate":32000,"maxBitRate":256000,"maxDelay":100},
                 "video":{"maxPixelsPerSecond":62208000,"minResolution":{"width":320,"height":180},
                 "maxDimensions":{"width":1280,"height":720,"frameRate":"30000/1001"},"minBitRate":300000,"maxBitRate":5000000,"maxDelay":100}},
               "display":{"dimensions":{"width":1920,"height":1080,"frameRate":"60"},"aspectRatio":"16:9","scaling":"sender"}}}"""
        )!!
        val a = (CastStreaming.parseAnswer(ok) as CastStreaming.AnswerResult.Accepted).answer
        assertEquals(51234, a.udpPort)
        assertEquals(mapOf(0 to 40001L, 1 to 90002L), a.selected)
        val c = a.constraints!!
        assertEquals(1280, c.maxWidth); assertEquals(720, c.maxHeight); assertEquals(29.97, c.maxFps!!, 0.01)
        assertEquals(5_000_000, c.videoMaxBitRate); assertEquals(256_000, c.audioMaxBitRate)

        val onlyVideo = parseJsonObject("""{"type":"ANSWER","seqNum":1,"result":"ok","answer":{"udpPort":2344,"sendIndexes":[1],"ssrcs":[5]}}""")!!
        val v = (CastStreaming.parseAnswer(onlyVideo) as CastStreaming.AnswerResult.Accepted).answer
        assertEquals(mapOf(1 to 5L), v.selected); assertNull(v.constraints)

        val err = parseJsonObject("""{"type":"ANSWER","seqNum":1,"result":"error","error":{"code":2,"description":"No streams selected"}}""")!!
        val e = CastStreaming.parseAnswer(err) as CastStreaming.AnswerResult.Error
        assertEquals(2, e.code); assertEquals("No streams selected", e.description)

        assertEquals(CastStreaming.AnswerResult.Invalid, CastStreaming.parseAnswer(parseJsonObject("""{"type":"ANSWER","result":"ok","answer":{"udpPort":0,"sendIndexes":[],"ssrcs":[]}}""")!!))
        assertEquals(CastStreaming.AnswerResult.Invalid, CastStreaming.parseAnswer(parseJsonObject("""{"type":"ANSWER","result":"ok","answer":{"udpPort":5,"sendIndexes":[0,1],"ssrcs":[1]}}""")!!))
        assertNotNull(CastStreaming.hex(byteArrayOf(0, 15, -1)).takeIf { it == "000fff" })
    }

    /**
     * HEVC next to H.264, as Chrome's multi-codec OFFER: a second video stream, first, codec `hevc`, the same payload
     * type, its own SSRC and keys, a `codecParameter` `hev1.…` (never `hvc1`, which Open Screen refuses). The H.264
     * stream is written exactly as in an OFFER without HEVC (no codecParameter), after it.
     */
    @Test fun offersHevcFirstThenH264() {
        val plain = CastStreaming.offer(3, 3840, 2160, 60, 20_000_000, audio = true)
        val offer = CastStreaming.offer(3, 3840, 2160, 60, 20_000_000, audio = true, hevc = com.allcast.cast.VideoMode(3840, 2160, 60))
        val json = parseJsonObject(JsonOut.write(offer.toJson()))!!
        val streams = json.obj("offer")!!.objects("supportedStreams")
        assertEquals(listOf("aac", "hevc", "h264"), streams.map { it.str("codecName") })
        assertEquals(listOf(0, 1, 2), streams.map { it.int("index") })
        val (hevc, h264) = streams[1] to streams[2]
        assertEquals("video_source", hevc.str("type"))
        assertEquals(h264.int("rtpPayloadType"), hevc.int("rtpPayloadType"))
        assertTrue(h264.long("ssrc") != hevc.long("ssrc"))
        assertTrue(hevc.long("ssrc")!! in 50_001..100_000)
        assertTrue(h264.str("aesKey") != hevc.str("aesKey") && h264.str("aesIvMask") != hevc.str("aesIvMask"))
        assertEquals("hev1.1.6.L153.B0", hevc.str("codecParameter"))
        assertTrue(hevc.str("codecParameter")!!.startsWith("hev1"))
        assertEquals("60000/1000", hevc.str("maxFrameRate"))
        assertEquals(listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720), hevc.objects("resolutions").map { it.int("width")!! to it.int("height")!! })
        assertNull(h264.str("codecParameter"))
        // The H.264 and audio streams as without HEVC: the same keys in the same order, the same values but the random
        // ones and the H.264 stream's index (after the HEVC one).
        val before = parseJsonObject(JsonOut.write(plain.toJson()))!!.obj("offer")!!.objects("supportedStreams")
        val random = setOf("ssrc", "aesKey", "aesIvMask", "index")
        for ((i, j) in listOf(0 to 0, 1 to 2)) {
            assertEquals(before[i].keys.toList(), streams[j].keys.toList())
            assertEquals(before[i].filterKeys { it !in random }, streams[j].filterKeys { it !in random })
        }
        assertEquals(listOf("aac", "h264"), before.map { it.str("codecName") })
        assertNull(plain.hevc)
        assertEquals(com.allcast.model.VideoCodec.Hevc, offer.hevc!!.videoCodec)
        assertEquals(com.allcast.model.VideoCodec.H264, offer.video!!.videoCodec)
        assertEquals(2, offer.video!!.index)
        // Video only: HEVC at 0, H.264 at 1.
        val silent = CastStreaming.offer(4, 1920, 1080, 60, 10_000_000, audio = false, hevc = com.allcast.cast.VideoMode(1920, 1080, 60))
        assertEquals(listOf("hevc" to 0, "h264" to 1), silent.streams.map { it.codecName to it.index })
    }

    @Test fun theAnswersSendIndexesSayWhichVideoStream() {
        val offer = CastStreaming.offer(3, 3840, 2160, 60, 20_000_000, audio = true, hevc = com.allcast.cast.VideoMode(3840, 2160, 60))
        fun answer(vararg indexes: Int) = CastStreaming.Answer(9, indexes.associateWith { 7L }, null)
        assertEquals("hevc", offer.selectedVideo(answer(0, 1))!!.codecName)
        assertEquals("h264", offer.selectedVideo(answer(0, 2))!!.codecName)
        // A receiver naming both video streams said it takes HEVC: HEVC (if it fails, the H.264-only OFFER follows).
        assertEquals("hevc", offer.selectedVideo(answer(0, 1, 2))!!.codecName)
        assertEquals("hevc", offer.selectedVideo(answer(0, 2, 1))!!.codecName)
        assertNull(offer.selectedVideo(answer(0)))
        // Without HEVC in the OFFER, its H.264 stream.
        val plain = CastStreaming.offer(3, 1920, 1080, 60, 10_000_000, audio = true)
        assertEquals("h264", plain.selectedVideo(answer(0, 1))!!.codecName)
        // The ANSWER's video limits may name their codec.
        val ok = parseJsonObject(
            """{"type":"ANSWER","seqNum":3,"result":"ok","answer":{"udpPort":5,"sendIndexes":[0,1],"ssrcs":[1,2],
               "constraints":{"video":{"codecName":"hevc","maxDimensions":{"width":3840,"height":2160,"frameRate":60}}}}}"""
        )!!
        val a = (CastStreaming.parseAnswer(ok) as CastStreaming.AnswerResult.Accepted).answer
        assertEquals("hevc", a.constraints!!.videoCodecName)
        assertEquals("hevc", offer.selectedVideo(a)!!.codecName)
    }
}
