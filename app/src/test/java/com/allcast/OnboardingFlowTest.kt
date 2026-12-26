package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** The onboarding's buttons and swipes: pages in order, then the app once it ends. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class OnboardingFlowTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    private fun start(page: Int = 0, seed: (MainViewModel) -> Unit = {}): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(false) }
        val vm = MainViewModel(app)
        vm.onboardingStartPage = page
        seed(vm)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        return vm
    }

    private fun done() = runBlocking { app.settings.settings.first().onboardingDone }

    /** The settings are written off the main thread: lets real time pass while the main looper runs. */
    private fun becomesDone(): Boolean {
        repeat(40) {
            compose.waitForIdle()
            ShadowLooper.idleMainLooper()
            if (done()) return true
            Thread.sleep(25)
        }
        return false
    }

    @Test fun ctaGoesThroughThePagesThenEnds() {
        start()
        compose.onNodeWithText("Commencer").performClick()
        compose.onNodeWithText("Autorisations").assertIsDisplayed()
        compose.onNodeWithText("Continuer").performClick()
        compose.onNodeWithText("C’est prêt").assertIsDisplayed()
        assertFalse(done())
        compose.onNodeWithText("Ouvrir l’appli").performClick()
        assertTrue(becomesDone())
    }

    @Test fun swipeMovesToTheNextPage() {
        start()
        compose.onRoot().performTouchInput { swipeLeft() }
        compose.onNodeWithText("Autorisations").assertIsDisplayed()
        compose.onNodeWithText("Continuer").assertIsDisplayed()
    }

    /** The last page with the phone's own hotspot on: what it finds there, never « Le Wi-Fi est désactivé ». */
    @Test fun theLastPageKnowsThePhonesHotspot() {
        val shared = DiscoveryState(wifiOn = false, wifiConnected = false, hotspot = true)
        val vm = start(page = 2) { it.seedDevices(emptyList(), shared) }
        compose.onNodeWithText("Allcast cherche encore les écrans reliés au partage de connexion", substring = true).assertIsDisplayed()
        vm.seedDevices(emptyList(), shared.copy(live = false))
        compose.waitForIdle()
        compose.onNodeWithText("Aucun appareil trouvé pour l’instant.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("reliée au partage de connexion de ce téléphone", substring = true).assertIsDisplayed()
        vm.seedDevices(MockupData.devices(), shared.copy(live = false))
        compose.waitForIdle()
        compose.onNodeWithText("5 appareils trouvés. Ouvrez l’appli pour en choisir un.").assertIsDisplayed()
        compose.onNodeWithText("Wi-Fi", substring = true).assertDoesNotExist()
    }

    @Test fun skipEndsTheOnboarding() {
        start()
        compose.onNodeWithText("Passer").performClick()
        assertTrue(becomesDone())
    }
}
