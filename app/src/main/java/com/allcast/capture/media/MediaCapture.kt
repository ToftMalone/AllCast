package com.allcast.capture.media

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.graphics.scale
import com.allcast.capture.AudioCodec
import com.allcast.capture.ContentRect
import com.allcast.capture.EncoderConfig
import com.allcast.capture.FrameBus
import com.allcast.capture.GlRelay
import com.allcast.capture.PreviewThrottle
import com.allcast.capture.QualityPolicy
import com.allcast.capture.RunningCapture
import com.allcast.capture.CardMotion
import com.allcast.capture.TvCards
import com.allcast.capture.VideoEncoder
import com.allcast.capture.awaitCardKey
import com.allcast.capture.awaitStreamFormat
import com.allcast.cast.CaptureStats
import com.allcast.cast.CastError
import com.allcast.cast.CastResult
import com.allcast.cast.MediaRemote
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.data.Quality
import com.allcast.model.AutoLevel
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.QualityReach
import com.allcast.model.TvCard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * The photos and videos chosen in Allcast, for a session (ScreenSource.Media, docs/cast-core.md §6): the sibling of
 * ScreenCapture with no MediaProjection. Nothing else of the phone reaches the TV, and it goes on when the phone locks
 * or another app is in front.
 *
 * What the TV shows ([MediaDeck] says when): the « Choosing » card until something is chosen; a photo, whole in the frame
 * ([PhotoLoader]), drawn by the GL relay as it draws a TV card; a video, decoded into the relay's input ([VideoPlayer]),
 * its last picture drawn again while it is still. All of it on a 16:9 frame, black around the picture, the encoder and
 * the bus being ScreenCapture's. A pause's card ([showCard]) hides it.
 *
 * Without a GL relay nothing can be drawn: [open] fails.
 *
 * Threads: every step runs on the capture's own ([control]); the files are read on one background coroutine, the last
 * item chosen only ([loads]); the sound has its thread ([MediaSound]).
 *
 * The journal ([notes]) gets sizes, codecs and durations: never a title, a path or an address.
 */
internal class MediaCapture(
    private val context: Context,
    soundOnTv: Boolean,
    private var quality: Quality,
    private val maxLines: Int,
    private val photos: PhotoLoader,
    private val videos: VideoOpener,
) : RunningCapture {
    override val bus = FrameBus()
    private val thread = HandlerThread("allcast-media").apply { start() }
    private val control = Handler(thread.looper)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _preview = MutableStateFlow<Bitmap?>(null)
    override val preview: StateFlow<Bitmap?> = _preview.asStateFlow()
    /** Nothing of the screen is sent: no protected content to tell. */
    override val protectedContent: StateFlow<Boolean> = MutableStateFlow(false)
    private val _ended = MutableStateFlow<CastError?>(null)
    override val ended: StateFlow<CastError?> = _ended.asStateFlow()
    private val _stats = MutableStateFlow(CaptureStats())
    override val stats: StateFlow<CaptureStats> = _stats.asStateFlow()
    private val _notes = Channel<String>(64, BufferOverflow.DROP_OLDEST)
    override val notes: Flow<String> = _notes.receiveAsFlow()
    private val _soundCarried = MutableStateFlow(false)
    override val soundCarried: StateFlow<Boolean> = _soundCarried.asStateFlow()
    private val _reach = MutableStateFlow<QualityReach?>(null)
    override val reach: StateFlow<QualityReach?> = _reach.asStateFlow()
    private val _autoLevel = MutableStateFlow<AutoLevel?>(null)
    override val autoLevel: StateFlow<AutoLevel?> = _autoLevel.asStateFlow()
    private val _media = MutableStateFlow(MediaOnTv())

    /** No other app is heard, and Allcast plays nothing on the phone: no phone mute, no priority to take back. */
    override var onSoundStart: (() -> Unit)? = null
    override fun onTvVolumeKey() = Unit

    @Volatile private var relay: GlRelay? = null
    override val cardsOnTv: Boolean get() = relay != null
    @Volatile private var encoder: VideoEncoder? = null
    /** The encoder's frame, for the photos being read (the loader's thread). */
    @Volatile private var frame = 1920 to 1080
    private var sound: MediaSound? = null
    private var soundSpec: Triple<AudioCodec, Int, Int>? = null
    private var soundOn = soundOnTv
    private var request: StreamRequest? = null
    private var generation = 0
    /** What the running [encoder] was made as and for: a restart the phone refused took a generation too, and leaves it running. */
    private var encoderGeneration = 0
    private var encoderRequest: StreamRequest? = null
    private var paused = false
    @Volatile private var idle = false
    private var heat = 0
    private var bitrateShare = 1.0
    @Volatile private var offered: VideoMode? = null
    @Volatile private var closed = false

    /** The card a pause shows over everything, null for none. */
    private var overlay: TvCard? = null
    private val cards = TvCards(context)

    private val previewThrottle = PreviewThrottle(PREVIEW_INTERVAL_MS)
    /** The session page shows the preview. */
    @Volatile private var previewWatched = false
    /** The video's picture was not read back since it came on the TV, or since the page watches: the next one goes at once. */
    @Volatile private var previewDue = false

    /** What the relay's input shows is a video (the control thread), for the preview. */
    private var videoOn = false
    /** What the TV shows is a photo (the control thread). */
    private var photoOn = false
    /** What the encoder made of the photo just shown, for the journal. */
    @Volatile private var still: StillSizes? = null
    /** A video decoder shares the phone's codecs with the encoder. */
    @Volatile private var decoding = false
    private var playbackJob: Job? = null

    private class Load(val ticket: Int, val item: MediaItem)

    private val loads = Channel<Load>(Channel.CONFLATED)
    private val noted = HashMap<String, Int>()

    private val stage = object : MediaDeck.Stage<Bitmap> {
        override fun load(ticket: Int, item: MediaItem) { loads.trySend(Load(ticket, item)) }

        override fun showChoosing() {
            setPhotoOn(false)
            art(TvCard.Choosing)?.let { showPicture(it.still, stays = false, it.motion) }
        }

        override fun showPhoto(photo: Bitmap) {
            // The bitrate first: the photo's key frame is made with it.
            setPhotoOn(true)
            val live = request?.adaptive == true
            if (live) weigh()
            showPicture(photo, stays = false, sharpens = live)
        }

        override fun showVideo(info: VideoInfo) {
            setPhotoOn(false)
            val r = relay ?: return
            r.setInputSize(info.width, info.height, place(info))
            r.showCard(null)
            previewDue = true
            // The photo's preview would stand for the video until it is read back.
            if (!previewWatched) _preview.value = null
        }

        override fun start(player: VideoPlayer, atMs: Long, playing: Boolean) {
            val r = relay ?: return deck.playerFailed(player, MediaFailure.NotSupported)
            val info = player.info
            r.nextInput(info.width, info.height) { control.post { deck.videoShown(player) } }
            playbackJob?.cancel()
            playbackJob = scope.launch { player.playback.collect { control.post { deck.playbackChanged(player) } } }
            val (_, rate, channels) = soundSpec ?: Triple(AudioCodec.Aac, 48_000, 2)
            fun onFailure(why: MediaFailure, detail: String) {
                control.post {
                    if (closed) return@post
                    noteSome("video failed", "Video failed: ${why.name} ($detail)")
                    deck.playerFailed(player, why)
                }
            }
            fun onNote(line: String) { control.post { if (!closed) noteSome("video ${line.substringBefore(':')}", "Video $line") } }
            runCatching { player.start(r.inputSurface, atMs, playing, rate, channels, ::onNote, ::onFailure) }
                .onFailure { onFailure(MediaFailure.NotSupported, it.javaClass.simpleName) }
        }

        override fun cancelStart(): Boolean = relay?.cancelNextInput() ?: true

        override fun publish(state: MediaOnTv) {
            sound?.source = deck.sound
            decoding = deck.decoding
            val v = deck.video != null
            if (v != videoOn) {
                videoOn = v
                updateReadback()
            }
            _media.value = state
        }
    }

    private val deck: MediaDeck<Bitmap> = MediaDeck(stage, SystemClock::elapsedRealtime)

    override val media: MediaRemote = object : MediaRemote {
        override val state: StateFlow<MediaOnTv> = _media.asStateFlow()
        override fun show(item: MediaItem) = onDeck { choose(item) }
        override fun togglePlay() = onDeck { togglePlay() }
        override fun play() = onDeck { play() }
        override fun seekTo(ms: Long) = onDeck { seekTo(ms) }
        override fun setHeld(held: Boolean) = onDeck { setHeld(held) }

        private fun onDeck(block: MediaDeck<Bitmap>.() -> Unit) { control.post { if (!closed) deck.block() } }
    }

    init {
        // A key frame asked for: the photo's or the card's picture drawn again as one, else the video's.
        bus.keyFrameRequester = {
            val r = relay
            if (r == null) encoder?.requestKeyFrame() else if (r.cardOn) r.redrawCard() else r.inputKeyFrame()
        }
        scope.launch { bus.audioConsumers.collect { n -> _soundCarried.value = n > 0 } }
        scope.launch {
            _preview.subscriptionCount.map { it > 0 }.distinctUntilChanged().collect { on ->
                control.post {
                    previewWatched = on
                    if (on) previewDue = true
                    updateReadback()
                }
            }
        }
        // One file at a time, the last chosen.
        scope.launch(Dispatchers.IO) { for (l in loads) read(l) }
    }

    // The files (the loader's coroutine).

    private fun read(load: Load) {
        val t0 = SystemClock.elapsedRealtime()
        fun took() = "${SystemClock.elapsedRealtime() - t0} ms"
        when (load.item.type) {
            MediaType.Photo -> {
                val (w, h) = frame
                when (val r = photos.load(Uri.parse(load.item.uri), w, h)) {
                    is PhotoLoader.Result.Ok -> control.post {
                        noteSome("photo", "Photo: ${r.detail}, read in ${took()}")
                        deck.photoReady(load.ticket, r.frame)
                        // The frame changed size while it was read: shown as it is, and read again.
                        if (r.frame.width != frame.first || r.frame.height != frame.second) deck.refreshPhoto()
                    }
                    is PhotoLoader.Result.Failed -> failed(load, "Photo", r.why, r.detail)
                }
            }
            MediaType.Video -> {
                val r = runCatching { videos.open(load.item) }.getOrElse { VideoOpen.Failed(MediaFailure.Unreadable, it.javaClass.simpleName) }
                when (r) {
                    is VideoOpen.Ready -> {
                        val posted = control.post {
                            val i = r.player.info
                            noteSome("video", "Video: ${i.width}×${i.height}, ${i.durationMs / 1000} s, ${if (i.hasSound) "with sound" else "no sound"}, opened in ${took()}")
                            deck.videoReady(load.ticket, r.player)
                        }
                        if (!posted) r.player.close()
                    }
                    is VideoOpen.Failed -> failed(load, "Video", r.why, r.detail)
                }
            }
        }
    }

    private fun failed(load: Load, what: String, why: MediaFailure, detail: String) {
        control.post {
            noteSome("$what failed", "$what not shown: ${why.name} ($detail); the TV keeps what it shows")
            deck.failed(load.ticket, why)
        }
    }

    // What is drawn (the control thread).

    /** The video's place in the encoder's frame. */
    private fun place(info: VideoInfo): ContentRect = frame.let { (w, h) -> QualityPolicy.fit(info.width, info.height, w, h) }

    /** Puts [picture] on the relay, at once, and in the session page's preview. */
    private fun showPicture(picture: Bitmap, stays: Boolean, moves: CardMotion? = null, sharpens: Boolean = false): Long {
        val ns = relay?.showCard(picture, stays, moves, sharpens) ?: return -1L
        _preview.value = runCatching {
            picture.scale(PREVIEW_WIDTH, maxOf(1, PREVIEW_WIDTH * picture.height / picture.width))
        }.getOrNull()
        return ns
    }

    /** [card] ready for the encoder's frame, null when it cannot be drawn. */
    private fun art(card: TvCard): TvCards.Shown? = cards.get(card, frame.first, frame.second)

    override suspend fun showCard(card: TvCard?): Long? {
        val ns = onControl(fallback = -1L) {
            if (closed) return@onControl -1L
            overlay = card
            val shown = card?.let(::art)
            deck.setOverlay(shown != null)
            if (shown == null) 0L else {
                // The card's pictures are not the photo's.
                still = null
                showPicture(shown.still, stays = true, shown.motion)
            }
        }
        if (card == null || ns <= 0 || idle) return null
        val pictures = relay?.cardPictures ?: return null
        return awaitCardKey(bus, pictures, ns) { onControl(Unit) { if (!closed) relay?.redrawCard() } }
    }

    private fun onReadback(relay: GlRelay, rgba: ByteArray, w: Int, h: Int, now: Long) {
        // A photo or a card: its own picture is the preview.
        if (relay.cardOn || !previewWatched) return
        val due = previewThrottle.due(now)
        if (!due && !previewDue) return
        previewDue = false
        runCatching { GlRelay.bitmap(rgba, w, h) }.getOrNull()?.let { _preview.value = it }
    }

    /** A video is read back while the page watches, even when its picture is still. */
    private fun updateReadback() { relay?.steadyReadback = previewWatched && videoOn }

    // The encoder and the sound (the control thread).

    override val ceiling: VideoMode
        get() = QualityPolicy.ceiling(WIDTH, HEIGHT, maxLines, VideoEncoder.caps, withMax = quality == Quality.Max).also { offered = it }

    override val hevcCeiling: VideoMode?
        get() = VideoEncoder.hevcCaps?.let { QualityPolicy.ceiling(WIDTH, HEIGHT, maxLines, it, withMax = quality == Quality.Max) }

    override val hevcNote: String get() = VideoEncoder.hevcNote

    override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
        val gen = onControl(fallback = CLOSED) {
            if (closed || _ended.value != null) return@onControl CLOSED
            val r = relay ?: GlRelay.create(frame.first, frame.second)?.also(::follow) ?: return@onControl NO_RELAY
            relay = r
            val same = encoderRequest == request && encoder != null
            this.request = request
            if (!same && !startEncoder()) return@onControl NO_ENCODER
            startSound(request)
            // A TV that comes back starts from a new key frame of the photo: it sharpens at once, as a new photo.
            if (same && deck.photo != null) deck.redraw()
            bus.requestKeyFrame(force = true)
            encoderGeneration
        }
        return when (gen) {
            CLOSED -> CastResult.Err(_ended.value ?: CastError.CaptureFailed("closed"))
            NO_RELAY -> CastResult.Err(CastError.CaptureFailed("no GL relay"))
            NO_ENCODER -> CastResult.Err(CastError.CaptureFailed("no encoder"))
            else -> awaitStreamFormat(bus.video, bus.audio, ended, gen, request.audio != null, FORMAT_TIMEOUT_MS)
        }
    }

    private fun follow(r: GlRelay) {
        r.onReadback = { rgba, w, h, now -> onReadback(r, rgba, w, h, now) }
        r.keyFrameRequester = { encoder?.requestKeyFrame() }
        r.guardStamps = true
        r.steadyOutput = true
    }

    private fun startSound(req: StreamRequest) {
        val spec = req.audio?.let { Triple(it, req.audioSampleRate, req.audioChannels) } ?: return
        if (sound != null && spec == soundSpec) return
        sound?.close()
        bus.setAudioFormat(null)
        soundSpec = spec
        note("sound: ${req.audio} ${req.audioSampleRate} Hz ×${req.audioChannels} for the protocol (the videos' own, silence otherwise; the phone stays silent and is not muted)")
        sound = MediaSound(bus, req.audio, req.audioSampleRate, req.audioChannels).also {
            it.on = soundOn
            it.idle = idle
            it.source = deck.sound
            it.start()
        }
        deck.setSoundFormat(req.audioSampleRate, req.audioChannels)
    }

    private fun encoderConfig(req: StreamRequest): EncoderConfig =
        QualityPolicy.config(WIDTH, HEIGHT, req, quality, maxLines, VideoEncoder.capsFor(req.videoCodec), heat)
            // On a live path, key frames only when asked for (a new reader, a loss, each new picture): the periodic ones,
            // coarser than the pictures refined before them, would make a still photo soften and sharpen every few
            // seconds. An HLS stream (not adaptive) is cut on them: kept there.
            .let { if (req.adaptive) it.copy(keyFrameIntervalS = LIVE_KEY_INTERVAL_S) else it }

    private fun createEncoder(config: EncoderConfig, req: StreamRequest, counts: Boolean): VideoEncoder? {
        generation++
        return VideoEncoder.create(
            config, bus, generation, WIDTH, HEIGHT, onNote = ::note, codec = req.videoCodec,
            // Refused while a decoder runs (or was just closed): the phone may be short of codecs, HEVC is fine.
            recordHevcFailure = counts,
        )
    }

    /** (Re)starts the encoder for the current request, quality and heat: a new generation. False: the running one stays. */
    private fun startEncoder(): Boolean {
        val req = request ?: return false
        val r = relay ?: return false
        val config = encoderConfig(req)
        _reach.value = QualityPolicy.reach(WIDTH, HEIGHT, req, VideoEncoder.capsFor(req.videoCodec), offered, maxLines)
        // « Auto » does not climb here (a still photo tells nothing of the link): the page says it stays fixed.
        _autoLevel.value = minOf(config.width, config.height).takeIf { quality == Quality.Auto }?.let { AutoLevel(it, config.fps, it, config.fps, adaptive = false) }
        val old = encoder
        val counts = !decoding
        var enc = createEncoder(config, req, counts)
        var reopen: MediaDeck.Reopen? = null
        if (!counts && (enc == null || enc.config.width < config.width || enc.config.height < config.height)) {
            // Two encoders and a decoder at once may be one codec too many: the decoder gives its place meanwhile.
            note("encoder: ${if (enc == null) "refused" else "smaller than asked"} while a video is decoded: the video stops, and starts again after it")
            enc?.close()
            reopen = deck.suspendVideo()
            enc = createEncoder(config, req, counts)
        }
        if (enc == null) {
            Log.w(TAG, "no encoder for $config")
            reopen?.let(deck::reopen)
            return false
        }
        enc.onFailure = { control.post { if (!closed) end(CastError.CaptureFailed("encoder: ${it.javaClass.simpleName}")) } }
        enc.failureCounts = { !decoding }
        if (idle) enc.suspend(true)
        encoder = enc
        encoderGeneration = generation
        encoderRequest = req
        enc.onPicture = { pts, key, bytes -> still?.add(pts, key, bytes) }
        applyShare(enc)
        frame = enc.config.width to enc.config.height
        cards.keep(frame.first, frame.second)
        // The video's place in the new frame from its first picture on (never stretched to the whole of it).
        val rect = deck.video?.let(::place) ?: ContentRect(0, 0, frame.first, frame.second)
        r.setOutput(enc.inputSurface, frame.first, frame.second, rect, enc.config.fps)
        val card = overlay?.let(::art)
        if (card != null) showPicture(card.still, stays = true, card.motion) else deck.redraw()
        if (!r.cardOn) r.inputKeyFrame(now = true)
        old?.close()
        // The photo made for the other size shows meanwhile, scaled.
        deck.refreshPhotoFor(frame)
        reopen?.let(deck::reopen)
        pollStats()
        return true
    }

    /** The photo on the TV is read again when it was made for another frame. */
    private fun MediaDeck<Bitmap>.refreshPhotoFor(frame: Pair<Int, Int>) {
        val shown = photo ?: return
        if (shown.width != frame.first || shown.height != frame.second) refreshPhoto()
    }

    /** The bitrate [enc] gets now: the quality's own, more for a photo on a live path, less when the link asks for it. */
    private fun applyShare(enc: VideoEncoder) {
        val photo = photoOn && request?.adaptive == true
        val own = if (photo) QualityPolicy.stillBitrate(enc.config, request?.maxBitrate) else enc.config.bitrate
        val want = QualityPolicy.sharedBitrate(bitrateShare, own, request?.maxBitrate)
        if (want != enc.bitrate) enc.setBitrate(want)
    }

    private fun setPhotoOn(on: Boolean) {
        photoOn = on
        if (!on) still = null
        encoder?.let(::applyShare)
    }

    /** Notes what the encoder makes of the photo drawn from now on: whether it comes out sharp, and stays so. */
    private fun weigh() {
        val s = StillSizes(System.nanoTime() / 1_000)
        still = s
        control.postDelayed({
            if (!closed && still === s) {
                still = null
                s.words()?.let { noteSome("photo sizes", "Photo sent: $it, ${(encoder?.bitrate ?: 0) / 1000} kbit/s asked for") }
            }
        }, STILL_WATCH_MS)
    }

    override fun setBitrateShare(share: Double) {
        control.post {
            bitrateShare = share.coerceIn(0.0, 1.0)
            encoder?.let(::applyShare)
        }
    }

    override fun requestKeyFrame() = bus.requestKeyFrame(force = true)

    /**
     * Lets the relay draw or not. Whether the video plays is [MediaRemote.setHeld]'s: a TV that comes back needs a
     * picture before it plays anything, and the video must not run on meanwhile.
     */
    override fun setPaused(paused: Boolean) {
        control.post {
            this.paused = paused
            relay?.paused = paused
            if (!paused) bus.requestKeyFrame(force = true)
        }
    }

    override fun setIdle(idle: Boolean) {
        control.post {
            if (closed || idle == this.idle) return@post
            this.idle = idle
            encoder?.suspend(idle)
            relay?.idle = idle
            sound?.idle = idle
            Log.i(TAG, "encoder: ${if (idle) "suspended" else "running"}")
        }
    }

    override fun setSoundOnTv(on: Boolean) {
        control.post {
            soundOn = on
            sound?.on = on
            note("sound: the videos' sound turned ${if (on) "on" else "off"} for this cast")
        }
    }

    override fun setQuality(quality: Quality) {
        control.post {
            if (quality == this.quality) return@post
            this.quality = quality
            if (request != null && !closed) startEncoder()
        }
    }

    override fun setHeatStep(step: Int) {
        control.post {
            if (step == heat) return@post
            heat = step
            Log.i(TAG, "encoder: heat step $step")
            if (request != null && !closed) startEncoder()
        }
    }

    private var statsPolling = false

    private fun pollStats() {
        if (statsPolling) return
        statsPolling = true
        val tick = object : Runnable {
            override fun run() {
                if (closed) return
                encoder?.let { e -> _stats.value = e.stats().let { if (paused) it.copy(fps = 0, bitrate = null) else it } }
                control.postDelayed(this, 1_000)
            }
        }
        control.post(tick)
    }

    private fun note(line: String) {
        Log.i(TAG, line)
        _notes.trySend(line)
    }

    /** As [note], the first few of each [kind] only: an evening of photos never pushes the session's steps out of the journal. */
    private fun noteSome(kind: String, line: String) {
        val n = (noted[kind] ?: 0) + 1
        noted[kind] = n
        when {
            n < MAX_NOTES -> note(line)
            n == MAX_NOTES -> note("$line (the next ones are not noted)")
            else -> Log.i(TAG, line)
        }
    }

    /** Runs [block] on the control thread and returns its result, or [fallback] once that thread quit (closed). */
    private suspend fun <T> onControl(fallback: T, block: () -> T): T =
        if (Looper.myLooper() == thread.looper) block()
        else suspendCancellableCoroutine { cont ->
            if (!control.post { cont.resumeWith(runCatching(block)) }) cont.resume(fallback)
        }

    private fun end(error: CastError) {
        if (_ended.value == null) _ended.value = error
        close()
    }

    override fun close() {
        if (closed) return
        closed = true
        scope.cancel()
        loads.close()
        val work = Runnable {
            deck.close()
            sound?.close()
            sound = null
            encoder?.close()
            encoder = null
            relay?.close()
            relay = null
            cards.clear()
            bus.close()
            if (_ended.value == null) _ended.value = CastError.CaptureFailed("closed")
            thread.quitSafely()
        }
        if (Looper.myLooper() == thread.looper) work.run() else if (!control.post(work)) work.run()
    }

    private companion object {
        const val TAG = "AllcastMedia"
        /** What stands for the screen's size: a landscape 4K one, so that the quality alone sets the frame. */
        const val WIDTH = 3840
        const val HEIGHT = 2160
        const val FORMAT_TIMEOUT_MS = 5_000L
        const val PREVIEW_INTERVAL_MS = 1_000L
        const val PREVIEW_WIDTH = 480
        /** No periodic key frame for ten minutes: long for a still photo, and still a GOP every encoder can count (36 000 pictures at 60 fps). */
        const val LIVE_KEY_INTERVAL_S = 600
        /** When a photo's pictures are counted, after it was drawn: its first two seconds are out. */
        const val STILL_WATCH_MS = 3_000L
        const val MAX_NOTES = 6
        const val CLOSED = -1
        const val NO_ENCODER = -2
        const val NO_RELAY = -3
    }
}
