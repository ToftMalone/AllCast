package com.allcast.protocol.googlecast

import com.allcast.cast.VideoMode
import com.allcast.model.VideoCodec
import com.allcast.stream.H265
import java.security.SecureRandom

/**
 * The Cast Streaming control messages on [Ns.WEBRTC] (Open Screen `cast/streaming/public/offer_messages.cc`,
 * `answer_messages.cc`, `sender_message.cc`, `receiver_message.cc`).
 *
 * Allcast offers what its capture produces and nothing else: one H.264 video stream (the hardware encoder's Annex-B
 * access units) and, when wanted, one AAC-LC audio stream (ADTS-framed, as receivers expect). No VP8 nor Opus: the
 * phone has no encoder for them in this pipeline, and an offer is a promise.
 *
 * HEVC: a second video stream next to the H.264 one, when the phone's hardware HEVC encoder can make it
 * (GoogleCastConnection decides when). As Chrome's multi-codec OFFER (components/mirroring/service
 * openscreen_session_host.cc `NegotiateMirroring`, checked 2026-12-17): codec name `hevc`, the same payload type as
 * H.264 (Open Screen rtp_defines.cc: « H264 and HEVC/H265 share the same payload type »), its own SSRC and keys, a
 * `codecParameter` `hev1.…` (never `hvc1`, which Open Screen refuses for the whole OFFER). HEVC comes first, as in
 * Chrome: its `kSupportedVideoCodecs` is « listed in order of priority » (HEVC, AV1, VP9, H.264, VP8), hardware encoders
 * first. An Open Screen receiver picks by its own codec preference (cast/streaming/impl/receiver_session.cc
 * `SelectStream`: for each codec of its `video_codecs` in turn, the first offered stream of that codec whose
 * `codecParameter` it supports; Open Screen's default list is VP8, H.264, so HEVC only where the embedder lists it), and
 * names one video stream: the order changes nothing for it. A receiver that takes the first video stream it reads takes
 * HEVC: that it decodes it is not checked (HevcMemory). One that does not know HEVC drops that stream and keeps the
 * rest (offer_messages.cc « Dropping stream due to unknown codec »), so it takes H.264; one that answers an error,
 * nothing or no video gets an H.264-only OFFER next (GoogleCastConnection). The ANSWER's `sendIndexes` say which
 * stream the receiver took; when they name both, HEVC ([Offer.selectedVideo]).
 *
 * A cast of photos and videos may offer more lines for its photos alone ([PhotoModes]): sizes in front of each video
 * stream's own, and the bits they need. The stream's rate and `codecParameter` stay the quality's own: a receiver whose
 * HEVC stops at 1080 lines takes HEVC as before, and its ANSWER says whether it takes the larger sizes.
 */
object CastStreaming {
    /** The stream a sender offers. */
    data class StreamOffer(
        val index: Int,
        val audio: Boolean,
        val codecName: String,
        val payloadType: Int,
        val ssrc: Long,
        val timebase: Int,
        val channels: Int,
        val targetDelayMs: Int,
        val aesKey: ByteArray,
        val aesIvMask: ByteArray,
        val bitRate: Int,
        /** Video: `maxFrameRate`. */
        val maxFps: Int = 0,
        /** Video: the resolutions offered, largest first. */
        val resolutions: List<Pair<Int, Int>> = emptyList(),
        /** `codecParameter` (RFC 6381), sent only when set: the HEVC stream's; none for H.264, as before. */
        val codecParameter: String? = null,
    ) {
        /** The video codec of this stream, null for audio or a codec Allcast does not make. */
        val videoCodec: VideoCodec? get() = when {
            audio -> null
            codecName == "h264" -> VideoCodec.H264
            codecName == "hevc" -> VideoCodec.Hevc
            else -> null
        }

        /** What the stream offers at most. */
        val mode: VideoMode? get() = resolutions.firstOrNull()?.let { (w, h) -> VideoMode(w, h, maxFps) }

        fun toJson(): JsonObject {
            val m = LinkedHashMap<String, Any?>()
            m["index"] = index
            m["type"] = if (audio) "audio_source" else "video_source"
            m["codecName"] = codecName
            if (codecParameter != null) m["codecParameter"] = codecParameter
            m["rtpProfile"] = "cast"
            m["rtpPayloadType"] = payloadType
            m["ssrc"] = ssrc
            m["targetDelay"] = targetDelayMs
            m["aesKey"] = hex(aesKey)
            m["aesIvMask"] = hex(aesIvMask)
            m["receiverRtcpEventLog"] = false
            m["timeBase"] = "1/$timebase"
            m["channels"] = channels
            if (audio) {
                m["bitRate"] = bitRate
            } else {
                m["maxFrameRate"] = "${maxFps * 1000}/1000"
                m["maxBitRate"] = bitRate
                m["resolutions"] = resolutions.map { (w, h) -> mapOf("width" to w, "height" to h) }
            }
            return m
        }
    }

    data class Offer(val seqNum: Int, val streams: List<StreamOffer>) {
        /** The H.264 video stream (every OFFER has one). */
        val video: StreamOffer? get() = streams.firstOrNull { it.videoCodec == VideoCodec.H264 }
        val audio: StreamOffer? get() = streams.firstOrNull { it.audio }
        /** The HEVC video stream, null when none was offered. */
        val hevc: StreamOffer? get() = streams.firstOrNull { it.videoCodec == VideoCodec.Hevc }

        /**
         * The video stream [answer] chose: the one of its `sendIndexes` among the offered video streams. A receiver that
         * names both (Open Screen sends one per type) gets HEVC: it said it takes it, and HEVC carries the same picture in
         * fewer bits (if it fails, the H.264-only OFFER follows). Null when it took none.
         */
        fun selectedVideo(answer: Answer): StreamOffer? {
            val chosen = streams.filter { !it.audio && answer.selected.containsKey(it.index) }
            return chosen.firstOrNull { it.videoCodec == VideoCodec.Hevc } ?: chosen.firstOrNull()
        }

        fun toJson(): JsonObject = linkedMapOf(
            "type" to "OFFER",
            "seqNum" to seqNum,
            "offer" to linkedMapOf("castMode" to "mirroring", "supportedStreams" to streams.map { it.toJson() }),
        )
    }

    /** The receiver's limits from `answer.constraints` (each null when absent). */
    data class Constraints(
        val maxWidth: Int?,
        val maxHeight: Int?,
        val maxFps: Double?,
        /** `video.maxPixelsPerSecond`: the decoder's pixel rate (width × height × fps). */
        val maxPixelsPerSecond: Double? = null,
        val videoMaxBitRate: Int?,
        val videoMinBitRate: Int?,
        val audioMaxBitRate: Int?,
        val audioMaxSampleRate: Int?,
        val audioMaxChannels: Int?,
        /** `video.codecName`, when the receiver names the codec its video limits are for. */
        val videoCodecName: String? = null,
    )

    /** The receiver's screen from `answer.display.dimensions` (Open Screen `DisplayDescription`): each null when absent. */
    data class Display(val width: Int?, val height: Int?, val fps: Double?)

    /** An accepted ANSWER: where to send, and the receiver's SSRC for each stream it chose. */
    data class Answer(
        val udpPort: Int,
        /** Offer stream index → the receiver's SSRC (its RTCP is sent from that SSRC). */
        val selected: Map<Int, Long>,
        val constraints: Constraints?,
        val display: Display? = null,
    )

    /** What a photo's frame may reach in each stream, beyond the quality's own (MirrorSource.photoCeiling); null: nothing more. */
    data class PhotoModes(val h264: VideoMode?, val hevc: VideoMode?)

    sealed interface AnswerResult {
        data class Accepted(val answer: Answer) : AnswerResult
        data class Error(val code: Int?, val description: String?) : AnswerResult
        data object Invalid : AnswerResult
    }

    private val random = SecureRandom()

    fun randomKey(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    /** Open Screen `GenerateSsrc`: audio (higher priority) in 1..50000, video in 50001..100000. */
    fun ssrc(audio: Boolean): Long = if (audio) 1L + random.nextInt(50_000) else 50_001L + random.nextInt(50_000)

    /**
     * The mirroring OFFER. Payload types are the Android TV values legacy Chrome always sends (audio 127, video 96):
     * Open Screen keeps them because some Android TV receivers require them, and every receiver accepts them.
     */
    fun offer(
        seqNum: Int,
        width: Int,
        height: Int,
        maxFps: Int,
        videoBitRate: Int,
        audio: Boolean,
        audioSampleRate: Int = 48_000,
        audioChannels: Int = 2,
        audioBitRate: Int = 128_000,
        targetDelayMs: Int = DEFAULT_TARGET_DELAY_MS,
        androidTvPayloadTypes: Boolean = true,
        /** An HEVC stream up to this size and rate, before the H.264 one; null: H.264 only, the OFFER as before HEVC. */
        hevc: VideoMode? = null,
        hevcBitRate: Int = videoBitRate,
        /** Larger sizes for the photos alone, each at [photoBitRate] at most; null: the OFFER as without them. */
        photos: PhotoModes? = null,
        photoBitRate: Int = videoBitRate,
    ): Offer {
        val streams = ArrayList<StreamOffer>()
        if (audio) {
            streams += StreamOffer(
                index = 0, audio = true, codecName = "aac",
                payloadType = if (androidTvPayloadTypes) CastRtp.PT_AUDIO_ANDROID_TV else CastRtp.PT_AUDIO_AAC,
                ssrc = ssrc(true), timebase = audioSampleRate, channels = audioChannels, targetDelayMs = targetDelayMs,
                aesKey = randomKey(), aesIvMask = randomKey(), bitRate = audioBitRate,
            )
        }
        if (hevc != null) {
            streams += StreamOffer(
                index = streams.size, audio = false, codecName = "hevc",
                // HEVC shares H.264's payload type (Open Screen rtp_defines.cc `GetPayloadType`).
                payloadType = if (androidTvPayloadTypes) CastRtp.PT_VIDEO_ANDROID_TV else CastRtp.PT_VIDEO_H264,
                ssrc = ssrc(false), timebase = VIDEO_TIMEBASE, channels = 1, targetDelayMs = targetDelayMs,
                aesKey = randomKey(), aesIvMask = randomKey(),
                bitRate = if (photos?.hevc != null) maxOf(hevcBitRate, photoBitRate) else hevcBitRate, maxFps = hevc.fps,
                resolutions = resolutions(hevc.width, hevc.height, photos?.hevc),
                codecParameter = H265.offerCodecParameter(hevc.width, hevc.height, hevc.fps),
            )
        }
        var s = ssrc(false)
        while (streams.any { it.ssrc == s }) s = ssrc(false)
        streams += StreamOffer(
            index = streams.size, audio = false, codecName = "h264",
            payloadType = if (androidTvPayloadTypes) CastRtp.PT_VIDEO_ANDROID_TV else CastRtp.PT_VIDEO_H264,
            ssrc = s, timebase = VIDEO_TIMEBASE, channels = 1, targetDelayMs = targetDelayMs,
            aesKey = randomKey(), aesIvMask = randomKey(),
            bitRate = if (photos?.h264 != null) maxOf(videoBitRate, photoBitRate) else videoBitRate, maxFps = maxFps,
            resolutions = resolutions(width, height, photos?.h264),
        )
        return Offer(seqNum, streams)
    }

    /**
     * [width] × [height] and smaller 16:9 sizes the receiver may prefer (Chrome offers several): an Open Screen receiver
     * decodes the largest offered size within its own limit (receiver_session.cc `SelectDecodeResolution`). A [photo]'s
     * larger ones come first.
     */
    private fun resolutions(width: Int, height: Int, photo: VideoMode? = null): List<Pair<Int, Int>> = buildList {
        if (photo != null && photo.height > height) {
            add(photo.width to photo.height)
            if (photo.height > 1440 && height < 1440) add(2560 to 1440)
        }
        add(width to height)
        if (height > 1440) add(2560 to 1440)
        if (height > 1080) add(1920 to 1080)
        if (height > 720) add(1280 to 720)
    }

    /** Reads an ANSWER message (the whole JSON of the message, with `type`, `seqNum`, `result`, `answer`). */
    fun parseAnswer(msg: JsonObject): AnswerResult {
        if (msg.str("type")?.uppercase() != "ANSWER") return AnswerResult.Invalid
        val result = msg.str("result") ?: "error"
        if (result != "ok") {
            val e = msg.obj("error")
            return AnswerResult.Error(e?.int("code"), e?.str("description"))
        }
        val a = msg.obj("answer") ?: return AnswerResult.Invalid
        val port = a.int("udpPort") ?: return AnswerResult.Invalid
        val indexes = a.ints("sendIndexes") ?: return AnswerResult.Invalid
        val ssrcs = a.longs("ssrcs") ?: return AnswerResult.Invalid
        if (port !in 1..65535 || indexes.size != ssrcs.size) return AnswerResult.Invalid
        val c = a.obj("constraints")
        val constraints = c?.let {
            val video = it.obj("video")
            val audio = it.obj("audio")
            val dims = video?.obj("maxDimensions")
            Constraints(
                maxWidth = dims?.int("width"),
                maxHeight = dims?.int("height"),
                maxFps = dims?.let { d -> frameRate(d["frameRate"]) },
                maxPixelsPerSecond = (video?.get("maxPixelsPerSecond") as? Number)?.toDouble()?.takeIf { p -> p > 0 },
                videoCodecName = video?.str("codecName"),
                videoMaxBitRate = video?.int("maxBitRate"),
                videoMinBitRate = video?.int("minBitRate"),
                audioMaxBitRate = audio?.int("maxBitRate"),
                audioMaxSampleRate = audio?.int("maxSampleRate"),
                audioMaxChannels = audio?.int("maxChannels"),
            )
        }
        val display = a.obj("display")?.obj("dimensions")?.let { d ->
            Display(d.int("width")?.takeIf { it > 0 }, d.int("height")?.takeIf { it > 0 }, frameRate(d["frameRate"]))
        }
        return AnswerResult.Accepted(Answer(port, indexes.zip(ssrcs).toMap(), constraints, display))
    }

    /** `frameRate` is a number or a fraction string (`"30000/1001"`). */
    private fun frameRate(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        is String -> {
            val parts = v.split('/')
            val n = parts[0].toDoubleOrNull()
            val d = parts.getOrNull(1)?.toDoubleOrNull() ?: 1.0
            if (n != null && d > 0) n / d else null
        }
        else -> null
    }?.takeIf { it > 0 }

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    const val VIDEO_TIMEBASE = 90_000

    /**
     * The playout delay asked of the receiver (ms). Open Screen's default is 400 ms; the senders that mirror to these
     * receivers today use 60-100 ms. 100 ms leaves room for one retransmission on a home Wi-Fi.
     */
    const val DEFAULT_TARGET_DELAY_MS = 100
}
