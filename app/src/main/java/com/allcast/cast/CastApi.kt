package com.allcast.cast

import android.content.Context
import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.FrameBus
import com.allcast.capture.VideoFormat
import com.allcast.data.AppSettings
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.stream.HttpLease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

// The seam every protocol plugs into (docs/cast-core.md). A protocol lives in its own package
// (com.allcast.protocol.<name>), implements CastProtocol and CastConnection, and is registered by one line in
// cast/Protocols.kt. Everything else (pages, session, notification, tile, HTTP server, capture) is shared.

/** The outcome of a protocol call: a value, or a typed error. Protocols do not throw across the seam. */
sealed interface CastResult<out T> {
    data class Ok<out T>(val value: T) : CastResult<T>
    data class Err(val error: CastError) : CastResult<Nothing>

    companion object {
        val Done: CastResult<Unit> = Ok(Unit)
    }
}

fun <T> CastResult<T>.valueOrNull(): T? = (this as? CastResult.Ok)?.value
fun <T> CastResult<T>.errorOrNull(): CastError? = (this as? CastResult.Err)?.error
inline fun <T, R> CastResult<T>.map(f: (T) -> R): CastResult<R> = when (this) {
    is CastResult.Ok -> CastResult.Ok(f(value))
    is CastResult.Err -> this
}

/**
 * Why a protocol call failed. [retryable]: a new attempt may work (the controller retries a lost session with these),
 * else it is final. [detail] is for logs only, never shown.
 */
sealed class CastError(val retryable: Boolean, open val detail: String? = null) {
    /** No answer from the device (off, asleep, another network). */
    data class Unreachable(override val detail: String? = null) : CastError(true, detail)
    /** The device said no (busy with another sender, refused the app, closed the door). */
    data class Refused(override val detail: String? = null) : CastError(false, detail)
    /** The user closed the code screen. */
    data object PairingCancelled : CastError(false)
    /** The code was wrong too many times, or pairing failed. */
    data class PairingFailed(override val detail: String? = null) : CastError(false, detail)
    /** The device cannot do what was asked (mirroring on a renderer that only plays files, a volume it does not expose). */
    data class NotSupported(override val detail: String? = null) : CastError(false, detail)
    /** The device cannot play this file (format, codec, size). */
    data class MediaNotSupported(override val detail: String? = null) : CastError(false, detail)
    /** No answer in time. */
    data class Timeout(override val detail: String? = null) : CastError(true, detail)
    /** The connection dropped. */
    data class LinkLost(override val detail: String? = null) : CastError(true, detail)
    /** Android 17's local network access is not granted. */
    data object LocalNetworkDenied : CastError(false)
    /** The phone is not on Wi-Fi (no address to serve from). */
    data object NoWifi : CastError(true)
    /** The screen capture could not start or stopped (consent refused, projection revoked, encoder failure). */
    data class CaptureFailed(override val detail: String? = null) : CastError(false, detail)
    /** Anything else. */
    data class Failed(override val detail: String? = null) : CastError(false, detail)
}

/** What a protocol does for Allcast. */
enum class CastJob {
    /** Mirroring the phone's screen (CastConnection.startMirroring). */
    Mirror,
    /** Playing the phone's photos, videos and music (CastConnection.load). */
    Media,
}

/** The steps « Connexion en cours » shows, in order. */
enum class ConnectStep {
    /** 0 « TV trouvée »: the device answered. */
    Found,
    /** 1 « Connexion sécurisée »: the session is set up (TLS, pairing, the receiver app launched). */
    Secured,
    /** 2 « Envoi de l’image »: the stream is starting. */
    Sending,
}

/** One protocol. Registered in cast/Protocols.kt. */
interface CastProtocol {
    val protocol: Protocol

    /** What this implementation does today. A job left out keeps the app's « not available yet » message for it. */
    val jobs: Set<CastJob>

    /** Whether [endpoint] can take [need] through this protocol; by default what discovery read from the device. */
    fun supports(endpoint: Endpoint, need: Capability): Boolean =
        need in endpoint.capabilities || (need == Capability.Mirror && Capability.MirrorDelayed in endpoint.capabilities)

    /**
     * Opens a connection to [device] through [endpoint] (its endpoint for [protocol]), for [CastContext.job]. Calls
     * [CastContext.progress] as it goes, [CastContext.requestPin] when the device shows a code. Cancellable: the user
     * may leave « Connexion en cours » at any time, and then the coroutine is cancelled.
     */
    suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection>
}

/** What the core gives a protocol while it connects and for the life of the connection. */
interface CastContext {
    /** The application context. */
    val android: Context

    /** Lives as long as the connection: cancelled after [CastConnection.close]. Run the protocol's loops in it. */
    val scope: CoroutineScope

    /** Why the connection is opened. */
    val job: CastJob

    /** The settings now (quality, maximum resolution, sound on the TV). */
    val settings: AppSettings

    /** The phone's Wi-Fi IPv4 address (the one the HTTP server serves on), null off Wi-Fi. */
    val localAddress: String?

    /** Moves « Connexion en cours » to [step]. */
    fun progress(step: ConnectStep)

    /**
     * Shows the code screen and suspends until the user types the 4 digits shown on the TV; null when they leave it.
     * [attempt] is 1 at first, 2+ after a wrong code (the screen says so).
     */
    suspend fun requestPin(attempt: Int): String?

    /**
     * A lease on the local HTTP server (stream/HttpServer.kt): bound to the Wi-Fi IPv4 address, LAN clients only, its
     * own random token in every URL. Close it when done (closing the connection closes it too). Err(NoWifi) off Wi-Fi.
     */
    suspend fun http(): CastResult<HttpLease>

    /**
     * Writes a line about this connection in the technical journal (CastJournal: memory only), for what only the
     * protocol sees: what the receiver reported, what it fetched, how the session ended. Local addresses only, never
     * a URL token. Keep it to changes, not one line per poll: the journal holds 50 lines.
     */
    fun journal(step: CastJournal.Step, outcome: CastJournal.Outcome, detail: String) {}
}

/** Whether the link to the device is up. */
sealed interface LinkState {
    /** Waiting for the other end (the browser mode before a browser opens the page). */
    data object Waiting : LinkState
    data object Connected : LinkState
    /** Dropped; the controller reconnects when [error] is retryable. */
    data class Lost(val error: CastError) : LinkState
    /** Closed by either side for good (the TV's own remote stopped the cast, the receiver app was closed). */
    data object Closed : LinkState
}

/** What the connection can do, once connected. */
data class ConnectionCapabilities(
    val media: Set<MediaType> = emptySet(),
    val mirror: Boolean = false,
    val pause: Boolean = true,
    val seek: Boolean = true,
    val volume: Boolean = false,
    /** Mirroring arrives several seconds late (HLS, MPEG-TS over HTTP). */
    val delayedMirror: Boolean = false,
)

enum class PlaybackState { Idle, Buffering, Playing, Paused, Ended }

/** What the receiver reports about the media it plays. Null fields: not reported. */
data class RemoteStatus(
    val state: PlaybackState = PlaybackState.Idle,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    /** 0..1 */
    val volume: Float? = null,
    val muted: Boolean? = null,
    /** The receiver's error for the current media. */
    val error: CastError? = null,
    /** elapsedRealtime of [positionMs]. */
    val at: Long = 0,
    /** The URL it plays, when it says (to tell our media from someone else's). */
    val url: String? = null,
)

/** A file to play, served by the core on the local HTTP server. */
data class RemoteMedia(
    val url: String,
    val mimeType: String,
    val type: MediaType,
    val title: String,
    val subtitle: String? = null,
    /** A JPEG of it (a video's frame, an album's cover), served the same way; null when there is none. */
    val artworkUrl: String? = null,
    val durationMs: Long? = null,
    val startMs: Long = 0,
    val sizeBytes: Long? = null,
    val autoplay: Boolean = true,
    /** Picture size as shown (rotation applied), null when unknown: DLNA's `res@resolution`. */
    val width: Int? = null,
    val height: Int? = null,
)

/** Figures the protocol measured for a mirroring session (null: not measured). */
data class MirrorLinkStats(
    /** Glass-to-glass or round-trip estimate the protocol measured (RTCP, an echo), in ms. */
    val latencyMs: Int? = null,
)

/** An open connection to one device. Defaults answer NotSupported, so a protocol implements only what it does. */
interface CastConnection {
    val protocol: Protocol
    val capabilities: ConnectionCapabilities
    val link: StateFlow<LinkState>
    val status: StateFlow<RemoteStatus> get() = MutableStateFlow(RemoteStatus())

    /** Browser mode: the « ip:port » to type in the other screen's browser. */
    val viewerAddress: String? get() = null

    suspend fun load(media: RemoteMedia): CastResult<Unit> = CastResult.Err(CastError.NotSupported("load"))
    suspend fun play(): CastResult<Unit> = CastResult.Err(CastError.NotSupported("play"))
    suspend fun pause(): CastResult<Unit> = CastResult.Err(CastError.NotSupported("pause"))
    suspend fun seek(positionMs: Long): CastResult<Unit> = CastResult.Err(CastError.NotSupported("seek"))
    /** Stops the media (the receiver goes idle); the connection stays open. */
    suspend fun stop(): CastResult<Unit> = CastResult.Err(CastError.NotSupported("stop"))
    /** 0..1 */
    suspend fun setVolume(level: Float): CastResult<Unit> = CastResult.Err(CastError.NotSupported("volume"))

    /**
     * Starts mirroring [source]: call [MirrorSource.open] with what the receiver takes, then subscribe to
     * [MirrorSource.bus] (directly, or through a muxer/HLS output of com.allcast.stream). Returns once the first
     * picture is on its way.
     */
    suspend fun startMirroring(source: MirrorSource): CastResult<Unit> = CastResult.Err(CastError.NotSupported("mirror"))

    /** Pauses or resumes sending (the capture is paused by the core; a protocol may also tell the receiver). */
    suspend fun setMirrorPaused(paused: Boolean): CastResult<Unit> = CastResult.Done
    suspend fun stopMirroring() {}
    val mirrorStats: StateFlow<MirrorLinkStats> get() = MutableStateFlow(MirrorLinkStats())

    /** Closes everything (the receiver app is left as the protocol sees fit). Idempotent. */
    suspend fun close()
}

/** How the phone's picture fits the stream. */
enum class Canvas {
    /** A landscape frame, the phone's portrait picture pillar-boxed in it (TVs scale a stream to fill the screen). */
    Landscape,
    /** The phone's own orientation (receivers that adapt to any aspect: the browser). */
    Native,
}

/** What the receiver can take; the capture fits it with the Qualité setting (capture/QualityPolicy.kt). */
data class StreamRequest(
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val maxFps: Int = 60,
    /** bit/s */
    val maxBitrate: Int = 20_000_000,
    /** Key frame every this many seconds (an HLS segment's length; 1-2 s for low latency). */
    val keyFrameIntervalS: Int = 2,
    val canvas: Canvas = Canvas.Landscape,
    /** Audio wanted (always sent when not null, silence when « Son sur la TV » is off). */
    val audio: AudioCodec? = AudioCodec.Aac,
    val audioSampleRate: Int = 48_000,
    val audioChannels: Int = 2,
)

/** What [MirrorSource.open] produced. */
data class StreamFormat(val video: VideoFormat, val audio: AudioFormat?)

/** Live figures of the capture (encoder side). */
data class CaptureStats(
    val width: Int? = null,
    val height: Int? = null,
    /** Frames per second actually encoded over the last second(s). */
    val fps: Int? = null,
    /** Bits per second actually produced. */
    val bitrate: Int? = null,
)

/**
 * The phone's screen, captured and encoded (capture/ScreenCapture.kt); one encode for every consumer. A protocol
 * reads the frames from [bus]: H.264 Annex-B access units (key frames start with SPS and PPS), AAC (raw, no ADTS) or
 * PCM, with CLOCK_MONOTONIC microsecond timestamps.
 */
interface MirrorSource {
    val bus: FrameBus

    /**
     * Configures the encoders for [request] (merged with the Qualité setting) and waits for the first video format.
     * Called again with another request, it restarts the encoder: frames then carry a new generation.
     */
    suspend fun open(request: StreamRequest): CastResult<StreamFormat>

    /** A key frame soon (a receiver lost packets or a new reader joined). */
    fun requestKeyFrame()

    /** Changes the target bitrate on the fly (congestion control), within the request's maximum. */
    fun setBitrate(bitsPerSecond: Int)

    val stats: StateFlow<CaptureStats>
}
