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
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.data.Quality
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.io.Closeable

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
 */
class ScreenCapture(
    private val context: Context,
    private val projection: MediaProjection,
    soundOnTv: Boolean,
    private var quality: Quality,
    private val maxLines: Int,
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

    private var display: VirtualDisplay? = null
    private var relay: GlRelay? = null
    @Volatile private var encoder: VideoEncoder? = null
    private var audio: AudioCapture? = null
    private var request: StreamRequest? = null
    private var generation = 0
    private var screenW = 0
    private var screenH = 0
    private var dpi = 0
    @Volatile private var paused = false
    private var sound = soundOnTv
    private val silencer = PhoneSilencer(context)
    private val detector = BlackFrameDetector()
    private val previewThrottle = PreviewThrottle(PREVIEW_INTERVAL_MS)
    @Volatile private var closed = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            control.post { end(CastError.CaptureFailed("projection stopped")) }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            // Single app: the shared app's window changed size.
            control.post { resize(width, height) }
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
            if (soundOnTv) silencer.mute()
        } catch (t: Throwable) {
            // A failed start (a projection already stopped…) leaves no thread behind.
            thread.quitSafely()
            throw t
        }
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
            if (!same && !startEncoder()) return@onControl -2
            if (request.audio != null && audio == null) {
                audio = AudioCapture(projection, bus, request.audio, request.audioSampleRate, request.audioChannels).also {
                    it.silenced = paused
                    it.start(sound && hasAudioPermission())
                }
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
        val config = QualityPolicy.config(screenW, screenH, req, quality, maxLines)
        val old = encoder
        generation++
        val enc = VideoEncoder.create(config, bus, generation, screenW, screenH) ?: run {
            Log.w(TAG, "no encoder for $config")
            return false
        }
        enc.onFailure = { control.post { if (!closed) end(CastError.CaptureFailed("encoder: $it")) } }
        encoder = enc
        if (relay == null && display == null) relay = GlRelay.create(screenW, screenH)?.also { r ->
            r.onReadback = { rgba, w, h, now -> onReadback(rgba, w, h, now) }
        }
        val r = relay
        if (r != null) {
            r.setOutput(enc.inputSurface, enc.config.width, enc.config.height, enc.config.content)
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

    private fun onReadback(rgba: ByteArray, w: Int, h: Int, now: Long) {
        val prot = detector.offer(rgba, now)
        if (prot != _protected.value) _protected.value = prot
        // A small picture (the readback's 240 px), made here on the GL thread, at most once a second: the page only
        // draws a bitmap that is ready.
        if (previewThrottle.due(now)) {
            _preview.value = runCatching { GlRelay.bitmap(rgba, w, h) }.getOrNull()
        }
    }

    /** The screen turned (or the shared app resized): the display follows; a native canvas restarts the encoder. */
    private fun resize(w: Int, h: Int) {
        if (closed || w <= 0 || h <= 0) return
        screenW = w; screenH = h
        val req = request ?: return
        val r = relay
        val enc = encoder ?: return
        val config = QualityPolicy.config(w, h, req, quality, maxLines)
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
    }

    private var statsPolling = false

    private fun pollStats() {
        if (statsPolling) return
        statsPolling = true
        val tick = object : Runnable {
            override fun run() {
                if (closed) return
                encoder?.let { _stats.value = if (paused) it.stats.copy(fps = 0, bitrate = null) else it.stats }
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
            if (!paused) encoder?.requestKeyFrame()
        }
    }

    override fun setSoundOnTv(on: Boolean) {
        control.post {
            sound = on
            audio?.setCapture(on && hasAudioPermission())
            if (on) silencer.mute() else silencer.restore()
        }
    }

    override fun setQuality(quality: Quality) {
        control.post {
            if (quality == this.quality) return@post
            this.quality = quality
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
            silencer.restore()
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
    }
}
