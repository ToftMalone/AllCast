package com.allcast.stream

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The address the server binds to (and the URLs name): the one on the TV's subnet, else the default network's. */
class LocalServerTest {
    private fun a(s: String) = InetAddress.getByName(s)
    private val wifi = LocalServer.Candidate(a("192.168.1.10"), 24, default = false)
    private val other = LocalServer.Candidate(a("10.0.0.5"), 8, default = true)

    @Test fun theTvsSubnetFirst() {
        assertEquals(a("192.168.1.10"), LocalServer.pick(listOf(other, wifi), a("192.168.1.132")))
        assertEquals(a("10.0.0.5"), LocalServer.pick(listOf(wifi, other), a("10.20.30.40")))
        // Unknown peer, or on none of them: the default network's, else the first.
        assertEquals(a("10.0.0.5"), LocalServer.pick(listOf(wifi, other), null))
        assertEquals(a("10.0.0.5"), LocalServer.pick(listOf(wifi, other), a("172.16.0.1")))
        assertEquals(a("192.168.1.10"), LocalServer.pick(listOf(wifi), null))
        assertNull(LocalServer.pick(emptyList(), a("192.168.1.132")))
    }

    /** The phone's own hotspot: its address for the TVs on it, never for one elsewhere, and after any Wi-Fi's. */
    @Test fun theHotspotsAddressServesItsOwnTvsOnly() {
        val hotspot = LocalServer.Candidate(a("192.168.43.1"), 24, default = false, hotspot = true)
        assertEquals(a("192.168.43.1"), LocalServer.pick(listOf(hotspot), a("192.168.43.20")))
        assertEquals(a("192.168.43.1"), LocalServer.pick(listOf(other, wifi, hotspot), a("192.168.43.20")))
        assertEquals(a("192.168.1.10"), LocalServer.pick(listOf(hotspot, wifi), a("192.168.1.132")))
        assertNull(LocalServer.pick(listOf(hotspot), a("192.168.1.132")))
        assertEquals(a("192.168.1.10"), LocalServer.pick(listOf(hotspot, wifi), a("172.16.0.1")))
        // No device named: the Wi-Fi's, the hotspot's when it is the only one.
        assertEquals(a("192.168.1.10"), LocalServer.pick(listOf(hotspot, wifi), null))
        assertEquals(a("10.0.0.5"), LocalServer.pick(listOf(hotspot, wifi, other), null))
        assertEquals(a("192.168.43.1"), LocalServer.pick(listOf(hotspot), null))
    }

    @Test fun subnets() {
        assertTrue(LocalServer.sameSubnet(a("192.168.1.10"), 24, a("192.168.1.255")))
        assertFalse(LocalServer.sameSubnet(a("192.168.1.10"), 24, a("192.168.2.1")))
        assertTrue(LocalServer.sameSubnet(a("192.168.1.10"), 23, a("192.168.0.1")))
        assertTrue(LocalServer.sameSubnet(a("192.168.1.10"), 32, a("192.168.1.10")))
        assertFalse(LocalServer.sameSubnet(a("192.168.1.10"), 0, a("192.168.1.10")))
    }

    @Test fun onlyLiteralsAreParsed() {
        assertEquals(a("192.168.1.132"), LocalServer.ipv4Literal("192.168.1.132"))
        assertNull(LocalServer.ipv4Literal("philips-tv.local"))
        assertNull(LocalServer.ipv4Literal("192.168.1.256"))
        assertNull(LocalServer.ipv4Literal("fe80::1"))
    }
}
