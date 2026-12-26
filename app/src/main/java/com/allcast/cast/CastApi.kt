package com.allcast.cast

import com.allcast.model.SyncApply
import android.content.Context
import com.allcast.capture.AudioCodec
import com.allcast.capture.AudioFormat
import com.allcast.capture.FrameBus
import com.allcast.capture.VideoFormat
import com.allcast.data.AppSettings
import com.allcast.model.Capability
import com.allcast.model.Device
import com.allcast.model.Endpoint
import com.allcast.model.Protocol
import com.allcast.model.VideoCodec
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

inline fun <T, R> CastResult<T>.map(f: (T) -> R): CastResult<R> = when (this) {
    is CastResult.Ok -> CastResult.Ok(f(value))
    is CastResult.Err -> this
}

/**
 * Why a protocol call failed. [retryable]: a new attempt may work (the controller retries a lost session with these),
 * else it is final. [detail] is for logs only, never shown.
 */
sealed class CastError(val retryable: Boolean, open val detail: String? = null) {
    /**
     * What the device said of it, when the user can do something about that: the message then says what
     * ([CastError.message]). Only the words change: what the controller does depends on the error itself.
     */
    open val why: Why? get() = null

    enum class Why {
        /** Another sender has it, or it is still closing the last session. */
        Busy,
        /** It asked, on its screen, whether to accept this phone: nobody answered. */
        Unanswered,
        /** Every code typed was wrong: a new cast shows a new one. */
        WrongCodes,
        /** Too many codes were tried on it: it takes none for a while. */
        TooManyTries,
    }

    /** No answer from the device (off, asleep, another network). */
    data class Unreachable(override val detail: String? = null) : CastError(true, detail)
    /** The device said no (busy with another sender, refused the app, closed the door). */
    data class Refused(override val detail: String? = null, override val why: Why? = null) : CastError(false, detail)
    /** The user closed the code screen. */
    data object PairingCancelled : CastError(false)
    /** The code was wrong too many times, or pairing failed. */
    data class PairingFailed(override val detail: String? = null, override val why: Why? = null) : CastError(false, detail)
    /** The device cannot do what was asked (a receiver app it does not have, a stream it does not take). */
    data class NotSupported(override val detail: String? = null, override val why: Why? = null) : CastError(false, detail)
    /** The device took the screen's stream but cannot play it (it reported an error: format, codec). */
    data class StreamNotSupported(override val detail: String? = null) : CastError(false, detail)
    /** No answer in time. */
    data class Timeout(override val detail: String? = null, override val why: Why? = null) : CastError(true, detail)
    /** The connection dropped. */
    data class LinkLost(override val detail: String? = null) : CastError(true, detail)
    /**
     * Another device answers in the TV's place: its certificate or its pairing key is not the one the TV showed
     * earlier in this cast. Never retried: the user starts a new cast deliberately.
     */
    data class ReceiverChanged(override val detail: String? = null) : CastError(false, detail)
    /**
     * The device answered Google Cast's device authentication wrongly (a chain that leads to no Google Cast root, a bad
     * signature, another nonce): it is not a genuine Google Cast device. Nothing is sent to it, and no other protocol is
     * tried on it (it lied). Only when the check is enforced (protocol/googlecast/DeviceAuth.ENFORCE).
     */
    data class NotAuthentic(override val detail: String? = null) : CastError(false, detail)
    /**
     * The device's address is not on the phone's Wi-Fi (loopback, the phone itself, another network): nothing is sent
     * there, so that nothing leaves the local network.
     */
    data class NotOnLan(override val detail: String? = null) : CastError(false, detail)
    /**
     * The TV is in use, and the user kept what runs on it, or did not answer in time ([unanswered]): no failure, and no
     * other protocol is tried.
     */
    data class NotReplaced(val unanswered: Boolean = false) : CastError(false)
    /** Android 17's local network access is not granted. */
    data object LocalNetworkDenied : CastError(false)
    /** The phone is not on Wi-Fi (no address to serve from). */
    data object NoWifi : CastError(true)
    /** The screen capture could not start or stopped (consent refused, projection revoked, encoder failure). */
    data class CaptureFailed(override val detail: String? = null) : CastError(false, detail)
    /** Anything else. */
    data class Failed(override val detail: String? = null) : CastError(false, detail)
}

/** The steps « Connexion en cours » shows, in order. */
enum class ConnectStep {
    /** 0 « TV trouvée »: the device answered. */
    Found,
    /**
     * 1 « Connexion chiffrée »: the session is set up and encrypted (TLS, HAP pairing, the receiver app launched).
     * Encrypted, not authenticated: a receiver's self-signed certificate proves no identity. A session in clear
     * ([CastContext.cleartext]) has no such step.
     */
    Encrypted,
    /** 2 « Envoi de l’image »: the stream is starting. */
    Sending,
}

/** One protocol, which mirrors the phone's screen. Registered in cast/Protocols.kt. */
interface CastProtocol {
    val protocol: Protocol

    /** Whether [endpoint] can take [need] through this protocol; by default what discovery read from the device. */
    fun supports(endpoint: Endpoint, need: Capability): Boolean =
        need in endpoint.capabilities || (need == Capability.Mirror && Capability.MirrorDelayed in endpoint.capabilities)

    /**
     * Whether mirroring [device] through [endpoint] would be live now (else delayed, as AirPlay's HLS); by default what
     * discovery read. A protocol that learnt this run that the device refuses its live way says delayed (in memory
     * only: Allcast is amnesic).
     */
    fun live(device: Device, endpoint: Endpoint): Boolean = Capability.Mirror in endpoint.capabilities

    /**
     * Opens a connection to [device] through [endpoint] (its endpoint for [protocol]), to mirror the screen. Calls
     * [CastContext.progress] as it goes, [CastContext.requestPin] when the device shows a code. Cancellable: the user
     * may leave « Connexion en cours » at any time, and then the coroutine is cancelled.
     */
    suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection>

    /**
     * Whether the TV at [endpoint] plays something for somebody now, asked through [network] without interrupting it.
     * Cancelled when it takes too long. [TvAnswer.Silent] for a protocol that cannot tell.
     */
    suspend fun inUse(endpoint: Endpoint, network: CastNetwork?): TvAnswer = TvAnswer.Silent

    /** [connect] reads what runs on the TV and calls [CastContext.replacing] before it takes the TV. */
    val asksBeforeTakingOver: Boolean get() = false
}

/** What the core gives a protocol while it connects and for the life of the connection. */
interface CastContext {
    /** The application context. */
    val android: Context

    /** Lives as long as the connection: cancelled after [CastConnection.close]. Run the protocol's loops in it. */
    val scope: CoroutineScope

    /** The settings now (quality, maximum resolution, sound on the TV). */
    val settings: AppSettings

    /**
     * The phone's Wi-Fi IPv4 address (the one the HTTP server serves on), its address on its own hotspot when the device
     * is connected to it; null off Wi-Fi.
     */
    val localAddress: String?

    /**
     * The network the device is on, for every socket that reaches it (TCP, TLS, UDP); null when none is known (tests):
     * plain sockets then. Bound to it, the sockets get there even when Android routes elsewhere by default (a Wi-Fi
     * without internet while mobile data is on), as discovery's sockets do.
     */
    val network: CastNetwork? get() = null

    /** Moves « Connexion en cours » to [step]. */
    fun progress(step: ConnectStep)

    /**
     * The session will not be encrypted (AirPlay 1's plain HTTP): « Connexion en cours » leaves out its
     * « Connexion chiffrée » step ([ConnectStep.Encrypted]). Call it before reporting a step past [ConnectStep.Found].
     */
    fun cleartext() {}

    /**
     * The receiver's identity this connection must find ([CastConnection.peerIdentity]), null when any will do: a
     * reconnection of a cast passes the one its first connection met, so a different device answering at the TV's
     * address (or at the address discovery moved it to) ends in [CastError.ReceiverChanged]. Memory only.
     */
    val expectedPeer: String? get() = null

    /**
     * The device key this connection must prove ([CastConnection.deviceIdentity]), null when none is required: a
     * reconnection after signs that the TV restarted, where [expectedPeer] is no longer required (a TV may make a new
     * TLS certificate at boot), passes the one the cast met before. Memory only.
     */
    val expectedDevice: String? get() = null

    /**
     * This connection reconnects a cast that ran (the link was lost), not a cast the user starts: a receiver that is
     * not the one paired earlier in this run is then refused, never paired anew (AirPlay's code).
     */
    val reconnecting: Boolean get() = false

    /**
     * Shows the code screen and suspends until the user types the 4 digits shown on the TV; null when they leave it.
     * [attempt] is 1 at first, 2+ after a wrong code (the screen says so).
     */
    suspend fun requestPin(attempt: Int): String?

    /**
     * Before the connection takes the TV: what runs on it now for somebody else, null when nothing does. Asks the user
     * when they did not agree to replace it yet, and suspends until they answer (a time limit applies). Null: go on;
     * else the error to end the connection with, nothing sent to the TV.
     */
    suspend fun replacing(app: RunningApp?): CastError? = null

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

/**
 * The Wi-Fi (or Ethernet) network a device is on (Android's Network): sockets bound to it reach the device whatever
 * network is the default one. A socket that cannot be bound stays a plain one (the default network then). Or the phone's
 * own hotspot, the device connected to it: its sockets come already bound to the phone's address there (so bind one to an
 * address of yours only when it is not bound yet), and throw once the hotspot is off.
 */
interface CastNetwork {
    /** A TCP socket on the network, not connected yet. */
    fun tcp(): java.net.Socket

    /** Puts [socket] (not connected yet) on the network. */
    fun bind(socket: java.net.DatagramSocket)

    /**
     * The network's own addresses and their prefix lengths (LinkProperties.linkAddresses): what is on-link. Empty
     * when unknown.
     */
    val linkAddresses: List<Pair<java.net.InetAddress, Int>> get() = emptyList()

    /** The phone's address on it, when it is not the phone's Wi-Fi one (its hotspot's); null otherwise. */
    val localAddress: java.net.InetAddress? get() = null
}

/** Whether the link to the device is up. */
sealed interface LinkState {
    data object Connected : LinkState
    /** Dropped; the controller reconnects when [error] is retryable. */
    data class Lost(val error: CastError) : LinkState
    /** Closed by either side for good (the TV's own remote stopped the cast, the receiver app was closed). */
    data object Closed : LinkState
}

/** What the connection does, once connected. */
data class ConnectionCapabilities(
    /** Mirroring arrives several seconds late (HLS, MPEG-TS over HTTP). */
    val delayedMirror: Boolean = false,
    /**
     * The receiver keeps taking the stream while the cast is paused without a TV card (the encoder's repeats of the last
     * picture, the sound's silence), as AirPlay's do. False: it takes nothing then (Google Cast), so the capture encodes
     * nothing at all while such a pause holds (CaptureHandle.setIdle). With the TV card ([PauseCard]) every receiver
     * first takes the card's pictures and the silence: a real receiver shows a frame only once later frames pushed it
     * through its decoder and its clock (driven by the sound) reached it, so a lone key frame would leave it frozen on
     * the last picture of the screen. False: once the card went for a few seconds (CastController.CARD_SETTLE_MS),
     * the capture encodes nothing more and the receiver keeps the card it shows.
     */
    val framesWhilePaused: Boolean = true,
)

/**
 * The TV card shows while the cast is paused (CaptureHandle.showCard): its pictures, and the sound's silence, keep
 * going to the receiver (for a few seconds, then nothing more, when the receiver takes nothing while paused:
 * ConnectionCapabilities.framesWhilePaused). [keyFrameUs]: the card's key frame time, once encoded; null when it
 * was not seen in time (the card is drawn again and again all the same).
 */
data class PauseCard(val keyFrameUs: Long?)

/** Figures the protocol measured for a mirroring session (null: not measured). */
data class MirrorLinkStats(
    /** Glass-to-glass or round-trip estimate the protocol measured (RTCP, an echo), in ms. */
    val latencyMs: Int? = null,
)

/** An open connection to one device, which mirrors the phone's screen. */
interface CastConnection {
    val protocol: Protocol
    val capabilities: ConnectionCapabilities
    val link: StateFlow<LinkState>

    /**
     * What identifies the receiver this connection reached (the SHA-256 of its TLS certificate, in hex; for AirPlay, of
     * the key it gave when it was paired by code, which every reconnection checks), null when it proves nothing of the
     * kind. Kept for the life of the cast only ([CastContext.expectedPeer]). A cast waits for the phone's Wi-Fi to come
     * back only for a receiver that has one (CastController.comeBack).
     */
    val peerIdentity: String? get() = null

    /**
     * What the receiver proved it is, when it proved it (Google Cast's device authentication: the SHA-256 of its device
     * certificate's public key, in hex); null otherwise. Kept for the life of the cast only ([CastContext.expectedDevice]).
     */
    val deviceIdentity: String? get() = null

    /**
     * Starts mirroring [source]: call [MirrorSource.open] with what the receiver takes, then subscribe to
     * [MirrorSource.bus] (directly, or through a muxer/HLS output of com.allcast.stream). Returns once the first
     * picture is on its way.
     */
    suspend fun startMirroring(source: MirrorSource): CastResult<Unit> = CastResult.Err(CastError.NotSupported("mirror"))

    /**
     * Pauses or resumes sending (the capture is paused by the core; a protocol may also tell the receiver).
     * [card]: the TV card shows instead of the screen; its pictures and the silence go on being sent (a protocol that
     * sends nothing while paused still sends them), and the call may return once the receiver has its key frame (or a
     * short deadline passed). Null: no card, the TV keeps the last picture.
     */
    suspend fun setMirrorPaused(paused: Boolean, card: PauseCard? = null): CastResult<Unit> = CastResult.Done
    suspend fun stopMirroring() {}
    val mirrorStats: StateFlow<MirrorLinkStats> get() = MutableStateFlow(MirrorLinkStats())

    /**
     * The TV's volume while this connection can drive it (the phone's volume keys then move it, [setTvVolume]); null
     * when it cannot (no sound sent, a fixed volume, a protocol that has no volume control).
     */
    val tvVolume: StateFlow<TvVolume?> get() = MutableStateFlow(null)

    /** Sets the TV's volume to [level] (0 to 1, 0 silent); false when the TV did not take it. */
    suspend fun setTvVolume(level: Double): Boolean = false

    /** Reads the TV's volume again when the protocol has to ask for it (its own remote may have changed it). */
    suspend fun refreshTvVolume() {}

    /**
     * « Synchro du son » ([SoundSync]): [offsetMs] moves the sound against the picture. Called before
     * [startMirroring] (the stream starts with it) and whenever the user changes it; says how the running stream took
     * it ([SyncApply.Live] before the stream starts: it will start with it).
     */
    fun setSoundSync(offsetMs: Int): SyncApply = SyncApply.Unsupported

    /** Closes everything (the receiver app is left as the protocol sees fit). Idempotent. */
    suspend fun close()
}

/** How the phone's picture fits the stream. */
enum class Canvas {
    /** A landscape frame, the phone's portrait picture pillar-boxed in it (TVs scale a stream to fill the screen). */
    Landscape,
    /** The phone's own orientation (a receiver that adapts to any aspect). */
    Native,
}

/** What the receiver can take; the capture fits it with the Qualité setting (capture/QualityPolicy.kt). */
data class StreamRequest(
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val maxFps: Int = 60,
    /** bit/s */
    val maxBitrate: Int = 20_000_000,
    /**
     * The most pixels per second the receiver decodes (width × height × fps), null when it does not say: a budget the
     * capture splits between lines and rate as the Qualité setting wants (720p60 or 1080p30 from the same budget).
     */
    val maxPixelsPerSecond: Double? = null,
    /** Key frame every this many seconds (an HLS segment's length; 1-2 s for low latency). */
    val keyFrameIntervalS: Int = 2,
    val canvas: Canvas = Canvas.Landscape,
    /** Audio wanted (always sent when not null, silence when « Son sur la TV » is off). */
    val audio: AudioCodec? = AudioCodec.Aac,
    val audioSampleRate: Int = 48_000,
    val audioChannels: Int = 2,
    /**
     * The video codec the receiver took: H.264 (every receiver), or HEVC when the protocol negotiated it (the phone's
     * hardware HEVC encoder, [MirrorSource.hevcCeiling]). Kept for the whole stream: a quality or heat change restarts
     * the encoder in the same codec, as the receiver expects it.
     */
    val videoCodec: VideoCodec = VideoCodec.H264,
    /**
     * « Auto » adapts its lines and rate to the link on this stream (capture/AutoQuality.kt). False for a path with no
     * feedback where a change costs a discontinuity (AirPlay's HLS stream): « Auto » stays at its fixed 1080p30 there.
     */
    val adaptive: Boolean = true,
    /**
     * What a still photo may take beyond the limits above, null for nothing more: the receiver takes more lines than the
     * quality was offered for ([MirrorSource.photoCeiling]). Only a photo's frames go past them, never a video's nor
     * the screen's.
     */
    val photo: PhotoLimits? = null,
)

/** The most a receiver takes of a still photo ([StreamRequest.photo]), at 30 frames per second; [maxBitrate] in bit/s. */
data class PhotoLimits(val maxWidth: Int, val maxHeight: Int, val maxBitrate: Int)

/**
 * How the link to the receiver fares, as the protocol sees it, once a second ([MirrorSource.reportLinkHealth]): what
 * adaptive « Auto » reads. Null: not measured by this protocol. Counters are cumulative since the stream started.
 */
data class LinkHealth(
    /** Loss over the last receiver report, in 256ths (RTCP's fraction lost). */
    val lossFraction: Int? = null,
    /** Smoothed round trip (ms). */
    val rttMs: Int? = null,
    /** Media sent and not acknowledged yet (ms of pictures). */
    val inFlightMs: Int? = null,
    /** The receiver's playout delay (ms): a picture later than this misses its time on the TV. */
    val playoutDelayMs: Int? = null,
    /** Pictures not sent because the receiver was far behind. */
    val refused: Long = 0,
    /** Times the protocol's queue on the frame bus overflowed and restarted at a key frame. */
    val busResets: Int = 0,
    /** Key frames the receiver asked for (PLI). */
    val pictureLossRequests: Long = 0,
    /** Picture packets sent again, and picture packets sent in all (with the retransmissions). */
    val retransmitted: Long = 0,
    val packetsSent: Long? = null,
    /** Capture to send over the last second (ms): average and most. */
    val sendDelayAvgMs: Int? = null,
    val sendDelayMaxMs: Int? = null,
    /** Time the phone waited on the receiver's connection over the last second (ms): TCP's back-pressure. */
    val writeBlockedMs: Int? = null,
    /** Pictures waiting on the phone for the protocol (ms of media). */
    val queuedMs: Int? = null,
)

/** A frame size and rate: what a receiver allows, what the capture can make, what is sent. */
data class VideoMode(val width: Int, val height: Int, val fps: Int) {
    /** The picture's lines (the short side). */
    val lines: Int get() = minOf(width, height)

    override fun toString() = "${width}×${height}@$fps"
}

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
    /** The codec the encoder makes, null before it runs. */
    val codec: VideoCodec? = null,
)

/**
 * The phone's screen, captured and encoded (capture/ScreenCapture.kt); one encode for every consumer. A protocol
 * reads the frames from [bus]: H.264 Annex-B access units (key frames start with SPS and PPS; HEVC ones, with VPS, SPS
 * and PPS, when the request asked for HEVC), AAC (raw, no ADTS) or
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

    /**
     * Congestion control: the encoder sends [share] (0 to 1) of the running quality's own bitrate, within the request's
     * maximum, at once and after any restart of the encoder (a quality or heat change) until told otherwise.
     */
    fun setBitrateShare(share: Double)

    /**
     * How the link fares now ([LinkHealth]), once a second while the stream runs: adaptive « Auto » climbs or steps down
     * on it. A protocol that measures nothing never calls it.
     */
    fun reportLinkHealth(health: LinkHealth) {}

    /**
     * The largest landscape frame and the highest rate this capture could make for a receiver that took anything,
     * whatever the Qualité setting becomes during the session: the « Résolution maximale » setting, the phone's encoder
     * and its screen (never upscaled past 1080 lines) decide it, and « Max »'s own reach when it is the quality as this is
     * read. What a protocol offers; null: not known (1080p30).
     */
    val ceiling: VideoMode? get() = null

    /**
     * As [ceiling] (« Max » in it on the same terms), for the phone's hardware HEVC encoder: what an HEVC stream could
     * carry, in whichever quality. Null when the
     * phone has no hardware HEVC encoder that Allcast can use (a software one never is), or HEVC failed on it in this
     * run ([HevcMemory]); [hevcNote] says which, for the technical journal.
     */
    val hevcCeiling: VideoMode? get() = null

    /**
     * The larger frame a still photo may get in [codec], beyond [ceiling] (or [hevcCeiling]); null when it gets none (a
     * cast of the screen; an encoder, or a setting, that stops there). Offered on its own, so that what a video or the
     * screen gets stays what [ceiling] says; what the receiver takes of it comes back in [StreamRequest.photo].
     */
    fun photoCeiling(codec: VideoCodec): VideoMode? = null

    /** The phone's HEVC encoder for the journal: its name and what it takes, or why there is none. */
    val hevcNote: String get() = "no HEVC encoder known: H.264 only"

    val stats: StateFlow<CaptureStats>
}
