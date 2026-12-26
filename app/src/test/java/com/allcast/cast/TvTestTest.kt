package com.allcast.cast

import com.allcast.capture.QualityPolicy.Rung
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.model.Protocol
import com.allcast.model.WifiLink
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** « Tester ma TV »: what a step's figures mean, how the steps climb, and the verdict and advice that follow. */
@OptIn(ExperimentalCoroutinesApi::class)
class TvTestTest {
    private val sd = Rung(720, 30)
    private val hd = Rung(1080, 30)
    private val hd60 = Rung(1080, 60)
    private val ladder = listOf(sd, hd, hd60)

    // The steps.

    @Test fun atMostFourStepsTheLightestAndTheTwoHeaviestAlways() {
        assertEquals(ladder, TvTestSteps.of(ladder))
        val uhd = listOf(sd, hd, Rung(1440, 30), Rung(2160, 30), Rung(2160, 60))
        assertEquals(listOf(sd, hd, Rung(2160, 30), Rung(2160, 60)), TvTestSteps.of(uhd))
        // About 20 seconds whatever their number.
        for (n in 1..4) assertTrue(n * TvTestSteps.seconds(n) in 18..20)
    }

    // One step's figures.

    private fun ok(fps: Int = 60, loss: Int = 0, rtt: Int = 8, share: Double = 1.0, send: Int? = null) =
        TestReading(LinkHealth(lossFraction = loss, rttMs = rtt, sendDelayAvgMs = send), share = share, stats = CaptureStats(fps = fps, bitrate = 8_000_000))

    private fun step(vararg readings: TestReading, adaptive: Boolean = true): StepMeasure {
        val m = StepMeter(hd60, readings[0].copy(healths = 1), StepMeter.MinRtt())
        readings.drop(1).forEachIndexed { i, r -> m.add(r.copy(healths = i + 2)) }
        return m.result(adaptive)
    }

    @Test fun aCalmStepIsHeld() {
        val m = step(ok(), ok(), ok(), ok())
        assertEquals(StepOutcome.Held, m.outcome)
        assertEquals(60, m.fps)
        assertEquals(8_000_000, m.bitrate)
        assertEquals(8, m.rttMs)
        assertEquals(0, m.lossPercent)
        assertEquals(0, m.keyFrames)
    }

    @Test fun oneBadSecondIsAHitchTwoAreTheLinks() {
        // 30 of 256: 11 % lost.
        assertEquals(StepOutcome.Shaky, step(ok(), ok(), ok(loss = 30), ok()).outcome)
        assertEquals(StepOutcome.Link, step(ok(), ok(loss = 30), ok(), ok(loss = 30)).outcome)
    }

    @Test fun thePhoneKeepsUpFromFourPicturesInFive() {
        assertEquals(StepOutcome.Held, step(ok(), ok(fps = 48), ok(fps = 48)).outcome)
        assertEquals(StepOutcome.Phone, step(ok(), ok(fps = 47), ok(fps = 47)).outcome)
    }

    @Test fun aLowerBitrateThanWantedIsAHitch() {
        assertEquals(StepOutcome.Held, step(ok(), ok(share = 0.8), ok(share = 0.8)).outcome)
        assertEquals(StepOutcome.Shaky, step(ok(), ok(share = 0.79), ok(share = 0.79)).outcome)
    }

    /** Pictures late to leave: the phone's own slowness when it makes too few, else it cannot be told. */
    @Test fun contradictorySignsAreNotGuessed() {
        assertEquals(StepOutcome.Phone, step(ok(), ok(fps = 30, send = 90), ok(fps = 30, send = 90)).outcome)
        assertEquals(StepOutcome.Both, step(ok(), ok(send = 90), ok(send = 90)).outcome)
        assertEquals(StepOutcome.Both, step(ok(), ok(fps = 30, loss = 40), ok(fps = 30, loss = 40)).outcome)
    }

    @Test fun withoutReportsNothingIsConcluded() {
        val silent = TestReading(stats = CaptureStats(fps = 60, bitrate = 8_000_000))
        val m = StepMeter(hd60, silent, StepMeter.MinRtt()).also { it.add(silent); it.add(silent) }.result(adaptive = true)
        assertEquals(StepOutcome.Unknown, m.outcome)
        assertNull(m.lossPercent)
        assertNull(m.rttMs)
        assertNull(m.keyFrames)
        // The same report read again is not a new one.
        val one = StepMeter(hd60, ok().copy(healths = 1), StepMeter.MinRtt())
        repeat(3) { one.add(ok().copy(healths = 2)) }
        assertEquals(StepOutcome.Unknown, one.result(adaptive = true).outcome)
        // AirPlay's delayed stream says nothing of the link; the phone's own rate is still measured.
        assertEquals(StepOutcome.Unknown, step(ok(), ok(), ok(), adaptive = false).outcome)
        assertEquals(StepOutcome.Phone, step(ok(), ok(fps = 20), ok(fps = 20), adaptive = false).outcome)
        // The stream was opened again at another size meanwhile.
        assertEquals(StepOutcome.Unknown, step(ok(), ok(), ok().copy(rung = sd)).outcome)
    }

    // The climb.

    private val plan = TestPlan(ladder, adaptive = true, agreed = VideoMode(1920, 1080, 60), maxLines = 1080)

    private fun climb(hotAfter: Int = 99, at: (Rung) -> TestReading, check: (TvTester, CastControllerTest.FakeTestRemote) -> Unit) = runTest {
        val remote = CastControllerTest.FakeTestRemote(plan, at)
        var progress = 0f
        val tester = TvTester(remote, { testScheduler.currentTime >= hotAfter * 1000L }, {}, { assertTrue(it >= progress); progress = it })
        tester.run(plan)
        assertTrue(testScheduler.currentTime <= TvTestSteps.TOTAL_MS)
        check(tester, remote)
    }

    private fun bad(r: Rung) = CastControllerTest.FakeTestRemote.good(r).let { it.copy(health = it.health!!.copy(lossFraction = 60)) }
    private fun good(r: Rung) = CastControllerTest.FakeTestRemote.good(r)

    @Test fun aGoodLinkClimbsToTheTop() = climb(at = ::good) { t, _ ->
        assertEquals(listOf(sd, hd, hd60), t.measures.map { it.rung })
        assertTrue(t.measures.all { it.outcome == StepOutcome.Held })
    }

    @Test fun aStepNotHeldIsTriedOnceMoreThenTheClimbStops() = climb(at = { if (it == sd) good(it) else bad(it) }) { t, r ->
        assertEquals(listOf(sd to StepOutcome.Held, hd to StepOutcome.Link), t.measures.map { it.rung to it.outcome })
        assertEquals(listOf(hd), r.steps)
    }

    @Test fun heldTheSecondTimeItIsAHitch() {
        var first = 6
        climb(at = { if (it == hd && first-- > 0) bad(it) else good(it) }) { t, _ ->
            assertEquals(listOf(sd to StepOutcome.Held, hd to StepOutcome.Shaky), t.measures.map { it.rung to it.outcome })
        }
    }

    @Test fun aSlowPhoneStopsTheClimbAtOnce() = climb(at = { r -> good(r).let { if (r == hd60) it.copy(stats = it.stats.copy(fps = 35)) else it } }) { t, _ ->
        assertEquals(StepOutcome.Phone, t.measures.last().outcome)
    }

    @Test fun heatEndsItWithWhatWasMeasured() = climb(hotAfter = 9, at = ::good) { t, _ ->
        assertTrue(t.stoppedByHeat)
        assertEquals(listOf(sd), t.measures.map { it.rung })
    }

    // The verdict and its advice.

    private fun m(r: Rung, o: StepOutcome, bitrate: Int = 6_000_000) = StepMeasure(r, o, fps = r.fps, bitrate = bitrate)
    private val auto = TvTestSetup(Quality.Auto, MaxResolution.P1080)

    private fun judge(vararg s: StepMeasure, setup: TvTestSetup = auto, wifi: WifiLink? = null, planned: List<Rung> = ladder, change: (TvTestReport) -> TvTestReport = { it }) =
        TvTestJudge.judge(
            change(TvTestReport(Protocol.GoogleCast, planned = planned, steps = s.toList(), agreed = VideoMode(1920, 1080, 60), maxLines = setup.maxResolution.lines, wifi = wifi)),
            setup,
        )

    private fun TvTestResult.words() = Triple(verdict, limit, advice.kind)
    private val all = arrayOf(m(sd, StepOutcome.Held), m(hd, StepOutcome.Held), m(hd60, StepOutcome.Held))

    @Test fun everythingHeld() {
        assertEquals(Triple(TvTestVerdict.VeryGood, null, TvTestAdvice.Kind.Nothing), judge(*all).words())
        assertEquals(TvTestAdvice(TvTestAdvice.Kind.SharperAuto, SettingChange.To(Quality.Auto)), judge(*all, setup = auto.copy(quality = Quality.Smooth)).advice)
        // 720 lines at most by the user's setting: good, and there is more to try.
        val low = listOf(sd, Rung(720, 60))
        val r = judge(m(sd, StepOutcome.Held), m(Rung(720, 60), StepOutcome.Held), setup = auto.copy(maxResolution = MaxResolution.P720), planned = low)
        assertEquals(TvTestVerdict.Good, r.verdict)
        assertEquals(TvTestAdvice(TvTestAdvice.Kind.TryMoreLines, SettingChange.UpTo(MaxResolution.P1080)), r.advice)
    }

    @Test fun aHitchAtTheTopIsNotVeryGood() {
        val r = judge(m(sd, StepOutcome.Held), m(hd, StepOutcome.Held), m(hd60, StepOutcome.Shaky))
        assertEquals(Triple(TvTestVerdict.Good, TvTestLimit.Wifi, TvTestAdvice.Kind.AutoCopes), r.words())
    }

    @Test fun sixtyPicturesTooMuch() {
        val steps = arrayOf(m(sd, StepOutcome.Held), m(hd, StepOutcome.Held), m(hd60, StepOutcome.Link))
        // What went (6 Mbit/s) covers « Fluide »'s 60 pictures a second in 720 lines.
        val r = judge(*steps)
        assertEquals(TvTestVerdict.Good, r.verdict)
        assertEquals(TvTestAdvice(TvTestAdvice.Kind.Smooth, SettingChange.To(Quality.Smooth)), r.advice)
        // Less than that went: not promised.
        val thin = judge(steps[0], m(hd, StepOutcome.Held, bitrate = TvTestJudge.SMOOTH_BITRATE - 1), steps[2])
        assertEquals(TvTestAdvice.Kind.AutoCopes, thin.advice.kind)
        // « Max » does not adapt: « Auto » first.
        assertEquals(SettingChange.To(Quality.Auto), judge(*steps, setup = auto.copy(quality = Quality.Max)).advice.change)
    }

    @Test fun aShortWifiIsNamedAndItsCauseComesFirst() {
        val steps = arrayOf(m(sd, StepOutcome.Held), m(hd, StepOutcome.Link))
        val r = judge(*steps)
        assertEquals(TvTestVerdict.Fair to TvTestLimit.Wifi, r.verdict to r.limit)
        assertEquals(TvTestAdvice(TvTestAdvice.Kind.FewerLines, SettingChange.UpTo(MaxResolution.P720)), r.advice)
        assertEquals(TvTestAdvice.Kind.Closer, judge(*steps, wifi = WifiLink(-70, 5500, null, null)).advice.kind)
        assertEquals(TvTestAdvice.Kind.Band5, judge(*steps, wifi = WifiLink(-50, 2437, null, null)).advice.kind)
        // Not for a phone that is short: its Wi-Fi is not the cause.
        val phone = judge(m(sd, StepOutcome.Held), m(hd, StepOutcome.Phone), wifi = WifiLink(-50, 2437, null, null))
        assertEquals(Triple(TvTestVerdict.Fair, TvTestLimit.Phone, TvTestAdvice.Kind.FewerLines), phone.words())
    }

    @Test fun nothingHeld() {
        assertEquals(Triple(TvTestVerdict.Bad, TvTestLimit.Wifi, TvTestAdvice.Kind.Network), judge(m(sd, StepOutcome.Link)).words())
        assertEquals(Triple(TvTestVerdict.Bad, TvTestLimit.Phone, TvTestAdvice.Kind.RestPhone), judge(m(sd, StepOutcome.Phone)).words())
        assertEquals(TvTestLimit.Both, judge(m(sd, StepOutcome.Both)).limit)
    }

    @Test fun whatCannotBeToldIsSaidSo() {
        assertEquals(Triple(TvTestVerdict.Unsure, null, TvTestAdvice.Kind.TryAgain), judge(m(sd, StepOutcome.Unknown)).words())
        assertEquals(TvTestVerdict.Unsure, judge().verdict)
        // A silence after a step that went: no more than that step.
        assertEquals(TvTestVerdict.Fair to null, judge(m(sd, StepOutcome.Held), m(hd, StepOutcome.Unknown)).let { it.verdict to it.limit })
        // Nor « your settings suit this TV ».
        assertEquals(TvTestAdvice.Kind.TryAgain, judge(m(sd, StepOutcome.Held), m(hd, StepOutcome.Unknown)).advice.kind)
        val delayed = judge(m(hd, StepOutcome.Unknown), planned = listOf(hd)) { it.copy(delayed = true) }
        assertEquals(Triple(TvTestVerdict.Delayed, null, TvTestAdvice.Kind.DelayIsNormal), delayed.words())
        // The phone's slowness is measured there too.
        assertEquals(TvTestVerdict.Bad, judge(m(hd, StepOutcome.Phone), planned = listOf(hd)) { it.copy(delayed = true) }.verdict)
    }

    @Test fun lostOrHot() {
        val lost = judge(m(sd, StepOutcome.Held)) { it.copy(lost = true) }
        assertEquals(TvTestVerdict.Lost to TvTestAdvice.Kind.CheckTv, lost.verdict to lost.advice.kind)
        val hot = judge(m(sd, StepOutcome.Held)) { it.copy(stoppedByHeat = true) }
        assertEquals(Triple(TvTestVerdict.Fair, TvTestLimit.Heat, TvTestAdvice.Kind.CoolDown), hot.words())
        assertEquals(TvTestAdvice.Kind.CoolDown, judge { it.copy(stoppedByHeat = true) }.advice.kind)
    }

    /** Whatever the measures, a button only proposes a setting that differs from the one in place. */
    @Test fun aButtonAlwaysChangesSomething() {
        for (q in Quality.entries) for (res in MaxResolution.entries) for (top in StepOutcome.entries) for (mid in StepOutcome.entries) {
            val steps = if (mid.held) arrayOf(m(sd, StepOutcome.Held), m(hd, mid), m(hd60, top)) else arrayOf(m(sd, StepOutcome.Held), m(hd, mid))
            when (val c = judge(*steps, setup = TvTestSetup(q, res)).advice.change) {
                is SettingChange.To -> assertTrue("$q $res $mid $top", c.quality != q)
                is SettingChange.UpTo -> assertTrue("$q $res $mid $top", c.resolution != res)
                null -> Unit
            }
        }
    }
}
