package com.allcast

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import java.io.File
import java.util.concurrent.TimeUnit
import com.allcast.model.Protocol
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** The cast flow: Écran tab, Connexion en cours, code AirPlay (design/spec/02-cast-flow.md §2–4). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class CastflowScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val screenTab = NavState(selected = "tv-salon", page = Page.Device("tv-salon"))

    @Test fun ecran() {
        compose.shot("Ecran", nav = screenTab)
        // The app's main button, whole and clear of the dock's fade (the bottom 120 dp).
        val bottom = compose.onNode(hasText("Dupliquer l’écran") and hasClickAction()).fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("$bottom", bottom / compose.density.density <= 844 - 120)
    }
    @Test fun ecranDark() = compose.shot("Ecran-sombre", dark = true, nav = screenTab)

    // No mockup: « Diffuser avec » between the mode cards and « Dupliquer l’écran », AirPlay
    // picked over the recommended Google Cast. A taller frame shows the whole page above the dock.
    private val airPlayPicked: (MainViewModel) -> Unit = { it.choose("tv-salon", Protocol.AirPlay) }
    @Test @Config(qualifiers = "+h1100dp")
    fun ecranProtocol() = compose.shot("Ecran-protocole", nav = screenTab, setup = airPlayPicked)
    @Test @Config(qualifiers = "+h1100dp-night")
    fun ecranProtocolDark() = compose.shot("Ecran-protocole-sombre", dark = true, nav = screenTab, setup = airPlayPicked)
    @Test @Config(qualifiers = "+h1100dp")
    fun ecranProtocolRecommended() = compose.shot("Ecran-protocole-recommande", nav = screenTab)

    // No mockup: the page of a Samsung TV on standby.
    private val standbyTab = NavState(selected = MockupData.standbyTv.id, page = Page.Device(MockupData.standbyTv.id))
    private val standby: (MainViewModel) -> Unit = { it.seedDevices(MockupData.devices() + MockupData.standbyTv, MockupData.discovery) }
    @Test fun ecranStandby() = compose.shot("Ecran-veille", nav = standbyTab, setup = standby)
    @Test fun ecranStandbyDark() = compose.shot("Ecran-veille-sombre", dark = true, nav = standbyTab, setup = standby)

    // No mockup: the phone's Wi-Fi link is weak (−72 dBm on 2.4 GHz) before the cast; the page warns, the button stays.
    private val weakWifi: (MainViewModel) -> Unit = { it.seedWifiLink(com.allcast.model.WifiLink(-72, 2437, 72, 4)) }
    // A taller frame: the « Ne pas déranger » tip and the banner would push « Dupliquer l’écran » under the dock in 844 dp.
    @Test @Config(qualifiers = "+h1100dp")
    fun ecranWifiWeak() = compose.shot("Ecran-wifi-faible", nav = screenTab, setup = weakWifi)
    @Test @Config(qualifiers = "+h1100dp-night")
    fun ecranWifiWeakDark() = compose.shot("Ecran-wifi-faible-sombre", dark = true, nav = screenTab, setup = weakWifi)

    // No mockup: the page of the TV being cast (« Voir la diffusion » instead of « Dupliquer l’écran »).
    private val casting: (MainViewModel) -> Unit = { vm ->
        vm.seedMockupSession("tv-salon", elapsedMs = 60_000)
        vm.navigate { screenTab }
    }
    @Test fun ecranCasting() = compose.shot("Ecran-diffusion", setup = casting)
    @Test fun ecranCastingDark() = compose.shot("Ecran-diffusion-sombre", dark = true, setup = casting)

    // No mockup: a Google Cast device failed its device authentication (when enforced); back on its page, the snackbar.
    private val notAuthentic: (MainViewModel) -> Unit = { it.seedNotice(R.string.cast_error_not_authentic) }
    @Test fun ecranNotAuthentic() = compose.shot("Ecran-non-authentique", nav = screenTab, setup = notAuthentic)
    @Test fun ecranNotAuthenticDark() = compose.shot("Ecran-non-authentique-sombre", dark = true, nav = screenTab, setup = notAuthentic)

    // The mockup shows the second step in progress, as the protocol would report it.
    private val connecting: (MainViewModel) -> Unit = { vm ->
        vm.seedConnection(ConnectState("tv-salon", com.allcast.model.Protocol.GoogleCast, step = 1))
        vm.navigate { NavState(selected = "tv-salon", page = Page.Connecting("tv-salon")) }
    }

    @Test fun connexion() = compose.shot("Connexion", advanceMs = 1000, setup = connecting)
    @Test fun connexionDark() = compose.shot("Connexion-sombre", dark = true, advanceMs = 1000, setup = connecting)

    // The Apple TV asks for a code; the mockup shows its first two digits typed.
    @Test fun pin() = pinShot("Connexion-PIN", dark = false)
    @Test fun pinDark() = pinShot("Connexion-PIN-sombre", dark = true)

    // No mockup: the code typed before was wrong; the page says it under the code (not in the snackbar).
    private val wrongPin: (MainViewModel) -> Unit = { vm ->
        vm.seedPin(com.allcast.cast.CastController.PinRequest("appletv-chambre", com.allcast.model.Protocol.AirPlay, attempt = 2))
        vm.navigate { NavState(selected = "appletv-chambre", page = Page.Pin("appletv-chambre")) }
    }
    @Test fun pinWrong() = compose.shot("Connexion-PIN-incorrect", setup = wrongPin)
    @Test fun pinWrongDark() = compose.shot("Connexion-PIN-incorrect-sombre", dark = true, setup = wrongPin)

    private fun pinShot(name: String, dark: Boolean) {
        compose.shot(name, dark = dark) { it.navigate { NavState(selected = "appletv-chambre", page = Page.Pin("appletv-chambre")) } }
        "48".forEach { digit ->
            compose.onNodeWithText(digit.toString()).performClick()
            compose.advance(400)
        }
        compose.advance(1000)
        compose.save(name)
    }
}

private fun ComposeContentTestRule.advance(ms: Long) {
    var t = 0L
    while (t < ms) {
        mainClock.advanceTimeBy(100)
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        t += 100
    }
}

/** Saves the screen again as `build/screenshots/<name>.png` (after [shot], once the test has interacted with it). */
private fun ComposeContentTestRule.save(name: String) {
    val bitmap = onRoot().captureToImage().asAndroidBitmap()
    val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
    File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}
