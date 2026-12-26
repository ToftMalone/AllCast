package com.allcast

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import com.allcast.capture.QualityPolicy.Rung
import com.allcast.cast.StepMeasure
import com.allcast.cast.StepOutcome
import com.allcast.cast.TvTest
import com.allcast.cast.TvTestJudge
import com.allcast.cast.TvTestReport
import com.allcast.cast.TvTestSetup
import com.allcast.cast.VideoMode
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.model.Protocol
import com.allcast.model.WifiLink
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** « Tester ma TV »: no mockup, references for review. The figures are made up, through the test seam. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class TvTestScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val nav = NavState("tv-salon", Page.TvTest("tv-salon"))
    private val sd = Rung(720, 30)
    private val hd = Rung(1080, 30)
    private val hd60 = Rung(1080, 60)

    private fun m(r: Rung, o: StepOutcome) = StepMeasure(r, o, "", r.fps, r.lines * r.fps * 180, 1, 12, 400, 0)

    private fun done(vararg s: StepMeasure, quality: Quality = Quality.Auto, wifi: WifiLink = WifiLink(-52, 5500, 866, null), protocol: Protocol = Protocol.GoogleCast, delayed: Boolean = false) =
        TvTest(
            "tv-salon", protocol,
            TvTest.Phase.Done(
                TvTestJudge.judge(
                    TvTestReport(protocol, delayed, listOf(sd, hd, hd60).takeIf { !delayed } ?: listOf(hd), s.toList(), 2_340, VideoMode(1920, 1080, if (delayed) 30 else 60), 1080, wifi = wifi),
                    TvTestSetup(quality, MaxResolution.P1080),
                ),
            ),
        )

    private fun shot(name: String, test: TvTest?, dark: Boolean = false, quality: Quality = Quality.Auto) {
        val settings = ApplicationProvider.getApplicationContext<FakeApp>().settings
        runBlocking { settings.setQuality(quality) }
        try {
            compose.shot(name, dark = dark, nav = nav) { it.seedTvTest(test) }
        } finally {
            runBlocking { settings.setQuality(Quality.Auto) }
        }
    }

    private val veryGood get() = done(m(sd, StepOutcome.Held), m(hd, StepOutcome.Held), m(hd60, StepOutcome.Held))
    private val wifi get() = done(m(sd, StepOutcome.Held), m(hd, StepOutcome.Link), quality = Quality.High)

    @Test fun before() = shot("TestTV-avant", null)
    @Test fun running() = shot("TestTV-encours", TvTest("tv-salon", Protocol.GoogleCast, TvTest.Phase.Running(hd, 0.45f)))
    @Test fun veryGood() = shot("TestTV-tresbien", veryGood)
    @Test fun veryGoodDark() = shot("TestTV-tresbien-sombre", veryGood, dark = true)
    @Test fun wifiShort() = shot("TestTV-wifi", wifi, quality = Quality.High)
    @Test fun delayed() = shot(
        "TestTV-differe",
        done(StepMeasure(hd, StepOutcome.Unknown, "", 30, 7_900_000), protocol = Protocol.AirPlay, delayed = true),
    )

    @Test fun theButton() = compose.shot("TestTV-bouton", nav = NavState("tv-salon", Page.Device("tv-salon"))).also {
        compose.onNodeWithText("Tester ma TV").scrollIntoSight(compose)
        compose.onRoot().performTouchInput { swipeUp(startY = centerY, endY = 0f) }
        saveNow("TestTV-bouton")
    }

    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun beforeNarrow() = shot("TestTV-avant-360-grand", null)
    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun wifiShortNarrow() = shot("TestTV-wifi-360-grand", wifi, quality = Quality.High)

    private fun saveNow(name: String) {
        repeat(20) { compose.mainClock.advanceTimeBy(100) }
        saveBitmap(name, compose.onRoot().captureToImage().asAndroidBitmap())
    }
}
