package com.allcast.discovery

import com.allcast.model.WakeTarget

/**
 * Wake-on-LAN's magic packet and where it goes (pure). The packet is 6 × 0xFF then the MAC 16 times (102 bytes), sent
 * by UDP to port 9 (and 7, the other port receivers listen on) of the subnet's broadcast address, to the limited
 * broadcast 255.255.255.255 and straight to the TV's last address (its ARP entry may still be in the box). Nothing
 * leaves the local network.
 */
object WakeOnLan {
    const val PORT = 9
    const val ALT_PORT = 7
    const val LIMITED_BROADCAST = "255.255.255.255"

    /** The magic packet for [mac], null when it is not a MAC ([Macs.normalize]). */
    fun packet(mac: String): ByteArray? {
        val m = Macs.normalize(mac) ?: return null
        val bytes = m.split(':').map { it.toInt(16).toByte() }
        val out = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) out[i] = 0xFF.toByte()
        for (r in 0 until 16) for (i in 0 until 6) out[6 + r * 6 + i] = bytes[i]
        return out
    }

    /** The broadcast address of [ipv4]'s subnet of [prefix] bits; null for a /31, a /32, a /0 or no IPv4 address. */
    fun broadcastOf(ipv4: String, prefix: Int): String? {
        if (prefix <= 0 || prefix >= 31 || !ipv4.isIpv4()) return null
        val ip = ipv4.split('.').fold(0L) { acc, p -> (acc shl 8) or p.toLong() }
        val mask = (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val b = (ip or (mask.inv() and 0xFFFFFFFFL)) and 0xFFFFFFFFL
        return (3 downTo 0).joinToString(".") { ((b shr (it * 8)) and 0xFF).toString() }
    }

    /**
     * Where one burst goes, in order: the subnet's broadcast on 9 then 7 (when known), the limited broadcast on 9, the
     * TV's address on 9.
     */
    fun destinations(tvIp: String, subnetBroadcast: String?): List<Pair<String, Int>> = buildList {
        if (subnetBroadcast != null) {
            add(subnetBroadcast to PORT)
            add(subnetBroadcast to ALT_PORT)
        }
        add(LIMITED_BROADCAST to PORT)
        add(tvIp to PORT)
    }

    /** The bursts of one round, at these times (ms) from its start. */
    val BurstsAtMs = listOf(0L, 1_000L, 3_000L)
}

/** What sending a wake gave. */
sealed interface WakeSendResult {
    /** Sent: [destinations] addresses per burst, [bursts] bursts. */
    data class Sent(val destinations: Int, val bursts: Int) : WakeSendResult
    /** The phone has no Wi-Fi or Ethernet network on the TV's subnet. */
    data object NotSameNetwork : WakeSendResult
    /** The packets could not go out ([reason]: the exception, for the technical journal; never the MAC). */
    data class Failed(val reason: String) : WakeSendResult
}

/** Sends a wake's packets (AndroidWakeSender on the phone; a recorder in the tests). */
interface WakeSender {
    /** One round of bursts ([WakeOnLan.BurstsAtMs]) to [t]; [round] 0 first, 1 the second try. */
    suspend fun send(t: WakeTarget, round: Int): WakeSendResult
}
