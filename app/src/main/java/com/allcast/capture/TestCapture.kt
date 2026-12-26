package com.allcast.capture

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import com.allcast.capture.media.MediaSound
import com.allcast.cast.CaptureStats
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.LinkHealth
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.cast.TestPlan
import com.allcast.cast.TestReading
import com.allcast.cast.TestRemote
import com.allcast.cast.VideoMode
import com.allcast.data.Quality
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The capture of « Tester ma TV » (docs/cast-core.md §7): the sibling of ScreenCapture and MediaCapture whose picture is
 * Allcast's own ([TestPicture]), with silence for its sound. No MediaProjection, nothing of the phone, no file read. The
 * picture goes the way a cast's does: drawn into the GL relay's input at the screen's pace, paced there, encoded by
 * [VideoEncoder], published on the bus. What it adds is [test]: the encoder's rung is the test's to choose, and what the
 * protocol reports of the link is kept to be read.
 *
 * It offers and asks exactly what « Auto » would for this TV ([QualityPolicy.autoLadder]), from its lightest rung. No
 * failure of its HEVC encoder counts for the casts after it.
 */
internal class TestCapture(
    context: Context,
    private val quality: Quality,
    maxLines: Int,
) : RunningCapture {
    override val bus = FrameBus()
    private val thread = HandlerThread("allcast-test").apply { start() }
    private val control = Handler(thread.looper)
    private val drawing = HandlerThread("allcast-test-picture").apply { start() }
    private val pen = Handler(drawing.looper)
    /** Made on its own thread, at the first picture: its tiles take a moment, and the service starts on the main one. */
    private val picture by lazy { TestPicture(context, WIDTH, HEIGHT) }

    /** As a cast of the screen: never more lines than the phone's screen has, past 1080. */
    private val maxLines = runCatching { context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds }.getOrNull()
        ?.let { minOf(maxLines, QualityPolicy.usefulLines(it.width(), it.height())) } ?: maxLines

    override val preview: StateFlow<Bitmap?> = MutableStateFlow(null)
    override val protectedContent: StateFlow<Boolean> = MutableStateFlow(false)
    private val _ended = MutableStateFlow<CastError?>(null)
    override val ended: StateFlow<CastError?> = _ended.asStateFlow()
    private val _stats = MutableStateFlow(CaptureStats())
    override val stats: StateFlow<CaptureStats> = _stats.asStateFlow()
    private val _notes = Channel<String>(32, BufferOverflow.DROP_OLDEST)
    override val notes: Flow<String> = _notes.receiveAsFlow()

    override var onSoundStart: (() -> Unit)? = null
    override fun onTvVolumeKey() = Unit

    // The control thread's.
    private var relay: GlRelay? = null
    @Volatile private var encoder: VideoEncoder? = null
    private var sound: MediaSound? = null
    private var request: StreamRequest? = null
    private var generation = 0
    @Volatile private var plan: TestPlan? = null
    @Volatile private var rung: QualityPolicy.Rung? = null
    @Volatile private var share = 1.0
    @Volatile private var closed = false

    // What the protocol reports (its threads).
    private val healthLock = Any()
    private var health: LinkHealth? = null
    private var healths = 0

    override val test: TestRemote = object : TestRemote {
        override val plan: TestPlan? get() = this@TestCapture.plan
        override suspend fun step(rung: QualityPolicy.Rung): Boolean = onControl(false) { !closed && startEncoder(rung) }
        override fun read(): TestReading {
            val stats = encoder?.stats() ?: CaptureStats()
            _stats.value = stats
            return synchronized(healthLock) { TestReading(health, healths, share, stats, rung) }
        }
    }

    init {
        bus.keyFrameRequester = { encoder?.requestKeyFrame() }
    }

    override val ceiling: VideoMode
        get() = QualityPolicy.ceiling(SOURCE_WIDTH, SOURCE_HEIGHT, maxLines, VideoEncoder.caps, withMax = quality == Quality.Max)

    override val hevcCeiling: VideoMode?
        get() = VideoEncoder.hevcCaps?.let { QualityPolicy.ceiling(SOURCE_WIDTH, SOURCE_HEIGHT, maxLines, it, withMax = quality == Quality.Max) }

    override val hevcNote: String get() = VideoEncoder.hevcNote

    override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
        val gen = onControl(CLOSED) {
            if (closed || _ended.value != null) return@onControl CLOSED
            val r = relay ?: GlRelay.create(WIDTH, HEIGHT)?.also { it.guardStamps = true } ?: return@onControl NO_RELAY
            relay = r
            val caps = VideoEncoder.capsFor(request.videoCodec)
            val ladder =
                if (request.adaptive) QualityPolicy.autoLadder(SOURCE_WIDTH, SOURCE_HEIGHT, request, maxLines, caps)
                // « Auto »'s fixed rung, as on that path.
                else QualityPolicy.config(SOURCE_WIDTH, SOURCE_HEIGHT, request, Quality.Auto, maxLines, caps).let { listOf(QualityPolicy.Rung(it.lines, it.fps)) }
            this.request = request
            plan = TestPlan(ladder, request.adaptive, VideoMode(request.maxWidth, request.maxHeight, request.maxFps), maxLines)
            if (!startEncoder(rung?.takeIf { it in ladder } ?: ladder.first())) return@onControl NO_ENCODER
            startSound(request)
            pen.removeCallbacks(tick)
            pen.post(tick)
            generation
        }
        return when (gen) {
            CLOSED -> CastResult.Err(_ended.value ?: CastError.CaptureFailed("closed"))
            NO_RELAY -> CastResult.Err(CastError.CaptureFailed("no GL relay"))
            NO_ENCODER -> CastResult.Err(CastError.CaptureFailed("no encoder"))
            else -> awaitStreamFormat(bus.video, bus.audio, ended, gen, request.audio != null, FORMAT_TIMEOUT_MS)
        }
    }

    /** The control thread: a new encoder at [rung]; false when the phone refuses it (the running one stays). */
    private fun startEncoder(rung: QualityPolicy.Rung): Boolean {
        val req = request ?: return false
        val r = relay ?: return false
        val config = QualityPolicy.config(SOURCE_WIDTH, SOURCE_HEIGHT, req, Quality.Auto, maxLines, VideoEncoder.capsFor(req.videoCodec), autoRung = rung)
        val old = encoder
        val next = ++generation
        // This size or none: a smaller one than asked would be measured under the wrong name.
        val enc = VideoEncoder.create(
            config, bus, next, SOURCE_WIDTH, SOURCE_HEIGHT, onNote = ::note, codec = req.videoCodec,
            recordHevcFailure = false, smallerSizes = false,
        ) ?: return false
        enc.failureCounts = { false }
        enc.onFailure = { e -> control.post { if (!closed && encoder === enc) end(CastError.CaptureFailed("encoder: ${e.javaClass.simpleName}")) } }
        encoder = enc
        this.rung = rung
        applyShare(enc)
        old?.retired = true
        r.setOutput(enc.inputSurface, config.width, config.height, QualityPolicy.fit(WIDTH, HEIGHT, config.width, config.height), config.fps)
        old?.close()
        return true
    }

    private fun startSound(req: StreamRequest) {
        sound?.close()
        sound = null
        bus.setAudioFormat(null)
        val codec = req.audio ?: return
        // Silence: the receivers use the sound as their clock, and the test is about the picture.
        sound = MediaSound(bus, codec, req.audioSampleRate, req.audioChannels).also { it.on = false; it.start() }
    }

    private fun applyShare(enc: VideoEncoder) {
        val want = QualityPolicy.sharedBitrate(share, enc.config.bitrate, request?.maxBitrate)
        if (want != enc.bitrate) enc.setBitrate(want)
    }

    /** The picture, at 60 a second as a phone's screen gives them: the relay paces it to the rung, as in a cast. */
    private val tick = object : Runnable {
        private var from = 0L
        private var next = 0L

        override fun run() {
            if (closed) return
            val now = System.nanoTime()
            if (from == 0L) { from = now; next = now }
            relay?.let { r ->
                runCatching {
                    val canvas = r.inputSurface.lockHardwareCanvas()
                    try { picture.draw(canvas, (now - from) / 1_000_000) } finally { r.inputSurface.unlockCanvasAndPost(canvas) }
                }.onFailure { if (!closed) Log.w(TAG, "test picture", it) }
            }
            next += PICTURE_NS
            val left = next - System.nanoTime()
            // Late (a slow phone): from now on, not one picture after another to catch up. The encoder's rate tells it.
            if (left < 0) next = System.nanoTime()
            pen.postDelayed(this, (left / 1_000_000).coerceAtLeast(0))
        }
    }

    override fun requestKeyFrame() = bus.requestKeyFrame(force = true)

    override fun setBitrateShare(share: Double) {
        this.share = share.coerceIn(0.0, 1.0)
        control.post { if (!closed) encoder?.let(::applyShare) }
    }

    override fun reportLinkHealth(health: LinkHealth) = synchronized(healthLock) {
        this.health = health
        healths++
        Unit
    }

    // A test is never paused, and its quality and heat are the test's own affair: it ends instead.
    override fun setPaused(paused: Boolean) = Unit
    override fun setSoundOnTv(on: Boolean) = Unit
    override fun setQuality(quality: Quality) = Unit

    private fun note(line: String) {
        Log.i(TAG, line)
        _notes.trySend(line)
    }

    /** Runs [block] on the control thread and returns its result, or [fallback] once that thread quit (closed). */
    private suspend fun <T> onControl(fallback: T, block: () -> T): T = suspendCancellableCoroutine { cont ->
        if (!control.post { cont.resumeWith(runCatching(block)) }) cont.resume(fallback)
    }

    private fun end(error: CastError) {
        if (_ended.value == null) _ended.value = error
        close()
    }

    override fun close() {
        if (closed) return
        closed = true
        // The picture's thread first: it draws into the relay's surface.
        pen.removeCallbacks(tick)
        drawing.quitSafely()
        val work = Runnable {
            runCatching { drawing.join(500) }
            sound?.close()
            sound = null
            encoder?.close()
            encoder = null
            relay?.close()
            relay = null
            bus.close()
            if (_ended.value == null) _ended.value = CastError.CaptureFailed("closed")
            thread.quitSafely()
        }
        if (Looper.myLooper() == thread.looper) work.run() else if (!control.post(work)) work.run()
    }

    private companion object {
        const val TAG = "AllcastTest"
        /** What stands for the screen's size (as MediaCapture's): a landscape 4K one, so that the rung alone sets the frame. */
        const val SOURCE_WIDTH = 3840
        const val SOURCE_HEIGHT = 2160
        /** The picture as drawn. Larger frames enlarge it: its bitrate is the same, and the phone spends no more on drawing it. */
        const val WIDTH = 1920
        const val HEIGHT = 1080
        const val PICTURE_NS = 1_000_000_000L / 60
        const val FORMAT_TIMEOUT_MS = 5_000L
        const val CLOSED = -1
        const val NO_ENCODER = -2
        const val NO_RELAY = -3
    }
}
