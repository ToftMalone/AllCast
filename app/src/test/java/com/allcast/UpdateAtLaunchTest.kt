package com.allcast

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** As in All Radio Tools: every launch asks GitHub for a newer release, however close to the one before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class UpdateAtLaunchTest {
    @Test fun everyLaunchChecks() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        MainViewModel(app)
        ShadowLooper.idleMainLooper()
        MainViewModel(app)
        ShadowLooper.idleMainLooper()
        assertEquals(2, app.updateChecks)
    }
}
