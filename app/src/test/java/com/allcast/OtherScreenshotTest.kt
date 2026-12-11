package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild

/** Other ways to cast: Navigateur and Miracast, as the mockups draw them. (Ajout-IP is gone: Allcast keeps no device.) */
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
}
