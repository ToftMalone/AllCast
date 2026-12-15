package com.allcast

import android.os.SystemClock
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyDescendant
import com.allcast.capture.focus.UsageAccess
import com.allcast.data.AppEntry
import com.allcast.data.InstalledApps
import com.allcast.model.PauseReason
import com.allcast.model.PrivateGuard
import com.allcast.model.SessionStatus
import com.allcast.model.Protocol
import com.allcast.model.ProtocolOrigin
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What TalkBack is given (one node per segment with the control and its place, a figure not measured yet said
 * « valeur inconnue »), why the session uses its protocol, and the device page once its device has left.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1980dp-xhdpi", application = FakeApp::class)
class AccessibilityTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    private fun start(setup: (MainViewModel) -> Unit): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        setup(vm)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        return vm
    }

    @Test fun eachSegmentSaysItsControlAndItsPlace() {
        start { it.open(Page.Settings) }
        compose.onNodeWithContentDescription("Qualité par défaut, Auto, 1 sur 4")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelected()
        compose.onNodeWithContentDescription("Qualité par défaut, Fluide, 2 sur 4").assertIsNotSelected()
        // The label itself is not read a second time.
        compose.onNodeWithText("Fluide").assertDoesNotExist()
    }

    private fun session(origin: ProtocolOrigin, protocol: Protocol) = start { vm ->
        vm.sessionInfoExpanded.value = true
        // Nothing measured yet: the figures show « — ».
        vm.seedSession(ScreenSession("tv-salon", protocol, ScreenSource.WholeScreen, SystemClock.elapsedRealtime(), origin = origin))
        vm.navigate { NavState(selected = "tv-salon", page = Page.Session) }
    }

    @Test fun theSessionSaysWhyItsProtocol() {
        session(ProtocolOrigin.Fallback(Protocol.GoogleCast), Protocol.AirPlay)
        compose.onNodeWithText("Utilisé parce que Google Cast a échoué avec cet appareil.").assertExists()
        compose.onNodeWithContentDescription("Latence, valeur inconnue").assertExists()
    }

    @Test fun aProtocolPickedByTheUserIsSaidSo() {
        session(ProtocolOrigin.Picked, Protocol.AirPlay)
        compose.onNodeWithText("Choisi par vous sur la carte de l’appareil.").assertExists()
        compose.onNodeWithText("Recommandé par Allcast : c’est le plus fluide pour cet appareil.").assertDoesNotExist()
    }

    @Test fun theDevicePageSaysItsDeviceLeft() {
        lateinit var name: String
        val vm = start { vm ->
            val d = vm.devices.value.first()
            name = d.name
            vm.openDevice(d.id)
        }
        // The TV goes to standby: no blank page, its name and why, with a way to search again.
        vm.seedDevices(emptyList())
        compose.waitForIdle()
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithText("Cet appareil n’est plus sur le réseau").assertIsDisplayed()
        val before = app.discovery.refreshes
        compose.onNodeWithText("Relancer la recherche").performClick()
        compose.waitForIdle()
        assertEquals(before + 1, app.discovery.refreshes)
        compose.onNodeWithText("Tous les appareils").performClick()
        compose.waitForIdle()
        assertEquals(Page.Home, vm.nav.value.page)
    }

    @Test fun thePausedCardIsDescribedAndAPrivateAppHasNoResume() {
        start { vm ->
            vm.seedSession(
                ScreenSession(
                    "tv-salon", Protocol.GoogleCast, ScreenSource.WholeScreen, SystemClock.elapsedRealtime(),
                    status = SessionStatus.Paused, pauseReason = PauseReason.Private, pausedSince = SystemClock.elapsedRealtime(),
                    tvCard = true, privateGuard = PrivateGuard.Watching, privateApp = "Messages",
                ),
            )
            vm.navigate { NavState(selected = "tv-salon", page = Page.Session) }
        }
        compose.onNodeWithContentDescription("Aperçu : la TV affiche « Appli privée masquée »").assertExists()
        compose.onNodeWithText("Messages fait partie de vos applis privées : la TV affiche « Appli privée masquée » jusqu’à ce que vous la quittiez.").assertExists()
        compose.onNodeWithText("Reprendre").assertDoesNotExist()
    }

    @Test fun privateAppRowsAreSwitchesNamedByTheirAppAndBigEnough() {
        val icon = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
        InstalledApps.override = listOf(AppEntry("org.example.bank", "Ma Banque", icon, false))
        UsageAccess.override = false
        try {
            start { it.open(Page.PrivateApps) }
            val row = compose.onNode(hasText("Ma Banque") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            row.assertIsOff()
            val size = row.fetchSemanticsNode().size
            val density = compose.density.density
            assertTrue(size.height / density >= 48f)
            // Without usage access, the page says so and opens the settings.
            compose.onNodeWithText("Accès aux données d’utilisation nécessaire").assertExists()
            compose.onNodeWithText("Autoriser l’accès").assertExists()
        } finally {
            InstalledApps.override = null
            UsageAccess.override = null
        }
    }

    // The network check and the Wi-Fi link.

    @Test fun theFindingsAreAHeadingThenALiveRegionAndTheVpnButtonIsLargeEnough() {
        start { it.seedDevices(emptyList(), DiscoveryState(ssid = "Maison", live = false, vpn = true, multicast = com.allcast.discovery.MulticastCheck.Silent)) }
        compose.onNodeWithText("Ce qu’Allcast a vérifié").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion) and hasAnyDescendant(hasText("Un VPN est actif")))
            .assertExists()
        val button = compose.onNodeWithText("Réglages du VPN", useUnmergedTree = false).fetchSemanticsNode()
        val density = compose.density
        with(density) {
            assertTrue("VPN button ${button.touchBoundsInRoot.height.toDp()}", button.touchBoundsInRoot.height.toDp() >= 48.dp)
        }
    }

    @Test fun theWifiLinkCardHasAHeadingAndReadsLabelAndValue() {
        start { vm ->
            vm.sessionInfoExpanded.value = true
            vm.seedWifiLink(com.allcast.model.WifiLink(-71, 2437, 72, 4))
            vm.seedSession(ScreenSession("tv-salon", Protocol.GoogleCast, ScreenSource.WholeScreen, SystemClock.elapsedRealtime()))
            vm.navigate { NavState(selected = "tv-salon", page = Page.Session) }
        }
        compose.onNodeWithText("Wi-Fi du téléphone").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("Signal").assertExists()
        compose.onNodeWithText("−71 dBm · moyen").assertExists()
        compose.onNodeWithText("2,4 GHz").assertExists()
        compose.onNodeWithText("Wi-Fi 4 (802.11n)").assertExists()
        compose.onNodeWithText("Liaison Wi-Fi faible").assertExists()
    }

    // Help.

    @Test fun helpTopicsAreButtonsWithTheirStateAndTitlesAreHeadings() {
        start { it.openHelp() }
        val sections = com.allcast.ui.help.helpSections(android.os.Build.VERSION.SDK_INT, false)
        val res = app.resources
        sections.forEach { section ->
            compose.onNode(hasText(res.getString(section.title)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
            section.entries.forEach { e ->
                compose.onNode(hasText(res.getString(e.title)))
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Réduit"))
                    .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            }
        }
        // A topic's header reaches 48 dp to the touch.
        val header = compose.onNodeWithText("Image noire sur la TV").fetchSemanticsNode()
        with(compose.density) { assertTrue(header.touchBoundsInRoot.height.toDp() >= 48.dp) }
    }
}
