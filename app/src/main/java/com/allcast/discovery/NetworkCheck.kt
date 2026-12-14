package com.allcast.discovery

/**
 * Whether multicast reaches anyone on the Wi-Fi, as discovery measures it ([DiscoveryRunner]): the mDNS answers that
 * come from other addresses than the phone's, to its probes ([Mdns.probeQuery]) or to anything else.
 */
enum class MulticastCheck {
    /** Not measured yet (searching, no link, no query socket), or measured anew after a refresh. */
    Unknown,
    /** Another device than the box answered: multicast between devices works. True for the rest of the run. */
    Heard,
    /** After the probes and the search window, only the box (the gateway) answered: a guest network, client isolation. */
    GatewayOnly,
    /** After the probes and the search window, nothing answered at all. */
    Silent,
}

/** What the home screen says when nothing is found (« What Allcast checked »), each with its evidence. */
enum class Finding {
    /** A VPN is on and Android refused to bind Allcast's sockets to the Wi-Fi: certain. */
    VpnBlocks,
    /** A VPN is on: it may hide the TVs (only suspected). */
    VpnMay,
    /** Nothing answered the mDNS search on this Wi-Fi. */
    Silent,
    /** Only the box answered. */
    GatewayOnly,
    /** Other devices answer: the Wi-Fi works between devices; the TV itself is the question. */
    LooksFine,
}

/**
 * The findings, in the order shown, from what discovery measured: [vpn] a VPN applies to Allcast, [lanRefused]
 * Android refused to bind its sockets to the Wi-Fi, [multicast] who answered. A cause is named only with evidence,
 * « may » where it is only suspected:
 * 1. a refused bind under a VPN: that alone (definitive);
 * 2. someone else answered: the Wi-Fi looks fine (the VPN, if any, is not the cause, so it is not mentioned);
 * 3. nothing answered: the VPN first if any, then « nothing answered »;
 * 4. only the box answered: the VPN first if any, then « only the box »;
 * 5. not measured yet: the VPN if any, else nothing (the page keeps its usual tip).
 * « Not connected to a Wi-Fi » is a home screen of its own, not a finding.
 */
fun networkFindings(vpn: Boolean, lanRefused: Boolean, multicast: MulticastCheck): List<Finding> {
    if (lanRefused && vpn) return listOf(Finding.VpnBlocks)
    val maybeVpn = if (vpn) listOf(Finding.VpnMay) else emptyList()
    return when (multicast) {
        MulticastCheck.Heard -> listOf(Finding.LooksFine)
        MulticastCheck.Silent -> maybeVpn + Finding.Silent
        MulticastCheck.GatewayOnly -> maybeVpn + Finding.GatewayOnly
        MulticastCheck.Unknown -> maybeVpn
    }
}
