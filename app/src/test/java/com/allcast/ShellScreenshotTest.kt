package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The shell's dock, on a device's page (the only place it shows). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class ShellScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val page = NavState(selected = "tv-salon", page = Page.Device("tv-salon"))
    @Test fun dock() = compose.shot("shell_dock", nav = page)
    @Test fun dockDark() = compose.shot("shell_dock_dark", dark = true, nav = page)
}
