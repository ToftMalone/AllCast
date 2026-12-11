package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.data.AppSettings
import com.allcast.data.ThemeMode
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Réglages (design/spec/04 §4), the whole 390 × 1980 page, light and dark. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class SettingsScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val settings = NavState(page = Page.Settings)

    /**
     * The mockup's state: the default settings (the store outlives a test in the same JVM, so they are set again), the
     * theme following the system (« Système » selected; the dark artboard comes from a night configuration), Apple TV
     * Chambre a favourite and Freebox Player not, and no « Démo » section.
     */
    private fun mockup(vm: MainViewModel) {
        vm.settingsDemoTools = false
        vm.toggleFavorite("appletv-chambre")
        vm.toggleFavorite("freebox")
        val d = AppSettings()
        runBlocking {
            ApplicationProvider.getApplicationContext<FakeApp>().settings.apply {
                setTheme(ThemeMode.System)
                setDynamicColor(d.dynamicColor)
                setQuality(d.quality)
                setMaxResolution(d.maxResolution)
                setSoundOnTv(d.soundOnTv)
                setKeepScreenOn(d.keepScreenOn)
                setProtocolOrder(d.protocolOrder)
                setHaptics(d.haptics)
            }
        }
    }

    @Test
    @Config(qualifiers = "+h1980dp")
    fun reglages() = compose.shot("Reglages", nav = settings, setup = ::mockup)

    @Test
    @Config(qualifiers = "+h1980dp-night")
    fun reglagesSombre() = compose.shot("Reglages-sombre", dark = true, nav = settings, setup = ::mockup)
}
