package com.allcast.discovery

import android.content.Context
import android.net.ConnectivityManager
import com.allcast.cast.AndroidCastNetwork
import com.allcast.model.WakeTarget
import com.allcast.stream.LocalServer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Sends Wake-on-LAN's magic packets ([WakeOnLan]) on the Wi-Fi (or Ethernet) network that holds the TV's subnet,
 * never through a VPN or mobile data: a socket bound to that network, broadcast allowed, each destination once per
 * burst, bursts at 0, 1 and 3 s. Needs only INTERNET and ACCESS_NETWORK_STATE (and Android 17's local network access,
 * without which the button is not shown). The MAC is used here and nowhere else.
 */
class AndroidWakeSender(context: Context) : WakeSender {
    private val app = context.applicationContext

    override suspend fun send(t: WakeTarget, round: Int): WakeSendResult = withContext(Dispatchers.IO) {
        val packet = WakeOnLan.packet(t.mac) ?: return@withContext WakeSendResult.Failed("not a MAC")
        val tv = LocalServer.ipv4Literal(t.host) ?: return@withContext WakeSendResult.NotSameNetwork
        val net = AndroidCastNetwork.find(app, t.host) ?: return@withContext WakeSendResult.NotSameNetwork
        val cm = app.getSystemService(ConnectivityManager::class.java)
            ?: return@withContext WakeSendResult.Failed("no ConnectivityManager")
        val link = cm.getLinkProperties(net.network)?.linkAddresses.orEmpty()
            .firstOrNull { it.address is Inet4Address && LocalServer.sameSubnet(it.address, it.prefixLength, tv) }
            ?: return@withContext WakeSendResult.NotSameNetwork
        val broadcast = WakeOnLan.broadcastOf(link.address.hostAddress ?: "", link.prefixLength)
        val destinations = WakeOnLan.destinations(t.host, broadcast)
        try {
            DatagramSocket().use { s ->
                net.network.bindSocket(s)
                s.broadcast = true
                var at = 0L
                for (burst in WakeOnLan.BurstsAtMs) {
                    delay(burst - at)
                    at = burst
                    for ((host, port) in destinations) {
                        s.send(DatagramPacket(packet, packet.size, InetAddress.getByName(host), port))
                    }
                }
            }
            WakeSendResult.Sent(destinations.size, WakeOnLan.BurstsAtMs.size)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            WakeSendResult.Failed(e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        }
    }
}
