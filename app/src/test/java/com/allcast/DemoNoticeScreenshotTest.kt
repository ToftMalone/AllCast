package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import com.allcast.demo.DemoData
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The « Aperçu de démonstration » notes the app shows while it runs on the mockup's demo content (not in the mockups,
 * whose shots turn them off). Taller frames, so each note is in view.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class DemoNoticeScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private fun demo(vm: MainViewModel) { vm.demoContent = true }

    @Test @Config(qualifiers = "+h1100dp") fun home() = compose.shot("demo_home") { demo(it) }
    @Test @Config(qualifiers = "+h1100dp") fun homeDark() = compose.shot("demo_home_dark", dark = true) { demo(it) }
    @Test @Config(qualifiers = "+h1100dp") fun connecting() = compose.shot("demo_connecting", advanceMs = 1000) { demo(it); it.startMirroring("tv-salon") }
    @Test @Config(qualifiers = "+h1100dp") fun pin() = compose.shot("demo_pin") { demo(it); it.startMirroring("appletv-chambre") }
    @Test @Config(qualifiers = "+h1100dp") fun session() = compose.shot("demo_session", advanceMs = 4300) { demo(it); it.demoStartSession("tv-salon", 60_000) }
    @Test @Config(qualifiers = "+h1100dp") fun player() = compose.shot("demo_player") { demo(it); it.play(DemoData.media.first { m -> m.id == 100L }, "tv-salon"); it.navigate { NavState(selected = "tv-salon", page = Page.Player) } }
    @Test @Config(qualifiers = "+h1100dp") fun browser() = compose.shot("demo_browser") { demo(it); it.demoBrowserAddress = "192.168.1.24:8080"; it.navigate { NavState(page = Page.Browser) } }
}
