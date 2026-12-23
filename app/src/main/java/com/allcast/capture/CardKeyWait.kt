package com.allcast.capture

import android.util.Log

/**
 * Waits for the key frame of the card drawn at [drawnNs] (GlRelay.showCard), encoded: one of the card's own [pictures],
 * never a repeat of the last picture before it stamped after it (the encoder may have taken the request there). Asked
 * again ([redraw]: the card drawn again as a key frame) until it comes. Its time (µs), null after [CARD_KEY_TIMEOUT_MS].
 */
internal suspend fun awaitCardKey(bus: FrameBus, pictures: CardPictures, drawnNs: Long, redraw: suspend () -> Unit): Long? {
    // The key frames turned down, for the log (an encoder that re-times its pictures shows here).
    val turnedDown = java.util.concurrent.ConcurrentLinkedQueue<Long>()
    val accept = { pts: Long -> pictures.contains(pts).also { if (!it && turnedDown.size < 8) turnedDown += pts } }
    var left = CARD_KEY_TIMEOUT_MS
    while (left > 0) {
        val step = minOf(left, CARD_KEY_RETRY_MS)
        bus.awaitKeyFrame(drawnNs / 1000, step, accept)?.let { return it }
        left -= step
        if (left > 0) {
            Log.i(TAG, "TV card: no key frame of the card yet (drawn at ${drawnNs / 1000} µs, key frames turned down: $turnedDown), drawn again as one")
            redraw()
        }
    }
    Log.i(TAG, "TV card: no key frame of the card in $CARD_KEY_TIMEOUT_MS ms (drawn at ${drawnNs / 1000} µs, key frames turned down: $turnedDown)")
    return null
}

private const val TAG = "AllcastCapture"

/** How long the card's key frame is waited for, and how often it is asked again meanwhile. */
private const val CARD_KEY_TIMEOUT_MS = 1_000L
private const val CARD_KEY_RETRY_MS = 350L
