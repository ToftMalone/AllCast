package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import com.allcast.discovery.MulticastCheck
import com.allcast.discovery.WakeState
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
    @Test fun mainDark() = compose.shot("Main-sombre", dark = true)

    @Test fun selection() = compose.shot("Accueil-selection", nav = NavState(selected = "tv-salon"))
    @Test fun selectionDark() = compose.shot("Accueil-selection-sombre", dark = true, nav = NavState(selected = "tv-salon"))

    @Test fun search() = compose.shot("Recherche", nav = NavState(page = Page.Search), setup = searching)
    @Test fun searchDark() = compose.shot("Recherche-sombre", dark = true, nav = NavState(page = Page.Search), setup = searching)

    // Recherche finds the living-room TV (Allcast casts only the screen: the mockup's media results are gone).
    private val searching: (MainViewModel) -> Unit = {
        it.searchQuery.value = "salon"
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

    // No mockup: a Samsung TV on standby, selected, that Allcast can wake; waiting for it; and after no answer.
    private fun standby(state: WakeState?): (MainViewModel) -> Unit = { vm ->
        vm.seedDevices(listOf(MockupData.standbyTv), nothingFound)
        vm.select(MockupData.standbyTv.id)
        vm.seedWake(MockupData.standbyTv.id, state)
    }
    @Test fun standby() = compose.shot("Accueil-veille", setup = standby(null))
    @Test fun standbyDark() = compose.shot("Accueil-veille-sombre", dark = true, setup = standby(null))
    @Test fun standbyWaking() = compose.shot("Accueil-veille-reveil", setup = standby(WakeState.Waiting))
    @Test fun standbyWakingDark() = compose.shot("Accueil-veille-reveil-sombre", dark = true, setup = standby(WakeState.Waiting))
    @Test fun standbyNoAnswer() = compose.shot("Accueil-veille-sans-reponse", setup = standby(WakeState.NoAnswer))
    @Test fun standbyNoAnswerDark() = compose.shot("Accueil-veille-sans-reponse-sombre", dark = true, setup = standby(WakeState.NoAnswer))

    @Test fun wifiOff() = compose.shot("Etat-wifi") { it.seedDevices(emptyList(), nothingFound.copy(wifiOn = false)) }
    @Test fun wifiOffDark() = compose.shot("Etat-wifi-sombre", dark = true) { it.seedDevices(emptyList(), nothingFound.copy(wifiOn = false)) }
}
