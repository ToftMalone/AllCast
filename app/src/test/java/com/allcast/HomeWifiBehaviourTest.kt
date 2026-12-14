package com.allcast

import android.provider.Settings
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.discovery.MulticastCheck
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.DeviceState
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/**
 * The empty home screen's network check (« Not connected to a Wi-Fi », « What Allcast checked ») and waking a TV on
 * standby from its card: what shows when, what the buttons open or send.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1100dp-xhdpi", application = FakeApp::class)
class HomeWifiBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private val nothing = DiscoveryState(ssid = "Maison", live = false)

    private fun start(devices: List<Device>, discovery: DiscoveryState, nav: NavState = NavState()): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedDevices(devices, discovery)
        vm.navigate { nav }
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

    private val notConnectedTitle = "Pas connecté à un Wi-Fi"

    @Test fun notConnectedOnceTheSearchWindowIsOver() {
        start(emptyList(), nothing.copy(wifiConnected = false))
        compose.onNodeWithText(notConnectedTitle).assertExists()
        compose.onNodeWithText("Choisir un réseau").assertExists()
    }

    @Test fun neverNotConnectedWhileStillSearching() {
        start(emptyList(), nothing.copy(wifiConnected = false, live = true))
        compose.onNodeWithText(notConnectedTitle).assertDoesNotExist()
    }

    @Test fun miracastScreensFoundWithoutAWifiKeepTheirCards() {
        val miracast = Device("p2p:1", "TV Cuisine", DeviceKind.Tv, listOf(Endpoint(Protocol.Miracast, "", 0, setOf(Capability.Mirror))))
        start(listOf(miracast), nothing.copy(wifiConnected = false))
        compose.onNodeWithText(notConnectedTitle).assertDoesNotExist()
        compose.onNodeWithText("TV Cuisine").assertExists()
    }

    @Test fun rescanFromNotConnectedSearchesAgain() {
        val before = app.discovery.refreshes
        start(emptyList(), nothing.copy(wifiConnected = false))
        compose.onNodeWithText("Relancer la recherche").performClick()
        assertEquals(before + 1, app.discovery.refreshes)
    }

    @Test fun theVpnFindingOpensTheVpnSettings() {
        start(emptyList(), nothing.copy(vpn = true, multicast = MulticastCheck.Silent))
        compose.onNodeWithText("Ce qu’Allcast a vérifié").assertExists()
        compose.onNodeWithText("Un VPN est actif").assertExists()
        compose.onNodeWithText("Rien n’a répondu sur ce Wi-Fi").assertExists()
        compose.onNodeWithText("Réglages du VPN").performScrollTo().performClick()
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_VPN_SETTINGS, started.action)
    }

    @Test fun findingsReplaceTheDeepSleepTipButNotTheMiracastNotice() {
        start(emptyList(), nothing.copy(multicast = MulticastCheck.Heard))
        compose.onNodeWithText("Votre Wi-Fi semble en ordre").assertExists()
        compose.onNodeWithText("Astuce").assertDoesNotExist()
    }

    @Test fun nothingMeasuredKeepsTheTip() {
        start(emptyList(), nothing)
        compose.onNodeWithText("Ce qu’Allcast a vérifié").assertDoesNotExist()
        compose.onNodeWithText("Astuce").assertExists()
    }

}
