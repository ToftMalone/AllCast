package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import com.allcast.discovery.MulticastCheck
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Accueil in its states and Recherche, one shot per mockup artboard (design/maquette-png/<name>.png). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class HomeScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    @Test fun main() = compose.shot("Main")
    /** The longest of the launch's lines. */
    @Test fun longGreeting() = compose.shot("Main-phrase-longue", greeting = R.string.home_joke_guests)
    @Test fun mainDark() = compose.shot("Main-sombre", dark = true)

    // No mockup: the living-room TV being cast (« duplication en cours »); a tap opens its page (« Voir la diffusion »).
    // The mockup's Accueil-selection (a card that opens on its protocols and « Dupliquer ») is gone: the owner wants a
    // tap to open the device's page.
    private val casting: (MainViewModel) -> Unit = { vm ->
        vm.seedMockupSession("tv-salon", elapsedMs = 60_000)
        vm.home()
    }
    @Test fun casting() = compose.shot("Accueil-diffusion", setup = casting)
    @Test fun castingDark() = compose.shot("Accueil-diffusion-sombre", dark = true, setup = casting)

    @Test fun search() = compose.shot("Recherche", nav = NavState(page = Page.Search), setup = searching)
    @Test fun searchDark() = compose.shot("Recherche-sombre", dark = true, nav = NavState(page = Page.Search), setup = searching)

    // Recherche finds the living-room TV (Allcast casts only the screen: the mockup's media results are gone).
    private val searching: (MainViewModel) -> Unit = {
        it.searchQuery.value = "salon"
    }

    // After the quick search: it goes on, and « Relancer la recherche » is there. A long network name takes two lines.
    @Test fun searchGoesOn() = compose.shot("Accueil-recherche-continue") { it.seedDevices(it.devices.value, DiscoveryState(ssid = MockupData.SSID, live = false)) }
    @Test fun searchGoesOnLongName() = compose.shot("Accueil-recherche-continue-sombre", dark = true) {
        it.seedDevices(it.devices.value, DiscoveryState(ssid = "Freebox-Salon-Etage-5GHz", live = false))
    }

    private val nothingFound = DiscoveryState(ssid = MockupData.SSID, live = false)

    @Test fun noDevice() = compose.shot("Etat-aucun-appareil") { it.seedDevices(emptyList(), nothingFound) }
    @Test fun noDeviceDark() = compose.shot("Etat-aucun-appareil-sombre", dark = true) { it.seedDevices(emptyList(), nothingFound) }

    // No mockup: Android 17 without local network access, and a search that could not look for Miracast screens.
    @Test fun noAccess() = compose.shot("Etat-acces-reseau") { it.seedDevices(emptyList(), nothingFound.copy(localNetwork = false)) }
    @Test fun noAccessDark() = compose.shot("Etat-acces-reseau-sombre", dark = true) { it.seedDevices(emptyList(), nothingFound.copy(localNetwork = false)) }
    @Test fun noDeviceNoMiracast() = compose.shot("Etat-aucun-appareil-sans-miracast") {
        it.seedDevices(emptyList(), nothingFound.copy(wifiDirect = com.allcast.discovery.WifiDirectAccess.NeedsNearbyPermission))
    }

    // No mockup: Wi-Fi on but connected to no network, and the network check of an empty home screen.
    private val notConnected = nothingFound.copy(ssid = null, wifiConnected = false)
    @Test fun notConnected() = compose.shot("Etat-wifi-non-connecte") { it.seedDevices(emptyList(), notConnected) }
    @Test fun notConnectedDark() = compose.shot("Etat-wifi-non-connecte-sombre", dark = true) { it.seedDevices(emptyList(), notConnected) }

    private val vpnSilent = nothingFound.copy(vpn = true, multicast = MulticastCheck.Silent)
    @Test fun checkVpnSilent() = compose.shot("Etat-aucun-appareil-verification") { it.seedDevices(emptyList(), vpnSilent) }
    @Test fun checkVpnSilentDark() = compose.shot("Etat-aucun-appareil-verification-sombre", dark = true) { it.seedDevices(emptyList(), vpnSilent) }

    private val gatewayOnly = nothingFound.copy(multicast = MulticastCheck.GatewayOnly)
    @Test fun checkGatewayOnly() = compose.shot("Etat-aucun-appareil-box-seule") { it.seedDevices(emptyList(), gatewayOnly) }
    @Test fun checkGatewayOnlyDark() = compose.shot("Etat-aucun-appareil-box-seule-sombre", dark = true) { it.seedDevices(emptyList(), gatewayOnly) }

    private val looksFine = nothingFound.copy(multicast = MulticastCheck.Heard)
    @Test fun checkFine() = compose.shot("Etat-aucun-appareil-wifi-ok") { it.seedDevices(emptyList(), looksFine) }
    @Test fun checkFineDark() = compose.shot("Etat-aucun-appareil-wifi-ok-sombre", dark = true) { it.seedDevices(emptyList(), looksFine) }

    // No mockup: nothing found on the phone's own hotspot, before and after the network check.
    private val shared = nothingFound.copy(ssid = null, wifiOn = false, wifiConnected = false, hotspot = true)
    @Test fun noDeviceOnHotspot() = compose.shot("Etat-aucun-appareil-partage") { it.seedDevices(emptyList(), shared) }
    @Test fun checkHotspotSilentDark() = compose.shot("Etat-aucun-appareil-partage-sombre", dark = true) {
        it.seedDevices(emptyList(), shared.copy(vpn = true, multicast = MulticastCheck.Silent))
    }
    @Test fun searchOnHotspot() = compose.shot("Accueil-partage") { it.seedDevices(it.devices.value, shared.copy(live = true)) }

    @Test fun wifiOff() = compose.shot("Etat-wifi") { it.seedDevices(emptyList(), nothingFound.copy(wifiOn = false)) }
    @Test fun wifiOffDark() = compose.shot("Etat-wifi-sombre", dark = true) { it.seedDevices(emptyList(), nothingFound.copy(wifiOn = false)) }
}
