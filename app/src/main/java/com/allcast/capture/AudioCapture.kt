package com.allcast.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import com.allcast.stream.Aac
import java.io.Closeable

/**
 * The phone's sound for the TV: what apps play (AudioPlaybackCapture, through the session's MediaProjection; apps
 * may opt out, and the microphone is never recorded), encoded to AAC-LC, or raw PCM 16-bit for receivers that take it.
 * The track always runs, so that TVs get a steady stream: with « Son sur la TV » off, when paused, or when capture is
 * not possible, it carries silence. Timestamps follow the samples (CLOCK_MONOTONIC µs, re-anchored when the clock and
 * the samples drift apart by more than 100 ms).
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val bus: FrameBus,
    private val codec: AudioCodec = AudioCodec.Aac,
    private val sampleRate: Int = 48_000,
    private val channels: Int = 2,
    private val bitrate: Int = 128_000,
) : Closeable {
    @Volatile private var running = false
    @Volatile private var capture = false
    @Volatile var silenced = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null

    /** Sends the phone's sound ([on]) or silence. */
    fun setCapture(on: Boolean) {
        capture = on
    }

    fun start(soundOn: Boolean) {
        if (running) return
        capture = soundOn
        running = true
        thread = Thread({ loop() }, "allcast-audio").apply { start() }
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked by the caller (« Son sur la TV » asks for it).
    private fun openRecord(): AudioRecord? = runCatching {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val format = android.media.AudioFormat.Builder()
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(if (channels == 2) android.media.AudioFormat.CHANNEL_IN_STEREO else android.media.AudioFormat.CHANNEL_IN_MONO)
            .build()
        val min = AudioRecord.getMinBufferSize(sampleRate, format.channelMask, format.encoding)
        AudioRecord.Builder()
            .setAudioPlaybackCaptureConfig(config)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(min, FRAME_BYTES * 8))
            .build()
            .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            ?.also { it.startRecording() }
    }.onFailure { Log.w(TAG, "playback capture unavailable", it) }.getOrNull()

    private val frameBytes get() = Aac.FRAME_SAMPLES * channels * 2

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val encoder = if (codec == AudioCodec.Aac) openEncoder() else null
        if (codec == AudioCodec.Pcm16) bus.setAudioFormat(AudioFormat(sampleRate, channels, AudioCodec.Pcm16, null, sampleRate * channels * 16))
        val pcm = ByteArray(frameBytes)
        val silence = ByteArray(frameBytes)
        var samples = 0L
        var anchorUs = System.nanoTime() / 1000
        val frameUs = Aac.FRAME_SAMPLES * 1_000_000L / sampleRate
        try {
            while (running) {
                val wantCapture = capture
                if (wantCapture && record == null) record = openRecord()
                if (!wantCapture && record != null) closeRecord()
                val rec = record
                val data: ByteArray
                if (rec != null) {
                    var off = 0
                    while (off < pcm.size && running) {
                        val n = rec.read(pcm, off, pcm.size - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off < pcm.size) { closeRecord(); continue }
                    data = if (silenced) silence else pcm
                } else {
                    // Silence at the pace of real time.
                    val due = anchorUs + (samples * 1_000_000 / sampleRate)
                    val wait = due - System.nanoTime() / 1000
                    if (wait > 0) Thread.sleep(wait / 1000, ((wait % 1000) * 1000).toInt())
                    data = silence
                }
                var pts = anchorUs + samples * 1_000_000 / sampleRate
                val now = System.nanoTime() / 1000
                if (kotlin.math.abs(now - frameUs - pts) > 100_000) {
                    anchorUs = now - frameUs
                    samples = 0
                    pts = anchorUs
                }
                samples += Aac.FRAME_SAMPLES
                if (encoder != null) encode(encoder, data, pts) else bus.publish(EncodedFrame(Track.Audio, data.copyOf(), pts, true))
            }
        } catch (e: InterruptedException) {
            // Closing.
        } catch (e: Exception) {
            Log.w(TAG, "audio loop", e)
        } finally {
            closeRecord()
            encoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        }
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
        while (true) {
            val out = encoder.dequeueOutputBuffer(info, 0)
            if (out < 0) break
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

    private fun closeRecord() {
        record?.let { r -> runCatching { r.stop() }; runCatching { r.release() } }
        record = null
    }

    override fun close() {
        running = false
        thread?.interrupt()
        thread?.join(1000)
        thread = null
    }

    private companion object {
        const val TAG = "AllcastAudio"
        const val FRAME_BYTES = 1024 * 2 * 2
    }
}
