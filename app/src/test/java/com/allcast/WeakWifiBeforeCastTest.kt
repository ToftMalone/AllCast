package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.allcast.data.AppSettings
import com.allcast.model.HelpTopic
import com.allcast.model.WifiLink
import com.allcast.ui.AllcastApp
import com.allcast.ui.device.WeakWifiBeforeCast
import com.allcast.ui.theme.AllcastTheme
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
 * « Wi-Fi faible » before a cast (the device page): shown from −67 dBm and held until −64, the 5 GHz advice only on
 * 2.4 GHz, a way to Help, never in the way of « Dupliquer l’écran », and the link read only while the page is seen.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1100dp-xhdpi", application = FakeApp::class)
class WeakWifiBeforeCastTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private fun str(id: Int) = app.getString(id)
    private val title get() = str(R.string.castflow_wifi_weak_title)

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test fun showsFromMinus67AndHoldsUntilMinus64() {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val link = mutableStateOf<WifiLink?>(null)
        val helps = mutableListOf<HelpTopic>()
        compose.setContent {
            AllcastTheme(AppSettings(), rose = true) {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    WeakWifiBeforeCast("tv-salon", link.value, onWatch = { Any() }, onStop = {}, onHelp = { helps += it })
                }
            }
        }
        fun at(rssi: Int, mhz: Int = 2437) { compose.runOnIdle { link.value = WifiLink(rssi, mhz, 72, null) }; compose.waitForIdle() }

        compose.onNodeWithText(title).assertDoesNotExist()
        at(-66)
        compose.onNodeWithText(title).assertDoesNotExist()
        at(-67)
        compose.onNodeWithText(title).assertIsDisplayed()
        // On 2.4 GHz, the box's 5 GHz network is the other way out.
        compose.onNodeWithText(str(R.string.castflow_wifi_weak_24)).assertIsDisplayed()
        at(-65)
        compose.onNodeWithText(title).assertIsDisplayed()
        at(-70, mhz = 5500)
        compose.onNodeWithText(str(R.string.castflow_wifi_weak_closer)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.help_link_slow)).performClick()
        assertEquals(listOf(HelpTopic.Slow), helps)
        at(-64, mhz = 5500)
        compose.onNodeWithText(title).assertDoesNotExist()
        // Not on a Wi-Fi (or not read yet): nothing.
        compose.runOnIdle { link.value = null }
        compose.onNodeWithText(title).assertDoesNotExist()
    }

    @Test fun readsOnlyWhileThePageIsSeen() {
        val owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
        val calls = mutableListOf<String?>()
        val shown = mutableStateOf(true)
        compose.setContent {
            AllcastTheme(AppSettings(), rose = true) {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    if (shown.value) WeakWifiBeforeCast("tv-salon", null, onWatch = { calls += it; it }, onStop = { calls += null }, onHelp = {})
                }
            }
        }
        compose.waitForIdle()
        assertEquals("tv-salon", calls.last())
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.waitForIdle()
        assertNull(calls.last())
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.STARTED }
        compose.waitForIdle()
        assertEquals("tv-salon", calls.last())
        compose.runOnIdle { shown.value = false }
        compose.waitForIdle()
        assertNull(calls.last())
    }

    @Test fun theDevicePageWarnsWithoutBlockingAndStopsReadingOnceLeft() {
        runBlocking { app.settings.setOnboardingDone(true) }
        app.wifiReads.clear()
        app.wifiReading = WifiLink(-72, 2437, 72, null)
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.navigate { NavState(selected = "tv-salon", page = Page.Device("tv-salon")) }
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        advance(3000)

        // Read towards the TV's address (the Wi-Fi that reaches it), and the warning shows.
        assertTrue(app.wifiReads.isNotEmpty())
        assertEquals("192.168.1.31", app.wifiReads.last())
        compose.onNodeWithText(title).performScrollTo().assertIsDisplayed()
        // It warns only: « Dupliquer l’écran » stays.
        compose.onNodeWithText(str(R.string.castflow_mirror)).performScrollTo().assertIsEnabled()

        // Off the page: no more reading, and the link is forgotten.
        compose.runOnIdle { vm.home() }
        advance(1500)
        val reads = app.wifiReads.size
        advance(5000)
        assertEquals(reads, app.wifiReads.size)
        assertNull(vm.castWifi.value)
    }

    /**
     * Two device pages at once (B opens while A's page is still leaving): A's leaving stops only its own reading, so B's
     * goes on and its warning can show; a reading towards another device starts from no link.
     */
    @Test fun aLeavingPageDoesNotStopTheNextPagesReading() {
        runBlocking { app.settings.setOnboardingDone(true) }
        app.wifiReads.clear()
        app.wifiReading = WifiLink(-72, 2437, 72, null)
        val vm = MainViewModel(app)
        vm.seedMockup()
        compose.mainClock.autoAdvance = false
        compose.setContent { }
        val a = compose.runOnIdle { vm.watchWifiBeforeCast("tv-salon") }
        advance(500)
        assertEquals("192.168.1.31", app.wifiReads.last())
        val b = compose.runOnIdle { vm.watchWifiBeforeCast("appletv-chambre") }
        compose.runOnIdle { vm.stopWifiBeforeCast(a) }
        advance(4500)
        assertEquals("192.168.1.42", app.wifiReads.last())
        val reads = app.wifiReads.size
        assertTrue(vm.castWifi.value != null)
        advance(2500)
        assertTrue(app.wifiReads.size > reads)
        // B's own leaving stops it.
        compose.runOnIdle { vm.stopWifiBeforeCast(b) }
        advance(500)
        val after = app.wifiReads.size
        advance(4500)
        assertEquals(after, app.wifiReads.size)
        assertNull(vm.castWifi.value)
    }

    private fun advance(ms: Long) {
        var t = 0L
        while (t < ms) {
            compose.mainClock.advanceTimeBy(100)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
            t += 100
        }
    }
}
