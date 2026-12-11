package com.allcast.protocol.googlecast

import com.allcast.cast.CastJob
import com.allcast.cast.RemoteMedia
import com.allcast.discovery.CastReceiverStatus
import com.allcast.model.MediaType
import java.util.Locale

/** Receiver app ids (Open Screen `cast_streaming_app_ids.h`, Google's Default Media Receiver). */
object CastApps {
    /** The Default Media Receiver: plays a URL, shows a photo; needs no registration. */
    const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"

    /** Google's audio and video mirroring receiver (Cast Streaming), the one Chrome launches. */
    const val MIRRORING = "0F5096E8"

    /**
     * Android's « Cast screen » audio and video receiver (Open Screen `cast_streaming_app_ids.h`). Only asked about,
     * never launched: nothing shows it takes an OFFER from a sender other than Google Play services. Its
     * availability goes in the error detail when [MIRRORING] is missing, for the next hardware report.
     */
    const val ANDROID_MIRRORING = "674A0243"

    /** The receiver apps Allcast launches for [job], in the order it tries them. */
    fun candidates(job: CastJob): List<String> = when (job) {
        CastJob.Mirror -> listOf(MIRRORING)
        CastJob.Media -> listOf(DEFAULT_MEDIA_RECEIVER)
    }

    /** Apps only asked about (never launched) for [job] when none of [candidates] is available. */
    fun probes(job: CastJob): List<String> = when (job) {
        CastJob.Mirror -> listOf(ANDROID_MIRRORING)
        CastJob.Media -> emptyList()
    }
}

/** What a receiver says about an app (GET_APP_AVAILABILITY, Chromium `GetAppAvailabilityResult`). */
enum class AppAvailability { Available, Unavailable, Unknown }

/** One app a receiver runs, from `RECEIVER_STATUS.status.applications[]`. */
data class ReceiverApp(
    val appId: String,
    val displayName: String?,
    val sessionId: String?,
    val transportId: String?,
    val isIdleScreen: Boolean,
    val namespaces: List<String>,
)

/** `RECEIVER_STATUS.status` (Cast receiver namespace). */
data class ReceiverStatus(
    val applications: List<ReceiverApp>,
    /** null when the receiver does not say (most dongles); true when the display is off (CEC). */
    val isStandBy: Boolean?,
    val isActiveInput: Boolean?,
    val volumeLevel: Double?,
    val muted: Boolean?,
    /** `volume.controlType`: `attenuation`, `master` or `fixed` (a fixed volume cannot be set). */
    val volumeControl: String?,
    /**
     * The keys of `status` Allcast does not read (`userEq`, vendor fields…), for the journal: what a TV says of itself
     * when it turns an app down.
     */
    val otherKeys: List<String> = emptyList(),
) {
    fun app(appId: String): ReceiverApp? = applications.firstOrNull { it.appId.equals(appId, ignoreCase = true) }

    fun session(sessionId: String): ReceiverApp? = applications.firstOrNull { it.sessionId == sessionId }

    /** What discovery merges into the device's state (discovery/CastTxt.kt). */
    fun toDiscovery(): CastReceiverStatus {
        val running = applications.firstOrNull { !it.isIdleScreen }
        return CastReceiverStatus(standBy = isStandBy, appRunning = running != null, appName = running?.displayName)
    }

    /**
     * A short summary of the receiver's own status for the journal, when it turned Allcast's app down:
     * `receiver isStandBy=false isActiveInput=true volume=0.4 attenuation apps=[E8C28D3C Backdrop idle] +userEq`.
     */
    fun summary(): String = buildString {
        append("receiver")
        append(" isStandBy=").append(isStandBy?.toString() ?: "?")
        append(" isActiveInput=").append(isActiveInput?.toString() ?: "?")
        if (volumeLevel != null || volumeControl != null || muted == true) {
            append(" volume=").append(volumeLevel?.let { "%.2f".format(Locale.ROOT, it).trimEnd('0').trimEnd('.') } ?: "?")
            volumeControl?.let { append(' ').append(it) }
            if (muted == true) append(" muted")
        }
        append(" apps=[")
        append(applications.joinToString(", ") { a ->
            listOfNotNull(a.appId, a.displayName?.take(24), "idle".takeIf { a.isIdleScreen }).joinToString(" ")
        })
        append(']')
        if (otherKeys.isNotEmpty()) append(' ').append(otherKeys.take(6).joinToString(" ") { "+$it" })
    }

    companion object {
        private val KNOWN_KEYS = setOf("applications", "volume", "isStandBy", "isActiveInput")

        /** Reads the `status` object of a RECEIVER_STATUS message. */
        fun parse(status: JsonObject): ReceiverStatus {
            val volume = status.obj("volume")
            return ReceiverStatus(
                applications = status.objects("applications").mapNotNull { a ->
                    val id = a.str("appId") ?: return@mapNotNull null
                    ReceiverApp(
                        appId = id,
                        displayName = a.str("displayName"),
                        sessionId = a.str("sessionId"),
                        transportId = a.str("transportId"),
                        isIdleScreen = a.bool("isIdleScreen") == true,
                        namespaces = a.objects("namespaces").mapNotNull { it.str("name") },
                    )
                },
                isStandBy = status.bool("isStandBy"),
                isActiveInput = status.bool("isActiveInput"),
                volumeLevel = volume?.num("level"),
                muted = volume?.bool("muted"),
                volumeControl = volume?.str("controlType"),
                otherKeys = status.keys.filter { it !in KNOWN_KEYS },
            )
        }

        /** The status of a RECEIVER_STATUS message, null for anything else. */
        fun of(inbound: Inbound): ReceiverStatus? =
            if (inbound.type == "RECEIVER_STATUS") inbound.json?.obj("status")?.let(::parse) else null
    }
}

/** One entry of `MEDIA_STATUS.status[]` (Cast media namespace). */
data class MediaStatus(
    val mediaSessionId: Long,
    /** `IDLE`, `PLAYING`, `PAUSED`, `BUFFERING` (CAF may also say `LOADING`). */
    val playerState: String,
    /** With IDLE: `CANCELLED`, `INTERRUPTED`, `FINISHED`, `ERROR`. */
    val idleReason: String?,
    /** Seconds. */
    val currentTime: Double?,
    /** Seconds, from `media.duration` (absent for photos and live streams). */
    val duration: Double?,
    val contentId: String?,
) {
    companion object {
        fun parse(s: JsonObject): MediaStatus? {
            val id = s.long("mediaSessionId") ?: return null
            val media = s.obj("media")
            return MediaStatus(
                mediaSessionId = id,
                playerState = s.str("playerState") ?: "IDLE",
                idleReason = s.str("idleReason"),
                currentTime = s.num("currentTime"),
                duration = media?.num("duration")?.takeIf { it > 0 },
                contentId = media?.str("contentId") ?: media?.str("contentUrl"),
            )
        }

        /** The entries of a MEDIA_STATUS message, null for anything else (an empty list: nothing loaded). */
        fun of(inbound: Inbound): List<MediaStatus>? =
            if (inbound.type == "MEDIA_STATUS") inbound.json?.objects("status")?.mapNotNull(::parse) ?: emptyList() else null
    }
}

/** The media namespace's request messages (https://developers.google.com/cast/docs/media/messages). */
object MediaMessages {
    /** Metadata types of `MediaInformation.metadata.metadataType`. */
    const val GENERIC = 0
    const val MUSIC_TRACK = 3
    const val PHOTO = 4

    /** The LOAD request for [media] (its `requestId` is added by the channel). */
    fun load(media: RemoteMedia): JsonObject {
        val images = media.artworkUrl?.let { listOf(mapOf("url" to it)) }
        val metadata = LinkedHashMap<String, Any?>()
        when (media.type) {
            MediaType.Photo -> {
                metadata["metadataType"] = PHOTO
                metadata["title"] = media.title
            }
            MediaType.Audio -> {
                metadata["metadataType"] = MUSIC_TRACK
                metadata["title"] = media.title
                media.subtitle?.let { metadata["artist"] = it }
                images?.let { metadata["images"] = it }
            }
            MediaType.Video -> {
                metadata["metadataType"] = GENERIC
                metadata["title"] = media.title
                media.subtitle?.let { metadata["subtitle"] = it }
                images?.let { metadata["images"] = it }
            }
        }
        val info = LinkedHashMap<String, Any?>()
        info["contentId"] = media.url
        info["contentUrl"] = media.url
        info["streamType"] = "BUFFERED"
        info["contentType"] = media.mimeType
        info["metadata"] = metadata
        media.durationMs?.takeIf { it > 0 && media.type != MediaType.Photo }?.let { info["duration"] = it / 1000.0 }
        return linkedMapOf(
            "type" to "LOAD",
            "media" to info,
            "autoplay" to media.autoplay,
            "currentTime" to media.startMs.coerceAtLeast(0) / 1000.0,
        )
    }

    /**
     * Why the Default Media Receiver cannot play [mimeType], or null when it may (the receiver has the last word: a
     * LOAD it cannot play fails). From https://developers.google.com/cast/docs/media: the containers MP2T, MP3, MP4,
     * OGG, WAV, WebM, and the images APNG, BMP, GIF, JPEG, PNG, WebP. These are the types it certainly cannot read.
     */
    fun unsupportedReason(mimeType: String): String? {
        val t = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when {
            t in setOf("image/heic", "image/heif", "image/heic-sequence", "image/heif-sequence", "image/avif") ->
                "$t is not an image format Cast receivers show (APNG, BMP, GIF, JPEG, PNG, WebP)"
            t.startsWith("image/x-") && t != "image/x-ms-bmp" ->
                "$t (camera raw) is not an image format Cast receivers show"
            t in setOf("video/x-msvideo", "video/avi", "video/x-ms-wmv", "video/x-ms-asf", "video/x-flv", "video/3gpp", "video/3gpp2") ->
                "$t is not a container Cast receivers play (MP4, WebM, MPEG-TS)"
            t in setOf("audio/x-ms-wma", "audio/amr", "audio/amr-wb", "audio/3gpp", "audio/3gpp2", "audio/midi", "audio/x-midi", "audio/sp-midi") ->
                "$t is not an audio format Cast receivers play (MP3, AAC, Ogg, WAV, WebM)"
            else -> null
        }
    }
}
