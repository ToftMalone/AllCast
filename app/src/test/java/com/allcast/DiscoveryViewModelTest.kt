package com.allcast

import androidx.test.core.app.ApplicationProvider
import com.allcast.discovery.DiscoverySnapshot
import com.allcast.discovery.WifiDirectAccess
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The view model shows what discovery reports: devices ranked, the « Recommandé » device, the permission state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class DiscoveryViewModelTest {
    private val app = ApplicationProvider.getApplicationContext<FakeApp>()
    private val discovery get() = app.discovery
    private lateinit var vm: MainViewModel

    private val mirror = setOf(Capability.Mirror)
    private fun cast(id: String, name: String, state: DeviceState) =
        Device(id, name, DeviceKind.Tv, listOf(Endpoint(Protocol.GoogleCast, "192.168.1.$id", 8009, mirror)), state = state)

    @Before fun setUp() {
        discovery.snapshot.value = DiscoverySnapshot()
        discovery.refreshes = 0
        vm = MainViewModel(app)
    }

    private fun report(s: DiscoverySnapshot) {
        discovery.snapshot.value = s
        ShadowLooper.idleMainLooper()
    }

    @Test fun devicesComeFromDiscoveryRankedWithTheTopOneRecommended() {
        report(DiscoverySnapshot(devices = listOf(cast("2", "Bureau", DeviceState.Busy), cast("3", "Salon", DeviceState.Idle), cast("4", "Atelier", DeviceState.Standby))))
        assertEquals(listOf("Salon", "Bureau", "Atelier"), vm.devices.value.map { it.name })
        assertEquals("Salon", vm.recommended(vm.devices.value)?.name)
        report(DiscoverySnapshot())
        assertTrue(vm.devices.value.isEmpty())
        assertNull(vm.recommended(vm.devices.value)) // no hero for an empty list
    }

    @Test fun permissionAndWifiStatesReachTheScreens() {
        report(DiscoverySnapshot(localNetwork = false, wifiDirect = WifiDirectAccess.NeedsNearbyPermission, ssid = "Maison", live = true))
        val s = vm.discovery.value
        assertFalse(s.localNetwork)
        assertEquals(WifiDirectAccess.NeedsNearbyPermission, s.wifiDirect)
        assertEquals("Maison", s.ssid)
        assertTrue(s.live)
        report(DiscoverySnapshot(wifiOn = false))
        assertFalse(vm.discovery.value.wifiOn)
        assertFalse(vm.discovery.value.hotspotOnly)
        // The phone's own hotspot, the Wi-Fi reading off or on; then beside a Wi-Fi.
        report(DiscoverySnapshot(wifiOn = false, wifiConnected = false, hotspot = true))
        assertTrue(vm.discovery.value.hotspotOnly)
        report(DiscoverySnapshot(wifiConnected = false, hotspot = true))
        assertTrue(vm.discovery.value.hotspotOnly)
        report(DiscoverySnapshot(hotspot = true))
        assertTrue(vm.discovery.value.hotspot)
        assertFalse(vm.discovery.value.hotspotOnly)
    }

    @Test fun refreshAsksDiscoveryToSearchAgain() {
        vm.refreshDiscovery()
        assertEquals(1, discovery.refreshes)
    }

    @Test fun aSessionPausesWifiDirect() {
        report(DiscoverySnapshot(devices = listOf(cast("3", "Salon", DeviceState.Idle))))
        vm.seedSession(ScreenSession("3", Protocol.GoogleCast, ScreenSource.WholeScreen, 0))
        ShadowLooper.idleMainLooper()
        assertTrue(discovery.castingNow)
        vm.seedSession(null)
        ShadowLooper.idleMainLooper()
        assertFalse(discovery.castingNow)
    }

    @Test fun seededDevicesOverrideDiscovery() {
        vm.seedDevices(MockupData.devices(), MockupData.discovery)
        report(DiscoverySnapshot(devices = emptyList(), live = false))
        assertEquals(5, vm.devices.value.size)
        // The mockup's order and hero come out of the ranking.
        assertEquals(listOf("tv-salon", "appletv-chambre", "chromecast-bureau", "freebox", "tv-cuisine"), vm.devices.value.map { it.id })
        assertEquals("tv-salon", vm.recommended(vm.devices.value)?.id)
    }
}
