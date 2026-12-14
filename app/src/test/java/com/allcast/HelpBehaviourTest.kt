package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.discovery.MulticastCheck
import com.allcast.discovery.WakeState
import com.allcast.model.HelpTopic
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.SessionStatus
import com.allcast.ui.AllcastApp
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * Feature 4: the Help page replaces the old dialog; its topics open and close in place (TalkBack hears « Ouvert » or
 * « Fermé »); it opens on the right topic, open and in view, from where a problem shows, and back returns there; its
 * actions; and it stores nothing and changes no selection.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class HelpBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private val nothing = DiscoveryState(ssid = "Maison", live = false)
    private val nb = " "

    private fun start(setup: (MainViewModel) -> Unit): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        setup(vm)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        return vm
    }

    private fun page(vm: MainViewModel) = vm.nav.value.page

    private fun click(text: String) {
        // In a scrolling page, brought into view first.
        runCatching { compose.onNodeWithText(text).performScrollTo() }
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    private fun stateIs(text: String, state: String) =
        compose.onNodeWithText(text).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, state))

    @Test fun settingsHelpOpensThePage() {
        val vm = start { it.open(Page.Settings) }
        compose.onNodeWithContentDescription("Aide").performClick()
        compose.waitForIdle()
        assertEquals(Page.Help(null), page(vm))
        compose.onNode(hasText("Aide") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertIsDisplayed()
        compose.onAllNodes(isDialog()).assertCountEquals(0)
        // Opened from Settings: every topic closed.
        stateIs("Aucune TV trouvée", "Fermé")
        vm.back()
        compose.waitForIdle()
        assertEquals(Page.Settings, page(vm))
    }

    @Test fun aTopicOpensAndClosesInPlace() {
        start { it.openHelp() }
        val body = "Certaines applis interdisent la copie de leur écran"
        compose.onNodeWithText(body, substring = true).assertDoesNotExist()
        click("Image noire sur la TV")
        compose.onNodeWithText(body, substring = true).assertIsDisplayed()
        stateIs("Image noire sur la TV", "Ouvert")
        click("Image noire sur la TV")
        stateIs("Image noire sur la TV", "Fermé")
        compose.onNodeWithText(body, substring = true).assertDoesNotExist()
    }

    @Test fun aDeepLinkOpensItsTopicInView() {
        start { it.openHelp(HelpTopic.Lost) }
        compose.onNodeWithText("Connexion perdue").assertIsDisplayed()
        stateIs("Connexion perdue", "Ouvert")
        compose.onNodeWithText("Une TV qui redémarre avec une autre adresse", substring = true).assertIsDisplayed()
        // The others stay closed.
        stateIs("Image noire sur la TV", "Fermé")
    }

    @Test fun protectedContentLinksToTheBlackPicture() {
        val vm = start { it.seedMockupSession("tv-salon", elapsedMs = 60_000, status = SessionStatus.Protected) }
        click("Pourquoi du noir$nb?")
        assertEquals(Page.Help(HelpTopic.Black), page(vm))
        compose.onNodeWithText("Certaines applis interdisent la copie de leur écran", substring = true).assertIsDisplayed()
        vm.back()
        compose.waitForIdle()
        assertEquals(Page.Session, page(vm))
    }

    @Test fun aLostConnectionLinksToItsTopic() {
        val vm = start { it.seedMockupSession("tv-salon", elapsedMs = 60_000, status = SessionStatus.Lost) }
        click("Pourquoi la connexion est perdue$nb?")
        assertEquals(Page.Help(HelpTopic.Lost), page(vm))
        vm.back()
        compose.waitForIdle()
        assertEquals(Page.Session, page(vm))
    }

    private fun emptyHomeLink(state: DiscoveryState) {
        val link = "Pourquoi aucune TV n’est trouvée$nb?"
        val vm = start { it.seedDevices(emptyList(), state) }
        compose.onAllNodesWithText(link).assertCountEquals(1)
        click(link)
        assertEquals(Page.Help(HelpTopic.NoTv), page(vm))
        stateIs("Aucune TV trouvée", "Ouvert")
        vm.back()
        compose.waitForIdle()
        assertEquals(Page.Home, page(vm))
    }

    @Test fun theEmptyHomeHasOneLink() = emptyHomeLink(nothing)

    @Test fun theEmptyHomeHasOneLinkAfterTheFindings() = emptyHomeLink(nothing.copy(multicast = MulticastCheck.Heard))

    @Test fun theDelayedChipOpensHelp() {
        val vm = start { vm ->
            vm.seedDevices(MockupData.devices() + MockupData.delayedTv, MockupData.discovery)
            vm.openDevice(MockupData.delayedTv.id)
        }
        compose.onNode(SemanticsMatcher("opens help") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Ouvrir l’aide" })
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        compose.waitForIdle()
        assertEquals(Page.Help(HelpTopic.Delay), page(vm))
        // « Live » is no button.
        vm.back()
        vm.openDevice("tv-salon")
        compose.waitForIdle()
        compose.onNode(SemanticsMatcher("opens help") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Ouvrir l’aide" })
            .assertDoesNotExist()
    }

    @Test fun theMixedDelayBannerLinksToTheDelay() {
        val vm = start { it.seedMockupTwoTvs(60_000, second = "appletv-chambre") }
        click("Pourquoi ce retard$nb?")
        assertEquals(Page.Help(HelpTopic.Delay), page(vm))
    }

    @Test fun theSessionMenuOpensHelp() {
        val vm = start { it.seedMockupSession("tv-salon", elapsedMs = 60_000) }
        compose.onNodeWithContentDescription("Plus d’options").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Aide").performClick()
        compose.waitForIdle()
        assertEquals(Page.Help(null), page(vm))
        vm.back()
        compose.waitForIdle()
        assertEquals(Page.Session, page(vm))
    }

    @Test fun replayTheIntroduction() {
        val vm = start { it.openHelp() }
        click("Revoir la présentation")
        assertEquals(Page.Home, page(vm))
        var done = true
        repeat(80) {
            compose.waitForIdle()
            ShadowLooper.idleMainLooper()
            done = runBlocking { app.settings.settings.first().onboardingDone }
            if (!done) return@repeat
            Thread.sleep(25)
        }
        assertFalse(done)
    }

    @Test fun theTechnicalLogFromHelpAndBack() {
        val vm = start { it.openHelp() }
        click("Journal technique")
        assertEquals(Page.Journal, page(vm))
        vm.back()
        compose.waitForIdle()
        assertEquals(Page.Help(null), page(vm))
    }

    @Test fun helpKeepsTheSelectionAndThePickedProtocol() {
        val vm = start { vm ->
            vm.select("tv-salon")
            vm.choose("tv-salon", Protocol.AirPlay)
        }
        vm.openHelp(HelpTopic.Protocol)
        compose.waitForIdle()
        vm.back()
        compose.waitForIdle()
        assertEquals("tv-salon", vm.nav.value.selected)
        assertEquals("tv-salon" to Protocol.AirPlay, vm.pick.value)
    }

    @Test fun helpStoresNothing() {
        val vm = start { it.openHelp() }
        val before = runBlocking { app.settings.settings.first() }
        click("Image noire sur la TV")
        click("Deux TV à la fois")
        vm.back()
        compose.waitForIdle()
        assertEquals(before, runBlocking { app.settings.settings.first() })
    }

    @Test fun privateAppsLinks() {
        val vm = start { it.open(Page.PrivateApps) }
        click("Comment ça marche")
        assertEquals(Page.Help(HelpTopic.PrivateApps), page(vm))
        click("Choisir les applis privées")
        assertEquals(Page.PrivateApps, page(vm))

        // The session's banner while a private app is in front (the phone may name it).
        vm.seedMockupSession(
            "tv-salon", elapsedMs = 60_000, status = SessionStatus.Paused,
            pauseReason = PauseReason.Private, tvCard = true, privateApp = "Ma Banque",
        )
        compose.waitForIdle()
        click("Comment ça marche")
        assertEquals(Page.Help(HelpTopic.PrivateApps), page(vm))
    }

    @Test fun theFrozenPictureLinksToWhatTheTvShows() {
        val vm = start {
            it.seedMockupSession("tv-salon", elapsedMs = 60_000, status = SessionStatus.Paused, pauseReason = PauseReason.User, tvCard = false)
        }
        click("Ce que montre la TV")
        assertEquals(Page.Help(HelpTopic.Paused), page(vm))
    }

    @Test fun addATvHasItsHelp() {
        val vm = start { it.seedMockupSession("tv-salon", elapsedMs = 60_000) }
        vm.openAddTv()
        compose.waitForIdle()
        assertEquals(Page.AddTv, page(vm))
        compose.onNodeWithContentDescription("Aide").performClick()
        compose.waitForIdle()
        assertEquals(Page.Help(HelpTopic.TwoTvs), page(vm))
        vm.back()
        compose.waitForIdle()
        assertEquals(Page.AddTv, page(vm))
    }

    @Test fun aTwoTvSessionLinksToItsTopic() {
        val vm = start { it.seedMockupTwoTvs(60_000) }
        click("À propos de deux TV")
        assertEquals(Page.Help(HelpTopic.TwoTvs), page(vm))
    }

    @Test fun aTvThatDidNotWakeLinksToHowToAllowIt() {
        val link = "Comment l’autoriser"
        val vm = start { vm ->
            vm.seedDevices(listOf(MockupData.standbyTv), nothing)
            vm.select(MockupData.standbyTv.id)
            vm.seedWake(MockupData.standbyTv.id, WakeState.Waiting)
        }
        compose.onNodeWithText(link).assertDoesNotExist()
        vm.seedWake(MockupData.standbyTv.id, WakeState.NoAnswer)
        compose.waitForIdle()
        click(link)
        assertEquals(Page.Help(HelpTopic.Wake), page(vm))
    }

    @Test fun checkTheNetworkAgainSearchesFromHome() {
        val vm = start { vm ->
            vm.seedDevices(emptyList(), nothing)
            vm.openHelp(HelpTopic.NoTv)
        }
        val before = app.discovery.refreshes
        click("Vérifier à nouveau le réseau")
        assertEquals(Page.Home, page(vm))
        assertEquals(before + 1, app.discovery.refreshes)
    }

    @Test fun theMiracastPageOpensItsTopic() {
        val vm = start { it.openDevice("tv-cuisine") }
        compose.onNodeWithContentDescription("Aide").performClick()
        compose.waitForIdle()
        assertEquals(Page.Help(HelpTopic.Miracast), page(vm))
        compose.onNodeWithText("Ce sont les réglages de diffusion d’Android", substring = true).assertIsDisplayed()
    }

    /** Connecting and Pin leave the trail only while on top of it: a Help page above them would strand them. */
    @Test fun noHelpFromTheConnectionStepsOrTheCode() {
        val dir = listOf(File("src/main/java/com/allcast/ui/device"), File("app/src/main/java/com/allcast/ui/device")).first { it.isDirectory }
        listOf("Connecting.kt", "Pin.kt").forEach { name ->
            val text = File(dir, name).readText()
            assertFalse(name, "openHelp" in text || "HelpLink" in text || "Page.Help" in text)
        }
        assertTrue(File(dir, "ScreenTab.kt").readText().contains("openHelp"))
    }
}
