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
}
