package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild

/** Other ways to cast: Navigateur, Miracast and Ajout-IP, as the mockups draw them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class OtherScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    /** The address the page server would publish (it comes in a later step): the mockup's. */
    private val browser: (MainViewModel) -> Unit = { it.seedBrowserAddress("192.168.1.24:8080") }

    @Test fun navigateur() = compose.shot("Navigateur", nav = NavState(page = Page.Browser), setup = browser)
    @Test fun navigateurDark() = compose.shot("Navigateur-sombre", dark = true, nav = NavState(page = Page.Browser), setup = browser)

    /** The mockup's phone is a Samsung (« Smart View sur ce Samsung »). */
    private val miracast = NavState(selected = "tv-cuisine", page = Page.Device("tv-cuisine"))

    @Test fun miracast() = compose.shot("Miracast", nav = miracast, setup = { ShadowBuild.setManufacturer("samsung") })
    @Test fun miracastDark() = compose.shot("Miracast-sombre", dark = true, nav = miracast, setup = { ShadowBuild.setManufacturer("samsung") })

    /** The mockup's form: an address typed, the device found there and a name of the user's own (no room any more). */
    private val addIp: (MainViewModel) -> Unit = {
        it.seedAddIp(
            MainViewModel.AddIpDraft(ip = "192.168.1.47", name = "TV de la chambre d’amis"),
            MainViewModel.ProbeResult("192.168.1.47", "Sony Bravia KD-55X85J", DeviceKind.Tv, listOf(Protocol.GoogleCast, Protocol.Dlna)),
            history = listOf("192.168.1.31", "192.168.1.12"),
        )
    }

    @Test fun ajoutIp() = compose.shot("Ajout-IP", nav = NavState(page = Page.AddIp), setup = addIp)
    @Test fun ajoutIpDark() = compose.shot("Ajout-IP-sombre", dark = true, nav = NavState(page = Page.AddIp), setup = addIp)
}
