package com.allcast.capture.media

import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.VideoPlayback

/**
 * What a cast of photos and videos shows, and in which order things happen, without Android: MediaCapture does what it
 * asks ([Stage]) and tells it what came of it. [P]: a photo ready for the TV. One thread.
 *
 * - The last choice wins: each one has a ticket, and what comes for an older ticket is dropped.
 * - The TV never goes black: a photo takes the place of what shows once it is ready, a video with its first picture.
 *   Until then, and when it fails, the TV keeps what it showed.
 * - The relay has one input: the video before is closed (its last picture stays, [Base.Frozen]) before the next one
 *   starts, and only once that one is known to have a decoder.
 * - Choosing the item already on the TV never loses its place: a video paused goes on, one that ended starts again.
 *   Its file changed since (a photo rotated in the phone's gallery): it is read again.
 * - A card may hide it all ([setOverlay]: a pause), and the cast may hold the video ([setHeld]: a pause, a lost TV until
 *   its receiver runs again, a call): it goes on by itself after it, unless another item was chosen meanwhile.
 */
internal class MediaDeck<P>(private val stage: Stage<P>, private val now: () -> Long) {
    interface Stage<P> {
        /** Read [item] off this thread, then [photoReady], [videoReady] or [failed] with [ticket]. Replaces a load not begun yet. */
        fun load(ticket: Int, item: MediaItem)
        /** Shows the « Choosing » card, this photo, or the relay's input (a video's pictures, its last one included). */
        fun showChoosing()
        fun showPhoto(photo: P)
        fun showVideo(info: VideoInfo)
        /** [photo] will need a new encoder ([showPhoto]): the video's decoder leaves its place among the phone's codecs first. */
        fun takesEncoder(photo: P): Boolean = false
        /** Starts [player]; its first picture takes the place of what shows, then [videoShown]. */
        fun start(player: VideoPlayer, atMs: Long, playing: Boolean)
        /** Gives up waiting for the first picture of the player started last; false when it already came. */
        fun cancelStart(): Boolean
        fun publish(state: MediaOnTv)
    }

    private sealed interface Base<out P> {
        data object Choosing : Base<Nothing>
        class Photo<P>(val item: MediaItem, val photo: P) : Base<P>
        class Video(val item: MediaItem, val player: VideoPlayer) : Base<Nothing>
        /** A video whose player is closed: its last picture is still in the relay. */
        class Frozen(val item: MediaItem, val info: VideoInfo, val playback: VideoPlayback) : Base<Nothing>
    }

    private class Starting(val item: MediaItem, val player: VideoPlayer)

    /** A video to open again where it was ([suspendVideo]). */
    class Reopen(val item: MediaItem, val atMs: Long, val play: Boolean)

    private var base: Base<P> = Base.Choosing
    private var starting: Starting? = null
    private var ticket = 0
    private var loading: MediaItem? = null
    private var failure: MediaOnTv.Failed? = null
    private var failures = 0
    /** Where the video being loaded starts, and whether it plays. */
    private var askedAt = 0L
    private var askedPlay = true
    /** The video on the TV (or starting) should play, whatever holds it now. */
    private var play = false
    private var overlay = false
    private var held = false
    private var closed = false

    /** The player in use, its video shown or about to be. */
    private val player: VideoPlayer? get() = starting?.player ?: (base as? Base.Video)?.player

    /** A video decoder runs. */
    val decoding: Boolean get() = player != null

    /** The input's video (its last picture included), null when a photo or the « Choosing » card shows. */
    val video: VideoInfo? get() = when (val b = base) {
        is Base.Video -> b.player.info
        is Base.Frozen -> b.info
        else -> null
    }

    /** The photo on the TV, null when none is. */
    val photo: P? get() = (base as? Base.Photo<P>)?.photo

    /** Its item. */
    val photoItem: MediaItem? get() = (base as? Base.Photo<P>)?.item

    /** The sound of the video on the TV, null for a photo or a frozen video. */
    val sound: PcmSource? get() = (base as? Base.Video)?.player?.sound

    fun choose(item: MediaItem) {
        if (closed || item.sameFile(loading)) return
        val shown = shownItem()
        if (!item.sameFile(shown)) {
            // The video before does not start again on its own when the pause ends for this one.
            if (held) play = false
            return ask(item, 0, true)
        }
        // Already on the TV: what was loading is dropped, and it keeps its place.
        if (loading != null) {
            ticket++
            cancelStarting()
            loading = null
            // The video dropped had shown its first picture meanwhile: this item is no longer on the TV.
            if (!item.sameFile(shownItem())) return ask(item, 0, true)
        }
        failure = null
        play()
        publish()
    }

    private fun shownItem(): MediaItem? = when (val b = base) {
        Base.Choosing -> null
        is Base.Photo -> b.item
        is Base.Video -> b.item
        is Base.Frozen -> b.item
    }

    private fun ask(item: MediaItem, atMs: Long, play: Boolean) {
        ticket++
        cancelStarting()
        askedAt = atMs
        askedPlay = play
        loading = item
        failure = null
        stage.load(ticket, item)
        publish()
    }

    /** The photo on the TV read again (the encoder's frame changed size); nothing when something else is on its way. */
    fun refreshPhoto() {
        val b = base as? Base.Photo ?: return
        if (loading == null && !closed) stage.load(ticket, b.item)
    }

    fun photoReady(ticket: Int, photo: P) {
        if (closed || ticket != this.ticket) return
        val item = loading ?: (base as? Base.Photo)?.item ?: return
        if (item.type != MediaType.Photo) return
        val before = (base as? Base.Video)?.player
        base = Base.Photo(item, photo)
        if (!overlay) {
            // The video's last picture stays in the relay, so on the TV, meanwhile.
            if (before != null && stage.takesEncoder(photo)) before.close()
            stage.showPhoto(photo)
        }
        if (loading != null) play = false
        loading = null
        // Closed once the photo took its place.
        before?.close()
        publish()
    }

    fun videoReady(ticket: Int, player: VideoPlayer) {
        val item = loading
        if (closed || ticket != this.ticket || item == null) {
            player.close()
            return
        }
        freeze()
        play = askedPlay
        starting = Starting(item, player)
        publish()
        stage.start(player, askedAt, play && !held)
    }

    /** [player]'s first picture is on the relay (on the TV, unless a card stays over it). */
    fun videoShown(player: VideoPlayer) {
        val s = starting?.takeIf { it.player === player } ?: return
        starting = null
        base = Base.Video(s.item, player)
        loading = null
        if (!overlay) stage.showVideo(player.info)
        publish()
    }

    /** The item of [ticket] cannot be read: the TV keeps what it shows. */
    fun failed(ticket: Int, why: MediaFailure) {
        val item = loading
        if (closed || ticket != this.ticket || item == null) return
        fail(item, why)
    }

    /** [player] gave up, before its first picture or after. */
    fun playerFailed(player: VideoPlayer, why: MediaFailure) {
        if (closed) return
        val b = base
        when {
            starting?.player === player -> {
                val item = starting!!.item
                cancelStarting()
                play = false
                fail(item, why)
            }
            b is Base.Video && b.player === player -> {
                freeze()
                play = false
                failure = MediaOnTv.Failed(b.item, why, ++failures)
                publish()
            }
        }
    }

    private fun fail(item: MediaItem, why: MediaFailure) {
        loading = null
        failure = MediaOnTv.Failed(item, why, ++failures)
        publish()
    }

    /** The player that was starting is dropped. Its first picture may have come all the same: then it is what the TV shows. */
    private fun cancelStarting() {
        val s = starting ?: return
        starting = null
        val at = still(s.player.playback.value)
        // Closed first: whatever picture it still gave is then on the relay, or never comes.
        s.player.close()
        val drawn = !stage.cancelStart()
        if (drawn) {
            base = Base.Frozen(s.item, s.player.info, at)
            if (!overlay) stage.showVideo(s.player.info)
        }
    }

    /** The video on the TV stops for good, its last picture staying. */
    private fun freeze() {
        val b = base as? Base.Video ?: return
        val at = still(b.player.playback.value)
        b.player.close()
        base = Base.Frozen(b.item, b.player.info, at)
    }

    private fun still(p: VideoPlayback): VideoPlayback = now().let { p.copy(playing = false, seeking = false, positionMs = p.position(it), at = it) }

    /** Play or pause; once ended, from the start. */
    fun togglePlay() {
        val p = player
        if (p == null || p.playback.value.ended || !play) return play()
        play = false
        if (!held) p.pause()
        publish()
    }

    /** Plays the video on the TV, if it does not already; once ended, from the start. */
    fun play() {
        if (closed) return
        val b = base
        val p = player
        if (p == null) {
            // Its player is gone (it failed, or another video took its place then failed): opened again.
            if (b is Base.Frozen && loading == null) ask(b.item, if (b.playback.ended) 0 else b.playback.positionMs, true)
            return
        }
        val again = p.playback.value.ended
        if (play && !again) return
        play = true
        if (!held) p.play() else if (again) p.seekTo(0)
        publish()
    }

    fun seekTo(ms: Long) {
        val b = base
        val p = player
        if (p != null) {
            val ended = p.playback.value.ended
            p.seekTo(ms)
            if (ended && play && !held) p.play()
        } else if (b is Base.Frozen) {
            base = Base.Frozen(b.item, b.info, b.playback.copy(positionMs = ms.coerceAtLeast(0), at = now(), ended = false))
            publish()
        }
    }

    /** The cast holds the video still ([on]), or lets it go on as it was. */
    fun setHeld(on: Boolean) {
        if (closed || on == held) return
        held = on
        val p = player
        if (p != null && play && !p.playback.value.ended) if (on) p.pause() else p.play()
        publish()
    }

    /** A card hides what is shown ([on]: the caller draws it), or goes: what is shown comes back. */
    fun setOverlay(on: Boolean) {
        if (overlay == on) return
        overlay = on
        if (!on) redraw()
    }

    /** Shows again what should be (a card went, a new encoder). */
    fun redraw() {
        if (closed || overlay) return
        when (val b = base) {
            Base.Choosing -> stage.showChoosing()
            is Base.Photo -> stage.showPhoto(b.photo)
            is Base.Video -> stage.showVideo(b.player.info)
            is Base.Frozen -> stage.showVideo(b.info)
        }
    }

    /**
     * Stops the running decoder, for the encoder to have its place among the phone's codecs. The video to [reopen] where
     * it was, null when there is none (or another item is on its way in its place).
     */
    fun suspendVideo(): Reopen? {
        val s = starting
        if (s != null) {
            val r = Reopen(s.item, askedAt, play)
            cancelStarting()
            publish()
            return r
        }
        val b = base as? Base.Video ?: return null
        val ended = b.player.playback.value.ended
        freeze()
        publish()
        if (loading != null || ended) return null
        val at = (base as Base.Frozen).playback.positionMs
        return Reopen(b.item, at, play)
    }

    fun reopen(r: Reopen) = ask(r.item, r.atMs, r.play)

    /** Another protocol takes the sound in another form. */
    fun setSoundFormat(rate: Int, channels: Int) { player?.setSoundFormat(rate, channels) }

    /** The state as it is now, after a change in [player]'s playback. */
    fun playbackChanged(player: VideoPlayer) {
        if (!closed && (base as? Base.Video)?.player === player) publish()
    }

    private fun publish() {
        if (closed) return
        val playback = when (val b = base) {
            is Base.Video -> b.player.playback.value
            is Base.Frozen -> b.playback
            else -> null
        }
        val waiting = held && play && base is Base.Video && playback?.ended == false
        stage.publish(MediaOnTv(shownItem(), loading, failure, playback, waiting))
    }

    fun close() {
        if (closed) return
        closed = true
        starting?.player?.close()
        (base as? Base.Video)?.player?.close()
        starting = null
    }
}
