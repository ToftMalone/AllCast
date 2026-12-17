package com.allcast.discovery

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DnsCodecTest {
    /**
     * A Chromecast's answer to a browse, as captured: PTR in the answers, SRV, TXT and A in the additionals, every name
     * after the first compressed.
     */
    private fun chromecastResponse(): ByteArray {
        val p = Packet().header(0, 0x8400, 0, 1, 0, 3)
        // Answer: _googlecast._tcp.local PTR Chromecast-Salon._googlecast._tcp.local
        val service = p.at // 12
        p.labels("_googlecast", "_tcp", "local").end()
        val tcpLocal = service + 12 // "_tcp" label: 1 + 11 bytes after "_googlecast"
        val local = tcpLocal + 5
        val instanceAt = p.at + 10 // after TYPE CLASS TTL RDLENGTH
        p.rr(DnsType.PTR, 1, 120, rdata { label("Chromecast-Salon"); ptr(service) })
        // SRV (cache flush): 0 0 8009 3a2b.local
        p.ptr(instanceAt).rr(DnsType.SRV, 0x8001, 120, rdata { u16(0); u16(0); u16(8009); label("3a2b1c"); ptr(local) })
        // TXT: id, cd, ve, md, fn with UTF-8, ca, st, a boolean key, an empty value, a duplicate key, an empty string.
        p.ptr(instanceAt).rr(
            DnsType.TXT, 0x8001, 4500,
            txt(
                "id=5f1e9c4a2b7d4e0f8a6b3c2d1e0f9a8b", "cd=0A1B2C3D4E5F", "rm=", "ve=05", "md=Chromecast",
                "ic=/setup/icon.png", "fn=Télé du salon", "ca=201221", "st=1", "bs=FA8FCA9A1234", "nf=1",
                "rs=YouTube", "flag", "id=second", "",
            ),
        )
        // A (cache flush) for the SRV target, its name compressed onto the SRV's.
        p.label("3a2b1c").ptr(local).rr(DnsType.A, 0x8001, 120, byteArrayOf(192.toByte(), 168.toByte(), 1, 31))
        return p.bytes()
    }

    @Test fun readsACapturedCastResponse() {
        val m = DnsCodec.parse(chromecastResponse())!!
        assertTrue(m.complete)
        assertTrue(m.isResponse)
        assertEquals(1, m.answers.size)
        assertEquals(3, m.additionals.size)
        val ptr = m.answers[0] as DnsRecord.Ptr
        assertEquals(Mdns.GoogleCast, ptr.name)
        assertEquals("Chromecast-Salon", ptr.target.first)
        assertEquals(Mdns.GoogleCast, ptr.target.parent)
        assertFalse(ptr.cacheFlush)
        val srv = m.additionals[0] as DnsRecord.Srv
        assertEquals(ptr.target, srv.name)
        assertEquals(8009, srv.port)
        assertEquals(DnsName.of("3a2b1c.local"), srv.target)
        assertTrue(srv.cacheFlush)
        val t = (m.additionals[1] as DnsRecord.Txt).txt
        assertEquals("5f1e9c4a2b7d4e0f8a6b3c2d1e0f9a8b", t.string("id")) // the first "id" counts
        assertEquals("Télé du salon", t.string("FN")) // keys ignore case, values are UTF-8
        assertEquals("", t.string("rm")) // empty value
        assertTrue(t.has("flag"))
        assertNull(t.string("flag")) // boolean key: present, no value
        assertFalse(t.has("absent"))
        val a = m.additionals[2] as DnsRecord.A
        assertEquals("192.168.1.31", a.address)
        assertEquals(DnsName.of("3a2b1c.local"), a.name)
        assertTrue(a.cacheFlush)
    }

    @Test fun keepsDotsInsideALabel() {
        val p = Packet().header(0, 0x8400, 0, 1, 0, 0)
        p.labels("_airplay", "_tcp", "local").end()
        p.rr(DnsType.PTR, 1, 4500, rdata { label("Salon.TV 2"); ptr(12) })
        val ptr = DnsCodec.parse(p.bytes())!!.answers[0] as DnsRecord.Ptr
        assertEquals("Salon.TV 2", ptr.target.first)
        assertEquals("Salon\\.TV 2._airplay._tcp.local", ptr.target.toString())
    }

    @Test fun namesCompareWithoutCase() {
        assertEquals(DnsName.of("_GoogleCast._TCP.local"), Mdns.GoogleCast)
        assertEquals(DnsName.of("_GoogleCast._TCP.local").hashCode(), Mdns.GoogleCast.hashCode())
    }

    @Test fun readsAaaaAndSkipsNsec() {
        val p = Packet().header(0, 0x8400, 0, 2, 0, 0)
        p.labels("tv", "local").end()
        p.rr(DnsType.AAAA, 0x8001, 120, byteArrayOf(0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0x02, 0x11, 0x22, 0xff.toByte(), 0xfe.toByte(), 0x33, 0x44, 0x55))
        p.ptr(12).rr(DnsType.NSEC, 0x8001, 120, rdata { ptr(12); u8(0, 4, 0x40, 0, 0, 8) })
        val m = DnsCodec.parse(p.bytes())!!
        val aaaa = m.answers[0] as DnsRecord.Aaaa
        assertTrue(aaaa.address.startsWith("fe80:"))
        assertEquals(DnsType.NSEC, (m.answers[1] as DnsRecord.Other).type)
        assertTrue(m.complete)
    }

    @Test fun goodbyeHasTtlZero() {
        val p = Packet().header(0, 0x8400, 0, 1, 0, 0)
        p.labels("_googlecast", "_tcp", "local").end()
        p.rr(DnsType.PTR, 1, 0, rdata { label("Gone"); ptr(12) })
        assertTrue(DnsCodec.parse(p.bytes())!!.answers[0].isGoodbye)
    }

    @Test fun pointerLoopStopsTheParseWithoutThrowing() {
        // The answer's name points to itself.
        val p = Packet().header(0, 0x8400, 0, 2, 0, 0)
        p.labels("a", "local").end().rr(DnsType.A, 1, 120, byteArrayOf(10, 0, 0, 1))
        val loopAt = p.at
        p.label("x").ptr(loopAt).rr(DnsType.A, 1, 120, byteArrayOf(10, 0, 0, 2))
        val m = DnsCodec.parse(p.bytes())!!
        assertFalse(m.complete)
        assertEquals(1, m.answers.size)
        assertEquals("10.0.0.1", (m.answers[0] as DnsRecord.A).address)
    }

    /**
     * A label cut in the middle of a UTF-8 character (a long TV name truncated at 63 bytes): decoded, it would no
     * longer fit in 63 bytes when written back (known answers, follow-ups), so the record is dropped (read as an unknown one).
     */
    @Test fun aLabelThatCannotBeWrittenBackIsMalformed() {
        val cut = ByteArray(61) { 'a'.code.toByte() } + byteArrayOf(0xE2.toByte(), 0x82.toByte())
        val p = Packet().header(0, 0x8400, 0, 2, 0, 0)
        val service = p.at
        p.labels("_googlecast", "_tcp", "local").end().rr(DnsType.PTR, 1, 120, rdata { label("Salon"); ptr(service) })
        p.ptr(service).rr(DnsType.PTR, 1, 120, rdata { u8(cut.size); raw(cut); ptr(service) })
        val m = DnsCodec.parse(p.bytes())!!
        assertEquals(2, m.answers.size)
        assertTrue(m.answers[0] is DnsRecord.Ptr)
        assertTrue(m.answers[1] is DnsRecord.Other)
        // A full 63-byte label in well-formed UTF-8 still reads and writes back.
        val full = "é".repeat(31) + "a"
        val q = Packet().header(0, 0x8400, 0, 1, 0, 0)
        val at = q.at
        q.labels("_googlecast", "_tcp", "local").end().rr(DnsType.PTR, 1, 120, rdata { label(full); ptr(at) })
        val ok = DnsCodec.parse(q.bytes())!!
        assertTrue(ok.complete)
        val target = (ok.answers.single() as DnsRecord.Ptr).target
        assertEquals(full, target.first)
        assertTrue(DnsCodec.parse(DnsCodec.encode(ok))!!.complete)
    }

    @Test fun forwardPointerIsMalformed() {
        val p = Packet().header(0, 0x8400, 0, 1, 0, 0)
        p.ptr(40).rr(DnsType.A, 1, 120, byteArrayOf(10, 0, 0, 1))
        val m = DnsCodec.parse(p.bytes())!!
        assertFalse(m.complete)
        assertTrue(m.answers.isEmpty())
    }

    @Test fun loopThroughABackwardPointerStops() {
        // Offset 12: label "b", then at 14 a pointer back to 12: backwards, legal on its own, but it loops.
        val p = Packet().header(0, 0x8400, 0, 1, 0, 0)
        p.label("b").ptr(12).rr(DnsType.A, 1, 120, byteArrayOf(10, 0, 0, 1))
        val m = DnsCodec.parse(p.bytes())!!
        assertFalse(m.complete)
        assertTrue(m.answers.isEmpty())
    }

    @Test fun badRdataOfOneRecordKeepsTheOthers() {
        val p = Packet().header(0, 0x8400, 0, 3, 0, 0)
        p.labels("tv", "local").end().rr(DnsType.A, 1, 120, byteArrayOf(10, 0, 0)) // 3-byte A
        p.ptr(12).rr(DnsType.TXT, 1, 120, byteArrayOf(9, 'a'.code.toByte())) // string longer than the RDATA
        p.ptr(12).rr(DnsType.A, 1, 120, byteArrayOf(10, 0, 0, 9))
        val m = DnsCodec.parse(p.bytes())!!
        assertTrue(m.complete)
        assertTrue(m.answers[0] is DnsRecord.Other)
        assertTrue(m.answers[1] is DnsRecord.Other)
        assertEquals("10.0.0.9", (m.answers[2] as DnsRecord.A).address)
    }

    @Test fun shortOrEmptyPackets() {
        assertNull(DnsCodec.parse(ByteArray(0)))
        assertNull(DnsCodec.parse(ByteArray(11)))
        val empty = DnsCodec.parse(ByteArray(12))!!
        assertTrue(empty.complete)
        // Counts promise records that are not there.
        val lying = DnsCodec.parse(Packet().header(0, 0x8400, 0, 200, 0, 0).bytes())!!
        assertFalse(lying.complete)
        assertTrue(lying.answers.isEmpty())
    }

    @Test fun anyPrefixOrMutationNeverThrows() {
        val good = chromecastResponse()
        for (n in 0..good.size) DnsCodec.parse(good, n) // cut anywhere
        val r = Random(42)
        repeat(3000) {
            val b = good.copyOf()
            repeat(1 + r.nextInt(6)) { b[r.nextInt(b.size)] = r.nextInt(256).toByte() }
            DnsCodec.parse(b)
        }
        repeat(500) { DnsCodec.parse(r.nextBytes(r.nextInt(600))) }
    }

    @Test fun cutPacketKeepsWhatCameBefore() {
        val good = chromecastResponse()
        val m = DnsCodec.parse(good, good.size - 3)!!
        assertFalse(m.complete)
        assertEquals(1, m.answers.size)
        assertEquals(2, m.additionals.size) // SRV and TXT; the A was cut
    }

    @Test fun buildsTheBrowseQueryByteByByte() {
        val packets = Mdns.query(unicastResponse = true)
        assertEquals(1, packets.size)
        val expected = Packet().header(0, 0, 4, 0, 0, 0)
            .labels("_googlecast", "_tcp", "local").end().u16(DnsType.PTR).u16(0x8001)
            .label("_airplay").ptr(12 + 12).u16(DnsType.PTR).u16(0x8001) // "_tcp.local" of the first question
            .label("_raop").ptr(12 + 12).u16(DnsType.PTR).u16(0x8001)
            .label("_amzn-wplay").ptr(12 + 12).u16(DnsType.PTR).u16(0x8001)
            .bytes()
        assertArrayEquals(expected, packets[0])
        val m = DnsCodec.parse(packets[0])!!
        assertEquals(Mdns.ServiceTypes, m.questions.map { it.name })
        assertTrue(m.questions.all { it.unicastResponse && it.type == DnsType.PTR })
        assertFalse(DnsCodec.parse(Mdns.query(unicastResponse = false)[0])!!.questions[0].unicastResponse)
    }

    @Test fun knownAnswersGoInTheQueryAndSpillOverWithTc() {
        val known = (1..120).map { DnsRecord.Ptr(Mdns.AirPlay, 3000, false, Mdns.AirPlay.child("Télévision numéro $it du salon")) }
        val packets = Mdns.query(knownAnswers = known, id = 0x1234)
        assertTrue(packets.size > 1)
        assertTrue(packets.all { it.size <= Mdns.MAX_PACKET })
        val msgs = packets.map { DnsCodec.parse(it)!! }
        assertEquals(4, msgs[0].questions.size)
        assertTrue(msgs.drop(1).all { it.questions.isEmpty() })
        assertTrue(msgs.dropLast(1).all { it.truncated })
        assertFalse(msgs.last().truncated)
        assertTrue(msgs.all { it.id == 0x1234 && !it.isResponse })
        assertEquals(known, msgs.flatMap { it.answers })
    }

    @Test fun encodeThenParseGivesTheSameRecords() {
        val records = serviceRecords(Mdns.GoogleCast, "Salon", "abc", 8009, "192.168.1.31", TxtRecord.of("id=1", "fn=Salon", "b", "e="))
        val m = DnsCodec.parse(response(records))!!
        assertEquals(records, m.records)
    }

    // The network check's probe and the header test.

    @Test fun isResponseReadsOnlyTheHeader() {
        assertFalse(DnsCodec.isResponse(ByteArray(11)))
        assertFalse(DnsCodec.isResponse(Mdns.probeQuery(id = 7)))
        assertTrue(DnsCodec.isResponse(chromecastResponse()))
        // A length shorter than the buffer counts.
        assertFalse(DnsCodec.isResponse(chromecastResponse(), 11))
    }

    @Test fun probeQueryAsksTheServiceEnumerationWithQu() {
        val m = DnsCodec.parse(Mdns.probeQuery(id = 0x1234))!!
        assertEquals(0x1234, m.id)
        assertFalse(m.isResponse)
        val q = m.questions.single()
        assertEquals(DnsName.of("_services._dns-sd._udp.local"), q.name)
        assertEquals(DnsType.PTR, q.type)
        assertTrue(q.unicastResponse)
        assertTrue(m.answers.isEmpty())
    }
}
