package com.allcast

import com.allcast.discovery.Discovery
import com.allcast.discovery.DiscoverySnapshot
import com.allcast.update.AppUpdater
import kotlinx.coroutines.flow.MutableStateFlow

/** The application of the Robolectric tests: nothing reaches the network. */
open class FakeApp : AllcastApplication() {
    /** The update checks asked for, as (autoInstall, force): none reaches GitHub. */
    val updateChecks = mutableListOf<Pair<Boolean, Boolean>>()

    override val updater by lazy {
        object : AppUpdater(this@FakeApp, BuildConfig.VERSION_NAME) {
            override suspend fun check(autoInstall: Boolean, force: Boolean) { updateChecks += autoInstall to force }
        }
    }

    override val discovery by lazy { FakeDiscovery() }

    /** Records each wake asked, and answers [wakeResult]: no packet leaves the test. */
    override val wakeSender by lazy { RecordingWakeSender() }

    /** No Wi-Fi link to read (the screenshots seed one when they show it). */
    override val wifiLink by lazy { com.allcast.data.WifiLinkSource { null } }
}

/** The wake sender of the tests: what was asked to whom, and a fixed answer. */
class RecordingWakeSender : com.allcast.discovery.WakeSender {
    val sent = java.util.Collections.synchronizedList(ArrayList<Pair<com.allcast.model.WakeTarget, Int>>())
    var result: com.allcast.discovery.WakeSendResult = com.allcast.discovery.WakeSendResult.Sent(4, 3)

    override suspend fun send(t: com.allcast.model.WakeTarget, round: Int): com.allcast.discovery.WakeSendResult {
        sent += t to round
        return result
    }
}

/**
 * Discovery for the tests: reports what [snapshot] is set to (at first, a search that has just started on a Wi-Fi
 * network with nothing found yet), and counts the calls. No socket, no Wi-Fi Direct.
 */
class FakeDiscovery : Discovery {
    override val snapshot = MutableStateFlow(DiscoverySnapshot(live = true))
    var refreshes = 0
    var castingNow = false
    /** The power watches asked (host, for how long). */
    val powerWatches = mutableListOf<Pair<String, Long>>()

    override fun start() = Unit
    override fun stop() = Unit
    override fun refresh() { refreshes++ }
    override fun setCasting(casting: Boolean) { castingNow = casting }
    override fun watchPower(host: String, forMs: Long) { powerWatches += host to forMs }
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
