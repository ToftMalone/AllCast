package com.allcast.cast

import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The exit point of « nothing leaves the local network » (DISC-01, CAST-02): what a connection may reach. */
class LanExitTest {
    private fun wifi(vararg prefixes: Pair<String, Int>) = object : CastNetwork {
        override fun tcp() = Socket()
        override fun bind(socket: DatagramSocket) = Unit
        override val linkAddresses = prefixes.map { (a, len) -> InetAddress.getByName(a) to len }
    }

    private fun refused(host: String, network: CastNetwork?, phone: String? = "192.168.1.10") =
        LanExit.refusal(host, network, phone).also { assertTrue("$host: $it", it == null || it is CastError.NotOnLan) } != null

    @Test fun aDeviceOnTheWifiSubnetPasses() {
        val net = wifi("192.168.1.10" to 24, "fe80::1" to 64, "2a01:e0a::10" to 64)
        assertNull(LanExit.refusal("192.168.1.20", net, "192.168.1.10"))
        assertNull(LanExit.refusal("192.168.1.254", net, "192.168.1.10"))
        assertNull(LanExit.refusal("fe80::abcd%wlan0", net, "192.168.1.10"))
        assertNull(LanExit.refusal("[2a01:e0a::20]", net, "192.168.1.10"))
    }

    @Test fun nothingOffTheLocalNetworkIsReached() {
        val net = wifi("192.168.1.10" to 24, "2a01:e0a::10" to 64)
        for (host in listOf(
            "8.8.8.8", "127.0.0.1", "0.0.0.0", "224.0.0.251", "192.168.1.10",
            "::1", "::", "::ffff:127.0.0.1", "2a01:e0b::20", "tv.local", "localhost", "",
        )) assertTrue(host, refused(host, net))
    }

    /** A TV on another subnet of the home network (an IoT VLAN behind an mDNS gateway) is still reached. */
    @Test fun aTvOnAnotherLocalSubnetPasses() {
        val net = wifi("192.168.1.10" to 24)
        assertNull(LanExit.refusal("192.168.20.5", net, "192.168.1.10"))
        assertNull(LanExit.refusal("10.0.0.5", net, "192.168.1.10"))
    }

    /** CAST-02: an address of the phone itself on another interface (a VPN, the hotspot) is never reached. */
    @Test fun thePhonesOtherInterfacesAreRefused() {
        val was = LanExit.mine
        try {
            LanExit.mine = { it == InetAddress.getByName("10.8.0.2") || it == InetAddress.getByName("192.168.43.1") }
            for (net in listOf(null, wifi(), wifi("192.168.1.10" to 24))) {
                assertTrue(refused("10.8.0.2", net))
                assertTrue(refused("192.168.43.1", net))
                assertNull(LanExit.refusal("192.168.1.20", net, "192.168.1.10"))
            }
        } finally {
            LanExit.mine = was
        }
    }

    @Test fun withoutTheWifisPrefixesOnlyLocalAddressesPass() {
        assertNull(LanExit.refusal("192.168.1.20", null, "192.168.1.10"))
        assertNull(LanExit.refusal("10.0.0.5", wifi(), "192.168.1.10"))
        for (host in listOf("8.8.8.8", "127.0.0.1", "192.168.1.10", "0.0.0.0", "::1", "tv.local")) assertTrue(host, refused(host, null))
    }
}
