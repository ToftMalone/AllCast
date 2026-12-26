package com.allcast.protocol.airplay

import com.allcast.cast.CastError
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import kotlin.math.roundToLong

/** Where a receiver's player is with the item it plays (the screen's HLS stream). */
enum class PlaybackState { Idle, Buffering, Playing, Paused, Ended }

/** What a receiver reported about the item it plays: what proves the delayed screen plays (PlaybackProof). */
data class PlaybackReport(
    val state: PlaybackState,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val error: CastError? = null,
    /** The receiver stopped the item itself (its remote's Stop, another sender), not at its end. */
    val stoppedByReceiver: Boolean = false,
)

/** Reads the receivers' playback reports: `/playback-info` plists and play-queue messages. */
object PlaybackParser {
    /** Seconds from a number or a CMTime dictionary (`value`/`timescale`, valid when bit 0 of `flags` is set). */
    fun seconds(v: Any?): Double? = when (v) {
        is Number -> v.toDouble().takeIf { it.isFinite() && it >= 0 }
        is Map<*, *> -> {
            val value = (v["value"] as? Number)?.toDouble()
            val scale = (v["timescale"] as? Number)?.toDouble()
            val flags = (v["flags"] as? Number)?.toLong()
            if (value == null || scale == null || scale <= 0 || (flags != null && flags and 1L == 0L)) null
            else (value / scale).takeIf { it.isFinite() && it >= 0 }
        }
        else -> null
    }

    private fun ms(seconds: Double?): Long? = seconds?.let { (it * 1000).roundToLong() }

    /**
     * `GET /playback-info` (AirPlay 1 and `/play` sessions; openairplay `video/http_requests.md`): `duration`,
     * `position`, `rate`, `readyToPlay`, `playbackBufferEmpty`, `playbackLikelyToKeepUp`, or an `error` dict.
     * [started]: the item has already reported a duration (an info without one then means it ended, as pyatv reads it).
     */
    fun playbackInfo(info: Map<String, Any?>, started: Boolean): PlaybackReport {
        (info["error"] as? Map<*, *>)?.let { e ->
            val code = (e["code"] as? Number)?.toLong()
            val domain = e["domain"]?.toString()
            return PlaybackReport(PlaybackState.Idle, error = CastError.StreamNotSupported("playback-info error $code $domain"))
        }
        val duration = seconds(info["duration"])?.takeIf { it > 0 }
        val position = seconds(info["position"])
        val rate = (info["rate"] as? Number)?.toDouble() ?: 0.0
        val ready = info["readyToPlay"] as? Boolean
        val bufferEmpty = info["playbackBufferEmpty"] as? Boolean ?: false
        val keepUp = info["playbackLikelyToKeepUp"] as? Boolean ?: true
        if (duration == null && ready != true) {
            return PlaybackReport(if (started) PlaybackState.Ended else PlaybackState.Buffering)
        }
        val state = when {
            rate > 0 && bufferEmpty && !keepUp -> PlaybackState.Buffering
            rate > 0 -> PlaybackState.Playing
            ready == false -> PlaybackState.Buffering
            else -> PlaybackState.Paused
        }
        return PlaybackReport(state, ms(position), ms(duration))
    }

    /** A play-queue message the receiver sent (`params.data` of a `POST /command`), decoded. */
    sealed interface QueueMessage {
        /** `playbackState`, or a `playbackInfo` response. */
        data class Report(val report: PlaybackReport) : QueueMessage
        /** A response to our request number [messageId]. */
        data class Response(val messageId: Long, val report: PlaybackReport?) : QueueMessage
        data object Other : QueueMessage
    }

    /** The command inside an event-channel request body: `{params: {data: <bplist>}}`, or the plist itself. */
    @Suppress("UNCHECKED_CAST")
    fun command(body: ByteArray): Map<String, Any?>? {
        val outer = Plist.decodeOrNull(body) as? Map<String, Any?> ?: return null
        val data = (outer["params"] as? Map<String, Any?>)?.get("data")
        return when (data) {
            is ByteArray -> Plist.decodeOrNull(data) as? Map<String, Any?>
            is Map<*, *> -> data as Map<String, Any?>
            else -> outer.takeIf { it["type"] != null }
        }
    }

    /**
     * Interprets a play-queue message (pyatv PR #2941/#2846, dart_cast): `playbackState` with a `name` and `params`
     * (position, duration, a `playbackState` string), `notification` `itemPlayedToEnd` / `itemFailedToPlayToEnd`, and
     * `kind: response` answers to `playbackInfo` requests (`rate`, `playbackState`, `position`, `duration`, maybe
     * under `info`).
     */
    @Suppress("UNCHECKED_CAST")
    fun queueMessage(m: Map<String, Any?>): QueueMessage {
        val type = m["type"]?.toString()
        val name = m["name"]?.toString()
        if (m["kind"] == "response") {
            val id = (m["messageID"] as? Number)?.toLong() ?: return QueueMessage.Other
            val info = (m["info"] as? Map<String, Any?>) ?: (m["params"] as? Map<String, Any?>) ?: m
            return QueueMessage.Response(id, infoReport(info, null))
        }
        return when (type) {
            "notification" -> when (name) {
                "itemPlayedToEnd" -> QueueMessage.Report(PlaybackReport(PlaybackState.Ended))
                "itemFailedToPlayToEnd" -> QueueMessage.Report(
                    PlaybackReport(PlaybackState.Idle, error = CastError.StreamNotSupported("itemFailedToPlayToEnd ${m["params"]}")),
                )
                else -> QueueMessage.Other
            }
            "playbackState" -> {
                val params = m["params"] as? Map<String, Any?> ?: emptyMap()
                val r = infoReport(params, name) ?: return QueueMessage.Other
                QueueMessage.Report(
                    if (r.state == PlaybackState.Idle && m["reason"]?.toString() == "ended") r.copy(state = PlaybackState.Ended) else r,
                )
            }
            else -> QueueMessage.Other
        }
    }

    private fun infoReport(info: Map<String, Any?>, name: String?): PlaybackReport? {
        val stateName = (info["playbackState"] ?: info["state"] ?: name)?.toString()
        val rate = (info["rate"] as? Number)?.toDouble()
        val state = when (stateName) {
            "playing" -> PlaybackState.Playing
            "paused" -> PlaybackState.Paused
            "loading", "readyToPlay", "buffering", "waiting", "waitingToPlay" -> PlaybackState.Buffering
            "stopped" -> PlaybackState.Idle
            "ended", "finished" -> PlaybackState.Ended
            null -> when {
                rate == null -> return null
                rate > 0 -> PlaybackState.Playing
                else -> PlaybackState.Paused
            }
            else -> return null
        }
        return PlaybackReport(
            state = state,
            positionMs = ms(seconds(info["position"] ?: info["currentTime"] ?: info["elapsedTime"])),
            durationMs = ms(seconds(info["duration"])?.takeIf { it > 0 }),
            stoppedByReceiver = state == PlaybackState.Idle,
        )
    }
}

/** What a receiver's answer means for Allcast (docs/research/airplay.md, OwnTone and pyatv's handling). */
object AirPlayErrors {
    fun forStatus(status: Int, what: String): CastError = when (status) {
        // 470 "Connection Authorization Required", 401/403: pairing needed or refused.
        401, 403, 470 -> CastError.PairingFailed("$what: $status")
        404, 405, 501 -> CastError.NotSupported("$what: $status")
        415 -> CastError.StreamNotSupported("$what: $status")
        // 453 "Not Enough Bandwidth": the receiver is busy with another sender; 503 likewise.
        453, 503 -> CastError.Refused("$what: $status", CastError.Why.Busy)
        408, 504 -> CastError.Timeout("$what: $status")
        else -> CastError.Failed("$what: $status")
    }

    fun forIo(e: Throwable, what: String): CastError = when (e) {
        is SocketTimeoutException -> CastError.Timeout("$what: ${e.message}")
        is ConnectException, is NoRouteToHostException, is UnknownHostException -> CastError.Unreachable("$what: ${e.message}")
        is EOFException -> CastError.LinkLost("$what: closed")
        is IOException -> CastError.LinkLost("$what: ${e.message}")
        else -> CastError.Failed("$what: $e")
    }

    fun forPairing(e: PairingException): CastError = when (e) {
        is PairingException.WrongPin -> CastError.PairingFailed("wrong PIN")
        is PairingException.Refused -> CastError.PairingFailed(
            "refused ${e.code}",
            when (e.code) {
                Tlv8.ERROR_BACK_OFF, Tlv8.ERROR_MAX_TRIES -> CastError.Why.TooManyTries
                Tlv8.ERROR_BUSY -> CastError.Why.Busy
                else -> null
            },
        )
        is PairingException.NotPaired -> CastError.PairingFailed(e.message)
        is PairingException.IdentityChanged -> CastError.ReceiverChanged(e.message)
        is PairingException.Protocol -> CastError.PairingFailed(e.message)
        is PairingException.Status -> forStatus(e.status, "pairing")
    }
}

/**
 * `unhandledURLRequest`: the receiver asks the sender to fetch a URL for it and send the bytes back (Apple's FCUP,
 * « fetch content using the player's sender »; CoreMedia's `kFigEndpointPlaybackSessionAction_UnhandledURLResponse`).
 * iOS apps use it for URLs only the phone can open (YouTube's `mlhls://localhost/master.m3u8`); UxPlay implements
 * the receiver side (`lib/fcup_request.h`: `{type: unhandledURLRequest, request: {FCUP_Response_URL,
 * FCUP_Response_RequestID, FCUP_Response_Headers…}}`, answered with an `unhandledURLResponse` carrying
 * `FCUP_Response_Data`). A receiver that sends it for Allcast's plain `http://` playlist will not fetch that playlist
 * itself: Allcast does not relay the stream through the control connection, it goes on with `POST /play` instead.
 * The Philips 55OLED760 answered the play queue's item with a message whose type the journal shows as
 * `unhandledURL` (the whole type, not a cut name) and fetched nothing; its layout is not known yet, so any type
 * starting with `unhandledURL` counts, and one without `FCUP_Response_URL` is journalled with its key names.
 */
object UnhandledUrl {
    fun isRequest(m: Map<String, Any?>): Boolean = m["type"]?.toString()?.startsWith("unhandledURL") == true &&
        m["type"]?.toString() != "unhandledURLResponse"

    private fun request(m: Map<String, Any?>): Map<*, *>? =
        m["request"] as? Map<*, *> ?: (m["params"] as? Map<*, *>)?.get("request") as? Map<*, *>

    /** The URL the receiver asks for (`FCUP_Response_URL`), or null when the message carries none. */
    fun url(m: Map<String, Any?>): String? = request(m)?.get("FCUP_Response_URL")?.toString()

    /**
     * What tells one request from another, so that a request sent again is not taken for a new one: its
     * `FCUP_Response_RequestID`, or else the whole message; as a SHA-256 (hex), so that a session keeps 64 hex
     * characters per request whatever its size (a message may be megabytes).
     */
    fun key(m: Map<String, Any?>): String {
        val d = MessageDigest.getInstance("SHA-256")
        val id = request(m)?.get("FCUP_Response_RequestID")
        if (id != null) {
            d.update("id ".toByteArray())
            digest(d, id)
        } else {
            d.update("message ".toByteArray())
            digest(d, m)
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    /** A canonical form of [v] (maps by sorted key) fed to [d] piece by piece, never built whole. */
    private fun digest(d: MessageDigest, v: Any?) {
        fun text(s: String) = d.update(s.toByteArray(Charsets.UTF_8))
        when (v) {
            is Map<*, *> -> {
                text("{")
                v.entries.sortedBy { it.key.toString() }.forEach { (k, x) -> digest(d, k.toString()); text("="); digest(d, x); text(",") }
                text("}")
            }
            is List<*> -> { text("["); v.forEach { digest(d, it); text(",") }; text("]") }
            is ByteArray -> { text("b${v.size}:"); d.update(v) }
            else -> { val s = v.toString(); text("s${s.length}:"); text(s) }
        }
    }

    /**
     * What the receiver asked for, for the journal: the last path segment of `FCUP_Response_URL` and whether it is
     * Allcast's own [ours] URL (host and port), never the full URL (its path holds the lease's token). With no URL,
     * the message's key names (never their values), so that the journal shows how the receiver lays it out.
     */
    fun describe(m: Map<String, Any?>, ours: String?): String {
        val url = url(m) ?: return "no URL (keys: ${keyNames(m)})"
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return "an unreadable URL"
        val name = uri.path?.substringAfterLast('/')?.takeIf { it.isNotEmpty() } ?: "/"
        val own = ours?.let { o -> runCatching { java.net.URI(o) }.getOrNull()?.let { it.host == uri.host && it.port == uri.port } } == true
        return "${uri.scheme}:…/$name" + if (own) " (Allcast's)" else ""
    }

    /** The key names of [m], a nested dictionary's in braces: `params{request{…}}, type`. */
    private fun keyNames(m: Map<*, *>, depth: Int = 0): String = m.entries.sortedBy { it.key.toString() }.joinToString(", ") { (k, v) ->
        if (v is Map<*, *> && depth < 2) "$k{${keyNames(v, depth + 1)}}" else k.toString()
    }
}
