package com.allcast.cast

import com.allcast.cast.AndroidCastNetwork.Companion.Lan
import com.allcast.cast.CastControllerTest.FakeConnection
import com.allcast.cast.CastControllerTest.FakeHost
import com.allcast.cast.CastControllerTest.FakeProtocol
import com.allcast.discovery.HotspotLink
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.ScreenSource
import com.allcast.protocol.airplay.SocketFactory
import com.allcast.protocol.googlecast.MirrorSession
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A cast to a TV connected to the phone's own hotspot: when it goes through it, and where its sockets leave from. */
@OptIn(ExperimentalCoroutinesApi::class)
class HotspotCastNetworkTest {
    private fun ip(s: String): InetAddress = InetAddress.getByName(s)
    private fun hotspot(address: String, prefix: Int = 24) = HotspotLink("ap0", ip(address) as Inet4Address, prefix)

    private val wifi = Lan("Wi-Fi", listOf(ip("192.168.1.10") to 24), default = false)
    private val ethernet = Lan("Ethernet", listOf(ip("10.0.0.5") to 24), default = true)

    /** The network chosen for [peer], and whether the hotspot was looked for. */
    private fun chosen(lans: List<Lan<String>>, peer: String?, hotspot: HotspotLink?): Pair<String?, Boolean> {
        var looked = false
        val r = AndroidCastNetwork.choose(lans, peer?.let(::ip), { looked = true; hotspot }, { "hotspot" }) { it.network }
        return r to looked
    }

    @Test fun aTvOnTheHotspotGoesThroughIt() {
        val h = hotspot("192.168.43.1")
        assertEquals("hotspot" to true, chosen(emptyList(), "192.168.43.20", h))
        assertEquals("hotspot" to true, chosen(listOf(wifi, ethernet), "192.168.43.20", h))
    }

    /** On the Wi-Fi, all is as it was: the TV's own subnet, and the hotspot is not even looked for. */
    @Test fun aTvOnTheWifiGoesThroughTheWifi() {
        val h = hotspot("192.168.43.1")
        assertEquals("Wi-Fi" to false, chosen(listOf(ethernet, wifi), "192.168.1.20", h))
        assertEquals("Ethernet" to false, chosen(listOf(wifi, ethernet), null, h))
        // On another subnet of the home network: the default network, never the hotspot.
        assertEquals("Ethernet" to true, chosen(listOf(wifi, ethernet), "192.168.20.5", h))
        assertEquals("Wi-Fi" to true, chosen(listOf(wifi), "192.168.20.5", null))
    }

    @Test fun aTvElsewhereNeverGoesThroughTheHotspot() {
        assertNull(chosen(emptyList(), "192.168.1.20", hotspot("192.168.43.1")).first)
        assertNull(chosen(emptyList(), null, hotspot("192.168.43.1")).first)
        assertNull(chosen(emptyList(), "192.168.43.20", null).first)
    }

    /** LanExit's rules, with the hotspot's prefix: its devices pass, the phone itself and public addresses never do. */
    @Test fun theLastCheckStaysAsStrict() {
        val net = HotspotCastNetwork(hotspot("192.168.43.1"))
        assertNull(LanExit.refusal("192.168.43.20", net, null))
        for (host in listOf("192.168.43.1", "8.8.8.8", "2a01:e0a::20", "127.0.0.1", "224.0.0.251", "0.0.0.0", "tv.local")) {
            assertTrue(host, LanExit.refusal(host, net, null) is CastError.NotOnLan)
        }
        assertEquals("hotspot 192.168.43.1/24", net.toString())
    }

    /** Both protocols' sockets leave from the phone's address on the hotspot, whatever Wi-Fi address they were given. */
    @Test fun everySocketLeavesFromTheHotspotsAddress() {
        val net = HotspotCastNetwork(hotspot("127.0.0.1", 24))
        ServerSocket(0, 5, ip("127.0.0.1")).use { server ->
            MirrorSession.openSocket("127.0.0.8", "127.0.0.1", server.localPort, net).use { assertEquals(ip("127.0.0.1"), it.localAddress) }
            val sockets = SocketFactory.on(net)
            sockets.datagram(ip("127.0.0.8")).use { assertEquals(ip("127.0.0.1"), it.localAddress) }
            sockets.connect("127.0.0.1", server.localPort, ip("127.0.0.8"), 2_000).use { assertEquals(ip("127.0.0.1"), it.localAddress) }
        }
    }

    /** The hotspot went off: no socket, rather than one that leaves by mobile data. */
    @Test fun offNoSocketOpens() {
        // TEST-NET-1 (RFC 5737): never an address of this machine.
        val net = HotspotCastNetwork(hotspot("192.0.2.1"))
        assertThrows(java.net.SocketException::class.java) { net.tcp() }
        assertThrows(java.net.SocketException::class.java) { MirrorSession.openSocket(null, "192.0.2.20", 9, net) }
        assertThrows(java.net.SocketException::class.java) { SocketFactory.on(net).datagram(null) }
    }

    /** What the protocols are told of the phone's address: the hotspot's for a TV on it, else the Wi-Fi's. */
    @Test fun theProtocolIsGivenThePhonesAddressOnTheHotspot() = runTest {
        suspend fun told(net: CastNetwork?): String? {
            var address: String? = null
            val host = FakeHost { testScheduler.currentTime }.also { it.net = net }
            val proto = FakeProtocol(behaviour = { ctx -> address = ctx.localAddress; CastResult.Ok(FakeConnection()) })
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val cast = CastController(host, CastRegistry(listOf(proto)), scope)
            val tv = Device("t", "TV", DeviceKind.Tv, listOf(Endpoint(Protocol.GoogleCast, "192.168.43.20", 8009, setOf(Capability.Mirror))))
            assertTrue(cast.startMirroring(tv, ScreenSource.WholeScreen))
            runCurrent()
            cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
            advanceUntilIdle()
            assertFalse(address == null)
            scope.cancel()
            return address
        }
        assertEquals("192.168.43.1", told(HotspotCastNetwork(hotspot("192.168.43.1"))))
        assertEquals("192.168.1.10", told(null))
    }

    /** The hotspot off, its TV is not looked for by mobile data (no network) nor on a Wi-Fi it is not on. */
    @Test fun aHotspotsTvKeepsItsHotspotUntilItsAddressIsElsewhere() {
        fun wifi(address: String) = object : CastNetwork {
            override val linkAddresses = listOf(ip(address) to 24)
            override fun tcp() = java.net.Socket()
            override fun bind(socket: java.net.DatagramSocket) = Unit
        }
        val tvs = HotspotTvs()
        val tv = "192.168.43.20"
        assertNull(tvs.settle(tv, null))
        assertFalse(tv in tvs)
        val shared = HotspotCastNetwork(hotspot("192.168.43.1"))
        assertEquals(shared, tvs.settle(tv, shared))
        assertEquals(shared, tvs.settle(tv, null))
        assertEquals(shared, tvs.settle(tv, wifi("192.168.1.10")))
        assertTrue(tv in tvs)
        val own = wifi("192.168.43.7")
        assertEquals(own, tvs.settle(tv, own))
        assertFalse(tv in tvs)
    }
}
