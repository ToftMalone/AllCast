package com.allcast.protocol.dlna

import com.allcast.discovery.MiniXml
import com.allcast.discovery.Upnp
import com.allcast.stream.HttpExchange
import com.allcast.stream.HttpLease
import com.allcast.stream.HttpResource
import com.allcast.stream.HttpServer
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A tiny MediaRenderer on loopback, answering SOAP like a TV: a description, SCPDs, AVTransport, RenderingControl and
 * ConnectionManager. On Play it fetches the URI the way a Samsung does (HEAD, then GET with `getcontentFeatures`), and
 * keeps reading a live stream until Stop. Its knobs make it refuse formats, never fetch, or vanish.
 */
class FakeRenderer(
    var sink: String = "http-get:*:image/jpeg:*,http-get:*:video/mp4:*,http-get:*:audio/x-m4a:*,http-get:*:audio/mpeg:*,http-get:*:video/mpeg:*",
    private val withPause: Boolean = true,
    private val seekModes: List<String> = listOf("REL_TIME", "TRACK_NR"),
) {
    class Call(val action: String, val args: Map<String, String>, val soapAction: String?, val contentType: String?)

    class Fetch(val method: String, val status: Int, val headers: Map<String, String>, val bytes: Long, val firstBytes: ByteArray)

    val server = HttpServer(InetAddress.getLoopbackAddress())
    private val lease: HttpLease
    val calls = CopyOnWriteArrayList<Call>()
    val fetches = CopyOnWriteArrayList<Fetch>()

    @Volatile var state = "NO_MEDIA_PRESENT"
    @Volatile var status = "OK"
    @Volatile var uri: String? = null
    @Volatile var metadata: String? = null
    @Volatile var positionMs = 0L
    @Volatile var durationMs = 100_000L
    @Volatile var volume = 20
    @Volatile var muted = true

    /** Answers 714 unless the 4th field of the protocolInfo is `*`. */
    @Volatile var refuseDlnaFields = false
    /** Never fetches what it is told to play (stays TRANSITIONING). */
    @Volatile var fetchOnPlay = true
    /** Goes STOPPED right after Play without playing (a file it cannot read). */
    @Volatile var failToPlay = false
    /** Says PLAYING once it has read a little (false: reads on but stays TRANSITIONING, a TV stuck on a spinner). */
    @Volatile var livePlays = true
    /** Moves its RelTime while it plays (many TVs leave it at 0:00:00 for a stream without a length). */
    @Volatile var liveAdvances = false
    /** How long it reads before it says PLAYING (a GStreamer playbin3 TV: ~7 s), from its first byte. */
    @Volatile var livePrerollMs = 0L
    /** Its RelTime stops moving while PLAYING (a rebuffer that the TV does not report). */
    @Volatile var liveFrozen = false
    @Volatile var liveReading = false
    @Volatile private var reader: Thread? = null
    @Volatile private var readerSocket: Socket? = null

    init {
        check(server.start())
        lease = server.lease()
        lease.publish("desc.xml", xml { description() })
        lease.publish("avt.xml", xml { scpdAv() })
        lease.publish("rc.xml", xml { SCPD_RC })
        lease.publish("ctl/avt", HttpResource { control(it, AV) })
        lease.publish("ctl/rc", HttpResource { control(it, RC) })
        lease.publish("ctl/cm", HttpResource { control(it, CM) })
    }

    val location: String get() = lease.url("desc.xml")

    /** The endpoint attributes discovery would give (Upnp.toSighting of this description). */
    fun attributes(): Map<String, String> {
        val d = Upnp.parseDescription(description(), location)!!
        return Upnp.toSighting(d, d.renderers.first()).attributes
    }

    fun close() {
        stopReading()
        server.close()
    }

    fun actions(): List<String> = calls.map { it.action }

    private fun xml(body: () -> String) = HttpResource { x -> x.send(200, mapOf("Content-Type" to "text/xml; charset=\"utf-8\""), body().toByteArray()) }

    private fun description() = """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion>
        <device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType><friendlyName>[TV] Samsung Q60</friendlyName>
        <manufacturer>Samsung Electronics</manufacturer><modelName>QE55Q60</modelName><UDN>uuid:fake-renderer</UDN>
        <serviceList>
        <service><serviceType>$RC</serviceType><serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId><controlURL>ctl/rc</controlURL><eventSubURL>evt/rc</eventSubURL><SCPDURL>rc.xml</SCPDURL></service>
        <service><serviceType>$CM</serviceType><serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId><controlURL>ctl/cm</controlURL><eventSubURL>evt/cm</eventSubURL><SCPDURL>cm.xml</SCPDURL></service>
        <service><serviceType>$AV</serviceType><serviceId>urn:upnp-org:serviceId:AVTransport</serviceId><controlURL>ctl/avt</controlURL><eventSubURL>evt/avt</eventSubURL><SCPDURL>avt.xml</SCPDURL></service>
        </serviceList></device></root>"""

    private fun scpdAv(): String {
        val actions = listOfNotNull(
            "SetAVTransportURI", "Play", "Stop", "Seek", "GetPositionInfo", "GetTransportInfo", "GetMediaInfo",
            "Pause".takeIf { withPause },
        )
        return """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><actionList>""" +
            actions.joinToString("") { "<action><name>$it</name></action>" } +
            """</actionList><serviceStateTable><stateVariable><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType><allowedValueList>""" +
            seekModes.joinToString("") { "<allowedValue>$it</allowedValue>" } +
            """</allowedValueList></stateVariable></serviceStateTable></scpd>"""
    }

    private fun control(x: HttpExchange, service: String) {
        val body = String(x.readBody() ?: ByteArray(0))
        val action = MiniXml.parse(body)?.descendants()?.firstOrNull { it.name == "Body" }?.children?.firstOrNull()
        if (action == null) { x.send(400); return }
        val args = action.children.associate { it.name to it.text }
        calls += Call(action.name, args, x.request.header("soapaction"), x.request.header("content-type"))
        val out: List<Pair<String, String>>? = when (action.name) {
            "SetAVTransportURI" -> {
                val meta = args["CurrentURIMetaData"].orEmpty()
                val info = MiniXml.parse(meta)?.descendants()?.firstOrNull { it.name == "res" }?.attributes?.get("protocolInfo").orEmpty()
                if (refuseDlnaFields && !info.endsWith(":*")) return fault(x, 714, "Illegal MIME-type")
                uri = args["CurrentURI"]; metadata = meta; positionMs = 0
                stopReading()
                state = "STOPPED"
                emptyList()
            }
            "Play" -> {
                if (uri == null) return fault(x, 701, "Transition not available")
                state = "TRANSITIONING"
                if (failToPlay) state = "STOPPED" else if (fetchOnPlay) fetch(uri!!)
                emptyList()
            }
            "Pause" -> if (!withPause) return fault(x, 401, "Invalid Action") else { state = "PAUSED_PLAYBACK"; emptyList() }
            "Stop" -> { state = "STOPPED"; stopReading(); emptyList() }
            "Seek" -> {
                if (args["Unit"] !in seekModes) return fault(x, 710, "Seek mode not supported")
                positionMs = UpnpTime.parse(args["Target"]) ?: return fault(x, 711, "Illegal seek target")
                emptyList()
            }
            "GetTransportInfo" -> listOf("CurrentTransportState" to state, "CurrentTransportStatus" to status, "CurrentSpeed" to "1")
            "GetPositionInfo" -> listOf(
                "Track" to "1", "TrackDuration" to UpnpTime.duration(durationMs), "TrackMetaData" to (metadata ?: ""),
                "TrackURI" to (uri ?: ""), "RelTime" to UpnpTime.duration(positionMs), "AbsTime" to "NOT_IMPLEMENTED",
                "RelCount" to "2147483647", "AbsCount" to "2147483647",
            )
            "GetMediaInfo" -> listOf("NrTracks" to "1", "MediaDuration" to UpnpTime.duration(durationMs), "CurrentURI" to (uri ?: ""), "CurrentURIMetaData" to (metadata ?: ""))
            "GetVolume" -> listOf("CurrentVolume" to volume.toString())
            "SetVolume" -> { volume = args["DesiredVolume"]!!.toInt(); emptyList() }
            "GetMute" -> listOf("CurrentMute" to if (muted) "1" else "0")
            "SetMute" -> { muted = args["DesiredMute"] == "1"; emptyList() }
            "GetProtocolInfo" -> listOf("Source" to "", "Sink" to sink)
            else -> null
        }
        if (out == null) return fault(x, 401, "Invalid Action")
        val xml = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""" +
            """<u:${action.name}Response xmlns:u="$service">""" +
            out.joinToString("") { (k, v) -> "<$k>${Xml.escape(v)}</$k>" } +
            """</u:${action.name}Response></s:Body></s:Envelope>"""
        x.send(200, mapOf("Content-Type" to "text/xml; charset=\"utf-8\""), xml.toByteArray())
    }

    private fun fault(x: HttpExchange, code: Int, text: String) {
        val xml = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring>""" +
            """<detail><UPnPError xmlns="urn:schemas-upnp-org:control-1-0"><errorCode>$code</errorCode><errorDescription>$text</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>"""
        x.send(500, mapOf("Content-Type" to "text/xml; charset=\"utf-8\""), xml.toByteArray())
    }

    /** Like a Samsung: a HEAD probe, then the GET; PLAYING once bytes arrive. A live body is read until Stop. */
    private fun fetch(url: String) {
        stopReading()
        reader = thread(isDaemon = true, name = "fake-renderer-fetch") {
            runCatching { request("HEAD", url) { _, _ -> } }
            runCatching {
                request("GET", url) { input, onFirst ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    val first = java.io.ByteArrayOutputStream()
                    var playingAt = 0L
                    var firstAt = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (firstAt == 0L) firstAt = System.nanoTime()
                        if (first.size() < 4096) first.write(buf, 0, minOf(n, 4096 - first.size()))
                        total += n
                        val prerolled = System.nanoTime() - firstAt >= livePrerollMs * 1_000_000
                        if (total >= 188 * 20 && state == "TRANSITIONING" && livePlays && prerolled) {
                            liveReading = true; state = "PLAYING"; playingAt = System.nanoTime()
                        }
                        if (liveAdvances && state == "PLAYING" && !liveFrozen) positionMs = (System.nanoTime() - playingAt) / 1_000_000
                        onFirst(total, first.toByteArray())
                    }
                    if (total > 0 && state == "TRANSITIONING" && livePlays) state = "PLAYING"
                }
            }
            liveReading = false
        }
    }

    private fun request(method: String, url: String, body: (InputStream, (Long, ByteArray) -> Unit) -> Unit) {
        val u = URI(url)
        val s = Socket(u.host, u.port)
        readerSocket = s
        s.use {
            s.getOutputStream().write(
                ("$method ${u.rawPath} HTTP/1.1\r\nHost: ${u.host}:${u.port}\r\ngetcontentFeatures.dlna.org: 1\r\n" +
                    "transferMode.dlna.org: Streaming\r\nUser-Agent: SEC_HHP_[TV] Samsung Q60/1.0 DLNADOC/1.50\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            val input = BufferedInputStream(s.getInputStream())
            val status = line(input).split(' ')[1].toInt()
            val headers = HashMap<String, String>()
            while (true) {
                val l = line(input)
                if (l.isEmpty()) break
                headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
            }
            val fetch = Fetch(method, status, headers, 0, ByteArray(0))
            fetches += fetch
            if (method == "HEAD") return
            var last = fetch
            body(input) { n, first ->
                val f = Fetch(method, status, headers, n, first)
                fetches[fetches.indexOf(last)] = f
                last = f
            }
        }
    }

    private fun line(i: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0 || c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
        }
    }

    fun stopReading() {
        runCatching { readerSocket?.close() }
        reader?.join(2000)
        reader = null
        liveReading = false
    }

    companion object {
        const val AV = "urn:schemas-upnp-org:service:AVTransport:1"
        const val RC = "urn:schemas-upnp-org:service:RenderingControl:1"
        const val CM = "urn:schemas-upnp-org:service:ConnectionManager:1"

        private const val SCPD_RC = """<?xml version="1.0"?><scpd xmlns="urn:schemas-upnp-org:service-1-0"><actionList>
            <action><name>GetVolume</name></action><action><name>SetVolume</name></action><action><name>GetMute</name></action><action><name>SetMute</name></action>
            <action><name>ListPresets</name></action><action><name>SelectPreset</name></action></actionList><serviceStateTable>
            <stateVariable><name>Volume</name><dataType>ui2</dataType><allowedValueRange><minimum>0</minimum><maximum>40</maximum><step>1</step></allowedValueRange></stateVariable>
            </serviceStateTable></scpd>"""
    }
}
