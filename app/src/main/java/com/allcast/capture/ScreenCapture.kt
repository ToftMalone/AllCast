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
import com.allcast.cast.CaptureHandle
import com.allcast.cast.CaptureStats
import com.allcast.cast.VideoMode
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.StreamFormat
import com.allcast.capture.focus.GalleryFocus
import com.allcast.cast.StreamRequest
import com.allcast.data.Quality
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
 */
class ScreenCapture(
    private val context: Context,
    private val projection: MediaProjection,
    soundOnTv: Boolean,
    private var quality: Quality,
    private val maxLines: Int,
    photoSetting: Flow<Boolean> = flowOf(false),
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
    private val _hidden = MutableStateFlow(false)
    override val contentHidden: StateFlow<Boolean> = _hidden.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var display: VirtualDisplay? = null
    private var relay: GlRelay? = null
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
            if (closed || !photoMode) return
            val f = focus ?: GalleryFocus.of(context).also { focus = it }
            setGallery(f?.galleryInFront())
            control.postDelayed(this, FOCUS_INTERVAL_MS)
        }
    }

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
            bus.keyFrameRequester = { encoder?.requestKeyFrame() }
            scope.launch {
                // A protocol starts or stops carrying the sound: the phone's mute follows.
                bus.audioConsumers.collect { control.post { updateMute() } }
            }
            scope.launch {
                photoSetting.distinctUntilChanged().collect { on -> control.post { setPhotoMode(on) } }
            }
        } catch (t: Throwable) {
            scope.cancel()
            // A failed start (a projection already stopped…) leaves no thread behind.
            thread.quitSafely()
            throw t
        }
    }

    // Read once, at the start: the screen's lines do not change with its rotation (the long side counts).
    override val ceiling: VideoMode = QualityPolicy.ceiling(screenW, screenH, maxLines, VideoEncoder.caps)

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
                    it.silenced = paused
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

    /** (Re)starts the encoder for the current request, size and quality: a new generation. */
    private fun startEncoder(): Boolean {
        val req = request ?: return false
        val config = QualityPolicy.config(screenW, screenH, req, quality, maxLines, VideoEncoder.caps, heat)
        val old = encoder
        generation++
        val enc = VideoEncoder.create(config, bus, generation, screenW, screenH) ?: run {
            Log.w(TAG, "no encoder for $config")
            return false
        }
        enc.onFailure = { control.post { if (!closed) end(CastError.CaptureFailed("encoder: $it")) } }
        // A new encoder (the quality or the screen changed) while idle encodes nothing either.
        if (idle) enc.suspend(true)
        encoder = enc
        if (relay == null && display == null) relay = GlRelay.create(screenW, screenH)?.also { r ->
            r.onReadback = { rgba, w, h, now -> onReadback(r, rgba, w, h, now) }
            r.onCropSettled = { bus.requestKeyFrame() }
            r.steadyReadback = gallery != null
        }
        val r = relay
        if (r != null) {
            r.setOutput(enc.inputSurface, enc.config.width, enc.config.height, enc.config.content, enc.config.fps)
            if (display == null) display = createDisplay(screenW, screenH, r.inputSurface)
        } else {
            // No GL: the display draws into the encoder itself, letterboxed by the system to the frame's size.
            val d = display
            if (d == null) display = createDisplay(enc.config.width, enc.config.height, enc.inputSurface)
            else {
                d.resize(enc.config.width, enc.config.height, dpi)
                d.surface = if (paused) null else enc.inputSurface
            }
        }
        old?.close()
        if (display == null) return false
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
        val length = w * h * 4
        // The shared app out of sight may draw black: that is not protected content.
        val prot = if (_hidden.value) { detector.reset(); false } else detector.offer(rgba, now, length)
        if (prot != _protected.value) _protected.value = prot
        val found = if (gallery != null && !paused && !prot) {
            val held = cropTracker.crop?.let { bars.barsHold(rgba, w, h, it) } ?: false
            cropTracker.offer(bars.detect(rgba, w, h), now, held)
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
        if (on) control.post(focusTick) else setGallery(null)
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
            note("Gallery left: $before" + if (n > 0) " (photo fullscreen $n ${if (n == 1) "time" else "times"})" else "")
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
        val config = QualityPolicy.config(w, h, req, quality, maxLines, VideoEncoder.caps, heat)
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

    override fun setBitrate(bitsPerSecond: Int) {
        val max = request?.maxBitrate ?: bitsPerSecond
        encoder?.setBitrate(bitsPerSecond.coerceIn(QualityPolicy.MIN_BITRATE, max))
    }

    override fun setPaused(paused: Boolean) {
        control.post {
            this.paused = paused
            relay?.paused = paused
            if (relay == null) display?.surface = if (paused) null else encoder?.inputSurface
            audio?.silenced = paused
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
            if (request != null && !closed) startEncoder()
        }
    }

    override fun setHeatStep(step: Int) {
        control.post {
            if (step == heat) return@post
            heat = step
            Log.i(TAG, "encoder: heat step $step")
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
        const val SOUND_START_GAP_NS = 1_000_000_000L
    }
}
