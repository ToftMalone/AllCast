package com.allcast.discovery

import com.allcast.model.Device
import kotlinx.coroutines.flow.StateFlow

/** Whether Allcast can look for Miracast screens over Wi-Fi Direct, and if not, why. */
enum class WifiDirectAccess {
    Available,
    /** Android 13+: the « Appareils à proximité » permission (NEARBY_WIFI_DEVICES) is not granted. */
    NeedsNearbyPermission,
    /** Android 12/12L: Wi-Fi Direct scans need the precise location permission, which Allcast does not ask for. */
    NeedsLocation,
    /** The phone has no Wi-Fi Direct. */
    Unsupported,
}

/** Everything discovery tells the app, at one moment. Nothing in it outlives the process. */
data class DiscoverySnapshot(
    /** Ranked for mirroring ([DeviceRanker]): the first one is the « Recommandé » card. */
    val devices: List<Device> = emptyList(),
    /** The phone's Wi-Fi radio is on. */
    val wifiOn: Boolean = true,
    /** The Wi-Fi network's name, when Android lets Allcast read it (it needs the location permission): else null. */
    val ssid: String? = null,
    /** Still searching (the first seconds after a start or a refresh). */
    val live: Boolean = false,
    /** Android 17's local network access is granted (always true before Android 17). */
    val localNetwork: Boolean = true,
    val wifiDirect: WifiDirectAccess = WifiDirectAccess.Available,
    /** The phone is connected to a Wi-Fi network (true until known otherwise: no « not connected » at launch). */
    val wifiConnected: Boolean = true,
    /**
     * The phone's own hotspot is on: the TVs connected to it are searched, with the Wi-Fi's when the phone is on one
     * ([wifiOn] may be false: on many phones the Wi-Fi reads « off » while the hotspot runs).
     */
    val hotspot: Boolean = false,
    /** A VPN applies to Allcast (its default network is the VPN). */
    val vpn: Boolean = false,
    /** Android refused to bind discovery's sockets to the Wi-Fi (a VPN that allows no local network access). */
    val lanRefused: Boolean = false,
    /** Whether multicast reaches anyone on the Wi-Fi (the network check of the empty home screen). */
    val multicast: MulticastCheck = MulticastCheck.Unknown,
)

/**
 * Device discovery as the app sees it: owned by the Application, started while the app is in the foreground and
 * stopped when it leaves (MainActivity). The Android implementation is DeviceDiscovery; the tests use fakes.
 */
interface Discovery {
    val snapshot: StateFlow<DiscoverySnapshot>
    /** The app came to the foreground: search (checks the permissions and the network first). */
    fun start()
    /** The app left the foreground: every socket closed, Wi-Fi Direct and the multicast lock released. */
    fun stop()
    /** « Relancer la recherche », or a permission was just answered: checks again and searches anew. */
    fun refresh()
    /** A cast or a playback runs: no Wi-Fi Direct scan meanwhile (it takes the radio off-channel). */
    fun setCasting(casting: Boolean)
    /**
     * What a Cast receiver said of itself when Allcast connected to it (standby, running app), keyed by its Cast
     * device id (`castId`): the device's state follows it for a while (DiscoveryEngine.onCastStatus).
     */
    fun onCastStatus(castId: String, status: CastReceiverStatus)
}
