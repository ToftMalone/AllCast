package com.allcast.discovery

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.CastJournal
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Discovery against Android's callbacks, given as Android gives them (onAvailable, onCapabilitiesChanged then
 * onLinkPropertiesChanged, in one go), on a fake network.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
// It runs in testDebugJvmTest, whose TLS tests want the JVM's own provider.
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeviceDiscoveryTest {
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val journal = CastJournal()

    /** The interface of each search on a network, in order. */
    private val searches: MutableList<String?> = Collections.synchronizedList(ArrayList())
    /** The TV answers the queries; off, the network stays silent. */
    @Volatile private var answers = true

    /** The phone's own hotspot, as its interfaces show it; null: off. */
    @Volatile private var hotspot: HotspotLink? = null
    /** Android sends what goes to the hotspot elsewhere (a VPN). */
    @Volatile private var hotspotRefused = false

    private fun link(sink: LanSink, records: List<DnsRecord>, refused: Boolean = false) = object : LanLink {
        override fun sendMdns(packet: ByteArray) {
            if (answers && !refused) response(records).let { sink.onMdns(it, it.size, true) }
        }
        override fun httpGet(url: String): String? = null
        override val bindRefused get() = refused
        override val canQuery get() = !refused
        override fun close() = Unit
    }

    private val discovery = DeviceDiscovery(
        app, journal = { journal },
        findHotspot = { hotspot },
        openHotspot = { h, sink ->
            searches += h.interfaceName
            link(sink.onHotspot(h), hotspotTv, hotspotRefused)
        },
    ) { _, lp, sink ->
        searches += lp?.interfaceName
        link(sink, tv)
    }
    private val tv = serviceRecords(
        Mdns.GoogleCast, "Freebox-Player-POP-6a7b", "6a7b", 8009, "192.168.1.20",
        TxtRecord.of("id=6a7b8c9d00001111aaaa222233334444", "fn=Freebox Player", "md=Freebox Player POP", "ca=231941", "st=0"),
    )

    private val hotspotTv = serviceRecords(
        Mdns.GoogleCast, "Chromecast-1a2b", "1a2b", 8009, "192.168.43.20",
        TxtRecord.of("id=1a2b3c4d00001111aaaa222233334444", "fn=Chromecast de voyage", "md=Chromecast", "ca=231941", "st=0"),
    )

    @After fun end() = discovery.stop()

    private fun await(what: String, cond: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!cond()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    private val names get() = discovery.snapshot.value.devices.map { it.name }

    /** The Wi-Fi network [n] comes, its box at [gateway]: Android's burst of callbacks. */
    private fun wifi(n: Network, gateway: String) {
        val route: RouteInfo = ReflectionHelpers.callConstructor(
            RouteInfo::class.java,
            ClassParameter.from(IpPrefix::class.java, IpPrefix(InetAddress.getByName("0.0.0.0"), 0)),
            ClassParameter.from(InetAddress::class.java, InetAddress.getByName(gateway)),
            ClassParameter.from(String::class.java, "wlan0"),
        )
        val link = LinkProperties().apply { interfaceName = "wlan0"; addRoute(route) }
        for (cb in shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks.toList()) {
            cb.onAvailable(n)
            cb.onCapabilitiesChanged(n, NetworkCapabilities())
            cb.onLinkPropertiesChanged(n, link)
        }
    }

    /** The app in front finds the TV, then leaves; back, the network says nothing yet. */
    private fun findTheTvThenLeave() {
        discovery.start()
        wifi(ShadowNetwork.newInstance(1), "192.168.1.254")
        await("the TV") { names == listOf("Freebox Player") }
        discovery.stop()
        answers = false
    }

    @Test fun backOnTheSameNetworkTheDevicesStayListed() {
        findTheTvThenLeave()
        discovery.start()
        // Another Network object, as after a reconnection: the same box all the same.
        wifi(ShadowNetwork.newInstance(2), "192.168.1.254")
        await("the search") { searches.size == 2 }
        Thread.sleep(200)
        assertEquals(listOf("Freebox Player"), names)
        // One search per start, never one on a network whose link is not known yet.
        assertEquals(listOf<String?>("wlan0", "wlan0"), searches.toList())
    }

    @Test fun onAnotherNetworkTheDevicesAreForgotten() {
        findTheTvThenLeave()
        discovery.start()
        wifi(ShadowNetwork.newInstance(2), "10.0.0.1")
        await("the devices forgotten") { names.isEmpty() }
        assertTrue(discovery.snapshot.value.wifiConnected)
    }

    private fun wifiDirectLines() = journal.entries.value.filter { it.step == CastJournal.Step.WifiDirect }

    /** No Wi-Fi Direct in these tests: a scan asked shows as the journal's « scan not run ». */
    @Test fun aCastsEndLooksForMiracastScreensSoonButNotAtOnce() {
        discovery.setCasting(true)
        discovery.start()
        // Said ended for an instant, as a cast starts or moves to another TV: no scan.
        discovery.setCasting(false)
        discovery.setCasting(true)
        ShadowLooper.idleMainLooper(5, TimeUnit.SECONDS)
        assertTrue(wifiDirectLines().isEmpty())

        discovery.setCasting(false)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
        assertTrue(wifiDirectLines().isEmpty())
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        assertEquals(1, wifiDirectLines().size)
    }

    // The phone's own hotspot (« partage de connexion »): no Network, no callback, only broadcasts.

    private val ap = HotspotLink("ap0", InetAddress.getByName("192.168.43.1") as Inet4Address, 24)

    /** The hotspot goes on ([ap], or another address) or off (null), and Android says so. */
    private fun share(h: HotspotLink?) {
        hotspot = h
        app.sendBroadcast(Intent(Hotspot.TETHER_STATE_CHANGED))
        ShadowLooper.idleMainLooper()
    }

    private val state get() = discovery.snapshot.value

    @Test fun theTvOnThePhonesHotspotIsFoundWithNoWifi() {
        hotspot = ap
        discovery.start()
        await("the TV") { names == listOf("Chromecast de voyage") }
        assertTrue(state.hotspot)
        assertFalse(state.wifiConnected)
        assertEquals(listOf<String?>("ap0"), searches.toList())
    }

    @Test fun theHotspotIsFollowedWhileTheAppIsInFront() {
        discovery.start()
        await("the search with nothing") { state.live && !state.wifiConnected }
        assertFalse(state.hotspot)
        assertTrue(searches.isEmpty())
        share(ap)
        await("the TV") { names == listOf("Chromecast de voyage") }
        assertTrue(state.hotspot)
        // Off: its devices go at once.
        share(null)
        await("nothing left") { names.isEmpty() && !state.hotspot }
        // On again, on another address.
        share(ap.copy(address = InetAddress.getByName("192.168.98.1") as Inet4Address))
        await("the search again") { searches.size == 2 && state.hotspot }
    }

    /** Some phones give the interface its address after the broadcast: it is looked at once more a little later. */
    @Test fun anAddressThatComesAfterTheBroadcastIsSeen() {
        discovery.start()
        app.sendBroadcast(Intent(Hotspot.AP_STATE_CHANGED))
        ShadowLooper.idleMainLooper()
        hotspot = ap
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS)
        await("the hotspot") { state.hotspot }
        await("its search") { searches.toList() == listOf<String?>("ap0") }
    }

    /** A hotel's Wi-Fi shared with the TV: both are searched, and the Wi-Fi's devices stay when the hotspot goes on or off. */
    @Test fun onAWifiTooBothAreSearched() {
        discovery.start()
        wifi(ShadowNetwork.newInstance(1), "192.168.1.254")
        await("the Wi-Fi's TV") { names == listOf("Freebox Player") }
        share(ap)
        await("both TVs") { names.toSet() == setOf("Freebox Player", "Chromecast de voyage") }
        assertTrue(state.hotspot && state.wifiConnected)
        assertEquals(listOf<String?>("wlan0", "wlan0", "ap0"), searches.toList())
        // The network says nothing any more: what is listed is what was kept.
        answers = false
        share(null)
        await("the Wi-Fi alone") { searches.size == 4 && !state.hotspot }
        assertTrue("Freebox Player" in names)
    }

    @Test fun backOnTheSameHotspotTheDevicesStayListed() {
        hotspot = ap
        discovery.start()
        await("the TV") { names == listOf("Chromecast de voyage") }
        discovery.stop()
        answers = false
        discovery.start()
        await("the search") { searches.size == 2 }
        Thread.sleep(200)
        assertEquals(listOf("Chromecast de voyage"), names)
        discovery.stop()
        // Another address: the hotspot was started again, its devices are not those any more.
        hotspot = ap.copy(address = InetAddress.getByName("192.168.98.1") as Inet4Address)
        discovery.start()
        await("the devices forgotten") { names.isEmpty() }
    }

    /** Recent versions of Android may show the hotspot as a Wi-Fi network: it is no Wi-Fi the phone is on. */
    @Test fun aHotspotThatIsANetworkIsNoWifi() {
        hotspot = ap
        discovery.start()
        val caps = NetworkCapabilities()
        shadowOf(caps).addCapability(36) // NET_CAPABILITY_LOCAL_NETWORK
        assertTrue(Hotspot.isShared(caps))
        val n = ShadowNetwork.newInstance(7)
        for (cb in shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks.toList()) {
            cb.onAvailable(n)
            cb.onCapabilitiesChanged(n, caps)
            cb.onLinkPropertiesChanged(n, LinkProperties().apply { interfaceName = "ap0" })
        }
        await("the TV") { names == listOf("Chromecast de voyage") }
        await("no Wi-Fi") { !state.wifiConnected && state.hotspot }
        assertEquals(listOf<String?>("ap0"), searches.toList())
    }

    /** A VPN in the way: said, and the sockets open again when the user searches again once it is off. */
    @Test fun aVpnInTheWayOfTheHotspotIsSaidThenSearchedAgain() {
        hotspot = ap
        hotspotRefused = true
        discovery.start()
        await("the refusal") { state.lanRefused }
        assertTrue(names.isEmpty())
        hotspotRefused = false
        discovery.refresh()
        await("the TV") { names == listOf("Chromecast de voyage") }
        assertFalse(state.lanRefused)
    }

    /** The broadcast Android keeps names what is shared, for whoever asks later (a cast started from the background). */
    @Test fun theLastBroadcastTellsWhatIsShared() {
        assertNull(Hotspot.reported(app))
        @Suppress("DEPRECATION")
        app.sendStickyBroadcast(Intent(Hotspot.TETHER_STATE_CHANGED).putStringArrayListExtra(Hotspot.EXTRA_TETHERED, arrayListOf("ap0", "rndis0")))
        assertEquals(setOf("ap0", "rndis0"), Hotspot.reported(app))
    }
}
