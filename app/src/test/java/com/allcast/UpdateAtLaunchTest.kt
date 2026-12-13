package com.allcast

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** As in All Radio Tools: every launch asks GitHub for a newer release, with no 6-hour throttle, and installs nothing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class UpdateAtLaunchTest {
    @Test fun everyLaunchChecks() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        MainViewModel(app)
        ShadowLooper.idleMainLooper()
        MainViewModel(app)
        ShadowLooper.idleMainLooper()
        // autoInstall = false (a window offers it), force = true (the throttle of the manual path is skipped).
        assertEquals(listOf(false to true, false to true), app.updateChecks)
    }
}
