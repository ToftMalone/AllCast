package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.CastJournal
import com.allcast.cast.CastJournal.Outcome
import com.allcast.cast.CastJournal.Step
import com.allcast.capture.focus.UsageAccess
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.graphics.asImageBitmap
import com.allcast.data.AppEntry
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.data.InstalledApps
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

/**
 * Réglages (design/spec/04 §4), the whole page, light and dark; its « Journal technique » and « Applis privées » pages.
 * The « Reglages » shots differ from the mockup by the rows Allcast added (« Photos en plein écran sur la TV »,
 * « Applis privées »), and by the sections it dropped.
 */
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
                setPrivateApps(d.privateApps)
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

    /** « Max » selected (the owner's request, not in the mockup): its subtitle, and « Résolution maximale »'s. */
    @Test
    @Config(qualifiers = "+h1980dp")
    fun reglagesMax() = compose.shot("Reglages-max", nav = settings) {
        settingsAs(usageAccess = true)
        runBlocking { ApplicationProvider.getApplicationContext<FakeApp>().settings.setQuality(Quality.Max) }
    }

    /** « Photos en plein écran sur la TV » on, without usage access: the row says why and opens Android's settings. */
    @Test
    @Config(qualifiers = "+h1980dp")
    fun reglagesSansAccesUtilisation() = compose.shot("Reglages-acces-utilisation", nav = settings) { settingsAs(usageAccess = false) }

    @After
    fun forgetUsageAccess() {
        UsageAccess.override = null
        InstalledApps.override = null
        InstalledApps.neverLoads = false
    }

    private val privatePage = NavState(page = Page.PrivateApps)

    /** A round icon with the app's initial, for the fake apps. */
    private fun icon(color: Int, letter: String): androidx.compose.ui.graphics.ImageBitmap {
        val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawCircle(48f, 48f, 48f, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color })
        c.drawText(letter, 48f, 64f, Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.WHITE; textSize = 44f; textAlign = Paint.Align.CENTER })
        return b.asImageBitmap()
    }

    /** Six apps, two of them private (Messages, Ma Banque), two more suggested (Discussions, Galerie). */
    private fun privateApps(usageAccess: Boolean, loading: Boolean = false) {
        settingsAs(usageAccess)
        InstalledApps.neverLoads = loading
        InstalledApps.override = listOf(
            AppEntry("org.example.weather", "Météo", icon(0xFF3F7CC9.toInt(), "M"), false),
            AppEntry("org.example.calendar", "Agenda", icon(0xFF2E8B57.toInt(), "A"), false),
            AppEntry("org.example.chat", "Discussions", icon(0xFF7B5EA7.toInt(), "D"), true),
            AppEntry("org.example.gallery", "Galerie", icon(0xFFE0864A.toInt(), "G"), true),
            AppEntry("org.example.bank", "Ma Banque", icon(0xFF1F6F78.toInt(), "B"), false),
            AppEntry("org.example.messages", "Messages", icon(0xFF3D8BD9.toInt(), "M"), true),
        ).sortedBy { it.label }
        runBlocking {
            ApplicationProvider.getApplicationContext<FakeApp>().settings.setPrivateApps(setOf("org.example.messages", "org.example.bank"))
        }
    }

    @Test
    @Config(qualifiers = "+h1100dp")
    fun applisPrivees() = compose.shot("Reglages-applis-privees", nav = privatePage) { privateApps(usageAccess = true) }

    @Test
    @Config(qualifiers = "+h1100dp-night")
    fun applisPriveesSombre() = compose.shot("Reglages-applis-privees-sombre", dark = true, nav = privatePage) { privateApps(usageAccess = true) }

    @Test
    @Config(qualifiers = "+h1300dp")
    fun applisPriveesSansAcces() = compose.shot("Reglages-applis-privees-sans-acces", nav = privatePage) { privateApps(usageAccess = false) }

    @Test
    @Config(qualifiers = "+h1300dp-night")
    fun applisPriveesSansAccesSombre() = compose.shot("Reglages-applis-privees-sans-acces-sombre", dark = true, nav = privatePage) { privateApps(usageAccess = false) }

    @Test
    fun applisPriveesChargement() = compose.shot("Reglages-applis-privees-chargement", nav = privatePage) { privateApps(usageAccess = true, loading = true) }

    @Test
    @Config(qualifiers = "+night")
    fun applisPriveesChargementSombre() = compose.shot("Reglages-applis-privees-chargement-sombre", dark = true, nav = privatePage) { privateApps(usageAccess = true, loading = true) }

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

    /** The journal after a crash of the run before: « Dernier plantage » above the steps. */
    private fun journalAfterCrash(vm: MainViewModel) {
        journal(vm)
        vm.seedCrash(MockupData.crash)
    }

    @Test
    @Config(qualifiers = "+h1300dp")
    fun journalPlantage() = compose.shot("Journal-plantage", nav = journalPage, setup = ::journalAfterCrash)

    @Test
    @Config(qualifiers = "+h1300dp-night")
    fun journalPlantageSombre() = compose.shot("Journal-plantage-sombre", dark = true, nav = journalPage, setup = ::journalAfterCrash)

    @Test
    fun journalTechniqueVide() = compose.shot("Journal-vide", nav = journalPage) { it.seedJournal(emptyList()) }
}
