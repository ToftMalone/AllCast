package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.Protocol
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Réglages wired to the settings and the devices: the priority order (long-press drag and TalkBack actions) and the
 * favourites. The rename dialog is not tested: a text field in a dialog never lets Robolectric idle. The settings
 * store outlives a test in the same JVM, so the priority order is reset before and after each test (the other
 * screenshots show devices in the colours of the default order).
 */
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1980dp-xhdpi", application = FakeApp::class)
class SettingsBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    @Before
    @After
    fun defaultOrder() {
        runBlocking { app.settings.setProtocolOrder(Protocol.DefaultOrder) }
    }

    private fun open(): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.settingsDemoTools = false
        vm.open(Page.Settings)
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        return vm
    }

    private fun stored(): List<Protocol> = runBlocking { app.settings.settings.first().protocolOrder }

    /** The order once saved: the store writes on its own thread, so it is polled for a while. */
    private fun assertSaved(expected: List<Protocol>) {
        compose.waitForIdle()
        repeat(50) {
            if (stored() == expected) return
            Thread.sleep(50)
            compose.waitForIdle()
        }
        assertEquals(expected, stored())
    }

    @Test
    fun talkBackActionsMoveAProtocol() {
        open()
        compose.onNodeWithContentDescription("Déplacer Google Cast").performCustomAccessibilityActionWithLabel("Descendre")
        assertSaved(listOf(Protocol.AirPlay, Protocol.GoogleCast, Protocol.Dlna, Protocol.Miracast, Protocol.Browser))
        compose.onNodeWithContentDescription("Déplacer Navigateur web").performCustomAccessibilityActionWithLabel("Monter")
        assertSaved(listOf(Protocol.AirPlay, Protocol.GoogleCast, Protocol.Dlna, Protocol.Browser, Protocol.Miracast))
    }

    @Test
    fun longPressDragMovesAProtocol() {
        open()
        compose.onNodeWithContentDescription("Déplacer Google Cast").performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 100)
            // Two rows down (each 64 dp + 2 dp of gap), in small steps.
            val step = 66.dp.toPx() * 2 / 20
            repeat(20) { moveBy(Offset(0f, step)); advanceEventTime(16) }
            up()
        }
        assertSaved(listOf(Protocol.AirPlay, Protocol.Dlna, Protocol.GoogleCast, Protocol.Miracast, Protocol.Browser))
    }

    @Test
    fun favouriteStar() {
        val vm = open()
        // In the demo content, Apple TV Chambre and Chromecast Bureau are not favourites (in that order).
        compose.onAllNodes(hasContentDescription("Ajouter aux favoris"))[1].performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(vm.device("chromecast-bureau")!!.favorite)
        compose.onAllNodes(hasContentDescription("Retirer des favoris")).assertCountEquals(3)
    }
}
