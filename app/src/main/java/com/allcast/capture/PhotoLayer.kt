package com.allcast.capture

import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import com.allcast.model.FrameArea
import com.allcast.model.PhotoColor
import com.allcast.model.PhotoScene
import com.allcast.model.PhotoStroke
import com.allcast.model.PhotoView
import com.allcast.model.TV_ASPECT
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The photo on the TV zoomed in, drawn on and pointed at ([PhotoScene]), drawn by the GL relay in place of the plain
 * photo: the part in sight of the frame's picture, over it what was read of it in detail, then the strokes and the pointer.
 * The GL thread only, a context current. Nothing is allocated for a picture, but when the drawing outgrows its buffer.
 * Any failure of GL ends it for good ([refused]): the caller draws the plain photo.
 */
internal class PhotoLayer(private val buildProgram: (String, String) -> Int) {
    var refused = false
        private set

    private var picture = 0
    private var pPos = 0
    private var pTex = 0
    private var pUTex = 0
    private var line = 0
    private var lLine = 0
    private var lCorner = 0
    private var lView = 0
    private var lReach = 0
    private var lColor = 0
    private var lRadius = 0
    private var lPixel = 0

    private var detailTex = 0
    private var detailArea: FrameArea? = null
    private var detailWidth = 0

    private val quad = FloatArray(8)
    private val quadBuf = floatBuffer(8)
    private val mesh = StrokeMesh()
    private var meshBuf = floatBuffer(0)
    private val dot = FloatArray(StrokeMesh.SEGMENT)
    private val dotBuf = floatBuffer(StrokeMesh.SEGMENT)
    private var corners = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder()).asShortBuffer()
    private val view = FloatArray(4)

    /** [bitmap] shows in place of [area] of the frame's picture; null: none any more. */
    fun setDetail(bitmap: Bitmap?, area: FrameArea) {
        if (bitmap == null || refused) {
            detailArea = null
            if (detailTex != 0) GLES20.glDeleteTextures(1, intArrayOf(detailTex), 0)
            detailTex = 0
            return
        }
        repeat(8) { GLES20.glGetError() }
        if (detailTex == 0) detailTex = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        detailArea = null
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, detailTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        // Short of memory or too large for this GPU: the frame's own picture does.
        if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return
        detailWidth = bitmap.width
        detailArea = area
    }

    /** Draws [scene] over the whole of the current surface ([width] × [height]), the photo's picture being [photoTex]; false when GL refused. */
    fun draw(scene: PhotoScene, photoTex: Int, width: Int, height: Int): Boolean {
        if (refused) return false
        try {
            repeat(8) { GLES20.glGetError() }
            if (line == 0) prepare()
            val v = scene.view
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(picture)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glUniform1i(pUTex, 0)
            GLES20.glEnableVertexAttribArray(pPos)
            GLES20.glEnableVertexAttribArray(pTex)
            GLES20.glVertexAttribPointer(pTex, 2, GLES20.GL_FLOAT, false, 0, TEX)
            picture(photoTex, FrameArea.FULL, v)
            detailArea?.let { if (detailWidth <= DETAIL_SHRINK * it.width * v.zoom * width) picture(detailTex, it, v) }
            lines(scene, height)
            val error = GLES20.glGetError()
            check(error == GLES20.GL_NO_ERROR) { "GL error $error" }
            return true
        } catch (e: RuntimeException) {
            Log.w(TAG, "the photo stays plain", e)
            refused = true
            runCatching {
                GLES20.glDisable(GLES20.GL_BLEND)
                setDetail(null, FrameArea.FULL)
            }
            return false
        }
    }

    private fun prepare() {
        val p = buildProgram(GlRelay.VERTEX_2D, GlRelay.FRAGMENT_2D)
        pPos = GLES20.glGetAttribLocation(p, "aPos")
        pTex = GLES20.glGetAttribLocation(p, "aTex")
        pUTex = GLES20.glGetUniformLocation(p, "sTex")
        picture = p
        val l = buildProgram(LINE_VERTEX, LINE_FRAGMENT)
        lLine = GLES20.glGetAttribLocation(l, "aLine")
        lCorner = GLES20.glGetAttribLocation(l, "aCorner")
        lView = GLES20.glGetUniformLocation(l, "uView")
        lReach = GLES20.glGetUniformLocation(l, "uReach")
        lColor = GLES20.glGetUniformLocation(l, "uColor")
        lRadius = GLES20.glGetUniformLocation(l, "uRadius")
        lPixel = GLES20.glGetUniformLocation(l, "uPixel")
        line = l
    }

    private fun picture(tex: Int, area: FrameArea, v: PhotoView) {
        PhotoGeometry.quad(area, v, quad)
        quadBuf.clear()
        quadBuf.put(quad)
        quadBuf.position(0)
        GLES20.glVertexAttribPointer(pPos, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun lines(scene: PhotoScene, height: Int) {
        val from = mesh.update(scene.strokes)
        val pointer = scene.pointer
        if (mesh.strokes == 0 && pointer == null) return
        if (meshBuf.capacity() < mesh.floats) {
            meshBuf = floatBuffer(mesh.data.size)
            meshBuf.put(mesh.data, 0, mesh.floats)
        } else if (from < mesh.floats) {
            meshBuf.clear()
            meshBuf.position(from)
            meshBuf.put(mesh.data, from, mesh.floats - from)
        }
        meshBuf.clear()
        needCorners(maxOf(1, mesh.data.size / StrokeMesh.SEGMENT))
        GLES20.glUseProgram(line)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glEnableVertexAttribArray(lLine)
        GLES20.glEnableVertexAttribArray(lCorner)
        val v = scene.view
        PhotoGeometry.view(v, view)
        GLES20.glUniform4f(lView, view[0], view[1], view[2], view[3])
        // The pixels in a length of 1, once drawn.
        val scale = height * v.zoom
        GLES20.glUniform1f(lPixel, scale)
        if (mesh.strokes > 0) {
            points(meshBuf)
            for (i in 0 until mesh.strokes) {
                val s = scene.strokes[i]
                segments(s.radius * (1 + PhotoStroke.EDGE_SHARE), PhotoColor.EDGE, scale, mesh.start(i), mesh.count(i))
                segments(s.radius, s.color.argb, scale, mesh.start(i), mesh.count(i))
            }
        }
        if (pointer != null) {
            StrokeMesh.segment(pointer.x, pointer.y, pointer.x, pointer.y, dot, 0)
            dotBuf.clear()
            dotBuf.put(dot)
            points(dotBuf)
            segments(PhotoScene.POINTER_EDGE / v.zoom, PhotoColor.EDGE, scale, 0, 1)
            segments(PhotoScene.POINTER_RING / v.zoom, PhotoColor.White.argb, scale, 0, 1)
            segments(PhotoScene.POINTER_RADIUS / v.zoom, PhotoColor.Red.argb, scale, 0, 1)
        }
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun points(buf: java.nio.FloatBuffer) {
        buf.position(0)
        GLES20.glVertexAttribPointer(lLine, 4, GLES20.GL_FLOAT, false, STRIDE, buf)
        buf.position(4)
        GLES20.glVertexAttribPointer(lCorner, 2, GLES20.GL_FLOAT, false, STRIDE, buf)
        buf.position(0)
    }

    private fun segments(radius: Float, argb: Int, scale: Float, start: Int, count: Int) {
        GLES20.glUniform1f(lRadius, radius)
        // One pixel more, for the soft edge.
        GLES20.glUniform1f(lReach, radius + 1f / scale)
        GLES20.glUniform4f(lColor, (argb shr 16 and 255) / 255f, (argb shr 8 and 255) / 255f, (argb and 255) / 255f, 1f)
        corners.position(start * 6)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, count * 6, GLES20.GL_UNSIGNED_SHORT, corners)
    }

    /** Two triangles for each of [segments]. */
    private fun needCorners(segments: Int) {
        if (corners.capacity() >= segments * 6) return
        corners = ByteBuffer.allocateDirect(segments * 6 * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        for (i in 0 until segments) for (c in intArrayOf(0, 1, 2, 2, 1, 3)) corners.put((i * 4 + c).toShort())
        corners.position(0)
    }

    /** The context is still current, or about to go. */
    fun close() {
        if (detailTex != 0) GLES20.glDeleteTextures(1, intArrayOf(detailTex), 0)
        detailTex = 0
        detailArea = null
        refused = true
    }

    internal companion object {
        private const val TAG = "AllcastPhoto"
        private const val STRIDE = 6 * 4
        /** Zoomed out, a detail more than this many times finer than drawn would shimmer: the frame's own picture does. */
        private const val DETAIL_SHRINK = 2.1f

        private fun floatBuffer(n: Int) = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

        /** A bitmap's rows come top first. */
        private val TEX = floatBuffer(8).apply { put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)); position(0) }

        /** A segment as a rectangle around it, [uReach] beyond its ends and sides; lengths are for a frame 1 high. */
        const val LINE_VERTEX = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            #define PLACE highp
            #else
            #define PLACE mediump
            #endif
            attribute vec4 aLine;
            attribute vec2 aCorner;
            uniform vec4 uView;
            uniform float uReach;
            varying PLACE vec2 vAt;
            varying PLACE vec4 vLine;
            void main() {
                vec2 along = aLine.zw - aLine.xy;
                float far = length(along);
                along = far > 0.0 ? along / far : vec2(1.0, 0.0);
                vec2 at = (aCorner.x < 0.0 ? aLine.xy : aLine.zw) + (along * aCorner.x + vec2(-along.y, along.x) * aCorner.y) * uReach;
                vAt = at;
                vLine = aLine;
                gl_Position = vec4(at * uView.xy + uView.zw, 0.0, 1.0);
            }
        """
        /** What is within [uRadius] of the segment, its edge soft over a pixel. */
        const val LINE_FRAGMENT = """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform vec4 uColor;
            uniform float uRadius;
            uniform float uPixel;
            varying vec2 vAt;
            varying vec4 vLine;
            void main() {
                vec2 line = vLine.zw - vLine.xy;
                vec2 from = vAt - vLine.xy;
                float t = clamp(dot(from, line) / max(dot(line, line), 0.0000001), 0.0, 1.0);
                gl_FragColor = uColor * clamp((uRadius - length(from - line * t)) * uPixel + 0.5, 0.0, 1.0);
            }
        """
    }
}

/** Where things of the frame are on the screen, for GL. */
internal object PhotoGeometry {
    /** [area]'s corners as GL wants them (-1 to 1, y up), in a triangle strip's order: bottom left, bottom right, top left, top right. */
    fun quad(area: FrameArea, v: PhotoView, out: FloatArray) {
        val l = (area.left - v.left) * v.zoom * 2 - 1
        val r = (area.right - v.left) * v.zoom * 2 - 1
        val t = 1 - (area.top - v.top) * v.zoom * 2
        val b = 1 - (area.bottom - v.top) * v.zoom * 2
        out[0] = l; out[1] = b; out[2] = r; out[3] = b; out[4] = l; out[5] = t; out[6] = r; out[7] = t
    }

    /** What a place for a frame 1 high is multiplied by (two first), then moved by, to be on GL's screen. */
    fun view(v: PhotoView, out: FloatArray) {
        out[0] = 2 * v.zoom / TV_ASPECT
        out[1] = -2 * v.zoom
        out[2] = -2 * v.left * v.zoom - 1
        out[3] = 1 + 2 * v.top * v.zoom
    }
}

/**
 * The strokes as GL draws them: four corners for each segment. Only what is new is worked out: a stroke that goes on, one
 * more, or the last ones gone.
 */
internal class StrokeMesh {
    var data = FloatArray(64 * SEGMENT)
        private set
    var strokes = 0
        private set
    private var known = arrayOfNulls<PhotoStroke>(32)
    private var starts = IntArray(33)
    private var points = IntArray(32)

    /** How much of [data] is in use. */
    val floats: Int get() = starts[strokes] * SEGMENT

    /** The segments of stroke [i]: the first one, and how many. */
    fun start(i: Int) = starts[i]
    fun count(i: Int) = starts[i + 1] - starts[i]

    /** Follows [all]; where the change begins in [data] (its use when nothing changed). A stroke without a point is left out, with those after it. */
    fun update(all: List<PhotoStroke>): Int {
        var same = 0
        while (same < strokes && same < all.size && known[same] === all[same] && points[same] == all[same].size) same++
        if (same == all.size) {
            forget(same)
            return floats
        }
        // The stroke under the finger goes on: its segments of before stay.
        val goesOn = same < strokes && known[same] === all[same]
        val done = if (goesOn) points[same] else 0
        forget(same)
        var first = -1
        for (i in same until all.size) {
            val s = all[i]
            val n = s.size
            if (n == 0) break
            if (i >= known.size) {
                known = known.copyOf(known.size * 2)
                points = points.copyOf(points.size * 2)
                starts = starts.copyOf(points.size + 1)
            }
            val at = starts[i]
            val count = maxOf(1, n - 1)
            if ((at + count) * SEGMENT > data.size) data = data.copyOf(maxOf(data.size * 2, (at + count) * SEGMENT))
            val from = if (i == same) maxOf(0, done - 1) else 0
            if (first < 0) first = (at + from) * SEGMENT
            for (k in from until count) {
                val b = minOf(k + 1, n - 1)
                segment(s.x(k), s.y(k), s.x(b), s.y(b), data, (at + k) * SEGMENT)
            }
            known[i] = s
            points[i] = n
            starts[i + 1] = at + count
            strokes = i + 1
        }
        return if (first < 0) floats else first
    }

    private fun forget(from: Int) {
        for (i in from until strokes) known[i] = null
        strokes = minOf(strokes, from)
    }

    companion object {
        /** Four corners of two ends and which corner it is. */
        const val SEGMENT = 4 * 6

        fun segment(ax: Float, ay: Float, bx: Float, by: Float, out: FloatArray, at: Int) {
            for (c in 0 until 4) {
                val o = at + c * 6
                out[o] = ax * TV_ASPECT
                out[o + 1] = ay
                out[o + 2] = bx * TV_ASPECT
                out[o + 3] = by
                out[o + 4] = if (c % 2 == 0) -1f else 1f
                out[o + 5] = if (c < 2) -1f else 1f
            }
        }
    }
}
