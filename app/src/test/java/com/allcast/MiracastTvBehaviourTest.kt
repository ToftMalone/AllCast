package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.CastJournal
import com.allcast.model.Capability
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.ui.AllcastApp
import com.allcast.ui.home.closedReceiver
import com.allcast.ui.home.deviceSubtitle
import com.allcast.ui.miracast.PhoneMiracast
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TVs with neither Google Cast nor AirPlay: the home card says to open mirroring on the TV only while its receiver is
 * closed; the Miracast page puts the TV's own step first, the Roku's prompt, and on a phone with no Miracast says so
 * and still offers the cast settings.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1400dp-xhdpi", application = FakeApp::class)
class MiracastTvBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private fun str(id: Int, vararg args: Any) = app.getString(id, *args)

    private fun start(id: String, phone: PhoneMiracast?): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.seedDevices(listOf(MockupData.devices().first(), MockupData.fireTv, MockupData.roku), MockupData.discovery)
        phone?.let { vm.seedPhoneMiracast(it) }
        vm.navigate { NavState(selected = id, page = Page.Device(id)) }
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        compose.waitForIdle()
        return vm
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    @Test fun homeLineOnlyWhileTheReceiverIsClosed() {
        assertTrue(closedReceiver(MockupData.fireTv))
        assertEquals(str(R.string.home_device_open_mirroring), deviceSubtitle(MockupData.fireTv))
        // The Roku always listens: its state, never the step.
        assertFalse(closedReceiver(MockupData.roku))
        assertEquals(str(R.string.home_state_ready_f), deviceSubtitle(MockupData.roku))
        // Seen over Wi-Fi Direct: nothing to open any more.
        val open = MockupData.fireTv.copy(endpoints = listOf(Endpoint(Protocol.Miracast, "192.168.1.60", 0, setOf(Capability.Mirror))))
        assertFalse(closedReceiver(open))
        assertNull(deviceSubtitle(open))
    }

    @Test fun fireTvStepComesFirst() {
        start(MockupData.fireTv.id, PhoneMiracast.System)
        assertTrue(shown(app.resources.getQuantityString(R.plurals.other_miracast_steps_n, 4, 4)))
        assertTrue(shown(str(R.string.other_miracast_step_tv_firetv)))
        assertFalse(shown(str(R.string.other_miracast_roku_title)))
        compose.onNodeWithText(str(R.string.other_miracast_open_cast)).performScrollTo()
    }

    @Test fun rokuHasThreeStepsAndItsPrompt() {
        start(MockupData.roku.id, PhoneMiracast.Unknown)
        assertTrue(shown(str(R.string.other_miracast_steps)))
        assertTrue(shown(str(R.string.other_miracast_roku_title)))
        // Unknown keeps the old wording: never « can't » from what could not be read.
        assertTrue(shown(str(R.string.other_miracast_body_cast)))
        assertFalse(shown(str(R.string.other_miracast_no_phone_title)))
    }

    @Test fun phoneWithoutMiracastSaysSoAndStillOffersTheSettings() {
        start(MockupData.fireTv.id, PhoneMiracast.None)
        assertTrue(shown(str(R.string.other_miracast_no_phone_title)))
        assertTrue(shown(str(R.string.other_miracast_no_phone_cable)))
        assertTrue(shown(str(R.string.other_miracast_open_anyway)))
        assertFalse(shown(str(R.string.other_miracast_open_cast)))
    }

    @Test fun phoneMiracastIsJournaledOnce() {
        val vm = MainViewModel(app)
        vm.phoneMiracast()
        vm.phoneMiracast()
        val lines = vm.journal.value.filter { it.step == CastJournal.Step.LanTv && it.device == "Phone" }
        assertEquals(1, lines.size)
        assertTrue(lines.single().detail!!, "config_enableWifiDisplay" in lines.single().detail!!)
    }
}
