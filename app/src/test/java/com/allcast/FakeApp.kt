package com.allcast

import com.allcast.discovery.Discovery
import com.allcast.discovery.DiscoverySnapshot
import com.allcast.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow

/** The application of the Robolectric tests: nothing reaches the network. */
class FakeApp : AllcastApplication() {
    override val updater by lazy {
        object : AppUpdater(this@FakeApp, BuildConfig.VERSION_NAME) {
            override suspend fun check(autoInstall: Boolean, force: Boolean) = Unit
        }
    }

    override val discovery by lazy { FakeDiscovery() }
}

/**
 * Discovery for the tests: reports what [snapshot] is set to (at first, a search that has just started on a Wi-Fi
 * network with nothing found yet), and counts the calls. No socket, no Wi-Fi Direct.
 */
class FakeDiscovery : Discovery {
    override val snapshot = MutableStateFlow(DiscoverySnapshot(connected = true, live = true))
    var refreshes = 0
    var castingNow = false

    override fun start() = Unit
    override fun stop() = Unit
    override fun refresh() { refreshes++ }
    override fun setCasting(casting: Boolean) { castingNow = casting }
}
