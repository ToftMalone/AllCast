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

    private fun start() {
        runBlocking { app.settings.setOnboardingDone(false) }
        val vm = MainViewModel(app)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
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

    @Test fun skipEndsTheOnboarding() {
        start()
        compose.onNodeWithText("Passer").performClick()
        assertTrue(becomesDone())
    }
}
