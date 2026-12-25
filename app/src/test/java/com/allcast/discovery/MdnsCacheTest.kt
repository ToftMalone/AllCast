package com.allcast.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MdnsCacheTest {
    private val clock = FakeClock()
    private val cache = MdnsCache(Mdns.ServiceTypes, clock.fn)
    private val castTxt = TxtRecord.of("id=abc", "fn=Salon", "st=0")

    private fun ingest(records: List<DnsRecord>, legacy: Boolean = false) =
        cache.ingest(DnsCodec.parse(response(records))!!, legacy)

    private fun salon(txt: TxtRecord = castTxt, ttl: Long = 4500, hostTtl: Long = 120, address: String = "192.168.1.31") =
        serviceRecords(Mdns.GoogleCast, "Salon", "abc", 8009, address, txt, ttl, hostTtl)

    @Test fun foundThenUpdatedThenLost() {
        val found = ingest(salon())
        val s = (found.single() as ServiceEvent.Found).service
        assertEquals("Salon", s.name)
        assertEquals(8009, s.port)
        assertEquals(listOf("192.168.1.31"), s.addresses)
        assertEquals("0", s.txt.string("st"))

        assertTrue(ingest(salon()).isEmpty()) // same data: nothing changes

        val updated = ingest(salon(TxtRecord.of("id=abc", "fn=Salon", "st=1", "rs=YouTube")))
        assertEquals("1", (updated.single() as ServiceEvent.Updated).service.txt.string("st"))

        val bye = salon().first().let { (it as DnsRecord.Ptr).copy(ttl = 0) }
        assertTrue(ingest(listOf(bye)).isEmpty()) // a goodbye lasts one more second
        clock.advance(1001)
        assertEquals(ServiceEvent.Lost(Mdns.GoogleCast.child("Salon"), Mdns.GoogleCast), cache.tick().single())
        assertTrue(cache.services().isEmpty())
    }

    @Test fun expiresWithTheTtl() {
        ingest(salon(hostTtl = 120))
        clock.advance(119_000)
        assertTrue(cache.tick().isEmpty())
        clock.advance(1_000)
        assertTrue(cache.tick().single() is ServiceEvent.Lost) // the SRV and A died
    }

    @Test fun cacheFlushReplacesOldAddressesAfterASecond() {
        ingest(salon(address = "192.168.1.31"))
        clock.advance(5_000)
        val events = ingest(salon(address = "192.168.1.77")) // A with the cache-flush bit
        assertEquals(listOf("192.168.1.77", "192.168.1.31"), (events.single() as ServiceEvent.Updated).service.addresses.sorted().reversed())
        clock.advance(1_001)
        assertEquals(listOf("192.168.1.77"), (cache.tick().single() as ServiceEvent.Updated).service.addresses)
    }

    @Test fun addressesWithoutCacheFlushAccumulate() {
        ingest(salon())
        val extra = DnsRecord.A(DnsName.of("abc.local"), 120, false, "10.0.0.5")
        val s = (ingest(listOf(extra)).single() as ServiceEvent.Updated).service
        assertEquals(listOf("192.168.1.31", "10.0.0.5"), s.addresses)
        assertEquals(listOf("192.168.1.31", "10.0.0.5"), s.ipv4)
    }

    @Test fun legacyUnicastTtlsAreRaised() {
        ingest(salon(ttl = 10, hostTtl = 10), legacy = true)
        clock.advance(60_000)
        assertTrue(cache.tick().isEmpty())
        assertEquals(1, cache.services().size)
    }

    @Test fun queriesAreIgnored() {
        val q = DnsMessage(0, 0, answers = salon())
        assertTrue(cache.ingest(q).isEmpty())
        assertTrue(cache.services().isEmpty())
    }

    @Test fun otherServiceTypesAreIgnored() {
        ingest(serviceRecords(DnsName.of("_spotify-connect._tcp.local"), "Salon", "abc", 4070, "192.168.1.31", TxtRecord.Empty))
        assertTrue(cache.services().isEmpty())
    }

    @Test fun knownAnswersHoldOnlyPtrsWithMoreThanHalfTheirTtl() {
        ingest(salon(ttl = 4500, hostTtl = 4500))
        assertEquals(4500L, cache.knownAnswers().single().ttl)
        clock.advance(2_000_000)
        assertEquals(2500L, cache.knownAnswers().single().ttl)
        clock.advance(300_000)
        assertTrue(cache.knownAnswers().isEmpty())
    }

    @Test fun followUpsAskForWhatIsMissing() {
        val (ptr, srv, _, _) = salon()
        ingest(listOf(ptr))
        val qs = cache.followUps()
        assertEquals(setOf(DnsType.SRV, DnsType.TXT), qs.map { it.type }.toSet())
        assertTrue(qs.all { it.name == Mdns.GoogleCast.child("Salon") && it.unicastResponse })

        ingest(listOf(srv))
        assertEquals(setOf(DnsType.TXT to "Salon", DnsType.A to "abc", DnsType.AAAA to "abc"), cache.followUps().map { it.type to it.name.first }.toSet())

        ingest(salon())
        assertTrue(cache.followUps().isEmpty())
    }

    @Test fun knownAnswersLeaveOutAPtrWhoseInstanceIsAgeing() {
        ingest(salon(ttl = 4500, hostTtl = 120))
        assertEquals(1, cache.knownAnswers().size)
        clock.advance(60_000) // the SRV and A are at half their TTL: the responder must answer in full
        assertTrue(cache.knownAnswers().isEmpty())
        ingest(salon(ttl = 4500, hostTtl = 120))
        assertEquals(1, cache.knownAnswers().size)
    }

    @Test fun legacyUnicastKnownAnswersUseTheRaisedTtl() {
        ingest(salon(ttl = 10, hostTtl = 10), legacy = true)
        clock.advance(30_000) // 90 s of the 120 s left: still a known answer
        assertEquals(90L, cache.knownAnswers().single().ttl)
        clock.advance(30_000)
        assertTrue(cache.knownAnswers().isEmpty())
    }

    @Test fun recordsAreAskedAgainBeforeTheyExpire() {
        val cache = MdnsCache(Mdns.ServiceTypes, clock.fn, random = kotlin.random.Random(1))
        cache.ingest(DnsCodec.parse(response(salon(ttl = 4500, hostTtl = 120)))!!)
        assertTrue(cache.followUps(missing = false).isEmpty())
        clock.advance(99_000) // past 80 % (+ up to 2 %) of 120 s: SRV and A
        assertEquals(setOf(DnsType.SRV to "Salon", DnsType.A to "abc"), cache.followUps(missing = false).map { it.type to it.name.first }.toSet())
        assertTrue(cache.followUps(missing = false).isEmpty()) // each refresh point once
        clock.advance(6_000) // past 85 % (+ up to 2 %)
        assertEquals(2, cache.followUps(missing = false).size)
    }

    /**
     * A responder that, like Bonjour and AOSP's, answers only by multicast and stays silent when the query's known
     * answers hold its PTR with more than half its TTL (§7.1). The querier browses again and again with known answers and
     * sends its follow-ups every second, as the runner does: the service must never be lost.
     */
    @Test fun serviceSurvivesSuppressedBrowseAnswers() = survives(browseEverySeconds = 10)

    @Test fun serviceSurvivesASlowerBrowse() = survives(browseEverySeconds = 60)

    /** With a single browse, the refresh questions alone keep the SRV and A alive. */
    @Test fun refreshesAloneKeepTheServiceAlive() = survives(browseEverySeconds = Int.MAX_VALUE)

    private fun survives(browseEverySeconds: Int) {
        val records = salon(ttl = 4500, hostTtl = 120)
        val ptr = records[0] as DnsRecord.Ptr
        fun answer(questions: List<DnsQuestion>, known: List<DnsRecord>) {
            val out = LinkedHashSet<DnsRecord>()
            for (q in questions) {
                if (q.type == DnsType.PTR && q.name == ptr.name) {
                    if (known.any { it is DnsRecord.Ptr && it.target == ptr.target && it.ttl * 2 > ptr.ttl }) continue
                    out += records // the PTR, with the SRV, TXT and A as additionals
                } else {
                    out += records.filter { it.name == q.name && it.type == q.type }
                    if (q.type == DnsType.SRV) out += records.filterIsInstance<DnsRecord.A>()
                }
            }
            if (out.isNotEmpty()) cache.ingest(DnsMessage(0, DnsCodec.FLAGS_RESPONSE, answers = out.toList()))
        }
        val type = DnsQuestion(Mdns.GoogleCast, DnsType.PTR, true)
        for (second in 0 until 600) {
            if (second % browseEverySeconds == 0) answer(listOf(type), cache.knownAnswers())
            val events = cache.tick()
            assertTrue("lost at $second s", events.none { it is ServiceEvent.Lost })
            answer(cache.followUps(missing = events.isNotEmpty()), emptyList())
            assertEquals("lost at $second s", 1, cache.services().size)
            clock.advance(1_000)
        }
    }

    @Test fun serviceWithoutTxtStillResolves() {
        val (ptr, srv, _, a) = salon()
        val s = (ingest(listOf(ptr, srv, a)).single() as ServiceEvent.Found).service
        assertEquals(TxtRecord.Empty, s.txt)
    }

    private fun ingestFrom(source: String?, records: List<DnsRecord>, announced: (String) -> Boolean = { true }) =
        cache.ingest(DnsCodec.parse(response(records))!!, false, source, announced)

    /** CAST-01: another sender can neither point a TV's instance at itself nor flush or say goodbye to its records. */
    @Test fun anInstanceStaysBoundToTheSenderThatAnnouncedIt() {
        val tv = "192.168.1.31"
        ingestFrom(tv, salon())
        val inst = Mdns.GoogleCast.child("Salon")
        val evil = DnsName.of("evil.local")
        clock.advance(5_000)
        // A new SRV for the TV's instance, its host's address flushed, a goodbye for its PTR: all from 192.168.1.66.
        val hijack = listOf(
            DnsRecord.Srv(inst, 120, true, 0, 0, 8009, evil),
            DnsRecord.A(evil, 120, true, "192.168.1.66"),
            DnsRecord.A(DnsName.of("abc.local"), 120, true, "192.168.1.66"),
            DnsRecord.Txt(inst, 4500, true, TxtRecord.of("id=abc", "fn=Salon", "st=1")),
            DnsRecord.Ptr(Mdns.GoogleCast, 0, false, inst),
        )
        assertTrue(ingestFrom("192.168.1.66", hijack).isEmpty())
        // The TV is asked whether it still answers for its names, and it does.
        val asked = cache.challengeQueries()
        assertTrue(asked.isNotEmpty())
        assertTrue(asked.all { it.first == tv })
        ingestFrom(tv, salon().drop(1))
        clock.advance(2_000)
        assertTrue(cache.tick().isEmpty())
        // Claimed again right after: still refused, and the TV is not asked again at once.
        assertTrue(ingestFrom("192.168.1.66", hijack).isEmpty())
        assertTrue(cache.challengeQueries().isEmpty())
        val s = cache.services().single()
        assertEquals(DnsName.of("abc.local"), s.host)
        assertEquals(listOf(tv), s.addresses)
        assertEquals("0", s.txt.string("st"))
        // The TV itself still updates its own records.
        val updated = ingestFrom(tv, salon(TxtRecord.of("id=abc", "fn=Salon", "st=1")))
        assertEquals("1", (updated.single() as ServiceEvent.Updated).service.txt.string("st"))
    }

    /** Once the first sender's records are gone, another may announce the name (a TV that changed address). */
    @Test fun aNameIsFreeAgainOnceItsRecordsExpire() {
        ingestFrom("192.168.1.31", salon(ttl = 120))
        clock.advance(121_000)
        cache.tick()
        val s = (ingestFrom("192.168.1.32", salon(address = "192.168.1.32")).single() as ServiceEvent.Found).service
        assertEquals(listOf("192.168.1.32"), s.addresses)
    }

    /** CAST-02, DISC-01: loopback and unspecified addresses never, and only what the caller's filter accepts. */
    @Test fun unusableOrRefusedAddressesAreIgnored() {
        assertTrue(ingestFrom("192.168.1.31", salon(address = "127.0.0.1")).isEmpty())
        assertTrue(ingestFrom("192.168.1.31", salon(address = "0.0.0.0")).isEmpty())
        val target = DnsName.of("abc.local")
        assertTrue(ingestFrom("192.168.1.31", listOf(DnsRecord.Aaaa(target, 120, false, "::1"))).isEmpty())
        assertTrue(ingestFrom("192.168.1.31", salon(address = "93.184.216.34")) { it.startsWith("192.168.1.") }.isEmpty())
        assertTrue(cache.services().isEmpty())
        val found = ingestFrom("192.168.1.31", salon()) { it.startsWith("192.168.1.") }
        assertEquals(listOf("192.168.1.31"), (found.single() as ServiceEvent.Found).service.addresses)
    }

    /** DISC-02: TTLs are capped at 75 minutes. */
    @Test fun ttlsAreCapped() {
        ingest(salon(ttl = 4_000_000_000, hostTtl = 4_000_000_000))
        clock.advance(MdnsCache.MAX_TTL_SECONDS * 1000 - 1)
        assertTrue(cache.tick().isEmpty())
        clock.advance(1)
        assertTrue(cache.tick().single() is ServiceEvent.Lost)
    }

    /** DISC-02: a flood of records keeps the cache bounded; what came last is kept. */
    @Test fun theCacheIsBounded() {
        val flood = DnsName.of("flood.local")
        repeat(10) { p ->
            val records = (0 until 500).map { i -> DnsRecord.A(flood, 4500, false, "10.${p}.${i / 256}.${i % 256}") }
            ingestFrom("192.168.1.66", records)
        }
        ingestFrom("192.168.1.31", salon())
        assertEquals(1, cache.services().size)
        assertTrue(cache.size <= MdnsCache.MAX_ENTRIES)
    }

    /**
     * CAST-01 (b): a flood never pushes another sender's live records out, so it cannot free a TV's names for the
     * flooder to take: from one sender or from many, the TV's records stay bound to it.
     */
    @Test fun aFloodCannotEvictAnotherSendersRecords() {
        val tv = "192.168.1.31"
        ingestFrom(tv, salon())
        val inst = Mdns.GoogleCast.child("Salon")
        for (sender in 0 until 20) {
            val junk = (0 until 400).map { i -> DnsRecord.A(DnsName.of("f$sender-$i.local"), 4500, false, "192.168.1.${100 + sender}") }
            ingestFrom("192.168.1.${100 + sender}", junk)
        }
        assertTrue(cache.size <= MdnsCache.MAX_ENTRIES)
        val evil = DnsName.of("evil.local")
        ingestFrom("192.168.1.66", listOf(DnsRecord.Srv(inst, 120, false, 0, 0, 8009, evil), DnsRecord.A(evil, 120, false, "192.168.1.66")))
        val s = cache.services().single()
        assertEquals(listOf(tv), s.addresses)
        assertEquals(DnsName.of("abc.local"), s.host)
    }

    /**
     * A TV back at another address (rebooted, new DHCP lease) is followed within seconds: its records with the
     * cache-flush bit from the new address challenge the old one, which is asked and stays silent.
     */
    @Test fun aTvBackAtAnotherAddressIsFollowedWhenTheOldOneIsSilent() {
        ingestFrom("192.168.1.31", salon())
        clock.advance(10_000)
        val moved = salon(address = "192.168.1.32")
        assertTrue(ingestFrom("192.168.1.32", moved).isEmpty())
        assertEquals(setOf("192.168.1.31"), cache.challengeQueries().map { it.first }.toSet())
        clock.advance(1_000)
        assertTrue(cache.tick().isEmpty())
        clock.advance(1_000)
        val s = (cache.tick().single() as ServiceEvent.Updated).service
        assertEquals(listOf("192.168.1.32"), s.addresses)
        // From then on the name is the new address's: its own refreshes are taken, the old one is gone.
        clock.advance(5_000)
        ingestFrom("192.168.1.32", salon(TxtRecord.of("id=abc", "fn=Salon", "st=1"), address = "192.168.1.32"))
        assertEquals("1", cache.services().single().txt.string("st"))
        clock.advance(200_000)
        ingestFrom("192.168.1.32", salon(address = "192.168.1.32"))
        assertEquals(listOf("192.168.1.32"), cache.services().single().addresses)
    }
}

