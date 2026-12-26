package com.allcast.protocol.googlecast

import com.allcast.cast.TvInUse
import com.allcast.discovery.CastReceiverStatus
import java.util.Locale

/** Receiver app ids (Open Screen `cast_streaming_app_ids.h`). */
object CastApps {
    /** Google's audio and video mirroring receiver (Cast Streaming), the one Chrome launches. */
    const val MIRRORING = "0F5096E8"

    /**
     * Android's « Cast screen » audio and video receiver (Open Screen `cast_streaming_app_ids.h`). Only asked about,
     * never launched: nothing shows it takes an OFFER from a sender other than Google Play services. Its
     * availability goes in the error detail when [MIRRORING] is missing, for the next hardware report.
     */
    const val ANDROID_MIRRORING = "674A0243"

    /** Google's idle screen (« Backdrop », the photos of a Chromecast with nothing to show). */
    const val BACKDROP = "E8C28D3C"

    /** The receiver apps Allcast launches to mirror the screen, in the order it tries them. */
    val candidates: List<String> = listOf(MIRRORING)

    /** Apps only asked about (never launched) when none of [candidates] is available. */
    val probes: List<String> = listOf(ANDROID_MIRRORING)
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
) {
    /** The receiver's idle screen: nothing a cast would cut off. */
    val idle: Boolean get() = isIdleScreen || appId.equals(CastApps.BACKDROP, ignoreCase = true)
}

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

    /** What somebody may be watching: not the idle screen, nor an app left behind on a TV whose screen is off. */
    val running: List<ReceiverApp> get() = if (isStandBy == true) emptyList() else applications.filter { !it.idle }

    /** What discovery merges into the device's state (discovery/CastTxt.kt). */
    fun toDiscovery(): CastReceiverStatus {
        val running = running.firstOrNull()
        return CastReceiverStatus(standBy = isStandBy, appRunning = running != null, appName = TvInUse.appName(running?.displayName))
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
        // The idle screen's name only: another app's may be what somebody watches.
        append(applications.joinToString(", ") { a ->
            listOfNotNull(a.appId, a.displayName?.take(24)?.takeIf { a.idle }, "idle".takeIf { a.isIdleScreen }).joinToString(" ")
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
