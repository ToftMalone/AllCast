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
import java.util.concurrent.CopyOnWriteArrayList

/** One form of the sound a TV takes: its codec, sample rate and channels. */
data class AudioSpec(val codec: AudioCodec, val rate: Int, val channels: Int) {
    override fun toString() = "$codec $rate Hz ×$channels"
}

/**
 * The phone's sound for the TVs: what apps play (AudioPlaybackCapture, through the session's MediaProjection; apps
 * may opt out, and the microphone is never recorded), recorded once at [recordRate] Hz × [recordChannels], then sent in
 * each form a TV takes ([attach]: an [AudioOutput] per form, AAC-LC or raw PCM 16-bit, resampled when its rate or
 * channels differ from the recording's: two TVs at once, Google Cast's AAC at 48 kHz and AirPlay's live PCM at 44.1 kHz).
 * The track always runs, so that TVs get a steady stream: with « Son sur la TV » off, when paused, or when capture is
 * not possible, it carries silence. Nothing is encoded nor published for a form, once its format is known, while no
 * protocol takes it ([FrameBus.audioConsumers]) or the capture is [idle] and silenced (the TV lost, too hot, or taking
 * nothing while paused). Timestamps follow the samples (CLOCK_MONOTONIC µs, re-anchored when the clock and the samples
 * drift apart by more than 100 ms).
 */
class AudioCapture(
    private val projection: MediaProjection,
    private val recordRate: Int = 48_000,
    private val recordChannels: Int = 2,
    private val bitrate: Int = 128_000,
    private val listener: Listener? = null,
) : Closeable {
    /**
     * The sound in one form ([spec]) for the buses that take it. Its codec and resampler live on the sound's thread;
     * [buses] change on the capture's.
     */
    inner class AudioOutput internal constructor(val spec: AudioSpec) {
        val buses = CopyOnWriteArrayList<FrameBus>()
        /** Its format once known (PCM at once, AAC from the codec's config): set on every bus, and on one attached later. */
        @Volatile var format: AudioFormat? = null
            internal set
        /** Its AAC encoder could not be made (a phone that runs one at most): its TVs get the pictures only. */
        @Volatile var failed = false
            internal set
        /** No bus left: the sound's thread releases its codec and drops it. */
        @Volatile internal var removed = false
        internal var codec: MediaCodec? = null
        internal var codecTried = false
        internal val resampler: Resampler? =
            if (spec.rate != recordRate || spec.channels != recordChannels) Resampler(recordRate, spec.rate, recordChannels, spec.channels) else null

        /** Someone takes this form now. */
        internal fun heard() = buses.any { it.audioConsumers.value > 0 }

        internal fun announce(f: AudioFormat) {
            format = f
            for (b in buses) b.setAudioFormat(f)
        }
    }

    private val outputs = CopyOnWriteArrayList<AudioOutput>()

    /** The recording's rate and channels (fixed for its life). */
    val records: Pair<Int, Int> get() = recordRate to recordChannels

    /** The forms sent now. */
    val forms: List<AudioOutput> get() = outputs.filter { !it.removed }

    /**
     * Sends the sound to [bus] in the form [spec]: the output of that form, made if none sends it yet (resampled when
     * its rate differs from the recording's). Its format, when known, goes on the bus at once.
     */
    fun attach(spec: AudioSpec, bus: FrameBus): AudioOutput {
        detach(bus)
        val out = outputs.firstOrNull { it.spec == spec && !it.removed } ?: AudioOutput(spec).also { outputs += it }
        out.buses += bus
        out.format?.let(bus::setAudioFormat)
        if (spec.codec == AudioCodec.Pcm16 && out.format == null) {
            out.announce(AudioFormat(spec.rate, spec.channels, AudioCodec.Pcm16, null, spec.rate * spec.channels * 16))
        }
        return out
    }

    /** [bus] takes no sound from here any more; a form with no bus left is dropped (its codec released). */
    fun detach(bus: FrameBus) {
        for (o in outputs) {
            if (o.buses.remove(bus)) {
                bus.setAudioFormat(null)
                if (o.buses.isEmpty()) {
                    o.removed = true
                    if (!running) outputs -= o
                }
            }
        }
    }

    /** The output that sends to [bus], null when none does. */
    fun outputOf(bus: FrameBus): AudioOutput? = outputs.firstOrNull { !it.removed && bus in it.buses }

    /** What the capture does, for the journal and the phone's mute ([PhoneMute]); called on the capture's thread. */
    interface Listener {
        /** The AudioRecord opened ([open]) or not, with what Android said ([detail], null past the journal's limit): once per change. */
        fun onRecord(open: Boolean, detail: String?)
        /** Each block read from the AudioRecord: its peak, 0 to 32767 (before a pause replaces it with silence). */
        fun onLevel(peak: Int)
        /** The form [spec] cannot be encoded (its AAC encoder refused): its TVs get no sound. */
        fun onOutputFailed(spec: AudioSpec) {}
    }

    @Volatile private var running = false
    @Volatile private var capture = false
    @Volatile var silenced = false
    /** The capture encodes nothing at all (ScreenCapture.setIdle): silenced blocks are dropped, not encoded. */
    @Volatile var idle = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    /** The last state told to [listener] (null: nothing yet), and when the AudioRecord may be tried again. */
    private var told: String? = null
    private var toldCount = 0
    @Volatile private var nextTryNs = 0L

    /** Sends the phone's sound ([on]) or silence. */
    fun setCapture(on: Boolean) {
        if (on && !capture) nextTryNs = 0
        capture = on
    }

    fun start(soundOn: Boolean) {
        if (running) return
        capture = soundOn
        running = true
        thread = Thread({ loop() }, "allcast-audio").apply { start() }
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked by the caller (« Son sur la TV » asks for it).
    private fun openRecord(): AudioRecord? {
        // A capture that cannot open is tried again every 2 s, not at every block of silence.
        val nowNs = System.nanoTime()
        if (nowNs < nextTryNs) return null
        nextTryNs = nowNs + RETRY_NS
        val r = runCatching {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val format = android.media.AudioFormat.Builder()
                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(recordRate)
                .setChannelMask(if (recordChannels == 2) android.media.AudioFormat.CHANNEL_IN_STEREO else android.media.AudioFormat.CHANNEL_IN_MONO)
                .build()
            val min = AudioRecord.getMinBufferSize(recordRate, format.channelMask, format.encoding)
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(min, FRAME_BYTES * 8))
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                throw IllegalStateException("AudioRecord state ${rec.state}")
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                rec.release()
                throw IllegalStateException("AudioRecord recording state ${rec.recordingState}")
            }
            rec
        }
        r.exceptionOrNull()?.let { Log.w(TAG, "playback capture unavailable", it) }
        val rec = r.getOrNull()
        tell(
            rec != null,
            if (rec != null) "AudioRecord open: playback capture of media, games and unknown usages, ${recordRate} Hz ×$recordChannels, PCM 16-bit"
            else "AudioRecord failed: ${r.exceptionOrNull()?.let { "${it.javaClass.simpleName} ${it.message ?: ""}".trim() }}; silence is sent, tried again every 2 s",
        )
        return rec
    }

    private fun tell(open: Boolean, detail: String) {
        if (detail == told) return
        told = detail
        // A record that keeps opening and failing would fill the journal: past [MAX_TOLD] lines, only the state goes on.
        toldCount++
        listener?.onRecord(
            open,
            when {
                toldCount <= MAX_TOLD -> detail
                toldCount == MAX_TOLD + 1 -> "$detail (further AudioRecord changes are not noted)"
                else -> null
            },
        )
    }

    private val frameBytes get() = Aac.FRAME_SAMPLES * recordChannels * 2

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val pcm = ByteArray(frameBytes)
        val silence = ByteArray(frameBytes)
        val shorts = ShortArray(Aac.FRAME_SAMPLES * recordChannels)
        var samples = 0L
        var anchorUs = System.nanoTime() / 1000
        val frameUs = Aac.FRAME_SAMPLES * 1_000_000L / recordRate
        try {
            while (running) {
                val wantCapture = capture
                if (wantCapture && record == null) record = openRecord()
                if (!wantCapture && record != null) { closeRecord(); tell(false, "AudioRecord closed: silence is sent") }
                val rec = record
                val data: ByteArray
                if (rec != null) {
                    var off = 0
                    while (off < pcm.size && running) {
                        val n = rec.read(pcm, off, pcm.size - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off < pcm.size) {
                        closeRecord()
                        tell(false, "AudioRecord stopped giving sound (read $off of ${pcm.size} bytes): opened again")
                        continue
                    }
                    listener?.onLevel(SoundLevelLog.peak(pcm))
                    data = if (silenced) silence else pcm
                } else {
                    // Silence at the pace of real time.
                    val due = anchorUs + (samples * 1_000_000 / recordRate)
                    val wait = due - System.nanoTime() / 1000
                    if (wait > 0) Thread.sleep(wait / 1000, ((wait % 1000) * 1000).toInt())
                    data = silence
                }
                var pts = anchorUs + samples * 1_000_000 / recordRate
                val now = System.nanoTime() / 1000
                if (kotlin.math.abs(now - frameUs - pts) > 100_000) {
                    anchorUs = now - frameUs
                    samples = 0
                    pts = anchorUs
                }
                samples += Aac.FRAME_SAMPLES
                var shortsRead = false
                for (out in outputs) {
                    if (out.removed) {
                        release(out)
                        continue
                    }
                    // Nobody to hear it: the block is dropped (the format, which a protocol's start waits for, comes first).
                    val unheard = out.format != null && (!out.heard() || (idle && data === silence))
                    if (unheard || out.failed) continue
                    val r = out.resampler
                    val block: ByteArray
                    val at: Long
                    if (r == null) {
                        block = data
                        at = pts
                    } else {
                        if (!shortsRead) {
                            java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                            shortsRead = true
                        }
                        val o = r.process(shorts, Aac.FRAME_SAMPLES)
                        if (o.isEmpty()) continue
                        block = ByteArray(o.size * 2)
                        java.nio.ByteBuffer.wrap(block).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(o)
                        at = pts - r.lastLeadUs
                    }
                    when (out.spec.codec) {
                        AudioCodec.Aac -> {
                            val codec = out.codec ?: if (out.codecTried) null else openEncoder(out).also { out.codec = it; out.codecTried = true }
                            if (codec == null) {
                                out.failed = true
                                listener?.onOutputFailed(out.spec)
                                continue
                            }
                            encode(codec, out, block, at)
                        }
                        AudioCodec.Pcm16 -> {
                            for (b in out.buses) b.publish(EncodedFrame(Track.Audio, if (block === data) data.copyOf() else block, at, true))
                        }
                    }
                }
            }
        } catch (e: InterruptedException) {
            // Closing.
        } catch (e: Exception) {
            Log.w(TAG, "audio loop", e)
            // No more sound will come: the phone must not stay muted for a capture that stopped.
            if (running) tell(false, "audio loop stopped: ${e.javaClass.simpleName} ${e.message ?: ""}".trim())
        } finally {
            closeRecord()
            for (o in outputs) release(o)
        }
    }

    /** Releases [out]'s codec (the sound's thread) and forgets it once no bus takes it. */
    private fun release(out: AudioOutput) {
        out.codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        out.codec = null
        if (out.removed) outputs -= out
    }

    private fun openEncoder(out: AudioOutput): MediaCodec? = runCatching {
        val spec = out.spec
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, spec.rate, spec.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Aac.FRAME_SAMPLES * spec.channels * 2 * 4)
        }
        MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
    }.onFailure { Log.w(TAG, "AAC encoder", it) }.getOrNull()

    private val info = MediaCodec.BufferInfo()

    private fun encode(encoder: MediaCodec, out: AudioOutput, pcm: ByteArray, ptsUs: Long) {
        val spec = out.spec
        val inIndex = encoder.dequeueInputBuffer(10_000)
        if (inIndex >= 0) {
            val buf = encoder.getInputBuffer(inIndex)!!
            buf.clear()
            buf.put(pcm)
            encoder.queueInputBuffer(inIndex, 0, pcm.size, ptsUs, 0)
        }
        while (true) {
            val index = encoder.dequeueOutputBuffer(info, 0)
            if (index < 0) break
            val buf = encoder.getOutputBuffer(index)
            if (buf != null && info.size > 0) {
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val bytes = ByteArray(info.size).also { buf.get(it) }
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    out.announce(AudioFormat(spec.rate, spec.channels, AudioCodec.Aac, bytes, bitrate))
                } else {
                    if (out.format == null) out.announce(AudioFormat(spec.rate, spec.channels, AudioCodec.Aac, Aac.config(spec.rate, spec.channels), bitrate))
                    for (b in out.buses) b.publish(EncodedFrame(Track.Audio, bytes, info.presentationTimeUs, true))
                }
            }
            encoder.releaseOutputBuffer(index, false)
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
        const val RETRY_NS = 2_000_000_000L
        const val MAX_TOLD = 20
    }
}
