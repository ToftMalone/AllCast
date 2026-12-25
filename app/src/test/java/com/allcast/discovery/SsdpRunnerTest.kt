package com.allcast.discovery

import com.allcast.model.TvPlatform
import java.util.Collections
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The runner's SSDP side on a fake network: searches out, a Roku answers, one GET of its device-info, journal lines. */
class SsdpRunnerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val timing = DiscoveryRunner.Timing(
        mdnsFirstIntervalMs = 50, mdnsMaxIntervalMs = 200, tickMs = 20, liveWindowMs = 300, ssdpAtMs = listOf(0), ssdpEveryMs = 10_000,
    )
    private val notes: MutableList<DiscoveryEngine.LanTvNote> = Collections.synchronizedList(ArrayList())
    private val runner = DiscoveryRunner({ System.nanoTime() / 1_000_000 }, { Locale.FRANCE }, timing) { notes += it }

    private inner class FakeLan(private val sink: LanSink) : LanLink {
        val ssdpSent: MutableList<String> = Collections.synchronizedList(ArrayList())
        val fetched: MutableList<String> = Collections.synchronizedList(ArrayList())

        override fun sendMdns(packet: ByteArray) {}

        override fun sendSsdp(packet: ByteArray) {
            val text = String(packet, Charsets.US_ASCII)
            ssdpSent += text
            if ("ST: roku:ecp" in text) {
                val reply = "HTTP/1.1 200 OK\r\nST: roku:ecp\r\nLOCATION: http://192.168.1.61:8060/\r\n\r\n".toByteArray()
                sink.onSsdp(reply, reply.size, "192.168.1.61")
                // The same answer again (UDP repeats): one TV, one journal line.
                sink.onSsdp(reply, reply.size, "192.168.1.61")
            }
        }

        override fun httpGet(url: String): String? {
            fetched += url
            return if (url == "http://192.168.1.61:8060/query/device-info") {
                "<device-info><user-device-name>Roku Chambre</user-device-name><is-tv>true</is-tv></device-info>"
            } else null
        }

        override fun close() {}
    }

    @After fun end() {
        runner.stop()
        scope.cancel()
    }

    private fun await(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 3_000
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @Test fun rokuIsFoundNamedAndJournaled() {
        var lan: FakeLan? = null
        runner.start(scope, gatewayIp = "192.168.1.254") { sink -> FakeLan(sink).also { lan = it } }
        await("the Roku named") { runner.devices.value.any { it.name == "Roku Chambre" } }
        val d = runner.devices.value.single()
        assertEquals(TvPlatform.Roku, d.platform)
        assertTrue(d.mirrorsThroughSystem)
        assertEquals(3, lan!!.ssdpSent.size)
        assertEquals(listOf("http://192.168.1.61:8060/query/device-info"), lan.fetched.distinct())
        // The two lines come from two threads, in either order.
        await("the journal") { notes.toList().let { l -> l.any { "description read" in it.detail } && l.any { "reply taken" in it.detail } } }
        assertEquals(1, notes.count { "reply taken" in it.detail })
        assertTrue(notes.none { "192.168" in it.detail || "192.168" in it.device })
    }
}
