package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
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

    // Recherche also finds the mockup's album, video and playlist about the living room.
    private val searching: (MainViewModel) -> Unit = {
        it.seedMedia(MockupMedia(MockupData.gallery + MockupData.searchExtras))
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

    @Test fun wifiOff() = compose.shot("Etat-wifi") { it.seedDevices(emptyList(), nothingFound.copy(wifiOn = false)) }
    @Test fun wifiOffDark() = compose.shot("Etat-wifi-sombre", dark = true) { it.seedDevices(emptyList(), nothingFound.copy(wifiOn = false)) }
}
