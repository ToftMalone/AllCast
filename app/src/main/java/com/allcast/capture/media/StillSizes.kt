package com.allcast.capture.media

/**
 * What the encoder makes of a still photo drawn from [fromUs] on (µs, the pictures' own clock): its key frame, then the pictures
 * that refine it. For the technical journal: a small key frame followed by next to nothing means that the encoder left
 * it coarse; more key frames, that the TV lost some. Any thread.
 */
internal class StillSizes(private val fromUs: Long) {
    private var keyUs = -1L
    private var keyBytes = 0L
    private var first = 0L
    private var second = 0L
    private var moreKeys = 0

    @Synchronized fun add(ptsUs: Long, key: Boolean, bytes: Int) {
        if (keyUs < 0) {
            if (key && ptsUs >= fromUs) { keyUs = ptsUs; keyBytes = bytes.toLong() }
            return
        }
        if (key) moreKeys++
        when (ptsUs - keyUs) {
            in 0..1_000_000 -> first += bytes
            in 1_000_001..2_000_000 -> second += bytes
        }
    }

    /** Null while its key frame did not come. */
    @Synchronized fun words(): String? =
        if (keyUs < 0) null
        else "key frame ${keyBytes / 1000} kB, then ${first / 1000} kB in 1 s, ${second / 1000} kB in the next" +
            if (moreKeys > 0) ", $moreKeys more key frame${if (moreKeys > 1) "s" else ""}" else ""
}
