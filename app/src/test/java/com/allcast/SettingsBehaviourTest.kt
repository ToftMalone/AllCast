package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import com.allcast.capture.focus.UsageAccess
import com.allcast.data.AppEntry
import com.allcast.data.InstalledApps
import com.allcast.data.Quality
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import org.robolectric.annotation.GraphicsMode

/**
 * Réglages keeps no protocol order and no list of devices (the owner's choice): the protocol is picked by a fixed
 * ranking, and nothing is saved, renamed or made a favourite.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1980dp-xhdpi", application = FakeApp::class)
class SettingsBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun noProtocolOrderNorSavedDevices() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.open(Page.Settings)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        compose.onNodeWithText("Apparence").assertIsDisplayed()
        compose.onNodeWithText("Diffusion").assertIsDisplayed()
        compose.onNodeWithText("Application").assertIsDisplayed()
        listOf("Protocoles", "Ordre de priorité", "Mes appareils", "Apple TV Chambre", "Ajouter par adresse IP").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }

    @Test
    fun privateAppsRoundTripAndAToggleWritesTheSet() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking {
            app.settings.setOnboardingDone(true)
            app.settings.setPrivateApps(setOf("org.example.bank"))
            assertEquals(setOf("org.example.bank"), app.settings.settings.first().privateApps)
            app.settings.setPrivateApps(emptySet())
            assertEquals(emptySet<String>(), app.settings.settings.first().privateApps)
        }
        val icon = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        InstalledApps.override = listOf(
            AppEntry("org.example.bank", "Ma Banque", icon, false),
            AppEntry("org.example.messages", "Messages", icon, true),
        )
        UsageAccess.override = true
        try {
            val vm = MainViewModel(app)
            vm.seedMockup()
            vm.open(Page.PrivateApps)
            compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
            compose.waitForIdle()
            // A row is a switch named by the app.
            compose.onNode(hasText("Ma Banque") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertIsOff().performClick()
            compose.waitForIdle()
            assertEquals(setOf("org.example.bank"), privateAppsOnceWritten(app) { it.isNotEmpty() })
            compose.onNode(hasText("Ma Banque") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertIsOn().performClick()
            compose.waitForIdle()
            assertEquals(emptySet<String>(), privateAppsOnceWritten(app) { it.isEmpty() })
            // Two switches in a row, before the first write came back: both stay.
            compose.onNode(hasText("Ma Banque") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).performClick()
            compose.onNode(hasText("Messages") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).performClick()
            assertEquals(setOf("org.example.bank", "org.example.messages"), privateAppsOnceWritten(app) { it.size == 2 })
        } finally {
            InstalledApps.override = null
            UsageAccess.override = null
        }
    }

    /** « Max » sits next to the other qualities: tapped, it is stored and the page says what it does. */
    @Test
    fun maxQualityIsStoredAndExplained() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking {
            app.settings.setOnboardingDone(true)
            app.settings.setQuality(Quality.Auto)
        }
        try {
            val vm = MainViewModel(app)
            vm.seedMockup()
            vm.open(Page.Settings)
            compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
            compose.waitForIdle()
            compose.onNodeWithText("Diffusion").assertIsDisplayed()
            compose.onNodeWithText("Qualité par défaut").assertIsDisplayed()
            // A segment is named for TalkBack (« Qualité par défaut, Max, 4 sur 4 »): the 4th, next to the others.
            compose.onNode(hasContentDescription("Qualité par défaut", substring = true) and hasContentDescription("Max, 4 sur 4", substring = true)).performClick()
            var stored: Quality? = null
            var tries = 0
            while (stored != Quality.Max && tries++ < 80) {
                if (tries > 1) Thread.sleep(25)
                compose.waitForIdle()
                ShadowLooper.idleMainLooper()
                stored = runBlocking { app.settings.settings.first().quality }
            }
            assertEquals(Quality.Max, stored)
            compose.waitForIdle()
            compose.onNodeWithText("Max\u00a0: le plus de lignes et d’images par seconde", substring = true).assertIsDisplayed()
            // « Résolution maximale » says it does not bind Max.
            compose.onNodeWithText("Sans effet sur Max", substring = true).assertIsDisplayed()
        } finally {
            runBlocking { app.settings.setQuality(Quality.Auto) }
        }
    }

    /** The settings are written off the main thread: lets real time pass while the main looper runs (as OnboardingFlowTest). */
    private fun privateAppsOnceWritten(app: FakeApp, done: (Set<String>) -> Boolean): Set<String> {
        var last = emptySet<String>()
        repeat(80) {
            compose.waitForIdle()
            ShadowLooper.idleMainLooper()
            last = runBlocking { app.settings.settings.first().privateApps }
            if (done(last)) return last
            Thread.sleep(25)
        }
        return last
    }

    /**
     * A crash of the run before shows at the top of the journal, with its date and trace, goes into « Copier »'s text,
     * and « Effacer » deletes it, file included. Nothing else touches it.
     */
    @Test
    fun theLastCrashShowsInTheJournalAndIsCleared() {
        val app = ApplicationProvider.getApplicationContext<FakeApp>()
        runBlocking { app.settings.setOnboardingDone(true) }
        val file = java.io.File(app.noBackupFilesDir, "last_crash.txt")
        // The run before crashed: what the handler wrote, read by this launch's CrashLog.
        com.allcast.cast.CrashLog(file, "0.7").write(Thread("main"), IllegalStateException("TV at 192.168.1.30 gone"))
        assertEquals(true, file.isFile)
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.open(Page.Journal)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        compose.onNodeWithText("Dernier plantage").assertIsDisplayed()
        compose.onNodeWithText("java.lang.IllegalStateException: TV at <ip> gone").assertIsDisplayed()
        compose.onNode(hasText("Allcast s’est arrêté le", substring = true)).assertIsDisplayed()
        val copied = vm.journalText()
        assertEquals(true, "Last crash · " in copied && "TV at <ip> gone" in copied)
        assertEquals(false, "192.168" in copied)

        compose.onNodeWithText("Effacer").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Dernier plantage").assertDoesNotExist()
        assertEquals(false, file.exists())
        assertEquals(null, vm.lastCrash.value)
        assertEquals(false, "Last crash" in vm.journalText())
    }
}
