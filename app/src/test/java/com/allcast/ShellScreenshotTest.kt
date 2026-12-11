package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The shell alone: the home screen with a device selected, so the dock is drawn. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class ShellScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    @Test fun dock() = compose.shot("shell_dock", nav = NavState(selected = "tv-salon"))
    @Test fun dockDark() = compose.shot("shell_dock_dark", dark = true, nav = NavState(selected = "tv-salon"))
}
