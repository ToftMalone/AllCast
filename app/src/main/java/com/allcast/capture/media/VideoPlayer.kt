package com.allcast.capture.media

import android.view.Surface
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.VideoPlayback
import kotlinx.coroutines.flow.StateFlow
import java.io.Closeable

/*
 * The seam between MediaCapture (which shows a video on the TV) and the player that decodes one. MediaCapture's rules
 * for its callers are in MediaDeck. The player's:
 * - Its pictures go to the relay's input surface, each rendered when it is due, stamped on System.nanoTime(); its sound
 *   is read on the same clock ([VideoPlayer.sound]). It never plays anything on the phone.
 * - MediaCapture keeps the last picture on the TV by itself (GlRelay.steadyOutput), and asks for the encoder's key
 *   frames: the player renders nothing twice.
 */

/** A video's size as displayed: its rotation, crop and pixel aspect applied. */
internal data class VideoInfo(val width: Int, val height: Int, val durationMs: Long, val hasSound: Boolean)

/** The sound heard from a time on. */
internal fun interface PcmSource {
    /** Fills [out] (interleaved, in the format last asked) with what is heard from [ptsUs] (System.nanoTime() / 1000) on. False: silence. Never blocks. */
    fun read(ptsUs: Long, out: ShortArray): Boolean
}

internal fun interface VideoOpener {
    /** Reads [item]'s tracks and picks its decoders, without starting any (another video may be playing). Blocking: the loader's thread. */
    fun open(item: MediaItem): VideoOpen
}

internal sealed interface VideoOpen {
    class Ready(val player: VideoPlayer) : VideoOpen

    /** [detail]: for the journal; codecs, sizes and error names only, never a title, a path or an exception's message. */
    data class Failed(val why: MediaFailure, val detail: String) : VideoOpen
}

/** One video. Every call comes from MediaCapture's control thread and returns at once, but [close]. */
internal interface VideoPlayer : Closeable {
    val info: VideoInfo

    /** Playing or not, and where: a new value at each change (and now and then while it plays, to stay exact). */
    val playback: StateFlow<VideoPlayback>
    val sound: PcmSource

    /**
     * Starts the decoders on [surface], once, at [atMs] (the tracks positioned there before their first sample is
     * queued: no flush). The first picture is rendered even when not [playing] (a video opened during a pause).
     * [soundRate], [soundChannels]: the format [sound] gives. [onFailure] (why, and a detail as [VideoOpen.Failed]'s)
     * comes once at most, from any thread: also when the file ends without a picture, or when no picture comes for
     * several seconds. The capture then closes the player, and waits for its first picture without any limit of its own. [onNote]: what the
     * journal should tell of it (the decoders, the sound's format), « kind: detail », from any thread.
     */
    fun start(
        surface: Surface,
        atMs: Long,
        playing: Boolean,
        soundRate: Int,
        soundChannels: Int,
        onNote: (String) -> Unit,
        onFailure: (MediaFailure, String) -> Unit,
    )

    /** Another protocol took over and takes the sound in another format. */
    fun setSoundFormat(rate: Int, channels: Int)

    /** Goes on from where it is; once ended, from the start, unless [seekTo] was called since: from there. */
    fun play()

    /** Stops on the picture shown; the clock stops, [sound] gives silence. */
    fun pause()

    /** Shows the picture at [ms], and goes on playing if it was. The last of several calls wins. */
    fun seekTo(ms: Long)

    /** Decoders stopped and the surface let go when it returns (1 s at most). Idempotent. */
    override fun close()
}
