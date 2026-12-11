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
 * TVs would (a Freebox Player over Cast, a Samsung over SSDP, its description, its REST answer and its transport
 * state), and the devices come out merged and ranked. Real time, with short intervals.
 */
class DiscoveryRunnerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val timing = DiscoveryRunner.Timing(
        mdnsFirstIntervalMs = 50, mdnsMaxIntervalMs = 200, ssdpBurstDelaysMs = listOf(50), ssdpRepeatMs = 500,
        tickMs = 20, transportPollMs = 60, liveWindowMs = 300,
    )
    private val runner = DiscoveryRunner({ System.nanoTime() / 1_000_000 }, { Locale.FRANCE }, timing)

    private val freeboxCast = serviceRecords(
        Mdns.GoogleCast, "Freebox-Player-POP-6a7b", "6a7b", 8009, "192.168.1.20",
        TxtRecord.of("id=6a7b8c9d00001111aaaa222233334444", "fn=Freebox Player", "md=Freebox Player POP", "ca=231941", "st=0"),
    )
    private val samsungLocation = "http://192.168.1.93:9197/dmr"

    /** Answers like the owner's network; records what was sent and fetched. */
    private inner class FakeLan(private val sink: LanSink, var transport: String = "PLAYING") : LanLink {
        val mdnsSent: MutableList<ByteArray> = Collections.synchronizedList(ArrayList())
        val ssdpSent: MutableList<String> = Collections.synchronizedList(ArrayList())
        val fetched: MutableList<String> = Collections.synchronizedList(ArrayList())
        @Volatile var closed = false

        override fun sendMdns(packet: ByteArray) {
            check(!closed)
            mdnsSent += packet
            val q = DnsCodec.parse(packet, packet.size)!!
            if (q.questions.any { it.name == Mdns.GoogleCast }) response(freeboxCast).let { sink.onMdns(it, it.size, true) }
        }

        override fun sendSsdp(packet: ByteArray) {
            check(!closed)
            val text = String(packet, Charsets.UTF_8)
            ssdpSent += text
            if (Ssdp.ST_MEDIA_RENDERER in text) {
                sink.onSsdp(Samples.ssdpResponse(samsungLocation, "uuid:0b1c2d3e-4f50-6172-8394-a5b6c7d8e9f0"), "192.168.1.93")
            }
        }

        override fun httpGet(url: String): String? {
            fetched += url
            return when (url) {
                samsungLocation -> Samples.SAMSUNG_DMR
                SamsungRest.url("192.168.1.93") -> Samples.SAMSUNG_ON
                else -> null
            }
        }

        override fun httpSoap(url: String, soapAction: String, body: String): String? {
            fetched += url
            return if (url == "http://192.168.1.93:9197/AVTransport/control") Samples.transportInfo(transport) else null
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
        await(what = "two devices, the Samsung busy") {
            runner.devices.value.size == 2 && runner.devices.value.any { it.state == DeviceState.Busy }
        }
        val devices = runner.devices.value
        // The idle Cast player first; the Samsung (DLNA renderer + REST answer, one card) is busy (DLNA PLAYING).
        assertEquals(listOf("Freebox Player", "Samsung QN90CA 50"), devices.map { it.name })
        assertEquals(DeviceState.Idle, devices[0].state)
        assertEquals(listOf(Protocol.Dlna), devices[1].protocols)
        assertEquals("Samsung", devices[1].manufacturer?.substringBefore(' '))
        val l = lan!!
        assertTrue(l.fetched.contains(SamsungRest.url("192.168.1.93")))
        // Every M-SEARCH target went out, and the mDNS queries carry the QU bit.
        assertTrue(Ssdp.SearchTargets.all { st -> l.ssdpSent.any { st in it } })
        assertTrue(DnsCodec.parse(l.mdnsSent.first(), l.mdnsSent.first().size)!!.questions.all { it.unicastResponse })
        await(what = "the end of the live window") { !runner.live.value }

        // The TV stops playing: the next poll makes it idle, and it stays behind the Cast player (fitness).
        l.transport = "STOPPED"
        await(what = "the Samsung idle") { runner.devices.value.none { it.state == DeviceState.Busy } }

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
}
