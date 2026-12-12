package com.allcast.discovery

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Finds Miracast screens over Wi-Fi Direct (docs/research/android-platform.md §8.2, discovery.md §5): a short peer
 * discovery ([windowMs], then `stopPeerDiscovery`, since a P2P scan takes the radio off the Wi-Fi channel), each peer
 * list copied to [onPeers] as [MiracastPeer]s. Allcast only detects: the system's cast panel connects. The caller
 * checks the permission first (DiscoveryPermissions.wifiDirect) and never scans during a cast. Main thread only.
 */
class WifiDirectScanner(
    private val context: Context,
    private val onPeers: (List<MiracastPeer>) -> Unit,
    /** `discoverPeers` failed ([reason], WifiP2pManager's code); [retrying]: another try comes in [retryMs]. */
    private val onFailure: (reason: Int, retrying: Boolean) -> Unit = { _, _ -> },
    private val windowMs: Long = 15_000,
    private val retryMs: Long = 2_000,
) {
    private val manager: WifiP2pManager? = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private val handler = Handler(Looper.getMainLooper())
    private var receiver: BroadcastReceiver? = null
    /** At the window's end: the framework's peer list read once more, then the scan stops. */
    private val end = Runnable {
        requestPeers()
        stop()
    }
    private var retries = 0
    private val retry = Runnable { if (receiver != null) discover() }

    val scanning: Boolean get() = receiver != null

    /** Starts a scan window (or extends the running one). */
    @SuppressLint("MissingPermission")
    fun scan() {
        val m = manager ?: return
        if (channel == null) channel = runCatching { m.initialize(context, Looper.getMainLooper(), null) }.getOrNull() ?: return
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (intent.action == WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION) requestPeers()
                }
            }
            receiver = r
            ContextCompat.registerReceiver(
                context, r, IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        retries = 0
        handler.removeCallbacks(retry)
        if (!discover()) return
        handler.removeCallbacks(end)
        handler.postDelayed(end, windowMs)
    }

    /**
     * Asks for a peer discovery. BUSY (another app, the system's cast panel or Smart View, scans or holds a P2P group)
     * and ERROR are tried again [MAX_RETRIES] times within the window; each failure goes to [onFailure]. False when
     * the permission is missing (the scan stopped).
     */
    @SuppressLint("MissingPermission")
    private fun discover(): Boolean {
        val m = manager ?: return false
        val ch = channel ?: return false
        try {
            m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                // The framework's list may already hold peers that bring no new PEERS_CHANGED: read it at once.
                override fun onSuccess() = requestPeers()
                override fun onFailure(reason: Int) {
                    Log.i(TAG, "discoverPeers failed: $reason")
                    val again = receiver != null && retries < MAX_RETRIES &&
                        (reason == WifiP2pManager.BUSY || reason == WifiP2pManager.ERROR)
                    if (again) {
                        retries++
                        handler.postDelayed(retry, retryMs)
                    }
                    onFailure(reason, again)
                }
            })
        } catch (e: SecurityException) {
            Log.w(TAG, "discoverPeers: $e")
            stop()
            return false
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        val m = manager ?: return
        val ch = channel ?: return
        try {
            m.requestPeers(ch) { list -> onPeers(list?.deviceList.orEmpty().map { it.toPeer() }) }
        } catch (e: SecurityException) {
            Log.w(TAG, "requestPeers: $e")
        }
    }

    /** Ends the scan window. The peers found stay listed (DiscoveryEngine keeps them a few minutes). */
    fun stop() {
        handler.removeCallbacks(end)
        handler.removeCallbacks(retry)
        receiver?.let { r -> runCatching { context.unregisterReceiver(r) } }
        val wasScanning = receiver != null
        receiver = null
        val m = manager ?: return
        val ch = channel ?: return
        if (wasScanning) runCatching { m.stopPeerDiscovery(ch, null) }
    }

    /** Releases the Wi-Fi Direct channel (discovery stops). */
    fun close() {
        stop()
        channel?.let { runCatching { it.close() } }
        channel = null
    }

    private companion object {
        const val TAG = "AllcastP2p"
        const val MAX_RETRIES = 2
    }
}

/** What discovery keeps of a Wi-Fi Direct peer. */
internal fun WifiP2pDevice.toPeer(): MiracastPeer {
    val wfd = wfdInfo?.takeIf { it.isEnabled }
    return MiracastPeer(
        wfdDisabled = wfdInfo != null && wfd == null,
        deviceName = deviceName.orEmpty(),
        deviceAddress = deviceAddress.orEmpty(),
        primaryDeviceType = primaryDeviceType,
        wfdRole = wfd?.let { WfdRole.of(it.deviceType) },
        sessionAvailable = wfd?.isSessionAvailable,
        controlPort = wfd?.controlPort?.takeIf { it > 0 },
    )
}
