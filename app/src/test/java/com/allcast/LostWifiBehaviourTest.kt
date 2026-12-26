package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.SessionStatus
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** « Connexion perdue » says the cast resumes by itself with the Wi-Fi only while it does. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class LostWifiBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val wifiBody = "Le téléphone n’est plus connecté au Wi-Fi. Dès qu’il s’y reconnecte, la diffusion reprend d’elle-même."
    private val tvBody = "La TV du salon ne répond plus. Vérifiez qu’elle est allumée et sur le même réseau que ce téléphone."

    @Test fun thePageSaysWhatTheCastWaitsFor() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedDevices(MockupData.devices(), MockupData.discovery)
        fun lost(retry: Int, awaitsWifi: Boolean) {
            vm.seedMockupSession("tv-salon", elapsedMs = 60_000, status = SessionStatus.Lost, retry = retry, awaitsWifi = awaitsWifi)
        }
        lost(retry = 0, awaitsWifi = true)
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithText(wifiBody).assertIsDisplayed()
        compose.onNodeWithText("En attente du Wi-Fi…").assertIsDisplayed()
        compose.onNodeWithText("Se reconnecter").assertIsDisplayed()
        compose.onNodeWithText("Arrêter la diffusion").assertIsDisplayed()
        // The Wi-Fi is back: an attempt runs, the TV is what is missing.
        lost(retry = 1, awaitsWifi = false)
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Reconnexion…").assertIsDisplayed()
        compose.onNodeWithText(tvBody).assertIsDisplayed()
        compose.onNodeWithText(wifiBody).assertDoesNotExist()
        // The time is up: nothing promises a return any more.
        lost(retry = 0, awaitsWifi = false)
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithText("Reconnexion…").assertDoesNotExist()
        compose.onNodeWithText("En attente du Wi-Fi…").assertDoesNotExist()
        compose.onNodeWithText("Se reconnecter").assertIsDisplayed()
    }
}
