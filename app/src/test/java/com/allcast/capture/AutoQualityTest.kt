package com.allcast.capture

import com.allcast.cast.LinkHealth
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.capture.AutoQuality.Decision
import com.allcast.capture.AutoQuality.Position
import com.allcast.capture.QualityPolicy.Rung
import com.allcast.data.Quality
import com.allcast.model.VideoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Adaptive « Auto »: its ladder (QualityPolicy.autoLadder) and its control law (AutoQuality), on a fake clock. */
class AutoQualityTest {
    // The owner's phone: a 1080 × 2340 screen whose encoder takes up to 4K60.
    private val sw = 1080
    private val sh = 2340
    private val uhd = EncoderCaps { w, h, f -> w.toLong() * h * f <= 3840L * 2160 * 60 }

    /** The Freebox Player Pop's ANSWER: 1920 × 1080 at 60, its pixel rate. */
    private val freebox = StreamRequest(maxWidth = 1920, maxHeight = 1080, maxFps = 60, maxPixelsPerSecond = 1920.0 * 1080 * 60)

    // Ladders.

    @Test fun freeboxClimbsTo1080p60() {
        val l = QualityPolicy.autoLadder(sw, sh, freebox, 2160, uhd)
        assertEquals(listOf(Rung(720, 30), Rung(1080, 30), Rung(1080, 60)), l)
        assertEquals(1, QualityPolicy.autoStart(l))
    }

    @Test fun a4k60HevcTvWithThe2160SettingClimbsTo2160p60() {
        val tv = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60, videoCodec = VideoCodec.Hevc)
        val l = QualityPolicy.autoLadder(sw, sh, tv, 2160, uhd)
        // The lines first, then the frame rate at the top (the owner's order).
        assertEquals(listOf(Rung(720, 30), Rung(1080, 30), Rung(1440, 30), Rung(2160, 30), Rung(2160, 60)), l)
        // The default setting (1080) is the user's cap: no more than 1080p60.
        assertEquals(Rung(1080, 60), QualityPolicy.autoLadder(sw, sh, tv, 1080, uhd).last())
    }

    @Test fun a30FpsTvGets30FpsRungsOnly() {
        val tv = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 30)
        assertEquals(listOf(Rung(720, 30), Rung(1080, 30), Rung(1440, 30), Rung(2160, 30)), QualityPolicy.autoLadder(sw, sh, tv, 2160, uhd))
    }

    @Test fun the720SettingStillClimbsTo720p60() {
        assertEquals(listOf(Rung(720, 30), Rung(720, 60)), QualityPolicy.autoLadder(sw, sh, freebox, 720, uhd))
    }

    @Test fun anEncoderThatRefuses1440p30HasNoSuchRung() {
        val caps = EncoderCaps { w, h, f -> !(h == 1440 && f == 30) && w.toLong() * h * f <= 3840L * 2160 * 60 }
        val tv = StreamRequest(maxWidth = 3840, maxHeight = 2160, maxFps = 60)
        val l = QualityPolicy.autoLadder(sw, sh, tv, 2160, caps)
        assertTrue(Rung(1440, 30) !in l)
        assertEquals(Rung(2160, 60), l.last())
    }

    @Test fun eachRungHasItsOwnSizeAndBitrate() {
        fun cfg(r: Rung, codec: VideoCodec = VideoCodec.H264, heat: Int = 0) =
            QualityPolicy.config(sw, sh, StreamRequest(maxWidth = 3840, maxHeight = 2160, videoCodec = codec), Quality.Auto, 2160, uhd, heat, autoRung = r)
        assertEquals(VideoMode(1280, 720, 30), cfg(Rung(720, 30)).let { VideoMode(it.width, it.height, it.fps) })
        assertEquals(2_764_800, cfg(Rung(720, 30)).bitrate)
        assertEquals(6_220_800, cfg(Rung(1080, 30)).bitrate)
        assertEquals(8_709_120, cfg(Rung(1080, 60)).bitrate)
        assertEquals(6_531_840, cfg(Rung(1080, 60), VideoCodec.Hevc).bitrate)
        assertEquals(20_000_000, cfg(Rung(2160, 60)).bitrate) // The receiver's cap.
        // The heat lightens a rung as any quality: half the rate, then two thirds of the lines.
        assertEquals(30, cfg(Rung(1080, 60), heat = 1).fps)
        assertEquals(720, cfg(Rung(1080, 60), heat = 2).height)
        // Without a rung (a path that does not adapt), « Auto » is its fixed 1080p30.
        val fixed = QualityPolicy.config(sw, sh, StreamRequest(), Quality.Auto, 2160, uhd)
        assertEquals(1080 to 30, fixed.height to fixed.fps)
    }

    @Test fun theOfferCoversAutosTop() {
        // The setting 720: Auto may climb to 720p60, which the offer carries.
        assertEquals(VideoMode(1280, 720, 60), QualityPolicy.ceiling(sw, sh, 720, uhd))
        assertEquals(VideoMode(1920, 1080, 60), QualityPolicy.ceiling(sw, sh, 1080, uhd))
        assertEquals(VideoMode(3840, 2160, 60), QualityPolicy.ceiling(sw, sh, 2160, uhd))
    }

    // The control law.

    private val good = LinkHealth(lossFraction = 0, rttMs = 6, inFlightMs = 20, playoutDelayMs = 100, sendDelayAvgMs = 18, sendDelayMaxMs = 34)
    private val lossy = good.copy(lossFraction = 40)
    private val ladder = listOf(Rung(720, 30), Rung(1080, 30), Rung(1080, 60))
    /** The encoder sending what its rung asks (motion on the screen), and a still screen's few repeats. */
    private val busy = AutoQuality.Sent(bitrate = 6_000_000, target = 6_220_800, fps = 30, targetFps = 30)
    private val still = AutoQuality.Sent(bitrate = 300_000, target = 6_220_800, fps = 10, targetFps = 30)

    /** A sample with the encoder [busy], as most tests want. */
    private fun AutoQuality.onSample(h: LinkHealth, share: Double, nowMs: Long): Decision? = onSample(h, share, nowMs, busy)

    /** Feeds [h] once a second from [from] to [to] (s), and returns each decision with its time (s). */
    private fun AutoQuality.feed(from: Int, to: Int, share: Double = 1.0, h: (Int) -> LinkHealth = { good }): List<Pair<Int, Decision>> =
        (from..to).mapNotNull { t -> onSample(h(t), share, t * 1000L)?.let { t to it } }

    /** Feeds [good] once a second from [from] (s) until a probe starts; returns its time (s). */
    private fun AutoQuality.untilProbe(from: Int, max: Int = 1_000): Int =
        (from..max).first { t -> onSample(good, 1.0, t * 1000L) is Decision.Probe }

    @Test fun aCalmLinkClimbsOneRungAfterItsProbe() {
        val a = AutoQuality(ladder, 1, 0)
        val d = a.feed(1, 30)
        // 15 healthy seconds counted after the 3 s grace, then a 5 s probe: about 22 s, as the journal will show.
        assertEquals(17, d[0].first)
        assertTrue(d[0].second is Decision.Probe)
        assertEquals(22, d[1].first)
        val move = d[1].second as Decision.Move
        assertEquals(Position(2), move.to)
        assertEquals(Rung(1080, 60), a.rung())
        assertEquals(2, d.size) // The top: nothing more.
    }

    @Test fun noClimbInTheStreamsFirstSeconds() {
        val a = AutoQuality(listOf(Rung(720, 30), Rung(1080, 30)), 0, 0)
        assertTrue(a.feed(1, 16).isEmpty())
    }

    @Test fun twoBadSecondsStepDown() {
        val a = AutoQuality(ladder, 1, 0)
        assertTrue(a.feed(1, 4).isEmpty())
        assertNull(a.onSample(lossy, 1.0, 5_000))
        val m = a.onSample(lossy, 1.0, 6_000) as Decision.Move
        assertEquals(Rung(720, 30), a.rung(m.to))
        assertTrue(m.why, m.why.startsWith("loss 15 %"))
    }

    @Test fun oneSevereSecondStepsDownAtOnce() {
        val a = AutoQuality(ladder, 1, 0)
        a.feed(1, 4)
        val m = a.onSample(good.copy(refused = 3), 1.0, 5_000)
        assertTrue(m is Decision.Move)
        val b = AutoQuality(ladder, 1, 0)
        b.feed(1, 4)
        assertTrue(b.onSample(good.copy(inFlightMs = 250), 1.0, 5_000) is Decision.Move)
    }

    @Test fun from60FpsTheFirstStepIsPacedThenTheRungBelow() {
        val a = AutoQuality(ladder, 2, 0)
        a.feed(1, 4)
        a.onSample(lossy, 1.0, 5_000)
        val paced = a.onSample(lossy, 1.0, 6_000) as Decision.Move
        assertEquals(Position(2, paced = true), paced.to)
        assertEquals(Rung(1080, 30), a.rung())
        // Still bad: the real rung below (fewer pixels than the paced 1080p30).
        assertNull(a.onSample(lossy, 1.0, 7_000))
        val down = a.onSample(lossy, 1.0, 8_000) as Decision.Move
        assertEquals(Position(0), down.to)
    }

    @Test fun aClimbUndoneSoonIsHeldBackLongerEachTime() {
        val a = AutoQuality(ladder, 1, 0)
        val first = a.feed(1, 22).last()
        assertEquals(22, first.first)
        a.onRestart(22_000)
        // Bad right after the climb: paced, held back 30 s.
        a.feed(25, 25) { lossy }
        val down = a.onSample(lossy, 1.0, 26_000) as Decision.Move
        assertEquals(Position(2, paced = true), down.to)
        // Back up (unpaced) only once the hold passed: not before 26 + 30 s.
        val up = a.untilProbe(27)
        assertTrue("probe at $up", up >= 56)
        // A failed probe holds the rung back longer: 60 s after the 30.
        val fail = a.onSample(lossy, 1.0, (up + 1) * 1000L) as Decision.ProbeFailed
        assertEquals(60_000, fail.retryInMs)
        val again = a.untilProbe(up + 2)
        assertTrue("probe again at $again", again >= up + 1 + 60)
    }

    @Test fun noClimbSoonerThan8SecondsAfterANewEncoder() {
        val a = AutoQuality(listOf(Rung(720, 30), Rung(1080, 30), Rung(1440, 30)), 0, 0)
        val d = a.feed(1, 22)
        assertTrue(d.last().second is Decision.Move)
        a.onRestart(22_000)
        // Grace 3 s, 15 samples, 8 s since the restart: the next probe comes at 22 + 3 + 14 = 39 s at the soonest.
        val next = a.feed(23, 60).first().first
        assertTrue("$next", next >= 39)
    }

    @Test fun heatFreezesTheClimb() {
        val a = AutoQuality(ladder, 1, 0)
        a.onHeat(1, 0)
        assertTrue(a.feed(1, 60).isEmpty())
        a.onHeat(0, 60_000)
        assertTrue(a.feed(61, 90).any { it.second is Decision.Probe })
    }

    @Test fun samplesWhilePausedAndJustAfterAreNotRead() {
        val a = AutoQuality(ladder, 1, 0)
        a.feed(1, 4)
        a.hold(5_000)
        // A key frame's PLI and loss right after the resume: not read for 3 s.
        assertTrue(a.feed(5, 7) { lossy.copy(pictureLossRequests = it.toLong() * 3) }.isEmpty())
        assertNull(a.onSample(good, 1.0, 8_000))
    }

    @Test fun aStillScreenNeverClimbs() {
        // Nothing to send on a still screen: a quiet link then says nothing of the next rung, and Auto stays.
        val a = AutoQuality(ladder, 1, 0)
        val d = (1..300).mapNotNull { t -> a.onSample(LinkHealth(rttMs = 6, playoutDelayMs = 100), 1.0, t * 1000L, still) }
        assertTrue("$d", d.isEmpty())
        assertEquals(Position(1), a.position)
    }

    @Test fun stillSecondsAreNeutralNotAReset() {
        // Busy, then a still stretch, then busy again: the healthy run goes on where it was.
        val a = AutoQuality(ladder, 1, 0)
        a.feed(1, 10)
        assertTrue((11..40).none { t -> a.onSample(good, 1.0, t * 1000L, still) != null })
        val probe = a.untilProbe(41)
        assertEquals(47, probe) // Samples 4..10 and 41..47: 15 busy ones.
    }

    @Test fun aProbeTheEncoderNeverFilledIsUnused() {
        val a = AutoQuality(ladder, 1, 0)
        val probe = a.untilProbe(1)
        // The encoder sends half the probe's bitrate (little to send): no climb, nothing held back.
        val half = AutoQuality.Sent(bitrate = 4_000_000, target = 8_709_120, fps = 30, targetFps = 30)
        val d = (probe + 1..probe + 5).mapNotNull { t -> a.onSample(good, 1.0, t * 1000L, half) }
        assertTrue("$d", d.single() is Decision.ProbeUnused)
        assertEquals(Position(1), a.position)
        assertNull(a.probing)
    }

    @Test fun aFailedProbeDoesNotStepBelowTheRungItHeld() {
        val a = AutoQuality(ladder, 1, 0)
        val probe = a.untilProbe(1)
        assertTrue(a.onSample(lossy, 1.0, (probe + 1) * 1000L) is Decision.ProbeFailed)
        // The probe's own after-effects: its last receiver report, its backlog draining.
        assertNull(a.onSample(lossy, 1.0, (probe + 2) * 1000L))
        assertNull(a.onSample(lossy, 1.0, (probe + 3) * 1000L))
        assertEquals(Position(1), a.position)
        // Fresh, sustained BAD past the settle time still steps down.
        assertNull(a.onSample(lossy, 1.0, (probe + 4) * 1000L))
        assertTrue(a.onSample(lossy, 1.0, (probe + 5) * 1000L) is Decision.Move)
    }

    @Test fun aCalmBusyLinkClimbsRungAfterRungToTheTop() {
        // As ScreenCapture does: each move starts a new encoder (onRestart).
        val l = listOf(Rung(720, 30), Rung(1080, 30), Rung(1440, 30), Rung(1440, 60))
        val a = AutoQuality(l, 0, 0)
        val events = ArrayList<Pair<Int, Decision>>()
        for (t in 1..200) {
            val d = a.onSample(good, 1.0, t * 1000L) ?: continue
            events += t to d
            if (d is Decision.Move) a.onRestart(t * 1000L)
        }
        // 22 s for the first (grace, 15 samples, the 5 s probe), then 22 s each: 3 s grace, 15 samples (the first in the grace's last second), 5 s probe.
        assertEquals(listOf(17, 22, 39, 44, 61, 66), events.map { it.first })
        assertEquals(listOf(1, 2, 3), events.mapNotNull { (it.second as? Decision.Move)?.to?.index })
        assertEquals(Rung(1440, 60), a.rung())
    }

    @Test fun fromThePacedStepACalmLinkProbesThenGoesBackTo60() {
        val a = AutoQuality(ladder, 2, 0)
        a.feed(1, 4)
        a.onSample(lossy, 1.0, 5_000)
        assertEquals(Position(2, paced = true), (a.onSample(lossy, 1.0, 6_000) as Decision.Move).to)
        // The paced step is no new encoder: no onRestart. Calm again: a probe to the full rate, then the move.
        val d = a.feed(7, 60)
        val probe = d.first { it.second is Decision.Probe }
        assertEquals(Position(2), (probe.second as Decision.Probe).to)
        val move = d.first { it.second is Decision.Move }
        assertEquals(Position(2), (move.second as Decision.Move).to)
        assertEquals(probe.first + 5, move.first)
        assertEquals(Rung(1080, 60), a.rung())
    }

    @Test fun congestionControlsDeepCutIsBadAndAPartShareBlocksTheClimb() {
        val a = AutoQuality(ladder, 1, 0)
        a.feed(1, 4)
        // 0.5 for 2 s: BAD, twice: down.
        assertNull(a.onSample(good, 0.5, 5_000))
        assertNull(a.onSample(good, 0.5, 6_000))
        assertNull(a.onSample(good, 0.5, 7_000))
        assertTrue(a.onSample(good, 0.5, 8_000) is Decision.Move)
        // A share under 1 never climbs.
        val b = AutoQuality(ladder, 1, 0)
        assertTrue(b.feed(1, 60, share = 0.9).isEmpty())
    }

    @Test fun anEncoderRefusalSkipsThatRung() {
        val a = AutoQuality(listOf(Rung(720, 30), Rung(1080, 30), Rung(1080, 60), Rung(1440, 60)), 1, 0)
        val move = a.feed(1, 22).last().second as Decision.Move
        a.refused(move.to.index, move.from)
        assertEquals(Position(1), a.position)
        a.onRestart(22_000)
        val probe = a.feed(23, 80).first().second as Decision.Probe
        assertEquals(Position(3), probe.to)
    }

    @Test fun roundTripGrowthAndThePhonesSendDelayAreBad() {
        val (v1, _) = AutoQuality.classify(good.copy(rttMs = 70), good, 6, 1.0, false)
        assertEquals(AutoQuality.Verdict.Bad, v1)
        val (v2, _) = AutoQuality.classify(good.copy(sendDelayMaxMs = 150), good, 6, 1.0, false)
        assertEquals(AutoQuality.Verdict.Bad, v2)
        assertEquals(AutoQuality.Verdict.Good, AutoQuality.classify(good, good, 6, 1.0, false).first)
        // Between quiet and bad: OK (counts as healthy, not as quiet).
        assertEquals(AutoQuality.Verdict.Ok, AutoQuality.classify(good.copy(rttMs = 30), good, 6, 1.0, false).first)
        // 3 % of the packets sent again: bad.
        val r = AutoQuality.classify(good.copy(retransmitted = 50, packetsSent = 2_000), good.copy(retransmitted = 0, packetsSent = 1_000), 6, 1.0, false)
        assertEquals(AutoQuality.Verdict.Bad, r.first)
    }
}
