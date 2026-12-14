package com.allcast.discovery

import org.junit.Assert.assertEquals
import org.junit.Test

/** The empty home screen's findings: each named only with evidence, in the order shown. */
class NetworkCheckTest {
    @Test fun aRefusedBindUnderAVpnIsCertainAndAlone() {
        for (m in MulticastCheck.entries) assertEquals(listOf(Finding.VpnBlocks), networkFindings(vpn = true, lanRefused = true, multicast = m))
    }

    @Test fun aRefusedBindWithoutAVpnFallsThrough() {
        assertEquals(listOf(Finding.Silent), networkFindings(vpn = false, lanRefused = true, multicast = MulticastCheck.Silent))
        assertEquals(emptyList<Finding>(), networkFindings(vpn = false, lanRefused = true, multicast = MulticastCheck.Unknown))
    }

    @Test fun someoneElseAnsweredMeansTheWifiLooksFineEvenWithAVpn() {
        assertEquals(listOf(Finding.LooksFine), networkFindings(vpn = false, lanRefused = false, multicast = MulticastCheck.Heard))
        assertEquals(listOf(Finding.LooksFine), networkFindings(vpn = true, lanRefused = false, multicast = MulticastCheck.Heard))
    }

    @Test fun silenceAndOnlyTheBoxComeAfterTheVpn() {
        assertEquals(listOf(Finding.Silent), networkFindings(false, false, MulticastCheck.Silent))
        assertEquals(listOf(Finding.VpnMay, Finding.Silent), networkFindings(true, false, MulticastCheck.Silent))
        assertEquals(listOf(Finding.GatewayOnly), networkFindings(false, false, MulticastCheck.GatewayOnly))
        assertEquals(listOf(Finding.VpnMay, Finding.GatewayOnly), networkFindings(true, false, MulticastCheck.GatewayOnly))
    }

    @Test fun notMeasuredYetSaysOnlyTheVpn() {
        assertEquals(emptyList<Finding>(), networkFindings(false, false, MulticastCheck.Unknown))
        assertEquals(listOf(Finding.VpnMay), networkFindings(true, false, MulticastCheck.Unknown))
    }
}
