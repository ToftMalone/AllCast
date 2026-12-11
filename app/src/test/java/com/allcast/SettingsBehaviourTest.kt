package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Réglages keeps no protocol order and no list of devices (the owner's choice): the protocol is picked by a fixed
 * ranking, and nothing is saved, renamed or made a favourite.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1980dp-xhdpi", application = FakeApp::class)
class SettingsBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun noProtocolOrderNorSavedDevices() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.open(Page.Settings)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        compose.onNodeWithText("Apparence").assertIsDisplayed()
        compose.onNodeWithText("Diffusion").assertIsDisplayed()
        compose.onNodeWithText("Application").assertIsDisplayed()
        listOf("Protocoles", "Ordre de priorité", "Mes appareils", "Apple TV Chambre", "Ajouter par adresse IP").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }
}
