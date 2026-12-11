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
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Sits between the VirtualDisplay and the video encoder, on its own GL thread:
 * - the display renders into [inputSurface] (a SurfaceTexture); each new frame is drawn into the encoder's surface at
 *   the content rectangle of the frame (black around it: the pillar boxes of a portrait phone on a landscape canvas),
 *   with the frame's own timestamp;
 * - [paused]: frames are not drawn, so the encoder repeats the last one (the TV keeps the paused picture);
 * - a few times a second, a small copy is read back: the session page's preview ([onPreview]) and the protected
 *   content detection ([BlackFrameDetector]); with [steadyReadback], also while the screen does not change (the
 *   gallery's photo detection needs to see a still photo);
 * - [setCrop]: only a part of the screen is drawn, as large as the frame allows (a gallery's photo, PhotoFrame.kt),
 *   with a short eased move from the full screen and back. The frame's size never changes: the encoder, its parameter
 *   sets and the receivers' decoders go on as they are, for Cast Streaming and AirPlay alike.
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
    private var program = 0
    private var texture = 0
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
    private var frames = 0L
    private var lastPtsNs = 0L
    private val matrix = FloatArray(16)
    private var readFbo = 0
    private var readTex = 0
    private var readW = 0
    private var readH = 0
    private var readBuf: ByteBuffer? = null
    private var lastRead = 0L
    @Volatile var paused = false
    @Volatile private var closed = false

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
            if (frames > 0 && now - lastRead >= READ_INTERVAL_MS && onReadback != null) {
                lastRead = now
                runCatching { readback(now) }.onFailure { Log.w(TAG, "steady readback", it) }
            }
            handler.postDelayed(this, READ_INTERVAL_MS)
        }
    }

    /** Draws the last frame again while the crop moves (the screen may send no frame meanwhile). */
    private val cropTick = object : Runnable {
        override fun run() {
            if (closed) return
            if (frames > 0) runCatching { drawOutput(System.nanoTime()) }.onFailure { Log.w(TAG, "crop frame", it) }
            if (progress(SystemClock.elapsedRealtime()) < 1f) handler.postDelayed(this, FRAME_MS)
            else onCropSettled?.invoke(cropTo.takeIf { it != NormRect.FULL })
        }
    }

    /** Called once a crop's move ends (the GL thread). */
    var onCropSettled: ((NormRect?) -> Unit)? = null

    /** A readback: RGBA bytes, width, height, time (ms). Called on the GL thread. */
    var onReadback: ((ByteArray, Int, Int, Long) -> Unit)? = null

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
        program = buildProgram()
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
    }

    /** Draws into [surface] (the encoder's input) from now on, as a [width] × [height] frame with the picture at [rect]. */
    fun setOutput(surface: Surface, width: Int, height: Int, rect: ContentRect) = runOnGl {
        if (encoderSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            EGL14.eglDestroySurface(display, encoderSurface)
        }
        encoderSurface = EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        frameWidth = width
        frameHeight = height
        content = rect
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
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(matrix)
            val ts = surfaceTexture.timestamp
            val now = SystemClock.elapsedRealtime()
            if (now - lastRead >= READ_INTERVAL_MS && onReadback != null) {
                lastRead = now
                readback(now)
            }
            frames++
            drawOutput(ts)
        } catch (e: RuntimeException) {
            Log.w(TAG, "relay frame", e)
        }
    }

    /** Draws the current texture into the encoder's surface, with the crop as it is now, at [ts] (ns, monotonic). */
    private fun drawOutput(ts: Long) {
        if (paused || encoderSurface == EGL14.EGL_NO_SURFACE) return
        val now = SystemClock.elapsedRealtime()
        val t = CropMath.ease(progress(now))
        val src = CropMath.lerp(cropFrom, cropTo, t)
        val dst = if (t >= 1f) placement(cropTo) else CropMath.lerp(placement(cropFrom), placement(cropTo), t)
        EGL14.eglMakeCurrent(display, encoderSurface, encoderSurface, context)
        GLES20.glViewport(0, 0, frameWidth, frameHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        // GL's origin is bottom-left: the content rectangle's y counts from the bottom.
        GLES20.glViewport(dst.x, frameHeight - dst.y - dst.height, dst.width, dst.height)
        cropTex.clear()
        cropTex.put(CropMath.texCoords(src))
        cropTex.position(0)
        draw(flip = false, texCoords = cropTex)
        // Redraws between the screen's frames: the times only go forward.
        val pts = maxOf(ts, lastPtsNs + 1_000)
        lastPtsNs = pts
        EGLExt.eglPresentationTimeANDROID(display, encoderSurface, pts)
        EGL14.eglSwapBuffers(display, encoderSurface)
    }

    private fun readback(now: Long) {
        val buf = readBuf ?: return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, readFbo)
        GLES20.glViewport(0, 0, readW, readH)
        // Flipped, so that the rows read come top first (as a Bitmap wants them).
        draw(flip = true)
        buf.clear()
        GLES20.glReadPixels(0, 0, readW, readH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        val bytes = ByteArray(readW * readH * 4)
        buf.rewind()
        buf.get(bytes)
        onReadback?.invoke(bytes, readW, readH, now)
    }

    private fun draw(flip: Boolean, texCoords: FloatBuffer = TEX) {
        GLES20.glUseProgram(program)
        val pos = GLES20.glGetAttribLocation(program, "aPos")
        val tex = GLES20.glGetAttribLocation(program, "aTex")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, if (flip) QUAD_FLIPPED else QUAD)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTex"), 1, false, matrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun buildProgram(): Int {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES20.GL_TRUE) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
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
        private const val READ_INTERVAL_MS = 250L
        /** The crop's move. */
        private const val CROP_MS = 350L
        private const val FRAME_MS = 16L

        private const val VERTEX = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTex;
            varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = (uTex * aTex).xy; }
        """
        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() { gl_FragColor = texture2D(sTex, vTex); }
        """

        private fun floats(vararg v: Float): FloatBuffer =
            ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }

        private val QUAD = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val QUAD_FLIPPED = floats(-1f, 1f, 1f, 1f, -1f, -1f, 1f, -1f)
        private val TEX = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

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
