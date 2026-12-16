package com.allcast.discovery

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sockets' side of the network check: a refused bind, and the phone's own addresses. */
class LanSocketsTest {
    private val sink = object : LanSink {
        override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String?, announced: (String) -> Boolean) = Unit
    }

    /**
     * Android refusing to bind the sockets to the Wi-Fi (a VPN without local access) leaves no query socket: the
     * probes cannot go out, so the check must not conclude « nothing answered » ([LanLink.canQuery] false).
     */
    @Test fun aRefusedBindLeavesNoQuerySocketAndSaysSo() {
        val lan = LanSockets.open(null, { throw SecurityException("EPERM") }, LanHttp(), sink)
        try {
            assertTrue(lan.bindRefused)
            assertFalse(lan.canQuery)
        } finally {
            lan.close()
        }
    }

    @Test fun anOpenQuerySocketCanQuery() {
        val lan = LanSockets.open(null, { }, LanHttp(), sink)
        try {
            assertFalse(lan.bindRefused)
            assertTrue(lan.canQuery)
        } finally {
            lan.close()
        }
    }

    @Test fun thePhonesOwnAddressesAreRecognised() {
        assertTrue(LanSockets.isLocalAddress(InetAddress.getByName("127.0.0.1")))
        // TEST-NET-1 (RFC 5737): never a local interface's.
        assertFalse(LanSockets.isLocalAddress(InetAddress.getByName("192.0.2.77")))
    }

    /** DISC-04 / LS-6: only the Wi-Fi network's own link counts, never another private network, loopback or the like. */
    @Test fun theLinkIsTheNetworksPrefixesOnly() {
        fun ip(s: String) = InetAddress.getByName(s)
        val link = LinkPrefixes(listOf(ip("192.168.1.42") to 24, ip("fe80::1234") to 64, ip("127.0.0.1") to 8))
        assertTrue(ip("192.168.1.20") in link)
        assertTrue(ip("192.168.1.254") in link)
        assertTrue(ip("fe80::abcd") in link)
        assertFalse(ip("192.168.2.20") in link) // another routed subnet
        assertFalse(ip("10.0.0.5") in link)
        assertFalse(ip("100.64.0.1") in link)
        assertFalse(ip("127.0.0.1") in link) // a loopback prefix is never the link
        assertFalse(ip("0.0.0.0") in link)
        assertFalse(ip("224.0.0.251") in link)
        assertFalse(ip("192.168.1.20") in LinkPrefixes.None) // the network's addresses unknown: nothing is
        val odd = LinkPrefixes(listOf(ip("10.1.2.3") to 20))
        assertTrue(ip("10.1.15.200") in odd)
        assertFalse(ip("10.1.16.1") in odd)
    }

    @Test fun literalsOnly() {
        assertEquals(InetAddress.getByName("192.168.1.20"), LanAddress.parseLiteral("192.168.1.20"))
        assertEquals(InetAddress.getByName("fe80::1"), LanAddress.parseLiteral("[fe80::1%wlan0]"))
        assertNull(LanAddress.parseLiteral("tv.local"))
        assertNull(LanAddress.parseLiteral("localhost"))
    }

    private fun addr(s: String) = InetAddress.getByName(s)

    /**
     * CAST-01 / AIRPLAY-1: an address of the Wi-Fi's link is taken only from its own sender (no record can put a TV's
     * address next to an attacker's); an address on another local subnet (a TV behind an mDNS gateway) is taken; a
     * public address, the phone's own or a loopback never is.
     */
    @Test fun anOnLinkAddressIsTakenOnlyFromItsOwnSender() {
        val link = LinkPrefixes(listOf(addr("192.168.1.42") to 24))
        val phone = addr("192.168.1.42")
        val mine = { a: InetAddress, _: String -> a == phone }
        val tv = addr("192.168.1.20")
        val attacker = addr("192.168.1.66")
        assertTrue(LanSockets.announcedBy("192.168.1.20", tv, link, mine))
        assertFalse(LanSockets.announcedBy("192.168.1.20", attacker, link, mine))
        assertTrue(LanSockets.announcedBy("192.168.1.66", attacker, link, mine))
        // Relayed by the box from an IoT VLAN.
        assertTrue(LanSockets.announcedBy("192.168.20.5", addr("192.168.1.1"), link, mine))
        assertTrue(LanSockets.announcedBy("10.0.3.7", addr("192.168.1.1"), link, mine))
        assertFalse(LanSockets.announcedBy("8.8.8.8", addr("192.168.1.1"), link, mine))
        assertFalse(LanSockets.announcedBy("192.168.1.42", phone, link, mine))
        assertFalse(LanSockets.announcedBy("127.0.0.1", tv, link, mine))
        assertFalse(LanSockets.announcedBy("224.0.0.251", tv, link, mine))
        assertTrue(LanSockets.announcedBy("fe80::1234", tv, link, mine))
        assertTrue(LanSockets.announcedBy("fd00::5", tv, link, mine))
        assertFalse(LanSockets.announcedBy("2001:db8::5", tv, link, mine))
        assertFalse(LanSockets.announcedBy("tv.local", tv, link, mine))
    }
}

