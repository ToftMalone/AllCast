package com.allcast.discovery

import java.net.BindException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Finding the phone's own hotspot among its interfaces, as phones list them, and the sockets that leave by it only. */
class HotspotTest {
    private fun ip(s: String): InetAddress = InetAddress.getByName(s)

    /** One interface up, with its « address/prefix » list. */
    private fun up(name: String, vararg addresses: String) =
        Hotspot.Iface(name, addresses.map { a -> ip(a.substringBefore('/')) to a.substringAfter('/').toInt() })

    private fun hotspot(name: String, address: String, prefix: Int = 24) = HotspotLink(name, ip(address) as Inet4Address, prefix)

    private val lo = Hotspot.Iface("lo", listOf(ip("127.0.0.1") to 8, ip("::1") to 128), loopback = true)
    private val dummy = up("dummy0", "fe80::1c3d:aff:fe12:9/64")
    /** Mobile data as Qualcomm and MediaTek phones name it, with and without an IPv4 address of its own. */
    private val rmnet = up("rmnet_data2", "10.171.33.8/28", "fe80::7a:3/64")
    private val clat = up("v4-rmnet_data2", "192.0.0.4/32")
    private val ccmni = up("ccmni1", "10.45.12.77/8")
    private val wifi = up("wlan0", "192.168.1.23/24", "fe80::a/64", "2a01:e0a:1:2::23/64")

    @Test fun theAccessPointOfEachMakeIsFound() {
        // The Wi-Fi off (or read off), mobile data on: nothing but the hotspot has a private address of no network.
        val mobile = setOf("rmnet_data2", "ccmni1")
        val phones = listOf(
            // Pixel: a second Wi-Fi interface, or two bridged.
            listOf(lo, dummy, rmnet, clat, up("wlan1", "192.168.187.14/24", "fe80::b/64")) to hotspot("wlan1", "192.168.187.14"),
            listOf(lo, rmnet, up("wlan1", "fe80::1/64"), up("wlan2", "fe80::2/64"), up("ap_br_wlan2", "192.168.54.221/24")) to
                hotspot("ap_br_wlan2", "192.168.54.221"),
            // Samsung.
            listOf(lo, dummy, rmnet, up("swlan0", "192.168.216.85/24", "fe80::c/64")) to hotspot("swlan0", "192.168.216.85"),
            // MediaTek phones (Xiaomi, Oppo, vivo…).
            listOf(lo, ccmni, up("ap0", "192.168.43.1/24")) to hotspot("ap0", "192.168.43.1"),
            // Older Qualcomm ones, and those whose only radio turns into the access point.
            listOf(lo, rmnet, up("softap0", "192.168.43.1/24")) to hotspot("softap0", "192.168.43.1"),
            listOf(lo, rmnet, up("wlan0", "192.168.43.1/24")) to hotspot("wlan0", "192.168.43.1"),
            // Android picks another private range when 192.168 is taken.
            listOf(lo, up("ap0", "172.23.9.5/24")) to hotspot("ap0", "172.23.9.5"),
        )
        for ((interfaces, expected) in phones) {
            // The system says which one is shared, or says nothing.
            assertEquals(expected, Hotspot.choose(interfaces, mobile, setOf(expected.interfaceName)))
            assertEquals(expected, Hotspot.choose(interfaces, mobile, null))
        }
    }

    @Test fun theWifiThePhoneIsOnIsNoHotspot() {
        assertNull(Hotspot.choose(listOf(lo, dummy, rmnet, clat, wifi), setOf("wlan0", "rmnet_data2"), null))
        assertNull(Hotspot.choose(listOf(lo, rmnet, wifi), setOf("wlan0", "rmnet_data2"), emptySet()))
        // A second Wi-Fi network of the phone neither.
        assertNull(Hotspot.choose(listOf(wifi, up("wlan1", "192.168.1.24/24")), setOf("wlan0", "wlan1"), null))
        // Both at once: the hotspot, beside the Wi-Fi.
        val both = listOf(lo, wifi, up("ap0", "192.168.43.1/24"))
        assertEquals(hotspot("ap0", "192.168.43.1"), Hotspot.choose(both, setOf("wlan0"), null))
        assertEquals(hotspot("ap0", "192.168.43.1"), Hotspot.choose(both, setOf("wlan0"), setOf("ap0")))
    }

    @Test fun whatIsNoWifiHotspotIsNeverTaken() {
        val others = listOf(
            lo, dummy, rmnet, clat, ccmni,
            up("tun0", "10.8.0.2/24"), up("ppp0", "10.0.0.2/24"), up("ipsec1", "192.168.77.2/24"), up("wg0", "10.66.66.2/24"),
            up("p2p0", "192.168.49.1/24"), up("p2p-wlan0-0", "192.168.49.1/24"), up("p2p-p2p0-3", "192.168.49.1/24"),
            up("rndis0", "192.168.42.129/24"), up("usb0", "192.168.42.129/24"), up("ncm0", "192.168.42.129/24"),
            up("bt-pan", "192.168.44.1/24"), up("eth0", "192.168.5.2/24"), up("aware_data0", "192.168.60.1/24"),
        )
        assertNull(Hotspot.choose(others, emptySet(), null))
        // Even said to be shared: a computer at the end of a USB cable, not a TV.
        assertNull(Hotspot.choose(others, emptySet(), others.map { it.name }.toSet()))
    }

    @Test fun anInterfaceWithNoUsableAddressIsNotTaken() {
        fun none(i: Hotspot.Iface) = assertNull(i.toString(), Hotspot.choose(listOf(i), emptySet(), setOf(i.name)))
        none(up("ap0"))
        none(up("ap0", "fe80::1/64", "fd00::1/64"))
        none(up("ap0", "169.254.3.4/16"))
        // A public address, and prefixes that cannot be a hotspot's.
        none(up("ap0", "81.250.1.2/24"))
        none(up("ap0", "10.0.0.1/8"))
        none(up("ap0", "192.168.43.1/32"))
        none(up("ap0", "192.168.43.1/24").copy(up = false))
        none(up("ap0", "192.168.43.1/24").copy(pointToPoint = true))
    }

    /** Once the system says what it shares, an interface merely named like an access point is not taken. */
    @Test fun whatTheSystemSaysWins() {
        val ap = up("ap0", "192.168.43.1/24")
        assertNull(Hotspot.choose(listOf(ap), emptySet(), emptySet()))
        assertNull(Hotspot.choose(listOf(ap), emptySet(), setOf("rndis0")))
        // A maker's own name, which no list knows.
        val own = up("mlan7", "192.168.90.1/24")
        assertNull(Hotspot.choose(listOf(own), emptySet(), null))
        assertEquals(hotspot("mlan7", "192.168.90.1"), Hotspot.choose(listOf(own), emptySet(), setOf("mlan7")))
    }

    @Test fun onlyItsOwnPrefixIsOnTheHotspot() {
        val h = hotspot("ap0", "192.168.43.1")
        assertTrue(ip("192.168.43.20") in h)
        for (a in listOf("192.168.44.20", "192.168.1.20", "10.0.0.5", "8.8.8.8", "127.0.0.1", "224.0.0.251", "fe80::1")) assertFalse(a, ip(a) in h)
    }

    @Test fun theNeighbourAskedForTheRouteIsAnotherAddressOfThePrefix() {
        assertEquals(ip("192.168.43.2"), hotspot("ap0", "192.168.43.1").neighbour())
        assertEquals(ip("192.168.43.253"), hotspot("ap0", "192.168.43.254").neighbour())
        assertEquals(ip("192.168.43.2"), hotspot("ap0", "192.168.43.1", 30).neighbour())
        assertEquals(ip("192.168.43.1"), hotspot("ap0", "192.168.43.2", 30).neighbour())
        assertEquals(ip("172.20.10.13"), hotspot("ap0", "172.20.10.14", 28).neighbour())
    }

    /** The hotspot's address gone, no socket opens: nothing goes to another network in its place. */
    @Test fun offNoSocketLeavesByAnotherNetwork() {
        // TEST-NET-1 (RFC 5737): never an address of this machine.
        val gone = hotspot("ap0", "192.0.2.1")
        assertThrows(BindException::class.java) { gone.tcp() }
        DatagramSocket(null as java.net.SocketAddress?).use { s ->
            assertThrows(java.net.SocketException::class.java) { gone.bind(s) }
            assertFalse(s.isBound)
        }
    }

    @Test fun itsSocketsLeaveFromItsAddress() {
        val here = hotspot("lo", "127.0.0.1", 8)
        here.tcp().use { assertEquals(ip("127.0.0.1"), it.localAddress) }
        DatagramSocket(null as java.net.SocketAddress?).use { s ->
            here.bind(s)
            assertEquals(ip("127.0.0.1"), s.localAddress)
        }
        assertTrue(here.routed())
        // What goes to that prefix leaves from another address than the one asked for: as under a VPN.
        assertFalse(hotspot("lo", "127.0.0.9", 8).routed())
    }
}
