package com.allcast.discovery

import java.io.ByteArrayOutputStream

/** Writes a packet byte by byte, the way a capture reads: lengths, labels, pointers, all by hand. */
class Packet {
    private val out = ByteArrayOutputStream()

    /** Offset of the next byte (for compression pointers). */
    val at: Int get() = out.size()

    fun u8(vararg v: Int) = apply { v.forEach { out.write(it and 0xFF) } }
    fun u16(v: Int) = u8(v shr 8, v)
    fun u32(v: Long) = apply { u16((v shr 16).toInt()); u16(v.toInt()) }
    fun raw(b: ByteArray) = apply { out.write(b) }
    fun label(s: String) = apply { val b = s.toByteArray(Charsets.UTF_8); u8(b.size); raw(b) }
    fun labels(vararg s: String) = apply { s.forEach { label(it) } }
    fun end() = u8(0)
    fun ptr(offset: Int) = u16(0xC000 or offset)

    /** Header: id, flags, then the four counts. */
    fun header(id: Int, flags: Int, qd: Int, an: Int, ns: Int, ar: Int) = apply { u16(id); u16(flags); u16(qd); u16(an); u16(ns); u16(ar) }

    /** TYPE CLASS TTL RDLENGTH RDATA, after the record's name. */
    fun rr(type: Int, cls: Int, ttl: Long, rdata: ByteArray) = apply { u16(type); u16(cls); u32(ttl); u16(rdata.size); raw(rdata) }

    fun bytes(): ByteArray = out.toByteArray()
}

fun rdata(block: Packet.() -> Unit): ByteArray = Packet().apply(block).bytes()

/** TXT RDATA from strings, each prefixed by its length. */
fun txt(vararg strings: String): ByteArray = rdata { strings.forEach { label(it) } }

/** A clock the tests move by hand. */
class FakeClock(var now: Long = 1_000_000) {
    val fn: () -> Long = { now }
    fun advance(ms: Long) { now += ms }
}

/** Records for one service instance as a responder would send them, for building messages with the encoder. */
fun serviceRecords(
    type: DnsName,
    instance: String,
    host: String,
    port: Int,
    address: String,
    txt: TxtRecord,
    ttl: Long = 4500,
    hostTtl: Long = 120,
): List<DnsRecord> {
    val inst = type.child(instance)
    val target = DnsName(listOf(host, "local"))
    return listOf(
        DnsRecord.Ptr(type, ttl, false, inst),
        DnsRecord.Srv(inst, hostTtl, true, 0, 0, port, target),
        DnsRecord.Txt(inst, ttl, true, txt),
        DnsRecord.A(target, hostTtl, true, address),
    )
}

fun response(records: List<DnsRecord>, id: Int = 0): ByteArray =
    DnsCodec.encode(DnsMessage(id, DnsCodec.FLAGS_RESPONSE, answers = records.take(1), additionals = records.drop(1)))

object Samples {
    /** Samsung QN90C REST answer (discovery.md §4.1, openHAB forum capture), all values strings. */
    const val SAMSUNG_ON = """{
  "device": {
    "FrameTVSupport": "false", "GamePadSupport": "true", "ImeSyncedSupport": "true",
    "Language": "en_US", "OS": "Tizen", "PowerState": "on", "TokenAuthSupport": "true",
    "VoiceSupport": "true", "WallScreenRatio": "-1", "WallService": "false",
    "countryCode": "CA", "description": "Samsung DTV RCR", "developerIP": "0.0.0.0", "developerMode": "0",
    "duid": "uuid:5e2a4a6b-3b6c-4f0e-9a1f-2a8a0b1c2d3e", "firmwareVersion": "Unknown",
    "id": "uuid:5e2a4a6b-3b6c-4f0e-9a1f-2a8a0b1c2d3e", "ip": "192.168.1.93",
    "model": "23_PONTUSM_QTV", "modelName": "QN50QN90CAFXZC", "name": "[TV] Samsung QN90CA 50",
    "networkType": "wireless", "resolution": "3840x2160", "smartHubAgreement": "true",
    "ssid": "a0:40:a0:7d:e0:26", "type": "Samsung SmartTV", "udn": "uuid:5e2a4a6b-3b6c-4f0e-9a1f-2a8a0b1c2d3e",
    "wifiMac": "bc:45:5b:ae:0a:4c"
  },
  "id": "uuid:5e2a4a6b-3b6c-4f0e-9a1f-2a8a0b1c2d3e",
  "isSupport": "{\"DMP_DRM_PLAYREADY\":\"false\",\"DMP_available\":\"true\",\"remote_available\":\"true\"}",
  "name": "[TV] Samsung QN90CA 50", "remote": "1.0", "type": "Samsung SmartTV",
  "uri": "http://192.168.1.93:8001/api/v2/", "version": "2.0.25"
}"""

    /** A 2017 model: no PowerState. */
    const val SAMSUNG_NO_POWER = """{"device":{"OS":"Tizen","modelName":"UE55MU6100","name":"[TV] Salon","type":"Samsung SmartTV",
        "wifiMac":"BC-45-5B-AE-0A-4C","ip":"192.168.1.93","networkType":"wired"},"name":"[TV] Salon","type":"Samsung SmartTV"}"""

    /** Samsung renderer description (port 9197, `/dmr`): relative URLs without a leading slash, no URLBase. */
    const val SAMSUNG_DMR = """<?xml version="1.0"?>
<root xmlns='urn:schemas-upnp-org:device-1-0' xmlns:sec='http://www.sec.co.kr/dlna' xmlns:dlna='urn:schemas-dlna-org:device-1-0'>
 <specVersion><major>1</major><minor>0</minor></specVersion>
 <device>
  <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
  <pnpx:X_compatibleId xmlns:pnpx="http://schemas.microsoft.com/windows/pnpx/2005/11">MS_DigitalMediaDeviceClass_DMR_V001</pnpx:X_compatibleId>
  <dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>
  <friendlyName>[TV] Samsung QN90CA 50</friendlyName>
  <manufacturer>Samsung Electronics</manufacturer>
  <manufacturerURL>http://www.samsung.com/sec</manufacturerURL>
  <modelDescription>Samsung TV DMR</modelDescription>
  <modelName>QN50QN90CA</modelName>
  <modelNumber>AllShare1.0</modelNumber>
  <UDN>uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0</UDN>
  <sec:ProductCap>Y2023,WebURIPlayable,NavigateInPause,ScreenMirroringP2PMAC=be:45:5b:ae:0a:4c</sec:ProductCap>
  <serviceList>
   <service>
    <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
    <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
    <controlURL>RenderingControl/control</controlURL>
    <eventSubURL>RenderingControl/event</eventSubURL>
    <SCPDURL>RenderingControl/desc.xml</SCPDURL>
   </service>
   <service>
    <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
    <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
    <controlURL>ConnectionManager/control</controlURL>
    <eventSubURL>ConnectionManager/event</eventSubURL>
    <SCPDURL>ConnectionManager/desc.xml</SCPDURL>
   </service>
   <service>
    <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
    <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
    <controlURL>AVTransport/control</controlURL>
    <eventSubURL>AVTransport/event</eventSubURL>
    <SCPDURL>AVTransport/desc.xml</SCPDURL>
   </service>
  </serviceList>
 </device>
</root>"""

    /** A Freebox-Player-like root device embedding its renderer, with a URLBase and absolute paths. */
    const val FREEBOX_PLAYER = """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <URLBase>http://192.168.1.20:54243/</URLBase>
  <device>
    <deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>
    <friendlyName>Freebox Player</friendlyName>
    <manufacturer>Freebox SAS</manufacturer>
    <modelName>Freebox Player POP</modelName>
    <UDN>uuid:6a7b8c9d-0000-1111-2222-334455667788</UDN>
    <deviceList>
      <device>
        <deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>
        <friendlyName>Freebox Player</friendlyName>
        <manufacturer>Freebox SAS</manufacturer>
        <modelName>Freebox Player POP</modelName>
        <UDN>uuid:6a7b8c9d-0000-1111-2222-aabbccddeeff</UDN>
        <serviceList>
          <service>
            <serviceType>urn:schemas-upnp-org:service:AVTransport:1</serviceType>
            <serviceId>urn:upnp-org:serviceId:AVTransport</serviceId>
            <SCPDURL>/AVTransport/scpd.xml</SCPDURL>
            <controlURL>/AVTransport/control</controlURL>
            <eventSubURL>/AVTransport/event</eventSubURL>
          </service>
          <service>
            <serviceType>urn:schemas-upnp-org:service:RenderingControl:1</serviceType>
            <serviceId>urn:upnp-org:serviceId:RenderingControl</serviceId>
            <SCPDURL>/RenderingControl/scpd.xml</SCPDURL>
            <controlURL>http://192.168.1.20:54243/RenderingControl/control</controlURL>
            <eventSubURL>/RenderingControl/event</eventSubURL>
          </service>
        </serviceList>
      </device>
    </deviceList>
  </device>
</root>"""

    /** The gateway's media server (Freebox Server): a MediaServer, never a renderer. */
    const val FREEBOX_SERVER = """<?xml version="1.0"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
    <friendlyName>Freebox Server</friendlyName>
    <manufacturer>Freebox SAS</manufacturer>
    <UDN>uuid:00000000-1111-2222-3333-444455556666</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
        <controlURL>/cd/control</controlURL>
      </service>
    </serviceList>
  </device>
</root>"""

    fun transportInfo(state: String) = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body><u:GetTransportInfoResponse xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
<CurrentTransportState>$state</CurrentTransportState><CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>
</u:GetTransportInfoResponse></s:Body></s:Envelope>"""

    fun ssdpResponse(location: String, usn: String, st: String = Ssdp.ST_MEDIA_RENDERER, server: String = "Linux/4.9 UPnP/1.0 Samsung/1.0") =
        "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=1800\r\nDATE: Fri, 11 Dec 2026 20:00:00 GMT\r\nEXT:\r\n" +
            "LOCATION: $location\r\nSERVER: $server\r\nST: $st\r\nUSN: $usn::$st\r\nContent-Length: 0\r\n\r\n"
}
