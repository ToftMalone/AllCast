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
import com.allcast.cast.HevcMemory
import com.allcast.model.VideoCodec
import com.allcast.stream.H264
import com.allcast.stream.H265
import java.io.Closeable
import java.nio.ByteBuffer

/**
 * H.264 encoder fed by a Surface (the GL relay's or the VirtualDisplay's), publishing to a [FrameBus]:
 * - low-latency settings where the codec takes them: no B-frames, realtime priority, CBR, the previous frame repeated
 *   when the screen does not change (so a still screen still sends frames), periodic IDR every keyFrameIntervalS;
 * - SPS and PPS go to the bus's VideoFormat and are put in front of every key frame (Annex-B access units); the SPS
 *   states that no frame is reordered ([H264.lowLatencySps]), so that the TV's decoder shows each frame at once instead of
 *   holding several (unless the encoder turns out to make B-frames: then the encoder's own SPS goes on);
 * - [requestKeyFrame] and [setBitrate] act at once (PARAMETER_KEY_REQUEST_SYNC_FRAME, PARAMETER_KEY_VIDEO_BITRATE);
 * - [suspend] encodes nothing at all (PARAMETER_KEY_SUSPEND) until it is lifted, with a key frame first.
 * Each output buffer is copied once, straight into the access unit published (the parameter sets in front of a key
 * frame included); a key frame is told by its flag, or by its first units, read in place.
 * [create] tries the configuration, then simpler ones, then smaller sizes, as encoders refuse some combinations.
 *
 * HEVC ([VideoCodec.Hevc], when a receiver took it, in any quality): the phone's hardware HEVC encoder, Main profile,
 * the same low-latency settings (KEY_LATENCY 1, operating rate, realtime priority, no B-frames, CBR, the vendor's
 * low-latency mode); VPS, SPS and PPS go in front of every key frame (IDR or CRA). Its SPS states that no picture is
 * reordered (`sps_max_num_reorder_pics` 0, [H265.lowLatencySps]: HEVC says it in the SPS itself, not in the VUI), on the
 * same terms as H.264's.
 */
class VideoEncoder private constructor(
    private val codec: MediaCodec,
    val config: EncoderConfig,
    val inputSurface: Surface,
    private val bus: FrameBus,
    private val generation: Int,
    private val thread: HandlerThread,
    /** Whether the codec was configured with no B-frames (KEY_MAX_B_FRAMES 0): only then is the SPS rewritten. */
    noBFrames: Boolean,
    /** What the encoder makes: H.264, or HEVC for a receiver that took it. */
    val videoCodec: VideoCodec = VideoCodec.H264,
) : Closeable {
    private val hevc = videoCodec == VideoCodec.Hevc
    @Volatile private var closed = false

    /** Another encoder takes its place, and it is about to be closed: what it still makes is dropped, never sent after the new one's. */
    @Volatile var retired = false
    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    /** The encoder's own SPS and the one sent for it ([H264.lowLatencySps], [H265.lowLatencySps]), so each is rewritten once. */
    private var rawSps: ByteArray? = null
    private var sentSps: ByteArray? = null
    /** HEVC: the encoder's own VPS and the one sent for it ([H265.lowLatencyVps]), and the journal's words on it. */
    private var rawVps: ByteArray? = null
    private var sentVps: ByteArray? = null
    private var vpsNote: String? = null
    /** Whether the SPS is rewritten: only while frames come in order (no B-frames). The encoder's thread. */
    private var rewriteSps = noBFrames
    private var lastPtsUs = Long.MIN_VALUE
    private val rate = OutputRate()
    @Volatile var bitrate = config.bitrate
        private set
    @Volatile private var suspended = false

    private fun start() {
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (closed) return
                try {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null && info.size > 0 && !retired) onOutput(buf, info)
                    codec.releaseOutputBuffer(index, false)
                } catch (e: IllegalStateException) {
                    // Released meanwhile.
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                Log.w(TAG, "encoder error", e)
                // H.264 again from the next cast on: an HEVC encoder that dies is not tried again in this run.
                if (hevc && failureCounts()) HevcMemory.encoderFailed("the HEVC encoder failed during a stream (${e.diagnosticInfo})")
                onFailure?.invoke(e)
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                if (hevc) {
                    // HEVC: csd-0 holds the VPS, SPS and PPS together.
                    format.getByteBuffer("csd-0")?.let { b -> parameterSets(ByteArray(b.remaining()).also { b.get(it) }) }
                    return
                }
                val s = format.getByteBuffer("csd-0")?.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                val p = format.getByteBuffer("csd-1")?.let { b -> ByteArray(b.remaining()).also { b.get(it) } }
                if (s != null && p != null) parameterSets(H264.annexB(H264.nals(s) + H264.nals(p)))
            }
        }, Handler(thread.looper))
        codec.start()
    }

    /** Set by the owner: the encoder died (the capture then stops or restarts it). */
    @Volatile var onFailure: ((Exception) -> Unit)? = null

    /**
     * Set by the owner: whether a failure now says something of the encoder, for the next casts ([HevcMemory]). Not
     * while a video decoder shares the phone's codecs with it (capture/media/).
     */
    @Volatile var failureCounts: () -> Boolean = { true }

    /** Set by the owner: each picture made (its time in µs, whether it is a key frame, its bytes), on the encoder's thread. */
    @Volatile var onPicture: ((ptsUs: Long, key: Boolean, bytes: Int) -> Unit)? = null

    /** Set by the owner: a line for the technical journal (said once per encoder). */
    @Volatile var onNote: ((String) -> Unit)? = null
    private var spsNoted = false

    /** The SPS sent for the encoder's [raw] one: stating no reordering while [rewriteSps]. */
    private fun outgoingSps(raw: ByteArray): ByteArray {
        if (!rewriteSps) {
            if (hevc) noteHevcSps(raw, raw)
            return raw
        }
        if (raw.contentEquals(rawSps)) return sentSps ?: raw
        val out = if (hevc) H265.lowLatencySps(raw) else H264.lowLatencySps(raw)
        rawSps = raw
        sentSps = out
        if (hevc) {
            noteHevcSps(raw, out)
        } else if (!spsNoted) {
            spsNoted = true
            val r = H264.restriction(out)
            onNote?.invoke(
                when {
                    out !== raw -> "encoder: SPS now states no reordering (max_num_reorder_frames 0, max_dec_frame_buffering ${r?.maxDecFrameBuffering}): the TV's decoder shows each frame at once"
                    r != null -> "encoder: its SPS already states max_num_reorder_frames ${r.maxNumReorderFrames}, max_dec_frame_buffering ${r.maxDecFrameBuffering}: kept"
                    else -> "encoder: its SPS could not be read, kept as it is"
                },
            )
        }
        return out
    }

    /**
     * The VPS sent for the encoder's [raw] one: stating no reordering (`vps_max_num_reorder_pics` 0) while
     * [rewriteSps], as the SPS does, so that a decoder that reads its output delay from the VPS holds nothing back.
     */
    private fun outgoingVps(raw: ByteArray): ByteArray {
        if (!rewriteSps) {
            if (vpsNote == null) vpsNote = vpsWords(raw, raw)
            return raw
        }
        if (raw.contentEquals(rawVps)) return sentVps ?: raw
        val out = H265.lowLatencyVps(raw)
        rawVps = raw
        sentVps = out
        if (vpsNote == null) vpsNote = vpsWords(raw, out)
        return out
    }

    private fun vpsWords(raw: ByteArray, sent: ByteArray): String {
        val was = H265.vpsReordering(raw) ?: return "VPS could not be read, kept as it is"
        val now = H265.vpsReordering(sent) ?: was
        val buffering = "vps_max_dec_pic_buffering_minus1 ${now.maxDecPicBufferingMinus1}"
        return when {
            sent !== raw -> "VPS now states vps_max_num_reorder_pics 0 (was ${was.maxNumReorderPics}; $buffering)"
            !rewriteSps -> "VPS vps_max_num_reorder_pics ${now.maxNumReorderPics}, $buffering: sent as the encoder made it"
            now.maxNumReorderPics == 0 -> "VPS already states vps_max_num_reorder_pics 0 ($buffering): kept"
            else -> "VPS vps_max_num_reorder_pics ${now.maxNumReorderPics} could not be rewritten ($buffering): kept"
        }
    }

    /** The journal's line on the HEVC SPS: what it states of reordering, and whether it was rewritten ([sent]). Once. */
    private fun noteHevcSps(raw: ByteArray, sent: ByteArray) {
        if (spsNoted) return
        spsNoted = true
        val p = H265.parseSps(sent)
        val head = "encoder: HEVC SPS " + (p?.let { "${it.width}×${it.height}, level ${it.levelIdc / 30.0}" } ?: "?")
        val was = H265.reordering(raw)
        val now = H265.reordering(sent)
        // The encoder's own parameter sets, so that the owner's journal can give a real one to the tests.
        val tail = "; ${vpsNote ?: "no VPS seen yet"}; encoder's VPS ${rawVps?.let(::hexOf) ?: vps?.let(::hexOf) ?: "?"}, SPS ${hexOf(raw)}"
        onNote?.invoke(
            when {
                now == null -> "$head: could not be read, kept as it is"
                sent !== raw -> "$head: now states no reordering (sps_max_num_reorder_pics 0, was ${was?.maxNumReorderPics}; sps_max_dec_pic_buffering_minus1 ${now.maxDecPicBufferingMinus1}): the TV's decoder shows each picture at once"
                !rewriteSps -> "$head: sps_max_num_reorder_pics ${now.maxNumReorderPics}, sps_max_dec_pic_buffering_minus1 ${now.maxDecPicBufferingMinus1}: sent as the encoder made it (B-frames possible)" +
                    if (now.maxNumReorderPics > 0) ", the TV's decoder may hold pictures back" else ""
                now.maxNumReorderPics == 0 -> "$head: its SPS already states sps_max_num_reorder_pics 0, sps_max_dec_pic_buffering_minus1 ${now.maxDecPicBufferingMinus1}: kept"
                else -> "$head: sps_max_num_reorder_pics ${now.maxNumReorderPics} could not be rewritten: kept, the TV's decoder may hold pictures back"
            } + tail,
        )
    }

    private fun hexOf(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** The SPS and PPS found in [annexB] (the codec's config, a key frame's first units) become the bus's format. */
    private fun parameterSets(annexB: ByteArray) {
        if (hevc) {
            val ps = H265.leadingParameterSets(annexB)
            ps.vps?.let { vps = outgoingVps(it) }
            ps.sps?.let { sps = outgoingSps(it) }
            ps.pps?.let { pps = it }
            val v = vps ?: return
            val s = sps ?: return
            val p = pps ?: return
            bus.setVideoFormat(hevcFormat(v, s, p))
            return
        }
        val (s0, p0) = H264.leadingParameterSets(annexB)
        s0?.let { sps = outgoingSps(it) }
        p0?.let { pps = it }
        val s = sps ?: return
        val p = pps ?: return
        bus.setVideoFormat(format(s, p))
    }

    private fun format(s: ByteArray, p: ByteArray): VideoFormat {
        val parsed = H264.parseSps(s)
        return VideoFormat(parsed?.width ?: config.width, parsed?.height ?: config.height, config.fps, bitrate, s, p, generation)
    }

    private fun hevcFormat(v: ByteArray, s: ByteArray, p: ByteArray): VideoFormat {
        val parsed = H265.parseSps(s)
        return VideoFormat(parsed?.width ?: config.width, parsed?.height ?: config.height, config.fps, bitrate, s, p, generation, VideoCodec.Hevc, v)
    }

    /** One HEVC output buffer: a key frame (by its flag, or an IDR or CRA first slice) gets VPS, SPS and PPS in front. */
    private fun onHevcOutput(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val size = info.size
        val head = H265.head(buf, info.offset, size)
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || head and H265.HEAD_KEY != 0
        checkOrder(info)
        val v = vps
        val s = sps
        val p = pps
        var au: ByteArray
        if (key && head and H265.HEAD_PARAMETERS == 0 && v != null && s != null && p != null) {
            au = ByteArray(12 + v.size + s.size + p.size + size)
            buf.get(au, H265.putParameterSets(v, s, p, au), size)
        } else {
            au = ByteArray(size).also { buf.get(it) }
            // Parameter sets in the key frame itself (PREPEND_HEADER_TO_SYNC_FRAMES): kept current, the SPS rewritten in it.
            if (key && head and H265.HEAD_PARAMETERS != 0) {
                parameterSets(au)
                if (rewriteSps) {
                    au = H265.replaceLeadingVps(au) { raw -> outgoingVps(raw) }
                    au = H265.replaceLeadingSps(au) { raw -> outgoingSps(raw) }
                }
            }
        }
        bus.publish(EncodedFrame(Track.Video, au, info.presentationTimeUs, key, generation))
        rate.add(System.nanoTime() / 1_000_000, size)
        onPicture?.invoke(info.presentationTimeUs, key, size)
    }

    /** One output buffer ([buf] at [info]'s offset): copied once, into the access unit the bus gets. */
    private fun onOutput(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val size = info.size
        buf.limit(info.offset + size)
        buf.position(info.offset)
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            parameterSets(ByteArray(size).also { buf.get(it) })
            return
        }
        if (hevc) return onHevcOutput(buf, info)
        val head = H264.head(buf, info.offset, size)
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || head and H264.HEAD_IDR != 0
        checkOrder(info)
        val s = sps
        val p = pps
        var au: ByteArray
        if (key && head and H264.HEAD_SPS == 0 && s != null && p != null) {
            // The parameter sets in front, the frame copied in after them: one array, one copy.
            au = ByteArray(8 + s.size + p.size + size)
            buf.get(au, H264.putParameterSets(s, p, au), size)
        } else {
            au = ByteArray(size).also { buf.get(it) }
            // Some encoders put SPS/PPS in the key frame (PREPEND_HEADER_TO_SYNC_FRAMES): keep them current, and send
            // the SPS rewritten in it too.
            if (key && head and H264.HEAD_SPS != 0) {
                parameterSets(au)
                if (rewriteSps) au = H264.replaceLeadingSps(au) { raw -> outgoingSps(raw) }
            }
        }
        bus.publish(EncodedFrame(Track.Video, au, info.presentationTimeUs, key, generation))
        rate.add(System.nanoTime() / 1_000_000, size)
        onPicture?.invoke(info.presentationTimeUs, key, size)
    }

    /**
     * A frame back in time: the encoder reorders (B-frames) despite KEY_MAX_B_FRAMES 0. The SPS must not say otherwise:
     * its own goes back out, from a key frame asked for now.
     */
    private fun checkOrder(info: MediaCodec.BufferInfo) {
        if (rewriteSps && lastPtsUs != Long.MIN_VALUE && info.presentationTimeUs < lastPtsUs) {
            rewriteSps = false
            onNote?.invoke("encoder: frames come out of order (B-frames): its own SPS is sent again, from the next key frame")
            sps = rawSps ?: sps
            rawSps = null
            sentSps = null
            if (hevc) {
                vps = rawVps ?: vps
                rawVps = null
                sentVps = null
            }
            val s = sps
            val p = pps
            if (s != null && p != null) {
                if (!hevc) bus.setVideoFormat(format(s, p)) else vps?.let { v -> bus.setVideoFormat(hevcFormat(v, s, p)) }
            }
            requestKeyFrame()
        }
        lastPtsUs = maxOf(lastPtsUs, info.presentationTimeUs)
    }

    /** Which try of [create] the codec took (3: every low-latency setting). */
    var levelUsed = 0
        private set

    /** The vendor's own low-latency switch, when this codec lists it (Qualcomm's Codec2 encoders); whether it was set. */
    var vendorLowLatency = false
        private set

    private fun lowLatencyVendorMode() {
        vendorLowLatency = runCatching {
            if (QTI_LOW_LATENCY !in codec.supportedVendorParameters) return@runCatching false
            codec.setParameters(Bundle().apply { putInt(QTI_LOW_LATENCY, 1) })
            true
        }.getOrDefault(false)
    }

    /** What the encoder made over the last 2 s, worked out now (the capture reads it once a second). */
    fun stats(): CaptureStats {
        val r = rate.rate(System.nanoTime() / 1_000_000)
        return CaptureStats(config.width, config.height, r?.fps, r?.bitsPerSecond, videoCodec)
    }

    fun requestKeyFrame() {
        if (closed) return
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    /**
     * Encodes nothing while [on]: what is drawn into the surface, and the codec's own repeats of the last picture, are
     * dropped before the encoder (PARAMETER_KEY_SUSPEND). Lifted, the next picture is a key frame.
     */
    fun suspend(on: Boolean) {
        if (closed || on == suspended) return
        suspended = on
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_SUSPEND, if (on) 1 else 0) }) }
            .onFailure { Log.w(TAG, "suspend $on", it) }
        if (!on) requestKeyFrame()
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
        /** A still picture is repeated by the codec this long after it (µs), each repeat stamped this much later… */
        const val REPEAT_AFTER_US = 100_000L
        /** …this many times at most (GraphicBufferSource). */
        const val MAX_REPEATS = 10
        /** Qualcomm's low-latency mode, set only when the codec lists it (MediaCodec.getSupportedVendorParameters). */
        private const val QTI_LOW_LATENCY = "vendor.qti-ext-enc-low-latency.enable"

        /** The hardware H.264 encoder, else any; for HEVC, a hardware one only (a software HEVC encoder is too slow). */
        private fun encoderName(codec: VideoCodec = VideoCodec.H264): String? {
            val mime = mime(codec)
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(mime, true) }
            }
            if (codec == VideoCodec.Hevc) return infos.firstOrNull { it.isHardwareAccelerated && !it.isSoftwareOnly }?.name
            return (infos.firstOrNull { it.isHardwareAccelerated } ?: infos.firstOrNull())?.name
        }

        private fun mime(codec: VideoCodec) = when (codec) {
            VideoCodec.H264 -> MediaFormat.MIMETYPE_VIDEO_AVC
            VideoCodec.Hevc -> MediaFormat.MIMETYPE_VIDEO_HEVC
        }

        /** The caps of the encoder for [codec]: [caps] for H.264, [hevcCaps] for HEVC ([EncoderCaps.Any] without one). */
        fun capsFor(codec: VideoCodec): EncoderCaps = when (codec) {
            VideoCodec.H264 -> caps
            VideoCodec.Hevc -> hevcCaps ?: EncoderCaps.Any
        }

        /** The hardware HEVC encoder and what it takes: null caps when there is none Allcast can use. */
        private class Hevc(val caps: EncoderCaps?, val note: String)

        private val hevc: Hevc by lazy {
            runCatching {
                val name = encoderName(VideoCodec.Hevc) ?: return@runCatching Hevc(null, "no HEVC hardware encoder: H.264 only")
                val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == name }
                    ?: return@runCatching Hevc(null, "no HEVC hardware encoder: H.264 only")
                val type = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                val video = type.videoCapabilities ?: return@runCatching Hevc(null, "HEVC encoder $name states no video limits: H.264 only")
                val top = hevcMaxLevel(info)
                val cbr = type.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true
                val main = type.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }
                val what = "HEVC encoder $name (hardware), Main ${if (main) "listed" else "not listed"}, top level ${top?.let(::levelName) ?: "?"}, " +
                    "CBR ${if (cbr) "yes" else "no"}"
                if (!main || !cbr || top == null) return@runCatching Hevc(null, "$what: not used, H.264 only")
                val points = runCatching { video.supportedPerformancePoints }.getOrNull().orEmpty()
                Hevc(
                    EncoderCaps { w, h, fps ->
                        runCatching {
                            val declared = video.areSizeAndRateSupported(w, h, fps.toDouble()) || video.areSizeAndRateSupported(h, w, fps.toDouble())
                            declared && (points.isEmpty() || points.any { it.covers(MediaCodecInfo.VideoCapabilities.PerformancePoint(w, h, fps)) }) &&
                                hevcLevelFor(w, h, fps) <= top
                        }.getOrDefault(false)
                    },
                    what,
                )
            }.getOrElse { Hevc(null, "HEVC encoder not readable (${it.javaClass.simpleName}): H.264 only") }
        }

        /**
         * What the phone's hardware HEVC encoder takes (performance points, declared limits, the Main levels it lists),
         * null when it has none Allcast uses: none in hardware, no Main profile, no CBR, or it failed in this run
         * ([HevcMemory]).
         */
        val hevcCaps: EncoderCaps? get() = if (HevcMemory.encoderFailure() != null) null else hevc.caps

        /** The HEVC encoder for the journal: its name and what it takes, or why it is not used. */
        val hevcNote: String get() = HevcMemory.encoderFailure()?.let { "$it: H.264 only in this run" } ?: hevc.note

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
            val top = maxLevel(runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == name } }.getOrNull())
            EncoderCaps { w, h, fps ->
                runCatching {
                    // The sizes either way round: a portrait or landscape frame of the same area.
                    val declared = video.areSizeAndRateSupported(w, h, fps.toDouble()) || video.areSizeAndRateSupported(h, w, fps.toDouble())
                    declared && (points.isEmpty() || points.any { it.covers(MediaCodecInfo.VideoCapabilities.PerformancePoint(w, h, fps)) }) &&
                        levelListed(levelFor(w, h, fps), top)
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

        /** Whether this phone can make a photo in 4K (QualityPolicy.photoConfig): its encoder decides, not its screen. */
        val makes4kPhotos: Boolean
            get() = listOfNotNull(caps, hevcCaps).any { it !== EncoderCaps.Any && it.supports(3840, 2160, QualityPolicy.BASE_FPS) }

        private fun format(c: EncoderConfig, level: Int, codecInfo: MediaCodecInfo?, codec: VideoCodec = VideoCodec.H264): MediaFormat =
            MediaFormat.createVideoFormat(mime(codec), c.width, c.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, c.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, c.fps)
                // The screen gives as many frames as it draws (up to its refresh rate, 90 or 120 Hz): the receiver
                // gets no more than the negotiated rate (frames past it are dropped before the encoder). A hot phone's
                // lower rate (QualityPolicy's heat step, EncoderConfig.capFps) is enforced the same way.
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, c.fps.toFloat())
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, c.keyFrameIntervalS)
                // A still screen keeps sending frames for a while (receivers time out without them), 10 per second;
                // Android repeats a picture ten times at most (GraphicBufferSource), until the next one.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_AFTER_US)
                if (level >= 1) {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    if (codec == VideoCodec.Hevc) {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                        val needed = hevcLevelFor(c.width, c.height, c.fps)
                        val top = hevcMaxLevel(codecInfo)
                        if (top == null || needed <= top) setInteger(MediaFormat.KEY_LEVEL, needed)
                    } else {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        // The level the frame needs, unless the codec does not list it (some take 4K60 by their
                        // performance points but list High up to 5.1 only, and Codec2 may refuse the key then): left to
                        // the codec, the other low-latency settings still apply.
                        val needed = levelFor(c.width, c.height, c.fps)
                        val top = maxLevel(codecInfo)
                        if (top == null || needed <= top) setInteger(MediaFormat.KEY_LEVEL, needed)
                    }
                    val caps = codecInfo?.getCapabilitiesForType(mime(codec))
                    if (caps?.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    }
                }
                if (level >= 2) {
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    // The rate it must sustain (some encoders clock for less otherwise, and fall behind at 1440p60 or
                    // 4K): only in the first try, so that a codec refusing it still gets CBR and no B-frames (level 1).
                    setInteger(MediaFormat.KEY_OPERATING_RATE, c.fps)
                }
                // Each frame out as soon as it is encoded, none held back to look ahead (some MediaTek and Exynos
                // encoders hold one or two otherwise): a try of its own, as a codec may refuse the key.
                if (level >= 3) setInteger(MediaFormat.KEY_LATENCY, 1)
            }

        /**
         * The highest H.264 level [info] lists for the High profile (else for any profile), null when it lists none.
         * The AVCLevel constants grow with the level.
         */
        private fun maxLevel(info: MediaCodecInfo?): Int? = runCatching {
            val listed = info?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.profileLevels.orEmpty()
            val high = listed.filter { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
            (high.ifEmpty { listed.toList() }).maxOfOrNull { it.level }
        }.getOrNull()

        /**
         * The highest HEVC Main-tier level [info] lists for the Main profile, null when it lists none. The
         * HEVCMainTierLevel constants grow with the level (a High-tier one counts as its Main-tier level and more).
         */
        private fun hevcMaxLevel(info: MediaCodecInfo?): Int? = runCatching {
            info?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)?.profileLevels.orEmpty()
                .filter { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }.maxOfOrNull { it.level }
        }.getOrNull()

        /**
         * The MediaCodecInfo HEVC Main-tier level for a [width] × [height] frame at [fps] ([H265.levelIdc], H.265 table
         * A.8): 1080p30 4.0, 1080p60 4.1, 1440p60 and 2160p30 5.0, 2160p60 5.1.
         */
        internal fun hevcLevelFor(width: Int, height: Int, fps: Int): Int = when (H265.levelIdc(width, height, fps)) {
            93 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel31
            120 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
            123 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
            150 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
            153 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            156 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52
            180 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel6
            183 -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel61
            else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel62
        }

        /** A MediaCodecInfo HEVC level as the journal writes it (4.1, 5…). */
        internal fun levelName(level: Int): String = when {
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel62 -> "6.2"
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel61 -> "6.1"
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel6 -> "6"
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52 -> "5.2"
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51 -> "5.1"
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5 -> "5"
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41 -> "4.1"
            level >= MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4 -> "4"
            else -> "below 4"
        }

        /**
         * Whether a frame [needed] level can be asked of a codec that lists [top]: always up to 4.2 (1080p60: what
         * every quality but « Max » sends, as before the levels were checked), above it only when listed (« Max » then
         * steps down to a mode the codec lists).
         */
        internal fun levelListed(needed: Int, top: Int?): Boolean =
            top == null || needed <= MediaCodecInfo.CodecProfileLevel.AVCLevel42 || needed <= top

        /**
         * The H.264 level for a [width] × [height] frame at [fps] (ITU-T H.264 table A-1): both the frame's macroblocks
         * (rounded up, as they are coded: 1080 lines are 68 rows) and their rate must fit. 1080p30 4.0, 1080p60 4.2,
         * 1440p30 5.0, 1440p60 and 2160p30 5.1, 2160p60 5.2.
         */
        internal fun levelFor(width: Int, height: Int, fps: Int): Int {
            val fs = ((width + 15) / 16).toLong() * ((height + 15) / 16)
            val mbps = fs * fps
            return when {
                fs <= 3_600 && mbps <= 108_000 -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
                fs <= 8_192 && mbps <= 245_760 -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
                fs <= 8_704 && mbps <= 522_240 -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                fs <= 22_080 && mbps <= 589_824 -> MediaCodecInfo.CodecProfileLevel.AVCLevel5
                fs <= 36_864 && mbps <= 983_040 -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
                else -> MediaCodecInfo.CodecProfileLevel.AVCLevel52
            }
        }

        /**
         * A started encoder for [config], or null when none would take it: tries the full low-latency settings, then
         * without the output latency of one frame, then without headers on key frames, then the plain settings; then 3/4
         * of the size, twice.
         */
        fun create(
            config: EncoderConfig, bus: FrameBus, generation: Int, screenWidth: Int, screenHeight: Int,
            onNote: ((String) -> Unit)? = null,
            codec: VideoCodec = VideoCodec.H264,
            /** Whether a refusal at every setting and size marks HEVC as failed for the run ([HevcMemory]); not for « Auto »'s own climbs, nor while a video is being decoded. */
            recordHevcFailure: Boolean = true,
            /** False: this size or none (a photo's larger frame: the quality's own is better than something between). */
            smallerSizes: Boolean = true,
        ): VideoEncoder? {
            val name = encoderName(codec) ?: run {
                if (codec == VideoCodec.Hevc) onNote?.invoke("encoder: no HEVC hardware encoder")
                return null
            }
            val info = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { it.name == name }
            val videoCodec = codec
            var c = config
            repeat(if (smallerSizes) 3 else 1) {
                for (level in intArrayOf(3, 2, 1, 0)) {
                    val codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull() ?: return null
                    val ok = runCatching { codec.configure(format(c, level, info, videoCodec), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
                    if (ok.isFailure) {
                        Log.i(TAG, "configure ${c.width}x${c.height}@${c.fps} level $level refused: ${ok.exceptionOrNull()}")
                        codec.release()
                        continue
                    }
                    val surface = runCatching { codec.createInputSurface() }.getOrNull()
                    if (surface == null) { codec.release(); continue }
                    val thread = HandlerThread("allcast-video-enc").apply { start() }
                    val e = VideoEncoder(codec, c, surface, bus, generation, thread, noBFrames = level >= 1, videoCodec = videoCodec)
                    e.onNote = onNote
                    if (runCatching { e.start() }.isSuccess) {
                        e.lowLatencyVendorMode()
                        e.levelUsed = level
                        onNote?.invoke(
                            "encoder: ${videoCodec.label} ${c.width}×${c.height}@${c.fps}, " + when (level) {
                                3 -> "every low-latency setting taken (one frame of output latency, operating rate ${c.fps})"
                                2 -> "output latency setting refused, operating rate ${c.fps}"
                                1 -> "plain low-latency settings (no B-frames, CBR)"
                                else -> "default settings only"
                            } + if (e.vendorLowLatency) ", vendor low-latency mode on" else "",
                        )
                        return e
                    }
                    e.close()
                }
                c = c.scaled(0.75, screenWidth, screenHeight)
            }
            if (videoCodec == VideoCodec.Hevc && !recordHevcFailure) {
                onNote?.invoke("encoder: HEVC refused ${config.width}×${config.height}@${config.fps}${if (smallerSizes) " and smaller sizes" else ""} (a try that does not count): HEVC kept for the next casts")
            } else if (videoCodec == VideoCodec.Hevc) {
                // Not tried again in this run: the next casts offer H.264 only.
                HevcMemory.encoderFailed("the HEVC encoder $name refused ${config.width}×${config.height}@${config.fps} and smaller sizes at every setting")
                onNote?.invoke("encoder: HEVC refused at every setting and size: H.264 only in this run")
            }
            return null
        }
    }
}

/** Frames per second and bits per second, as [OutputRate] measured them. */
data class Rate(val fps: Int, val bitsPerSecond: Int)

/**
 * The encoder's output over the last [windowMs]: each frame's time and size in a ring, with their running sum, so that
 * a frame costs no allocation; [rate] works the figures out when read. Frames come on the encoder's thread, [rate] is
 * read on the capture's.
 */
class OutputRate(private val windowMs: Long = 2_000, capacity: Int = 512) {
    private val times = LongArray(capacity)
    private val sizes = IntArray(capacity)
    private var first = 0
    private var count = 0
    private var bytes = 0L
    private var last: Rate? = null

    /** A frame of [size] bytes came out at [nowMs]. */
    @Synchronized
    fun add(nowMs: Long, size: Int) {
        if (count == times.size) drop()
        val i = (first + count) % times.size
        times[i] = nowMs
        sizes[i] = size
        count++
        bytes += size
        evict(nowMs)
    }

    /**
     * The rate over the window at [nowMs]: frames between the oldest and the newest (at least half a second apart),
     * zero when nothing came out for the whole window, the last figures while too little is known; null until then.
     */
    @Synchronized
    fun rate(nowMs: Long): Rate? {
        evict(nowMs)
        if (count == 0) return if (last != null) Rate(0, 0).also { last = it } else null
        val span = times[(first + count - 1) % times.size] - times[first]
        if (count >= 2 && span >= 500) {
            val total = bytes - sizes[first]
            last = Rate(Math.round((count - 1) * 1000.0 / span).toInt(), (total * 8_000 / span).toInt())
        }
        return last
    }

    private fun evict(nowMs: Long) {
        while (count > 0 && nowMs - times[first] > windowMs) drop()
    }

    private fun drop() {
        bytes -= sizes[first]
        first = (first + 1) % times.size
        count--
    }
}
