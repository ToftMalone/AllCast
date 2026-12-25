package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.CastController
import com.allcast.data.AppSettings
import com.allcast.discovery.WifiDirectAccess
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.ui.AllcastApp
import com.allcast.ui.session.SessionTechInfo
import com.allcast.ui.theme.AllcastTheme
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
 * The shell's navigation: the way back to a running cast (home card, device page) and to a connection under way (the
 * notification), Back from the page of a device that left the list, the state a page or the home screen keeps while
 * another page covers it, a page that opens under a double tap, the code screen's wrong code, and the Wi-Fi link read
 * only while the app is seen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1100dp-xhdpi", application = FakeApp::class)
class ShellNavTest {
    @get:Rule
    val compose = createComposeRule()

    private fun start(setup: (MainViewModel) -> Unit = {}): MainViewModel {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        setup(vm)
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

    private fun click(text: String) {
        runCatching { compose.onNodeWithText(text).performScrollTo() }
        compose.onNodeWithText(text).performClick()
        advance(1000)
    }

    /** A session on the living-room TV, then [nav]. */
    private fun casting(nav: NavState): (MainViewModel) -> Unit = { vm ->
        vm.seedMockupSession("tv-salon", elapsedMs = 60_000)
        vm.navigate { nav }
    }

    // no-route-back-to-session

    @Test fun theDevicePageOfTheCastLeadsBackToItsSession() {
        val vm = start(casting(NavState(selected = "tv-salon", page = Page.Device("tv-salon"))))
        compose.onNodeWithText("Dupliquer l’écran").assertDoesNotExist()
        click("Voir la diffusion")
        assertEquals(Page.Session, vm.nav.value.page)
    }

    @Test fun anotherDevicePageStillMirrors() {
        start(casting(NavState(selected = "appletv-chambre", page = Page.Device("appletv-chambre"))))
        compose.onNodeWithText("Dupliquer l’écran").assertExists()
        compose.onNodeWithText("Voir la diffusion").assertDoesNotExist()
    }

    @Test fun theHomeCardOfTheCastSaysSoAndOpensItsPage() {
        val vm = start(casting(NavState()))
        compose.onNodeWithText("duplication en cours").assertIsDisplayed()
        compose.onNodeWithText("Voir la diffusion").assertDoesNotExist()
        click("TV du salon – Philips")
        assertEquals(NavState(selected = "tv-salon", page = Page.Device("tv-salon")), vm.nav.value)
        click("Voir la diffusion")
        assertEquals(Page.Session, vm.nav.value.page)
    }

    @Test fun mirroringTheDeviceBeingCastOpensItsSession() {
        val vm = start(casting(NavState(selected = "tv-salon", page = Page.Device("tv-salon"))))
        assertTrue(vm.startMirroring("tv-salon"))
        assertEquals(Page.Session, vm.nav.value.page)
    }

    // connection-lost-from-the-notification

    private val connecting = ConnectState("appletv-chambre", Protocol.AirPlay, step = 1)

    /** The notification tapped while a cast starts: back on « Connexion en cours », never on the home screen. */
    @Test fun theNotificationLeadsBackToTheConnection() {
        val vm = start { it.seedConnection(connecting) }
        vm.openSession()
        advance(1000)
        val page = NavState(selected = "appletv-chambre", page = Page.Connecting("appletv-chambre"))
        assertEquals(page, vm.nav.value)
        compose.onNodeWithText("Annuler").assertIsDisplayed()
        // Tapped again from there: nothing moves.
        vm.openSession()
        assertEquals(page, vm.nav.value)
        assertEquals(listOf(Page.Home), vm.backTrail())
        // Nothing runs nor starts any more: the home screen.
        vm.seedConnection(null)
        vm.openSession()
        assertEquals(NavState(), vm.nav.value)
    }

    /** The same while the TV waits for its code: the code screen, « Connexion en cours » under it, the digits typed kept. */
    @Test fun theNotificationLeadsBackToTheCodeTheTvWaitsFor() {
        val vm = start {
            it.seedConnection(connecting)
            it.seedPin(CastController.PinRequest("appletv-chambre", Protocol.AirPlay, attempt = 1))
        }
        vm.openSession()
        advance(1000)
        val page = NavState(selected = "appletv-chambre", page = Page.Pin("appletv-chambre"))
        assertEquals(page, vm.nav.value)
        assertEquals(listOf(Page.Home, Page.Connecting("appletv-chambre")), vm.backTrail())
        click("4")
        vm.openSession()
        advance(1000)
        assertEquals(page, vm.nav.value)
        assertEquals(listOf(Page.Home, Page.Connecting("appletv-chambre")), vm.backTrail())
        compose.onNodeWithContentDescription("Code à 4\u00a0chiffres")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "1 chiffre saisi sur 4"))
    }

    // unseen-page-takes-touches

    /** A double tap on a card opens the TV's page and nothing more: the second tap presses nothing on it before it shows. */
    @Test fun aDoubleTapOnACardPressesNothingOnThePageThatOpens() {
        val vm = start { it.openDevice("tv-salon") }
        val option = compose.onNodeWithText("Une seule appli").fetchSemanticsNode().boundsInRoot.center
        vm.home()
        advance(1500)
        // The option will be right under the finger that taps the card.
        assertTrue(compose.onNodeWithText("TV du salon – Philips").fetchSemanticsNode().boundsInRoot.contains(option))
        compose.onRoot().performTouchInput { click(option) }
        advance(100)
        compose.onRoot().performTouchInput { click(option) }
        advance(1500)
        assertEquals(NavState(selected = "tv-salon", page = Page.Device("tv-salon")), vm.nav.value)
        assertEquals(ScreenSource.WholeScreen, vm.source.value)
        // Once the page shows, the same tap counts.
        compose.onRoot().performTouchInput { click(option) }
        advance(300)
        assertEquals(ScreenSource.SingleApp, vm.source.value)
    }

    // dock-for-vanished-device

    @Test fun aDevicePageWhoseDeviceLeftGoesBackToANeutralHome() {
        val vm = start { it.openDevice("tv-salon") }
        compose.onNodeWithContentDescription("Tous les appareils").assertExists()
        vm.seedDevices(MockupData.devices().filter { it.id != "tv-salon" }, MockupData.discovery)
        advance(1000)
        assertTrue(vm.back())
        advance(1000)
        // Back on the home screen: nothing picked, no dock, and Back leaves the app.
        assertEquals(NavState(), vm.nav.value)
        compose.onNodeWithContentDescription("Tous les appareils").assertDoesNotExist()
        assertFalse(vm.back())
        assertNull(vm.nav.value.selected)
    }

    // home-state-lost-on-page-open

    @Test fun aDismissedNoticeStaysDismissedAfterAPage() {
        val title = "Écrans Miracast non cherchés"
        val vm = start { it.seedDevices(MockupData.devices(), MockupData.discovery.copy(wifiDirect = WifiDirectAccess.NeedsNearbyPermission)) }
        compose.onNodeWithText(title).performScrollTo()
        compose.onNodeWithContentDescription("Masquer ce conseil").performClick()
        advance(1000)
        compose.onNodeWithText(title).assertDoesNotExist()
        vm.open(Page.Settings)
        advance(1500)
        vm.back()
        advance(1500)
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    // page-state-lost-on-back

    @Test fun helpKeepsItsOpenTopicsWhileAPageIsOnTop() {
        val topic = "Image noire sur la TV"
        fun state(s: String) = compose.onNodeWithText(topic).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, s))
        val vm = start { it.openHelp() }
        click(topic)
        state("Développé")
        vm.open(Page.Journal)
        advance(1500)
        vm.back()
        advance(1500)
        assertEquals(Page.Help(null), vm.nav.value.page)
        state("Développé")
        // Left for the home screen: the next time it opens, it starts afresh.
        vm.home()
        advance(1500)
        vm.openHelp()
        advance(1500)
        state("Réduit")
    }

    // snackbar-covers-bottom-actions

    @Test fun aWrongCodeIsSaidUnderTheCode() {
        val wrong = "Code incorrect. Saisissez à nouveau le code affiché sur la TV."
        val vm = start {
            it.seedPin(CastController.PinRequest("appletv-chambre", Protocol.AirPlay, attempt = 1))
            it.navigate { NavState(selected = "appletv-chambre", page = Page.Pin("appletv-chambre")) }
        }
        compose.onNodeWithText(wrong).assertDoesNotExist()
        vm.seedPin(CastController.PinRequest("appletv-chambre", Protocol.AirPlay, attempt = 2))
        advance(500)
        compose.onNodeWithText(wrong).assertIsDisplayed()
    }

    // wifi-link-polls-in-background

    @Test fun theWifiLinkIsReadOnlyWhileTheAppIsSeen() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.RESUMED
        val calls = mutableListOf<Boolean>()
        val device = MockupData.devices().first { it.id == "tv-salon" }
        val session = ScreenSession(device.id, Protocol.GoogleCast, ScreenSource.WholeScreen, startedAt = 0L)
        compose.setContent {
            AllcastTheme(AppSettings(), rose = true) {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    SessionTechInfo(session, device, expanded = true, onToggle = {}, onWatchWifi = { calls += it })
                }
            }
        }
        compose.waitForIdle()
        assertEquals(true, calls.last())
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        assertEquals(false, calls.last())
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.waitForIdle()
        assertEquals(true, calls.last())
    }
}
