package com.allcast.capture

import android.content.Context
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import androidx.core.graphics.scale
import com.allcast.cast.CaptureHandle
import com.allcast.cast.CaptureStats
import com.allcast.cast.VideoMode
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.StreamFormat
import com.allcast.capture.focus.Focus
import com.allcast.capture.focus.GalleryFocus
import com.allcast.capture.focus.PrivateWatch
import com.allcast.cast.LinkHealth
import com.allcast.cast.StreamRequest
import com.allcast.data.Quality
import com.allcast.model.AutoLevel
import com.allcast.model.QualityReach
import com.allcast.model.ReachLimit
import com.allcast.model.PrivateGuard
import com.allcast.model.ScreenSource
import com.allcast.model.TvCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.io.Closeable
import java.util.concurrent.atomic.AtomicInteger

/**
 * The phone's screen and sound for a session (docs/cast-core.md §6), from one MediaProjection:
 * VirtualDisplay → GL relay (preview, protected content, pause, pillar boxes) → H.264 encoder → [bus], and the
 * playback capture → AAC → [bus]. One encode feeds every consumer of the bus.
 *
 * Android 14+ rules: the projection's callback is registered before the VirtualDisplay, the display is created once
 * per projection (a new encoder gets the display's new surface, a rotation resizes it), and [ended] is set when the
 * system stops the projection (status bar chip, screen lock, another app's projection).
 *
 * Threads: every control step (the display, the encoder's start and release, a rotation, the projection's callbacks)
 * runs on its own thread, never the main one: an encoder that takes hundreds of milliseconds to stop, or the GL
 * relay's wait, never holds the app's frames (coming back to Allcast while it casts draws at once).
 *
 * « Photos en plein écran sur la TV » ([photoSetting]): while a gallery app is in front ([GalleryFocus], asked every
 * half second), each readback is searched for a photo between black bars ([BarDetector], [CropTracker]); once it holds
 * still, the relay shows only the photo, as large as the TV frame allows, until the bars or the gallery go. The
 * technical journal ([notes]) gets a line when a gallery comes in front, one for its first photo fullscreen, and one
 * when it leaves with the count of photos shown fullscreen, so browsing never pushes the session's steps out.
 *
 * The TV card ([showCard], TvCardArt.kt): while the controller pauses the cast, the GL relay draws a card instead of
 * the frozen screen; [showCard] returns once the card's key frame is encoded. « Private apps » ([privateApps]): during
 * a whole-screen cast, the apps in sight are read ten times a second ([PRIVATE_POLL_MS]); while a private one is in
 * sight the relay shows the Private card at once, the sound is silenced, and [privateApp] names it for the phone's
 * texts (the controller holds the cast as paused); the card stays [PRIVATE_RELEASE_MS] after it left. Without a GL
 * relay nothing can be drawn: the display stops feeding the encoder instead (the TV keeps the last picture).
 */
class ScreenCapture(
    private val context: Context,
    private val projection: MediaProjection,
    soundOnTv: Boolean,
    @Volatile private var quality: Quality,
    private val maxLines: Int,
    photoSetting: Flow<Boolean> = flowOf(false),
    /** Whole screen or a single app: private apps are only watched for the whole screen (a single app shows nothing else). */
    private val source: ScreenSource = ScreenSource.WholeScreen,
    /** Settings › « Private apps »: the packages hidden on the TV, as the user changes them. */
    privateApps: Flow<Set<String>> = flowOf(emptySet()),
) : CaptureHandle, Closeable {
    override val bus = FrameBus()
    private val thread = HandlerThread("allcast-capture").apply { start() }
    private val control = Handler(thread.looper)
    private val displays = context.getSystemService(DisplayManager::class.java)

    private val _preview = MutableStateFlow<Bitmap?>(null)
    override val preview: StateFlow<Bitmap?> = _preview.asStateFlow()
    private val _protected = MutableStateFlow(false)
    override val protectedContent: StateFlow<Boolean> = _protected.asStateFlow()
    private val _ended = MutableStateFlow<CastError?>(null)
    override val ended: StateFlow<CastError?> = _ended.asStateFlow()
    private val _stats = MutableStateFlow(CaptureStats())
    override val stats: StateFlow<CaptureStats> = _stats.asStateFlow()
    // Buffered until the controller reads them: the capture's first lines (the sound's start) come before it does.
    private val _notes = Channel<String>(64, BufferOverflow.DROP_OLDEST)
    override val notes: Flow<String> = _notes.receiveAsFlow()
    private val _soundCarried = MutableStateFlow(false)
    override val soundCarried: StateFlow<Boolean> = _soundCarried.asStateFlow()
    private val _reach = MutableStateFlow<QualityReach?>(null)
    override val reach: StateFlow<QualityReach?> = _reach.asStateFlow()
    private val _autoLevel = MutableStateFlow<AutoLevel?>(null)
    override val autoLevel: StateFlow<AutoLevel?> = _autoLevel.asStateFlow()
    private val _hidden = MutableStateFlow(false)
    override val contentHidden: StateFlow<Boolean> = _hidden.asStateFlow()
    private val _privateApp = MutableStateFlow<String?>(null)
    override val privateApp: StateFlow<String?> = _privateApp.asStateFlow()
    private val _privateHidden = MutableStateFlow(false)
    override val privateHidden: StateFlow<Boolean> = _privateHidden.asStateFlow()
    private val _privateGuard = MutableStateFlow(PrivateGuard.Off)
    override val privateGuard: StateFlow<PrivateGuard> = _privateGuard.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var display: VirtualDisplay? = null
    @Volatile private var relay: GlRelay? = null

    /** Known once the encoder first started: the GL relay draws the TV card ([showCard]). */
    override val cardsOnTv: Boolean get() = relay != null
    @Volatile private var encoder: VideoEncoder? = null
    private var audio: AudioCapture? = null
    /** What [audio] captures: its codec, sample rate and channels. */
    private var audioSpec: Triple<AudioCodec, Int, Int>? = null
    private var request: StreamRequest? = null
    private var generation = 0
    private var screenW = 0
    private var screenH = 0
    private var dpi = 0
    @Volatile private var paused = false
    /** Nothing at all is encoded ([setIdle]): the video encoder suspended, the sound not encoded. */
    @Volatile private var idle = false
    /** ThermalGovernor's step: the encode lightened for the phone's heat (QualityPolicy). */
    private var heat = 0
    private var sound = soundOnTv
    /** The AudioRecord is open: the phone's real sound is captured. */
    @Volatile private var recordOpen = false
    private val phoneMute = PhoneMute(PhoneSilencer.keeper(context), ::note) { System.nanoTime() / 1_000_000 }
    private val level = SoundLevelLog(::note) { System.nanoTime() / 1_000_000 }
    private val audioListener = object : AudioCapture.Listener {
        override fun onRecord(open: Boolean, detail: String?) {
            recordOpen = open
            detail?.let { note("sound capture: $it") }
            control.post { updateMute() }
        }

        override fun onLevel(peak: Int) {
            level.onFrame(peak)
            phoneMute.onFrame(peak)
            if (peak >= PhoneMute.SIGNAL_PEAK) {
                val t = System.nanoTime()
                if (t - lastSignalNs > SOUND_START_GAP_NS) onSoundStart?.invoke()
                lastSignalNs = t
            }
        }
    }
    @Volatile private var lastSignalNs = Long.MIN_VALUE / 2

    /**
     * Called (on the capture's thread) when the capture hears sound after a second or more without: another app may
     * have started playing, and taken the volume keys' priority ([TvVolumeKeys.reassert]).
     */
    @Volatile var onSoundStart: (() -> Unit)? = null

    /** A volume key went to the TV ([TvVolumeKeys]): the phone's mute does not take a volume change now for the user's. */
    fun onTvVolumeKey() = phoneMute.onTvVolumeKey()
    private val detector = BlackFrameDetector()
    private val previewThrottle = PreviewThrottle(PREVIEW_INTERVAL_MS)
    @Volatile private var closed = false

    // Gallery photos: the setting and the gallery in front (the capture's thread), the crop (the GL thread).
    private var photoMode = false
    private var focus: GalleryFocus? = null
    @Volatile private var gallery: String? = null
    private val bars = BarDetector()
    private val cropTracker = CropTracker()
    private var crop: NormRect? = null
    private val cropsThisVisit = AtomicInteger(0)
    private val focusTick = object : Runnable {
        override fun run() {
            if (closed) return
            val guard = guardWanted()
            if (!photoMode && !guard) {
                setGallery(null)
                setPrivate(PrivateWatch.State(null, false), null)
                updateGuard(granted = true)
                return
            }
            val f = focus ?: GalleryFocus.of(context).also { focus = it }
            val granted = f?.granted() == true
            updateGuard(granted)
            // One read of the usage events serves the gallery and the private apps.
            val polled: Focus? = if (granted) f.poll() else { f?.tracker?.reset(); null }
            val state = when {
                guard && polled != null -> privateWatch.update(polled.visible, privateSet, System.currentTimeMillis(), polled.current)
                // Access granted but the events could not be read: a private app's card stays until a read succeeds.
                guard && granted -> privateWatch.unread()
                else -> {
                    privateWatch.reset()
                    PrivateWatch.State(null, false)
                }
            }
            // A private gallery is hidden, not shown fullscreen (and never named in the journal).
            val galleryNow = if (photoMode && polled != null && !state.cardOn) {
                f?.galleryIn(polled.current)?.takeUnless { guard && it in privateSet }
            } else null
            setGallery(galleryNow)
            setPrivate(state, state.inFront?.let { f?.tracker?.visibleSince(it) })
            control.postDelayed(this, if (guard && granted) PRIVATE_POLL_MS else FOCUS_INTERVAL_MS)
        }
    }

    // The TV card and the private apps (the capture's thread, unless said).
    /** The card the controller asked for (a pause), null for none. Read from any thread ([bus]'s key frame requests). */
    @Volatile private var pauseCard: TvCard? = null
    /** The card the relay shows now. */
    private var shownCard: TvCard? = null
    /** The cards drawn, by card and frame size. */
    private val cardArt = HashMap<Triple<TvCard, Int, Int>, Bitmap>()
    private var privateSet: Set<String> = emptySet()
    private val privateWatch = PrivateWatch(context.packageName, PRIVATE_RELEASE_MS)
    /** A private app is hidden on the TV now (the card, or without a relay the display stopped). */
    @Volatile private var privateCardOn = false
    private val labels = HashMap<String, String>()

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            control.post { end(CastError.CaptureFailed("projection stopped")) }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            // Single app: the shared app's window changed size.
            control.post { resize(width, height) }
        }

        // Android 14+: called once the capture starts, then whenever the shared app goes out of sight or comes back.
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            control.post { setHidden(!isVisible) }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val (w, h) = screenSize()
            if (w != screenW || h != screenH) resize(w, h)
        }
    }

    init {
        try {
            projection.registerCallback(projectionCallback, control)
            val (w, h) = screenSize()
            screenW = w; screenH = h
            dpi = context.resources.displayMetrics.densityDpi
            // A key frame asked for while the card shows and stays: the card is drawn again as one (the screen sends
            // nothing), the request made right before its picture goes (GlRelay.keyFrameRequester). Decided on the card
            // wanted, not only on the relay's: a card about to go is not drawn again (the screen's first picture after
            // it asks for its own key frame).
            bus.keyFrameRequester = {
                val r = relay
                if (r != null && r.cardOn && (privateCardOn || pauseCard != null)) r.redrawCard() else encoder?.requestKeyFrame()
            }
            scope.launch {
                // A protocol starts or stops carrying the sound: the phone's mute follows.
                bus.audioConsumers.collect { control.post { updateMute() } }
            }
            scope.launch {
                photoSetting.distinctUntilChanged().collect { on -> control.post { setPhotoMode(on) } }
            }
            scope.launch {
                privateApps.distinctUntilChanged().collect { set -> control.post { setPrivateSet(set) } }
            }
        } catch (t: Throwable) {
            scope.cancel()
            // A failed start (a projection already stopped…) leaves no thread behind.
            thread.quitSafely()
            throw t
        }
    }

    /** The ceiling a protocol last read (what it offered), null before: tells « Max » what that offer kept it from. */
    @Volatile private var offered: VideoMode? = null

    // The screen's lines do not change with its rotation (the long side counts); « Max » is in it when it is the
    // quality as the protocol reads it (at the OFFER).
    override val ceiling: VideoMode
        get() = QualityPolicy.ceiling(screenW, screenH, maxLines, VideoEncoder.caps, withMax = quality == Quality.Max).also { offered = it }

    // The same ceiling with the hardware HEVC encoder's limits (HEVC goes in every quality): « Max » in it as in [ceiling].
    override val hevcCeiling: VideoMode?
        get() = VideoEncoder.hevcCaps?.let { QualityPolicy.ceiling(screenW, screenH, maxLines, it, withMax = quality == Quality.Max) }

    override val hevcNote: String get() = VideoEncoder.hevcNote

    /** The encoder's limits for the codec [req] asks for. */
    private fun capsFor(req: StreamRequest) = VideoEncoder.capsFor(req.videoCodec)

    /**
     * What « Max » reaches for [req]. When the protocol's offer was made for another quality (« Max » chosen during the
     * session) and the receiver took all of it, the limit is that offer, not the TV: a new cast in « Max » would get more.
     */
    private fun reachFor(req: StreamRequest): QualityReach {
        val caps = capsFor(req)
        val r = QualityPolicy.reach(screenW, screenH, req, caps)
        val o = offered ?: return r
        if (r.by != ReachLimit.Tv && r.by != ReachLimit.Both) return r
        // The receiver stated less than was offered: that is its own limit.
        if (req.maxHeight < o.height || req.maxFps < o.fps) return r
        val top = QualityPolicy.ceiling(screenW, screenH, maxLines, caps, withMax = true)
        val more = QualityPolicy.reach(screenW, screenH, req.copy(maxWidth = top.width, maxHeight = top.height, maxFps = top.fps), caps)
        return if (more.lines > r.lines || more.fps > r.fps) r.copy(by = ReachLimit.Offer) else r
    }

    private fun screenSize(): Pair<Int, Int> {
        val wm = context.getSystemService(android.view.WindowManager::class.java)
        val b = wm.maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
        // The control steps on the capture's thread; the waits on the caller's side, ended by the capture's end: the
        // capture's thread quits on close, which would drop a timeout posted on it.
        val gen = onControl(fallback = -1) {
            if (closed || _ended.value != null) return@onControl -1
            val same = this.request == request && encoder != null
            this.request = request
            if (!same) setupAuto(request)
            if (!same && !startEncoder()) return@onControl -2
            // One sound capture, in the form the protocol asks for: another form (AirPlay's live screen takes PCM at
            // 44.1 kHz, its HLS stream and Google Cast AAC at 48 kHz) restarts it, its old format gone from the bus.
            val spec = request.audio?.let { Triple(it, request.audioSampleRate, request.audioChannels) }
            if (spec != null && (audio == null || spec != audioSpec)) {
                audio?.close()
                bus.setAudioFormat(null)
                audioSpec = spec
                recordOpen = false
                val permission = hasAudioPermission()
                note(
                    "sound capture: ${request.audio} ${request.audioSampleRate} Hz ×${request.audioChannels} for the protocol; " +
                        when {
                            !sound -> "« Sound on the TV » off: silence is sent, the phone keeps its sound"
                            !permission -> "RECORD_AUDIO not granted: silence is sent, the phone keeps its sound"
                            else -> "« Sound on the TV » on, RECORD_AUDIO granted"
                        },
                )
                audio = AudioCapture(projection, bus, request.audio, request.audioSampleRate, request.audioChannels, listener = audioListener).also {
                    it.silenced = paused || privateCardOn
                    it.idle = idle
                    it.start(sound && permission)
                }
                updateMute()
            }
            encoder?.requestKeyFrame()
            generation
        }
        if (gen == -1) return CastResult.Err(_ended.value ?: CastError.CaptureFailed("closed"))
        if (gen == -2) return CastResult.Err(CastError.CaptureFailed("no encoder"))
        return awaitStreamFormat(bus.video, bus.audio, ended, gen, request.audio != null, FORMAT_TIMEOUT_MS)
    }

    /**
     * Runs [block] on the capture's thread and returns its result, or [fallback] when the thread has already quit
     * (a capture closed meanwhile). A block posted before the quit still runs: quitSafely delivers what is due.
     */
    private suspend fun <T> onControl(fallback: T, block: () -> T): T =
        if (Looper.myLooper() == thread.looper) block()
        else suspendCancellableCoroutine { cont ->
            if (!control.post { cont.resumeWith(runCatching(block)) }) cont.resume(fallback)
        }

    private fun hasAudioPermission() =
        context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    // Adaptive « Auto » (AutoQuality): the capture's thread.
    /** Its controller, null in another quality or on a stream that does not adapt ([StreamRequest.adaptive]). */
    private var auto: AutoQuality? = null
    /** The rung the encoder is set for (paced included), null when « Auto » does not adapt. */
    private var autoRung: QualityPolicy.Rung? = null
    /** The bitrate the running quality wants now (the encoder's own, or a paced rung's): congestion control's share is of it. */
    private var ownBitrate = 0
    /** The bitrate a climb's probe sends, null when none runs. */
    private var probeBitrate: Int? = null
    /** The rate the GL relay paces the encoder's frames to (« Auto »'s paced step), null: the encoder's own. */
    private var pacedFps: Int? = null

    private fun nowMs() = System.nanoTime() / 1_000_000

    /** The encoder's settings for [req] now: the quality, the screen, the heat, and « Auto »'s rung. */
    private fun encoderConfig(req: StreamRequest, rung: QualityPolicy.Rung? = autoRung, heatStep: Int = heat) =
        QualityPolicy.config(screenW, screenH, req, quality, maxLines, capsFor(req), heatStep, autoRung = rung)

    /** « Auto » adapts on [req] (a new ladder, from its start), or not in another quality or on a fixed path. */
    private fun setupAuto(req: StreamRequest) {
        probeBitrate = null
        if (quality != Quality.Auto || !req.adaptive) {
            auto = null
            autoRung = null
            // « Auto » on a path that does not adapt (AirPlay's delayed stream): the page says it stays fixed.
            _autoLevel.value = if (quality == Quality.Auto) encoderConfig(req, null).let {
                val l = minOf(it.width, it.height)
                AutoLevel(l, it.fps, l, it.fps, adaptive = false)
            } else null
            return
        }
        val ladder = QualityPolicy.autoLadder(screenW, screenH, req, maxLines, capsFor(req))
        val a = AutoQuality(ladder, QualityPolicy.autoStart(ladder), nowMs())
        auto = a
        autoRung = a.rung()
        note(
            "Auto ladder: ${ladder.joinToString(", ")} (top: receiver allows ${req.maxWidth}×${req.maxHeight}@${req.maxFps}, " +
                "max $maxLines lines, ${req.videoCodec.label}); starts at ${a.rung()}",
        )
    }

    /** What the session page says of « Auto » now. */
    private fun publishAuto(req: StreamRequest) {
        val a = auto
        // No ladder: what setupAuto said (null, or « Auto » fixed on this path) holds.
        if (a == null) return
        val now = encoderConfig(req)
        val top = encoderConfig(req, a.ladder.last(), 0)
        _autoLevel.value = AutoLevel(minOf(now.width, now.height), now.fps, minOf(top.width, top.height), top.fps)
    }

    /**
     * How the link fares (the protocol, once a second): « Auto » reads it unless the cast is paused, idle, shows a
     * card or hides a private app, and climbs, probes or steps down.
     */
    override fun reportLinkHealth(health: LinkHealth) {
        control.post {
            val a = auto ?: return@post
            val req = request ?: return@post
            if (closed) return@post
            val now = nowMs()
            if (paused || idle || shownCard != null || privateCardOn || _hidden.value) {
                a.hold(now)
                endProbe()
                return@post
            }
            // No encoder (between two): nothing to read, and « Auto » is not moved to a rung nothing would make.
            val enc = encoder ?: return@post
            when (val d = a.onSample(health, bitrateShare, now, sentBy(enc, req))) {
                null -> Unit
                is AutoQuality.Decision.Probe -> {
                    val want = encoderConfig(req, a.rung(d.to), 0).bitrate
                    probeBitrate = maxOf(want, effectiveBitrate(enc, req)).coerceAtMost(maxOf(QualityPolicy.MIN_BITRATE, req.maxBitrate))
                    // From the paced step, the probe is the full rate itself (the same encoder): what the climb sends.
                    if (pacedFps != null && a.rung(d.to).fps > pacedFps!!) relay?.setRate(enc.config.fps)
                    enc.setBitrate(probeBitrate!!)
                }
                is AutoQuality.Decision.ProbeFailed -> {
                    endProbe()
                    note("Auto: ${a.rung()} → ${a.rung(d.to)} not made: ${d.why} while probing; not tried again before ${d.retryInMs / 1000} s")
                }
                is AutoQuality.Decision.ProbeUnused -> {
                    endProbe()
                    note("Auto: ${a.rung()} → ${a.rung(d.to)} not tried: ${d.why}; little to send, the probe proved nothing")
                }
                is AutoQuality.Decision.Move -> move(req, a, d)
            }
        }
    }

    /** The bitrate the encoder's frames carry now: its own, or a probe's, through the paced step when it runs. */
    private fun effectiveBitrate(enc: VideoEncoder, req: StreamRequest): Int {
        val set = probeBitrate ?: QualityPolicy.sharedBitrate(bitrateShare, ownBitrate.takeIf { it > 0 } ?: enc.config.bitrate, req.maxBitrate)
        val fps = if (probeBitrate != null) enc.config.fps else pacedFps ?: enc.config.fps
        return (set.toLong() * fps / enc.config.fps.coerceAtLeast(1)).toInt()
    }

    /** What [enc] really sent ([VideoEncoder.stats]) against what it was set to: « Auto » climbs on busy samples only. */
    private fun sentBy(enc: VideoEncoder, req: StreamRequest): AutoQuality.Sent {
        val s = enc.stats()
        val fps = if (probeBitrate != null) enc.config.fps else pacedFps ?: enc.config.fps
        return AutoQuality.Sent(s.bitrate, effectiveBitrate(enc, req), s.fps, fps)
    }

    /** A probe ends: the encoder back to the running quality's bitrate, and to the paced step if it ran from there. */
    private fun endProbe() {
        if (probeBitrate == null) return
        probeBitrate = null
        pacedFps?.let { relay?.setRate(it) }
        encoder?.let(::applyShare)
    }

    /**
     * Goes to [d]'s rung: the same frame at a lower or equal rate as the encoder's own is paced by the GL relay (no new
     * encoder); anything else starts a new encoder, as a quality change does. A rung the encoder refuses leaves the
     * running one as it was.
     */
    private fun move(req: StreamRequest, a: AutoQuality, d: AutoQuality.Decision.Move) {
        val from = a.rung(d.from)
        val to = a.rung(d.to)
        val enc = encoder ?: run {
            // Nothing to move (checked before the sample; kept for safety): « Auto » stays where the encoder is.
            a.revert(d.from)
            return
        }
        probeBitrate = null
        autoRung = to
        val cfg = encoderConfig(req)
        val r = relay
        val paced = r != null && cfg.width == enc.config.width && cfg.height == enc.config.height && cfg.fps <= enc.config.fps
        val how = if (paced) {
            r!!.setRate(cfg.fps)
            pacedFps = cfg.fps.takeIf { it < enc.config.fps }
            // The codec's rate control still budgets per frame at its configured rate: the bitrate is scaled so that
            // each paced frame gets what the rung's own encoder would give it.
            ownBitrate = (cfg.bitrate.toLong() * enc.config.fps / cfg.fps.coerceAtLeast(1)).toInt()
                .coerceAtMost(maxOf(QualityPolicy.MIN_BITRATE, req.maxBitrate))
            applyShare(enc)
            "frame rate paced, encoder kept"
        } else {
            // A climb is « Auto »'s own try: the encoder refusing it says nothing of HEVC for the next casts.
            if (!startEncoder(recordHevcFailure = false)) {
                autoRung = from
                a.refused(d.to.index, d.from)
                pacedFps?.let { r?.setRate(it) }
                applyShare(enc)
                note("Auto: the phone's encoder refused $to (${cfg.width}×${cfg.height}@${cfg.fps}); stays at $from, $to not tried again in this cast")
                publishAuto(req)
                return
            }
            "new encoder"
        }
        val sent = encoder?.config ?: cfg
        val mbps = String.format(java.util.Locale.ROOT, "%.1f", (encoder?.let { effectiveBitrate(it, req) } ?: ownBitrate) / 1e6)
        note("Auto: $from → $to (${req.videoCodec.label} ${sent.width}×${sent.height}@${cfg.fps}, $mbps Mbit/s, $how): ${d.why}")
        publishAuto(req)
    }

    /** (Re)starts the encoder for the current request, size and quality: a new generation. */
    private fun startEncoder(recordHevcFailure: Boolean = true): Boolean {
        val req = request ?: return false
        val config = encoderConfig(req)
        _reach.value = reachFor(req)
        val old = encoder
        generation++
        val enc = VideoEncoder.create(
            config, bus, generation, screenW, screenH, onNote = ::note, codec = req.videoCodec, recordHevcFailure = recordHevcFailure,
        ) ?: run {
            Log.w(TAG, "no encoder for $config")
            return false
        }
        enc.onFailure = { control.post { if (!closed) end(CastError.CaptureFailed("encoder: $it")) } }
        // A new encoder (the quality or the screen changed) while idle encodes nothing either.
        if (idle) enc.suspend(true)
        encoder = enc
        ownBitrate = enc.config.bitrate
        probeBitrate = null
        // A new encoder runs at its own rate (GlRelay.setOutput).
        pacedFps = null
        // Congestion control's share holds for the new encoder's own bitrate.
        if (bitrateShare < 1.0) applyShare(enc)
        // Its key frame and the receiver's first reports are not « Auto »'s to read.
        auto?.onRestart(nowMs())
        publishAuto(req)
        if (relay == null && display == null) relay = GlRelay.create(screenW, screenH)?.also { r ->
            r.onReadback = { rgba, w, h, now -> onReadback(r, rgba, w, h, now) }
            r.onCropSettled = { bus.requestKeyFrame() }
            r.keyFrameRequester = { encoder?.requestKeyFrame() }
            r.steadyReadback = gallery != null
        }
        val r = relay
        if (r != null) {
            r.setOutput(enc.inputSurface, enc.config.width, enc.config.height, enc.config.content, enc.config.fps)
            if (display == null) display = createDisplay(screenW, screenH, r.inputSurface)
            // The card at the new frame size, at once: a restart while it shows (quality, rotation) keeps it.
            cardArt.keys.removeAll { it.second != enc.config.width || it.third != enc.config.height }
            // Also the first start, when a private app came in sight before the encoder (the cast still connecting).
            if (shownCard != null || privateCardOn || pauseCard != null) applyCard()
            // Ready before a private app comes: the card goes up without drawing it first.
            if (guardWanted()) control.post { art(TvCard.Private) }
        } else {
            // No GL: the display draws into the encoder itself, letterboxed by the system to the frame's size.
            val d = display
            if (d == null) {
                display = createDisplay(enc.config.width, enc.config.height, enc.inputSurface)
                // A private app already in sight (or a pause): nothing of it reaches the encoder.
                if (paused || privateCardOn) display?.surface = null
            } else {
                d.resize(enc.config.width, enc.config.height, dpi)
                d.surface = if (paused || privateCardOn) null else enc.inputSurface
            }
        }
        old?.close()
        if (display == null) return false
        updateGuard(focus?.granted() ?: com.allcast.capture.focus.UsageAccess.granted(context))
        pollStats()
        return true
    }

    private fun createDisplay(w: Int, h: Int, surface: Surface): VirtualDisplay? = runCatching {
        projection.createVirtualDisplay(
            "allcast", w, h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, control,
        ).also { displays?.registerDisplayListener(displayListener, control) }
    }.onFailure { Log.w(TAG, "virtual display", it) }.getOrNull()

    /** Whether the session page shows the preview, as the last readback saw it (the GL thread). */
    private var previewWatched = false

    private fun onReadback(relay: GlRelay, rgba: ByteArray, w: Int, h: Int, now: Long) {
        if (relay.cardOn) {
            // The TV shows the card: the screen read back is not what it shows (the preview is the card's), and a
            // private app's black (often FLAG_SECURE) is not « Protected content ».
            detector.reset()
            if (_protected.value) _protected.value = false
            return
        }
        val length = w * h * 4
        // The shared app out of sight may draw black: that is not protected content.
        val prot = if (_hidden.value) { detector.reset(); false } else detector.offer(rgba, now, length)
        if (prot != _protected.value) _protected.value = prot
        // Asked whatever « protected » says: seconds of black in a gallery's video keep its crop.
        val found = if (gallery != null && !paused) {
            val held = cropTracker.crop?.let { bars.barsHold(rgba, w, h, it) } ?: false
            cropTracker.offer(bars.detect(rgba, w, h), now, held, bars.still(rgba, w, h))
        } else null
        if (found == null && gallery == null) cropTracker.reset()
        applyCrop(relay, found)
        // A small picture (the readback's 240 px), made here on the GL thread, at most once a second and only while the
        // session page shows it (at once when it comes back): the page only draws a bitmap that is ready.
        val watched = _preview.subscriptionCount.value > 0
        val back = watched && !previewWatched
        previewWatched = watched
        if (watched && (previewThrottle.due(now) || back)) {
            _preview.value = runCatching { GlRelay.bitmap(rgba, w, h) }.getOrNull()
        }
    }

    /**
     * Single app: the shared app went out of sight ([hidden]) or came back (the capture's thread). The controller holds
     * it as a pause (PauseReason.Hidden); its black is not taken for protected content meanwhile.
     */
    private fun setHidden(hidden: Boolean) {
        if (closed || hidden == _hidden.value) return
        _hidden.value = hidden
        if (hidden) relay?.post {
            detector.reset()
            if (_protected.value) _protected.value = false
        }
    }

    /**
     * Shows [target] of the screen on the TV (null: all of it) (the GL thread). The journal keeps room for the session's
     * steps: only a gallery visit's first crop gets a line, the others are counted into the « Gallery left » line.
     */
    private fun applyCrop(relay: GlRelay, target: NormRect?) {
        if (target == crop) return
        crop = target
        relay.setCrop(target)
        if (target != null && cropsThisVisit.incrementAndGet() == 1) {
            note("Photo fullscreen on: ${target.describe(screenW, screenH)}")
        }
    }

    /** « Photos en plein écran sur la TV » turned on or off (the capture's thread). */
    private fun setPhotoMode(on: Boolean) {
        if (closed || on == photoMode) return
        photoMode = on
        control.removeCallbacks(focusTick)
        control.post(focusTick)
    }

    /** The private apps changed in Settings (the capture's thread): the running cast takes them at once. */
    private fun setPrivateSet(set: Set<String>) {
        if (closed || set == privateSet) return
        privateSet = set
        control.removeCallbacks(focusTick)
        control.post(focusTick)
        if (guardWanted() && relay != null) control.post { art(TvCard.Private) }
    }

    /** Private apps are watched: a whole-screen cast with at least one chosen. */
    private fun guardWanted(): Boolean = source == ScreenSource.WholeScreen && privateSet.isNotEmpty()

    private fun updateGuard(granted: Boolean) {
        val g = when {
            !guardWanted() -> PrivateGuard.Off
            !granted -> PrivateGuard.NoAccess
            encoder != null && relay == null -> PrivateGuard.NoCard
            else -> PrivateGuard.Watching
        }
        if (g != _privateGuard.value) _privateGuard.value = g
    }

    /**
     * The private app in sight, from [PrivateWatch] (the capture's thread): named at once for the phone ([privateApp]),
     * hidden on the TV at once and shown again [PRIVATE_RELEASE_MS] after it left. [eventAt]: when its activity came
     * in sight (ms since the epoch), for the journal's delay. The journal never names it.
     */
    private fun setPrivate(state: PrivateWatch.State, eventAt: Long?) {
        val label = state.inFront?.let(::label)
        if (_privateApp.value != label) _privateApp.value = label
        if (state.cardOn == privateCardOn) return
        privateCardOn = state.cardOn
        val r = relay
        if (state.cardOn) {
            if (r != null) {
                applyCard()
                r.post {
                    cropTracker.reset()
                    applyCrop(r, null)
                }
            } else {
                display?.surface = null
            }
            val delay = eventAt?.let { System.currentTimeMillis() - it }
            val after = when {
                delay == null -> ""
                delay > PRIVATE_LATE_MS -> " (already in sight when the watch started)"
                else -> " %.2f s after its activity came in sight".format(java.util.Locale.ROOT, delay / 1000.0)
            }
            note(if (r != null) "Private: a private app is in front (whole screen); card on the TV$after"
                else "Private: a private app is in front (whole screen); no card on this phone, the TV keeps the last picture$after")
        } else {
            if (r != null) applyCard() else if (!paused) display?.surface = encoder?.inputSurface
            if (r == null && !paused) encoder?.requestKeyFrame()
            note("Private: no private app in front any more; screen back after $PRIVATE_RELEASE_MS ms")
        }
        audio?.silenced = paused || privateCardOn
        updateMute()
        _privateHidden.value = privateCardOn
    }

    /** An app's name as the phone shows it (for the session page and the notification, never the TV). */
    private fun label(pkg: String): String = labels.getOrPut(pkg) {
        runCatching {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
    }

    /** [card] drawn for the encoder's frame (cached), or null without an encoder. */
    private fun art(card: TvCard): Bitmap? {
        val enc = encoder ?: return null
        val key = Triple(card, enc.config.width, enc.config.height)
        cardArt[key]?.let { return it }
        return runCatching { TvCardArt.render(context, card, enc.config.width, enc.config.height) }
            .onFailure { Log.w(TAG, "TV card", it) }.getOrNull()?.also { cardArt[key] = it }
    }

    /**
     * Puts the card that should show now on the relay (the capture's thread): the Private card while a private app is in
     * sight, else the pause's card, else the screen. Returns the card's presentation time (ns), 0 for the screen, -1
     * when none could be drawn (no relay, no encoder).
     */
    private fun applyCard(): Long {
        val r = relay ?: return -1L
        val want = if (privateCardOn) TvCard.Private else pauseCard
        if (want == null) {
            if (shownCard != null) {
                shownCard = null
                r.showCard(null)
                encoder?.requestKeyFrame()
            }
            return 0L
        }
        val bmp = art(want) ?: return -1L
        shownCard = want
        // The card's picture is the key frame: the relay asks for it right before that picture goes.
        val ns = r.showCard(bmp)
        // What the TV shows, for the session page.
        val pw = PREVIEW_CARD_WIDTH
        _preview.value = runCatching { bmp.scale(pw, maxOf(1, pw * bmp.height / bmp.width)) }.getOrNull()
        return ns
    }

    override suspend fun showCard(card: TvCard?): Long? {
        val ns = onControl(fallback = -1L) {
            if (closed) return@onControl -1L
            pauseCard = card
            applyCard()
        }
        if (card == null || ns <= 0 || idle) return null
        val pictures = relay?.cardPictures ?: return null
        // Its key frame, encoded: one of the card's own pictures, never a repeat of the screen's last picture stamped
        // after it (the encoder may have taken the request there). Asked again (the card drawn again as a key frame)
        // until it comes.
        // The key frames turned down, for the log (an encoder that re-times its pictures shows here).
        val turnedDown = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val accept = { pts: Long -> pictures.contains(pts).also { if (!it && turnedDown.size < 8) turnedDown += pts } }
        var left = CARD_KEY_TIMEOUT_MS
        while (left > 0) {
            val step = minOf(left, CARD_KEY_RETRY_MS)
            bus.awaitKeyFrame(ns / 1000, step, accept)?.let { return it }
            left -= step
            if (left > 0) onControl(Unit) {
                if (!closed && relay?.cardOn == true) {
                    Log.i(TAG, "TV card: no key frame of the card yet (drawn at ${ns / 1000} µs, key frames turned down: $turnedDown), drawn again as one")
                    relay?.redrawCard()
                }
            }
        }
        Log.i(TAG, "TV card: no key frame of the card in $CARD_KEY_TIMEOUT_MS ms (drawn at ${ns / 1000} µs, key frames turned down: $turnedDown)")
        return null
    }

    /** The gallery in front changed (the capture's thread): the readbacks follow; without one, the crop goes. */
    private fun setGallery(pkg: String?) {
        if (pkg == gallery) return
        val before = gallery
        gallery = pkg
        if (pkg != null) {
            cropsThisVisit.set(0)
            note("Gallery in front: $pkg")
        } else {
            val n = cropsThisVisit.getAndSet(0)
            // A gallery made private meanwhile is not named.
            val name = before?.takeUnless { guardWanted() && it in privateSet } ?: "a private app"
            note("Gallery left: $name" + if (n > 0) " (photo fullscreen $n ${if (n == 1) "time" else "times"})" else "")
        }
        val r = relay ?: return
        r.steadyReadback = pkg != null
        if (pkg == null) r.post {
            cropTracker.reset()
            applyCrop(r, null)
        }
    }

    private fun note(line: String) {
        Log.i(TAG, line)
        _notes.trySend(line)
    }

    /**
     * Whether the phone should be quiet now (the capture's thread): its sound captured and carried to the TV. The
     * phone is muted only once the capture hears real sound ([PhoneMute]).
     */
    private fun updateMute() {
        if (closed) return
        val carried = bus.audioConsumers.value > 0 && audio != null
        _soundCarried.value = carried && sound && hasAudioPermission()
        val why = when {
            !sound -> "« Sound on the TV » off"
            !hasAudioPermission() -> "RECORD_AUDIO not granted"
            audio == null || !recordOpen -> "the sound is not captured"
            !carried -> "no protocol carries the sound"
            paused -> "cast paused"
            privateCardOn -> "private app in front"
            else -> null
        }
        phoneMute.update(why == null, why ?: "")
    }

    /** The screen turned (or the shared app resized): the display follows; a native canvas restarts the encoder. */
    private fun resize(w: Int, h: Int) {
        if (closed || w <= 0 || h <= 0) return
        screenW = w; screenH = h
        val req = request ?: return
        val r = relay
        val enc = encoder ?: return
        val config = encoderConfig(req)
        if (r != null) {
            display?.resize(w, h, dpi)
            if (config.width == enc.config.width && config.height == enc.config.height) {
                r.setInputSize(w, h, QualityPolicy.fit(w, h, enc.config.width, enc.config.height))
            } else {
                r.setInputSize(w, h, config.content)
                startEncoder()
            }
        } else if (config.width != enc.config.width || config.height != enc.config.height) {
            startEncoder()
        }
        enc.requestKeyFrame()
        // The crop was a part of the screen as it was (setInputSize dropped it): the search starts again.
        r?.post {
            cropTracker.reset()
            if (crop != null) { crop = null; note("Photo fullscreen off (screen resized)") }
        }
    }

    private var statsPolling = false

    private fun pollStats() {
        if (statsPolling) return
        statsPolling = true
        val tick = object : Runnable {
            override fun run() {
                if (closed) return
                encoder?.let { e -> _stats.value = e.stats().let { if (paused) it.copy(fps = 0, bitrate = null) else it } }
                phoneMute.tick()
                control.postDelayed(this, 1_000)
            }
        }
        control.post(tick)
    }

    override fun requestKeyFrame() = bus.requestKeyFrame(force = true)

    /** Congestion control's share of the quality's own bitrate (1: all of it). The capture's thread. */
    private var bitrateShare = 1.0

    override fun setBitrateShare(share: Double) {
        control.post {
            bitrateShare = share.coerceIn(0.0, 1.0)
            encoder?.let(::applyShare)
        }
    }

    private fun applyShare(enc: VideoEncoder) =
        enc.setBitrate(QualityPolicy.sharedBitrate(bitrateShare, ownBitrate.takeIf { it > 0 } ?: enc.config.bitrate, request?.maxBitrate))

    override fun setPaused(paused: Boolean) {
        control.post {
            this.paused = paused
            relay?.paused = paused
            if (relay == null) display?.surface = if (paused || privateCardOn) null else encoder?.inputSurface
            audio?.silenced = paused || privateCardOn
            updateMute()
            if (!paused) encoder?.requestKeyFrame()
        }
    }

    override fun setIdle(idle: Boolean) {
        control.post {
            if (closed || idle == this.idle) return@post
            this.idle = idle
            encoder?.suspend(idle)
            audio?.idle = idle
            Log.i(TAG, "encoder: ${if (idle) "suspended" else "running"}")
        }
    }

    override fun setSoundOnTv(on: Boolean) {
        control.post {
            sound = on
            audio?.setCapture(on && hasAudioPermission())
            note("sound capture: « Sound on the TV » turned ${if (on) "on" else "off"} during the cast" + if (on && !hasAudioPermission()) " (RECORD_AUDIO not granted)" else "")
            updateMute()
        }
    }

    override fun setQuality(quality: Quality) {
        control.post {
            if (quality == this.quality) return@post
            this.quality = quality
            request?.let(::setupAuto)
            if (request != null && !closed) startEncoder()
        }
    }

    override fun setHeatStep(step: Int) {
        control.post {
            if (step == heat) return@post
            heat = step
            Log.i(TAG, "encoder: heat step $step")
            auto?.let { a ->
                a.onHeat(step, nowMs())
                if (step > 0) note("Auto: no climb while the phone is hot (heat step $step); at ${a.rung()}")
            }
            // The same path as a Qualité change: a new encoder, a new generation.
            if (request != null && !closed) startEncoder()
        }
    }

    private fun end(error: CastError) {
        if (_ended.value == null) _ended.value = error
        close()
    }

    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        // At once, not after the encoder's release: a capture that replaces this one may hold the volume already
        // (the keeper counts its holders, so this only gives it back when no other capture keeps it).
        phoneMute.close(if (_ended.value != null) "capture ended" else "cast ended")
        val work = Runnable {
            runCatching { displays?.unregisterDisplayListener(displayListener) }
            runCatching { display?.release() }
            display = null
            audio?.close()
            audio = null
            encoder?.close()
            encoder = null
            relay?.close()
            relay = null
            runCatching { projection.unregisterCallback(projectionCallback) }
            runCatching { projection.stop() }
            bus.close()
            if (_ended.value == null) _ended.value = CastError.CaptureFailed("closed")
            thread.quitSafely()
        }
        // Off the caller's thread (the main one, from the service): the encoder's and the relay's release can block.
        if (Looper.myLooper() == thread.looper) work.run() else if (!control.post(work)) work.run()
    }

    private companion object {
        const val TAG = "AllcastCapture"
        const val FORMAT_TIMEOUT_MS = 5_000L
        const val PREVIEW_INTERVAL_MS = 1_000L
        const val FOCUS_INTERVAL_MS = 500L
        /** The apps in sight are read this often while private apps are watched: as little as possible reaches the TV. */
        const val PRIVATE_POLL_MS = 100L
        /** The Private card stays this long after the private app left (the phone's texts drop its name first). */
        const val PRIVATE_RELEASE_MS = 500L
        /** A delay longer than this: the private app was already in sight when the watch started. */
        const val PRIVATE_LATE_MS = 10_000L
        /** How long [showCard] waits for the card's key frame, and how often it asks again meanwhile. */
        const val CARD_KEY_TIMEOUT_MS = 1_000L
        const val CARD_KEY_RETRY_MS = 350L
        /** The card's copy for the session page's preview (16:9: 480 × 270). */
        const val PREVIEW_CARD_WIDTH = 480
        const val SOUND_START_GAP_NS = 1_000_000_000L
    }
}
