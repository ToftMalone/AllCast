package com.allcast.discovery

import com.allcast.model.Capability
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.protocol.airplay.AirPlayProtocol
import com.allcast.protocol.airplay.AirPlayTarget
import com.allcast.protocol.airplay.Plist
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A TV that advertises both Google Cast and AirPlay (a Philips Google TV with AirPlay 2, as the owner's): its AirPlay
 * must be found, merged into the same card, shown, and usable by the AirPlay implementation.
 *
 * The TXT records below are those of third-party AirPlay 2 TVs, which share one licensee SDK and its feature words:
 * - `features=0x7F8AD0,0x38BCF46`: published by a Hisense TV in a Roon community thread
 *   (community.roonlabs.com/t/unable-to-pair-roon-server-with-hisense-65u7s-pro-via-airplay-ref-la12k6/321392); the
 *   LG and Samsung TVs report the same lower word, LG with `0xB8BCF46` above (the record of the existing LG tests);
 * - `flags=0x244` (PIN on first use, bit 9, as on Samsung and LG TVs) and `acl=0`, `protovers=1.1`, `rsf=0x0`,
 *   `srcvers`, `pk`, `gid` laid out as the openairplay spec (openairplay.github.io/airplay-spec, « Service
 *   Discovery ») and pyatv (`protocols/airplay/utils.py`) read them.
 * No Philips record is published: the Philips one is the same SDK's layout with Philips' maker and model. These are
 * assembled from those sources, not verbatim captures.
 */
class AirPlayOnCastTvTest {
    private val philipsIp = "192.168.1.31"

    private fun service(type: DnsName, instance: String, port: Int, ip: String, vararg txt: String) =
        MdnsService(type.child(instance), type, DnsName.of("h.local"), port, TxtRecord.of(*txt), listOf(ip))

    private val philipsTxt = arrayOf(
        "acl=0", "deviceid=70:AF:24:3C:5E:91", "features=0x7F8AD0,0x38BCF46", "flags=0x244", "gid=5C1E7A4D-2B1F-4D3C-9E0A-1A2B3C4D5E6F",
        "igl=1", "gcgl=1", "manufacturer=Philips", "model=55OLED809/12", "protovers=1.1", "rsf=0x0", "srcvers=377.40.00",
        "pk=2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f8091a", "pi=8a2e1c64-1f0e-4b4e-9d2c-3f6e7a8b9c0d",
    )
    private val samsungTxt = arrayOf(
        "acl=0", "deviceid=BC:45:5B:AE:0A:4C", "features=0x7F8AD0,0x38BCF46", "flags=0x244", "manufacturer=Samsung",
        "model=QN50QN90CA", "protovers=1.1", "rsf=0x0", "srcvers=377.17.24.6",
    )
    private val lgTxt = arrayOf(
        "acl=0", "deviceid=A8:23:FE:11:22:33", "features=0x7F8AD0,0xB8BCF46", "flags=0x244", "manufacturer=LG Electronics",
        "model=OLED55C24LA", "protovers=1.1", "rsf=0x0", "srcvers=377.17.24.6",
    )

    private fun philipsAirPlay(ip: String = philipsIp) = AirPlayTxt.parse(service(Mdns.AirPlay, "TV du salon", 7000, ip, *philipsTxt))!!
    private fun philipsRaop(ip: String = philipsIp) =
        AirPlayTxt.parse(service(Mdns.Raop, "70AF243C5E91@TV du salon", 7000, ip, "am=55OLED809/12", "ft=0x7F8AD0,0x38BCF46", "sf=0x244", "pw=false"))!!

    /** Google TV's Cast record (`ca=465413`: video out, audio out; `st=0`), as on Philips, Sony and TCL Google TVs. */
    private fun philipsCast() = CastTxt.parse(
        service(Mdns.GoogleCast, "Philips-Google-TV-3f2a", 8009, philipsIp, "id=3f2a9b7c1d0e4f5a8b6c7d8e9f0a1b2c", "fn=TV du salon", "md=Philips Google TV", "ca=465413", "st=0"),
    )!!.toSighting()!!

    // TXT records of real third-party TVs.

    @Test fun thirdPartyTvRecordsAreUsableForMirroringAndMedia() {
        val ap = AirPlayProtocol()
        for ((txt, maker) in listOf(philipsTxt to "Philips", samsungTxt to "Samsung", lgTxt to "LG Electronics")) {
            val info = AirPlayTxt.parse(service(Mdns.AirPlay, maker, 7000, "192.168.1.50", *txt))!!
            assertEquals(maker, info.manufacturer)
            assertEquals(DeviceKind.Tv, info.kind)
            // Lower word 0x7F8AD0: bits 4 (HLS), 7 (screen), 9 (audio); not 0 or 1. Upper: 33 (play queue), 38, 46, 48.
            assertTrue(maker, info.video && info.hls && info.audio && info.screen)
            assertFalse(maker, info.photo)
            assertTrue(maker, info.needsPin) // 0x200: a code on the first connection
            assertFalse(maker, info.passwordRequired || info.homeOnly)
            val s = info.toSighting()
            assertEquals(setOf(Capability.Video, Capability.MirrorDelayed, Capability.Mirror, Capability.Audio), s.capabilities)
            val e = DeviceMerger.merge(listOf(s)).single().endpoint(Protocol.AirPlay)!!
            val t = AirPlayTarget.from("x", e)
            assertTrue(maker, t.playQueue && t.hapPairing)
            for (need in listOf(Capability.Mirror, Capability.Video, Capability.Audio)) assertTrue("$maker $need", ap.supports(e, need))
            assertFalse(maker, ap.supports(e, Capability.Photo))
        }
    }

    @Test fun passwordOrHomeOnlyStillExcludesAirPlay() {
        val ap = AirPlayProtocol()
        val pw = AirPlayTxt.parse(service(Mdns.AirPlay, "p", 7000, "192.168.1.50", *philipsTxt.map { if (it.startsWith("flags=")) "flags=0x2C4" else it }.toTypedArray()))!!
        assertTrue(pw.passwordRequired)
        assertFalse(ap.supports(DeviceMerger.merge(listOf(pw.toSighting())).single().endpoint(Protocol.AirPlay)!!, Capability.Video))
        val home = AirPlayTxt.parse(service(Mdns.AirPlay, "h", 7000, "192.168.1.50", *philipsTxt.map { if (it == "acl=0") "acl=1" else it }.toTypedArray()))!!
        assertFalse(ap.supports(DeviceMerger.merge(listOf(home.toSighting())).single().endpoint(Protocol.AirPlay)!!, Capability.Video))
    }

    // One card, both protocols, a stable id.

    @Test fun castAndAirPlayOnOneTvAreOneCardWithBoth() {
        val d = DeviceMerger.merge(listOf(philipsCast(), philipsAirPlay().toSighting(), philipsRaop().toSighting())).single()
        assertEquals(listOf(Protocol.GoogleCast, Protocol.AirPlay), d.protocols)
        assertEquals("TV du salon", d.name)
        assertEquals(DeviceKind.Tv, d.kind)
        assertEquals("Philips", d.manufacturer)
        assertEquals(Protocol.GoogleCast, d.mirrorProtocol) // Cast first; the core falls back to AirPlay
        assertEquals(Protocol.AirPlay, d.best(Capability.Mirror) { it != Protocol.GoogleCast })
        val airplay = d.endpoint(Protocol.AirPlay)!!
        assertEquals(philipsIp, airplay.host)
        assertTrue(AirPlayProtocol().supports(airplay, Capability.Mirror))
    }

    @Test fun idDoesNotChangeWhenAirPlayComesAndGoes() {
        val castOnly = DeviceMerger.merge(listOf(philipsCast())).single()
        val both = DeviceMerger.merge(listOf(philipsCast(), philipsAirPlay().toSighting(), philipsRaop().toSighting())).single()
        assertEquals("cast:3f2a9b7c1d0e4f5a8b6c7d8e9f0a1b2c", castOnly.id)
        assertEquals(castOnly.id, both.id)
        assertEquals(setOf("70:AF:24:3C:5E:91"), both.macs)
    }

    // `GET /info`.

    private fun infoPlist(extra: Map<String, Any?> = emptyMap()): ByteArray = Plist.encodeBinary(
        mapOf(
            "deviceID" to "70:AF:24:3C:5E:91",
            // (0x38BCF46 << 32) | 0x7F8AD0: /info gives the 64 bits as one integer.
            "features" to ((0x38BCF46L shl 32) or 0x7F8AD0L),
            "statusFlags" to 0x244L,
            "name" to "TV du salon",
            "model" to "55OLED809/12",
            "manufacturer" to "Philips",
            "protocolVersion" to "1.1",
            "sourceVersion" to "377.40.00",
        ) + extra,
    )

    @Test fun infoPlistIsAnAirPlayReceiver() {
        val info = AirPlayTxt.fromInfo(philipsIp, Plist.decode(infoPlist()))!!
        assertEquals("70:AF:24:3C:5E:91", info.deviceId)
        assertEquals("TV du salon", info.name)
        assertEquals(DeviceKind.Tv, info.kind)
        assertTrue(info.video && info.hls && info.needsPin)
        assertEquals(7000, info.port)
        val s = info.toSighting()
        assertEquals("airplay:info:$philipsIp", s.key)
        val d = DeviceMerger.merge(listOf(philipsCast(), s)).single()
        assertEquals(listOf(Protocol.GoogleCast, Protocol.AirPlay), d.protocols)
        assertTrue(AirPlayProtocol().supports(d.endpoint(Protocol.AirPlay)!!, Capability.Mirror))
        // A password in /info.
        assertTrue(AirPlayTxt.fromInfo(philipsIp, Plist.decode(infoPlist(mapOf("pw" to true))))!!.passwordRequired)
        // Not a receiver: no features, or not a dictionary.
        assertNull(AirPlayTxt.fromInfo(philipsIp, mapOf("name" to "x")))
        assertNull(AirPlayTxt.fromInfo(philipsIp, "nope"))
    }

    @Test fun infoFetchReadsHttpAndRtspStatusLines() {
        val body = infoPlist()
        fun reply(status: String, withLength: Boolean = true): ByteArray =
            ("$status\r\nContent-Type: application/x-apple-binary-plist\r\n" +
                (if (withLength) "Content-Length: ${body.size}\r\n" else "") + "\r\n").toByteArray() + body
        assertTrue(body.contentEquals(AirPlayInfoFetch.read(ByteArrayInputStream(reply("HTTP/1.1 200 OK")))))
        assertTrue(body.contentEquals(AirPlayInfoFetch.read(ByteArrayInputStream(reply("RTSP/1.0 200 OK")))))
        assertTrue(body.contentEquals(AirPlayInfoFetch.read(ByteArrayInputStream(reply("HTTP/1.0 200 OK", withLength = false)))))
        assertNull(AirPlayInfoFetch.read(ByteArrayInputStream(reply("HTTP/1.1 403 Forbidden")))) // tvOS 26
        assertNull(AirPlayInfoFetch.read(ByteArrayInputStream("garbage".toByteArray())))
        // A chunked answer is not mistaken for a plist (the request is HTTP/1.0, so a server should not send one).
        val chunked = ("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n${body.size.toString(16)}\r\n").toByteArray() +
            body + "\r\n0\r\n\r\n".toByteArray()
        assertNull(AirPlayInfoFetch.read(ByteArrayInputStream(chunked)))
    }

    // The engine probes the AirPlay of a Cast TV it does not hear AirPlay from.

    @Test fun engineProbesCastTvAndUsesItsInfoUntilMdnsIsHeard() {
        val clock = FakeClock()
        val engine = DiscoveryEngine(clock.fn, gatewayIp = "192.168.1.254")
        val cast = serviceRecords(
            Mdns.GoogleCast, "Philips-Google-TV-3f2a", "philips", 8009, philipsIp,
            TxtRecord.of("id=3f2a9b7c1d0e4f5a8b6c7d8e9f0a1b2c", "fn=TV du salon", "md=Philips Google TV", "ca=465413", "st=0"),
        )
        engine.onMdnsPacket(response(cast))
        assertEquals(listOf(Protocol.GoogleCast), engine.devices().single().protocols)
        assertTrue(engine.airplayProbes().isEmpty()) // browse answers may still come
        clock.advance(3_000)
        assertEquals(listOf(philipsIp), engine.airplayProbes())
        assertTrue(engine.airplayProbes().isEmpty()) // once per interval
        val q = DnsCodec.parse(engine.airplayProbeQueries().single(), engine.airplayProbeQueries().single().size)!!
        assertEquals(setOf(Mdns.AirPlay, Mdns.Raop), q.questions.map { it.name }.toSet())

        engine.onAirPlayInfo(philipsIp, infoPlist())
        val d = engine.devices().single()
        assertEquals("cast:3f2a9b7c1d0e4f5a8b6c7d8e9f0a1b2c", d.id)
        assertEquals(listOf(Protocol.GoogleCast, Protocol.AirPlay), d.protocols)

        // The TV's own mDNS answers arrive: they replace /info, and the probes stop.
        clock.advance(30_000)
        engine.onMdnsPacket(response(serviceRecords(Mdns.AirPlay, "TV du salon", "philips", 7000, philipsIp, TxtRecord.of(*philipsTxt))))
        val after = engine.devices().single()
        assertEquals(d.id, after.id)
        assertEquals("7000", after.endpoint(Protocol.AirPlay)!!.attributes["airplayPort"])
        assertEquals(1, engine.sightings().count { it.protocol == Protocol.AirPlay })
        assertTrue(engine.airplayProbes().isEmpty())

        // The gateway is never probed.
        val gw = DiscoveryEngine(clock.fn, gatewayIp = philipsIp)
        gw.onMdnsPacket(response(cast))
        clock.advance(10_000)
        assertTrue(gw.airplayProbes().isEmpty())
    }

    @Test fun infoAnswerExpires() {
        val clock = FakeClock()
        val engine = DiscoveryEngine(clock.fn)
        engine.onAirPlayInfo(philipsIp, infoPlist())
        assertEquals(listOf(Protocol.AirPlay), engine.devices().single().protocols)
        clock.advance(121_000)
        engine.tick()
        assertTrue(engine.devices().isEmpty())
    }
}
