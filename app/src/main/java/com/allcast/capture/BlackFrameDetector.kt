package com.allcast.capture

/**
 * Tells protected content from a picture: a window with FLAG_SECURE (banking apps, many video apps, the lock screen)
 * or a DRM video shows black in the capture. When at least [blackShare] of the sampled pixels are black (each channel
 * at most [level]) for [holdMs] in a row, [offer] turns true; the first frame with a picture turns it false. A dark
 * scene can trip it too: the session page words it softly (« Contenu peut-être protégé »).
 *
 * Fed with small RGBA readbacks of the phone's picture only (no pillar boxes), a few times a second.
 */
class BlackFrameDetector(
    private val holdMs: Long = 2_000,
    private val blackShare: Double = 0.97,
    private val level: Int = 2,
) {
    private var blackSince = -1L

    var protected = false
        private set

    /** One readback ([rgba], 4 bytes a pixel) taken at [nowMs]; returns [protected]. */
    fun offer(rgba: ByteArray, nowMs: Long, length: Int = rgba.size): Boolean {
        val pixels = length / 4
        if (pixels == 0) return protected
        var black = 0
        var i = 0
        while (i + 3 < length) {
            val r = rgba[i].toInt() and 0xFF
            val g = rgba[i + 1].toInt() and 0xFF
            val b = rgba[i + 2].toInt() and 0xFF
            if (r <= level && g <= level && b <= level) black++
            i += 4
        }
        if (black >= pixels * blackShare) {
            if (blackSince < 0) blackSince = nowMs
            if (nowMs - blackSince >= holdMs) protected = true
        } else {
            blackSince = -1
            protected = false
        }
        return protected
    }

    fun reset() {
        blackSince = -1
        protected = false
    }
}
