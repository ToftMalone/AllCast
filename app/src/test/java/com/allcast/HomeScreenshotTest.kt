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

    @Test fun search() = compose.shot("Recherche", nav = NavState(page = Page.Search)) { it.searchQuery.value = "salon" }
    @Test fun searchDark() = compose.shot("Recherche-sombre", dark = true, nav = NavState(page = Page.Search)) { it.searchQuery.value = "salon" }

    @Test fun noDevice() = compose.shot("Etat-aucun-appareil") { it.demoDiscovery(DiscoveryState(live = false), empty = true) }
    @Test fun noDeviceDark() = compose.shot("Etat-aucun-appareil-sombre", dark = true) { it.demoDiscovery(DiscoveryState(live = false), empty = true) }

    @Test fun wifiOff() = compose.shot("Etat-wifi") { it.demoDiscovery(DiscoveryState(wifiOn = false, live = false), empty = true) }
    @Test fun wifiOffDark() = compose.shot("Etat-wifi-sombre", dark = true) { it.demoDiscovery(DiscoveryState(wifiOn = false, live = false), empty = true) }
}
