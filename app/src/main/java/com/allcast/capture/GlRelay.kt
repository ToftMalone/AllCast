package com.allcast.capture

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.allcast.model.FrameArea
import com.allcast.model.PhotoScene
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sits between the VirtualDisplay and the video encoder, on its own GL thread:
 * - the display renders into [inputSurface] (a SurfaceTexture); each new frame is taken at once (updateTexImage, so
 *   the display never waits), and drawn into the encoder's surface at the content rectangle of the frame (black around
 *   it: the pillar boxes of a portrait phone on a landscape canvas), with the frame's own timestamp, at most at the
 *   encoder's rate ([setOutput]'s fps): a 120 Hz screen sending to a 30 fps stream is drawn 30 times a second, the
 *   frames that come on time drawn at once, one that comes too soon drawn a little after its turn if no newer one came
 *   by then (so the last picture always goes) ([FramePacer]);
 * - [paused]: frames are not drawn, so the encoder repeats the last one (the TV keeps the paused picture); resumed,
 *   the newest frame is drawn at once;
 * - once a second (four times with [steadyReadback]), a small copy is read back into one of two reused arrays: the
 *   session page's preview and the protected content detection ([BlackFrameDetector]); with [steadyReadback], also
 *   while the screen does not change (the gallery's photo detection needs to see a still photo);
 * - [setCrop]: only a part of the screen is drawn, as large as the frame allows (a gallery's photo, PhotoFrame.kt),
 *   with a short eased move from the full screen and back. The frame's size never changes: the encoder, its parameter
 *   sets and the receivers' decoders go on as they are, for Cast Streaming and AirPlay alike;
 * - [showCard]: a picture (the TV card, TvCardArt.kt) is drawn full frame instead of the screen, paused or not, at once
 *   and again every [CARD_REPEAT_MS] ([CARD_MOVE_MS] while it moves, [CardMotion], and for [SHARPEN_NS] after a new photo) for as long as
 *   it shows (a steady stream of the card: a receiver shows a frame only once later ones follow it), and on every key frame asked for ([redrawCard]); each card picture is stamped
 *   where the encoder takes it ([FramePacer.keptTs]), the key frame asked for right before the picture that must be
 *   one ([keyFrameRequester]), and its times kept ([cardPictures]) so that only the card's own key frame confirms it.
 *   The screen's frames are still taken (and read back) but not drawn meanwhile.
 *
 * An input that stands still (a still screen, a paused video) sends no picture: [inputKeyFrame] draws its last one again
 * as a key frame, and [steadyOutput] goes on drawing it (for the screen, on AirPlay's delayed stream only).
 *
 * For the photos and videos chosen in Allcast (capture/media/MediaCapture.kt), whose photos are cards and whose videos
 * come through [inputSurface]: [nextInput] (the first picture of a video takes the place of what is shown),
 * [guardStamps] and [averageShrink]. ScreenCapture uses none of them.
 * A photo may be drawn zoomed in, with a drawing and a pointer on it ([setPhotoScene], [PhotoLayer]).
 * [create] returns null when EGL is not available; the capture then feeds the encoder from the display directly.
 */
class GlRelay private constructor(
    private val thread: HandlerThread,
    private val handler: Handler,
) : Closeable {
    private lateinit var display: EGLDisplay
    private lateinit var context: EGLContext
    private lateinit var eglConfig: EGLConfig
    private var encoderSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    /** Draws the input's picture as it is; [averaging] has those that read several places of it for each pixel ([VideoShrink]). */
    private lateinit var plain: InputProgram
    private val averaging = arrayOfNulls<InputProgram>(VideoShrink.MOST + 1)
    private val footprint = FloatArray(4)
    private var texture = 0
    // The card: a GL_TEXTURE_2D drawn by its own program.
    private var cardProgram = 0
    private var cardTex = 0
    private var cAPos = 0
    private var cATex = 0
    private var cUTex = 0
    // A card that moves (CardScene): each of its pictures is a texture, drawn in its place by a program with an opacity.
    private var motion: CardMotion? = null
    /** Every texture made for it, and the one of each of its pictures. */
    private var motionTex = IntArray(0)
    private var spriteTex = IntArray(0)
    /** The presentation time of its first picture (ns), 0 before. */
    private var motionStart = 0L
    private var spriteProgram = 0
    private var sAPos = 0
    private var sATex = 0
    private var sUTex = 0
    private var sUAlpha = 0
    private val corners = FloatArray(8)
    private val cornerBuf = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private lateinit var surfaceTexture: SurfaceTexture
    lateinit var inputSurface: Surface
        private set
    private var frameWidth = 0
    private var frameHeight = 0
    private var screenWidth = 0
    private var screenHeight = 0
    private var content = ContentRect(0, 0, 0, 0)
    // The crop: drawn now ([cropFrom] → [cropTo], eased from [cropStart]); NormRect.FULL is the whole screen.
    private var cropFrom = NormRect.FULL
    private var cropTo = NormRect.FULL
    private var cropStart = 0L
    private val cropTex = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val cropCoords = FloatArray(8)
    private var frames = 0L
    /** At the encoder's rate at most: which frame is drawn, and when ([setOutput] sets its rate). */
    private val pacer = FramePacer()
    /** The newest frame's timestamp, and whether it has not been drawn yet (it came too soon after the last one). */
    private var newestTs = 0L
    private var pending = false
    private val matrix = FloatArray(16)
    private var readFbo = 0
    private var readTex = 0
    private var readW = 0
    private var readH = 0
    private var readBuf: ByteBuffer? = null
    // The readbacks, by turns into one of two arrays (made again when the read size changes).
    private val readArrays = arrayOfNulls<ByteArray>(2)
    private var readTurn = 0
    private var lastRead = 0L
    @Volatile private var closed = false

    /** Frames are not drawn (the TV keeps the last picture); set back to false, the newest frame is drawn at once. */
    @Volatile var paused = false
        set(value) {
            val resume = field && !value
            field = value
            if (resume) handler.post(drawResumed)
        }

    /** Draws the newest frame, which came too soon after the last one drawn and had no newer one after it, at its turn. */
    private val drawNewest = Runnable {
        if (closed || frames == 0L) return@Runnable
        runCatching { drawOutput(pacer.lateTs(newestTs)) }.onFailure { Log.w(TAG, "newest frame", it) }
    }

    /**
     * The pause or the card ended: the screen as it is now goes at once, even if it does not change (a still screen
     * sends none), as a key frame. Stamped where the encoder takes it ([FramePacer.keptTs]): stamped within a frame of
     * the card's last picture (a key frame's redraw, a tick), the codec would drop it and repeat the card until the
     * screen changes.
     */
    private val drawResumed = Runnable {
        if (closed || frames == 0L) return@Runnable
        runCatching { drawOutput(pacer.keptTs(System.nanoTime()), key = true) }.onFailure { Log.w(TAG, "resumed frame", it) }
    }

    /** A card is drawn instead of the screen ([showCard]). */
    @Volatile var cardOn = false
        private set

    /** The card stays when the picture waited for ([nextInput]) comes: a pause's card, not a photo. The GL thread. */
    private var cardStays = true

    /** The presentation times of the card's pictures drawn since it showed (ScreenCapture waits for its key frame). */
    val cardPictures = CardPictures()

    /**
     * Asks the encoder for a key frame; called on the GL thread right before the picture that must be one (the card's,
     * the screen's first one after the card or a pause, or [inputKeyFrame]'s).
     */
    @Volatile var keyFrameRequester: (() -> Unit)? = null

    /** Until when a new photo is drawn as often as a card that moves ([showCard]'s sharpens; ns, 0 for not). The GL thread. */
    private var sharpenUntil = 0L

    // What is done with the photo that shows ([setPhotoScene]): its part in sight, the drawing and the pointer.
    @Volatile private var photoScene: PhotoScene? = null
    /** The scene of the picture that [showCard] gives next, while [sceneWaits]: the one that shows keeps its own until then. */
    private var nextScene: PhotoScene? = null
    @Volatile private var sceneWaits = false
    /** The detail goes with the picture that shows, once the next one takes its place. The GL thread. */
    private var detailGoes = false
    private val photoLayer = PhotoLayer(::buildProgram)
    /** The photo refines for [SHARPEN_NS] after each change too ([showCard]'s sharpens). The GL thread. */
    private var sceneSharpens = false
    private val sceneDue = AtomicBoolean()

    /** GL could not draw a scene: the plain photo stays, and no other scene is drawn. Called on the GL thread. */
    @Volatile var onPhotoRefused: (() -> Unit)? = null

    /** Draws the photo's newest scene at its turn: many changes between two pictures make one. */
    private val sceneTick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val early = pacer.lastNs + pacer.intervalNs - FramePacer.SLACK_NS - now
            val shows = !closed && cardOn && !cardStays && !paused && !idle
            if (shows && early > 0) {
                handler.postDelayed(this, early / 1_000_000 + 1)
                return
            }
            sceneDue.set(false)
            if (!shows) return
            if (sceneSharpens) sharpenUntil = now + SHARPEN_NS
            runCatching { drawCard(now, key = false) }.onFailure { Log.w(TAG, "photo scene", it) }
            handler.removeCallbacks(cardTick)
            handler.postDelayed(cardTick, cardDelay())
        }
    }

    /**
     * Draws the photo that shows as [scene] says, at the encoder's rate at most while it changes; null: the plain photo.
     * Kept until the next call, whatever shows meanwhile. [now] false: from the next picture on ([showCard]), with it, so
     * that the photo that leaves is never seen whole for an instant, nor the new one with the zoom of the other. One thread.
     */
    internal fun setPhotoScene(scene: PhotoScene?, now: Boolean = true) {
        if (!now) {
            nextScene = scene
            sceneWaits = true
            return
        }
        sceneWaits = false
        photoScene = scene
        if (sceneDue.compareAndSet(false, true)) handler.post(sceneTick)
    }

    /** The next picture is here: what waited for it ([setPhotoScene], [setPhotoDetail]). The GL thread. */
    private fun takeScene() {
        if (sceneWaits) {
            photoScene = nextScene
            sceneWaits = false
        }
        if (!detailGoes) return
        detailGoes = false
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        photoLayer.setDetail(null, FrameArea.FULL)
    }

    /** [bitmap] in place of [area] of the photo's picture from now on, for a scene that zooms in; null: none. */
    internal fun setPhotoDetail(bitmap: Bitmap?, area: FrameArea) {
        post {
            detailGoes = bitmap == null && sceneWaits
            if (detailGoes) return@post
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            runCatching { photoLayer.setDetail(bitmap, area) }.onFailure { Log.w(TAG, "photo detail", it) }
            if (bitmap != null && sceneDue.compareAndSet(false, true)) sceneTick.run()
        }
    }

    /** Nothing is encoded: a card that moves is drawn no more often than a still one meanwhile. */
    @Volatile var idle = false

    /**
     * Draws the card again, a few times a second while it shows: the receiver keeps getting decodable pictures. More often
     * while it moves, at the encoder's rate at most.
     */
    private val cardTick = object : Runnable {
        override fun run() {
            if (closed || !cardOn) return
            runCatching { drawCard(System.nanoTime(), key = false) }.onFailure { Log.w(TAG, "card frame", it) }
            handler.removeCallbacks(this)
            handler.postDelayed(this, cardDelay())
        }
    }

    private fun cardDelay(): Long {
        val now = System.nanoTime()
        val m = motion
        val often = !idle && if (m == null) now < sharpenUntil else motionMs(m, now) < m.fromMs + m.runMs
        return if (often) maxOf(CARD_MOVE_MS, pacer.intervalNs / 1_000_000 + 1) else CARD_REPEAT_MS
    }

    /** Where [m] is at [ns]: it runs from its first picture, and stands still once its time is over. */
    private fun motionMs(m: CardMotion, ns: Long): Long =
        m.fromMs + if (motionStart == 0L) 0L else ((ns - motionStart) / 1_000_000).coerceIn(0, m.runMs)

    /** A new picture (a video's first) is waited for on the input. */
    private class NextInput(val width: Int, val height: Int, val onShown: () -> Unit)

    /** What [nextInput] waits for, null when nothing is. The GL thread. */
    private var armed: NextInput? = null

    /**
     * The input's last picture is drawn again every [CARD_REPEAT_MS] when no new one came for [STILL_NS]: a paused or
     * ended video, a seek, a video with few pictures, a still screen. The encoder always has a picture to code
     * (an HLS stream is cut on its key frames), as with a card. Does nothing while [paused] or a card shows.
     */
    @Volatile var steadyOutput = false
        set(value) {
            val start = value && !field
            field = value
            if (start) handler.post(outputTick)
        }

    /** The input's pictures come from a decoder that may not keep the times it is given: one more than half a second off is stamped now. */
    @Volatile var guardStamps = false

    /**
     * The input's picture may be far larger than drawn (a 4K video): each pixel is then the mean of all it covers, not of
     * the few source pixels at its middle ([VideoShrink]). The readback too: the session page's preview is 16 times smaller
     * than such a video, and costs nothing at its size. False for the screen, drawn as it is.
     */
    @Volatile var averageShrink = false

    private val outputTick = object : Runnable {
        override fun run() {
            if (closed || !steadyOutput) return
            if (inputStill()) runCatching { drawOutput(pacer.keptTs(System.nanoTime())) }.onFailure { Log.w(TAG, "steady frame", it) }
            // Turned off and on again before this one ran: one tick goes on, not two.
            handler.removeCallbacks(this)
            handler.postDelayed(this, CARD_REPEAT_MS)
        }
    }

    /** The input shows and no picture of it was drawn for [STILL_NS] (the GL thread). */
    private fun inputStill(): Boolean =
        !paused && !cardOn && frames > 0 && System.nanoTime() - pacer.lastNs >= STILL_NS

    /** Readbacks go on a few times a second even when the screen sends no new frame. */
    @Volatile var steadyReadback = false
        set(value) {
            val start = value && !field
            field = value
            if (start) handler.post(steadyTick)
        }

    private val steadyTick = object : Runnable {
        override fun run() {
            if (closed || !steadyReadback) return
            val now = SystemClock.elapsedRealtime()
            if (frames > 0 && now - lastRead >= STEADY_READ_MS && onReadback != null) {
                lastRead = now
                runCatching { readback(now) }.onFailure { Log.w(TAG, "steady readback", it) }
            }
            handler.postDelayed(this, STEADY_READ_MS)
        }
    }

    /** Draws the last frame again while the crop moves (the screen may send no frame meanwhile). */
    private val cropTick = object : Runnable {
        override fun run() {
            if (closed) return
            if (frames > 0) runCatching { drawOutput(System.nanoTime()) }.onFailure { Log.w(TAG, "crop frame", it) }
            // At the encoder's rate, not faster: the frames past it would be dropped.
            if (progress(SystemClock.elapsedRealtime()) < 1f) handler.postDelayed(this, maxOf(FRAME_MS, pacer.intervalNs / 1_000_000))
            else onCropSettled?.invoke(cropTo.takeIf { it != NormRect.FULL })
        }
    }

    /** Called once a crop's move ends (the GL thread). */
    var onCropSettled: ((NormRect?) -> Unit)? = null

    /** A readback: RGBA bytes, width, height, time (ms). Called on the GL thread. */
    var onReadback: ((ByteArray, Int, Int, Long) -> Unit)? = null

    /** A program that draws the input's picture, with its attribute and uniform locations, looked up once. */
    private class InputProgram(val id: Int) {
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        val aTex = GLES20.glGetAttribLocation(id, "aTex")
        val uTex = GLES20.glGetUniformLocation(id, "uTex")
        /** What a drawn pixel covers ([VideoShrink.footprint]); not in the plain one. */
        val uAcross = GLES20.glGetUniformLocation(id, "uAcross")
        val uUp = GLES20.glGetUniformLocation(id, "uUp")
    }

    private fun setup(screenWidth: Int, screenHeight: Int) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        eglConfig = configs[0]!!
        context = EGL14.eglCreateContext(display, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        pbuffer = EGL14.eglCreatePbufferSurface(display, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) { "eglMakeCurrent" }
        plain = InputProgram(buildProgram(VERTEX, FRAGMENT))
        cardProgram = buildProgram(VERTEX_2D, FRAGMENT_2D)
        cAPos = GLES20.glGetAttribLocation(cardProgram, "aPos")
        cATex = GLES20.glGetAttribLocation(cardProgram, "aTex")
        cUTex = GLES20.glGetUniformLocation(cardProgram, "sTex")
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texture = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        surfaceTexture = SurfaceTexture(texture)
        surfaceTexture.setDefaultBufferSize(screenWidth, screenHeight)
        surfaceTexture.setOnFrameAvailableListener({ onFrame() }, handler)
        inputSurface = Surface(surfaceTexture)
        this.screenWidth = screenWidth
        this.screenHeight = screenHeight
        setReadSize(screenWidth, screenHeight)
    }

    /** The readback keeps the screen's aspect, about 240 pixels on its long side. */
    private fun setReadSize(screenWidth: Int, screenHeight: Int) {
        val scale = READ_LONG_SIDE.toDouble() / maxOf(screenWidth, screenHeight)
        val w = maxOf(8, (screenWidth * scale).toInt())
        val h = maxOf(8, (screenHeight * scale).toInt())
        if (w == readW && h == readH) return
        if (readFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(readFbo), 0)
            GLES20.glDeleteTextures(1, intArrayOf(readTex), 0)
        }
        readW = w; readH = h
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        readTex = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, readTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glGenFramebuffers(1, ids, 0)
        readFbo = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, readFbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, readTex, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        readBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        readArrays.fill(null)
    }

    /**
     * Draws into [surface] (the encoder's input) from now on, as a [width] × [height] frame with the picture at [rect],
     * at most [fps] frames a second (the encoder's rate, a hot phone's lower one included). [redraws]: a card that shows
     * is drawn into it at once; false when the caller draws another picture next (a photo's own encoder must not start
     * with the photo before it).
     */
    fun setOutput(surface: Surface, width: Int, height: Int, rect: ContentRect, fps: Int, redraws: Boolean = true) = runOnGl {
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            EGL14.eglDestroySurface(display, encoderSurface)
        }
        encoderSurface = EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        frameWidth = width
        frameHeight = height
        content = rect
        pacer.intervalNs = 1_000_000_000L / fps.coerceIn(1, 240)
        // A new encoder while the card shows: it gets the card at once (ScreenCapture then gives it at the new size).
        if (redraws && cardOn) runCatching { drawCard(System.nanoTime(), key = true) }.onFailure { Log.w(TAG, "card on new output", it) }
    }

    /**
     * At most [fps] frames a second from now on, into the same encoder (adaptive « Auto »'s paced step: fewer frames
     * with no new encoder). Never above the encoder's own rate ([setOutput]).
     */
    fun setRate(fps: Int) = post { pacer.intervalNs = 1_000_000_000L / fps.coerceIn(1, 240) }

    /**
     * Draws [bitmap] full frame instead of the screen from now on, at once (as a key frame), paused or not, and returns
     * its presentation time (ns, the encoder's output time × 1000); -1 when there is no encoder surface (or the GL
     * thread did not answer). Null: the screen again (drawn at once unless [paused]); returns 0. [stays]: the picture
     * waited for by [nextInput] does not take its place (a pause's card); false for a photo. [moves]: how the card goes on
     * from [bitmap], its first picture; it stays still when null, or when this phone's GL cannot draw it.
     * [sharpens]: a still picture full of detail (a photo): drawn every [CARD_MOVE_MS] for [SHARPEN_NS], so that the bits
     * the encoder counts for each picture sharpen it at once, not over several seconds.
     */
    internal fun showCard(bitmap: Bitmap?, stays: Boolean = true, moves: CardMotion? = null, sharpens: Boolean = false): Long = runOnGlResult(-1L) {
        cardStays = stays
        sharpenUntil = 0L
        sceneSharpens = sharpens
        dropMotion()
        // Another picture: the times of the one before are not this one's.
        cardPictures.clear()
        runCatching { takeScene() }.onFailure { Log.w(TAG, "photo scene", it) }
        if (bitmap == null) {
            val was = cardOn
            cardOn = false
            handler.removeCallbacks(cardTick)
            if (was && !paused) handler.post(drawResumed)
            return@runOnGlResult 0L
        }
        if (cardTex == 0) {
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            cardTex = t[0]
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cardTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        if (moves != null) loadMotion(moves)
        cardOn = true
        if (pending) {
            pending = false
            handler.removeCallbacks(drawNewest)
        }
        handler.removeCallbacks(drawResumed)
        // Not again on a key frame asked for later: on a weak link each loss would bring another burst.
        if (sharpens) sharpenUntil = System.nanoTime() + SHARPEN_NS
        val pts = if (encoderSurface == EGL14.EGL_NO_SURFACE) -1L else drawCard(System.nanoTime(), key = true)
        handler.removeCallbacks(cardTick)
        handler.postDelayed(cardTick, cardDelay())
        pts
    }

    /** Makes [m]'s textures (and the program, the first time); on any failure the card stays the still picture it has. */
    private fun loadMotion(m: CardMotion) {
        try {
            // Errors of before are not this one's.
            repeat(8) { GLES20.glGetError() }
            if (spriteProgram == 0) {
                val p = buildProgram(VERTEX_2D, FRAGMENT_SPRITE)
                sAPos = GLES20.glGetAttribLocation(p, "aPos")
                sATex = GLES20.glGetAttribLocation(p, "aTex")
                sUTex = GLES20.glGetUniformLocation(p, "sTex")
                sUAlpha = GLES20.glGetUniformLocation(p, "uAlpha")
                spriteProgram = p
            }
            // A picture used twice is one texture.
            val pictures = m.scene.sprites.map { it.bitmap }
            val made = java.util.IdentityHashMap<Bitmap, Int>()
            for (b in pictures) if (b !in made) {
                val t = IntArray(1)
                GLES20.glGenTextures(1, t, 0)
                made[b] = t[0]
                motionTex += t[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
            }
            val error = GLES20.glGetError()
            check(error == GLES20.GL_NO_ERROR) { "GL error $error" }
            spriteTex = IntArray(pictures.size) { made.getValue(pictures[it]) }
            motion = m
        } catch (e: RuntimeException) {
            Log.w(TAG, "the card stays still", e)
            dropMotion()
        }
    }

    /** The card moves no more: its textures go, the still picture stays (the GL thread, a context current or not). */
    private fun dropMotion() {
        motion = null
        motionStart = 0L
        spriteTex = IntArray(0)
        if (motionTex.isEmpty()) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES20.glDeleteTextures(motionTex.size, motionTex, 0)
        motionTex = IntArray(0)
    }

    /** Draws [m] as it is at [ms] into the current surface; false when GL refused. */
    private fun drawMotion(m: CardMotion, ms: Long): Boolean {
        val bg = m.scene.background
        GLES20.glClearColor((bg shr 16 and 0xFF) / 255f, (bg shr 8 and 0xFF) / 255f, (bg and 0xFF) / 255f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(spriteProgram)
        // Android's bitmaps have their colours multiplied by their opacity already.
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(sUTex, 0)
        GLES20.glEnableVertexAttribArray(sATex)
        GLES20.glVertexAttribPointer(sATex, 2, GLES20.GL_FLOAT, false, 0, TEX_BITMAP)
        GLES20.glEnableVertexAttribArray(sAPos)
        m.scene.sprites.forEachIndexed { i, s ->
            val pose = s.pose(ms)
            if (pose.alpha <= 0f) return@forEachIndexed
            CardMoves.corners(s.bitmap.width, s.bitmap.height, pose, m.scene.width, m.scene.height, corners)
            cornerBuf.clear()
            cornerBuf.put(corners)
            cornerBuf.position(0)
            GLES20.glVertexAttribPointer(sAPos, 2, GLES20.GL_FLOAT, false, 0, cornerBuf)
            GLES20.glUniform1f(sUAlpha, pose.alpha)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, spriteTex[i])
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisable(GLES20.GL_BLEND)
        return GLES20.glGetError() == GLES20.GL_NO_ERROR
    }

    /** Draws the card again now, as a key frame (one was asked for: it is the card's picture that must be it). */
    fun redrawCard() {
        handler.post {
            if (closed || !cardOn) return@post
            runCatching { drawCard(System.nanoTime(), key = true) }.onFailure { Log.w(TAG, "card redraw", it) }
        }
    }

    /**
     * Waits for the input's next picture, the first one of a new video ([width] × [height] as displayed): it sets the
     * input's size, takes the place of the photo or of the video before (not of a card that [showCard] says stays), goes
     * as a key frame, whole in the frame, black around it, and [onShown] is called (the GL thread). Until then the TV
     * keeps what it shows. Call it once the decoder before is closed: all it gave is then behind.
     */
    fun nextInput(width: Int, height: Int, onShown: () -> Unit) = runOnGl { armed = NextInput(width, height, onShown) }

    /** Stops waiting for [nextInput]'s picture; false when it already came (it is drawn, or behind a card that stays). */
    fun cancelNextInput(): Boolean = runOnGlResult(true) { (armed != null).also { armed = null } }

    /**
     * A key frame of the input: its last picture drawn again as one when it is still ([STILL_NS]) or [now], else the
     * encoder's next picture is it.
     */
    fun inputKeyFrame(now: Boolean = false) {
        handler.post {
            if (closed) return@post
            if (inputStill() || (now && !paused && !cardOn && frames > 0)) {
                runCatching { drawOutput(pacer.keptTs(System.nanoTime()), key = true) }.onFailure { Log.w(TAG, "input key frame", it) }
            } else {
                keyFrameRequester?.invoke()
            }
        }
    }

    /** The armed picture came ([nextInput]): the texture holds it. */
    private fun onNextInput(next: NextInput) {
        armed = null
        screenWidth = next.width
        screenHeight = next.height
        setReadSize(next.width, next.height)
        // Against the encoder's frame as it is now: it may have changed since the video was opened.
        if (frameWidth > 0 && frameHeight > 0) content = QualityPolicy.fit(next.width, next.height, frameWidth, frameHeight)
        cropFrom = NormRect.FULL
        cropTo = NormRect.FULL
        if (cardOn && !cardStays) {
            cardOn = false
            cardPictures.clear()
            handler.removeCallbacks(cardTick)
            dropMotion()
        }
        if (onReadback != null) {
            lastRead = SystemClock.elapsedRealtime()
            readback(lastRead)
        }
        // Stamped where the encoder takes it, not with the video's own time: within a frame of the photo's last
        // picture, or before a repeat of it, the codec would drop it and the key frame would be the photo's.
        if (!paused && !cardOn) drawOutput(pacer.keptTs(System.nanoTime()), key = true)
        next.onShown()
    }

    /** The display's size changed (rotation): the input buffers follow, and the picture's place in the frame. */
    fun setInputSize(screenWidth: Int, screenHeight: Int, rect: ContentRect) = runOnGl {
        surfaceTexture.setDefaultBufferSize(screenWidth, screenHeight)
        this.screenWidth = screenWidth
        this.screenHeight = screenHeight
        setReadSize(screenWidth, screenHeight)
        content = rect
        // The crop was a part of the screen as it was: back to the whole screen at once.
        cropFrom = NormRect.FULL
        cropTo = NormRect.FULL
    }

    /**
     * Shows only [crop] of the screen (null: the whole screen), filling the frame as far as its aspect allows; the
     * picture moves there in [CROP_MS], from where it is now.
     */
    fun setCrop(crop: NormRect?) = runOnGl {
        val target = crop ?: NormRect.FULL
        if (target == cropTo) return@runOnGl
        val now = SystemClock.elapsedRealtime()
        cropFrom = currentCrop(now)
        cropTo = target
        cropStart = now
        handler.removeCallbacks(cropTick)
        handler.post(cropTick)
    }

    /** Runs [block] on the GL thread, later. */
    fun post(block: () -> Unit) {
        handler.post { if (!closed) block() }
    }

    private fun progress(now: Long): Float = ((now - cropStart).toFloat() / CROP_MS).coerceIn(0f, 1f)

    private fun currentCrop(now: Long): NormRect = CropMath.lerp(cropFrom, cropTo, CropMath.ease(progress(now)))

    private fun placement(crop: NormRect): ContentRect =
        if (crop == NormRect.FULL) content
        else CropMath.destination(crop, screenWidth, screenHeight, frameWidth, frameHeight)

    private fun onFrame() {
        if (closed) return
        try {
            // Every frame is taken, drawn or not: the display's buffers go back to it at once.
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(matrix)
            val ts = surfaceTexture.timestamp.let {
                val t = System.nanoTime()
                if (guardStamps && kotlin.math.abs(it - t) > STAMP_GUARD_NS) t else it
            }
            armed?.let { next ->
                frames++
                newestTs = ts
                onNextInput(next)
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastRead >= (if (steadyReadback) STEADY_READ_MS else READ_MS) && onReadback != null) {
                lastRead = now
                readback(now)
            }
            frames++
            newestTs = ts
            if (paused || cardOn || encoderSurface == EGL14.EGL_NO_SURFACE) return
            // Paced by the frames' own times, as the encoder drops them (KEY_MAX_FPS_TO_ENCODER), a little early allowed.
            if (pacer.onTime(ts)) {
                drawOutput(ts)
            } else if (!pending) {
                // Too soon: drawn after its turn unless a newer frame comes by then (drawn instead, on time).
                pending = true
                handler.postDelayed(drawNewest, pacer.waitMs(ts))
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "relay frame", e)
        }
    }

    /**
     * Draws the current texture into the encoder's surface, with the crop as it is now, at [ts] (ns, monotonic); a key
     * frame asked for it, right before it goes, when [key].
     */
    private fun drawOutput(ts: Long, key: Boolean = false) {
        if (pending) {
            pending = false
            handler.removeCallbacks(drawNewest)
        }
        if (encoderSurface == EGL14.EGL_NO_SURFACE) return
        if (cardOn) { drawCard(ts, key = key); return }
        if (paused) return
        val now = SystemClock.elapsedRealtime()
        val t = CropMath.ease(progress(now))
        val src = if (t >= 1f) cropTo else CropMath.lerp(cropFrom, cropTo, t)
        val dst = if (t >= 1f) placement(cropTo) else CropMath.lerp(placement(cropFrom), placement(cropTo), t)
        EGL14.eglMakeCurrent(display, encoderSurface, encoderSurface, context)
        GLES20.glViewport(0, 0, frameWidth, frameHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        // GL's origin is bottom-left: the content rectangle's y counts from the bottom.
        GLES20.glViewport(dst.x, frameHeight - dst.y - dst.height, dst.width, dst.height)
        cropTex.clear()
        cropTex.put(CropMath.texCoords(src, cropCoords))
        cropTex.position(0)
        draw(flip = false, src, dst.width, dst.height, cropTex)
        // Redraws between the screen's frames: the times only go forward.
        val pts = pacer.drawn(ts)
        if (key) keyFrameRequester?.invoke()
        EGLExt.eglPresentationTimeANDROID(display, encoderSurface, pts)
        EGL14.eglSwapBuffers(display, encoderSurface)
    }

    /**
     * Draws the card full frame into the encoder's surface for [ts] (ns), a key frame asked for it when [key]; returns
     * its presentation time, -1 without a surface. Stamped where the encoder takes it ([FramePacer.keptTs]): a picture
     * stamped within a frame of the last one, or before the codec's repeat of it, would be dropped before the encoder,
     * and the key frame asked for would land on a repeat of the screen's last picture.
     */
    private fun drawCard(ts: Long, key: Boolean): Long {
        if (encoderSurface == EGL14.EGL_NO_SURFACE || cardTex == 0) return -1L
        EGL14.eglMakeCurrent(display, encoderSurface, encoderSurface, context)
        GLES20.glViewport(0, 0, frameWidth, frameHeight)
        val before = pacer.lastNs
        val pts = pacer.drawn(pacer.keptTs(ts))
        val moving = motion
        if (moving != null) {
            val ms = motionMs(moving, pts)
            if (motionStart == 0L) motionStart = pts
            if (!drawMotion(moving, ms)) {
                Log.w(TAG, "the card stays still: GL refused to draw it")
                dropMotion()
                EGL14.eglMakeCurrent(display, encoderSurface, encoderSurface, context)
            }
        }
        if (motion == null) drawStill()
        cardPictures.drawn(pts, before)
        // Asked right before the picture goes, not before it is drawn: the codec's repeat of the screen's last picture
        // cannot take it meanwhile.
        if (key) keyFrameRequester?.invoke()
        EGLExt.eglPresentationTimeANDROID(display, encoderSurface, pts)
        EGL14.eglSwapBuffers(display, encoderSurface)
        return pts
    }

    /** The card's (or the photo's) one picture, full frame. */
    private fun drawStill() {
        val scene = photoScene
        if (scene != null && !cardStays && !photoLayer.refused) {
            if (photoLayer.draw(scene, cardTex, frameWidth, frameHeight)) return
            onPhotoRefused?.invoke()
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(cardProgram)
        GLES20.glEnableVertexAttribArray(cAPos)
        GLES20.glVertexAttribPointer(cAPos, 2, GLES20.GL_FLOAT, false, 0, QUAD)
        GLES20.glEnableVertexAttribArray(cATex)
        GLES20.glVertexAttribPointer(cATex, 2, GLES20.GL_FLOAT, false, 0, TEX_BITMAP)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cardTex)
        GLES20.glUniform1i(cUTex, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun readback(now: Long) {
        val buf = readBuf ?: return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, readFbo)
        GLES20.glViewport(0, 0, readW, readH)
        // Flipped, so that the rows read come top first (as a Bitmap wants them).
        draw(flip = true, NormRect.FULL, readW, readH, TEX)
        buf.clear()
        GLES20.glReadPixels(0, 0, readW, readH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val size = readW * readH * 4
        readTurn = 1 - readTurn
        val bytes = readArrays[readTurn]?.takeIf { it.size == size } ?: ByteArray(size).also { readArrays[readTurn] = it }
        buf.rewind()
        buf.get(bytes)
        onReadback?.invoke(bytes, readW, readH, now)
    }

    /** Draws the part [src] of the input's picture, of texture coordinates [texCoords], in the [width] × [height] viewport. */
    private fun draw(flip: Boolean, src: NormRect, width: Int, height: Int, texCoords: FloatBuffer) {
        val places = if (averageShrink) VideoShrink.places(src.width * screenWidth, src.height * screenHeight, width, height) else 1
        val p = if (places == 1) plain else averagingProgram(places)
        GLES20.glUseProgram(p.id)
        GLES20.glEnableVertexAttribArray(p.aPos)
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, if (flip) QUAD_FLIPPED else QUAD)
        GLES20.glEnableVertexAttribArray(p.aTex)
        GLES20.glVertexAttribPointer(p.aTex, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glUniformMatrix4fv(p.uTex, 1, false, matrix, 0)
        if (p !== plain) {
            VideoShrink.footprint(matrix, src, width, height, footprint)
            GLES20.glUniform2f(p.uAcross, footprint[0], footprint[1])
            GLES20.glUniform2f(p.uUp, footprint[2], footprint[3])
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** The program that reads [n] × [n] places, made the first time it is needed; the plain one when this phone's GL refuses it. */
    private fun averagingProgram(n: Int): InputProgram = averaging[n] ?: run {
        try {
            InputProgram(buildProgram(VERTEX, VideoShrink.fragment(n)))
        } catch (e: RuntimeException) {
            Log.w(TAG, "the picture is shrunk without averaging", e)
            plain
        }
    }.also { averaging[n] = it }

    private fun buildProgram(vertex: String, fragment: String): Int {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun <T> runOnGlResult(fallback: T, block: () -> T): T {
        if (Thread.currentThread() === thread) return block()
        val done = CountDownLatch(1)
        var result = fallback
        handler.post {
            try {
                if (!closed) result = runCatching(block).onFailure { Log.w(TAG, "GL", it) }.getOrDefault(fallback)
            } finally {
                done.countDown()
            }
        }
        return if (done.await(2, TimeUnit.SECONDS)) result else fallback
    }

    private fun runOnGl(block: () -> Unit) {
        if (Thread.currentThread() === thread) { block(); return }
        val done = CountDownLatch(1)
        handler.post { try { if (!closed) block() } finally { done.countDown() } }
        done.await(2, TimeUnit.SECONDS)
    }

    override fun close() {
        if (closed) return
        runOnGl {
            closed = true
            handler.removeCallbacks(steadyTick)
            handler.removeCallbacks(cropTick)
            handler.removeCallbacks(drawNewest)
            handler.removeCallbacks(drawResumed)
            handler.removeCallbacks(cardTick)
            handler.removeCallbacks(outputTick)
            armed = null
            cardOn = false
            handler.removeCallbacks(sceneTick)
            photoLayer.close()
            dropMotion()
            if (cardTex != 0) GLES20.glDeleteTextures(1, intArrayOf(cardTex), 0)
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { inputSurface.release() }
            runCatching { surfaceTexture.release() }
            if (encoderSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderSurface)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        closed = true
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "AllcastGl"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val READ_LONG_SIDE = 240
        /** A readback a second: the preview and the protected content's detection need no more. */
        private const val READ_MS = 1_000L
        /** A gallery in front: four a second, for its photo's detection. */
        private const val STEADY_READ_MS = 250L
        /** The crop's move. */
        private const val CROP_MS = 350L
        private const val FRAME_MS = 16L
        /**
         * The card is drawn again this often while it shows (4 a second, the codec's repeats in between: a still
         * picture, a few hundred bytes a frame). Not a multiple of the codec's repeat interval, so that a redraw never
         * falls right on a repeat.
         */
        const val CARD_REPEAT_MS = 250L
        /** A card that moves: 30 pictures a second at most (it moves slowly), a little over the interval so that its times never run ahead. */
        const val CARD_MOVE_MS = 34L
        /** How long a new photo is drawn at that rate. */
        const val SHARPEN_NS = 2_000_000_000L

        /** The input is still once none of its pictures was drawn for this long (past the slowest usual video's rate). */
        private const val STILL_NS = 150_000_000L
        /** [guardStamps]: a picture's time this far from the clock is not kept. */
        private const val STAMP_GUARD_NS = 500_000_000L

        private const val VERTEX = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTex;
            varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = (uTex * aTex).xy; }
        """
        // The place read in the texture needs highp: in mediump (16 bits on many phones), it is off by up to half a pixel
        // on the right of a 1080p picture, which softens it unevenly.
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            varying highp vec2 vTex;
            #else
            varying vec2 vTex;
            #endif
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """
        internal const val VERTEX_2D = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = aTex; }
        """
        internal const val FRAGMENT_2D = """
            precision mediump float;
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            varying highp vec2 vTex;
            #else
            varying vec2 vTex;
            #endif
            uniform sampler2D sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """

        private const val FRAGMENT_SPRITE = """
            precision mediump float;
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            varying highp vec2 vTex;
            #else
            varying vec2 vTex;
            #endif
            uniform sampler2D sTex;
            uniform float uAlpha;
            void main() { gl_FragColor = texture2D(sTex, vTex) * uAlpha; }
        """

        private fun floats(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }

        private val QUAD = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val QUAD_FLIPPED = floats(-1f, 1f, 1f, 1f, -1f, -1f, 1f, -1f)
        private val TEX = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        /** A Bitmap's rows come top first: its bottom row at the quad's bottom. */
        private val TEX_BITMAP = floats(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

        /** A relay for a [screenWidth] × [screenHeight] display, or null when EGL fails. */
        fun create(screenWidth: Int, screenHeight: Int): GlRelay? {
            val thread = HandlerThread("allcast-gl").apply { start() }
            val handler = Handler(thread.looper)
            val relay = GlRelay(thread, handler)
            var ok = false
            val done = CountDownLatch(1)
            handler.post {
                ok = runCatching { relay.setup(screenWidth, screenHeight) }.onFailure { Log.w(TAG, "EGL setup", it) }.isSuccess
                done.countDown()
            }
            done.await(3, TimeUnit.SECONDS)
            if (!ok) {
                thread.quitSafely()
                return null
            }
            return relay
        }

        /** An RGBA readback as a Bitmap (the session page's preview). */
        fun bitmap(rgba: ByteArray, width: Int, height: Int): Bitmap =
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(ByteBuffer.wrap(rgba)) }
    }
}

/**
 * Which of the screen's frames GlRelay draws for the encoder, and when: at its rate at most ([intervalNs]), by the
 * frames' own timestamps (the encoder would drop the others, KEY_MAX_FPS_TO_ENCODER, after the GPU drew them). A frame
 * that comes too soon waits until its turn, and [MARGIN_NS] more for the screen's frame stamped then to reach the GL
 * thread: that one, when it comes on time, is drawn instead, at once (the freshest picture, no added delay); with none,
 * the newest frame goes then, stamped with its turn, so the last picture always reaches the TV with no more than that
 * margin of delay, and a 90 Hz screen still gives 60 frames per second (two of its frames in three, each restamped to
 * its turn, rather than one in two: 45). The GL thread only.
 */
internal class FramePacer(var intervalNs: Long = 1_000_000_000L / 30) {
    /** The presentation time of the last picture drawn (they only go forward). */
    var lastNs = 0L
        private set

    /** Whether a frame stamped [ts] is drawn now; else it waits [waitMs] for a newer one. */
    fun onTime(ts: Long): Boolean = ts >= lastNs + intervalNs - SLACK_NS

    /**
     * How long a frame stamped [ts] that came too soon waits before the newest frame is drawn (ms, from its arrival):
     * until a frame stamped at its turn would have arrived (frames reach the GL thread about as late after their stamp),
     * and [MARGIN_NS] more.
     */
    fun waitMs(ts: Long): Long = ((lastNs + intervalNs + MARGIN_NS - ts + 999_999) / 1_000_000).coerceAtLeast(1)

    /** The presentation time of a waiting frame stamped [ts], drawn late: its turn. */
    fun lateTs(ts: Long): Long = maxOf(ts, lastNs + intervalNs)

    /** A picture drawn for [ts]: its presentation time, never back nor the same as the last one. */
    fun drawn(ts: Long): Long = maxOf(ts, lastNs + 1_000).also { lastNs = it }

    /**
     * The time to stamp a picture that must reach the encoder (a card's, the screen's first after a card or a pause)
     * drawn at [now] (ns) with, so that the encoder takes it: at least a frame after
     * the last picture drawn (the codec drops what comes sooner, KEY_MAX_FPS_TO_ENCODER), and after the codec's repeats
     * of that picture already due by now or within [REPEAT_GUARD_NS] (stamped [VideoEncoder.REPEAT_AFTER_US] apart,
     * [VideoEncoder.MAX_REPEATS] at most: a picture stamped before one goes back in time). Never earlier than [now]; a
     * card drawn again a while later ([GlRelay.CARD_REPEAT_MS]) is stamped [now] itself (no drift ahead).
     */
    fun keptTs(now: Long): Long {
        var floor = lastNs + intervalNs
        if (lastNs > 0 && now > lastNs) {
            val repeatNs = VideoEncoder.REPEAT_AFTER_US * 1_000
            val due = ((now + REPEAT_GUARD_NS - lastNs) / repeatNs).coerceAtMost(VideoEncoder.MAX_REPEATS.toLong())
            if (due > 0) floor = maxOf(floor, lastNs + due * repeatNs + REPEAT_GAP_NS)
        }
        return maxOf(now, floor)
    }

    companion object {
        /** A frame may come this much before its turn and be drawn (the screen's timing jitters). */
        const val SLACK_NS = 2_000_000L
        /** How much later than its turn a waiting frame is drawn, for the frame stamped at the turn to arrive first. */
        const val MARGIN_NS = 4_000_000L
        /** A codec repeat due this soon counts as gone (it may reach the encoder before the card's picture). */
        const val REPEAT_GUARD_NS = 5_000_000L
        /** A card's picture comes at least this long after a repeat of the picture before. */
        const val REPEAT_GAP_NS = 1_000_000L
    }
}

/**
 * The presentation times of the TV card's pictures (GlRelay draws them, the encoder publishes them): whether an encoded
 * key frame is the card's own picture, and not the picture before the card (the screen's, or another card's) or the
 * codec's repeat of it (KEY_REPEAT_PREVIOUS_FRAME_AFTER) stamped after the card's first draw. Told by order, not by
 * exact times: while the card shows nothing else is drawn, so any key frame stamped from the card's first draw on is
 * the card's, unless it is stamped where a repeat of the picture before falls ([VideoEncoder.REPEAT_AFTER_US] apart,
 * [VideoEncoder.MAX_REPEATS] at most, within [REPEAT_TOLERANCE_US]). An encoder that re-times its repeats only makes
 * such a repeat pass for the card. Any thread.
 */
class CardPictures {
    /** The card's first picture (µs), -1 when none was drawn. */
    private var firstUs = -1L
    /** The picture before it (µs), -1 when none. */
    private var beforeUs = -1L

    /** A card picture drawn at [ptsNs] (ns, as given to eglPresentationTimeANDROID), [before] the picture before it (ns, 0 for none). */
    @Synchronized fun drawn(ptsNs: Long, before: Long) {
        if (firstUs >= 0) return
        firstUs = ptsNs / 1_000
        beforeUs = if (before > 0) before / 1_000 else -1L
    }

    /** Another card, or the screen again: no picture is the card's any more. */
    @Synchronized fun clear() {
        firstUs = -1L
        beforeUs = -1L
    }

    /** The first card picture's time (µs), null when none was drawn. */
    @Synchronized fun firstUs(): Long? = firstUs.takeIf { it >= 0 }

    /** Whether the encoded frame stamped [ptsUs] is one of the card's pictures. */
    @Synchronized fun contains(ptsUs: Long): Boolean {
        if (firstUs < 0 || ptsUs < firstUs - TOLERANCE_US) return false
        if (beforeUs < 0) return true
        val off = ptsUs - beforeUs
        val k = (off + VideoEncoder.REPEAT_AFTER_US / 2) / VideoEncoder.REPEAT_AFTER_US
        val repeat = k in 1..VideoEncoder.MAX_REPEATS.toLong() &&
            kotlin.math.abs(off - k * VideoEncoder.REPEAT_AFTER_US) <= REPEAT_TOLERANCE_US
        // The card's own first draw, or a repeat of it, even if it falls where a repeat of the picture before would.
        return !repeat || cardSlot(ptsUs)
    }

    /** Whether [ptsUs] is the card's first draw or the codec's repeat of it, as stamped. */
    private fun cardSlot(ptsUs: Long): Boolean {
        val off = ptsUs - firstUs
        val k = (off + TOLERANCE_US) / VideoEncoder.REPEAT_AFTER_US
        return k <= VideoEncoder.MAX_REPEATS && kotlin.math.abs(off - k * VideoEncoder.REPEAT_AFTER_US) <= TOLERANCE_US
    }

    private companion object {
        /** ns to µs, and the codec's own rounding. */
        const val TOLERANCE_US = 1L
        /** How far from its slot a repeat of the picture before may be stamped and still be taken for one. */
        const val REPEAT_TOLERANCE_US = 500L
    }
}
