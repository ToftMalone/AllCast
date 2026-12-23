package com.allcast.capture.media

import android.os.Process
import android.util.Log
import com.allcast.capture.AudioCodec
import com.allcast.capture.FrameBus
import com.allcast.capture.SoundOutput
import com.allcast.stream.Aac
import java.io.Closeable

/**
 * The sound of a cast of photos and videos: a steady track of 1024-sample blocks, each published when its time comes
 * (CLOCK_MONOTONIC), with the video's sound in it ([source], read on the same clock as its pictures) or silence. It runs
 * from the start, photos included: the protocols wait for an audio format, and receivers use the sound as their clock.
 * Paced as AudioCapture's silence. Nothing is encoded, once the format is known, while no protocol takes the sound or
 * the capture is [idle].
 */
internal class MediaSound(
    private val bus: FrameBus,
    private val codec: AudioCodec,
    private val sampleRate: Int,
    private val channels: Int,
    private val bitrate: Int = 128_000,
) : Closeable {
    /** The video on the TV, null for a photo. */
    @Volatile var source: PcmSource? = null

    /** « Sound of the video on the TV »: off, silence is sent. */
    @Volatile var on = true

    @Volatile var idle = false

    @Volatile private var running = false
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "allcast-media-sound").apply { start() }
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val output = SoundOutput(bus, codec, sampleRate, channels, bitrate)
        val samples = ShortArray(Aac.FRAME_SAMPLES * channels)
        val bytes = ByteArray(samples.size * 2)
        var done = 0L
        var anchorUs = System.nanoTime() / 1000
        try {
            while (running) {
                val now = System.nanoTime() / 1000
                var pts = anchorUs + done * 1_000_000 / sampleRate
                val wait = pts - now
                if (wait > 0) Thread.sleep(wait / 1000, ((wait % 1000) * 1000).toInt())
                else if (-wait > LATE_US) {
                    // The thread was held up (the phone slept, an encoder start): from now on, not one block after another.
                    anchorUs = now
                    done = 0
                    pts = now
                }
                done += Aac.FRAME_SAMPLES
                if (bus.audio.value != null && (idle || bus.audioConsumers.value == 0)) continue
                if (on && source?.read(pts, samples) == true) toBytes(samples, bytes) else bytes.fill(0)
                output.write(bytes, pts)
            }
        } catch (e: InterruptedException) {
            // Closing.
        } catch (e: Exception) {
            Log.w(TAG, "media sound", e)
        } finally {
            output.close()
        }
    }

    override fun close() {
        running = false
        thread?.interrupt()
        thread?.join(1000)
        thread = null
    }

    private companion object {
        const val TAG = "AllcastMedia"
        /** The blocks and the clock this far apart: anchored again. */
        const val LATE_US = 100_000L
    }
}

/** 16-bit samples as little-endian bytes. */
internal fun toBytes(samples: ShortArray, out: ByteArray) {
    var o = 0
    for (s in samples) {
        out[o++] = s.toByte()
        out[o++] = (s.toInt() shr 8).toByte()
    }
}
