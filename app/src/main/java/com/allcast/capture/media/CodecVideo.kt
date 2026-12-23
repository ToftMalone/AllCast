package com.allcast.capture.media

import android.content.ContentResolver
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.core.net.toUri
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.VideoPlayback
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer

private const val TAG = "AllcastMedia"

/** A decoder to try, and the format to give it. */
internal class Decoder(val name: String, val format: MediaFormat)

/**
 * Opens a video of the phone for [CodecVideoPlayer] (MediaExtractor, MediaCodec): its tracks, and the decoders that take
 * them. The sound is left out when none does; the video then plays in silence. Its details carry codecs and sizes only.
 */
internal class CodecVideoOpener(private val resolver: ContentResolver) : VideoOpener {
    override fun open(item: MediaItem): VideoOpen {
        val opened = ArrayList<MediaExtractor>()
        fun failed(why: MediaFailure, detail: String): VideoOpen {
            opened.forEach { it.release() }
            return VideoOpen.Failed(why, detail)
        }
        return try {
            val uri = item.uri.toUri()
            val file = extractor(uri, opened)
            val formats = (0 until file.trackCount).map(file::getTrackFormat)
            val videos = formats.indices.filter { mime(formats[it]).startsWith("video/") }
            if (videos.isEmpty()) return failed(MediaFailure.NotSupported, "no video track among ${formats.size}")
            if (file.drmInitData != null || !file.psshInfo.isNullOrEmpty()) return failed(MediaFailure.NotSupported, "protected")
            val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder && !it.isAlias }
            // The first track that has a decoder (Dolby Vision files often have a second one, plain HEVC).
            val (track, decoders) = videos.firstNotNullOfOrNull { t -> videoDecoders(all, formats[t]).takeIf { it.isNotEmpty() }?.let { t to it } }
                ?: return failed(MediaFailure.NotSupported, "no decoder for ${videos.joinToString { mime(formats[it]) }}")
            val format = formats[track]
            val sounds = formats.indices.filter { mime(formats[it]).startsWith("audio/") }
            val heard = sounds.firstNotNullOfOrNull { t -> decoders(all, formats[t]).takeIf { it.isNotEmpty() }?.let { t to it } }
            // Its own reader: the two tracks are not read at the same pace.
            val sound = heard?.let { (t, d) -> ExtractorTrack(extractor(uri, opened), t) to d }
            val (w, h) = size(format)
            val durationUs = listOfNotNull(track, heard?.first).maxOf { formats[it].getLong(MediaFormat.KEY_DURATION, 0) }
            VideoOpen.Ready(
                CodecVideoPlayer(
                    VideoInfo(w, h, durationUs / 1000, sound != null), durationUs, ExtractorTrack(file, track), decoders, sound?.first, sound?.second.orEmpty(),
                    if (sound == null && sounds.isNotEmpty()) "sound: no decoder for ${sounds.joinToString { mime(formats[it]) }}: the video goes without" else null,
                ),
            )
        } catch (e: FileNotFoundException) {
            failed(MediaFailure.Gone, name(e))
        } catch (e: SecurityException) {
            failed(MediaFailure.Gone, name(e))
        } catch (e: IOException) {
            failed(MediaFailure.Unreadable, name(e))
        } catch (e: RuntimeException) {
            failed(MediaFailure.Unreadable, name(e))
        }
    }

    /** Its own descriptor each time (two on one share their place in the file), held until released: a file deleted meanwhile still plays. */
    private fun extractor(uri: Uri, opened: MutableList<MediaExtractor>): MediaExtractor {
        val file = resolver.openAssetFileDescriptor(uri, "r") ?: throw FileNotFoundException()
        return file.use { f -> MediaExtractor().also { opened += it }.apply { setDataSource(f) } }
    }

    private fun size(f: MediaFormat): Pair<Int, Int> {
        val crop = listOf("crop-left", "crop-top", "crop-right", "crop-bottom")
        return displayedSize(
            f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT), f.getInteger(MediaFormat.KEY_ROTATION, 0),
            if (crop.all(f::containsKey)) crop.map(f::getInteger) else null,
            f.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH, 1), f.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT, 1),
        )
    }
}

private fun mime(f: MediaFormat): String = f.getString(MediaFormat.KEY_MIME).orEmpty()

/** The error's class only: its message may hold the file's path. */
private fun name(e: Throwable): String = e.javaClass.simpleName

private fun videoDecoders(all: List<MediaCodecInfo>, format: MediaFormat): List<Decoder> {
    val dolby = mime(format) == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
    val own = decoders(all, format)
    // Profile 8 is HEVC that any decoder reads, with Dolby's data beside it.
    val found = if (own.isEmpty() && dolby && format.getInteger(MediaFormat.KEY_PROFILE, 0) == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt) {
        decoders(all, MediaFormat(format).apply {
            setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_HEVC)
            removeKey(MediaFormat.KEY_PROFILE)
            removeKey(MediaFormat.KEY_LEVEL)
        })
    } else {
        own
    }
    if (!dolby && !isHdr(format)) return found
    // HDR: SDR is asked for; the first one again without asking, in case it is refused.
    return found.map { d -> Decoder(d.name, MediaFormat(d.format).apply { setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }) } + found.take(1)
}

private fun isHdr(f: MediaFormat): Boolean =
    f.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0).let { it == MediaFormat.COLOR_TRANSFER_ST2084 || it == MediaFormat.COLOR_TRANSFER_HLG }

private fun decoders(all: List<MediaCodecInfo>, format: MediaFormat): List<Decoder> {
    val mime = mime(format)
    fun caps(i: MediaCodecInfo) = i.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) }?.let { t -> runCatching { i.getCapabilitiesForType(t) }.getOrNull() }
    fun fit(i: MediaCodecInfo): Fit {
        val c = caps(i) ?: return Fit.No
        // Those for protected or tunneled playback only.
        if (c.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback) || c.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)) return Fit.No
        if (runCatching { c.isFormatSupported(format) }.getOrDefault(true)) return Fit.Yes
        // The same kind, without its size and rate.
        val kind = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, mime)
            if (format.containsKey(MediaFormat.KEY_PROFILE)) setInteger(MediaFormat.KEY_PROFILE, format.getInteger(MediaFormat.KEY_PROFILE))
        }
        return if (runCatching { c.isFormatSupported(kind) }.getOrDefault(true)) Fit.TooMuch else Fit.No
    }
    return decoderOrder(all, { it.isHardwareAccelerated }, ::fit).map { Decoder(it.name, format) }
}

/** One track of a file. */
internal interface TrackReader : Closeable {
    /** To the last key sample at or before [us]. */
    fun seek(us: Long)
    /** The next sample in [into]: its size, -1 at the end. Its time is [us], until [advance]. */
    fun read(into: ByteBuffer): Int
    val us: Long
    /** The next sample is a key one. */
    val key: Boolean
    fun advance()
}

private class ExtractorTrack(private val file: MediaExtractor, track: Int) : TrackReader {
    init { file.selectTrack(track) }

    override fun seek(us: Long) {
        file.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        // None before: from the first.
        if (file.sampleTime < 0) file.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
    }

    override fun read(into: ByteBuffer): Int = file.readSampleData(into, 0)
    override val us: Long get() = file.sampleTime
    override val key: Boolean get() = file.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
    override fun advance() { file.advance() }
    override fun close() = file.release()
}

/** The part of a running decoder both tracks share: its input, and going elsewhere in the file. */
internal class Feed(private val codec: MediaCodec, private val format: MediaFormat, private val track: TrackReader) {
    private var ended = false
    private var used = false
    /** The decoder gave something: it has read its setup data. */
    var answered = false
    /** The last key sample read, and how many were read since: the place in the file, to come back to. */
    private var keyUs = 0L
    private var sinceKey = 0

    fun seek(us: Long) {
        track.seek(us)
        flush()
    }

    /** As [PictureSource.skipTo]. */
    fun skipTo(us: Long): Boolean {
        if (ended) return false
        track.seek(us)
        if (track.us > keyUs) {
            flush()
            return true
        }
        track.seek(keyUs)
        repeat(sinceKey) { track.advance() }
        return false
    }

    private fun flush() {
        ended = false
        if (!used) return
        codec.flush()
        // Flushed before it gave anything, a decoder may have lost the setup data given with its format.
        if (!answered) setup()
    }

    private fun setup() {
        for (key in listOf("csd-0", "csd-1", "csd-2")) {
            val data = format.getByteBuffer(key)?.duplicate()?.apply { rewind() } ?: continue
            val i = codec.dequeueInputBuffer(SETUP_WAIT_US)
            check(i >= 0) { "no input buffer" }
            val size = data.remaining()
            codec.getInputBuffer(i)!!.put(data)
            codec.queueInputBuffer(i, 0, size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
        }
    }

    /** Gives the decoder all the input it takes now. */
    fun fill() {
        while (!ended) {
            val i = codec.dequeueInputBuffer(0)
            if (i < 0) return
            used = true
            val size = track.read(codec.getInputBuffer(i)!!)
            if (size < 0) {
                ended = true
                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            } else {
                val us = track.us
                if (track.key) {
                    keyUs = us
                    sinceKey = 0
                }
                sinceKey++
                codec.queueInputBuffer(i, 0, size, us, 0)
                track.advance()
            }
        }
    }

    private companion object { const val SETUP_WAIT_US = 100_000L }
}

private const val OUTPUT_WAIT_US = 10_000L

private fun MediaCodec.end() {
    runCatching { stop() }
    runCatching { release() }
}

/** The pictures of [track], decoded to a surface by [codec] (started). Its rotation and crop reach the relay with them (the surface's transform). */
internal class CodecPictures(private val codec: MediaCodec, format: MediaFormat, track: TrackReader) : PictureSource {
    private val feed = Feed(codec, format, track)
    private val info = MediaCodec.BufferInfo()
    private var ended = false

    override fun seek(us: Long) {
        ended = false
        feed.seek(us)
    }

    override fun next(): PictureSource.Out {
        if (ended) return PictureSource.Out.End
        feed.fill()
        val i = codec.dequeueOutputBuffer(info, OUTPUT_WAIT_US)
        if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return PictureSource.Out.None
        feed.answered = true
        if (i < 0) return PictureSource.Out.None
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
            ended = true
            // The last picture may come with the end.
            if (info.size == 0) {
                codec.releaseOutputBuffer(i, false)
                return PictureSource.Out.End
            }
        }
        return PictureSource.Out.Picture(i, info.presentationTimeUs)
    }

    override fun skipTo(us: Long): Boolean = !ended && feed.skipTo(us)
    override fun show(picture: PictureSource.Out.Picture, atNs: Long) = codec.releaseOutputBuffer(picture.index, atNs)
    override fun drop(picture: PictureSource.Out.Picture) = codec.releaseOutputBuffer(picture.index, false)
    override fun close() = codec.end()
}

/** The sound of [track], decoded by [codec] (started). */
internal class CodecSound(private val codec: MediaCodec, format: MediaFormat, private val track: TrackReader) : SoundSource {
    private val feed = Feed(codec, format, track)
    private val info = MediaCodec.BufferInfo()
    /** The decoder's own, which it may change as it goes (some AAC files say half their rate). */
    private var pcm: PcmFormat? = null
    private var ended = false

    override fun seek(us: Long) {
        ended = false
        feed.seek(us)
    }

    override fun next(): SoundSource.Out {
        if (ended) return SoundSource.Out.End
        feed.fill()
        val i = codec.dequeueOutputBuffer(info, OUTPUT_WAIT_US)
        if (i == MediaCodec.INFO_TRY_AGAIN_LATER) return SoundSource.Out.None
        feed.answered = true
        if (i < 0) {
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) pcm = null
            return SoundSource.Out.None
        }
        ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        val f = pcm ?: format().also { pcm = it }
        val data = codec.getOutputBuffer(i)
        val out = if (data == null || info.size <= 0) null else {
            data.position(info.offset)
            data.limit(info.offset + info.size)
            SoundSource.Out.Sound(info.presentationTimeUs, ByteBuffer.allocate(info.size).put(data).apply { flip() }, f)
        }
        codec.releaseOutputBuffer(i, false)
        return out ?: if (ended) SoundSource.Out.End else SoundSource.Out.None
    }

    private fun format(): PcmFormat = codec.outputFormat.let { f ->
        val encoding = when (val e = f.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)) {
            AudioFormat.ENCODING_PCM_16BIT -> PcmEncoding.Pcm16
            AudioFormat.ENCODING_PCM_FLOAT -> PcmEncoding.Float
            AudioFormat.ENCODING_PCM_8BIT -> PcmEncoding.Pcm8
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> PcmEncoding.Pcm24
            AudioFormat.ENCODING_PCM_32BIT -> PcmEncoding.Pcm32
            else -> error("PCM encoding $e")
        }
        PcmFormat(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), encoding)
    }

    override fun close() {
        codec.end()
        track.close()
    }
}

/**
 * Plays a video of the phone on the relay's input surface ([VideoLoop]) and gives its sound ([SoundLoop], [SoundTrack]),
 * both on one clock ([PlayerState]). Its two threads own its files and decoders.
 */
internal class CodecVideoPlayer(
    override val info: VideoInfo,
    durationUs: Long,
    private val pictures: TrackReader,
    private val decoders: List<Decoder>,
    private val heard: TrackReader?,
    private val soundDecoders: List<Decoder>,
    /** Said to the journal once it starts. */
    private val remark: String? = null,
) : VideoPlayer {
    private val state = PlayerState(durationUs, info.hasSound)
    private val track = SoundTrack(state.clock)
    override val sound: PcmSource get() = track
    @Volatile private var paleHdr = false
    private val _playback = MutableStateFlow(playback(state.told()))
    override val playback: StateFlow<VideoPlayback> = _playback.asStateFlow()

    private var threads: List<Thread> = emptyList()
    private var closed = false
    private var note: (String) -> Unit = {}

    init { state.onChange = { _playback.value = playback(it) } }

    private fun playback(t: PlayerState.Told) = VideoPlayback(
        playing = t.playing, ended = t.ended, positionMs = t.positionUs / 1000, at = SystemClock.elapsedRealtime(),
        durationMs = info.durationMs, hasSound = t.hasSound, seeking = t.seeking, hdrNotConverted = paleHdr,
    )

    override fun start(
        surface: Surface,
        atMs: Long,
        playing: Boolean,
        soundRate: Int,
        soundChannels: Int,
        onNote: (String) -> Unit,
        onFailure: (MediaFailure, String) -> Unit,
    ) {
        check(threads.isEmpty() && !closed)
        note = onNote
        remark?.let(onNote)
        track.setFormat(soundRate, soundChannels)
        state.begin(atMs * 1000, playing)
        val turns = DecoderTurns(decoders.size)
        val loop = VideoLoop(state, open = { worked -> nextDecoder(turns, worked, surface) }, note = onNote) { why, detail ->
            if (state.over()) onFailure(why, "${mime(decoders.first().format)}, $detail")
        }
        val video = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
            try {
                loop.run()
            } finally {
                pictures.close()
            }
        }, "allcast-video")
        val sound = heard?.let { t ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val source = soundDecoder(t)
                if (source != null) SoundLoop(state, source, track, onNote).run()
                else {
                    t.close()
                    state.soundLost()
                }
            }, "allcast-video-sound")
        }
        threads = listOfNotNull(video, sound).onEach { it.start() }
    }

    /** The pictures' next decoder, on [surface]; null once none is left, or the video is closed. */
    private fun nextDecoder(turns: DecoderTurns, worked: Boolean, surface: Surface): PictureSource? {
        // The decoder before may still hold the surface, or its place among the phone's codecs, for a moment.
        var waits = longArrayOf(0, 50, 100, 200)
        var next = turns.next(worked)
        while (next != null) {
            val d = decoders[next]
            for (ms in waits) {
                if (ms > 0) Thread.sleep(ms)
                if (state.job() == null) return null
                try {
                    val codec = started(d.name, d.format, surface)
                    describe(codec, d)
                    return CodecPictures(codec, d.format, pictures)
                } catch (e: IOException) {
                    Log.w(TAG, "decoder ${d.name}: ${name(e)}")
                } catch (e: RuntimeException) {
                    Log.w(TAG, "decoder ${d.name}: ${name(e)}")
                }
            }
            note("decoder: ${d.name} refused")
            waits = longArrayOf(0)
            next = turns.next(false)
        }
        return null
    }

    private fun started(name: String, format: MediaFormat, surface: Surface?): MediaCodec {
        val codec = MediaCodec.createByCodecName(name)
        try {
            codec.configure(format, surface, null, 0)
            codec.start()
        } catch (e: RuntimeException) {
            codec.release()
            throw e
        }
        return codec
    }

    private fun describe(codec: MediaCodec, d: Decoder) {
        val f = d.format
        val hdr = isHdr(f) || f.containsKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST)
        // A decoder that does not convert drops the request from its format.
        val converts = hdr && f.containsKey(MediaFormat.KEY_COLOR_TRANSFER_REQUEST) &&
            runCatching { codec.inputFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, 0) }.getOrDefault(0) == MediaFormat.COLOR_TRANSFER_SDR_VIDEO
        paleHdr = hdr && !converts
        note(
            "decoder: ${d.name}, ${mime(f)} ${f.getInteger(MediaFormat.KEY_WIDTH, 0)}×${f.getInteger(MediaFormat.KEY_HEIGHT, 0)}, " +
                "turned ${f.getInteger(MediaFormat.KEY_ROTATION, 0)}°${if (!hdr) "" else if (converts) ", HDR converted to SDR" else ", HDR not converted"}",
        )
    }

    private fun soundDecoder(t: TrackReader): SoundSource? {
        for (d in soundDecoders) {
            if (state.job() == null) return null
            try {
                return CodecSound(started(d.name, d.format, null), d.format, t).also { note("sound decoder: ${d.name}, ${mime(d.format)}") }
            } catch (e: IOException) {
                Log.w(TAG, "decoder ${d.name}: ${name(e)}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "decoder ${d.name}: ${name(e)}")
            }
        }
        note("sound: no decoder started; the video goes on without")
        return null
    }

    override fun setSoundFormat(rate: Int, channels: Int) = track.setFormat(rate, channels)
    override fun play() = state.play()
    override fun pause() = state.pause()
    override fun seekTo(ms: Long) { state.seek(ms * 1000) }

    override fun close() {
        if (closed) return
        closed = true
        state.over()
        track.close()
        if (threads.isEmpty()) {
            pictures.close()
            heard?.close()
            return
        }
        val end = SystemClock.uptimeMillis() + CLOSE_MS
        for (t in threads) t.join((end - SystemClock.uptimeMillis()).coerceAtLeast(1))
        if (threads.any { it.isAlive }) Log.w(TAG, "a decoder is still closing after $CLOSE_MS ms")
    }

    private companion object { const val CLOSE_MS = 1_000L }
}
