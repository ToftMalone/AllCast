package com.allcast.protocol.dlna

import com.allcast.cast.CastError
import com.allcast.discovery.MiniXml
import com.allcast.discovery.Upnp
import com.allcast.model.MediaType
import com.allcast.stream.MimeTypes
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOAP envelopes and requests byte for byte, DIDL-Lite, DLNA fields, UPnP times, Sink lists, SCPDs, faults. */
class DlnaCodecTest {
    private val av = "urn:schemas-upnp-org:service:AVTransport:1"

    @Test fun seekEnvelopeIsExact() {
        val e = Soap.envelope(av, "Seek", listOf("InstanceID" to "0", "Unit" to "REL_TIME", "Target" to UpnpTime.target(83_400)))
        assertEquals(
            """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """ +
                """s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Seek xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">""" +
                """<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>00:01:23</Target></u:Seek></s:Body></s:Envelope>""",
            e,
        )
    }

    @Test fun sameEnvelopeAsDiscovery() {
        val (action, body) = Upnp.getTransportInfo()
        assertEquals(action, Soap.action(av, "GetTransportInfo"))
        assertEquals(body, Soap.envelope(av, "GetTransportInfo", listOf("InstanceID" to "0")))
    }

    @Test fun setVolumeAndPlayEnvelopes() {
        val rc = "urn:schemas-upnp-org:service:RenderingControl:1"
        assertTrue(
            Soap.envelope(rc, "SetVolume", listOf("InstanceID" to "0", "Channel" to "Master", "DesiredVolume" to "35"))
                .contains("""<u:SetVolume xmlns:u="$rc"><InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>35</DesiredVolume></u:SetVolume>"""),
        )
        assertTrue(Soap.envelope(av, "Play", listOf("InstanceID" to "0", "Speed" to "1")).contains("<u:Play xmlns:u=\"$av\"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play>"))
    }

    @Test fun requestHeadIsExact() {
        val head = UpnpHttp.requestHead("POST", "/upnp/control/AVTransport1", "192.168.1.50:9197", SoapClient.postHeaders(av, "Play"), ByteArray(10))
        assertEquals(
            "POST /upnp/control/AVTransport1 HTTP/1.1\r\n" +
                "HOST: 192.168.1.50:9197\r\n" +
                "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\n" +
                "SOAPACTION: \"urn:schemas-upnp-org:service:AVTransport:1#Play\"\r\n" +
                "CONTENT-LENGTH: 10\r\n" +
                "USER-AGENT: Android UPnP/1.1 Allcast/1.0\r\n" +
                "CONNECTION: close\r\n\r\n",
            head,
        )
    }

    @Test fun didlIsEscapedOnceInsideAndOnceInTheEnvelope() {
        val didl = Didl.item(
            url = "http://192.168.1.23:8080/tok/m/1.mp4?a=1&b=2",
            protocolInfo = protocolInfo("video/mp4", DlnaFeatures.forFile("video/mp4", MediaType.Video)),
            type = MediaType.Video, title = "Tom & Jerry <\"live\">\u0001", sizeBytes = 1234, durationMs = 192_000,
            artworkUrl = "http://192.168.1.23:8080/tok/art/1.jpg",
        )
        assertEquals(
            """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" """ +
                """xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/" xmlns:sec="http://www.sec.co.kr/">""" +
                """<item id="0" parentID="-1" restricted="1"><dc:title>Tom &amp; Jerry &lt;&quot;live&quot;&gt;</dc:title>""" +
                """<upnp:class>object.item.videoItem</upnp:class><upnp:albumArtURI>http://192.168.1.23:8080/tok/art/1.jpg</upnp:albumArtURI>""" +
                """<res protocolInfo="http-get:*:video/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000" """ +
                """size="1234" duration="0:03:12.000" bitrate="6">http://192.168.1.23:8080/tok/m/1.mp4?a=1&amp;b=2</res></item></DIDL-Lite>""",
            didl,
        )
        val env = Soap.envelope(av, "SetAVTransportURI", listOf("InstanceID" to "0", "CurrentURI" to "u", "CurrentURIMetaData" to didl))
        assertTrue(env.contains("<CurrentURIMetaData>&lt;DIDL-Lite xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/&quot;"))
        assertTrue(env.contains("Tom &amp;amp; Jerry"))
        // A renderer's XML reader gets the DIDL back intact, and the DIDL its title.
        val meta = MiniXml.parse(env)!!.descendants().first { it.name == "CurrentURIMetaData" }.text
        assertEquals(didl, meta)
        assertEquals("Tom & Jerry <\"live\">", MiniXml.parse(meta)!!.descendants().first { it.name == "title" }.text)
    }

    @Test fun didlClassesAndMusic() {
        assertEquals("object.item.imageItem.photo", Didl.upnpClass(MediaType.Photo))
        assertEquals("object.item.audioItem.musicTrack", Didl.upnpClass(MediaType.Audio))
        val d = Didl.item("http://h/1.mp3", "x", MediaType.Audio, "Song", artist = "Artist")
        assertTrue(d.contains("<upnp:artist>Artist</upnp:artist>"))
        assertFalse(d.contains("size="))
        assertFalse(d.contains("duration="))
    }

    @Test fun didlResSaysWhatIsKnownOfTheFile() {
        val pi = protocolInfo("video/mp4", DlnaFeatures.forFile("video/mp4", MediaType.Video))
        val d = Didl.item("http://h/1.mp4", pi, MediaType.Video, "V", sizeBytes = 48_000_000, durationMs = 12_000, width = 1080, height = 1920)
        val res = MiniXml.parse(d)!!.descendants().first { it.name == "res" }
        assertEquals("http-get:*:video/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", res.attributes["protocolInfo"])
        assertEquals("48000000", res.attributes["size"])
        assertEquals("0:00:12.000", res.attributes["duration"])
        assertEquals("1080x1920", res.attributes["resolution"])
        // ContentDirectory's bitrate is in bytes per second.
        assertEquals("4000000", res.attributes["bitrate"])
        // A photo: its resolution, no bitrate; nothing unknown is guessed.
        val p = MiniXml.parse(Didl.item("http://h/1.jpg", "x", MediaType.Photo, "P", sizeBytes = 3_000_000, width = 4000, height = 3000))!!
            .descendants().first { it.name == "res" }
        assertEquals("4000x3000", p.attributes["resolution"])
        assertNull(p.attributes["bitrate"])
        val u = Didl.item("http://h/2.mp4", "x", MediaType.Video, "V", sizeBytes = 10, durationMs = 500, width = 0, height = 720)
        assertFalse(u.contains("resolution="))
        assertFalse(u.contains("bitrate="))
    }

    @Test fun movAnd3gpGoAsMp4ToARendererThatListsOnlyMp4() {
        val mp4Only = SinkProtocols.parse("http-get:*:video/mp4:*,http-get:*:image/jpeg:*")
        assertEquals("video/mp4", mp4Only.accepted("video/quicktime"))
        assertEquals("video/mp4", mp4Only.accepted("video/3gpp"))
        assertEquals("video/quicktime", SinkProtocols.parse("http-get:*:video/quicktime:*,http-get:*:video/mp4:*").accepted("video/quicktime"))
        assertEquals("video/mov", SinkProtocols.parse("http-get:*:video/mov:*,http-get:*:video/mp4:*").accepted("video/quicktime"))
    }

    @Test fun everySinkSpellingKeepsAFileExtension() {
        // The published name's extension follows the renderer's spelling (players that pick by extension).
        val core = listOf(
            "audio/mp4", "audio/mpeg", "audio/flac", "audio/wav", "audio/ogg", "video/x-matroska", "video/quicktime",
            "video/3gpp", "video/mp4", "video/mp2t", "image/jpeg",
        )
        for (mime in core) for (alias in SinkProtocols.aliases(mime)) {
            assertTrue("$alias gave .bin", MimeTypes.extension(alias) != "bin")
        }
        assertEquals("flac", MimeTypes.extension("audio/x-flac"))
        assertEquals("jpg", MimeTypes.extension("image/jpg"))
        assertEquals("m4a", MimeTypes.extension("audio/x-m4a"))
        assertEquals("mkv", MimeTypes.extension("video/x-mkv"))
        assertEquals("mp4", MimeTypes.extension("video/mpeg4"))
        assertEquals("mov", MimeTypes.extension("video/mov"))
    }

    @Test fun dlnaFields() {
        assertEquals("01700000000000000000000000000000", DlnaFeatures.AV_FLAGS)
        assertEquals("00f00000000000000000000000000000", DlnaFeatures.IMAGE_FLAGS)
        assertEquals("DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000", DlnaFeatures.forFile("image/jpeg", MediaType.Photo))
        assertEquals("DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", DlnaFeatures.forFile("audio/mpeg", MediaType.Audio))
        assertEquals("DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000", DlnaFeatures.LIVE)
        assertEquals("Interactive", DlnaFeatures.transferMode(MediaType.Photo))
        assertEquals("Streaming", DlnaFeatures.transferMode(MediaType.Audio))
    }

    @Test fun upnpTimes() {
        assertEquals(83_000L, UpnpTime.parse("0:01:23.000"))
        assertEquals(83_000L, UpnpTime.parse("00:01:23"))
        assertEquals(3_723_500L, UpnpTime.parse("1:02:03.5"))
        assertEquals(3_723_250L, UpnpTime.parse("01:02:03.1/4"))
        assertEquals(83_000L, UpnpTime.parse("01:23"))
        assertNull(UpnpTime.parse("NOT_IMPLEMENTED"))
        assertNull(UpnpTime.parse(""))
        assertNull(UpnpTime.parse(null))
        assertNull(UpnpTime.parse("abc"))
        assertNull(UpnpTime.parse("0:99:00"))
        assertEquals("00:00:00", UpnpTime.target(-5))
        assertEquals("01:02:03", UpnpTime.target(3_723_999))
        assertEquals("1:02:03.999", UpnpTime.duration(3_723_999))
    }

    @Test fun positionInfoResponse() {
        val xml = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>""" +
            """<u:GetPositionInfoResponse xmlns:u="$av"><Track>1</Track><TrackDuration>0:01:40.000</TrackDuration>""" +
            """<TrackMetaData>&lt;DIDL-Lite&gt;&lt;/DIDL-Lite&gt;</TrackMetaData><TrackURI>http://192.168.1.2/a.mp4</TrackURI>""" +
            """<RelTime>0:01:23.000</RelTime><AbsTime>NOT_IMPLEMENTED</AbsTime><RelCount>2147483647</RelCount><AbsCount>2147483647</AbsCount>""" +
            """</u:GetPositionInfoResponse></s:Body></s:Envelope>"""
        val out = Soap.parseResponse(xml, "GetPositionInfo")!!
        assertEquals("0:01:23.000", out["RelTime"])
        assertEquals("<DIDL-Lite></DIDL-Lite>", out["TrackMetaData"])
        assertEquals(100_000L, UpnpTime.parse(out["TrackDuration"]))
        assertNull(UpnpTime.parse(out["AbsTime"]))
        assertNull(Soap.parseResponse(xml, "GetTransportInfo"))
    }

    @Test fun faultsAndTheirMeaning() {
        val fault = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault>""" +
            """<faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0">""" +
            """<errorCode>714</errorCode><errorDescription>Illegal MIME-type</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"""
        val e = Soap.parseFault(fault)!!
        assertEquals(714, e.code)
        assertEquals("Illegal MIME-type", e.description)
        assertNull(Soap.parseFault("<a/>"))
        fun kind(code: Int) = UpnpError(code, null).toCastError()::class
        assertEquals(CastError.MediaNotSupported::class, kind(714))
        assertEquals(CastError.MediaNotSupported::class, kind(704))
        assertEquals(CastError.MediaNotSupported::class, kind(703))
        assertEquals(CastError.NotSupported::class, kind(401))
        assertEquals(CastError.NotSupported::class, kind(602))
        assertEquals(CastError.NotSupported::class, kind(701))
        assertEquals(CastError.NotSupported::class, kind(710))
        assertEquals(CastError.Refused::class, kind(705))
        assertEquals(CastError.Refused::class, kind(715))
        assertEquals(CastError.LinkLost::class, kind(718))
        assertEquals(CastError.Failed::class, kind(702))
        assertEquals(CastError.Failed::class, kind(716))
        assertEquals(CastError.Failed::class, kind(501))
    }

    @Test fun sinkListsFilterFormats() {
        val samsung = SinkProtocols.parse(
            "http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG,http-get:*:video/mp4:*,http-get:*:audio/x-m4a:*," +
                "http-get:*:video/mpeg:DLNA.ORG_PN=AVC_TS_HD_50_AC3_ISO,http-get:*:audio/mpeg:DLNA.ORG_PN=MP3,rtsp-rtp-udp:*:video/H264:*",
        )
        assertFalse(samsung.isOpen)
        assertEquals("image/jpeg", samsung.accepted("image/jpeg"))
        assertEquals("image/jpeg", samsung.accepted("IMAGE/JPEG"))
        assertEquals("audio/x-m4a", samsung.accepted("audio/mp4"))
        assertNull(samsung.accepted("image/png"))
        assertNull(samsung.accepted("video/x-matroska"))
        assertNull(samsung.accepted("video/H264"))
        assertEquals("video/mpeg", samsung.firstAccepted(DlnaConnection.LIVE_MIMES))
        assertEquals(setOf(MediaType.Photo, MediaType.Video, MediaType.Audio), DlnaConnection.mediaTypes(samsung))

        val ts = SinkProtocols.parse("http-get:*:video/mp2t:*")
        assertEquals("video/mp2t", ts.firstAccepted(DlnaConnection.LIVE_MIMES))
        val audioOnly = SinkProtocols.parse("http-get:*:audio/mpeg:*,http-get:*:audio/flac:*")
        assertNull(audioOnly.firstAccepted(DlnaConnection.LIVE_MIMES))
        assertEquals(setOf(MediaType.Audio), DlnaConnection.mediaTypes(audioOnly))
        assertEquals("audio/x-flac", SinkProtocols.parse("http-get:*:audio/x-flac:*").accepted("audio/flac"))

        // Wildcards and empty lists rule nothing out.
        assertEquals("image/png", SinkProtocols.parse("http-get:*:*:*").accepted("image/png"))
        assertEquals("image/png", SinkProtocols.parse("http-get:*:image/*:*").accepted("image/png"))
        assertNull(SinkProtocols.parse("http-get:*:image/*:*").accepted("video/mp4"))
        assertTrue(SinkProtocols.parse("").isOpen)
        // An escaped comma stays inside its entry.
        val esc = SinkProtocols.parse("http-get:*:video/mp4:DLNA.ORG_PN=A\\,B,http-get:*:audio/mpeg:*")
        assertEquals(2, esc.entries.size)
        assertEquals("DLNA.ORG_PN=A,B", esc.entries[0].additionalInfo)
    }

    @Test fun serviceDescriptions() {
        val scpd = """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><actionList>""" +
            """<action><name>Play</name></action><action><name>Seek</name></action><action><name>Stop</name></action></actionList>""" +
            """<serviceStateTable><stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType>""" +
            """<allowedValueList><allowedValue>ABS_TIME</allowedValue><allowedValue>TRACK_NR</allowedValue></allowedValueList></stateVariable>""" +
            """<stateVariable><name>Volume</name><dataType>ui2</dataType><allowedValueRange><minimum>0</minimum><maximum>60</maximum><step>1</step></allowedValueRange></stateVariable>""" +
            """</serviceStateTable></scpd>"""
        val info = ServiceInfo.parse(scpd)!!
        assertTrue(info.has("Play"))
        assertFalse(info.has("Pause"))
        assertEquals(listOf("ABS_TIME", "TRACK_NR"), info.allowedValues["A_ARG_TYPE_SeekMode"])
        assertEquals(0L..60L, info.ranges["Volume"])
        assertTrue(ServiceInfo.Unknown.has("Pause"))
        assertNull(ServiceInfo.parse("<root/>"))
    }

    /** The raw client: what goes on the wire, a chunked answer, and the M-POST retry after a 405. */
    @Test fun soapClientOnTheWire() {
        val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val requests = CopyOnWriteArrayList<String>()
        thread(isDaemon = true) {
            repeat(2) { i ->
                server.accept().use { s ->
                    val input = BufferedInputStream(s.getInputStream())
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    val len = Regex("CONTENT-LENGTH: (\\d+)").find(head)!!.groupValues[1].toInt()
                    val body = ByteArray(len).also { var n = 0; while (n < len) n += input.read(it, n, len - n) }
                    requests += head.toString() + String(body)
                    val out = s.getOutputStream()
                    if (i == 0) {
                        out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    } else {
                        val xml = """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:GetVolumeResponse xmlns:u="x"><CurrentVolume>17</CurrentVolume></u:GetVolumeResponse></s:Body></s:Envelope>"""
                        val chunked = ByteArrayOutputStream()
                        xml.chunked(40).forEach { c -> chunked.write("${Integer.toHexString(c.length)}\r\n$c\r\n".toByteArray()) }
                        chunked.write("0\r\n\r\n".toByteArray())
                        out.write("HTTP/1.1 200 OK\r\nCONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                        out.write(chunked.toByteArray())
                    }
                    out.flush()
                }
            }
        }
        val rc = "urn:schemas-upnp-org:service:RenderingControl:1"
        val url = "http://127.0.0.1:${server.localPort}/upnp/control/RenderingControl1"
        val outcome = SoapClient(UpnpHttp()).callBlocking(url, rc, "GetVolume", listOf("InstanceID" to "0", "Channel" to "Master"))
        server.close()
        assertEquals(SoapOutcome.Ok(mapOf("CurrentVolume" to "17")), outcome)
        val body = Soap.envelope(rc, "GetVolume", listOf("InstanceID" to "0", "Channel" to "Master"))
        assertEquals(
            "POST /upnp/control/RenderingControl1 HTTP/1.1\r\nHOST: 127.0.0.1:${server.localPort}\r\n" +
                "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nSOAPACTION: \"$rc#GetVolume\"\r\n" +
                "CONTENT-LENGTH: ${body.length}\r\nUSER-AGENT: Android UPnP/1.1 Allcast/1.0\r\nCONNECTION: close\r\n\r\n" + body,
            requests[0],
        )
        assertTrue(requests[1].startsWith("M-POST /upnp/control/RenderingControl1 HTTP/1.1\r\n"))
        assertTrue(requests[1].contains("MAN: \"http://schemas.xmlsoap.org/soap/envelope/\"; ns=01\r\n01-SOAPACTION: \"$rc#GetVolume\"\r\n"))
    }

    @Test fun nothingLeavesTheLan() {
        val r = SoapClient(UpnpHttp()).callBlocking("http://8.8.8.8/ctl", av, "Play", emptyList())
        assertTrue(r is SoapOutcome.Failed && r.error is CastError.Unreachable)
        val named = SoapClient(UpnpHttp()).callBlocking("http://tv.local/ctl", av, "Play", emptyList())
        assertTrue(named is SoapOutcome.Failed)
    }

    /** A GStreamer renderer's long Sink, through the journal: no line is cut, every entry and the DLNA fields are there. */
    @Test fun aLongSinkGoesWholeThroughTheJournal() {
        val mimes = listOf(
            "video/mpeg", "video/mp4", "video/x-matroska", "video/webm", "video/quicktime", "video/x-msvideo", "video/x-ms-wmv",
            "video/x-flv", "video/3gpp", "video/vnd.dlna.mpeg-tts", "audio/mpeg", "audio/mp4", "audio/x-ms-wma", "audio/wav",
            "audio/L16", "audio/flac", "audio/ogg", "image/jpeg", "image/png", "image/gif",
        )
        val csv = (mimes.map { "http-get:*:$it:DLNA.ORG_PN=X_${it.substringAfter('/').uppercase()};DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000" } +
            mimes.map { "rtsp-rtp-udp:*:$it:*" }).joinToString(",")
        val sink = SinkProtocols.parse(csv)
        assertEquals(40, sink.entries.size)
        val journal = com.allcast.cast.CastJournal()
        DlnaProtocol.sinkJournal(com.allcast.cast.CastResult.Ok(sink)).forEach {
            journal.record("TV", com.allcast.model.Protocol.Dlna, null, com.allcast.cast.CastJournal.Step.Connect, com.allcast.cast.CastJournal.Outcome.Ok, detail = it)
        }
        val details = journal.entries.value.reversed().map { it.detail!! }
        assertTrue(details.toString(), details.all { it.length <= com.allcast.cast.CastJournal.MAX_DETAIL })
        val n = details.size - 3
        assertTrue(n > 1)
        assertEquals("renderer's Sink (GetProtocolInfo), 40 entries (http-get ×20, rtsp-rtp-udp ×20), in $n lines", details[0])
        assertTrue(details[1], details[1].startsWith("Allcast sends, live screen: ${DlnaFeatures.LIVE} with "))
        assertTrue(details[2], details[2].startsWith("Allcast sends, files: ") && details[2].endsWith("photos: ${DlnaFeatures.forFile("image/jpeg", MediaType.Photo)}"))
        val pieces = details.drop(3).mapIndexed { i, d -> assertTrue(d, d.startsWith("Sink ${i + 1}/$n: ")); d.substringAfter(": ") }
        assertEquals(csv, pieces.joinToString(","))
    }
}
