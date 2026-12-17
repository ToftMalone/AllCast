package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.Capability
import com.allcast.model.Endpoint
import com.allcast.model.MirrorChoice
import com.allcast.model.Protocol
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * The owner's request: a tap on a home card (or a search result) opens the device's page at once, never a card that
 * mirrors by itself. The page's Écran tab holds « Écran entier » / « Une seule appli », the protocol to cast with
 * (« Diffuser avec », the recommended one preselected, kept for that page only) and, below, « Dupliquer l’écran ».
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1100dp-xhdpi", application = FakeApp::class)
class HomeCardTapTest {
    @get:Rule
    val compose = createComposeRule()

    private fun start(nav: NavState = NavState(), seed: (MainViewModel) -> Unit = {}): MainViewModel {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        seed(vm)
        vm.navigate { nav }
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        advance(1500)
        return vm
    }

    private fun advance(ms: Long) {
        var t = 0L
        while (t < ms) {
            compose.mainClock.advanceTimeBy(100)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            t += 100
        }
    }

    private val notSelected = SemanticsMatcher.expectValue(SemanticsProperties.Selected, false)
    private val selected = SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)
    /** A protocol's option in « Diffuser avec » (read « Diffuser avec, Google Cast, 1 sur 2 »). */
    private fun row(name: String) =
        compose.onNode(hasContentDescription("Diffuser avec, $name,", substring = true) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected))

    private val salonPage = NavState(selected = "tv-salon", page = Page.Device("tv-salon"))

    @Test fun aTapOnACardOpensTheDevicePage() {
        val vm = start()
        // Nothing on the home screen mirrors: no button, no protocol, no dock.
        compose.onNodeWithText("Dupliquer l’écran").assertDoesNotExist()
        compose.onNodeWithText("Diffuser avec").assertDoesNotExist()
        compose.onNodeWithContentDescription("Tous les appareils").assertDoesNotExist()
        compose.onNodeWithText("TV du salon – Philips").performClick()
        advance(1500)
        assertEquals(salonPage, vm.nav.value)
        compose.onNodeWithText("Écran entier").assertExists()
        compose.onNodeWithText("Une seule appli").assertExists()
        compose.onNodeWithText("Diffuser avec").assertExists()
        compose.onNodeWithText("Dupliquer l’écran").assertExists()
        compose.onNodeWithContentDescription("Écran").assert(selected)
    }

    @Test fun aTileOpensItsPageToo() {
        val vm = start()
        compose.onNodeWithText("Chromecast Bureau").performScrollTo().performClick()
        advance(1500)
        assertEquals(NavState(selected = "chromecast-bureau", page = Page.Device("chromecast-bureau")), vm.nav.value)
        // A single protocol mirrors: nothing to choose.
        compose.onNodeWithText("Diffuser avec").assertDoesNotExist()
        compose.onNodeWithText("Dupliquer l’écran").assertExists()
    }

    /** Recherche shows no protocol: a result opens the device's page, as a tap on its card does. */
    @Test fun aSearchResultOpensTheDevicePage() {
        val vm = start(NavState(page = Page.Search))
        vm.searchQuery.value = "salon"
        advance(600)
        compose.onNodeWithText("Google Cast").assertDoesNotExist()
        compose.onNodeWithText("TV du salon – Philips").performClick()
        advance(1500)
        assertEquals(salonPage, vm.nav.value)
        compose.onNodeWithText("Diffuser avec").assertExists()
        vm.choose("tv-salon", Protocol.AirPlay)
        // Back returns to the search, the device's page left: its protocol forgotten (as Help says).
        assertTrue(vm.back())
        assertEquals(NavState(page = Page.Search), vm.nav.value)
        assertNull(vm.pick.value)
    }

    @Test fun backToHomeLeavesNothingSelected() {
        val vm = start(salonPage)
        vm.choose("tv-salon", Protocol.AirPlay)
        assertTrue(vm.back())
        advance(1000)
        assertEquals(NavState(), vm.nav.value)
        assertNull(vm.pick.value)
        compose.onNodeWithContentDescription("Tous les appareils").assertDoesNotExist()
        assertFalse(vm.back())
        // The dock's « Tous les appareils » too.
        vm.openDevice("tv-salon")
        advance(1500)
        compose.onNodeWithContentDescription("Tous les appareils").performClick()
        advance(1000)
        assertEquals(NavState(), vm.nav.value)
    }

    @Test fun theRecommendedProtocolIsPreselected() {
        val vm = start(salonPage)
        val salon = vm.device("tv-salon")!!
        assertEquals(
            listOf(MirrorChoice(Protocol.GoogleCast, live = true, recommended = true), MirrorChoice(Protocol.AirPlay, live = true, recommended = false)),
            vm.mirrorChoices(salon),
        )
        assertEquals(Protocol.GoogleCast, vm.chosen(salon)?.protocol)
        compose.onNodeWithText("Écran · Google Cast").assertExists()
        row("Google Cast").assert(selected)
        row("AirPlay").assert(notSelected)
        compose.onNodeWithText("Recommandé · en direct").assertExists()
        // A Miracast-only TV: the phone's own cast panel, recommended as the only way.
        assertEquals(
            listOf(MirrorChoice(Protocol.Miracast, live = true, recommended = true, throughSystem = true)),
            vm.mirrorChoices(vm.device("tv-cuisine")!!),
        )
    }

    @Test fun thePickIsKeptForThisPageOnly() {
        val vm = start(salonPage)
        row("AirPlay").performScrollTo().performClick()
        advance(600)
        val salon = vm.device("tv-salon")!!
        assertEquals(Protocol.AirPlay, vm.chosen(salon)?.protocol)
        assertEquals("tv-salon" to Protocol.AirPlay, vm.pick.value)
        row("AirPlay").assert(selected)
        // « En direct » under the rows (not the recommended one) and on the hero card's chip.
        compose.onAllNodesWithText("En direct").assertCountEquals(2)
        // The page follows it: subtitle and chip.
        compose.onNodeWithText("Écran · AirPlay").assertExists()
        // Another device's page, or the home screen: the pick is forgotten (nothing is remembered).
        vm.openDevice("chromecast-bureau")
        assertNull(vm.pick.value)
        vm.openDevice("tv-salon")
        assertEquals(Protocol.GoogleCast, vm.chosen(salon)?.protocol)
        vm.choose("tv-salon", Protocol.AirPlay)
        vm.home()
        assertNull(vm.pick.value)
    }

    /** Miracast picked: the page becomes the phone's cast panel's, the choice still there to pick another back. */
    @Test fun miracastPickedOpensTheSystemPanelPage() {
        val vm = start(NavState(selected = "tv-mix", page = Page.Device("tv-mix"))) {
            it.seedDevices(
                MockupData.devices() + com.allcast.model.Device(
                    "tv-mix", "TV Mix", com.allcast.model.DeviceKind.Tv,
                    listOf(
                        Endpoint(Protocol.GoogleCast, "192.168.1.70", 8009, setOf(Capability.Mirror)),
                        Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror)),
                    ),
                ),
                MockupData.discovery,
            )
        }
        row("Miracast").performScrollTo().performClick()
        advance(1000)
        compose.onNodeWithText("Écran · Miracast").assertExists()
        compose.onNodeWithText("Dupliquer l’écran").assertDoesNotExist()
        compose.onNodeWithText("Par le panneau de diffusion du téléphone").assertExists()
        row("Miracast").assert(selected)
        row("Google Cast").performScrollTo().performClick()
        advance(1000)
        compose.onNodeWithText("Écran · Google Cast").assertExists()
        row("Google Cast").assert(selected)
    }
}
