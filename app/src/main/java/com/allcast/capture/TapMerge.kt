package com.allcast.capture

import com.allcast.cast.Canvas
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode

/**
 * Two TVs at once (docs/cast-core.md §4): one encode serves both, so it fits what both take, the weaker TV's limits.
 * Pure, for the capture's taps (ScreenCapture.tap).
 */
object TapMerge {
    /**
     * What one encode can send to every TV of [requests]: the smallest frame, rate and bitrate, the shortest key-frame
     * interval (which keeps every HLS segment starting on a key frame), never shorter than [keyFloorS] allows to grow
     * (the shortest interval seen while the capture runs: an HLS stream already started keeps its segments valid), a
     * landscape canvas when the TVs differ. The sound fields are the first request's (each TV gets its own sound form).
     * One request comes back unchanged (with the key-frame floor).
     */
    fun merge(requests: List<StreamRequest>, keyFloorS: Int? = null): StreamRequest {
        require(requests.isNotEmpty())
        val first = requests.first()
        val key = (requests.map { it.keyFrameIntervalS } + listOfNotNull(keyFloorS)).min()
        if (requests.size == 1) return first.copy(keyFrameIntervalS = key)
        return first.copy(
            maxWidth = requests.minOf { it.maxWidth },
            maxHeight = requests.minOf { it.maxHeight },
            maxFps = requests.minOf { it.maxFps },
            maxBitrate = requests.minOf { it.maxBitrate },
            keyFrameIntervalS = key,
            canvas = if (requests.all { it.canvas == first.canvas }) first.canvas else Canvas.Landscape,
        )
    }

    /**
     * Whether going from [old] to [new] needs a new encoder: the frame, the rate or the canvas changed, or a shorter
     * key-frame interval is needed (the encoder cannot change it on the fly). The bitrate changes on the fly
     * (MirrorSource.setBitrate); a longer interval is not needed (the shorter one stays valid for everyone).
     */
    fun restarts(old: StreamRequest?, new: StreamRequest): Boolean =
        old == null || old.maxWidth != new.maxWidth || old.maxHeight != new.maxHeight || old.maxFps != new.maxFps ||
            old.canvas != new.canvas || new.keyFrameIntervalS < old.keyFrameIntervalS

    /**
     * The TV whose limits the picture fits when it is strictly the weaker of two ([requests] by name): fewer lines
     * first, then a lower rate, each capped by what the phone can make ([ceiling]). Null with one TV, or when neither
     * is weaker.
     */
    fun limiter(requests: Map<String, StreamRequest>, ceiling: VideoMode? = null): String? {
        if (requests.size < 2) return null
        fun lines(r: StreamRequest) = minOf(r.maxWidth, r.maxHeight).let { l -> ceiling?.let { minOf(l, it.lines) } ?: l }
        fun fps(r: StreamRequest) = r.maxFps.let { f -> ceiling?.let { minOf(f, it.fps) } ?: f }
        val sorted = requests.entries.sortedWith(compareBy({ lines(it.value) }, { fps(it.value) }))
        val a = sorted[0].value
        val b = sorted[1].value
        return if (lines(a) == lines(b) && fps(a) == fps(b)) null else sorted[0].key
    }
}
