package com.allcast.protocol.googlecast

import com.allcast.cast.RemoteMedia
import com.allcast.model.MediaType
import java.io.ByteArrayInputStream
import java.io.EOFException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** CASTV2 protobuf framing, and the JSON of the receiver and media namespaces. */
class CastWireTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun encodesTheCastMessageFieldByField() {
        val m = CastMessage("sender-0", "receiver-0", "urn:x", "{}")
        val expected = bytes(0x08, 0x00, 0x12, 0x08) + "sender-0".toByteArray() +
            bytes(0x1a, 0x0a) + "receiver-0".toByteArray() +
            bytes(0x22, 0x05) + "urn:x".toByteArray() +
            bytes(0x28, 0x00, 0x32, 0x02) + "{}".toByteArray()
        assertArrayEquals(expected, m.encode())
        val framed = CastFraming.frame(m)
        assertArrayEquals(bytes(0, 0, 0, expected.size), framed.copyOf(4))
        assertEquals(37, expected.size)
    }

    @Test fun roundTripsStringAndBinaryPayloads() {
        val text = CastMessage("a", "b", Ns.MEDIA, """{"type":"LOAD","é":"ü"}""")
        val bin = CastMessage("c", "*", "urn:x-cast:com.google.cast.tp.deviceauth", payloadBinary = ByteArray(300) { it.toByte() })
        val stream = ByteArrayInputStream(CastFraming.frame(text) + CastFraming.frame(bin))
        val r1 = CastFraming.read(stream)!!
        assertEquals("a", r1.sourceId); assertEquals("b", r1.destinationId); assertEquals(Ns.MEDIA, r1.namespace)
        assertEquals(text.payloadUtf8, r1.payloadUtf8)
        assertEquals(CastMessage.PAYLOAD_STRING, r1.payloadType)
        val r2 = CastFraming.read(stream)!!
        assertEquals(CastMessage.PAYLOAD_BINARY, r2.payloadType)
        assertArrayEquals(bin.payloadBinary, r2.payloadBinary)
        assertNull(r2.payloadUtf8)
        assertNull(CastFraming.read(stream))
    }

    @Test fun skipsUnknownFieldsAndRefusesBrokenMessages() {
        // Fields 8 (continued, varint) and 9 (remaining_length) and an unknown fixed32 are skipped.
        val base = CastMessage("s", "d", "n", "x").encode()
        val withExtras = base + bytes(0x40, 0x01, 0x48, 0x96, 0x01, 0x55, 1, 2, 3, 4)
        assertEquals("x", CastMessage.decode(withExtras).payloadUtf8)
        // No namespace (field 4): refused.
        val noNamespace = bytes(0x08, 0x00, 0x12, 0x01, 's'.code, 0x1a, 0x01, 'd'.code, 0x28, 0x00)
        try { CastMessage.decode(noNamespace); fail() } catch (_: CastWireException) {}
        // Truncated frame.
        val framed = CastFraming.frame(CastMessage("s", "d", "n", "payload"))
        try { CastFraming.read(ByteArrayInputStream(framed.copyOf(framed.size - 2))); fail() } catch (_: EOFException) {}
        // Oversized length prefix.
        try { CastFraming.read(ByteArrayInputStream(bytes(0, 1, 0, 1))); fail() } catch (_: CastWireException) {}
        // A body over 64 KiB is never sent.
        try { CastFraming.frame(CastMessage("s", "d", "n", "x".repeat(70_000))); fail() } catch (_: CastWireException) {}
    }

    @Test fun parsesReceiverStatus() {
        val json = """
            {"requestId":3,"status":{"applications":[{"appId":"E8C28D3C","displayName":"Backdrop","isIdleScreen":true,
             "namespaces":[{"name":"urn:x-cast:com.google.cast.sse"}],"sessionId":"aa","statusText":"","transportId":"aa"},
             {"appId":"CC1AD845","displayName":"Default Media Receiver","isIdleScreen":false,
             "namespaces":[{"name":"urn:x-cast:com.google.cast.media"}],"sessionId":"7E2FF513-CDF6","statusText":"Ready To Cast",
             "transportId":"web-5"}],"isActiveInput":true,"isStandBy":false,
             "volume":{"controlType":"attenuation","level":0.35,"muted":false,"stepInterval":0.05}},"type":"RECEIVER_STATUS"}
        """.trimIndent()
        val st = ReceiverStatus.of(Inbound(CastMessage("receiver-0", "sender-0", Ns.RECEIVER, json), parseJsonObject(json)))!!
        assertEquals(2, st.applications.size)
        val dmr = st.app("cc1ad845")!!
        assertEquals("web-5", dmr.transportId)
        assertEquals("7E2FF513-CDF6", dmr.sessionId)
        assertEquals(listOf(Ns.MEDIA), dmr.namespaces)
        assertEquals(false, st.isStandBy)
        assertEquals(true, st.isActiveInput)
        assertEquals(0.35, st.volumeLevel!!, 1e-9)
        assertEquals("attenuation", st.volumeControl)
        val d = st.toDiscovery()
        assertEquals(false, d.standBy)
        assertTrue(d.appRunning)
        assertEquals("Default Media Receiver", d.appName)
        // Only the idle screen: nothing runs; standby unknown when absent.
        val idle = ReceiverStatus.parse(parseJsonObject("""{"applications":[{"appId":"E8C28D3C","isIdleScreen":true}]}""")!!)
        assertFalse(idle.toDiscovery().appRunning)
        assertNull(idle.toDiscovery().standBy)
    }

    @Test fun parsesMediaStatus() {
        val json = """
            {"type":"MEDIA_STATUS","status":[{"mediaSessionId":1,"playbackRate":1,"playerState":"BUFFERING",
             "currentTime":12.5,"supportedMediaCommands":274447,"volume":{"level":1,"muted":false},
             "media":{"contentId":"http://192.168.1.5:8080/t/media/1.mp4","streamType":"BUFFERED","contentType":"video/mp4",
             "metadata":{"metadataType":0,"title":"Plage"},"duration":63.4}},
             {"mediaSessionId":2,"playerState":"IDLE","idleReason":"FINISHED"}],"requestId":0}
        """.trimIndent()
        val list = MediaStatus.of(Inbound(CastMessage("web-5", "*", Ns.MEDIA, json), parseJsonObject(json)))!!
        assertEquals(2, list.size)
        assertEquals(1L, list[0].mediaSessionId)
        assertEquals("BUFFERING", list[0].playerState)
        assertEquals(12.5, list[0].currentTime!!, 1e-9)
        assertEquals(63.4, list[0].duration!!, 1e-9)
        assertEquals("http://192.168.1.5:8080/t/media/1.mp4", list[0].contentId)
        assertEquals("FINISHED", list[1].idleReason)
        assertNull(list[1].duration)
        // Not a MEDIA_STATUS.
        val other = """{"type":"LOAD_FAILED","requestId":4}"""
        assertNull(MediaStatus.of(Inbound(CastMessage("a", "b", Ns.MEDIA, other), parseJsonObject(other))))
    }

    @Test fun buildsLoadRequests() {
        val video = RemoteMedia(
            url = "http://192.168.1.5:8080/tok/media/42.mp4", mimeType = "video/mp4", type = MediaType.Video,
            title = "Vacances « été »", subtitle = "2 min", artworkUrl = "http://192.168.1.5:8080/tok/art/42.jpg",
            durationMs = 120_500, startMs = 15_250, autoplay = true,
        )
        val json = JsonOut.write(MediaMessages.load(video))
        val back = parseJsonObject(json)!!
        assertEquals("LOAD", back.str("type"))
        assertEquals(true, back.bool("autoplay"))
        assertEquals(15.25, back.num("currentTime")!!, 1e-9)
        val media = back.obj("media")!!
        assertEquals(video.url, media.str("contentId"))
        assertEquals("BUFFERED", media.str("streamType"))
        assertEquals("video/mp4", media.str("contentType"))
        assertEquals(120.5, media.num("duration")!!, 1e-9)
        val meta = media.obj("metadata")!!
        assertEquals(0, meta.int("metadataType"))
        assertEquals("Vacances « été »", meta.str("title"))
        assertEquals("2 min", meta.str("subtitle"))
        assertEquals(video.artworkUrl, meta.objects("images").single().str("url"))

        val song = MediaMessages.load(video.copy(type = MediaType.Audio, mimeType = "audio/mpeg", subtitle = "Artiste"))
        assertEquals(3, (song["media"] as JsonObject).obj("metadata")!!.int("metadataType"))
        assertEquals("Artiste", (song["media"] as JsonObject).obj("metadata")!!.str("artist"))

        val photo = MediaMessages.load(video.copy(type = MediaType.Photo, mimeType = "image/jpeg", durationMs = null, startMs = 0))
        val pm = photo["media"] as JsonObject
        assertEquals(4, pm.obj("metadata")!!.int("metadataType"))
        assertEquals("image/jpeg", pm.str("contentType"))
        assertNull(pm["duration"])
        assertTrue(JsonOut.write(photo).contains("\"currentTime\":0"))
    }

    @Test fun namesWhatTheDefaultMediaReceiverCannotPlay() {
        assertNotNull(MediaMessages.unsupportedReason("image/heic"))
        assertNotNull(MediaMessages.unsupportedReason("video/x-msvideo"))
        assertNotNull(MediaMessages.unsupportedReason("audio/amr"))
        assertNull(MediaMessages.unsupportedReason("video/mp4"))
        assertNull(MediaMessages.unsupportedReason("image/jpeg"))
        assertNull(MediaMessages.unsupportedReason("audio/flac")) // The receiver decides.
    }

    @Test fun writesJson() {
        assertEquals("""{"a":"x\"y\\\n","b":[1,2.5,true,null],"c":{}}""",
            JsonOut.write(linkedMapOf("a" to "x\"y\\\n", "b" to listOf(1, 2.5, true, null), "c" to emptyMap<String, Any>())))
        assertEquals("0.001", JsonOut.write(0.001))
        assertEquals("4294967295", JsonOut.write(4294967295L))
    }
}
