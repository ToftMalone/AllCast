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
import com.allcast.cast.LinkHealth
import com.allcast.cast.MediaRemote
import com.allcast.cast.PhotoDetail
import com.allcast.cast.PhotoOnTv
import com.allcast.cast.StreamFormat
import com.allcast.cast.StreamRequest
import com.allcast.cast.VideoMode
import com.allcast.data.Quality
import com.allcast.model.AutoLevel
import com.allcast.model.FrameArea
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.PhotoScene
import com.allcast.model.QualityReach
import com.allcast.model.TvCard
import com.allcast.model.VideoCodec
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** A photo ready for the TV, and its own size. */
private typealias Photo = PhotoLoader.Result.Ok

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
 * The frame is the quality's own; on a live path a photo may get a larger one, up to 4K, in an encoder of its own
 * (QualityPolicy.photoConfig says which, [PhotoFraming] whether the session bears it). It stays from photo to photo; a
 * video goes back to the quality's frame before it starts.
 *
 * Without a GL relay nothing can be drawn: [open] fails.
 *
 * Threads: every step runs on the capture's own ([control]); the files are read on one background coroutine, the last
 * item chosen only ([loads]), and on another the photos that may be chosen next ([ahead]); the sound has its thread
 * ([MediaSound]).
 *
 * The journal ([notes]) gets sizes, codecs and durations: never a title, a path or an address.
 */
internal class MediaCapture(
    private val context: Context,
    soundOnTv: Boolean,
    @Volatile private var quality: Quality,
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
    /** The encoder's frame, and the quality's own while the encoder makes a larger one for a photo. Read by the loaders. */
    @Volatile private var frame = 1920 to 1080
    @Volatile private var ownFrame = frame
    private val framing = PhotoFraming(SystemClock::elapsedRealtime)
    /** A new encoder is being given its first picture: what is drawn is for it. */
    private var restarting = false
    /** When a larger frame was last to be left (elapsedRealtime): a phone that refuses the smaller one is not asked each second. */
    private var leftAt = -LEAVE_AGAIN_MS
    private var sound: MediaSound? = null
    private var soundSpec: Triple<AudioCodec, Int, Int>? = null
    private var soundOn = soundOnTv
    @Volatile private var request: StreamRequest? = null
    private var generation = 0
    /** What the running [encoder] was made as and for: a restart the phone refused took a generation too, and leaves it running. */
    private var encoderGeneration = 0
    private var encoderRequest: StreamRequest? = null
    private var paused = false
    @Volatile private var idle = false
    @Volatile private var heat = 0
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
    /** An encoder is made while another one runs: a phone short of codecs may fail either, HEVC is fine. */
    @Volatile private var overlapping = false
    private var playbackJob: Job? = null

    private class Load(val ticket: Int, val item: MediaItem)

    private val loads = Channel<Load>(Channel.CONFLATED)
    /** The last one sent there, until it is read. */
    private var loading: Load? = null
    private val jobs = Channel<PhotosAhead.Job>(Channel.CONFLATED)
    private val ahead = PhotosAhead(object : PhotosAhead.Stage<Photo> {
        override fun read(job: PhotosAhead.Job) { jobs.trySend(job) }
        override fun fits(photo: Photo) = frameFor(photo.width, photo.height) == photo.size
        override fun pixels(photo: Photo) = photo.size.let { (w, h) -> w.toLong() * h }
    })
    /** The photo on the TV and its item, for [ahead] when it leaves. */
    private var onTv: Pair<MediaItem, Photo>? = null
    private val noted = HashMap<String, Int>()

    private val stage = object : MediaDeck.Stage<Photo> {
        override fun load(ticket: Int, item: MediaItem) {
            when (val t = ahead.take(ticket, item)) {
                is PhotosAhead.Taken.Ready -> control.post { if (!closed) photoReady(ticket, t.photo, "read in advance") }
                PhotosAhead.Taken.Coming -> Unit
                PhotosAhead.Taken.Absent -> read(Load(ticket, item))
            }
        }

        override fun showChoosing() {
            setPhotoOn(false)
            art(TvCard.Choosing)?.let { showPicture(it.still, stays = false, it.motion) }
        }

        override fun takesEncoder(photo: Photo): Boolean = (largerFrame(photo.width, photo.height)?.lines ?: 0) != framing.lines

        override fun showPhoto(photo: Photo) {
            // The bitrate first: the photo's key frame is made with it.
            setPhotoOn(true)
            deck.photoItem?.let { viewing.shown(it, photo) }
            // Its own encoder, whose first picture it is; refused, it shows in the one that runs.
            if (!restarting && !deck.decoding && takesEncoder(photo) && startEncoder(For.Photo)) return
            val live = request?.adaptive == true
            if (live) weigh()
            showPicture(photo.frame, stays = false, sharpens = live)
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
            // Back to the quality's frame before the decoder starts: never two encoders and a decoder at once, and the
            // video's first picture comes in its own frame.
            if (framing.lines > 0) startEncoder(For.Video)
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
            val shown = deck.photo?.let { p -> state.item?.let { it to p } }
            // Chosen under a pause's card: its page follows now, not once the cast goes on.
            if (overlay != null && shown != null && shown != onTv) viewing.shown(shown.first, shown.second)
            onTv?.let { (item, photo) -> if (!item.sameFile(shown?.first)) ahead.left(item, photo) }
            onTv = shown
            _media.value = state
        }
    }

    // What the user does with the photo on the TV: a zoom, a pointer, a drawing.
    private val _photo = MutableStateFlow<PhotoOnTv?>(null)
    private val askedScene = AtomicReference<PhotoScene?>()
    private val sceneAsked = AtomicBoolean()
    private val detailLoader = PhotoDetailLoader(context.contentResolver)
    private val detailJobs = Channel<PhotoViewing.Job>(Channel.CONFLATED)
    private val viewing = PhotoViewing(object : PhotoViewing.Stage {
        override fun draw(scene: PhotoScene?, now: Boolean) { relay?.setPhotoScene(scene, now) }
        override fun detail(detail: PhotoDetail?) { relay?.setPhotoDetail(detail?.picture, detail?.area ?: FrameArea.FULL) }
        // Not on a hot phone, nor for a TV that shows something else.
        override fun read(job: PhotoViewing.Job) { if (!paused && !idle && heat == 0) detailJobs.trySend(job) }
        override fun later(ms: Long, block: () -> Unit) { control.postDelayed({ if (!closed) block() }, ms) }
        override fun publish(photo: PhotoOnTv?) { _photo.value = photo }
    })

    private val deck: MediaDeck<Photo> = MediaDeck(stage, SystemClock::elapsedRealtime)

    override val media: MediaRemote = object : MediaRemote {
        override val state: StateFlow<MediaOnTv> = _media.asStateFlow()
        override fun show(item: MediaItem) = onDeck { choose(item) }
        override fun prepare(items: List<MediaItem>) = onDeck { ahead.want(items.filter { it.type == MediaType.Photo }) }
        override fun togglePlay() = onDeck { togglePlay() }
        override fun play() = onDeck { play() }
        override fun seekTo(ms: Long) = onDeck { seekTo(ms) }
        override fun setHeld(held: Boolean) = onDeck { setHeld(held) }
        override val photo: StateFlow<PhotoOnTv?> = _photo.asStateFlow()
        override fun showPhotoAs(scene: PhotoScene?) {
            // A finger's moves come faster than they are of use: one call on the way takes the last of them.
            askedScene.set(scene)
            if (sceneAsked.compareAndSet(false, true)) control.post {
                sceneAsked.set(false)
                if (!closed) viewing.ask(askedScene.get())
            }
        }

        private fun onDeck(block: MediaDeck<Photo>.() -> Unit) { control.post { if (!closed) deck.block() } }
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
        scope.launch(Dispatchers.IO) {
            for (l in loads) {
                val reading = launch { load(l) }
                // A shared file is another app's to give, which may never answer: the next choice does not wait for it
                // forever. An answer that comes late has an older ticket.
                if (l.item.shared) withTimeoutOrNull(SLOW_SHARE_MS) { reading.join() } else reading.join()
            }
        }
        // The same for what is read in advance, and for a part read again: given up, a choice that waits for it reads it itself.
        scope.launch(Dispatchers.IO) {
            for (j in jobs) {
                val reading = launch { loadAhead(j) }
                if (!j.item.shared) reading.join()
                else if (withTimeoutOrNull(SLOW_SHARE_MS) { reading.join() } == null) control.post {
                    if (!closed) ahead.done(j, null)?.let { read(Load(it, j.item)) }
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            for (j in detailJobs) {
                val reading = launch { loadDetail(j) }
                if (j.item.shared) withTimeoutOrNull(SLOW_SHARE_MS) { reading.join() } else reading.join()
            }
        }
    }

    private fun read(load: Load) {
        loading = load
        ahead.busy = true
        loads.trySend(load)
    }

    /** The control thread: [load] was read, or not. */
    private fun ended(load: Load) {
        if (loading !== load) return
        loading = null
        ahead.busy = false
    }

    /** The control thread: a photo to show, for the choice of [ticket]; [how]: how it was read, for the journal. */
    private fun photoReady(ticket: Int, photo: Photo, how: String) {
        noteSome("photo", "Photo: ${photo.detail}, $how")
        deck.photoReady(ticket, photo)
        refit()
    }

    /** The photo on the TV is read again when it was made for another frame than the encoder's; it shows meanwhile, scaled. */
    private fun refit() {
        val p = deck.photo ?: return
        val (w, h) = frame
        // Made for the larger frame it gets once the pause's card goes: not again. Exactly twice the encoder's (4K back
        // to 1080): the relay's own scaling takes the mean of each four pixels already.
        if (p.size == frame || p.size == w * 2 to h * 2 || p.size == frameFor(p.width, p.height)) return
        deck.refreshPhoto()
    }

    // The files (the loaders' coroutines).

    private fun loadAhead(job: PhotosAhead.Job) {
        val t0 = SystemClock.elapsedRealtime()
        val r = if (!job.wanted) null else photos.load(Uri.parse(job.item.uri), { job.wanted }) { w, h ->
            frameFor(w, h).takeIf { (fw, fh) -> fw.toLong() * fh <= job.room }
        } as? Photo
        val took = SystemClock.elapsedRealtime() - t0
        control.post {
            if (closed) return@post
            val ticket = ahead.done(job, r) ?: return@post
            if (r != null) photoReady(ticket, r, "read in $took ms, begun in advance") else read(Load(ticket, job.item))
        }
    }

    /** The part in sight of a photo zoomed in, read again in full detail. */
    private fun loadDetail(job: PhotoViewing.Job) {
        val t0 = SystemClock.elapsedRealtime()
        val r = if (job.wanted) detailLoader.read(job) else return
        val took = SystemClock.elapsedRealtime() - t0
        control.post {
            if (closed) return@post
            r.detail?.let { noteSome("photo zoom", "Photo zoomed in: ${it.picture.width}×${it.picture.height} read again in $took ms") }
            r.why?.let { noteSome("photo zoom not read", "Photo zoomed in: not read again ($it); it is enlarged as it is") }
            viewing.done(job, r.detail)
        }
    }

    private fun load(load: Load) {
        val t0 = SystemClock.elapsedRealtime()
        fun took() = "${SystemClock.elapsedRealtime() - t0} ms"
        when (load.item.type) {
            MediaType.Photo -> {
                when (val r = photos.load(Uri.parse(load.item.uri), frame = ::frameFor)) {
                    is PhotoLoader.Result.Ok -> {
                        val took = took()
                        control.post {
                            if (closed) return@post
                            photoReady(load.ticket, r, "read in $took")
                            ended(load)
                        }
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
                            ended(load)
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
            ended(load)
        }
    }

    private val Photo.size: Pair<Int, Int> get() = frame.width to frame.height

    // What is drawn (the control thread).

    /** The video's place in the encoder's frame. */
    private fun place(info: VideoInfo): ContentRect = frame.let { (w, h) -> QualityPolicy.fit(info.width, info.height, w, h) }

    /** Puts [picture] on the relay, at once, and in the session page's preview. */
    private fun showPicture(picture: Bitmap, stays: Boolean, moves: CardMotion? = null, sharpens: Boolean = false): Long {
        val ns = relay?.showCard(picture, stays, moves, sharpens) ?: return -1L
        _preview.value = runCatching {
            // In two steps from 4K: one alone would keep one pixel out of many.
            val half = if (picture.width > PREVIEW_WIDTH * 4) picture.scale(picture.width / 2, picture.height / 2) else picture
            half.scale(PREVIEW_WIDTH, maxOf(1, PREVIEW_WIDTH * picture.height / picture.width))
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

    override fun photoCeiling(codec: VideoCodec): VideoMode? {
        val own = (if (codec == VideoCodec.Hevc) hevcCeiling else ceiling) ?: return null
        return QualityPolicy.photoCeiling(WIDTH, HEIGHT, maxLines, VideoEncoder.capsFor(codec), own, withMax = quality == Quality.Max)
    }

    override val hevcNote: String get() = VideoEncoder.hevcNote

    override suspend fun open(request: StreamRequest): CastResult<StreamFormat> {
        val gen = onControl(fallback = CLOSED) {
            if (closed || _ended.value != null) return@onControl CLOSED
            val r = relay ?: GlRelay.create(frame.first, frame.second)?.also(::follow) ?: return@onControl NO_RELAY
            relay = r
            val same = !framing.opened() && encoderRequest == request && encoder != null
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
        r.onPhotoRefused = {
            control.post {
                if (closed) return@post
                note("photo zoom: this phone's GPU refused to draw it: the photos stay whole for this cast")
                viewing.refuse()
            }
        }
        r.averageShrink = true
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

    /** The larger frame a [width] × [height] photo gets now, null for the quality's own. Any thread. */
    private fun largerFrame(width: Int, height: Int): EncoderConfig? {
        val req = request ?: return null
        if (!framing.allowed) return null
        return QualityPolicy.photoConfig(WIDTH, HEIGHT, req, quality, maxLines, VideoEncoder.capsFor(req.videoCodec), heat, width, height, framing.lines)
            ?.copy(keyFrameIntervalS = LIVE_KEY_INTERVAL_S)
    }

    /** The frame a photo of that size is made for. Any thread: what changes meanwhile is put right once it is read ([refit]). */
    private fun frameFor(width: Int, height: Int): Pair<Int, Int> = largerFrame(width, height)?.let { it.width to it.height } ?: ownFrame

    /** What a new encoder is for: the request, the quality or the heat; a photo that wants another frame; a video about to start. */
    private enum class For { Stream, Photo, Video }

    private fun createEncoder(config: EncoderConfig, req: StreamRequest, why: For, larger: Boolean = false): VideoEncoder? {
        generation++
        return VideoEncoder.create(
            config, bus, generation, WIDTH, HEIGHT, codec = req.videoCodec,
            onNote = if (why == For.Stream) ::note else { line -> noteSome("photo encoder", line) },
            // Refused while a decoder runs (or was just closed): the phone may be short of codecs, HEVC is fine.
            recordHevcFailure = !decoding && why == For.Stream && !larger,
            smallerSizes = !larger,
        )
    }

    /** What the session's page says of the quality: what a video gets ([own]), and how far a photo goes beyond it. */
    private fun tellQuality(req: StreamRequest, own: EncoderConfig) {
        val caps = VideoEncoder.capsFor(req.videoCodec)
        val photos = if (framing.over) null else QualityPolicy.photoConfig(WIDTH, HEIGHT, req, quality, maxLines, caps, heat, WIDTH, HEIGHT)?.lines
        _reach.value = QualityPolicy.reach(WIDTH, HEIGHT, req, caps, offered, maxLines).let { it.copy(photoLines = photos?.takeIf { p -> p > it.lines }) }
        // « Auto » does not climb here (a still photo tells nothing of the link): the page says it stays fixed.
        _autoLevel.value = own.lines.takeIf { quality == Quality.Auto }?.let { AutoLevel(it, own.fps, it, own.fps, adaptive = false, photoLines = photos) }
    }

    /**
     * (Re)starts the encoder for the current request, quality and heat, and for the photo on the TV: a new generation.
     * False: the running one stays. [grows]: the photo may take a larger frame than the one it shows in.
     */
    private fun startEncoder(why: For = For.Stream, grows: Boolean = true): Boolean {
        overlapping = encoder != null
        return try { replaceEncoder(why, grows) } finally { overlapping = false }
    }

    private fun replaceEncoder(why: For, grows: Boolean): Boolean {
        val req = request ?: return false
        val r = relay ?: return false
        val config = encoderConfig(req)
        val old = encoder
        // Not while a video starts: the frame is its own.
        val larger = deck.photo?.takeIf { !deck.decoding && (grows || framing.lines > 0) }?.let { largerFrame(it.width, it.height) }
        var enc = larger?.let { createEncoder(it, req, why, larger = true) }
        val large = enc != null
        if (larger != null && !large) {
            framing.refused()
            note("photo frame: the encoder refused ${larger.width}×${larger.height}: the photos stay in the quality's own frame for this cast")
        }
        tellQuality(req, config)
        // The one that runs is the quality's own already.
        if (larger != null && !large && why == For.Photo && old != null && framing.lines == 0) return false
        var reopen: MediaDeck.Reopen? = null
        if (enc == null) enc = createEncoder(config, req, why)
        if (!large && decoding && why == For.Stream && (enc == null || enc.config.width < config.width || enc.config.height < config.height)) {
            // Two encoders and a decoder at once may be one codec too many: the decoder gives its place meanwhile.
            note("encoder: ${if (enc == null) "refused" else "smaller than asked"} while a video is decoded: the video stops, and starts again after it")
            enc?.close()
            reopen = deck.suspendVideo()
            enc = createEncoder(config, req, why)
        }
        if (enc == null) {
            Log.w(TAG, "no encoder for $config")
            reopen?.let(deck::reopen)
            return false
        }
        val made: VideoEncoder = enc
        made.onFailure = { control.post { if (!closed) encoderFailed(made, large, it) } }
        made.failureCounts = { !decoding && !large && !overlapping }
        if (idle) enc.suspend(true)
        encoder = enc
        encoderGeneration = generation
        encoderRequest = req
        enc.onPicture = { pts, key, bytes -> still?.add(pts, key, bytes) }
        frame = enc.config.width to enc.config.height
        ownFrame = if (large) config.width to config.height else frame
        framing.runs(if (large) enc.config.lines else 0)
        applyShare(enc)
        cards.keep(frame.first, frame.second)
        // The video's place in the new frame from its first picture on (never stretched to the whole of it).
        val rect = deck.video?.let(::place) ?: ContentRect(0, 0, frame.first, frame.second)
        old?.retired = true
        // The photo is drawn next: the relay may still hold the one before it.
        r.setOutput(enc.inputSurface, frame.first, frame.second, rect, enc.config.fps, redraws = deck.photo == null)
        val card = overlay?.let(::art)
        restarting = true
        if (card != null) showPicture(card.still, stays = true, card.motion) else deck.redraw()
        restarting = false
        if (!r.cardOn) r.inputKeyFrame(now = true)
        old?.close()
        refit()
        ahead.frameChanged()
        reopen?.let(deck::reopen)
        pollStats()
        return true
    }

    /** [enc] died. A photo's larger frame is not worth the cast: the photos go on in the quality's own. */
    private fun encoderFailed(enc: VideoEncoder, large: Boolean, e: Exception) {
        // Replaced meanwhile: the one that runs is fine.
        if (encoder !== enc) return
        if (large) {
            framing.refused()
            note("photo frame: its encoder failed (${e.javaClass.simpleName}): the photos go on in the quality's own frame for this cast")
            if (startEncoder()) return
        }
        end(CastError.CaptureFailed("encoder: ${e.javaClass.simpleName}"))
    }

    /** The photos leave their larger frame, for the link's sake or the TV's ([PhotoFraming]). False: it stays. */
    private fun leaveLargerFrame(why: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - leftAt < LEAVE_AGAIN_MS) return false
        leftAt = now
        noteSome("photo frame", "photo frame: back to the quality's own${if (framing.over) " for this cast" else ""}: $why")
        return startEncoder(grows = false)
    }

    /** The bitrate [enc] gets now: the quality's own, more for a photo on a live path, less when the link asks for it. */
    private fun applyShare(enc: VideoEncoder) {
        val req = request
        val photo = photoOn && req?.adaptive == true
        val most = (if (framing.lines > 0) req?.photo?.maxBitrate else null) ?: req?.maxBitrate
        val own = if (photo) QualityPolicy.stillBitrate(enc.config, most) else enc.config.bitrate
        val want = QualityPolicy.sharedBitrate(bitrateShare, own, most)
        if (want != enc.bitrate) enc.setBitrate(want)
    }

    private fun setPhotoOn(on: Boolean) {
        photoOn = on
        if (!on) {
            still = null
            viewing.gone()
        }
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
            if (closed) return@post
            bitrateShare = share.coerceIn(0.0, 1.0)
            val could = framing.allowed
            val left = framing.share(bitrateShare) && leaveLargerFrame("the link carries less than it needs")
            if (!left) encoder?.let(::applyShare)
            if (framing.allowed != could) ahead.frameChanged()
        }
    }

    override fun reportLinkHealth(health: LinkHealth) {
        control.post { if (!closed && framing.health(health)) leaveLargerFrame("the TV does not keep up with it") }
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
            holdAhead()
            if (!paused) viewing.again()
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
            holdAhead()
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
            framing.heat(step)
            holdAhead()
            Log.i(TAG, "encoder: heat step $step")
            // Cooled, the photo on the TV stays in the frame it has: the next one may have a larger one again.
            if (request != null && !closed) startEncoder(grows = false)
        }
    }

    /** Photos are read in advance only while the TV shows the cast and the phone is cool. */
    private fun holdAhead() = ahead.hold(paused || idle || heat > 0)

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
        jobs.close()
        detailJobs.close()
        val work = Runnable {
            deck.close()
            ahead.close()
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
        /** How long a choice waits for a shared file chosen before it. */
        const val SLOW_SHARE_MS = 3_000L
        const val LEAVE_AGAIN_MS = 10_000L
        const val CLOSED = -1
        const val NO_ENCODER = -2
        const val NO_RELAY = -3
    }
}
