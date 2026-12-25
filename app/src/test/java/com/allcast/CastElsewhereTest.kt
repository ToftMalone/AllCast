package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.ProjectionGrant
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.ScreenSource
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * The cast that runs, seen from the rest of the app, with the real core over a fake phone and TV ([MediaCastApp]): its
 * TV's card while discovery does not find it, the notification's way back while it starts, « Son sur la TV » in
 * Réglages.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1100dp-xhdpi", application = MediaCastApp::class)
class CastElsewhereTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<MediaCastApp>()
    private val name = "TV du salon – Philips"
    private val bureau = MockupData.devices().first { it.id == "chromecast-bureau" }
    private val searched = DiscoveryState(ssid = MockupData.SSID, live = false)

    private fun start(): MainViewModel {
        runBlocking {
            app.settings.setOnboardingDone(true)
            app.settings.markAsked("media")
        }
        val vm = MainViewModel(app)
        vm.seedMockup()
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        advance(1500)
        return vm
    }

    private fun advance(ms: Long) {
        var t = 0L
        while (t < ms) {
            compose.mainClock.advanceTimeBy(100)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            t += 100
        }
    }

    private fun click(text: String) {
        runCatching { compose.onNodeWithText(text).performScrollTo() }
        advance(300)
        compose.onNodeWithText(text).performClick()
        advance(1500)
    }

    /** « Dupliquer l’écran » on the living-room TV, Android's consent given. */
    private fun castScreen(vm: MainViewModel) {
        assertTrue(vm.startMirroring("tv-salon"))
        advance(300)
        app.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advance(1000)
    }

    /** The TV left discovery's list (it no longer answers, or was turned off): its card stays, and leads to the cast. */
    @Test fun theTvBeingCastKeepsItsCardWhileDiscoveryDoesNotFindIt() {
        val vm = start()
        castScreen(vm)
        vm.home()
        vm.seedDevices(emptyList(), searched)
        advance(1500)
        compose.onNodeWithText("Aucun appareil trouvé").assertDoesNotExist()
        compose.onNodeWithText("duplication en cours").assertIsDisplayed()
        compose.onNodeWithText("1 appareil").assertIsDisplayed()
        // Recherche finds it too.
        vm.searchQuery.value = "salon"
        vm.open(Page.Search)
        advance(1500)
        compose.onNodeWithText("duplication en cours").assertIsDisplayed()
        vm.back()
        advance(1500)
        // Without the Wi-Fi either: the row says so, and the card stays.
        vm.seedDevices(emptyList(), searched.copy(wifiOn = false))
        advance(1000)
        compose.onNodeWithText("Le Wi-Fi est désactivé").assertIsDisplayed()
        compose.onNodeWithText("Activer le Wi-Fi").assertDoesNotExist()
        // On, but on no network: the row does not say it searches one.
        vm.seedDevices(emptyList(), searched.copy(ssid = null, wifiConnected = false))
        advance(1000)
        compose.onNodeWithText("Pas connecté à un Wi-Fi").assertIsDisplayed()
        vm.seedDevices(emptyList(), searched.copy(wifiOn = false))
        advance(1000)
        click(name)
        assertEquals(NavState(selected = "tv-salon", page = Page.Device("tv-salon")), vm.nav.value)
        click("Voir la diffusion")
        assertEquals(Page.Session, vm.nav.value.page)
        // The cast over, nothing is remembered of its TV.
        app.cast.stopSession()
        advance(1500)
        assertEquals(Page.Home, vm.nav.value.page)
        compose.onNodeWithText(name).assertDoesNotExist()
        compose.onNodeWithText("Activer le Wi-Fi").assertIsDisplayed()
    }

    /** Only its AirPlay side heard so far, so another id: the TV is listed once, as the cast holds it, and the idle one is recommended. */
    @Test fun theTvBeingCastIsListedOnceWhenDiscoveryNamesItOtherwise() {
        val vm = start()
        castScreen(vm)
        vm.home()
        val twin = Device(
            "ip:192.168.1.31", "Philips 55", DeviceKind.Tv,
            listOf(Endpoint(Protocol.AirPlay, "192.168.1.31", 7000, setOf(Capability.Mirror))),
        )
        vm.seedDevices(listOf(twin, bureau), searched)
        advance(1500)
        assertEquals(listOf(bureau.id, "tv-salon"), vm.withCastDevice(vm.devices.value, "tv-salon").map { it.id })
        compose.onNodeWithText("Philips 55").assertDoesNotExist()
        compose.onNodeWithText(name).assertIsDisplayed()
        compose.onNodeWithText(bureau.name).assertIsDisplayed()
        compose.onNodeWithText("2 appareils").assertIsDisplayed()
        compose.onNodeWithText("Recommandé").assertIsDisplayed()
        // Found whole again: discovery's own.
        vm.seedDevices(MockupData.devices(), searched)
        assertEquals(vm.devices.value, vm.withCastDevice(vm.devices.value, "tv-salon"))
        // No cast: discovery's list as it is.
        assertEquals(listOf(bureau), vm.withCastDevice(listOf(bureau), null))
    }

    /** The notification tapped while the TV has not answered yet: « Connexion en cours », then the cast's page as usual. */
    @Test fun theNotificationLeadsBackToTheConnectionThenToTheCast() {
        val vm = start()
        app.gate = CompletableDeferred()
        castScreen(vm)
        val connecting = NavState(selected = "tv-salon", page = Page.Connecting("tv-salon"))
        assertEquals(connecting, vm.nav.value)
        vm.openSession()
        assertEquals(connecting, vm.nav.value)
        vm.home()
        advance(1000)
        vm.openSession()
        advance(1000)
        assertEquals(connecting, vm.nav.value)
        app.gate!!.complete(Unit)
        advance(1500)
        assertEquals(Page.Session, vm.nav.value.page)
        assertEquals(listOf(Page.Home), vm.backTrail())
    }

    /** « Son sur la TV » in Réglages is the app's setting, during a cast of photos and videos too, whose sound goes on. */
    @Test fun theSoundSettingMovesDuringACastOfPhotosAndVideos() {
        runBlocking { app.settings.setSoundOnTv(true) }
        try {
            val vm = start()
            vm.setSource(ScreenSource.Media)
            assertTrue(vm.startMirroring("tv-salon"))
            advance(1000)
            assertEquals(true, vm.session.value?.isMedia)
            vm.open(Page.Settings)
            advance(1500)
            val row = compose.onNode(hasText("Son sur la TV") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            row.performScrollTo()
            advance(500)
            row.assertIsOn().performClick()
            soundOnceWritten(false)
            row.assertIsOff()
            assertEquals(true, vm.session.value?.soundOnTv)
            assertEquals(true, app.host.capture!!.sound)
            row.performClick()
            soundOnceWritten(true)
            row.assertIsOn()
        } finally {
            runBlocking { app.settings.setSoundOnTv(true) }
        }
    }

    /** The settings are written off the main thread: lets real time pass while the main looper runs. */
    private fun soundOnceWritten(on: Boolean) {
        var tries = 0
        while (runBlocking { app.settings.settings.first().soundOnTv } != on && tries++ < 80) {
            Thread.sleep(25)
            advance(100)
        }
        assertEquals(on, runBlocking { app.settings.settings.first().soundOnTv })
        advance(500)
    }
}
