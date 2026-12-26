package com.allcast

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.phoneLan
import java.net.InetAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Whether the phone is on its Wi-Fi, against Android's callbacks given as Android gives them, on fake networks. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class PhoneLanTest {
    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private val cm get() = shadowOf(app.getSystemService(ConnectivityManager::class.java))
    private val scope = CoroutineScope(UnconfinedTestDispatcher())
    private val said = ArrayList<Boolean>()
    /** The callbacks others may have registered. */
    private var before = emptySet<ConnectivityManager.NetworkCallback>()

    @Before fun noNetwork() {
        cm.clearAllNetworks()
        before = cm.networkCallbacks.toSet()
    }

    @After fun end() = scope.cancel()

    private fun follow() = scope.launch { phoneLan(app).collect { said += it } }
    private val callbacks get() = cm.networkCallbacks - before

    private fun link(address: String?) = LinkProperties().apply {
        interfaceName = "wlan0"
        if (address != null) setLinkAddresses(
            listOf(
                ReflectionHelpers.callConstructor(
                    LinkAddress::class.java,
                    ClassParameter.from(InetAddress::class.java, InetAddress.getByName(address)),
                    ClassParameter.from(Int::class.javaPrimitiveType!!, 24),
                ),
            ),
        )
    }

    /** A network there before anything is asked. */
    private fun present(id: Int, transport: Int, address: String? = "192.168.1.10"): Network = ShadowNetwork.newInstance(id).also { n ->
        val caps = ShadowNetworkCapabilities.newInstance().also { shadowOf(it).addTransportType(transport) }
        cm.addNetwork(n, null)
        cm.setNetworkCapabilities(n, caps)
        cm.setLinkProperties(n, link(address))
    }

    /** [n] comes (or is replayed): Android's burst of callbacks. */
    private fun comes(n: Network, address: String? = "192.168.1.10") = callbacks.forEach { cb ->
        cb.onAvailable(n)
        cb.onLinkPropertiesChanged(n, link(address))
    }

    private fun goes(n: Network) = callbacks.forEach { it.onLost(n) }

    @Test fun aNetworkAlreadyThereIsNoReturn() {
        val wifi = present(1, NetworkCapabilities.TRANSPORT_WIFI)
        follow()
        assertEquals(listOf(true), said)
        // Android replays it as soon as the callback is registered.
        comes(wifi)
        assertEquals(listOf(true), said)
        goes(wifi)
        assertEquals(listOf(true, false), said)
        // Back as another Network object, its address a moment later.
        val again = ShadowNetwork.newInstance(2)
        comes(again, address = null)
        assertEquals(listOf(true, false), said)
        comes(again)
        assertEquals(listOf(true, false, true), said)
    }

    /** No callback says so when there is none: the state is read apart. The mobile network is not the phone's Wi-Fi. */
    @Test fun noWifiIsSaidAtOnce() {
        present(1, NetworkCapabilities.TRANSPORT_CELLULAR)
        follow()
        assertEquals(listOf(false), said)
        comes(ShadowNetwork.newInstance(2))
        assertEquals(listOf(false, true), said)
    }

    @Test fun oneOfTwoNetworksIsEnough() {
        val wifi = present(1, NetworkCapabilities.TRANSPORT_WIFI)
        val ethernet = present(2, NetworkCapabilities.TRANSPORT_ETHERNET, "192.168.1.11")
        follow()
        comes(wifi)
        comes(ethernet)
        goes(wifi)
        assertEquals(listOf(true), said)
        goes(ethernet)
        assertEquals(listOf(true, false), said)
    }

    @Test fun theCallbackGoesWithWhoFollows() {
        present(1, NetworkCapabilities.TRANSPORT_WIFI)
        assertEquals(0, callbacks.size)
        val job = follow()
        assertEquals(1, callbacks.size)
        job.cancel()
        assertEquals(0, callbacks.size)
    }

    /** Recent versions may list the phone's own hotspot as a Wi-Fi network: it is not one the phone is on. */
    @Test fun thePhonesHotspotIsNoReturn() {
        val hotspot = present(1, NetworkCapabilities.TRANSPORT_WIFI, "192.168.43.1")
        val caps = ShadowNetworkCapabilities.newInstance().also {
            shadowOf(it).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK)
        }
        cm.setNetworkCapabilities(hotspot, caps)
        follow()
        callbacks.forEach { it.onCapabilitiesChanged(hotspot, caps) }
        comes(hotspot, "192.168.43.1")
        assertEquals(listOf(false), said)
        comes(ShadowNetwork.newInstance(2))
        assertEquals(listOf(false, true), said)
    }
}
