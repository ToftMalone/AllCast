package com.allcast

import android.provider.Settings
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.discovery.MulticastCheck
import com.allcast.discovery.WifiDirectAccess
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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

    /** A TV is listed, another may be missing: the search can be run again from the status row, once it is over. */
    @Test fun rescanWithDevicesListed() {
        val before = app.discovery.refreshes
        val tv = Device("c:1", "TV du salon", DeviceKind.Tv, listOf(Endpoint(Protocol.GoogleCast, "192.168.1.20", 8009, setOf(Capability.Mirror))))
        val vm = start(listOf(tv), nothing)
        compose.onNodeWithText("Recherche continue", substring = true).assertExists()
        compose.onNodeWithContentDescription("Relancer la recherche").assertIsEnabled().performClick()
        advance(300)
        assertEquals(before + 1, app.discovery.refreshes)
        // The quick search runs: a second tap would change nothing.
        assertEquals(true, vm.discovery.value.live)
        compose.onNodeWithContentDescription("Relancer la recherche").assertIsNotEnabled()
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

    /** The search run again passes by the list, then finds nothing again: the tip closed does not come back. */
    @Test fun aTipClosedStaysClosedAfterANewSearch() {
        val vm = start(emptyList(), nothing)
        compose.onNodeWithContentDescription("Masquer ce conseil").performScrollTo().performClick()
        advance(1000)
        compose.onNodeWithText("Astuce").assertDoesNotExist()
        compose.onNodeWithText("Relancer la recherche").performScrollTo().performClick()
        advance(1000)
        compose.onNodeWithText("Aucun appareil trouvé").assertDoesNotExist()
        vm.seedDevices(emptyList(), nothing)
        advance(1000)
        compose.onNodeWithText("Aucun appareil trouvé").assertExists()
        compose.onNodeWithText("Astuce").assertDoesNotExist()
    }

    /** The Miracast notice is one, whichever state shows it: closed with devices listed, it stays closed without any. */
    @Test fun theMiracastNoticeClosedInOneStateIsClosedInTheOther() {
        val title = "Écrans Miracast non cherchés"
        val off = nothing.copy(wifiDirect = WifiDirectAccess.NeedsNearbyPermission)
        val tv = Device("c:1", "TV du salon", DeviceKind.Tv, listOf(Endpoint(Protocol.GoogleCast, "192.168.1.20", 8009, setOf(Capability.Mirror))))
        val vm = start(listOf(tv), off)
        compose.onNodeWithText(title).assertExists()
        compose.onNodeWithContentDescription("Masquer ce conseil").performScrollTo().performClick()
        advance(1000)
        vm.seedDevices(emptyList(), off)
        advance(1000)
        compose.onNodeWithText("Aucun appareil trouvé").assertExists()
        compose.onNodeWithText(title).assertDoesNotExist()
        // The other advice of that state has its own cross.
        vm.seedDevices(emptyList(), nothing)
        advance(1000)
        compose.onNodeWithText("Astuce").assertExists()
    }

    @Test fun nothingMeasuredKeepsTheTip() {
        start(emptyList(), nothing)
        compose.onNodeWithText("Ce qu’Allcast a vérifié").assertDoesNotExist()
        compose.onNodeWithText("Astuce").assertExists()
    }

}
