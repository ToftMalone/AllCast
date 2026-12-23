package com.allcast.capture.media

/**
 * Where a video is, on System.nanoTime(): the base of the encoder's and the protocols' timestamps, for its pictures and
 * its sound alike, so that they stay together on the TV. Media times in µs. Any thread.
 */
internal class MediaClock {
    private var mediaUs = 0L
    private var atNs = 0L
    private var running = false

    /** Runs from [mediaUs], reached at [atNs] (which may be a little ahead: nothing is late when it starts). */
    @Synchronized fun start(mediaUs: Long, atNs: Long) {
        this.mediaUs = mediaUs
        this.atNs = atNs
        running = true
    }

    /** Stops, and returns the media time it stands at. */
    @Synchronized fun stop(nowNs: Long): Long {
        mediaUs = position(nowNs)
        running = false
        return mediaUs
    }

    /** Stands still at [mediaUs]. */
    @Synchronized fun set(mediaUs: Long) {
        this.mediaUs = mediaUs
        running = false
    }

    /** The media time heard at [ns], null while it stands still. Before its start it is before the media time it starts from. */
    @Synchronized fun mediaAt(ns: Long): Long? = if (running) mediaUs + Math.floorDiv(ns - atNs, 1_000L) else null

    /** When [mediaUs] is due, null while it stands still. */
    @Synchronized fun dueNs(mediaUs: Long): Long? = if (running) atNs + (mediaUs - this.mediaUs) * 1_000 else null

    /** Where it is at [nowNs], still or not; never before the time it started from. */
    @Synchronized fun position(nowNs: Long): Long =
        if (running) mediaUs + (nowNs - atNs).coerceAtLeast(0) / 1_000 else mediaUs
}
