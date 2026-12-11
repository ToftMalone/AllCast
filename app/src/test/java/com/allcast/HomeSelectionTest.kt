package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.MirrorChoice
import com.allcast.model.Protocol
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
 * The home screen's selection, as in All Radio Tools: tapping a card selects it and brings the dock with no tab
 * selected (its leading `close` deselects); the selected card offers the device's protocols, the recommended one
 * preselected, and the user's pick is kept for that device only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1100dp-xhdpi", application = FakeApp::class)
class HomeSelectionTest {
    @get:Rule
    val compose = createComposeRule()

    private fun start(nav: NavState = NavState()): MainViewModel {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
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

    @Test fun tappingACardShowsTheDockWithNothingSelected() {
        val vm = start()
        compose.onNodeWithContentDescription("Désélectionner").assertDoesNotExist()
        compose.onNodeWithText("TV du salon – Philips").performClick()
        advance(1000)
        assertEquals(NavState(selected = "tv-salon", page = Page.Home), vm.nav.value)
        compose.onNodeWithContentDescription("Désélectionner").assertExists()
        // The Écran tab is there, not selected: the user picks what to do.
        compose.onNodeWithContentDescription("Écran").assert(notSelected)
        compose.onNodeWithContentDescription("Écran").performClick()
        advance(1000)
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
    }

    /** Recherche shows no protocol: a result goes back to Home with the device selected, as a tap on its card does. */
    @Test fun aSearchResultSelectsTheDeviceOnHome() {
        val vm = start(NavState(page = Page.Search))
        vm.searchQuery.value = "salon"
        advance(600)
        compose.onNodeWithText("Google Cast").assertDoesNotExist()
        compose.onNodeWithText("TV du salon – Philips").performClick()
        advance(1500)
        assertEquals(NavState(selected = "tv-salon", page = Page.Home), vm.nav.value)
        compose.onNodeWithText("Diffuser avec").assertExists()
        compose.onNodeWithContentDescription("Écran").assert(notSelected)
    }

    @Test fun closeDeselects() {
        val vm = start(NavState(selected = "tv-salon"))
        compose.onNodeWithContentDescription("Désélectionner").performClick()
        advance(1000)
        assertEquals(NavState(), vm.nav.value)
        compose.onNodeWithContentDescription("Désélectionner").assertDoesNotExist()
    }

    @Test fun backDeselectsToo() {
        val vm = start(NavState(selected = "tv-salon"))
        assertTrue(vm.back())
        assertNull(vm.nav.value.selected)
    }

    @Test fun theRecommendedProtocolIsPreselected() {
        val vm = start(NavState(selected = "tv-salon"))
        val salon = vm.device("tv-salon")!!
        assertEquals(
            listOf(MirrorChoice(Protocol.GoogleCast, live = true, recommended = true), MirrorChoice(Protocol.AirPlay, live = true, recommended = false)),
            vm.mirrorChoices(salon),
        )
        assertEquals(Protocol.GoogleCast, vm.chosen(salon)?.protocol)
        compose.onNodeWithText("Diffuser avec").assertExists()
        compose.onNodeWithText("Google Cast").assert(selected)
        compose.onNodeWithText("AirPlay").assert(notSelected)
        compose.onNodeWithText("Recommandé · en direct").assertExists()
        // A Miracast-only TV: the phone's own cast panel, recommended as the only way.
        assertEquals(
            listOf(MirrorChoice(Protocol.Miracast, live = true, recommended = true, throughSystem = true)),
            vm.mirrorChoices(vm.device("tv-cuisine")!!),
        )
    }

    @Test fun thePickIsKeptForTheSelectedDeviceOnly() {
        val vm = start(NavState(selected = "tv-salon"))
        compose.onNodeWithText("AirPlay").performClick()
        advance(600)
        val salon = vm.device("tv-salon")!!
        assertEquals(Protocol.AirPlay, vm.chosen(salon)?.protocol)
        assertEquals("tv-salon" to Protocol.AirPlay, vm.pick.value)
        compose.onNodeWithText("AirPlay").assert(selected)
        compose.onNodeWithText("En direct").assertExists()
        // The screen page starts with it.
        compose.onNodeWithContentDescription("Écran").performClick()
        advance(1000)
        compose.onNodeWithText("Écran · AirPlay").assertExists()
        assertEquals(Protocol.AirPlay, vm.chosen(salon)?.protocol)
        // Another device selected, or none: the pick is forgotten (nothing is remembered).
        vm.home()
        assertNull(vm.pick.value)
        assertEquals(Protocol.GoogleCast, vm.chosen(salon)?.protocol)
        vm.select("tv-salon")
        vm.choose("tv-salon", Protocol.AirPlay)
        vm.select("chromecast-bureau")
        assertNull(vm.pick.value)
    }
}
