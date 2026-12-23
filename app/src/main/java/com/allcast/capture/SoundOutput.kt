package com.allcast.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import com.allcast.stream.Aac
import java.io.Closeable

/**
 * The sound's way out, to the [bus]: blocks of 1024 samples (16-bit little-endian, interleaved), encoded to AAC-LC, or
 * published as they are for a protocol that takes PCM. Sets the bus's audio format (AAC's once its encoder gives it).
 * One thread: made, used and closed on it.
 */
internal class SoundOutput(
    private val bus: FrameBus,
    private val codec: AudioCodec,
    private val sampleRate: Int,
    private val channels: Int,
    private val bitrate: Int,
) : Closeable {
    private val frameBytes get() = Aac.FRAME_SAMPLES * channels * 2
    private val encoder = if (codec == AudioCodec.Aac) openEncoder() else null

    init {
        if (codec == AudioCodec.Pcm16) bus.setAudioFormat(AudioFormat(sampleRate, channels, AudioCodec.Pcm16, null, sampleRate * channels * 16))
    }

    /** One block, heard from [ptsUs] (CLOCK_MONOTONIC µs) on. [pcm] is copied: it may be used again at once. */
    fun write(pcm: ByteArray, ptsUs: Long) {
        if (encoder != null) encode(encoder, pcm, ptsUs) else bus.publish(EncodedFrame(Track.Audio, pcm.copyOf(), ptsUs, true))
    }

    private fun openEncoder(): MediaCodec? = runCatching {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameBytes * 2)
        }
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }.onFailure { Log.w(TAG, "AAC encoder", it) }.getOrNull()

    private val info = MediaCodec.BufferInfo()

    private fun encode(encoder: MediaCodec, pcm: ByteArray, ptsUs: Long) {
        val inIndex = encoder.dequeueInputBuffer(10_000)
        if (inIndex >= 0) {
            val buf = encoder.getInputBuffer(inIndex)!!
            buf.clear()
            buf.put(pcm)
            encoder.queueInputBuffer(inIndex, 0, pcm.size, ptsUs, 0)
        }
        // An output is waited for a little (the encoder works on its own thread: polled at once, an encoder that gives
        // each block's frame back at once would give it only with the next block, 21 ms later); once one came, the rest,
        // already there, is taken without waiting. An AAC encoder that holds a frame or two (its own delay) has the
        // previous block's frame ready: no wait at all, and no gain either.
        var waitUs = if (inIndex >= 0) OUTPUT_WAIT_US else 0L
        var turns = 0
        while (turns++ < MAX_OUTPUT_TURNS) {
            val out = encoder.dequeueOutputBuffer(info, waitUs)
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (out < 0) continue // format or buffers changed
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) waitUs = 0
            val buf = encoder.getOutputBuffer(out)
            if (buf != null && info.size > 0) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val bytes = ByteArray(info.size).also { buf.get(it) }
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    bus.setAudioFormat(AudioFormat(sampleRate, channels, AudioCodec.Aac, bytes, bitrate))
                } else {
                    if (bus.audio.value == null) bus.setAudioFormat(AudioFormat(sampleRate, channels, AudioCodec.Aac, Aac.config(sampleRate, channels), bitrate))
                    bus.publish(EncodedFrame(Track.Audio, bytes, info.presentationTimeUs, true))
                }
            }
            encoder.releaseOutputBuffer(out, false)
        }
    }

    override fun close() {
        encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
    }

    private companion object {
        const val TAG = "AllcastAudio"
        /** How long an output is waited for once a block is queued (µs), until the first one comes. */
        const val OUTPUT_WAIT_US = 5_000L
        /** Outputs taken after one block at most (there are one or two). */
        const val MAX_OUTPUT_TURNS = 8
    }
}
