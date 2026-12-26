package com.allcast.cast

import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The technical journal (docs/cast-core.md §7): the last [capacity] steps of the casting core, with the protocol's
 * error and its detail, and what the Wi-Fi Direct scan saw, so that the owner of a TV that does not cast (or is not
 * listed) can copy them to the developer (Réglages, « Journal technique »).
 *
 * In memory only: Allcast is amnesic, the journal is never written anywhere and is gone when the process dies. It
 * leaves the phone only when the user copies it.
 */
class CastJournal(
    private val capacity: Int = 150,
    /** Wall clock, in ms since the epoch (the time shown on each line). */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Where in the cast a line was written. */
    enum class Step {
        /** A cast begins: the device's endpoints, as discovery found them. */
        Begin,
        /** CastProtocol.connect (TLS, pairing, the receiver app). */
        Connect,
        /** CastConnection.startMirroring. */
        StartMirroring,
        /** The screen capture. */
        Capture,
        /** The local HTTP server (a lease, a file served). */
        Serve,
        /** The link of a live connection (lost, closed). */
        Link,
        /** What the receiver reported about what it plays. */
        Status,
        /** The controller moves to the next protocol of the ranking after a failure. */
        Fallback,
        /** The app came back to the foreground during a cast: how long until its first frame was drawn. */
        Resume,
        /**
         * Discovery's Wi-Fi Direct scan (discovery/WifiDirectJournal.kt): a scan asked or failed, each Miracast peer
         * seen, listed or [Outcome.Ignored] and why.
         */
        WifiDirect,
        /**
         * A Miracast page handed off to the system's own tool (ui/miracast/SystemCast.kt): which entry opened, or
         * that none did, and the ones tried before it.
         */
        HandOff,
        /**
         * The picture paused or resumed, and why (PauseReason: the user, a call, the lock screen, the heat), or encoding
         * stopped while the TV is lost.
         */
        Pause,
        /** The phone's heat (THERMAL_STATUS_*) stepped the quality down or back up. */
        Thermal,
        /** The update check, the release notes or an update's download failed (update/AppUpdater.kt): the exception. */
        Update,
        /**
         * The home screen's network check (discovery): connected or not, a VPN, a refused bind, and who answered the
         * mDNS probes. Never the network's name nor any address.
         */
        NetworkCheck,
        /**
         * Discovery of the TVs that take the screen only over Miracast, from their own LAN announcement
         * (discovery/TvPlatforms.kt): each SSDP reply or Fire TV record taken or refused and why, each description
         * read or not, each Wi-Fi Direct peer joined to one by its name or not, and once per run whether this phone
         * has a Miracast sender. Never an address.
         */
        LanTv,
    }

    /** [Ignored]: something discovery saw and left out on purpose (a Wi-Fi Direct peer that is not a screen). */
    enum class Outcome { Started, Ok, Failed, Cancelled, Ended, Ignored }

    data class Entry(
        /** ms since the epoch. */
        val at: Long,
        val device: String,
        val protocol: Protocol?,
        val step: Step,
        val outcome: Outcome,
        /** The CastError's class (« Refused »), null when none. */
        val error: String? = null,
        /** The error's detail, or what the step was about (the endpoints tried). */
        val detail: String? = null,
    ) {
        /** One line, as copied: `14:03:22.418 TV du salon · GoogleCast · Connect · Failed · Refused: …`. */
        fun line(): String = buildString {
            append(time(at)).append(' ').append(device)
            protocol?.let { append(" · ").append(it.name) }
            append(" · ").append(step.name).append(" · ").append(outcome.name)
            if (error != null) append(" · ").append(error)
            if (detail != null) append(if (error != null) ": " else " · ").append(detail)
        }
    }

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())

    /** Newest first. */
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    fun record(
        device: String,
        protocol: Protocol?,
        step: Step,
        outcome: Outcome,
        error: CastError? = null,
        detail: String? = null,
    ) {
        val e = Entry(clock(), device, protocol, step, outcome, error?.code, (detail ?: error?.detail)?.take(MAX_DETAIL))
        _entries.update { (listOf(e) + it).take(capacity) }
    }

    fun clear() { _entries.value = emptyList() }

    /** The whole journal as text, newest first, under [header] (the app's version, the phone). */
    fun text(header: String? = null): String = buildString {
        if (header != null) append(header).append('\n')
        _entries.value.forEach { append(it.line()).append('\n') }
    }.trimEnd()

    /** Test seam: the screenshot tests put the journal in a fixed state. No screen calls it. */
    internal fun seed(entries: List<Entry>) { _entries.value = entries.take(capacity) }

    companion object {
        const val MAX_DETAIL = 400

        fun time(at: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(at))

        /** What a connection attempt is about: the device's endpoints, as discovery found them. */
        fun endpoints(device: Device): String = device.endpoints.joinToString("; ") { it.describe() }

        private fun Endpoint.describe(): String =
            "${protocol.name} $host${if (port > 0) ":$port" else ""} ${capabilities.map { it.name }.sorted()}${if (needsPin) " pin" else ""}"
    }
}

/** The error's name in the journal (written out: R8 may rename the classes). */
val CastError.code: String
    get() = when (this) {
        is CastError.Unreachable -> "Unreachable"
        is CastError.Refused -> "Refused"
        CastError.PairingCancelled -> "PairingCancelled"
        is CastError.PairingFailed -> "PairingFailed"
        is CastError.NotSupported -> "NotSupported"
        is CastError.StreamNotSupported -> "StreamNotSupported"
        is CastError.Timeout -> "Timeout"
        is CastError.LinkLost -> "LinkLost"
        CastError.LocalNetworkDenied -> "LocalNetworkDenied"
        CastError.NoWifi -> "NoWifi"
        is CastError.CaptureFailed -> "CaptureFailed"
        is CastError.Failed -> "Failed"
        is CastError.ReceiverChanged -> "ReceiverChanged"
        is CastError.NotAuthentic -> "NotAuthentic"
        is CastError.NotOnLan -> "NotOnLan"
        is CastError.NotReplaced -> "NotReplaced"
    }
