# Casting core

The shared part of casting that every protocol plugs into: the protocol seam, the controller that runs sessions,
the local HTTP server, the captures and their muxers, the session UX (notification, Quick Settings tile). Allcast
sends one live picture, encoded on the phone, through the protocol's mirroring: the phone's screen (whole, or one app),
or the photos and videos chosen in Allcast (`ScreenSource.Media`, §6). No file is ever handed to the TV to play. A
protocol does not know which of the two it carries. It lives in its own package and touches only that package plus
**one line** of `cast/Protocols.kt`.

```
app/src/main/java/com/allcast/
├─ cast/       CastApi.kt (the seam), CastRegistry.kt, Protocols.kt (registration), CastController.kt,
│              CastHost.kt + AndroidCastHost.kt (the controller's Android side), CastJournal.kt (technical log)
├─ stream/     HTTP server (Http.kt, HttpServer.kt, Resources.kt, LocalServer.kt),
│              Bitstream.kt (H.264/AAC), TsMuxer.kt, Hls.kt
├─ capture/    FrameBus.kt, ScreenCapture.kt, GlRelay.kt, VideoShrink.kt, VideoEncoder.kt, AudioCapture.kt, QualityPolicy.kt,
│              BlackFrameDetector.kt, PhoneSilencer.kt, MirrorService.kt, ProjectionConsent.kt, RunningCapture.kt
│              (what the service runs), SoundOutput.kt, CardKeyWait.kt (shared by both captures)
│  └─ media/   MediaCapture.kt, MediaDeck.kt (what shows, and when), PhotoLoader.kt, PhotoShrink.kt, StillSizes.kt, MediaSound.kt,
│              PhotoFraming.kt (when a photo may have a larger frame), PhotosAhead.kt (the photos read in advance),
│              PhotoViewing.kt, PhotoDetailLoader.kt, ../PhotoLayer.kt (a photo zoomed in, drawn on, pointed at),
│              VideoPlayer.kt (the seam of the videos' player), CodecVideo.kt (that player: the files, MediaCodec),
│              PlayerState.kt, MediaClock.kt, VideoLoop.kt, SoundLoop.kt, PcmConverter.kt, PcmQueue.kt,
│              VideoFormats.kt (its rules, without Android)
├─ session/    CastNotifications.kt, CastTileService.kt
└─ protocol/   googlecast/, airplay/   (one package per protocol, not part of the core)
```

## 1. Rules every protocol follows

- The user picks a device first. `CastRegistry.mirrorOptions(device)` lists the registered protocols that can mirror
  it, best first: the fixed ranking of `model/Device.kt` (`Device.Ranking.Mirror`), every live one before any
  delayed one, where « live » is `CastProtocol.live(device, endpoint)` (by default discovery's `Capability.Mirror`;
  AirPlay says delayed for a receiver that refused its live screen earlier in this run, `LiveScreenMemory`). The first
  is recommended and preselected on the TV's page, which also offers the others (and Miracast, through the
  phone's own cast panel); the user may pick another one. The pick lives in `MainViewModel` for the selected device
  only, forgotten on any other selection (amnesic). `CastController.startMirroring(device, source, preferred)` tries
  the picked protocol first and journals it (`Begin · Started`, « preferred by the user (recommended: …) »); a
  protocol never shows a choice itself. When the protocol tried fails to connect, the controller tries the device's
  next one in the same ranking (§3, « Fallback »). So return the error that says what happened (`Refused` for a refusal, not `Failed`) and put the
  device's own words in `detail`: the technical log shows it (§7).
- Nothing leaves the local network except what the protocol itself requires. The HTTP server only answers LAN
  clients. Allcast has no analytics and no Google Play services.
- Every socket of a connection goes through `CastContext.network` (`CastNetwork.tcp()` for a TCP socket not yet
  connected, `bind(datagramSocket)` for UDP): the Wi-Fi or Ethernet network whose subnet holds the TV
  (`AndroidCastNetwork`), so a phone whose default network is mobile data (a Wi-Fi without internet) still reaches
  the TV. The journal's `Connect · Started` line names it.
- **The phone's own hotspot** (« partage de connexion ») has no `Network` to bind a socket to. For a TV on its prefix,
  `CastContext.network` is a `HotspotCastNetwork`: its sockets are bound to the phone's address on the hotspot, so they
  leave through it, and fail once it is off rather than leave by mobile data. A protocol does nothing for it: it takes
  its sockets from `network`, the phone's address from `localAddress`, and never binds a socket that is bound already
  (`if (!socket.isBound)`). `Hotspot.find(context)` (`discovery/Hotspot.kt`) finds the hotspot at any time, and
  `HotspotWatch` follows it: `link` is its interface, address and prefix, null while it is off. It is looked for only
  when no Wi-Fi or Ethernet network's subnet holds the TV, so a TV on the Wi-Fi is reached exactly as without it. A VPN
  that takes all of Allcast's traffic takes the hotspot's too: discovery then says that the VPN is in the way.
- Allcast remembers no device. A protocol keeps nothing between sessions except what its pairing strictly needs, and
  only with the user's knowledge. (No such storage exists yet. If AirPlay pairing needs it, document it here first.)
- Errors are typed values (`CastResult.Err(CastError…)`): nothing is thrown across the seam. The controller catches a
  stray exception from `connect()` as `CastError.Failed`.
- Never simulate: a capability a protocol does not have stays `NotSupported` (the defaults of `CastConnection`), and
  a figure it did not measure stays null (the session page shows « — »).

## 2. Registration: the single line

File: `app/src/main/java/com/allcast/cast/Protocols.kt`. It has one `null` slot per protocol, each on its own line
under a comment naming the package:

```kotlin
object Protocols {
    fun registry(): CastRegistry = CastRegistry(
        listOfNotNull<CastProtocol>(
            // Google Cast (com.allcast.protocol.googlecast)
            com.allcast.protocol.googlecast.GoogleCastProtocol(),
            // AirPlay (com.allcast.protocol.airplay)
            com.allcast.protocol.airplay.AirPlayProtocol(),
        ),
    )
}
```

To register, replace your own `null` with your protocol's instance, and change nothing else in the file. Each
protocol has its own line, so protocols can land in parallel without merge conflicts. A slot left `null` keeps the
app's honest message (« Cet appareil ne peut pas recevoir l’image du téléphone »). The TV's page shows it when
`CastController.startMirroring` returns false. Both protocols are registered now; the message remains for a device
none of them can serve (tested with an empty registry, `NoProtocolApp`). A mirroring stream a TV takes but cannot
play (`StreamNotSupported`) says « La TV n’arrive pas à lire l’image », and which quality to choose.

## 3. The seam (`cast/CastApi.kt`)

```kotlin
sealed interface CastResult<out T> {
    data class Ok<out T>(val value: T) : CastResult<T>
    data class Err(val error: CastError) : CastResult<Nothing>
    companion object { val Done: CastResult<Unit> }
}

sealed class CastError(val retryable: Boolean, open val detail: String?) {
    open val why: Why?         // Busy, Unanswered, WrongCodes, TooManyTries: what the user can do something about
    Unreachable(detail)        // retryable: no answer (off, asleep, other network)
    Refused(detail, why)       // busy with another sender, refused the app
    PairingCancelled           // the user left the code screen (no message is shown)
    PairingFailed(detail, why)
    NotSupported(detail, why)  // the device cannot do this
    StreamNotSupported(detail) // the device took the screen's stream but cannot play it
    Timeout(detail, why)       // retryable
    LinkLost(detail)           // retryable: the connection dropped
    LocalNetworkDenied         // Android 17 local network access not granted
    NoWifi                     // retryable: no Wi-Fi address to serve from
    CaptureFailed(detail)      // consent refused, projection revoked, encoder failure
    NotReplaced(unanswered)    // the TV is in use and the user kept what runs, or did not answer: no fallback
    Failed(detail)
}

enum class ConnectStep { Found, Encrypted, Sending }   // « TV trouvée », « Connexion chiffrée », « Envoi de l’image »

interface CastProtocol {
    val protocol: Protocol
    fun supports(endpoint: Endpoint, need: Capability): Boolean   // default: discovery's capabilities
    suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection>
    suspend fun inUse(endpoint: Endpoint, network: CastNetwork?): TvAnswer   // Free, Runs(app), Silent (the default)
    val asksBeforeTakingOver: Boolean   // connect() calls context.replacing before it takes the TV (Google Cast)
}

interface CastContext {
    val android: Context
    val scope: CoroutineScope          // lives as long as the connection; cancelled after close()
    val settings: AppSettings          // quality, max resolution, sound on the TV (read at connect time)
    val localAddress: String?          // the phone's Wi-Fi IPv4 (its address on its own hotspot for a TV there)
    val network: CastNetwork?          // the Wi-Fi that reaches the TV: bind every socket to it (null: leave them)
    fun progress(step: ConnectStep)    // moves « Connexion en cours »
    suspend fun requestPin(attempt: Int): String?   // shows the code screen; 4 digits, or null if the user left
    suspend fun replacing(app: RunningApp?): CastError?   // somebody's app runs: null to go on, else end with this error
    suspend fun http(): CastResult<HttpLease>       // a lease on the shared server (closed with the connection)
}

sealed interface LinkState { Connected; Lost(error: CastError); Closed }

data class ConnectionCapabilities(
    val delayedMirror: Boolean = false,   // the screen reaches the TV late (AirPlay's HLS stream)
    val framesWhilePaused: Boolean = true, // false: the receiver takes nothing while paused (Google Cast)
)

data class MirrorLinkStats(val latencyMs: Int? = null)   // only what the protocol measured

interface CastConnection {
    val protocol: Protocol
    val capabilities: ConnectionCapabilities
    val link: StateFlow<LinkState>
    suspend fun startMirroring(source: MirrorSource): CastResult<Unit>
    suspend fun setMirrorPaused(paused: Boolean): CastResult<Unit>   // default Done (the capture pauses itself)
    suspend fun stopMirroring()
    val mirrorStats: StateFlow<MirrorLinkStats>
    suspend fun close()                                   // idempotent
}
// Every member except protocol, capabilities, link and close() has a default (NotSupported, Done or nothing).

enum class Canvas { Landscape, Native }

data class StreamRequest(
    val maxWidth: Int = 1920, val maxHeight: Int = 1080, val maxFps: Int = 60,
    val maxBitrate: Int = 20_000_000, val keyFrameIntervalS: Int = 2, val canvas: Canvas = Canvas.Landscape,
    val audio: AudioCodec? = AudioCodec.Aac, val audioSampleRate: Int = 48_000, val audioChannels: Int = 2,
    val videoCodec: VideoCodec = VideoCodec.H264,   // or Hevc, when the protocol negotiated it
    val adaptive: Boolean = true,                   // false: « Auto » does not follow the link (AirPlay's HLS stream)
    val photo: PhotoLimits? = null,                 // what a still photo alone may take beyond the limits above
)
data class PhotoLimits(val maxWidth: Int, val maxHeight: Int, val maxBitrate: Int)
data class StreamFormat(val video: VideoFormat, val audio: AudioFormat?)
data class CaptureStats(val width: Int?, val height: Int?, val fps: Int?, val bitrate: Int?)

interface MirrorSource {
    val bus: FrameBus
    suspend fun open(request: StreamRequest): CastResult<StreamFormat>
    fun requestKeyFrame()
    fun setBitrateShare(share: Double)   // of what the quality sends, 1.0 at most
    fun photoCeiling(codec: VideoCodec): VideoMode?   // a photo's larger frame, offered apart from the stream's own
    val stats: StateFlow<CaptureStats>
}
```

### What the controller does with a connection

- **Mirroring** (`CastController.startMirroring(device, source)`):
  1. Starts `MirrorService` as a `connectedDevice` service, then asks for the capture consent: `requests` emits
     `Request.Consent`, `MainActivity` shows RECORD_AUDIO (only when « Son sur la TV » is on) and the system dialog,
     then calls `onConsent(grant)`.
  2. « Connexion en cours » opens at step 0. The capture starts (`MirrorService` → `ScreenCapture`).
  3. `protocol.connect(device, endpoint, ctx)` runs. Call `ctx.progress(Encrypted)` when the
     session is set up (TLS, pairing, the receiver app launched). Call `ctx.requestPin(n)` if the TV shows a code.
  4. The controller moves to step 2 and calls `connection.startMirroring(source)`. It should return once the first
     picture is on its way. Then the session is `Live` and the session page opens.
  5. While live, the controller follows `link`. On `Lost(e)` with `e.retryable`, it retries with a backoff of 1, 2, 4,
     8 and 15 s (`ScreenSession.retry`, « Reconnexion… »). Each retry closes the old connection, calls
     `connect()` again (no progress shown) and `startMirroring()` again with the **same** capture. `Closed` ends the
     session (« La TV a arrêté la diffusion »). « Se reconnecter » on the lost page restarts the retries.
     While a cast is lost, and only then, the controller follows `CastHost.phoneOnLan` (`cast/PhoneLan.kt`: a
     NetworkCallback on Wi-Fi and Ethernet, registered at the loss, unregistered as soon as the cast is back, over or
     given up). The host says at once whether the phone is on its network, then each departure and return; a host that
     cannot tell says nothing, and the five attempts are all there is.
     - The phone's own network gone (`comeBack`): the attempts stop, the old connection is closed and the cast waits
       (`ScreenSession.awaitsWifi`, « En attente du Wi-Fi… »). When the phone is back on it, the attempts start again,
       the first one at once, then one every 30 s (`RETURN_RETRY_MS`): after the box restarted, a TV is often slower
       than the phone. The same checks as any reconnection, and stricter on one point: a Google Cast TV that proved no
       device key must show the certificate met before, however long the loss, since the network may be another one.
     - Everything stops 10 minutes after the loss (`RETURN_LIMIT_MS`; after the tap for « Se reconnecter »), an attempt
       under way included, read on the clock that counts the phone's sleep: a phone that comes home in the evening
       never puts its screen on the TV by surprise. « Connexion perdue » stays, with its button.
     - The network stayed during the five attempts: the TV was turned off. Nothing more is tried, and the network is no
       longer followed: a Google Cast connection could turn on a TV that somebody just switched off.
     - Only for a receiver that proves what it is (`CastConnection.peerIdentity`: Google Cast's certificate, the key of
       an AirPlay TV paired by code). An AirPlay receiver taken without a code gets the five attempts alone: back on
       another network, its address could be somebody else's TV.
     - « Arrêter », « Se reconnecter », a new cast or a capture that ends cancels the wait at once. The journal has one
       line for its start, one per return and one when the time is up, never the network's name.
  6. Pause: the capture stops drawing new frames (the encoder repeats the last one), and audio turns to silence. The
     controller then calls `setMirrorPaused(true)`. When nobody takes the paused stream (the TV lost, the phone too
     hot, or `framesWhilePaused` false), the capture is also told `setIdle(true)`: the encoder is suspended
     (`PARAMETER_KEY_SUSPEND`) and the sound is not encoded. A reconnection lifts it while the new link starts (it
     waits for a first frame); a resume lifts it before the pictures flow again, from a key frame.
     With the TV card (`cardsOnTv`, `TvCard`, drawn by `TvCardArt`), the TV shows the card instead of the frozen screen,
     and it moves: `CardScene` is a list of pictures with a place, a size, a turn and an opacity at each time; `GlRelay`
     draws them, 30 pictures a second at most, on from the still card (its first picture and key frame, and what stays
     if GL refuses the rest). It moves for `TvCard.moveMs` (10 min, 2 min locked, never for the heat), then stands still;
     only then, or as soon as the phone is too hot, is a capture that must go idle told so (`CARD_SETTLE_MS` first).
     Only the user's own pause has the light lines (`TvCardArt.lines`).
  7. Stop: the run's own capture first (`CastHost.stopCapture(capture)`, local and instant), then `stopMirroring()`
     and `close()` (which can take seconds on a TV slow to answer its TEARDOWN), then the run's coroutines; the
     pages leave before the network teardown. The service stops and the volume is given back once it runs no other
     capture. A new session waits for the previous one's teardown (5 s at most, `RELEASE_WAIT_MS`) before its
     consent: a TV may serve one sender at a time. A stop names its capture, so a late teardown never closes the
     capture of the session that replaced it.
  8. « Annuler » while connecting: the capture stops at once and the run is cancelled, before there is a connection to
     close. What `connect()` already started on the TV is the protocol's to undo as it is cancelled: Google Cast stops
     the receiver app that its LAUNCH brings up (`stopLaunched`, a few seconds at most, in the background; not an app
     that ran before). A new cast to that TV waits for it, once the consent is given; one to another TV does not.
- **Fallback to the next protocol.** A device often speaks several protocols (a Philips TV: Google Cast and
  AirPlay). When the protocol tried (the user's pick, else the recommended one) fails at connection time, the
  controller tries the device's next protocol that can mirror, in the same fixed ranking:
  `CastRegistry.best(device, need, except = tried)` (the first of `mirrorOptions` not tried yet). Each protocol is
  tried once per cast, so it never loops. A « Se reconnecter » that needs a new capture starts with the protocol of the
  lost session.
  - It falls back after `Refused`, `NotSupported`, `StreamNotSupported`, `Failed`, `Unreachable` and `Timeout`
    (`CastError.fallsBack`): this protocol will not work with this device now, or did not answer on its port while
    another service may. Not after `PairingCancelled` (the user left the code screen), `PairingFailed`, `NoWifi`,
    `LocalNetworkDenied` or `CaptureFailed`, nor after the user cancels.
  - Mirroring: a failure of `connect()` or of `startMirroring()` (the connection is then stopped and closed) moves to
    the next protocol with the **same** capture. « Connexion en cours » stays up; `ConnectState.protocol` names the
    protocol tried now, its step back at 0. A code screen of the next protocol (AirPlay) shows as usual. « Annuler »
    cancels whichever protocol is being tried. A loss later reconnects through the protocol that worked. A failed
    protocol's teardown never stops the capture; if the capture itself died meanwhile (`ended` set), the cast fails
    with that `CaptureFailed` (a `Capture · Ended` line) instead of starting the next protocol on a dead capture.
  - When every protocol failed, only the last error is shown (one snackbar).

**A TV already in use** (`cast/TvInUse.kt`, the decision; `CastController.askFirst` and `replacing`; the dialog,
`ui/device/BusyDialog.kt`). Before a cast takes a TV that plays something for somebody, Allcast asks « Remplacer ce qui
passe ? », with the app's name when the TV gives one. Nothing that would interrupt the TV is sent before the answer.

- *Before the consent*, only when discovery says the TV is in use (`Endpoint.busy`): the TV is asked again, 2 s at most
  (`CastProtocol.inUse`). Free now: the cast starts. In use: the user is asked, with no service, consent or wake lock
  yet. No answer from the TV: Google Cast reads it again while connecting; for AirPlay the announcement stands.
- *While connecting* (Google Cast): the GET_STATUS read before LAUNCH shows an app the user did not agree to replace.
  The capture and the service run then, and the connecting notification says to come back to Allcast.
- The question lasts 60 s, then the cast is dropped and a message says so. « Annuler » drops it without a message; a
  cast that runs on another TV goes on when it was asked before the consent.
- Given up before its answer (`cancelAsked`): when another app shares something to Allcast meanwhile, or when the share
  the cast was for is dropped. The TV test asks too, with its own words, and is given up with its page (`cancelTest`).
- Never asked: a reconnection, a new start or a switch on the TV Allcast casts to, idle screens (`isIdleScreen`,
  Backdrop), a TV in standby (`isStandBy`) whatever app was left on it, Allcast's own mirroring app (`OwnLaunches`) or AirPlay session (30 s, unless the TV
  itself ended it, maybe for somebody else) just ended. Memory only.
- What each TV tells: **Google Cast** names the receiver app, and on Android TV often the TV's own app, but not whether
  it is paused or over: an app that sits there is asked about. A TV channel or an HDMI source is not reported.
  **AirPlay** only says that a session is active (`statusFlags` bit 17), when the receiver sets it, without a name; it is
  read only when discovery announced it. **Miracast** tells nothing: never asked.
- The lines it adds to the journal say that the TV was in use and what the user chose, not the app’s name.

**What the user reads** (`CastError.message`, one string per error in `strings_cast.xml`): what happened, then the
next thing to do, in one or two short sentences that hold in three lines of the snackbar on a 360 dp phone. It shows
on the TV's page, where the cast is started again. When the device said something the user can act on, the protocol
sets `why` on the error, and the message is that one: `Busy` (AirPlay 453, 503, pairing error 7), `Unanswered` (a Cast
receiver that asked on its screen, `USER_PENDING_AUTHORIZATION`), `WrongCodes`, `TooManyTries` (AirPlay pairing errors
3 and 5). `why` changes the words only: the retries, the fallback and the journal read the error and its `detail`.

### What each protocol must implement

| | Google Cast | AirPlay |
|---|---|---|
| mirroring | live | live on CoreUtils receivers, else delayed (HLS) |
| connect | TLS 8009, CASTV2, launch receiver; `progress(Encrypted)` | pairing (`requestPin`), FairPlay-free; on a receiver with `liveScreen`, a screen-mirroring session, else a play-queue or `/play` session; `progress(Encrypted)` |
| mirror | Cast Streaming: `open(StreamRequest(canvas = Landscape, audio = Aac, keyFrameIntervalS = 2))`, then subscribe to `bus` for RTP | live: streams 96 and 110, then `MirrorStream` subscribes to `bus` (H.264 or HEVC, ChaCha20-Poly1305 per picture); else `HlsLiveStream(container = Ts)`, `playlistUrl` to the play queue or `/play` |
| measured stats | latency from RTCP → `mirrorStats` | none (null) |

## 4. Local HTTP server (`stream/`)

- `LocalServer(context, preferredPort = 8080)` is shared by everything (`AndroidCastHost.lease()`, i.e.
  `CastContext.http()`). It binds to the **Wi-Fi IPv4 address only**, on 8080 when free, else on a port the system
  picks. It stops when the last lease closes, and starts a new server when the Wi-Fi address changes. With several
  Wi-Fi or Ethernet networks (no VPN), it takes the address on the TV's subnet (`lease(peer)`, the endpoint's IPv4
  literal, never a name lookup), else the default network's, else the first. The phone's address on its own hotspot
  serves the TVs of that subnet only (or a lease that names no TV, when there is no other address).
- `HttpServer(bindAddress, preferredPort = 0, clientFilter = LanAddress::isLocal, maxConnections = 32, idleTimeoutMs = 20000)`
  is HTTP/1.1 on a plain `ServerSocket`, one thread per connection. It does keep-alive, GET and HEAD (byte ranges
  included); any other method gets 405. No CORS: only the TVs' own players fetch from it, never a web page. Errors:
  - a non-LAN client gets 403;
  - when over `maxConnections`, 503;
  - `/` gets 403;
  - an unknown token gets 403, an unknown name 404, oversized headers 431.
- `HttpLease` is one connection's namespace: `http://<ip>:<port>/<128-bit random token>/<name>`.
  - `publish(name, resource): String` (URL), `unpublish(name)`, `url(name)`.
  - `baseUrl`, `address`, `port`, `onClose { }`, `close()` (removes everything it published).
- Resources (`fun interface HttpResource { fun serve(exchange: HttpExchange) }`):
  - `SeekableResource(source: SeekableSource, mime, headers)`: 200, single-range 206 (suffix ranges `bytes=-N`
    included), 416. Multi-range is answered 200 whole. A size below 0 is streamed. Each request opens its own stream
    at the range's start and copies it through a 256 KiB buffer straight to the socket, flushed once at the end.
    `ByteArraySource(bytes)` is its in-memory source.
  - `BytesResource(bytes, mime, headers)`.
  - `DynamicResource(mime, headers) { bytes? }` (404 while null, no-cache).
  - `MimeTypes.HLS_PLAYLIST`, `MPEG_TS`, `MP4`: the types the screen's streams are served as.

## 5. Frames, muxers, HLS

`capture/FrameBus.kt`, one encode for many consumers:

- `EncodedFrame(track: Track, data: ByteArray, ptsUs: Long, key: Boolean, generation: Int)`:
  - video is an H.264 or HEVC Annex-B access unit, and a key frame starts with its parameter sets (SPS and PPS, HEVC's
    VPS before them);
  - audio is a raw AAC-LC frame (no ADTS) or PCM 16-bit;
  - `ptsUs` is CLOCK_MONOTONIC µs (`System.nanoTime() / 1000`);
  - `generation` goes up when the encoder restarts with a new format (quality change, rotation on a native canvas).
- `bus.video: StateFlow<VideoFormat?>`, with `VideoFormat(width, height, fps, bitrate, sps, pps, generation, codec, vps)`
  and `codecString`.
- `bus.audio: StateFlow<AudioFormat?>`, with `AudioFormat(sampleRate, channels, codec, config /* ASC */, bitrate)`.
- `bus.subscribe(name, tracks = {Video, Audio}, maxLatencyMs = 1500, maxBytes = 8 MB): FrameSubscription`:
  - a subscription gets nothing before the next key frame, and a key frame is asked for;
  - over `maxLatencyMs` of queued video, or over `maxBytes`, the queue is cleared and the subscription waits for the
    next key frame (`dropped`, `resets`); it asks for one again with each picture lost meanwhile (the bus debounces),
    as a request made too soon after another is dropped and a live cast of photos and videos has no periodic key frame;
  - read it with `receive()` (suspend), `poll(timeoutMs)`, or `pumpOnThread(name) { frame -> }`;
  - `close()` ends it.
- `bus.requestKeyFrame(force = false)` is debounced to 500 ms unless forced.

`stream/Bitstream.kt`:
- `H264`: `nals`, `annexB`, `avcc`, `toAvccSample` (drops AUD, SPS and PPS), `isKeyFrame`,
  `parseSps` (`width`, `height`, profile, level, chroma, bit depth), `codecString`; in place, without copying the
  units: `forEachNal` (start and end offsets), `hasNal`, `avccSize` + `writeAvcc` (AVCC straight into a sized
  array, as the AirPlay live screen seals it), `withParameterSets` (SPS and PPS in front of a key frame, one array).
- `Aac`: `config(rate, channels)`, `parseConfig`, `adtsHeader`, `withAdts`, `splitAdts`.

`stream/TsMuxer.kt`, `TsMuxer(video, audio, psiIntervalMs = 100, ptsDelayMs = 200)`:
- `write(frame): ByteArray` returns whole 188-byte packets: PAT and PMT (CRC-32/MPEG-2) every 100 ms and on each key
  frame, PCR on video, AUD, SPS and PPS added to an IDR that lacks them, ADTS audio;
- `reset(video, audio)` re-sends the PSI after a format change;
- PIDs: PMT 0x1000, video 0x100 (type 0x1B), audio 0x101 (type 0x0F).

`stream/Hls.kt`:
- `HlsLiveStream(lease, bus, prefix = "hls", container = Ts, targetDurationS = 2, windowSize = 6, keepAfter = 4, closeLease = false)`:
  - `start()`, `playlistUrl`, `ready`, `close()` (EXT-X-ENDLIST; with `closeLease` the stream owns its lease and
    closes it too, so the local server stops once no lease is left: AirPlay's delayed screen);
  - MPEG-TS segments only (every HLS player takes them; the fMP4 path, made for a browser receiver, is gone);
  - the playlist has a fixed TARGETDURATION, PROGRAM-DATE-TIME, and DISCONTINUITY plus DISCONTINUITY-SEQUENCE after a
    format change.
- Open the source with `keyFrameIntervalS == targetDurationS`.
- `HlsSegmenter`, `HlsPlaylist.render(...)` are the building blocks.

## 6. Capture (`capture/`)

- `MirrorService` is the foreground service:
  - `prepare()` starts it as `connectedDevice` before the consent;
  - `start(grant, …)` promotes it to `mediaProjection|connectedDevice`, then calls `getMediaProjection`, then creates
    the `ScreenCapture`;
  - it holds a wake lock, dim (the screen stays on) when « Écran toujours allumé » is on, else partial (the processor
    alone), and Wi-Fi low-latency and high-performance locks. All are let go while the TV is lost and nothing more is tried,
    and taken again on reconnection. During a screen cast the wake lock follows the setting as it changes;
  - while the cast waits for the phone's Wi-Fi, the service, its types and the projection stay: none needs a network.
    The locks stay held (10 minutes at most), so that the return is heard at once and the screen does not lock when
    « Écran toujours allumé » is on. Locked all the same, Android 15 QPR1 and later end a cast of the screen, as at any other time
    (not one of photos and videos);
  - the notification's Pause, Arrêter and Se reconnecter call the controller; the notification is posted again only
    when what it shows changes (`MirrorNotice`), its running time being the notification's own chronometer;
  - one capture at a time: a new `start` closes the capture before it; `stop(capture)` closes that capture, and stops
    the service only when it is the one running (null: a run with no capture, which lets the service go when it runs
    none and no start is pending); `stopSelf(startId)` never cuts a start asked meanwhile; a run cancelled while its
    start is pending gets no projection (or has the one just started closed).
- `ScreenCapture : CaptureHandle (MirrorSource + preview, protectedContent, contentHidden, ended, setPaused, setIdle,
  setSoundOnTv, setQuality)`:
  - The projection callback is registered before the single VirtualDisplay (`AUTO_MIRROR`), as Android 14 requires.
    Rotations resize the display. `onStop` sets `ended`, and the controller then ends the session (« La duplication
    de l’écran s’est arrêtée »). `onCapturedContentVisibilityChanged` (Android 14+, « Une seule appli ») sets
    `contentHidden` while the shared app is out of sight; the controller holds it as a pause (`PauseReason.Hidden`:
    « La TV attend l’appli partagée », the app not named), its black is not taken for protected content, and its
    return resumes from a key frame.
  - `GlRelay` (EGL, OES texture) takes every display frame (`updateTexImage`) and draws it into the encoder's surface
    at the content rectangle, black around it: a portrait phone on a landscape canvas is pillar-boxed. It draws at
    the encoder's rate at most (its fps, a hot phone's lower one included), by the frames' timestamps (`FramePacer`):
    a frame that comes on time is drawn at once; one that comes too soon waits until half a frame past its turn, and
    is drawn then, stamped with its turn, unless the screen's next frame came meanwhile (drawn instead), so the last
    picture always goes and none is drawn a frame late. The end of a pause
    draws the screen at once. Without EGL, the display feeds the encoder directly (no preview, no protected
    detection).
  - A screen kept still sends no frame, and the codec stops repeating the last one after about a second. The relay then
    draws the screen's last picture again: as a key frame each time one is asked for (a picture lost on the way, a TV
    that has just joined, a new encoder; `GlRelay.inputKeyFrame`), and four times a second on a stream that does not
    adapt (`GlRelay.steadyOutput`): AirPlay's delayed one, whose HLS segments are cut on their key frames.
  - The relay also takes a 240 px readback once a second (four times with a gallery in front), into one of two reused
    arrays. It feeds `BlackFrameDetector` (at least 97 % of pixels at or below 2/255 for 2 s means
    `SessionStatus.Protected`) and, only while the session page shows it, its preview (1 per second); the controller
    follows the capture's preview only while its own has a collector.
  - « Photos en plein écran sur la TV » (a setting, on by default; Smart View-like): while a gallery app is in front,
    the photo (or video) it shows between black bars fills the TV.
    - `capture/focus/`: with usage access (`PACKAGE_USAGE_STATS`, granted by the user in Android's settings;
      Réglages explains it and opens them), the last `ACTIVITY_RESUMED` usage event, read every 500 ms, names the app
      in front. A gallery is an app the phone names (`CATEGORY_APP_GALLERY`, or `ACTION_VIEW` of an image type
      without being a browser; `<queries>` in the manifest) or a well-known one (Samsung, Google Photos, Xiaomi…).
    - While a gallery is in front, the readbacks go on even when the screen sends no frame. `BarDetector` looks for the
      picture's frame, not for what is dark: the bars are the gallery's flat background colour (luma ≤ 24, read at the
      screen's edges, ±2 per channel, 98.5 % of a row or column), so a night sky or a dark scene is picture. Thin
      light bands near the edges (status bar, gesture handle, the gallery's toolbars) are ignored; bars on two opposite
      sides, even, at least 4 %; at least 30 × 15 % of the screen lit, mostly light (a dark-mode list is no picture).
      An edge lost in pure black gets the other side's bar (galleries centre the picture), the short side is always
      taken whole, and with no clear edge at all the frame goes out to the next usual aspect ratio.
    - `CropTracker`: the same frame (±2 %) for 300 ms makes the crop. Light outside it grows it (two readbacks); black
      never shrinks it, however long it lasts (« protected content » included). A smaller picture (the next photo)
      takes over only with sharp, even edges: after 500 ms on a still screen, 4 s where a video plays, doubled each time
      the video proves larger again. 500 ms of light outside with no picture (the grid, the toolbars) ends the crop.
    - `GlRelay.setCrop` draws only that part of the screen, as large as the frame allows (aspect kept), in a 350 ms
      eased move, redrawing the last frame meanwhile; a key frame follows. The encoder's size never changes, so
      neither Cast Streaming nor AirPlay sees a new format. The gallery leaving, the setting off, a rotation or a
      pause bring the whole screen back. The technical journal gets one line per change (gallery in front or left,
      crop on with its rectangle, off).
  - `VideoEncoder` is the hardware H.264 or HEVC encoder (`StreamRequest.videoCodec`) fed by a Surface. Settings:
    priority 0, no B-frames, CBR when supported, previous frame repeated after 100 ms (ten times at most, as Android
    does), IDR every `keyFrameIntervalS`, the parameter sets before every IDR. It falls back to simpler settings, then
    to 3/4 of the size.
    `requestKeyFrame`, `setBitrate` and `suspend` act at once. Each output buffer is copied once, straight into the
    access unit (the parameter sets in front of a key frame included); a key frame is told by its flag or its first
    units. Its figures (`stats()`) come from a ring of the last 2 s, worked out when the capture reads them.
  - `QualityPolicy` sets the size and rate:

    | Qualité | Lines | Frame rate | Bits per pixel |
    |---|---|---|---|
    | « Fluide » | 720 | up to 60 fps | 0.08 |
    | « Haute qualité » | up to « Résolution maximale » | 30 fps | 0.16 |
    | « Auto » | from 720 up to « Résolution maximale », from 1080 at the start | 30 fps, up to 60 on the top step | 0.10 (0.07 above 30 fps) |
    | « Max » | up to 2160, whatever « Résolution maximale » says | up to 60 fps | 0.16 (0.10 above 30 fps) |

    Everything is capped by the `StreamRequest`, the encoder and, above 1080 lines, the screen's long side. HEVC gets
    three quarters of these bits. « Auto » climbs its ladder (`autoLadder`: the lines first, then the frame rate) while
    the link stays healthy, and steps down as soon as it weakens (`AutoQuality`). Where it does not adapt
    (`StreamRequest.adaptive` false, and photos and videos), it stays at 1080 lines (fewer if « Résolution maximale » or
    the receiver says so) and 30 fps. A still photo of the gallery may go beyond it (`MediaCapture`, below).
  - `AudioCapture` uses AudioPlaybackCapture (USAGE_MEDIA, GAME, UNKNOWN) at 48 kHz stereo, encoded to AAC-LC or kept
    as PCM. The track always runs: silence when « Son sur la TV » is off, when paused, or without RECORD_AUDIO. Once
    its format is known, nothing is encoded while no protocol takes the sound or while the capture is idle.
  - `PhoneSilencer` mutes STREAM_MUSIC while the sound goes to the TV (« Le téléphone reste silencieux ») and gives it
    back at the end. The saved volume is kept in preferences until it is given back, so that a crash cannot leave the
    phone muted (`AllcastApplication.onCreate`).
- `MediaCapture : CaptureHandle` (`capture/media/`), the photos and videos chosen in Allcast (`ScreenSource.Media`):
  - No MediaProjection, no consent, no RECORD_AUDIO. `MirrorService.startMedia` runs it as `connectedDevice` only, with
    a partial wake lock (whatever « Écran toujours allumé » says): it is meant to go on when the phone locks or another
    app comes in front, and sends nothing else of the phone. Written after Android's rules, not tried on a device.
  - A 16:9 frame whatever the phone's screen (`QualityPolicy` for a 3840 × 2160 one), a picture shown whole in it, black
    around. The same bus, `VideoEncoder` and `GlRelay` as the screen's. Without a GL relay it does not start.
  - What the TV shows: `TvCard.Choosing` (« Choix de la photo en cours ») until something is chosen; then always the last
    picture, while the user looks for another one, while it is read, and when it cannot be read (`MediaOnTv.failure`: the
    phone says it). `MediaDeck` holds these rules, without Android: the last choice wins (tickets), one video decoder at
    a time, a photo replaces what shows once it is ready, a video with its first picture.
  - Photos: `PhotoLoader` makes a bitmap of the encoder's size, upright (EXIF), in sRGB. Every pixel of the photo counts
    in it: `ImageDecoder.setTargetSize` keeps one pixel out of N for most formats and sizes, which gave a strong grain on
    the TV; the photo is decoded larger (`photoSample`: 67 MB at most, or four times the size shown when that is more; a JPEG by its decoder's own averaging), then
    `areaShrink` averages it. A decode short of memory falls back to `setTargetSize`.
  - The relay draws the photo as a TV card, up to 30 times a second for 2 s on a live protocol (the encoder counts its bits
    by picture: they sharpen it at once), then four times a second. There a photo gets `QualityPolicy.stillBitrate`
    (10 Mbit/s at 1080 lines, 20 at 2160, at most the receiver's), of which congestion control takes its share as for a video. The
    journal's « Photo sent » line gives the key frame's size and what refined it. On a live protocol (`adaptive`), key
    frames come only when asked for (and every ten minutes): the periodic ones would make a still photo soften and
    sharpen again. HLS keeps its interval, its segments being cut on them.
  - A photo's frame (`QualityPolicy.photoConfig`): on a live protocol, in « Auto », « Haute qualité » and « Max », the most
    lines that the receiver, the encoder and the photo's own pixels allow, 2160 or 1440 at 30 fps, even with « Résolution
    maximale » at 1080, the default. The quality's own frame in « Fluide », at 720, on a hot phone, for a photo that has
    no more pixels, and where the receiver takes under 2 bits a second for each pixel. A video, the first card and
    everything of the screen keep the quality's own frame, bitrate and codec.
    - Offered apart (`MirrorSource.photoCeiling`, answered in `StreamRequest.photo`): Google Cast adds the larger sizes in
      front of each stream's own; an OFFER refused with them is made again without them, before anything is held against
      HEVC. AirPlay's live screen takes them in HEVC, with nothing more to ask.
    - Another frame is another encoder: it starts with the photo that needs it (the last picture stays on the TV until
      its first one), stays for the next photos, smaller ones included, and goes back before a video's decoder starts. A
      video's decoder closes before a photo's new encoder starts: neither way asks for two encoders and a decoder at once.
    - `PhotoFraming` says whether the session bears it. Over for the whole cast when the encoder refuses or dies, when the
      TV drops the cast within a minute of it, or keeps asking for key frames in its first ten seconds. A link that takes
      over 40 % off the bitrate, or the heat, brings the quality's own frame back; the larger one returns with a next
      photo once the link is whole (95 %) or the phone cool, once: the second time is the last. AirPlay has no congestion
      control: pictures dropped in three of the last ten seconds end the larger frame for the cast.
  - The photo zoomed in, pointed at and drawn on (`Page.Photo`, `ui/media/PhotoScreen.kt`, live casts and delayed ones,
    photos only). `PhotoBoard` holds what the user does and sends each change as an immutable `PhotoScene` (the part in
    sight, the strokes, the pointer; places are fractions of the TV's frame with the whole photo in it, so a stroke
    follows the photo) through `CastController.showPhotoAs`, `MediaRemote.showPhotoAs`:
    - `PhotoViewing` (the control thread) draws a scene only on the photo it is for: another photo, a video or the end of
      the page (Allcast swiped away included) brings the plain photo back; a pause, a new encoder or a larger frame keeps
      the scene. The scene changes with the picture (`GlRelay.showCard`): the photo that leaves keeps its own to the end.
    - `GlRelay.setPhotoScene` draws the newest scene at the encoder's pace, however fast the fingers move, then refines it
      like a still photo. `PhotoLayer` draws it: the photo's texture enlarged, the detail over it, the strokes (only the new
      segments are worked out), the pointer. Cards over the cast hide it. Any GL error ends it for the cast: the plain
      photo stays, and the page says so.
    - 250 ms after the last move, `PhotoDetailLoader` reads the part in sight again from the file (`BitmapRegionDecoder`,
      16.8 million pixels at most, turned as EXIF says), at the photo's own detail or the screen's, whichever is less. It
      is compared with what the TV shows and dropped when it differs (a format that turned its pixels already). A move
      gives it up; when it cannot be read, the texture stays enlarged. Not on a hot phone.
    - The delayed stream has no pointer: it would show 15 to 20 s late.
  - Photos read in advance (`PhotosAhead`): once a choice is on the TV, `MainViewModel` asks for its neighbours in the
    gallery's order (`CastController.prepareMedia`, `MediaRemote.prepare`), photos only, first the one the user goes
    towards. Read one at a time in the frame each will get: two in 1080 or 1440 lines, the next one alone in 4K (33 MB).
    A choice comes first: any other reading is given up, the one of that photo is waited for. Nothing is read while the
    cast is paused, lost or idle, nor on a hot phone. A photo that cannot be read says nothing until it is chosen.
  - Videos: `VideoOpener` and `VideoPlayer` are the seam, `MirrorService.mediaCapture` the one line that picks the
    implementation (`CodecVideoOpener`, below). Its pictures go to the relay's input: `GlRelay.nextInput` waits for the first one, which sets the size and the place and
    goes as a key frame stamped where the encoder takes it; `steadyOutput` draws the last one again while it is still (a
    paused or ended video); `guardStamps` stamps now a picture whose own time is off.
  - A video's picture may be far larger than its place in the frame (4K filmed upright: 3.56:1 in 1080 lines; 4K in
    « Fluide »: 3:1). `GlRelay.averageShrink` (on for this capture only) then gives each pixel the mean of all it covers,
    as a photo's: past 2:1 the fragment shader reads n × n places spread evenly over it, 1.5 source pixels apart at most
    (`VideoShrink`: 2 × 2 at 3:1, 3 × 3 at 3.56:1, 4 × 4 at most), each the mean of two by two (`GL_LINEAR`). Up to 2:1,
    and for the phone's screen, it is one place, the plain program. The way across a pixel comes from the
    `SurfaceTexture`'s matrix (a video turned or cropped in its buffer) and the part drawn. The preview's readback (16:1
    for a 4K video) goes the same way. The places are never more than the picture's own pixels: at 60 pictures a second,
    350 million a second for a 4K video filmed upright in 1080 lines, 220 in « Fluide », under 500 for any 4K video, what
    a 4K frame of it takes without averaging. One program for each n, made when first needed; a phone whose GL refuses it
    draws with the plain one. Checked on a computer (the shaders run by a software GL, against the exact average), not on
    a device.
  - Sound: `MediaSound` publishes a block of 1024 samples each time one is due, a video's (`PcmSource`, read on the
    pictures' clock) or silence. « Son sur la TV » starts on for each cast, whatever the app's setting (which is about
    the phone's sound), and changing it here does not change the setting. The phone is not muted: Allcast plays nothing.
  - The videos' player (MediaExtractor and MediaCodec; Android's MediaPlayer would play the sound on the phone). Written
    after Android's documentation and tested with fake decoders: **not tried on a device**.
    - `PlayerState` and its `MediaClock`: one clock (`System.nanoTime()`) for the pictures and the sound. A start and a
      seek are numbered jobs, the last wins; the clock starts once the job's picture is shown and 100 ms of sound wait
      (500 ms at most). Ended when both ran out: the last picture stays, playing starts over. `VideoPlayback.seeking`:
      meant to play, its position still while it looks for its picture.
    - `VideoLoop`, the pictures' thread: each one released when due. A seek shows the picture of that moment (the last
      one at or before it: a screen recording may keep one for seconds). More than 50 ms late it is dropped, ten in a row
      at most; more than a second late it goes on from the next key picture ahead. A decoder that fails, or gives nothing
      for 8 s, leaves its place to the next one, where the video is; none left: `NotSupported`. A file that ends without
      a picture: `Unreadable`.
    - `SoundLoop`, the sound's: decoded two seconds ahead (`PcmQueue`, found by media time), brought to the protocol's
      format by `PcmConverter` (mixed down to stereo without clipping, windowed-sinc resampling, 16 bits). `SoundTrack`
      gives the block due without waiting, silence while the clock stands, the cuts softened over 5 ms. Sound nobody
      reads (turned off, or a TV that takes none) is dropped 500 ms after its time, so the video still ends. A sound that
      cannot be decoded leaves a silent video (`hasSound` false, a line in the journal).
    - Decoders: those that take the video, the hardware's first; then those that say its size is too much. The one just
      freed may hold the surface a moment: tried again for 350 ms. Dolby Vision without its decoder: its HEVC track, or
      profile 8 read as HEVC. HDR: SDR is asked for (`KEY_COLOR_TRANSFER_REQUEST`); when the decoder does not convert,
      `hdrNotConverted`. The rotation stays in the format: the surface's transform carries it to the relay, and only
      `VideoInfo`'s sides are swapped. Protected files: `NotSupported`.
    - Flushed before it gave anything, a decoder gets its setup data (csd) again.
  - A new encoder (quality, heat) while a video plays may find no codec left: the video then stops, and opens again
    where it was. Such a refusal does not count against HEVC (`HevcMemory`).
  - « Auto » is fixed (at most 1080 lines at 30 fps for a video): a still picture says nothing of the link.
  - The journal gets sizes, codecs and durations, never a title, a path or a URI.
- `ProjectionConsent.intent(context, source)` asks for the whole default display (« Écran entier »), or lets the user
  pick an app (« Une seule appli », Android 14+).

## 7. Session UX

- `CastController` flows, read by `MainViewModel`:
  - `connect: StateFlow<ConnectState?>` (« Connexion en cours », steps 0-3);
  - `session: StateFlow<ScreenSession?>` (`status` Live, Paused, Lost or Protected, `retry`, `awaitsWifi` (lost, and
    resuming by itself once the phone's Wi-Fi is back), `pausedTotalMs`, `stats`
    with each field null until measured, `soundOnTv`);
  - `preview: StateFlow<Bitmap?>`;
  - `busyQuestion: StateFlow<BusyQuestion?>`, answered with `answerBusy(replace)` (the TV is in use);
  - `pin: StateFlow<PinRequest?>`, `requests` (for `MainActivity`), `events` (navigation and
    snackbar notices).
- Notification (`session/CastNotifications.kt`):
  - « Diffusion de l’écran en cours », « Sur <TV> » with the running time, with Pause or Reprendre, and Arrêter; paused
    by a call, the lock screen, the heat or the shared app out of sight, it says so (no Reprendre for the lock screen,
    the heat and the hidden app); the TV lost:
    Se reconnecter and Arrêter, and « Reprise au retour du Wi-Fi » while the cast waits for it; a tap opens the session
    page. While connecting, a tap goes back to « Connexion en cours », or to the code page when the TV waits for its
    code.
- Quick Settings tile (`session/CastTileService.kt`, « Allcast »):
  - « Connexion… » while connecting, and a tap cancels;
  - active with the TV's short name during a cast, and a tap stops the cast;
  - « Connexion perdue » once the TV is lost (« En attente du Wi-Fi » while the cast waits for it), and a tap reconnects;
  - inactive otherwise, and a tap opens Allcast on its home screen (there is no « last TV » to resume, since nothing is
    remembered).
- Photos and videos (`ScreenSource.Media`, `ScreenSession.isMedia`):
  - `startMirroring(device, ScreenSource.Media, preferred)` asks nothing and emits `ShowConnecting` at once, in the turn
    that closes a running session's pages; `switchToMedia()` does it from a running screen cast, same TV and protocol.
  - `media: StateFlow<MediaOnTv?>` (non-null for the whole of such a session, set before `session`): what is on the TV,
    what is loading, the last failure, the video's playback. `showMedia(item)`, `toggleMediaPlay()`, `seekMedia(ms)`,
    `prepareMedia(items)`.
  - The lock screen pauses nothing. A call does not pause the cast: a video waits (`waiting`, `inCall`) and goes on 3 s
    after it, unless the user plays it or chooses something meanwhile. The user's pause and the heat's show their card
    and hold the video; choosing something lifts the user's, not the heat's.
  - A lost TV: the capture stays, with its last picture; the video goes on only once the new receiver takes the stream.
    A capture that died starts over on « Choosing », with no consent.
  - The controller alone holds the video (`MediaRemote.setHeld`); `setPaused` only stops the pictures.
  - The notification says « Diffusion de photos et vidéos », never a title.
- « Partager » to Allcast (`share/`, `ui/share/ShareCard.kt`), a way into the cast of photos and videos above:
  - `ShareActivity` (exported, no display, its own task affinity) reads the intent (`ShareIntake`: content:// only, never
    Allcast's own, 100 at most, nothing else of the intent used), hands the URIs to `ShareDesk` and opens the one
    MainActivity. That intent carries the right to read (ClipData) and no share: nothing to replay on a rotation, a
    recreation or a return from the recent apps.
  - `ShareDesk` lives with the process, in memory only. It starts nothing: a share waits for the user to choose a TV
    (`MainViewModel.pickDevice`), then its first item shows as soon as the cast is there; during a cast of photos and
    videos it shows at once; during one of the screen, a button of the session page asks first (`switchToMedia`). It
    ends with its cast, when dropped, or when Allcast is swiped away with nothing cast.
    While a share is read, the one before does not show; one that comes as a cast ends is kept, and waits.
  - Types, dates and lengths come from the resolver (`AndroidShareReader`), with a time limit; a file that is neither a
    photo nor a video, or does not answer, is left out and counted. No name is read. Ids are under zero
    (`MediaItem.shared`), so never those of the gallery; « Précédent » and « Suivant » stay in the list of what is on the
    TV (`mediaNeighbour`).
  - `ShareHoldService`, a plain started service, holds the right to read while the page is closed. It is
    START_REDELIVER_INTENT on purpose: with START_NOT_STICKY, Android would not take the right back when it stops.
- What pauses or lightens a live session (`cast/SessionGuards.kt`, `CastHost.phone`, `CastController.guard`):
  - a call (AudioManager's mode: ringing, in a call or a VoIP call; no READ_PHONE_STATE) pauses the picture
    (`PauseReason.Call`), its end resumes it 3 s later (`CALL_END_GRACE_MS`: the dialer's « Call ended » screen still
    shows the caller, and some phones pass through the normal mode between ringing and the call); Reprendre during
    the call lifts it until the next call;
  - the screen off or the lock screen up pauses it until USER_PRESENT (`PauseReason.Locked`); on Android 15 QPR1 and
    later the projection stops on lock, and the notice then says the phone locked (`cast_stopped_locked`);
  - the shared app out of sight (« Une seule appli », `PauseReason.Hidden`), until the user goes back to it;
  - the TV lost: the capture stops encoding (the same path as a pause, the encoder suspended) until a reconnection
    attempt has a link;
  - `ThermalGovernor`: at THERMAL_STATUS_SEVERE the encoder steps down at once to half the frame rate (15 fps at
    least, KEY_MAX_FPS_TO_ENCODER), 30 s later to two thirds of the lines; at CRITICAL it pauses (`PauseReason.Heat`);
    after each minute at MODERATE or below it steps back up one step. Through `CaptureHandle.setHeatStep`, the
    Qualité change's encoder restart, never while the capture is off (a new encoder would get no frame to repeat):
    a step taken then waits until the picture runs again. The session page says so;
  - every pause, resume and step is a `Pause` or `Thermal` line of the technical log.
- Technical log (`cast/CastJournal.kt`, `CastController.journal`): the last 150 steps of the core, newest first. Each
  entry has the wall-clock time, the device's name, the protocol, the step (`Begin` with the device's
  endpoints, `Connect`, `StartMirroring`, `Capture`, `Serve`, `Link`, `Status`, `Fallback`), the outcome
  (`Started`, `Ok`, `Failed`, `Cancelled`, `Ended`), the `CastError`'s name (`CastError.code`, written out so R8 does
  not rename it) and its `detail`, cut at 400 characters.
  - In memory only: Allcast is amnesic, the log is never written to disk and is gone when the process dies. It
    leaves the phone only when the user copies it.
  - `Serve` lines (`cast/ServeJournal.kt`): the server's address for a cast's lease (`server http://<ip>:<port> for
    <TV>`), every URL handed out with its token left out (`url http://<ip>:<port>/…/airplay/index.m3u8`), and what the
    TV fetches: client IP, method, path, Range, status, bytes, duration, HTTP version, User-Agent. The first request
    of each kind (method, path with its numbers folded, status) is written in full; the later ones are counted into
    one summary line every 10 s and when the lease closes. A body the TV left early says so (`2.1 MB of 4.0 MB`), with
    the request's average throughput (`3.0 MB/s`) past 256 kB. A connection refused because all are held is a `503` line. A live body is written when it opens and when it ends
    (`HttpLease.requestListener`, `publishListener`).
  - A mirroring teardown writes `Link · Ended · closed by Allcast in N ms`; a new session that waited 5 s for the
    previous one's teardown writes a `Timeout` line.
  - A protocol adds its own lines through `CastContext.journal(step, outcome, detail)` (written under the device's
    name and the protocol): what only it sees, such as AirPlay's session mode, the receiver's
    `/playback-info` or play-queue reports, the requests the TV makes for the HLS stream and the session's teardown.
    Changes only, never one line per poll; local addresses, never a URL token.
  - Réglages › Application › « Journal technique » opens `Page.Journal` (`ui/settings/JournalScreen.kt`, not in the
    mockups: Réglages' top bar and segmented rows). The lines are technical and untranslated (for the developer);
    the page's own texts are resources (`strings_settings.xml`). « Copier » puts `MainViewModel.journalText()` on the
    clipboard: a line with Allcast's version, Android's version and the phone's model, then one line per entry.
- Test seams: `MainViewModel.seedConnection`, `seedSession` and `seedJournal` go
  to `CastController.seed*` (internal).

### « Tester ma TV »

`CastController.startTest(device, preferred, wifi)` takes the same path as a cast (`start`, `begin`, `takeOver`,
`attemptMirror`, `release`) with `ScreenSource.Test`: no consent, and a capture of its own, `capture/TestCapture.kt`
(the picture of `TestPicture.kt` drawn into the usual GL relay, the usual `VideoEncoder`, silence). It has its own state,
`tvTest` (`cast/TvTest.kt`): `session` and `connect` stay null, so the home card, the dock, the tile and the session page
know nothing of it; its notification is `CastNotifications.testing`. Only the protocol chosen is tried, without fallback
or reconnection. `TvTester` climbs « Auto »'s ladder for this TV, four steps at most, 20 seconds in all, the first two
seconds of each left out; `StepMeter` judges the link with `AutoQuality.classify`, and the phone by the pictures it made
(80 % of the rate asked at least). `TvTestJudge` turns that into a verdict and one advice, by fixed rules. A step with
fewer than two link reports is `Unknown`, never guessed: AirPlay's delayed stream (one fixed step) always is, and its
verdict says so. Every end goes through `endTest`: a call, the lock, the background (`MainActivity.onStop`), the page
left (`closeTest`), SEVERE heat (what was measured is kept), the link lost. What the overload taught `HevcMemory` and
`LiveScreenMemory` is forgotten at the teardown (`RunMemories`); the result is in memory only, the measures go to the
journal.

## 8. Tests

Two Gradle tasks, each in its own JVM (`app/build.gradle.kts`, `plainJvmTests`):

- `./gradlew :app:testDebugJvmTest`: the plain-JVM tests of `cast/`, `discovery/`, `protocol/`, `session/` and
  `stream/`, in a JVM where Robolectric never runs. None of them may use Robolectric; `testDebugUnitTest` leaves
  them out.
- `./gradlew :app:testDebugUnitTest`: the rest, that is the Robolectric tests (screens, screenshots,
  `TvVolumeKeysTest`, `GalleryFocusTest`…) and the plain tests of `capture/`, `ui/` and the root package.

`test`, `check`, the CI and the release run both, the plain-JVM tests first: under the configuration cache Gradle runs
a project's tasks in parallel, and `testDebugUnitTest` must run after `testDebugJvmTest`, so the loopback tests never
share the CPU with Robolectric's rendering. Why apart: a Robolectric test installs Conscrypt as the JVM's first security
provider, after which neither Conscrypt's TLS server nor the JDK's can run on a desktop JVM. So
`protocol/googlecast/CastTlsTest`'s `acceptsASelfSignedReceiverAndSpeaksCastv2`, the only test of CASTV2 over real
TLS (a self-signed receiver certificate made with the JDK's keytool, accepted and pinned by `CastTls`), was always
skipped when everything ran in one JVM. In `testDebugJvmTest` it runs, and it fails, rather than skips, if Conscrypt
is there (a Robolectric test slipped into those packages). The loopback tests (HTTP server, Google Cast and AirPlay
against their simulated receivers) also stay away from the threads Robolectric tests leave behind. To run one test,
give `--tests` to the task that holds it, e.g. `./gradlew :app:testDebugJvmTest --tests 'com.allcast.stream.HlsTest'`.

- `stream/`:
  - `HttpServerTest`: ranges, HEAD, tokens, CORS, keep-alive, HTTP/1.0, LAN filter, root forbidden;
  - `BitstreamTest`, `TsMuxerTest`, `HlsTest` (structure, packet by packet);
  - `FfprobeValidationTest`: real x264 and AAC streams made by ffmpeg at test time, muxed to TS and to HLS (TS
    segments), then decoded by ffmpeg and counted by ffprobe. It is skipped when ffmpeg is missing.
- `capture/`: `FrameBusTest`, `QualityPolicyTest`, `BlackFrameDetectorTest`;
  - `PhoneMuteTest`: the phone's mute while its sound goes to the TV (`VolumeKeeper`, `PhoneMute`): saved then given
    back, muted only once the capture hears real sound and a protocol carries it, the lowest step when a mute
    silences the capture or is refused, a volume Android brings back muted again, the user's own change kept, the
    restore after a crash, a fixed volume left alone, the journal's reasons;
  - `TvVolumeKeysTest` (Robolectric): the volume keys reach the TV through the session's `VolumeProvider` callback;
  - `PhotoFrameTest`: gallery photos fullscreen (the bars found in a readback, the hysteresis, where the crop goes);
  - `PreviewThrottleTest`: the session page's preview at most once per interval;
  - `FormatWaitTest`: waiting for the encoder's format answers at once when the capture ends, and times out;
  - `media/PhotoViewingTest`, `media/PhotoDetailLoaderTest`, `PhotoLayerTest`, `ui/media/PhotoBoardTest`: the photo zoomed
    in: whose scene is drawn, the detail and every EXIF orientation, the strokes' geometry, the fingers. Android's region
    decoder and the phone's GL are not in them.
  - `media/PhotoFramingTest`: when the photos leave their larger frame and may have it again; `media/PhotosAheadTest`:
    which photos are read in advance, in which order, and that a choice never waits for another one;
  - `media/MediaDeckTest`: what the TV shows in a cast of photos and videos, in which order (the last choice, a pause, a
    call, a failure, one decoder at a time), with fake players; `media/StillSizesTest`; `media/PhotoLoaderTest` (Robolectric): a photo averaged (no grain), whole,
    upright and on black, a file gone or damaged; `media/MediaSoundTest` (Robolectric): the paced blocks, as PCM.
    `MediaCapture` itself (GL, codecs) has no test here;
  - the videos' player: `media/PcmConverterTest` (tones compared sample by sample at the other rate, the mix-down, the
    peaks, any block size), `PcmQueueTest`, `MediaClockTest`, `PlayerStateTest`, `VideoLoopTest` (a fake decoder and
    clock: what shows and when, late pictures, seeks, failures), `VideoFormatsTest`, `VideoSyncTest` (its real threads:
    each clap of the sound sent within 0.2 ms of its picture's time, through a pause, a seek and a change of format),
    `CodecVideoPlayerTest` (Robolectric's fake MediaCodec, which decodes nothing: the calls and what is closed);
  - `focus/GalleryFocusTest` (Robolectric): which app is in front, and whether it is a gallery, only with usage
    access.
- `cast/`: `CastControllerTest`. A fake protocol and host drive consent, PIN, cancel, failure, loss and backoff,
  retry by hand, end by the TV or the system, pause, protected content, stats and sound permission. The phone's Wi-Fi
  gone and back: minutes later, before the TV, during the last quick attempt, past the limit, after the phone slept, never
  gone (five attempts), and what ends the wait; the host is no longer followed after each. `PhoneLanTest` (Robolectric):
  Android's callbacks, a network replayed is no return. `LostWifiBehaviourTest`: what the page says. Fake
  Google Cast and AirPlay on one TV drive the fallback: Cast refused then AirPlay mirrors (and reconnects
  through AirPlay), every protocol fails with one message, no loop after `Unreachable`, `startMirroring` refused,
  no fallback when the code screen is closed, cancel during the fallback, a code on the second protocol; the user's
  pick goes first (journalled as preferred), falls back to the rest of the ranking when it fails, and the
  recommended pick is not journalled as preferred. `ProtocolsTest` checks `mirrorOptions` (live first, a live screen
  refused this run counted as delayed). `HomeCardTapTest`: a tap on a card opens the TV's page, back leaves nothing
  selected, the recommended protocol is preselected, a pick is kept for this page only. The capture survives a
  fallback, a capture that died is reported rather than fallen back from, an old session's slow (or hanging) teardown
  never stops the new one, and the lease's address and URLs reach the journal. `CastJournalTest`: bounded,
  newest first, error names and details, the copied text. `ServeJournalTest`: requests over loopback, first of each
  kind in full, then summaries; a live body when it opens and ends. `stream/LocalServerTest`: the address picked.
  Photos and videos: no consent nor permission, the lock and a call, what lifts a pause, a lost TV, the switch from a
  screen cast, a cancel during it, the messages. `CastErrorMessageTest`: every error has its message in both
  languages, with a next step, and `why` changes the words only (`NarrowPhoneScreenshotTest` measures them in the
  snackbar at 360 dp).
  `TvInUseTest` (the decision), `BusyTvTest` (the controller) and `BusyTvBehaviourTest` (the pages): a TV in use.
  `SoundControlTest`: the volume keys on each protocol's scale (AirPlay's in dB) and « Sound sync »'s offsets.
  `ThermalGovernorTest`: the heat's quality steps with hysteresis, the pause at the critical level, the call modes.
- `share/` (Robolectric but for `ShareDeskTest`): what an intent may hold, malformed ones included, what another app's
  provider may answer (or not), the intents that pass the right to read on, when a share shows and when it goes.
  `ShareBehaviourTest` goes through the screens and the real core; `ShareScreenshotTest`.
- `session/`: `MirrorNoticeTest`: the notification posted only when what it shows changes, its actions by state, the
  tile's modes, what the cast keeps awake (the screen or the processor; nothing once the attempts are over).
- `protocol/`: each protocol's tests against its simulated receiver (`FakeCastReceiver`, `FakeReceiver`,
  `FakeAccessory`); `googlecast/CastTlsTest` is the one over real TLS (above).
- Screenshots: `SettingsScreenshotTest` adds the « Journal technique » page (seeded, light and dark, and empty).
