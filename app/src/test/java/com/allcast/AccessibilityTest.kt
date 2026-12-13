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
import com.allcast.model.Protocol
import com.allcast.model.ProtocolOrigin
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
        compose.onNodeWithContentDescription("Qualité par défaut, Auto, 1 sur 3")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
            .assertIsSelected()
        compose.onNodeWithContentDescription("Qualité par défaut, Fluide, 2 sur 3").assertIsNotSelected()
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
        compose.onNodeWithText("Utilisé parce que Google Cast a échoué avec cette TV.").assertExists()
        compose.onNodeWithContentDescription("Latence, valeur inconnue").assertExists()
    }

    @Test fun aProtocolPickedByTheUserIsSaidSo() {
        session(ProtocolOrigin.Picked, Protocol.AirPlay)
        compose.onNodeWithText("Choisi par vous sur la carte de l’appareil.").assertExists()
        compose.onNodeWithText("Recommandé par Allcast : c’est le plus fluide pour cette TV.").assertDoesNotExist()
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
}
