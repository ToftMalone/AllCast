package com.allcast

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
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

    /** The page's one action, which its first step names: whole and clear of the dock's fade (the bottom 120 dp). */
    private fun assertClearOfTheDock(action: Int) {
        val label = ApplicationProvider.getApplicationContext<FakeApp>().getString(action)
        val bottom = compose.onNode(hasText(label) and hasClickAction()).fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("$bottom", bottom / compose.density.density <= 844 - 120)
    }

    /** The mockup's phone is a Samsung (« Smart View sur ce Samsung »). */
    private val miracast = NavState(selected = "tv-cuisine", page = Page.Device("tv-cuisine"))

    @Test fun miracast() = compose.shot("Miracast", nav = miracast, setup = { ShadowBuild.setManufacturer("samsung") })
    @Test fun miracastDark() = compose.shot("Miracast-sombre", dark = true, nav = miracast, setup = { ShadowBuild.setManufacturer("samsung") })

    // No mockup: TVs with neither Google Cast nor AirPlay, found from their own LAN announcement.
    private val tvs: (MainViewModel) -> Unit = {
        it.seedDevices(listOf(MockupData.devices().first(), MockupData.fireTv, MockupData.roku), MockupData.discovery)
    }

    /** Home: the Fire TV's receiver is closed (« ouvrez la duplication sur la TV »), the Roku listens (« prête »). */
    @Test fun homeTvs() = compose.shot("Accueil-tv-miracast", setup = tvs)
    @Test fun homeTvsDark() = compose.shot("Accueil-tv-miracast-sombre", dark = true, setup = tvs)

    /** A Fire TV whose receiver is closed, on a phone whose Android has Wi-Fi Display: a fourth step comes first. */
    private val fireTvPage = NavState(selected = MockupData.fireTv.id, page = Page.Device(MockupData.fireTv.id))
    private val fireTvSetup: (MainViewModel) -> Unit = { tvs(it); it.seedPhoneMiracast(com.allcast.ui.miracast.PhoneMiracast.System) }
    @Test fun fireTv() {
        compose.shot("Miracast-firetv", nav = fireTvPage, setup = fireTvSetup)
        assertClearOfTheDock(R.string.other_miracast_open_cast)
    }
    @Test fun fireTvDark() = compose.shot("Miracast-firetv-sombre", dark = true, nav = fireTvPage, setup = fireTvSetup)

    /** A Roku whose receiver listens, from a Samsung: the usual three steps and the Roku's prompt. */
    private val rokuPage = NavState(selected = MockupData.roku.id, page = Page.Device(MockupData.roku.id))
    private val rokuSetup: (MainViewModel) -> Unit = { tvs(it); it.seedPhoneMiracast(com.allcast.ui.miracast.PhoneMiracast.SmartView) }
    @Test fun roku() {
        compose.shot("Miracast-roku", nav = rokuPage, setup = rokuSetup)
        assertClearOfTheDock(R.string.other_miracast_open_smart_view)
    }
    @Test fun rokuDark() = compose.shot("Miracast-roku-sombre", dark = true, nav = rokuPage, setup = rokuSetup)

    /** A phone whose Android says it has no Miracast (a Pixel): the page says so and what to do instead. */
    private val noPhoneSetup: (MainViewModel) -> Unit = { tvs(it); it.seedPhoneMiracast(com.allcast.ui.miracast.PhoneMiracast.None) }
    @Test fun noPhone() = compose.shot("Miracast-sans-telephone", nav = fireTvPage, setup = noPhoneSetup)
    @Test fun noPhoneDark() = compose.shot("Miracast-sans-telephone-sombre", dark = true, nav = fireTvPage, setup = noPhoneSetup)
}
