package com.allcast

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.capture.MirrorService
import com.allcast.cast.BusyQuestion
import com.allcast.cast.CastController
import com.allcast.cast.CastResult
import com.allcast.cast.ProjectionGrant
import com.allcast.cast.RunningApp
import com.allcast.cast.TvAnswer
import com.allcast.data.ThemeMode
import com.allcast.model.DeviceState
import com.allcast.model.Protocol
import com.allcast.session.CastNotifications
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * « Remplacer ce qui passe ? » through the real pages and core, over a fake phone and TV: a TV already in use is asked
 * about before the cast starts. Its pictures are saved too, the dialog over its page.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = MediaCastApp::class)
class BusyTvBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<MediaCastApp>()
    private val title = "Remplacer ce qui passe\u00A0?"
    private val named = "YouTube est en cours sur la TV du salon. Votre diffusion prendra sa place."
    private val unnamed = "Quelque chose est déjà en cours sur la TV du salon. Votre diffusion prendra sa place."

    /** The living-room TV's page, the TV announcing [activity] (null: something, without its name). */
    private fun start(activity: String? = "YouTube", dark: Boolean = false): MainViewModel {
        runBlocking {
            app.settings.setOnboardingDone(true)
            app.settings.setTheme(if (dark) ThemeMode.Dark else ThemeMode.Light)
        }
        app.protocol.inUse = { TvAnswer.Runs(RunningApp(activity)) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.seedDevices(
            MockupData.devices().map { d ->
                if (d.id != "tv-salon") d
                else d.copy(state = DeviceState.Busy, activity = activity, endpoints = d.endpoints.map { it.copy(busy = it.protocol == Protocol.GoogleCast) })
            },
            DiscoveryState(ssid = MockupData.SSID, live = false),
        )
        vm.navigate { NavState(selected = "tv-salon", page = Page.Device("tv-salon")) }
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
        runCatching { compose.onNodeWithText(text).scrollIntoSight(compose) }
        advance(300)
        compose.onNodeWithText(text).performClick()
        advance(1500)
    }

    /** The page and, over it, the dialog's own window (Android draws the veil between them; not in a test's picture). */
    private fun picture(name: String) {
        val page = compose.onNode(isRoot() and !hasAnyDescendant(isDialog())).captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, true)
        val dialog = compose.onNode(isDialog()).captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false)
        Canvas(page).apply {
            drawColor(0x52000000)
            drawBitmap(dialog, (page.width - dialog.width) / 2f, (page.height - dialog.height) / 2f, null)
        }
        saveBitmap(name, page)
    }

    @Test fun annulerLeavesTheTvAlone() {
        val vm = start()
        compose.onNodeWithText("Occupée par YouTube").assertExists()
        click("Dupliquer l’écran")
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText(named).assertIsDisplayed()
        // Neither the service nor Android's consent before the answer.
        assertEquals(0, app.host.prepared)
        assertNull(app.cast.requests.value)
        picture("TV-occupee-clair")
        click("Annuler")
        compose.onNodeWithText(title).assertDoesNotExist()
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        assertFalse(app.cast.casting)
        assertEquals(0, app.host.prepared + app.protocol.connects)
        compose.onNodeWithText("Dupliquer l’écran").assertExists()
    }

    @Test fun remplacerGoesOnToTheConsentAndCasts() {
        start()
        click("Dupliquer l’écran")
        click("Remplacer")
        compose.onNodeWithText(title).assertDoesNotExist()
        assertTrue(app.cast.requests.value is CastController.Request.Consent)
        app.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advance(1500)
        compose.onNodeWithText(title).assertDoesNotExist()
        assertNotNull(app.cast.session.value)
    }

    @Test fun photosAndVideosAskTheSame() {
        val vm = start()
        vm.setSource(com.allcast.model.ScreenSource.Media)
        advance(500)
        click("Choisir des photos et vidéos")
        compose.onNodeWithText(named).assertIsDisplayed()
        assertEquals(emptyList<String>(), app.host.calls)
        click("Remplacer")
        assertEquals(true, app.cast.session.value?.isMedia)
    }

    @Test fun withoutTheAppsName() {
        start(activity = null)
        click("Dupliquer l’écran")
        compose.onNodeWithText(unnamed).assertIsDisplayed()
        picture("TV-occupee-sans-nom-clair")
    }

    @Test fun dark() {
        start(dark = true)
        click("Dupliquer l’écran")
        picture("TV-occupee-sombre")
    }

    @Test @Config(qualifiers = "fr-w360dp-h1100dp-xhdpi", fontScale = 1.3f)
    fun narrowWithLargeText() {
        start(activity = "Une application au nom vraiment très long")
        click("Dupliquer l’écran")
        picture("TV-occupee-360-grand-texte")
        compose.onNodeWithText("Remplacer").assertIsDisplayed()
        compose.onNodeWithText("Annuler").assertIsDisplayed()
    }

    /** The TV says so only once connected to: the same dialog over « Connexion en cours », and « Annuler » leaves it. */
    @Test fun askedWhileConnecting() {
        app.protocol.behaviour = { ctx ->
            ctx.replacing(RunningApp("YouTube", "233637DE"))?.let { CastResult.Err(it) } ?: CastResult.Ok(com.allcast.cast.CastControllerTest.FakeConnection())
        }
        val vm = start()
        app.protocol.inUse = { TvAnswer.Free }
        click("Dupliquer l’écran")
        app.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advance(1500)
        compose.onNodeWithText(named).assertIsDisplayed()
        picture("TV-occupee-connexion")
        // « Annuler » is on the page behind too: the dialog's.
        compose.onNode(hasText("Annuler") and androidx.compose.ui.test.hasAnyAncestor(isDialog())).performClick()
        advance(1500)
        compose.onNodeWithText(title).assertDoesNotExist()
        assertFalse(app.cast.casting)
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        assertEquals("stop 0", app.host.calls.last())
    }

    @Test fun theNotificationSaysToComeBack() {
        val n = CastNotifications.asking(app, MirrorService::class.java, media = false, BusyQuestion("tv", "TV du salon – Philips", "YouTube"))
        assertEquals("YouTube est en cours sur la TV du salon. Touchez pour répondre.", n.extras.getString(Notification.EXTRA_TEXT))
        assertNotNull(n.contentIntent)
        val o = CastNotifications.asking(app, MirrorService::class.java, media = true, BusyQuestion("tv", "Chromecast", null))
        assertEquals("Quelque chose est déjà en cours sur Chromecast. Touchez pour répondre.", o.extras.getString(Notification.EXTRA_TEXT))
    }
}
