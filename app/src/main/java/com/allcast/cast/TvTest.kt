package com.allcast.cast

import com.allcast.capture.AutoQuality
import com.allcast.capture.QualityPolicy.Rung
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.model.Protocol
import com.allcast.model.WifiBand
import com.allcast.model.WifiLink
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/*
 * « Tester ma TV » (docs/cast-core.md §7): a real cast of a test picture for about 20 seconds, its size, rate and bitrate
 * raised step by step, and what it tells. Everything here is pure (no Android): the steps ([TvTestSteps]), what a step
 * showed ([StepMeter]) and the verdict ([TvTestJudge]). The controller runs it (CastController.startTest) over the
 * capture of capture/TestCapture.kt. In memory only, like the rest: gone with the page or the next test.
 */

/** The test's capture, as the controller drives it (null for any other capture: [CaptureHandle.test]). */
interface TestRemote {
    /** What the steps may climb to with this receiver, known once a protocol opened the capture. */
    val plan: TestPlan?

    /** Sends the test picture at [rung] from now on (a new encoder); false when the phone's encoder refuses it. */
    suspend fun step(rung: Rung): Boolean

    /** The figures now. */
    fun read(): TestReading
}

/** [ladder]: « Auto »'s own rungs for this receiver, from the lightest up, as far as the settings and the encoder allow. */
data class TestPlan(
    val ladder: List<Rung>,
    /** The stream may change size on its way, and says how it fares. False: AirPlay's delayed stream, one fixed step. */
    val adaptive: Boolean,
    /** The most the TV and the phone agreed on. */
    val agreed: VideoMode,
    /** The most lines the settings allow. */
    val maxLines: Int,
)

/** One reading of the running test. [healths] counts what the protocol reported so far: the same count, nothing new. */
data class TestReading(
    val health: LinkHealth? = null,
    val healths: Int = 0,
    /** Congestion control's share of the bitrate wanted. */
    val share: Double = 1.0,
    val stats: CaptureStats = CaptureStats(),
    /** What is really sent (the protocol may open the capture again, with another codec), null when unknown. */
    val rung: Rung? = null,
)

/** How a step went. */
enum class StepOutcome {
    /** The link and the phone kept up. */
    Held,
    /** It went, with a hitch: one bad second, a lowered bitrate, or a second try. */
    Shaky,
    /** The link did not keep up. */
    Link,
    /** The phone did not make the pictures fast enough, or its encoder refused the size. */
    Phone,
    /** Both signs at once: which one is short cannot be told. */
    Both,
    /** The protocol reported too little to tell. */
    Unknown;

    val held: Boolean get() = this == Held || this == Shaky
}

/** What a step showed; null: not measured. */
data class StepMeasure(
    val rung: Rung,
    val outcome: StepOutcome,
    /** For the journal. */
    val why: String = "",
    /** Pictures per second and bits per second the encoder really sent out, on average. */
    val fps: Int? = null,
    val bitrate: Int? = null,
    /** The most pictures' packets lost in a second (%). */
    val lossPercent: Int? = null,
    val rttMs: Int? = null,
    val playoutDelayMs: Int? = null,
    /** Key frames the TV asked for during the step. */
    val keyFrames: Int? = null,
)

/** The steps of a test. */
object TvTestSteps {
    const val TOTAL_MS = 20_000L
    const val MAX_STEPS = 4

    /** A new encoder starts with a large key frame and a queue that empties: the first seconds of a step count for nothing. */
    const val SETTLE_S = 2

    /**
     * The rungs tried: the ladder's, [MAX_STEPS] at most so that each lasts long enough to tell something. Past that, the
     * middle ones go (1440p30 first): the lightest says whether the link is usable at all, the two highest whether the
     * most holds.
     */
    fun of(ladder: List<Rung>): List<Rung> =
        if (ladder.size <= MAX_STEPS) ladder else ladder.take(MAX_STEPS - 2) + ladder.takeLast(2)

    /** How long each of [count] steps lasts, in whole seconds. */
    fun seconds(count: Int): Int = (TOTAL_MS / 1000 / count.coerceAtLeast(1)).toInt()
}

/**
 * Gathers one step's readings, one a second once it settled, and says how the step went. The link is judged as adaptive
 * « Auto » judges it ([AutoQuality.classify], same thresholds: about 10 % loss, 50 ms of queue on the round trip, 60 ms
 * from capture to send, 100 ms held by the TV's connection…), so that the test and a cast agree. [minRtt]: the least
 * round trip of the whole test, shared by its steps.
 */
class StepMeter(private val rung: Rung, first: TestReading, private val minRtt: MinRtt) {
    class MinRtt { var ms: Int? = null }

    private var before = first
    private val start = first
    private var last = first
    private var severe = 0
    private var bad = 0
    private var phoneOnly = 0
    private var heard = 0
    private var lowShares = 0
    private val shares = ArrayList<Double>()
    private val rates = ArrayList<Int>()
    private val bits = ArrayList<Int>()
    private val rtts = ArrayList<Int>()
    private var loss: Int? = null
    private val whys = LinkedHashSet<String>()

    fun add(r: TestReading) {
        r.stats.fps?.let { rates += it }
        r.stats.bitrate?.let { bits += it }
        val h = r.health
        if (h != null && r.healths > before.healths) {
            heard++
            shares += r.share
            lowShares = if (r.share < AutoQuality.LOW_SHARE) lowShares + 1 else 0
            h.rttMs?.takeIf { it > 0 }?.let { v -> rtts += v; minRtt.ms = minOf(minRtt.ms ?: v, v) }
            h.lossFraction?.let { loss = maxOf(loss ?: 0, it) }
            val was = before.health ?: h
            val (verdict, why) = AutoQuality.classify(h, was, minRtt.ms, r.share, lowShares >= 2)
            // The time from capture to send may be the phone's own slowness: seen apart.
            val linkOnly = AutoQuality.classify(h.copy(sendDelayAvgMs = null, sendDelayMaxMs = null), was, minRtt.ms, r.share, lowShares >= 2).first
            when (verdict) {
                AutoQuality.Verdict.Severe -> severe++
                AutoQuality.Verdict.Bad -> bad++
                else -> Unit
            }
            if (verdict == AutoQuality.Verdict.Bad && linkOnly != AutoQuality.Verdict.Bad) phoneOnly++
            if (why.isNotEmpty()) whys += why
        }
        before = r
        last = r
    }

    /** [adaptive] false: nothing is heard of the link on that path, whatever the time. */
    fun result(adaptive: Boolean): StepMeasure {
        val fps = rates.takeIf { it.isNotEmpty() }?.average()?.roundToInt()
        val slow = fps != null && fps < rung.fps * ENOUGH_FPS
        val linkShort = severe > 0 || bad >= AutoQuality.BAD_SAMPLES
        val share = if (shares.isEmpty()) 1.0 else shares.average()
        val outcome = when {
            // Another size than asked for was measured.
            last.rung != null && last.rung != rung -> StepOutcome.Unknown
            // The only sign is pictures late to leave the phone: the phone's when it makes too few, else it cannot be told.
            linkShort && severe == 0 && phoneOnly == bad -> if (slow) StepOutcome.Phone else StepOutcome.Both
            slow && linkShort -> StepOutcome.Both
            linkShort -> StepOutcome.Link
            slow -> StepOutcome.Phone
            !adaptive || heard < MIN_HEARD || fps == null -> StepOutcome.Unknown
            bad > 0 || share < ENOUGH_SHARE -> StepOutcome.Shaky
            else -> StepOutcome.Held
        }
        val h = last.health
        val said = listOfNotNull(
            if (slow) "$fps of ${rung.fps} pictures a second made" else null,
            if (share < ENOUGH_SHARE) "bitrate share ${(share * 100).roundToInt()} %" else null,
            if (last.rung != null && last.rung != rung) "the stream was opened again at ${last.rung}" else null,
            if (heard < MIN_HEARD) "$heard link reports" else null,
        )
        return StepMeasure(
            rung, outcome, (whys + said).joinToString("; "), fps,
            bits.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
            loss?.let { it * 100 / 256 },
            rtts.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
            h?.playoutDelayMs,
            // Only a protocol that measures the loss hears the requests: zero elsewhere would be a guess.
            if (h?.lossFraction != null) (h.pictureLossRequests - (start.health?.pictureLossRequests ?: 0)).toInt() else null,
        )
    }

    companion object {
        /** Fewer reports than this in a step: it tells nothing of the link. */
        const val MIN_HEARD = 2
        /** The phone keeps up when it makes at least this share of the pictures asked for (48 of 60, 24 of 30). */
        const val ENOUGH_FPS = 0.8
        /** With less of the bitrate wanted, on average, the picture goes but is coarser than it should be. */
        const val ENOUGH_SHARE = 0.8
    }
}

/** Runs the steps over [remote]. [measures] fills as it goes, so that a test cut short keeps what it has. */
class TvTester(
    private val remote: TestRemote,
    /** The phone is too hot to go on. */
    private val hot: () -> Boolean,
    private val onStep: (rung: Rung) -> Unit,
    /** 0 to 1. */
    private val onProgress: (Float) -> Unit,
) {
    val measures = ArrayList<StepMeasure>()
    var stoppedByHeat = false
        private set

    /**
     * Climbs [plan]'s steps, each measured over its last seconds. A step the link does not hold is tried once more when
     * a turn is left (a burst on the Wi-Fi condemns nothing), and then counts as [StepOutcome.Shaky]; held twice not, or
     * a phone that does not keep up, and the climb is over: a heavier step would only stutter on the TV.
     */
    suspend fun run(plan: TestPlan) {
        val steps = TvTestSteps.of(plan.ladder)
        val seconds = TvTestSteps.seconds(steps.size)
        val total = steps.size * seconds
        val minRtt = StepMeter.MinRtt()
        var i = 0
        var again = false
        for (turn in steps.indices) {
            val rung = steps[i]
            onStep(rung)
            // The first one runs already (the capture opened with it).
            if (i > 0 && !again && !remote.step(rung)) {
                measures += StepMeasure(rung, StepOutcome.Phone, "the phone's encoder refused it")
                break
            }
            var meter: StepMeter? = null
            for (s in 1..seconds) {
                delay(1_000)
                onProgress((turn * seconds + s).toFloat() / total)
                if (hot()) {
                    stoppedByHeat = true
                    // What this step showed before the heat is not the link's word.
                    return
                }
                val r = remote.read()
                if (s >= TvTestSteps.SETTLE_S) meter?.add(r) ?: run { meter = StepMeter(rung, r, minRtt) }
            }
            var m = meter!!.result(plan.adaptive)
            if (again) {
                measures.removeAt(measures.lastIndex)
                if (m.outcome == StepOutcome.Held) m = m.copy(outcome = StepOutcome.Shaky, why = "held on its second try")
            }
            measures += m
            when {
                m.outcome.held -> { again = false; i++ }
                !again && (m.outcome == StepOutcome.Link || m.outcome == StepOutcome.Both) -> again = true
                else -> break
            }
            if (i > steps.lastIndex) break
        }
    }
}

/** Everything a test measured. */
data class TvTestReport(
    val protocol: Protocol,
    /** The stream reaches the TV many seconds late (AirPlay's HLS): it says nothing of the link. */
    val delayed: Boolean = false,
    /** The steps that were to be tried, and what those that ran showed, in order. */
    val planned: List<Rung> = emptyList(),
    val steps: List<StepMeasure> = emptyList(),
    /** From the tap to the first picture on its way; null when the TV asked for its code meanwhile. */
    val connectMs: Long? = null,
    val agreed: VideoMode? = null,
    val maxLines: Int = 0,
    /** THERMAL_STATUS_* at its most during the test. */
    val thermal: Int = 0,
    val stoppedByHeat: Boolean = false,
    /** The link to the TV dropped during the test. */
    val lost: Boolean = false,
    val wifi: WifiLink? = null,
) {
    /** The heaviest step that went. */
    val best: StepMeasure? get() = steps.lastOrNull { it.outcome.held }

    /** What went the furthest, or without one the last that was tried: the figures shown are its own. */
    val shown: StepMeasure? get() = best ?: steps.lastOrNull()
}

/** The settings that matter to the advice. */
data class TvTestSetup(val quality: Quality, val maxResolution: MaxResolution)

enum class TvTestVerdict {
    /** 1080 lines or more, and everything that was tried went smoothly. */
    VeryGood,
    /** 1080 lines or more went, but not all that was tried, or with a hitch; or all of a smaller frame. */
    Good,
    /** Less than 1080 lines, or 1080 with a hitch and more refused. */
    Fair,
    /** Not even the lightest step went. */
    Bad,
    /** AirPlay's delayed stream: it plays, nothing more can be measured. */
    Delayed,
    /** The TV stopped answering during the test. */
    Lost,
    /** The measures do not tell. */
    Unsure,
}

/** What kept the test from going further. */
enum class TvTestLimit { Wifi, Phone, Both, Heat }

/** A change of an existing setting, made only when the user taps it. */
sealed interface SettingChange {
    data class To(val quality: Quality) : SettingChange
    data class UpTo(val resolution: MaxResolution) : SettingChange
}

/** The one advice given, with the setting it proposes ([change]) when there is one. */
data class TvTestAdvice(val kind: Kind, val change: SettingChange? = null) {
    enum class Kind {
        /** Everything went: nothing to change. */
        Nothing,
        /** Everything went, but « Fluide » keeps the picture at 720 lines: « Auto » would be sharper. */
        SharperAuto,
        /** Everything went, up to the 720 lines the setting allows: 1080 may be tried. */
        TryMoreLines,
        /** The quality chosen is heavier than what went, and does not adapt. */
        Auto,
        /** A weak signal is the likely cause; with [Band5], on 2.4 GHz. */
        Closer, Band5,
        /** Lines beyond what went are only tried in vain. */
        FewerLines,
        /** 60 pictures a second did not go at that size; « Fluide » has them with less. */
        Smooth,
        /** Nothing lighter to set: the network itself (a cable, a box nearer). */
        Network,
        /** Nothing lighter to set: the phone itself (other apps, a rest). */
        RestPhone,
        /** « Auto » already keeps to what goes. */
        AutoCopes,
        CoolDown,
        DelayIsNormal,
        CheckTv,
        TryAgain,
    }
}

data class TvTestResult(
    val report: TvTestReport,
    val verdict: TvTestVerdict,
    val limit: TvTestLimit?,
    val advice: TvTestAdvice,
) {
    val best: Rung? get() = report.best?.rung
}

/**
 * From the measures to the words: fixed rules, in this order, so that the same measures always give the same verdict.
 * Nothing is inferred that was not measured: a test the TV cut short, a stream that reports nothing and a phone too hot
 * each have their own answer rather than a guess.
 */
object TvTestJudge {
    /** « Très bien » and « Bien » start here: a TV's own size for most of what is watched. */
    const val HD = 1080
    /** What « Fluide » sends: 1280 × 720 at 60 pictures a second, 0.08 bit for each pixel (QualityPolicy.config). */
    const val SMOOTH_BITRATE = 4_423_680

    fun judge(r: TvTestReport, setup: TvTestSetup): TvTestResult {
        val limit = limit(r)
        val verdict = verdict(r, limit)
        return TvTestResult(r, verdict, limit, advice(r, verdict, limit, setup))
    }

    private fun limit(r: TvTestReport): TvTestLimit? {
        val best = r.best
        val stop = r.steps.lastOrNull { !it.outcome.held }
        return when {
            r.stoppedByHeat -> TvTestLimit.Heat
            stop?.outcome == StepOutcome.Link -> TvTestLimit.Wifi
            stop?.outcome == StepOutcome.Phone -> TvTestLimit.Phone
            stop?.outcome == StepOutcome.Both -> TvTestLimit.Both
            stop != null || best == null -> null
            // Everything went, the heaviest with a hitch: only the link's figures make one. Or a second try took the turn
            // of the heaviest: the link again.
            best.outcome == StepOutcome.Shaky || best.rung != r.planned.lastOrNull() -> TvTestLimit.Wifi
            else -> null
        }
    }

    private fun verdict(r: TvTestReport, limit: TvTestLimit?): TvTestVerdict {
        val best = r.best
        return when {
            r.lost -> TvTestVerdict.Lost
            // The phone's own slowness is measured on every path.
            r.delayed && limit == null && r.steps.isNotEmpty() -> TvTestVerdict.Delayed
            best == null && r.steps.any { it.outcome != StepOutcome.Unknown } -> TvTestVerdict.Bad
            best == null -> TvTestVerdict.Unsure
            best.rung.lines >= HD && limit == null && best.rung == r.planned.lastOrNull() -> TvTestVerdict.VeryGood
            best.rung == r.planned.lastOrNull() && best.outcome == StepOutcome.Held -> TvTestVerdict.Good
            best.rung.lines >= HD && !(best.outcome == StepOutcome.Shaky && r.steps.last() !== best) -> TvTestVerdict.Good
            else -> TvTestVerdict.Fair
        }
    }

    private fun advice(r: TvTestReport, verdict: TvTestVerdict, limit: TvTestLimit?, s: TvTestSetup): TvTestAdvice {
        val best = r.best
        val wifiShort = limit == TvTestLimit.Wifi || limit == TvTestLimit.Both
        when (verdict) {
            TvTestVerdict.Lost -> return if (r.wifi?.weak == true) closer(r.wifi) else TvTestAdvice(TvTestAdvice.Kind.CheckTv)
            TvTestVerdict.Delayed -> return TvTestAdvice(TvTestAdvice.Kind.DelayIsNormal)
            TvTestVerdict.Unsure -> return TvTestAdvice(if (r.stoppedByHeat) TvTestAdvice.Kind.CoolDown else TvTestAdvice.Kind.TryAgain)
            else -> Unit
        }
        if (limit == TvTestLimit.Heat) return TvTestAdvice(TvTestAdvice.Kind.CoolDown)
        if (limit == null) return when {
            s.quality == Quality.Smooth && (best?.rung?.lines ?: 0) >= HD -> TvTestAdvice(TvTestAdvice.Kind.SharperAuto, SettingChange.To(Quality.Auto))
            // The heaviest step said nothing: no word on the settings from it.
            best?.rung != r.planned.lastOrNull() -> TvTestAdvice(TvTestAdvice.Kind.TryAgain)
            (s.quality == Quality.Auto || s.quality == Quality.High) && s.maxResolution == MaxResolution.P720 && best != null ->
                TvTestAdvice(TvTestAdvice.Kind.TryMoreLines, SettingChange.UpTo(MaxResolution.P1080))
            else -> TvTestAdvice(TvTestAdvice.Kind.Nothing)
        }
        // « Haute qualité » and « Max » keep their size whatever the link does, and send at least as many bits as the
        // heaviest step: too heavy as soon as one step failed on the link. On the phone, « Haute qualité » (30 pictures a
        // second) is too heavy only when its lines did not go.
        val heavy = when (s.quality) {
            Quality.Max -> true
            Quality.High -> wifiShort || best == null || best.rung.lines < r.maxLines
            else -> false
        }
        if (heavy) return TvTestAdvice(TvTestAdvice.Kind.Auto, SettingChange.To(Quality.Auto))
        if (wifiShort && r.wifi?.weak == true) return closer(r.wifi)
        if (wifiShort && r.wifi?.band == WifiBand.B24) return TvTestAdvice(TvTestAdvice.Kind.Band5)
        if (best == null) return TvTestAdvice(if (limit == TvTestLimit.Phone) TvTestAdvice.Kind.RestPhone else TvTestAdvice.Kind.Network)
        if (s.quality == Quality.Smooth) {
            // It does not adapt its size: kept only if what went covers it.
            return if (fits(best)) TvTestAdvice(TvTestAdvice.Kind.Nothing) else TvTestAdvice(TvTestAdvice.Kind.Auto, SettingChange.To(Quality.Auto))
        }
        // The setting's own lines, and one that is really lower.
        val fewer = MaxResolution.entries.lastOrNull { it.lines <= best.rung.lines }
        if (fewer != null && best.rung.lines < r.maxLines && fewer < s.maxResolution) {
            return TvTestAdvice(TvTestAdvice.Kind.FewerLines, SettingChange.UpTo(fewer))
        }
        if (best.rung.fps < 60 && (r.agreed?.fps ?: 0) >= 60 && fits(best)) {
            return TvTestAdvice(TvTestAdvice.Kind.Smooth, SettingChange.To(Quality.Smooth))
        }
        return TvTestAdvice(TvTestAdvice.Kind.AutoCopes)
    }

    /** The bitrate that went in [best] covers « Fluide », and so do its pixels (720 lines at 60 are fewer than 1080 at 30). */
    private fun fits(best: StepMeasure): Boolean = best.rung.lines >= HD && (best.bitrate ?: 0) >= SMOOTH_BITRATE

    private fun closer(wifi: WifiLink?) = TvTestAdvice(if (wifi?.band == WifiBand.B24) TvTestAdvice.Kind.Band5 else TvTestAdvice.Kind.Closer)

    /** One line of the journal for [m]: figures only. */
    fun describe(m: StepMeasure): String = listOfNotNull(
        "${m.rung}: ${m.outcome}",
        m.fps?.let { "$it fps" },
        m.bitrate?.let { "${it / 1000} kbit/s" },
        m.lossPercent?.let { "loss $it %" },
        m.rttMs?.let { "round trip $it ms" },
        m.playoutDelayMs?.let { "playout delay $it ms" },
        m.keyFrames?.let { "$it key frames asked" },
        m.why.takeIf { it.isNotEmpty() },
    ).joinToString(", ")
}

/** Why a test ended with no result. */
enum class TvTestStop {
    /** « Annuler », the page left, the notification's « Arrêter ». */
    User,
    /** Allcast went to the background. */
    Background,
    Call, Locked,
    /** Already too hot to start. */
    Hot,
    /** The TV's own remote, or another phone, took the TV. */
    ByTv,
    /** The phone could not make the test picture. */
    Capture,
}

/** « Tester ma TV » on [deviceId], for its page only: never a session, never a connection of « Connexion en cours ». */
data class TvTest(val deviceId: String, val protocol: Protocol, val phase: Phase) {
    sealed interface Phase {
        /** On its way to the TV; its code may be asked meanwhile. */
        data object Connecting : Phase
        data class Running(val rung: Rung?, val progress: Float) : Phase
        data class Done(val result: TvTestResult) : Phase
        data class Stopped(val why: TvTestStop) : Phase
        /** The TV was not reached, or did not take the picture. */
        data class Failed(val error: CastError) : Phase
    }

    val running: Boolean get() = phase is Phase.Connecting || phase is Phase.Running
}

/**
 * What failed earlier in this run, as it stood once the test's picture was on its way: what the overload of a test
 * teaches after that is forgotten, so that the next cast gets the same HEVC and the same live screen as without it. What
 * was refused before (the connection itself, with no load on it) stays, as after any cast.
 */
class RunMemories private constructor(private val hevc: HevcMemory.Snapshot, private val live: Set<String>) {
    fun restore() {
        HevcMemory.restore(hevc)
        com.allcast.protocol.airplay.LiveScreenMemory.keepOnly(live)
    }

    companion object {
        fun now() = RunMemories(HevcMemory.snapshot(), com.allcast.protocol.airplay.LiveScreenMemory.keys())
    }
}
