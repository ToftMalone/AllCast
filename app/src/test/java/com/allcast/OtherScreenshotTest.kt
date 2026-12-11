package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowBuild

/**
 * Other ways to cast: Miracast, as the mockups draw it. (Ajout-IP is gone: Allcast keeps no device; Navigateur is gone:
 * the browser mode was removed on the owner's decision.)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class OtherScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    /** The mockup's phone is a Samsung (« Smart View sur ce Samsung »). */
    private val miracast = NavState(selected = "tv-cuisine", page = Page.Device("tv-cuisine"))

    @Test fun miracast() = compose.shot("Miracast", nav = miracast, setup = { ShadowBuild.setManufacturer("samsung") })
    @Test fun miracastDark() = compose.shot("Miracast-sombre", dark = true, nav = miracast, setup = { ShadowBuild.setManufacturer("samsung") })
}
