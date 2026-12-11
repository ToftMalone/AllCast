package com.allcast

import com.allcast.ui.addip.Ipv4
import com.allcast.ui.addip.ipv4State
import org.junit.Assert.assertEquals
import org.junit.Test

/** The live check of the address typed on Ajout-IP. */
class AddIpValidationTest {
    @Test fun valid() {
        listOf("192.168.1.47", "10.0.0.1", "0.0.0.0", "255.255.255.255").forEach { assertEquals(it, Ipv4.Valid, ipv4State(it)) }
    }

    @Test fun stillBeingTyped() {
        listOf("1", "192.", "192.168", "192.168.1.", "192.168.1").forEach { assertEquals(it, Ipv4.Partial, ipv4State(it)) }
        assertEquals(Ipv4.Empty, ipv4State(""))
    }

    @Test fun invalid() {
        listOf("192.168.1.300", "192.168.1.47.5", ".1", "1..2", "192.168.01.4", "1234", "tv.local", "192.168.1.47:8009")
            .forEach { assertEquals(it, Ipv4.Invalid, ipv4State(it)) }
    }
}
