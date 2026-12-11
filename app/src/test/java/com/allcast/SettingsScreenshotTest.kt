package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.CastJournal
import com.allcast.cast.CastJournal.Outcome
import com.allcast.cast.CastJournal.Step
import com.allcast.capture.focus.UsageAccess
import com.allcast.data.AppSettings
import com.allcast.model.Protocol
import com.allcast.data.ThemeMode
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Réglages (design/spec/04 §4), the whole 390 × 1980 page, light and dark; its « Journal technique » page. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class SettingsScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val settings = NavState(page = Page.Settings)

    /**
     * The mockup's state: the default settings (the store outlives a test in the same JVM, so they are set again) and
     * the theme following the system (« Système » selected; the dark artboard comes from a night configuration). The
     * mockup's « Protocoles » and « Mes appareils » sections are gone: the page is shorter than the artboard.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun mockup(vm: MainViewModel) = settingsAs(usageAccess = true)

    /** The default settings, with usage access granted or not (« Photos en plein écran sur la TV »). */
    private fun settingsAs(usageAccess: Boolean) {
        val d = AppSettings()
        UsageAccess.override = usageAccess
        runBlocking {
            ApplicationProvider.getApplicationContext<FakeApp>().settings.apply {
                setTheme(ThemeMode.System)
                setDynamicColor(d.dynamicColor)
                setQuality(d.quality)
                setMaxResolution(d.maxResolution)
                setSoundOnTv(d.soundOnTv)
                setKeepScreenOn(d.keepScreenOn)
                setGalleryFullscreen(d.galleryFullscreen)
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

    /** « Photos en plein écran sur la TV » on, without usage access: the row says why and opens Android's settings. */
    @Test
    @Config(qualifiers = "+h1980dp")
    fun reglagesSansAccesUtilisation() = compose.shot("Reglages-acces-utilisation", nav = settings) { settingsAs(usageAccess = false) }

    @After
    fun forgetUsageAccess() { UsageAccess.override = null }

    /** A Philips TV that refused Google Cast, then mirrored over AirPlay with a code (newest first). */
    private fun journal(vm: MainViewModel) {
        fun at(s: Int) = LocalDateTime.of(2026, 12, 11, 21, 4, s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() + 120
        val tv = "TV Philips"
        vm.seedJournal(
            listOf(
                CastJournal.Entry(at(19), tv, Protocol.AirPlay, Step.StartMirroring, Outcome.Ok),
                CastJournal.Entry(at(18), tv, Protocol.AirPlay, Step.Connect, Outcome.Ok),
                CastJournal.Entry(at(9), tv, Protocol.AirPlay, Step.Connect, Outcome.Started, detail = "192.168.1.30:7000"),
                CastJournal.Entry(
                    at(9), tv, Protocol.AirPlay, Step.Fallback, Outcome.Started, "Refused",
                    "after GoogleCast",
                ),
                CastJournal.Entry(
                    at(8), tv, Protocol.GoogleCast, Step.Connect, Outcome.Failed, "Refused",
                    "LAUNCH 0F5096E8: LAUNCH_ERROR reason=NOT_ALLOWED",
                ),
                CastJournal.Entry(at(6), tv, Protocol.GoogleCast, Step.Connect, Outcome.Started, detail = "192.168.1.30:8009"),
                CastJournal.Entry(
                    at(6), tv, null, Step.Begin, Outcome.Started,
                    detail = "GoogleCast 192.168.1.30:8009 [Mirror]; " +
                        "AirPlay 192.168.1.30:7000 [MirrorDelayed] pin",
                ),
            ),
        )
    }

    private val journalPage = NavState(page = Page.Journal)

    @Test
    fun journalTechnique() = compose.shot("Journal", nav = journalPage, setup = ::journal)

    @Test
    fun journalTechniqueSombre() = compose.shot("Journal-sombre", dark = true, nav = journalPage, setup = ::journal)

    @Test
    fun journalTechniqueVide() = compose.shot("Journal-vide", nav = journalPage) { it.seedJournal(emptyList()) }
}
