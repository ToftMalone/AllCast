package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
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
 * Nothing pretends to work: the app starts with no device of its own, and when no protocol can serve a
 * device the actions that would cast say they are not available instead of opening a page with invented content
 * (run here with no protocol registered: [NoProtocolApp]).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1100dp-xhdpi", application = NoProtocolApp::class)
class NotAvailableTest {
    @get:Rule
    val compose = createComposeRule()

    private fun start(nav: NavState = NavState(), seed: (MainViewModel) -> Unit = { it.seedMockup() }): MainViewModel {
        val app = ApplicationProvider.getApplicationContext<NoProtocolApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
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

    /** Taps [label], then the snackbar says [message] and the app stays on [page]. */
    private fun tapSays(vm: MainViewModel, label: String, message: String, page: Page) {
        compose.onNodeWithText(label).performScrollTo().performClick()
        advance(600)
        compose.onNodeWithText(message).assertExists()
        assertEquals(page, vm.nav.value.page)
    }

    @Test fun startsWithNoDevice() {
        val vm = start(seed = {})
        assertTrue(vm.devices.value.isEmpty())
        compose.onNodeWithText("Recherche sur le Wi-Fi…").assertExists()
    }

    @Test fun expressMirroring() {
        val vm = start(NavState(selected = "tv-salon"))
        tapSays(vm, "Dupliquer l’écran", "Aucun protocole de cet appareil ne peut recevoir l’écran", Page.Home)
        assertNull(vm.connect.value)
    }

    @Test fun screenTabMirroring() {
        val vm = start(NavState(selected = "tv-salon", page = Page.Device("tv-salon")))
        tapSays(vm, "Dupliquer l’écran", "Aucun protocole de cet appareil ne peut recevoir l’écran", Page.Device("tv-salon"))
        assertNull(vm.session.value)
    }

    /** A code typed while no protocol waits for one (the connection stopped meanwhile): the snackbar says so. */
    @Test fun pinNobodyWaits() {
        val vm = start(NavState(selected = "tv-salon", page = Page.Pin("tv-salon")))
        for (digit in listOf("1", "2", "3", "4")) { compose.onNodeWithText(digit).performClick(); advance(100) }
        advance(600)
        compose.onNodeWithText("La TV n’attend plus de code\u00a0: la connexion s’est arrêtée").assertExists()
        assertEquals(Page.Pin("tv-salon"), vm.nav.value.page)
    }

    /** Nothing found: the page offers a new search (discovery searches again), and no way to add a device by hand. */
    @Test fun noDeviceSearchesAgain() {
        val app = ApplicationProvider.getApplicationContext<NoProtocolApp>()
        start(seed = { it.seedDevices(emptyList(), DiscoveryState(live = false)) })
        compose.onNodeWithText("Relancer la recherche").performScrollTo().performClick()
        advance(300)
        assertEquals(1, app.discovery.refreshes)
        compose.onNodeWithText("Ajouter par adresse IP").assertDoesNotExist()
    }
}
