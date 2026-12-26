package com.allcast

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.capture.QualityPolicy.Rung
import com.allcast.cast.CastControllerTest
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.StepMeasure
import com.allcast.cast.StepOutcome
import com.allcast.cast.TvTest
import com.allcast.cast.TvTestJudge
import com.allcast.cast.TvTestReport
import com.allcast.cast.TvTestSetup
import com.allcast.cast.TvTestStop
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.model.Protocol
import com.allcast.model.ScreenSource
import com.allcast.session.TileMode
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** « Tester ma TV » through the real pages and the real core, over the core tests' fake phone and TV. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = MediaCastApp::class)
class TvTestBehaviourTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<MediaCastApp>()
    private val page = Page.TvTest("tv-salon")

    private fun start(quality: Quality = Quality.Auto): MainViewModel {
        runBlocking {
            app.settings.setOnboardingDone(true)
            app.settings.setQuality(quality)
            app.settings.setMaxResolution(MaxResolution.P1080)
        }
        app.host.settings = app.host.settings.copy(quality = quality)
        val vm = MainViewModel(app)
        vm.seedMockup()
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        advance(1500)
        vm.openDevice("tv-salon")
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

    /** [text] with French's no-break space before its colon. */
    private fun see(text: String) = compose.onNodeWithText(text.replace(" :", "\u00a0:")).scrollIntoSight(compose).assertIsDisplayed()

    private fun click(text: String) {
        compose.onNodeWithText(text).scrollIntoSight(compose).performClick()
        advance(1000)
    }

    private fun back() {
        compose.activity.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        advance(1000)
    }

    @Test fun fromTheTvsPageToAResult() {
        val vm = start()
        click("Tester ma TV")
        assertEquals(page, vm.nav.value.page)
        // What will happen, before anything does.
        see("Ce qui passe sur la TV s’arrête.")
        assertTrue(app.host.calls.isEmpty())
        click("Lancer le test")
        advance(1500)
        see("Test en cours…")
        see("Essai en 720p à 30 images par seconde.")
        // No other part of the app takes it for a cast.
        assertNull(vm.session.value)
        assertNull(vm.connect.value)
        assertEquals(TileMode.Idle, TileMode.of(vm.connect.value, vm.session.value))
        assertTrue(app.discovery.castingNow)
        advance(20_000)
        see("Très bien : 1080p à 60 images par seconde")
        see("Vos réglages conviennent à cette TV : rien à changer.")
        assertFalse(app.cast.casting)
        assertFalse(app.discovery.castingNow)
        assertTrue(app.host.captures.single().closed)
        back()
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        assertNull(vm.tvTest.value)
        // Nothing of it is kept.
        click("Tester ma TV")
        see("Lancer le test")
    }

    @Test fun theAdviceSetsTheSettingOnlyOnceTapped() {
        app.host.tvTest = {
            CastControllerTest.FakeTestRemote { r ->
                CastControllerTest.FakeTestRemote.good(r).let { if (r.lines >= 1080) it.copy(health = it.health!!.copy(lossFraction = 80)) else it }
            }
        }
        val vm = start(Quality.Max)
        click("Tester ma TV")
        click("Lancer le test")
        advance(21_000)
        see("Le Wi-Fi est un peu juste : 720p à 30 images par seconde")
        assertEquals(Quality.Max, vm.settings.value!!.quality)
        click("Régler la qualité sur Auto")
        // The settings are written on their own thread.
        for (i in 0 until 50) if (vm.settings.value!!.quality != Quality.Auto) { Thread.sleep(20); advance(100) }
        advance(500)
        assertEquals(Quality.Auto, vm.settings.value!!.quality)
        see("C’est fait. Vous pouvez le changer dans les Réglages.")
    }

    @Test fun annulerAndLeavingThePageEndIt() {
        val vm = start()
        click("Tester ma TV")
        click("Lancer le test")
        click("Annuler")
        see("Test arrêté")
        assertFalse(app.cast.casting)
        click("Recommencer")
        assertTrue(app.cast.casting)
        back()
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        assertFalse(app.cast.casting)
        assertNull(vm.tvTest.value)
        assertTrue(app.host.captures.all { it.closed })
    }

    @Test fun aPageLeftForHomeEndsItTooAndTheBackgroundStopsIt() {
        val vm = start()
        click("Tester ma TV")
        click("Lancer le test")
        // What MainActivity.onStop does.
        app.cast.cancelTest(TvTestStop.Background)
        advance(500)
        see("Allcast doit rester à l’écran pendant le test.")
        click("Recommencer")
        vm.home()
        advance(1000)
        assertFalse(app.cast.casting)
    }

    @Test fun notOfferedWhileACastRuns() {
        val vm = start()
        vm.setSource(ScreenSource.Media)
        vm.startMirroring("tv-salon")
        advance(1000)
        assertTrue(vm.session.value != null)
        vm.navigate { NavState("tv-chambre", Page.Device("tv-chambre")) }
        val other = vm.devices.value.first { it.id != "tv-salon" && it.mirrorProtocol != null && vm.chosen(it)?.throughSystem == false }
        vm.openDevice(other.id)
        advance(1000)
        compose.onNodeWithText("Dupliquer l’écran", substring = false).assertDoesNotExist()
        compose.onNodeWithText("Tester ma TV").assertDoesNotExist()
    }

    @Test fun aTvThatDoesNotAnswerIsSaidOnThePage() {
        app.gate = kotlinx.coroutines.CompletableDeferred()
        start()
        click("Tester ma TV")
        click("Lancer le test")
        assertEquals(TvTest.Phase.Connecting, app.cast.tvTest.value?.phase)
        click("Annuler")
        see("Test arrêté")
        val failed = app.cast.tvTest.value!!.copy(phase = TvTest.Phase.Failed(CastError.Unreachable("192.168.1.31")))
        app.cast.seedTvTest(failed)
        advance(500)
        see("Le test n’a pas pu démarrer")
        // Never the error's technical detail.
        compose.onNodeWithText("192.168.1.31", substring = true).assertDoesNotExist()
    }

    /** What was not tried, or said nothing, is never told as gone well nor as refused. */
    @Test fun theWordsClaimNoMoreThanTheSteps() {
        start()
        click("Tester ma TV")
        val sd = Rung(720, 30); val hd = Rung(1080, 30); val hd60 = Rung(1080, 60)
        fun show(vararg s: Pair<Rung, StepOutcome>) {
            val report = TvTestReport(Protocol.GoogleCast, planned = listOf(sd, hd, hd60), steps = s.map { (r, o) -> StepMeasure(r, o) }, maxLines = 1080)
            val result = TvTestJudge.judge(report, TvTestSetup(Quality.Auto, MaxResolution.P1080))
            app.cast.seedTvTest(TvTest("tv-salon", Protocol.GoogleCast, TvTest.Phase.Done(result)))
            advance(500)
        }
        // The top step gave no report.
        show(sd to StepOutcome.Held, hd to StepOutcome.Held, hd60 to StepOutcome.Unknown)
        see("Au-delà, la TV n’en a pas dit assez pour conclure.")
        // A second try took the last turn: 1080p60 was never tried.
        show(sd to StepOutcome.Shaky, hd to StepOutcome.Held)
        see("La liaison avec la TV a montré des signes de faiblesse.")
    }
}
