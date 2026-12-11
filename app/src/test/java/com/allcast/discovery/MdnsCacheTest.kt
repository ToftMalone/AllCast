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
     * answers hold its PTR with more than half its TTL (§7.1). The querier browses every 60 s with known answers and
     * sends its follow-ups every second, as the runner does: the service must never be lost.
     */
    @Test fun serviceSurvivesSuppressedBrowseAnswers() = survives(browseEverySeconds = 60)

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
}
