package com.allcast.capture

import kotlin.math.ceil

/**
 * A video's picture drawn much smaller than it is without grain ([GlRelay.averageShrink]): each pixel drawn is the mean
 * of several places of the picture, spread evenly over all it covers, as a photo's is (areaShrink, on the CPU).
 *
 * One place read is the mean of the two source pixels around it, each way (GL_LINEAR; the decoder's texture has no
 * mipmaps). Alone, it skips pixels past 2:1, and not the same ones from one picture to the next: grain that shimmers. A 4K
 * video goes down to 3.56:1 when filmed upright (1080 lines), to 3:1 in « Fluide » (720 lines).
 *
 * The places are [APART] source pixels apart at most, not two: at 3.56:1, two places 1.78 pixels apart fall on lines of
 * a fine pattern that are alike, and leave it nearly as it was. They are never more than the picture's own pixels: for a
 * 4K video at 60 pictures a second, 500 million a second at the very worst (350 when filmed upright, in 1080 lines), what
 * drawing it into a 4K frame takes without any of this.
 */
internal object VideoShrink {
    /** The most places each way (16 in all): past 6:1 (an 8K video filmed upright), some pixels count less than others. */
    const val MOST = 4
    private const val APART = 1.5f
    /** Up to 2:1 one place does, as for the screen. A little over: a frame's sides are rounded to whole pixels. */
    private const val PLAIN = 2.02f

    /**
     * How many places each way for a [width] × [height] part of the picture (as displayed) drawn [drawnWidth] ×
     * [drawnHeight]. The same both ways: the picture keeps its shape.
     */
    fun places(width: Float, height: Float, drawnWidth: Int, drawnHeight: Int): Int {
        if (drawnWidth <= 0 || drawnHeight <= 0) return 1
        val reduction = maxOf(width / drawnWidth, height / drawnHeight)
        return if (reduction <= PLAIN) 1 else ceil(reduction / APART).toInt().coerceAtMost(MOST)
    }

    /** How far the place [i] of [n] is from the middle of what a drawn pixel covers, in parts of it. */
    fun offset(i: Int, n: Int): Float = (i + 0.5f) / n - 0.5f

    /**
     * What a drawn pixel covers in the texture, in [out]: its way along the picture's width (x, y), then along its height
     * (x, y). [matrix] is the SurfaceTexture's: it turns and flips the picture, and leaves out the rows and columns the
     * decoder added; [crop], the part of the picture drawn.
     */
    fun footprint(matrix: FloatArray, crop: NormRect, drawnWidth: Int, drawnHeight: Int, out: FloatArray): FloatArray {
        val x = crop.width / drawnWidth
        val y = crop.height / drawnHeight
        out[0] = matrix[0] * x; out[1] = matrix[1] * x
        out[2] = matrix[4] * y; out[3] = matrix[5] * y
        return out
    }

    /**
     * The fragment shader that reads [n] × [n] places, written out one by one (GLSL ES 1.00 has no variable loop). uAcross
     * and uUp are the [footprint]. In highp where there is one: the sum of 16 readings would lose the last bits of a mediump.
     */
    fun fragment(n: Int): String = buildString {
        append(
            """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTex;
            uniform vec2 uAcross;
            uniform vec2 uUp;
            uniform samplerExternalOES sTex;
            void main() {
                vec4 sum = vec4(0.0);
            """.trimIndent(),
        )
        for (y in 0 until n) for (x in 0 until n) {
            append("\n    sum += texture2D(sTex, vTex + (${offset(x, n)}) * uAcross + (${offset(y, n)}) * uUp);")
        }
        append("\n    gl_FragColor = sum * ${1f / (n * n)};\n}\n")
    }
}
