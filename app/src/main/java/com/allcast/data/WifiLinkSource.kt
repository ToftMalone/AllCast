package com.allcast.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import com.allcast.cast.AndroidCastNetwork
import com.allcast.model.WifiLink

/** Reads the phone's Wi-Fi link (WifiLink) on demand; null when the phone is not on a Wi-Fi. */
fun interface WifiLinkSource {
    /** The link of the Wi-Fi that reaches [peer] (a TV's address; null: the phone's Wi-Fi). */
    fun read(peer: String?): WifiLink?
}

/**
 * On the phone: the Wi-Fi network that reaches the TV (never a VPN, never mobile data), its WifiInfo as All Radio
 * Tools polls it (getConnectionInfo), or the network's own transportInfo when that one gives placeholders. Only the
 * signal, frequency, link speed and standard are read: no SSID, no BSSID, so no location permission is needed (only
 * ACCESS_WIFI_STATE). Nothing is kept. Null for a TV on the phone's own hotspot: the phone is its access point, and has no
 * link of its own to tell about there.
 */
class AndroidWifiLinkSource(context: Context) : WifiLinkSource {
    private val app = context.applicationContext

    override fun read(peer: String?): WifiLink? = runCatching {
        val net = AndroidCastNetwork.find(app, peer) as? AndroidCastNetwork ?: return null
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return null
        val caps = cm.getNetworkCapabilities(net.network) ?: return null
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val wifi = app.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val polled = wifi?.connectionInfo?.takeIf { WifiLink.valid(it.rssi, it.frequency) }
        val info = polled ?: (caps.transportInfo as? WifiInfo)?.takeIf { WifiLink.valid(it.rssi, it.frequency) } ?: return null
        WifiLink(
            rssiDbm = info.rssi,
            frequencyMhz = info.frequency,
            txMbps = WifiLink.linkSpeedOf(info.txLinkSpeedMbps, info.linkSpeed),
            standard = info.wifiStandard.takeIf { it > 0 },
        )
    }.getOrNull()
}
