package com.allcast

import com.allcast.discovery.Discovery
import com.allcast.discovery.DiscoverySnapshot
import com.allcast.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow

/** The application of the Robolectric tests: nothing reaches the network. */
open class FakeApp : AllcastApplication() {
    /** The update checks asked for, as (autoInstall, force): none reaches GitHub. */
    val updateChecks = mutableListOf<Pair<Boolean, Boolean>>()

    /** What the background search finds. */
    var newer: () -> com.allcast.update.UpdateInfo? = { null }

    override val updater by lazy {
        object : AppUpdater(this@FakeApp, BuildConfig.VERSION_NAME) {
            override suspend fun check(autoInstall: Boolean, force: Boolean) { updateChecks += autoInstall to force }
            override suspend fun findNewer() = newer()
        }
    }

    override val discovery by lazy { FakeDiscovery() }

    /** The Wi-Fi link a reading gives: none by default (the screenshots seed one when they show it). */
    @Volatile var wifiReading: com.allcast.model.WifiLink? = null

    /** The peers the Wi-Fi link was read towards, in order. */
    val wifiReads: MutableList<String?> = java.util.Collections.synchronizedList(ArrayList())

    override val wifiLink by lazy { com.allcast.data.WifiLinkSource { peer -> wifiReads += peer; wifiReading } }
}

/**
 * Discovery for the tests: reports what [snapshot] is set to (at first, a search that has just started on a Wi-Fi
 * network with nothing found yet), and counts the calls. No socket, no Wi-Fi Direct.
 */
class FakeDiscovery : Discovery {
    override val snapshot = MutableStateFlow(DiscoverySnapshot(live = true))
    var refreshes = 0
    var castingNow = false

    override fun start() = Unit
    override fun stop() = Unit
    override fun refresh() { refreshes++ }
    override fun setCasting(casting: Boolean) { castingNow = casting }
    /** The Cast receiver statuses handed over, in order. */
    val castStatuses = ArrayList<Pair<String, com.allcast.discovery.CastReceiverStatus>>()
    override fun onCastStatus(castId: String, status: com.allcast.discovery.CastReceiverStatus) { castStatuses += castId to status }
}

/**
 * The application with no protocol registered: what the pages say while a device has no protocol Allcast can cast
 * with (« Aucun protocole de cet appareil ne peut recevoir l’écran »), instead of pretending.
 */
class NoProtocolApp : FakeApp() {
    override val cast by lazy {
        com.allcast.cast.CastController(
            com.allcast.cast.AndroidCastHost(this, settings),
            com.allcast.cast.CastRegistry(emptyList()),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate),
        )
    }
}
