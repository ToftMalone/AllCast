package com.allcast.discovery

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The sockets' side of the network check: a refused bind, and the phone's own addresses. */
class LanSocketsTest {
    private val sink = object : LanSink {
        override fun onMdns(data: ByteArray, length: Int, legacyUnicast: Boolean, from: String?) = Unit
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
}
