package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import com.allcast.demo.DemoData
import com.allcast.ui.components.DockTab
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Médias tab with the mini-player, and the Lecteur (design/maquette-png/Medias*.png, Lecteur*.png): « Vacances à
 * Biarritz » playing on the TV du salon at 2:14 of 8:31.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class MediaScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    /** Plays the video and opens [page]. It keeps playing during the shot's 3 s, so it starts 3 s before 2:14. */
    private fun playing(page: Page): (MainViewModel) -> Unit = { vm ->
        vm.play(DemoData.media.first { it.id == 100L }, "tv-salon")
        vm.seekTo(134_000 - 2_500)
        vm.navigate { NavState(selected = "tv-salon", page = Page.Device("tv-salon", DockTab.Media)) }
        if (page == Page.Player) vm.open(Page.Player)
    }

    @Test fun medias() = compose.shot("Medias", setup = playing(Page.Device("tv-salon", DockTab.Media)))
    @Test fun mediasDark() = compose.shot("Medias-sombre", dark = true, setup = playing(Page.Device("tv-salon", DockTab.Media)))
    @Test fun lecteur() = compose.shot("Lecteur", setup = playing(Page.Player))
    @Test fun lecteurDark() = compose.shot("Lecteur-sombre", dark = true, setup = playing(Page.Player))
}
