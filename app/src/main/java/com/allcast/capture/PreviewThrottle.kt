package com.allcast.capture

/**
 * When the session page's preview is made again: at most once per [intervalMs] (by the readback's clock), whatever
 * the readback's own rate. Used on one thread (the GL relay's).
 */
class PreviewThrottle(private val intervalMs: Long) {
    private var last = Long.MIN_VALUE

    /** True when a preview is due at [now] (ms); it then counts as made. */
    fun due(now: Long): Boolean {
        if (last != Long.MIN_VALUE && now - last < intervalMs) return false
        last = now
        return true
    }
}
