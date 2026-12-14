package com.allcast.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeOnLanTest {
    @Test fun magicPacketLayout() {
        val p = WakeOnLan.packet("a0:b1:c2:d3:e4:f5")!!
        assertEquals(102, p.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), p[i])
        val mac = byteArrayOf(0xA0.toByte(), 0xB1.toByte(), 0xC2.toByte(), 0xD3.toByte(), 0xE4.toByte(), 0xF5.toByte())
        for (r in 0 until 16) for (i in 0 until 6) assertEquals(mac[i], p[6 + r * 6 + i])
    }

    @Test fun aBadMacGivesNoPacket() {
        assertNull(WakeOnLan.packet("not a mac"))
        assertNull(WakeOnLan.packet("A0:B1:C2:D3:E4"))
        assertNull(WakeOnLan.packet("00:00:00:00:00:00"))
    }

    @Test fun subnetBroadcast() {
        assertEquals("192.168.1.255", WakeOnLan.broadcastOf("192.168.1.10", 24))
        assertEquals("10.0.255.255", WakeOnLan.broadcastOf("10.0.3.7", 16))
        assertEquals("192.168.1.255", WakeOnLan.broadcastOf("192.168.0.10", 23))
        assertNull(WakeOnLan.broadcastOf("192.168.1.10", 31))
        assertNull(WakeOnLan.broadcastOf("192.168.1.10", 32))
        assertNull(WakeOnLan.broadcastOf("192.168.1.10", 0))
        assertNull(WakeOnLan.broadcastOf("fe80::1", 64))
    }

    @Test fun destinationsInOrder() {
        assertEquals(
            listOf("192.168.1.255" to 9, "192.168.1.255" to 7, "255.255.255.255" to 9, "192.168.1.50" to 9),
            WakeOnLan.destinations("192.168.1.50", "192.168.1.255"),
        )
        assertEquals(listOf("255.255.255.255" to 9, "192.168.1.50" to 9), WakeOnLan.destinations("192.168.1.50", null))
    }
}
