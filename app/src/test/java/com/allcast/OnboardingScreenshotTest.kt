package com.allcast

import android.Manifest
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The three onboarding pages, light and dark, named after the mockup renders. The shapes turn: the clock only runs
 * [SPIN_MS], so they are still within a few degrees of their starting angle, as in the mockup.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class OnboardingScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    @Test fun welcome() = compose.shot("Onboarding-1", onboardingDone = false, advanceMs = SPIN_MS)
    @Test fun welcomeDark() = compose.shot("Onboarding-1-sombre", dark = true, onboardingDone = false, advanceMs = SPIN_MS)

    // The mockup's state: local network granted, notifications still to allow.
    @Test fun permissions() = compose.shot("Onboarding-2", onboardingDone = false) { it.onboardingStartPage = 1; grantLocalNetwork() }
    @Test fun permissionsDark() = compose.shot("Onboarding-2-sombre", dark = true, onboardingDone = false) { it.onboardingStartPage = 1; grantLocalNetwork() }

    @Test fun ready() = compose.shot("Onboarding-3", onboardingDone = false, advanceMs = SPIN_MS) { it.onboardingStartPage = 2 }
    @Test fun readyDark() = compose.shot("Onboarding-3-sombre", dark = true, onboardingDone = false, advanceMs = SPIN_MS) { it.onboardingStartPage = 2 }

    private fun grantLocalNetwork() =
        shadowOf(ApplicationProvider.getApplicationContext<FakeApp>()).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)

    private companion object {
        /** Long enough for the first frame (settings loaded), short enough for the shapes to have turned ≤ 5°. */
        const val SPIN_MS = 300L
    }
}
