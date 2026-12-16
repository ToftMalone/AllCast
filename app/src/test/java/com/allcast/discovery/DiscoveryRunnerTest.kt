package com.allcast.discovery

import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import java.util.Collections
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The runner's pipeline end to end, on a fake network: queries go out on schedule, the fake answers as the owner's
 * TVs would (a Freebox Player over Cast, a Samsung over AirPlay and its REST answer), and the devices come out
 * merged and ranked. Real time, with short intervals.
 */
class DiscoveryRunnerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val timing = DiscoveryRunner.Timing(
        mdnsFirstIntervalMs = 50, mdnsMaxIntervalMs = 200, tickMs = 20, liveWindowMs = 300,
    )
    private val runner = DiscoveryRunner({ System.nanoTime() / 1_000_000 }, { Locale.FRANCE }, timing)

    private val freeboxCast = serviceRecords(
        Mdns.GoogleCast, "Freebox-Player-POP-6a7b", "6a7b", 8009, "192.168.1.20",
        TxtRecord.of("id=6a7b8c9d00001111aaaa222233334444", "fn=Freebox Player", "md=Freebox Player POP", "ca=231941", "st=0"),
    )
    private val samsungAirPlay = serviceRecords(
        Mdns.AirPlay, "[TV] Samsung QN90CA 50", "Samsung", 7000, "192.168.1.93",
        TxtRecord.of("deviceid=BC:45:5B:AE:0A:4C", "features=0x7F8AD0,0xB8BCF46", "flags=0x4", "manufacturer=Samsung", "model=QN50QN90CA"),
    )
    private val samsungStandby = Samples.SAMSUNG_ON.replace("\"PowerState\": \"on\"", "\"PowerState\": \"standby\"")

    /** Answers like the owner's network; records what was sent and fetched. */
    private inner class FakeLan(private val sink: LanSink) : LanLink {
        val mdnsSent: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
        val fetched: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var closed = false

        override fun sendMdns(packet: ByteArray) {
            check(!closed)
            mdnsSent += packet
            val q = DnsCodec.parse(packet, packet.size)!!
            if (q.questions.any { it.name == Mdns.GoogleCast }) response(freeboxCast).let { sink.onMdns(it, it.size, true) }
            if (q.questions.any { it.name == Mdns.AirPlay }) response(samsungAirPlay).let { sink.onMdns(it, it.size, true) }
        }

        override fun httpGet(url: String): String? {
            fetched += url
            return when (url) {
                SamsungRest.url("192.168.1.93") -> samsungStandby
                else -> null
            }
        }

        override fun close() { closed = true }
    }

    @After fun end() {
        runner.stop()
        scope.cancel()
    }

    private fun await(timeoutMs: Long = 3_000, what: String = "condition", cond: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @Test fun findsMergesAndRanksTheNetworksDevices() {
        var lan: FakeLan? = null
        runner.start(scope, gatewayIp = "192.168.1.254") { sink -> FakeLan(sink).also { lan = it } }
        assertTrue(runner.live.value)
        await(what = "two devices, the Samsung in standby") {
            runner.devices.value.size == 2 && runner.devices.value.any { it.state == DeviceState.Standby }
        }
        val devices = runner.devices.value
        // The idle Cast player first; the Samsung (AirPlay + REST answer, one card) in standby (its PowerState).
        assertEquals(listOf("Freebox Player", "Samsung QN90CA 50"), devices.map { it.name })
        assertEquals(DeviceState.Idle, devices[0].state)
        assertEquals(listOf(Protocol.AirPlay), devices[1].protocols)
        assertEquals("QN50QN90CAFXZC", devices[1].model)
        val l = lan!!
        assertTrue(l.fetched.contains(SamsungRest.url("192.168.1.93")))
        // The mDNS queries carry the QU bit.
        assertTrue(DnsCodec.parse(l.mdnsSent.first(), l.mdnsSent.first().size)!!.questions.all { it.unicastResponse })
        await(what = "the end of the live window") { !runner.live.value }

        runner.stop()
        assertTrue(l.closed)
        assertFalse(runner.live.value)
        val sent = l.mdnsSent.size
        Thread.sleep(150)
        assertEquals(sent, l.mdnsSent.size) // nothing goes out once stopped
    }

    @Test fun refreshStartsTheQueriesAgain() {
        var lan: FakeLan? = null
        runner.start(scope, null) { sink -> FakeLan(sink).also { lan = it } }
        await(what = "the end of the live window") { lan != null && !runner.live.value }
        val l = lan!!
        val before = l.mdnsSent.size
        runner.refresh()
        assertTrue(runner.live.value)
        await(what = "a query right after the refresh") { l.mdnsSent.size > before }
    }

    @Test fun withoutTheLocalNetworkOnlyWifiDirectFinds() {
        runner.start(scope, null, openLink = null)
        runner.onMiracastPeers(listOf(MiracastPeer("[TV] Cuisine", "aa:bb:cc:dd:ee:01", "7-0050F204-1", WfdRole.PrimarySink, true)))
        val d = runner.devices.value.single()
        assertEquals("Cuisine", d.name)
        assertEquals(listOf(Protocol.Miracast), d.protocols)
        assertEquals(DeviceState.Idle, d.state)
    }

    @Test fun aNewStartForgetsTheLastNetwork() {
        runner.start(scope, null) { sink -> FakeLan(sink) }
        await(what = "devices") { runner.devices.value.isNotEmpty() }
        runner.start(scope, null, openLink = null)
        assertTrue(runner.devices.value.isEmpty())
    }

    @Test fun aRestartOnTheSameNetworkKeepsTheListUntilFoundAgain() {
        runner.start(scope, "192.168.1.254") { sink -> FakeLan(sink) }
        await(what = "two devices") { runner.devices.value.size == 2 }
        val before = runner.devices.value.map { it.id }.toSet()
        runner.stop()
        // Back in the foreground: nothing answers yet, the list stays (no blank page meanwhile).
        runner.start(scope, "192.168.1.254", openLink = null, carry = true)
        assertEquals(before, runner.devices.value.map { it.id }.toSet())
        runner.tickOnce()
        assertEquals(before, runner.devices.value.map { it.id }.toSet())
        // Found again by the new run: one card each, not two.
        runner.start(scope, "192.168.1.254", carry = true) { sink -> FakeLan(sink) }
        await(what = "the devices found again") { runner.devices.value.size == 2 }
        Thread.sleep(100)
        assertEquals(before, runner.devices.value.map { it.id }.toSet())
    }

    @Test fun whatIsCarriedGoesOnceTheLiveWindowEnds() {
        runner.start(scope, null, openLink = null)
        runner.onMiracastPeers(listOf(MiracastPeer("[TV] Cuisine", "aa:bb:cc:dd:ee:01", "7-0050F204-1", WfdRole.PrimarySink, true)))
        assertEquals(1, runner.devices.value.size)
        runner.start(scope, null, openLink = null, carry = true)
        assertEquals(1, runner.devices.value.size)
        // liveWindowMs = 300: the housekeeping tick then publishes only what this run found (nothing).
        await(what = "the carried device dropped") { runner.devices.value.isEmpty() }
    }

    @Test fun startReturnsAtOnceWhileTheSocketsOpen() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val t0 = System.nanoTime()
        runner.start(scope, null) { sink -> gate.await(); FakeLan(sink) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        gate.countDown()
        assertTrue("start took $ms ms", ms < 200)
    }

    // The network check: who answers mDNS on the Wi-Fi (probes at 0, 40 and 90 ms here; the window is 300 ms).

    private val checkRunner = DiscoveryRunner(
        { System.nanoTime() / 1_000_000 }, { Locale.FRANCE },
        timing.copy(probeAtMs = listOf(0, 40, 90)),
    )

    /** Sends nothing back by itself: the test answers through [sink]. */
    private class QuietLan(val sink: LanSink, override val bindRefused: Boolean = false) : LanLink {
        val probes: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
        override fun sendMdns(packet: ByteArray) {
            val q = DnsCodec.parse(packet, packet.size)!!
            if (q.questions.any { it.name == Mdns.ServicesEnumeration }) probes += packet
        }
        override fun httpGet(url: String): String? = null
        override fun close() = Unit
    }

    private val anyResponse = response(freeboxCast)

    private fun startCheck(refused: Boolean = false): QuietLan {
        var lan: QuietLan? = null
        checkRunner.start(scope, gatewayIp = "192.168.1.254") { sink -> QuietLan(sink, refused).also { lan = it } }
        await(what = "the link") { lan != null }
        return lan!!
    }

    @After fun endCheck() = checkRunner.stop()

    @Test fun probesAskTheServiceEnumerationWithQuThreeTimes() {
        val lan = startCheck()
        await(what = "three probes") { lan.probes.size == 3 }
        Thread.sleep(150)
        assertEquals(3, lan.probes.size)
        val q = DnsCodec.parse(lan.probes.first())!!.questions.single()
        assertEquals(Mdns.ServicesEnumeration, q.name)
        assertEquals(DnsType.PTR, q.type)
        assertTrue(q.unicastResponse)
    }

    @Test fun anotherHostAnsweringMeansHeard() {
        val lan = startCheck()
        lan.sink.onMdns(anyResponse, anyResponse.size, true, from = "192.168.1.20")
        checkRunner.tickOnce()
        assertEquals(MulticastCheck.Heard, checkRunner.multicast.value)
    }

    @Test fun onlyTheGatewayMeansGatewayOnlyAfterTheWindow() {
        val lan = startCheck()
        lan.sink.onMdns(anyResponse, anyResponse.size, false, from = "192.168.1.254")
        checkRunner.tickOnce()
        assertEquals(MulticastCheck.Unknown, checkRunner.multicast.value)
        await(what = "the verdict") { checkRunner.tickOnce(); checkRunner.multicast.value != MulticastCheck.Unknown }
        assertEquals(MulticastCheck.GatewayOnly, checkRunner.multicast.value)
        assertTrue(checkRunner.multicastDetail(), checkRunner.multicastDetail().contains("box answered"))
    }

    @Test fun nothingMeansSilentAfterTheWindowOnlyAndRefreshAsksAgain() {
        val lan = startCheck()
        checkRunner.tickOnce()
        assertEquals(MulticastCheck.Unknown, checkRunner.multicast.value)
        await(what = "the verdict") { checkRunner.tickOnce(); checkRunner.multicast.value != MulticastCheck.Unknown }
        assertEquals(MulticastCheck.Silent, checkRunner.multicast.value)
        assertEquals("mdns: silent after 3 probes", checkRunner.multicastDetail())
        val before = lan.probes.size
        checkRunner.refresh()
        assertEquals(MulticastCheck.Unknown, checkRunner.multicast.value)
        checkRunner.tickOnce()
        assertEquals(MulticastCheck.Unknown, checkRunner.multicast.value)
        await(what = "new probes") { lan.probes.size >= before + 3 }
    }

    @Test fun anUnknownSenderOrAQueryNeverCounts() {
        val lan = startCheck()
        // An unknown sender comes as null (the phone's own packets never get here); another querier's packet is no answer.
        lan.sink.onMdns(anyResponse, anyResponse.size, true, from = null)
        val query = Mdns.probeQuery(id = 1)
        lan.sink.onMdns(query, query.size, false, from = "192.168.1.30")
        await(what = "the verdict") { checkRunner.tickOnce(); checkRunner.multicast.value != MulticastCheck.Unknown }
        assertEquals(MulticastCheck.Silent, checkRunner.multicast.value)
    }

    @Test fun aRefusedBindIsSaid() {
        startCheck(refused = true)
        await(what = "lanRefused") { checkRunner.lanRefused.value }
    }
}
