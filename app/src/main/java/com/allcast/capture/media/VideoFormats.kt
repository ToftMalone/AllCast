package com.allcast.capture.media

import kotlin.math.roundToInt

/** A video's size as displayed: [width] × [height] cropped to [crop] (left, top, right, bottom, both ends included), its pixels [sarWidth]:[sarHeight] wide, then turned by [rotation] degrees. */
internal fun displayedSize(width: Int, height: Int, rotation: Int = 0, crop: List<Int>? = null, sarWidth: Int = 1, sarHeight: Int = 1): Pair<Int, Int> {
    var w = width
    var h = height
    if (crop != null && crop.size == 4) {
        val cw = crop[2] - crop[0] + 1
        val ch = crop[3] - crop[1] + 1
        // A crop that makes no sense is not one.
        if (cw in 1..width && ch in 1..height) { w = cw; h = ch }
    }
    if (sarWidth > 0 && sarHeight > 0 && sarWidth != sarHeight) w = (w.toDouble() * sarWidth / sarHeight).roundToInt().coerceAtLeast(1)
    return if (Math.floorMod(rotation, 180) == 90) h to w else w to h
}

/** What a decoder says of a video. */
internal enum class Fit { Yes, TooMuch, No }

/**
 * The order to try decoders in: those that take the video, the hardware's first, then those that know its kind but say
 * its size or rate is too much for them (they are often wrong, and the pictures late are dropped).
 */
internal fun <T> decoderOrder(all: List<T>, hardware: (T) -> Boolean, fit: (T) -> Fit): List<T> =
    all.map { it to fit(it) }.filter { it.second != Fit.No }.sortedWith(compareBy({ it.second }, { !hardware(it.first) })).map { it.first }

/** Which of [count] decoders to try next: one that had worked gets a second chance (it may have lost its place on the phone), once. */
internal class DecoderTurns(private val count: Int) {
    private var index = -1
    private var again = false

    /** The next one's place, null once all were tried. */
    fun next(worked: Boolean): Int? {
        if (worked && !again && index >= 0) again = true
        else {
            index++
            again = false
        }
        return index.takeIf { it < count }
    }
}
