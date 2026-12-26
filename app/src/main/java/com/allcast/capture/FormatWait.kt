package com.allcast.capture

import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.StreamFormat
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Waits for the encoder's first format of [generation], or of a newer encoder that took its place meanwhile (and the audio one when [wantAudio]), or for the capture to
 * end: a capture that ends while it waits (encoder failure, projection stopped, closed) answers at once with its
 * error, never with a wait that no one ends. Runs on the caller's dispatcher, never on the capture's thread (which
 * quits on close, dropping any pending timeout).
 */
internal suspend fun awaitStreamFormat(
    video: StateFlow<VideoFormat?>,
    audio: StateFlow<AudioFormat?>,
    ended: StateFlow<CastError?>,
    generation: Int,
    wantAudio: Boolean,
    timeoutMs: Long,
): CastResult<StreamFormat> {
    val first = withTimeoutOrNull(timeoutMs) {
        combine(video, ended) { v, e -> v to e }.first { (v, e) -> e != null || (v != null && v.generation >= generation) }
    } ?: return CastResult.Err(ended.value ?: CastError.CaptureFailed("no video format"))
    first.second?.let { return CastResult.Err(it) }
    val format = first.first!!
    if (!wantAudio) return CastResult.Ok(StreamFormat(format, null))
    val sound = withTimeoutOrNull(timeoutMs) {
        combine(audio, ended) { a, e -> a to e }.first { (a, e) -> e != null || a != null }
    }
    sound?.second?.let { return CastResult.Err(it) }
    ended.value?.let { return CastResult.Err(it) }
    return CastResult.Ok(StreamFormat(format, sound?.first))
}
