package com.allcast.capture

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.allcast.cast.CaptureStats
import com.allcast.stream.H264
import java.io.Closeable
import java.util.ArrayDeque

/**
 * H.264 encoder fed by a Surface (the GL relay's or the VirtualDisplay's), publishing to a [FrameBus]:
 * - low-latency settings where the codec takes them: no B-frames, realtime priority, CBR, the previous frame repeated
 *   when the screen does not change (so a still screen still sends frames), periodic IDR every keyFrameIntervalS;
 * - SPS and PPS go to the bus's VideoFormat and are put in front of every key frame (Annex-B access units);
 * - [requestKeyFrame] and [setBitrate] act at once (PARAMETER_KEY_REQUEST_SYNC_FRAME, PARAMETER_KEY_VIDEO_BITRATE).
 * [create] tries the configuration, then simpler ones, then smaller sizes, as encoders refuse some combinations.
 */
class VideoEncoder private constructor(
    private val codec: MediaCodec,
    val config: EncoderConfig,
    val inputSurface: Surface,
    private val bus: FrameBus,
    private val generation: Int,
    private val thread: HandlerThread,
) : Closeable {
    @Volatile private var closed = false
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private val window = ArrayDeque<LongArray>() // (timeMs, bytes)
    @Volatile var stats = CaptureStats(config.width, config.height)
        private set
    @Volatile var bitrate = config.bitrate
        private set

    private fun start() {
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (closed) return
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        onOutput(data, info)
                    }
                    codec.releaseOutputBuffer(index, false)
                } catch (e: IllegalStateException) {
                    // Released meanwhile.
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.w(TAG, "encoder error", e)
                onFailure?.invoke(e)
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                val s = format.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                val p = format.getByteBuffer("csd-1")?.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                if (s != null && p != null) parameterSets(H264.annexB(H264.nals(s) + H264.nals(p)))
            }
        }, Handler(thread.looper))
        codec.start()
    }

    /** Set by the owner: the encoder died (the capture then stops or restarts it). */
    @Volatile var onFailure: ((Exception) -> Unit)? = null

    private fun parameterSets(annexB: ByteArray) {
        for (n in H264.nals(annexB)) when (H264.type(n)) {
            H264.NAL_SPS -> sps = n
            H264.NAL_PPS -> pps = n
        }
        val s = sps ?: return
        val p = pps ?: return
        val parsed = H264.parseSps(s)
        bus.setVideoFormat(VideoFormat(parsed?.width ?: config.width, parsed?.height ?: config.height, config.fps, bitrate, s, p, generation))
    }

    private fun onOutput(data: ByteArray, info: MediaCodec.BufferInfo) {
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            parameterSets(data)
            return
        }
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || H264.isKeyFrame(data)
        var au = data
        if (key) {
            val nals = H264.nals(data)
            // Some encoders put SPS/PPS in the key frame (PREPEND_HEADER_TO_SYNC_FRAMES): keep them current.
            if (nals.any { H264.type(it) == H264.NAL_SPS }) parameterSets(data)
            else {
                val s = sps
                val p = pps
                if (s != null && p != null) au = H264.annexB(listOf(s, p) + nals)
            }
        }
        bus.publish(EncodedFrame(Track.Video, au, info.presentationTimeUs, key, generation))
        measure(data.size)
    }

    private fun measure(bytes: Int) {
        val now = System.nanoTime() / 1_000_000
        synchronized(window) {
            window.addLast(longArrayOf(now, bytes.toLong()))
            while (window.isNotEmpty() && now - window.first()[0] > 2_000) window.removeFirst()
            val span = (now - window.first()[0]).coerceAtLeast(1)
            if (window.size >= 2 && span >= 500) {
                val frames = window.size - 1
                val total = window.sumOf { it[1] } - window.first()[1]
                stats = CaptureStats(config.width, config.height, Math.round(frames * 1000.0 / span).toInt(), (total * 8_000 / span).toInt())
            }
        }
    }

    fun requestKeyFrame() {
        if (closed) return
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    fun setBitrate(bitsPerSecond: Int) {
        if (closed) return
        bitrate = bitsPerSecond
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitsPerSecond) }) }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "AllcastEncoder"

        /** The hardware H.264 encoder, else any. */
        private fun encoderName(): String? {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
            }
            return (infos.firstOrNull { it.isHardwareAccelerated } ?: infos.firstOrNull())?.name
        }

        /**
         * What the H.264 encoder [encoderName] takes, from its MediaCodecInfo: the performance points it declares
         * (Android 10+: sizes and rates it sustains, measured by the vendor), else its declared size and rate limits
         * ([MediaCodecInfo.VideoCapabilities.areSizeAndRateSupported]). [EncoderCaps.Any] when no encoder is listed.
         */
        val caps: EncoderCaps by lazy {
            val name = runCatching { encoderName() }.getOrNull() ?: return@lazy EncoderCaps.Any
            val video = runCatching {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == name }
                    ?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
            }.getOrNull() ?: return@lazy EncoderCaps.Any
            val points = runCatching { video.supportedPerformancePoints }.getOrNull().orEmpty()
            EncoderCaps { w, h, fps ->
                runCatching {
                    // The sizes either way round: a portrait or landscape frame of the same area.
                    val declared = video.areSizeAndRateSupported(w, h, fps.toDouble()) || video.areSizeAndRateSupported(h, w, fps.toDouble())
                    declared && (points.isEmpty() || points.any { it.covers(MediaCodecInfo.VideoCapabilities.PerformancePoint(w, h, fps)) })
                }.getOrDefault(false)
            }
        }

        /**
         * Whether this phone can make 4K from its screen: its encoder takes 3840 × 2160 at 30 fps and its screen has the
         * lines for it (the Settings page offers 4K only then). False when the encoder's limits are not known.
         */
        fun canMake4k(context: Context): Boolean = runCatching {
            val b = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            caps !== EncoderCaps.Any && QualityPolicy.canMake4k(b.width(), b.height(), caps)
        }.getOrDefault(false)

        private fun format(c: EncoderConfig, level: Int, codecInfo: MediaCodecInfo?): MediaFormat =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, c.width, c.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, c.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, c.fps)
                // The screen gives as many frames as it draws (up to its refresh rate, 90 or 120 Hz): the receiver
                // gets no more than the negotiated rate (frames past it are dropped before the encoder). A hot phone's
                // lower rate (QualityPolicy's heat step, EncoderConfig.capFps) is enforced the same way.
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, c.fps.toFloat())
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, c.keyFrameIntervalS)
                // A still screen keeps sending frames (receivers time out without them), 10 per second.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                if (level >= 1) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, levelFor(c))
                    val caps = codecInfo?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    if (caps?.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    }
                }
                if (level >= 2) setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }

        private fun levelFor(c: EncoderConfig): Int {
            val mbps = (c.width / 16) * (c.height / 16) * c.fps
            return when {
                mbps <= 108_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
                mbps <= 245_760 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
                mbps <= 522_240 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                else -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            }
        }

        /**
         * A started encoder for [config], or null when none would take it: tries the full low-latency settings, then
         * without headers on key frames, then the plain settings; then 3/4 of the size, twice.
         */
        fun create(config: EncoderConfig, bus: FrameBus, generation: Int, screenWidth: Int, screenHeight: Int): VideoEncoder? {
            val name = encoderName() ?: return null
            val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == name }
            var c = config
            repeat(3) {
                for (level in intArrayOf(2, 1, 0)) {
                    val codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull() ?: return null
                    val ok = runCatching { codec.configure(format(c, level, info), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
                    if (ok.isFailure) {
                        Log.i(TAG, "configure ${c.width}x${c.height}@${c.fps} level $level refused: ${ok.exceptionOrNull()}")
                        codec.release()
                        continue
                    }
                    val surface = runCatching { codec.createInputSurface() }.getOrNull()
                    if (surface == null) { codec.release(); continue }
                    val thread = HandlerThread("allcast-video-enc").apply { start() }
                    val e = VideoEncoder(codec, c, surface, bus, generation, thread)
                    if (runCatching { e.start() }.isSuccess) return e
                    e.close()
                }
                c = c.scaled(0.75, screenWidth, screenHeight)
            }
            return null
        }
    }
}
