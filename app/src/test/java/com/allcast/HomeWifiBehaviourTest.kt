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
import com.allcast.discovery.WakeSendResult
import com.allcast.discovery.WakeState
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

    // Waking a TV on standby.

    private val tv = MockupData.standbyTv

    @Test fun turnOnShowsOnlyForTheSelectedStandbyTvWithATarget() {
        val asleepNoTarget = tv.copy(id = "tv-2", name = "TV Bureau", wake = null)
        val on = tv.copy(id = "tv-3", name = "TV Salon", state = DeviceState.Idle)
        val vm = start(listOf(tv, asleepNoTarget, on), nothing, NavState(selected = tv.id))
        assertTrue(vm.canWake(tv))
        assertFalse(vm.canWake(asleepNoTarget))
        assertFalse(vm.canWake(on))
        compose.onNodeWithText("Allumer").assertExists()
        vm.select(asleepNoTarget.id)
        advance(800)
        compose.onNodeWithText("Allumer").assertDoesNotExist()
        // Not without local network access, nor without a Wi-Fi.
        vm.seedDevices(listOf(tv), nothing.copy(localNetwork = false))
        assertFalse(vm.canWake(tv))
        vm.seedDevices(listOf(tv), nothing.copy(wifiConnected = false))
        assertFalse(vm.canWake(tv))
    }

    @Test fun aTapSendsAndWatchesThenSaysTheTvIsOn() {
        val sender = app.wakeSender
        sender.sent.clear()
        app.discovery.powerWatches.clear()
        val vm = start(listOf(tv), nothing, NavState(selected = tv.id))
        compose.onNodeWithText("Allumer").performClick()
        advance(600)
        assertEquals(listOf(tv.wake!! to 0), sender.sent.toList())
        assertEquals(listOf("192.168.1.50" to 45_000L), app.discovery.powerWatches.toList())
        assertEquals(WakeState.Waiting, vm.wake.value[tv.id])
        compose.onNodeWithText("Envoyé… en attente de la TV").assertExists()
        // A second tap while it waits does nothing.
        vm.wake(tv.id)
        advance(200)
        assertEquals(1, sender.sent.size)
        // The TV answers « on »: the snackbar says so.
        vm.seedDevices(listOf(tv.copy(state = DeviceState.Idle, wake = null)), nothing)
        advance(800)
        assertEquals(WakeState.Woke, vm.wake.value[tv.id])
        compose.onNodeWithText("La TV est allumée.").assertExists()
        advance(3_500)
        assertNull(vm.wake.value[tv.id])
    }

    @Test fun aSecondRoundAfterTenSecondsThenNoAnswer() {
        val sender = app.wakeSender
        sender.sent.clear()
        val vm = start(listOf(tv), nothing, NavState(selected = tv.id))
        vm.wake(tv.id)
        advance(10_600)
        assertEquals(listOf(0, 1), sender.sent.map { it.second })
        advance(30_000)
        assertEquals(WakeState.NoAnswer, vm.wake.value[tv.id])
        compose.onNodeWithText("Réessayer").assertExists()
        compose.onNodeWithText("La TV n’a pas répondu\u00a0: sa veille réseau est peut-être désactivée.", substring = true).assertExists()
    }

    @Test fun aFailureToSendIsSaid() {
        val sender = app.wakeSender
        sender.result = WakeSendResult.NotSameNetwork
        try {
            val vm = start(listOf(tv), nothing, NavState(selected = tv.id))
            vm.wake(tv.id)
            advance(600)
            assertEquals(WakeState.Failed(notSameNetwork = true), vm.wake.value[tv.id])
            compose.onNodeWithText("La TV n’est pas sur le même réseau que ce téléphone.").assertExists()
        } finally {
            sender.result = WakeSendResult.Sent(4, 3)
        }
    }

    @Test fun theButtonSaysWhichTvItTurnsOn() {
        start(listOf(tv), nothing, NavState(selected = tv.id))
        compose.onNodeWithText("Allumer").assert(
            SemanticsMatcher("onClick label") { it.config.getOrElseNullable(SemanticsActions.OnClick) { null }?.label == "Allumer TV Chambre – Samsung" },
        )
        compose.onNodeWithText("Allumer").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
    }
}
