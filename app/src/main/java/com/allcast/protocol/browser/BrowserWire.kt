package com.allcast.protocol.browser

import com.allcast.cast.CastError
import com.allcast.cast.PlaybackState
import com.allcast.cast.RemoteMedia
import com.allcast.model.MediaType

/**
 * What the phone and the page (assets/browser/index.html) say to each other over the WebSocket at `/<token>/ws`.
 *
 * Binary messages go from the phone only: fMP4 for Media Source Extensions, an init segment (`ftyp`+`moov`) right
 * after each [live] message, then `moof`+`mdat` fragments, one per frame.
 *
 * Text messages are JSON objects with a type `t`:
 * - phone → page: `hello`, `wait` (nothing to show yet), `live` (a new fMP4 stream follows: codecs, sequence number,
 *   size), `paused`, `media` (a photo, video or song to show by URL), `cmd` (play, pause, seek, volume), `stop` (the
 *   media is over), `end` (the phone stopped casting), `ping`;
 * - page → phone: `hello` (whether it has MSE / ManagedMediaSource), `pong` (the answer to a ping, with what the
 *   video shows now), `status` (the media element's state), `reset` (the page dropped its MSE pipeline: start again
 *   at a key frame), `error`.
 */
internal object BrowserWire {
    const val VERSION = 1

    // Phone → page.

    fun hello(): String = BrowserJson.obj("t" to "hello", "v" to VERSION)

    fun waiting(): String = BrowserJson.obj("t" to "wait")

    /** A new fMP4 stream follows (its init segment is the next binary message). [seq] numbers the streams. */
    fun live(mime: String, seq: Int, width: Int, height: Int, audio: Boolean): String =
        BrowserJson.obj("t" to "live", "mime" to mime, "seq" to seq, "w" to width, "h" to height, "audio" to audio)

    fun paused(paused: Boolean): String = BrowserJson.obj("t" to "paused", "on" to paused)

    fun media(m: RemoteMedia, startMs: Long, play: Boolean, volume: Float?): String = BrowserJson.obj(
        "t" to "media",
        "kind" to kind(m.type),
        "url" to m.url,
        "mime" to m.mimeType,
        "title" to m.title,
        "subtitle" to m.subtitle,
        "art" to m.artworkUrl,
        "start" to startMs,
        "play" to play,
        "vol" to volume,
    )

    fun play(): String = BrowserJson.obj("t" to "cmd", "op" to "play")
    fun pause(): String = BrowserJson.obj("t" to "cmd", "op" to "pause")
    fun seek(ms: Long): String = BrowserJson.obj("t" to "cmd", "op" to "seek", "ms" to ms)
    fun volume(level: Float): String = BrowserJson.obj("t" to "cmd", "op" to "volume", "level" to level.coerceIn(0f, 1f))
    fun stopMedia(): String = BrowserJson.obj("t" to "stop")
    fun end(): String = BrowserJson.obj("t" to "end")
    fun ping(id: Int): String = BrowserJson.obj("t" to "ping", "id" to id)

    fun kind(t: MediaType): String = when (t) {
        MediaType.Photo -> "photo"
        MediaType.Video -> "video"
        MediaType.Audio -> "audio"
    }

    // Page → phone.

    sealed interface In {
        /** [mse]: the page can play the live stream (MediaSource or ManagedMediaSource). */
        data class Hello(val mse: Boolean) : In

        /**
         * The answer to ping [id]. [seq] is the live stream shown now, [positionS] the video's position in it (seconds
         * from its first frame), [bufferS] what is buffered ahead, [playing] whether the live video is playing.
         */
        data class Pong(val id: Int, val seq: Int?, val positionS: Double?, val bufferS: Double?, val playing: Boolean) : In

        /** The media element's state, for the media at [url]. */
        data class Status(
            val url: String?,
            val state: PlaybackState,
            val positionMs: Long?,
            val durationMs: Long?,
            val volume: Float?,
            val muted: Boolean?,
            val error: CastError?,
        ) : In

        /** The page threw its MSE pipeline away (decode error, a codec change it could not follow). */
        data object Reset : In

        data class Error(val what: String?) : In
    }

    fun parse(text: String): In? {
        val m = BrowserJson.read(text) ?: return null
        return when (m.str("t")) {
            "hello" -> In.Hello(m.bool("mse") == true)
            "pong" -> In.Pong(
                id = m.num("id")?.toInt() ?: return null,
                seq = m.num("seq")?.toInt(),
                positionS = m.num("pos"),
                bufferS = m.num("buf"),
                playing = m.bool("playing") == true,
            )
            "status" -> In.Status(
                url = m.str("url"),
                state = when (m.str("state")) {
                    "playing" -> PlaybackState.Playing
                    "paused" -> PlaybackState.Paused
                    "buffering" -> PlaybackState.Buffering
                    "ended" -> PlaybackState.Ended
                    else -> PlaybackState.Idle
                },
                positionMs = m.num("pos")?.toLong()?.coerceAtLeast(0),
                durationMs = m.num("dur")?.toLong()?.takeIf { it > 0 },
                volume = m.num("vol")?.toFloat()?.coerceIn(0f, 1f),
                muted = m.bool("muted"),
                error = when (m.str("err")) {
                    null -> null
                    // MEDIA_ERR_SRC_NOT_SUPPORTED, MEDIA_ERR_DECODE, an image that does not decode.
                    "unsupported" -> CastError.MediaNotSupported("browser")
                    else -> CastError.Failed("browser: " + m.str("err"))
                },
            )
            "reset" -> In.Reset
            "error" -> In.Error(m.str("what"))
            else -> null
        }
    }
}
