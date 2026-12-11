package com.allcast.stream

import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.EncodedFrame
import com.allcast.capture.Track
import com.allcast.capture.VideoFormat
import java.io.ByteArrayOutputStream

/**
 * Fragmented MP4 (ISO/IEC 14496-12 + 14496-15) for Media Source Extensions (the browser mode, a Cast custom
 * receiver) and HLS-fMP4 (docs/research/dlna-browser.md §3.2):
 * - [initSegment]: `ftyp` + `moov` with `avc1/avcC` (track 1, 90 kHz) and `mp4a/esds` (track 2, the sample rate),
 *   and `mvex/trex`;
 * - [fragment]: `moof` + `mdat`, one `traf` with `tfhd` default-base-is-moof (no base-data-offset), `tfdt` version 1
 *   and a `trun` with data offset, durations, sizes and flags, as MSE's byte stream format requires.
 * [Fmp4Fragmenter] cuts frames from the bus into fragments.
 */
class Fmp4Muxer(val video: VideoFormat?, val audio: AudioFormat?) {
    init {
        require(audio == null || audio.codec == AudioCodec.Aac) { "fMP4 here carries AAC audio" }
        require(video != null || audio != null) { "no track" }
    }

    private var sequence = 0

    val videoTimescale = 90_000
    val audioTimescale: Int get() = audio?.sampleRate ?: 48_000

    /** `video/mp4; codecs="avc1.640028,mp4a.40.2"` for MediaSource.isTypeSupported / addSourceBuffer. */
    val mimeType: String
        get() = "video/mp4; codecs=\"" + listOfNotNull(video?.codecString, audio?.let { "mp4a.40.${Aac.parseConfig(it.config!!).objectType}" }).joinToString(",") + "\""

    fun trackId(track: Track): Int = if (track == Track.Video) VIDEO_TRACK else AUDIO_TRACK

    fun initSegment(): ByteArray = ftyp() + moov()

    /** One sample of a fragment: its bytes (AVCC for video, raw AAC for audio), duration in the track's timescale. */
    class Sample(val data: ByteArray, val duration: Int, val key: Boolean)

    /** `moof` + `mdat` of [samples] of [track], starting at [baseDecodeTime] (the track's timescale). */
    fun fragment(track: Track, samples: List<Sample>, baseDecodeTime: Long): ByteArray {
        require(samples.isNotEmpty())
        sequence++
        val id = trackId(track)
        val mfhd = fullBox("mfhd", 0, 0, int(sequence))
        val tfhd = fullBox("tfhd", 0, 0x020000, int(id))
        val tfdt = fullBox("tfdt", 1, 0, long(baseDecodeTime))
        val trunFlags = 0x000001 or 0x000100 or 0x000200 or 0x000400
        val trunBody = ByteArrayOutputStream()
        trunBody.write(int(samples.size))
        trunBody.write(int(0)) // data_offset, patched once the moof size is known
        for (s in samples) {
            trunBody.write(int(s.duration))
            trunBody.write(int(s.data.size))
            trunBody.write(int(if (track == Track.Audio || s.key) SYNC_FLAGS else NON_SYNC_FLAGS))
        }
        val trun = fullBox("trun", 0, trunFlags, trunBody.toByteArray())
        val traf = box("traf", tfhd, tfdt, trun)
        val moof = box("moof", mfhd, traf)
        // data_offset: from the start of the moof (default-base-is-moof) to the first byte of mdat's payload.
        val dataOffset = moof.size + 8
        val trunOffsetInMoof = 8 + mfhd.size + 8 + tfhd.size + tfdt.size + 8 + 4 + 4
        writeInt(moof, trunOffsetInMoof, dataOffset)
        val payload = ByteArrayOutputStream(samples.sumOf { it.data.size })
        samples.forEach { payload.write(it.data) }
        return moof + box("mdat", payload.toByteArray())
    }

    private fun ftyp(): ByteArray =
        box("ftyp", fourcc("iso5"), int(512), fourcc("iso5"), fourcc("iso6"), fourcc("isom"), fourcc("avc1"), fourcc("mp41"))

    private fun moov(): ByteArray {
        val traks = ArrayList<ByteArray>()
        val trexes = ArrayList<ByteArray>()
        video?.let { traks += videoTrak(it); trexes += trex(VIDEO_TRACK) }
        audio?.let { traks += audioTrak(it); trexes += trex(AUDIO_TRACK) }
        return box("moov", mvhd(), *traks.toTypedArray(), box("mvex", *trexes.toTypedArray()))
    }

    private fun mvhd() = fullBox(
        "mvhd", 0, 0,
        int(0), int(0), int(1000), int(0),
        int(0x00010000), short(0x0100), ByteArray(10), MATRIX, ByteArray(24), int(3),
    )

    private fun tkhd(id: Int, volume: Int, width: Int, height: Int) = fullBox(
        "tkhd", 0, 0x000003,
        int(0), int(0), int(id), int(0), int(0), ByteArray(8),
        short(0), short(0), short(volume), short(0), MATRIX, int(width shl 16), int(height shl 16),
    )

    private fun mdhd(timescale: Int) = fullBox("mdhd", 0, 0, int(0), int(0), int(timescale), int(0), short(0x55C4), short(0))

    private fun hdlr(type: String, name: String) =
        fullBox("hdlr", 0, 0, int(0), fourcc(type), ByteArray(12), (name + "\u0000").toByteArray(Charsets.US_ASCII))

    private fun dinf() = box("dinf", fullBox("dref", 0, 0, int(1), fullBox("url ", 0, 1)))

    private fun emptyTables() = arrayOf(
        fullBox("stts", 0, 0, int(0)),
        fullBox("stsc", 0, 0, int(0)),
        fullBox("stsz", 0, 0, int(0), int(0)),
        fullBox("stco", 0, 0, int(0)),
    )

    private fun videoTrak(v: VideoFormat): ByteArray {
        val sps = H264.parseSps(v.sps)
        val w = sps?.width ?: v.width
        val h = sps?.height ?: v.height
        val avcC = ByteArrayOutputStream().apply {
            write(1)
            write(v.sps[1].toInt() and 0xFF); write(v.sps[2].toInt() and 0xFF); write(v.sps[3].toInt() and 0xFF)
            write(0xFF) // 4-byte NAL lengths
            write(0xE1); write(short(v.sps.size)); write(v.sps)
            write(1); write(short(v.pps.size)); write(v.pps)
            val profile = v.sps[1].toInt() and 0xFF
            if (profile in setOf(100, 110, 122, 144)) {
                write(0xFC or (sps?.chromaFormatIdc ?: 1))
                write(0xF8 or ((sps?.bitDepthLuma ?: 8) - 8))
                write(0xF8 or ((sps?.bitDepthChroma ?: 8) - 8))
                write(0)
            }
        }.toByteArray()
        val avc1 = box(
            "avc1",
            ByteArray(6), short(1), short(0), short(0), ByteArray(12), short(w), short(h),
            int(0x00480000), int(0x00480000), int(0), short(1), ByteArray(32), short(0x0018), short(0xFFFF),
            box("avcC", avcC),
        )
        val stbl = box("stbl", fullBox("stsd", 0, 0, int(1), avc1), *emptyTables())
        val minf = box("minf", fullBox("vmhd", 0, 1, ByteArray(8)), dinf(), stbl)
        val mdia = box("mdia", mdhd(videoTimescale), hdlr("vide", "Allcast video"), minf)
        return box("trak", tkhd(VIDEO_TRACK, 0, w, h), mdia)
    }

    private fun audioTrak(a: AudioFormat): ByteArray {
        val asc = a.config!!
        val dsi = descriptor(5, asc)
        val dcd = descriptor(
            4,
            byteArrayOf(0x40, 0x15) + ByteArray(3) + int(a.bitrate) + int(a.bitrate) + dsi,
        )
        val esd = descriptor(3, short(0) + byteArrayOf(0) + dcd + descriptor(6, byteArrayOf(2)))
        val mp4a = box(
            "mp4a",
            ByteArray(6), short(1), ByteArray(8), short(a.channels), short(16), short(0), short(0), int(a.sampleRate shl 16),
            fullBox("esds", 0, 0, esd),
        )
        val stbl = box("stbl", fullBox("stsd", 0, 0, int(1), mp4a), *emptyTables())
        val minf = box("minf", fullBox("smhd", 0, 0, short(0), short(0)), dinf(), stbl)
        val mdia = box("mdia", mdhd(a.sampleRate), hdlr("soun", "Allcast audio"), minf)
        return box("trak", tkhd(AUDIO_TRACK, 0x0100, 0, 0), mdia)
    }

    private fun trex(id: Int) = fullBox("trex", 0, 0, int(id), int(1), int(0), int(0), int(0))

    companion object {
        const val VIDEO_TRACK = 1
        const val AUDIO_TRACK = 2
        const val SYNC_FLAGS = 0x02000000
        const val NON_SYNC_FLAGS = 0x01010000

        private val MATRIX = intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)
            .fold(ByteArray(0)) { acc, v -> acc + int(v) }

        fun box(type: String, vararg parts: ByteArray): ByteArray {
            val size = 8 + parts.sumOf { it.size }
            val out = ByteArrayOutputStream(size)
            out.write(int(size)); out.write(fourcc(type))
            parts.forEach { out.write(it) }
            return out.toByteArray()
        }

        fun fullBox(type: String, version: Int, flags: Int, vararg parts: ByteArray): ByteArray =
            box(type, byteArrayOf(version.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()), *parts)

        /** An MPEG-4 descriptor (tag, one-byte length: payloads here stay under 128 bytes). */
        private fun descriptor(tag: Int, payload: ByteArray): ByteArray {
            require(payload.size < 128)
            return byteArrayOf(tag.toByte(), payload.size.toByte()) + payload
        }

        fun fourcc(s: String) = s.toByteArray(Charsets.US_ASCII).also { require(it.size == 4) }
        fun int(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun long(v: Long) = int((v ushr 32).toInt()) + int(v.toInt())
        fun short(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
        private fun writeInt(b: ByteArray, at: Int, v: Int) = int(v).copyInto(b, at)
    }
}

/**
 * Cuts the bus's frames into fMP4 fragments.
 * - [Mode.PerFrame] (MSE live): one fragment per video frame, held back one frame so its duration is known (the next
 *   frame's time minus its own), and one per audio frame. Lowest latency.
 * - [Mode.PerSegment] (HLS-fMP4): samples pile up until [cut], which returns one video and one audio fragment.
 * Decode times come from the frames' timestamps, rebased to the first frame written, so dropped frames leave no drift.
 */
class Fmp4Fragmenter(val muxer: Fmp4Muxer, private val mode: Mode = Mode.PerFrame) {
    enum class Mode { PerFrame, PerSegment }

    private var baseUs = Long.MIN_VALUE
    private var pendingVideo: EncodedFrame? = null
    private val videoSamples = ArrayList<Pair<Long, Fmp4Muxer.Sample>>()
    private val audioSamples = ArrayList<Pair<Long, Fmp4Muxer.Sample>>()
    private var lastVideoDuration = 3000

    private fun videoTicks(ptsUs: Long) = ((ptsUs - baseUs).coerceAtLeast(0) * 9 + 50) / 100
    private fun audioTicks(ptsUs: Long) = ((ptsUs - baseUs).coerceAtLeast(0) * muxer.audioTimescale / 1_000_000)

    /** Fragments ready after [frame] (none while a video frame is held back, or in [Mode.PerSegment]). */
    fun write(frame: EncodedFrame): List<ByteArray> {
        if (frame.track == Track.Video && muxer.video == null) return emptyList()
        if (frame.track == Track.Audio && muxer.audio == null) return emptyList()
        if (baseUs == Long.MIN_VALUE) baseUs = frame.ptsUs
        val out = ArrayList<ByteArray>(2)
        when (frame.track) {
            Track.Video -> {
                pendingVideo?.let { prev ->
                    val d = (videoTicks(frame.ptsUs) - videoTicks(prev.ptsUs)).toInt().coerceAtLeast(1)
                    lastVideoDuration = d
                    addVideo(prev, d, out)
                }
                pendingVideo = frame
            }
            Track.Audio -> {
                val s = Fmp4Muxer.Sample(frame.data, Aac.FRAME_SAMPLES, true)
                val t = audioTicks(frame.ptsUs)
                if (mode == Mode.PerFrame) out += muxer.fragment(Track.Audio, listOf(s), t) else audioSamples += t to s
            }
        }
        return out
    }

    private fun addVideo(f: EncodedFrame, duration: Int, out: MutableList<ByteArray>) {
        val s = Fmp4Muxer.Sample(H264.toAvccSample(f.data), duration, f.key)
        val t = videoTicks(f.ptsUs)
        if (mode == Mode.PerFrame) out += muxer.fragment(Track.Video, listOf(s), t) else videoSamples += t to s
    }

    /** [Mode.PerSegment]: everything gathered so far, the held-back frame included (given the last duration). */
    fun cut(): ByteArray {
        val out = ByteArrayOutputStream()
        val tmp = ArrayList<ByteArray>()
        pendingVideo?.let { addVideo(it, lastVideoDuration, tmp) }
        pendingVideo = null
        tmp.forEach { out.write(it) }
        if (videoSamples.isNotEmpty()) out.write(muxer.fragment(Track.Video, videoSamples.map { it.second }, videoSamples.first().first))
        if (audioSamples.isNotEmpty()) out.write(muxer.fragment(Track.Audio, audioSamples.map { it.second }, audioSamples.first().first))
        videoSamples.clear()
        audioSamples.clear()
        return out.toByteArray()
    }

    /** [Mode.PerSegment]: like [cut], keeping the held-back video frame for the next segment. */
    fun cutBefore(): ByteArray {
        val held = pendingVideo
        pendingVideo = null
        val out = ByteArrayOutputStream()
        if (videoSamples.isNotEmpty()) out.write(muxer.fragment(Track.Video, videoSamples.map { it.second }, videoSamples.first().first))
        if (audioSamples.isNotEmpty()) out.write(muxer.fragment(Track.Audio, audioSamples.map { it.second }, audioSamples.first().first))
        videoSamples.clear()
        audioSamples.clear()
        pendingVideo = held
        return out.toByteArray()
    }
}
