# Casting core

The shared part of casting that every protocol plugs into: the protocol seam, the controller that runs sessions,
the local HTTP server, the screen capture and its muxers, the session UX (notification, Quick Settings tile, media
service). A protocol lives in its own package and touches only that package plus **one line** of
`cast/Protocols.kt`.

```
app/src/main/java/com/allcast/
├─ cast/       CastApi.kt (the seam), CastRegistry.kt, Protocols.kt (registration), CastController.kt,
│              CastHost.kt + AndroidCastHost.kt (the controller's Android side), CastJournal.kt (technical log)
├─ stream/     HTTP server (Http.kt, HttpServer.kt, Resources.kt, LiveResource.kt, WebSocket.kt, LocalServer.kt,
│              ContentUriSource.kt), Bitstream.kt (H.264/AAC), TsMuxer.kt, Fmp4Muxer.kt, Hls.kt, LiveOutputs.kt
├─ capture/    FrameBus.kt, ScreenCapture.kt, GlRelay.kt, VideoEncoder.kt, AudioCapture.kt, QualityPolicy.kt,
│              BlackFrameDetector.kt, PhoneSilencer.kt, MirrorService.kt, ProjectionConsent.kt
├─ session/    CastNotifications.kt, MediaPlaybackService.kt, CastTileService.kt
└─ protocol/   googlecast/, dlna/, airplay/, browser/   (one package per protocol, not part of the core)
```

## 1. Rules every protocol follows

- The user picks a device, never a protocol. The controller picks the protocol with `Device.best(need)` (the fixed
  ranking in `model/Device.kt`), among the registered protocols that do the job. A protocol never shows a choice.
  When that protocol fails to connect, the controller tries the device's next one in the same ranking (§3,
  « Fallback »). So return the error that says what happened (`Refused` for a refusal, not `Failed`) and put the
  device's own words in `detail`: the technical log shows it (§7).
- Nothing leaves the local network except what the protocol itself requires. The HTTP server only answers LAN
  clients. Allcast has no analytics and no Google Play services.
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
            // DLNA / UPnP AV (com.allcast.protocol.dlna)
            com.allcast.protocol.dlna.DlnaProtocol(),
            // AirPlay (com.allcast.protocol.airplay)
            com.allcast.protocol.airplay.AirPlayProtocol(),
            // Browser mode (com.allcast.protocol.browser)
            com.allcast.protocol.browser.BrowserProtocol(),
        ),
    )
}
```

To register, replace your own `null` with your protocol's instance, and change nothing else in the file. Each
protocol has its own line, so four protocols can land in parallel without merge conflicts. A slot left `null`, or a
`CastJob` missing from `jobs`, keeps the app's honest messages (« La duplication de l’écran arrive dans une prochaine
version », « Le mode navigateur arrive… », « La diffusion des photos, vidéos et musiques arrive… »). The pages show
them when `CastController.startMirroring` / `play` / `openBrowser` return false. All four protocols are registered
now; the messages remain for a device none of them can serve (tested with an empty registry, `NoProtocolApp`). A
mirroring stream a TV refuses (`MediaNotSupported` while mirroring) says « La TV n’accepte pas ce flux ».

## 3. The seam (`cast/CastApi.kt`)

```kotlin
sealed interface CastResult<out T> {
    data class Ok<out T>(val value: T) : CastResult<T>
    data class Err(val error: CastError) : CastResult<Nothing>
    companion object { val Done: CastResult<Unit> }
}

sealed class CastError(val retryable: Boolean, open val detail: String?) {
    Unreachable(detail)        // retryable: no answer (off, asleep, other network)
    Refused(detail)            // busy with another sender, refused the app
    PairingCancelled           // the user left the code screen (no message is shown)
    PairingFailed(detail)
    NotSupported(detail)       // the device cannot do this
    MediaNotSupported(detail)  // the device cannot play this file
    Timeout(detail)            // retryable
    LinkLost(detail)           // retryable: the connection dropped
    LocalNetworkDenied         // Android 17 local network access not granted
    NoWifi                     // retryable: no Wi-Fi address to serve from
    CaptureFailed(detail)      // consent refused, projection revoked, encoder failure
    Failed(detail)
}

enum class CastJob { Mirror, Media }
enum class ConnectStep { Found, Secured, Sending }   // « TV trouvée », « Connexion sécurisée », « Envoi de l’image »

interface CastProtocol {
    val protocol: Protocol
    val jobs: Set<CastJob>                                    // what this implementation does today
    fun supports(endpoint: Endpoint, need: Capability): Boolean   // default: discovery's capabilities
    suspend fun connect(device: Device, endpoint: Endpoint, context: CastContext): CastResult<CastConnection>
}

interface CastContext {
    val android: Context
    val scope: CoroutineScope          // lives as long as the connection; cancelled after close()
    val job: CastJob                   // why this connection is opened
    val settings: AppSettings          // quality, max resolution, sound on the TV (read at connect time)
    val localAddress: String?          // the phone's Wi-Fi IPv4
    fun progress(step: ConnectStep)    // moves « Connexion en cours » (mirroring only; ignored otherwise)
    suspend fun requestPin(attempt: Int): String?   // shows the code screen; 4 digits, or null if the user left
    suspend fun http(): CastResult<HttpLease>       // a lease on the shared server (closed with the connection)
}

sealed interface LinkState { Waiting; Connected; Lost(error: CastError); Closed }

data class ConnectionCapabilities(
    val media: Set<MediaType> = emptySet(), val mirror: Boolean = false, val pause: Boolean = true,
    val seek: Boolean = true, val volume: Boolean = false, val delayedMirror: Boolean = false,
)

enum class PlaybackState { Idle, Buffering, Playing, Paused, Ended }

data class RemoteStatus(
    val state: PlaybackState = Idle, val positionMs: Long? = null, val durationMs: Long? = null,
    val volume: Float? = null, val muted: Boolean? = null, val error: CastError? = null,
    val at: Long = 0 /* elapsedRealtime of positionMs */, val url: String? = null,
)

data class RemoteMedia(
    val url: String, val mimeType: String, val type: MediaType, val title: String,
    val subtitle: String? = null, val artworkUrl: String? = null, val durationMs: Long? = null,
    val startMs: Long = 0, val sizeBytes: Long? = null, val autoplay: Boolean = true,
)

data class MirrorLinkStats(val latencyMs: Int? = null)   // only what the protocol measured

interface CastConnection {
    val protocol: Protocol
    val capabilities: ConnectionCapabilities
    val link: StateFlow<LinkState>
    val status: StateFlow<RemoteStatus>                   // default: an idle status that never changes
    val viewerAddress: String?                            // browser mode: « ip:port » to type in the browser
    suspend fun load(media: RemoteMedia): CastResult<Unit>
    suspend fun play(): CastResult<Unit>
    suspend fun pause(): CastResult<Unit>
    suspend fun seek(positionMs: Long): CastResult<Unit>
    suspend fun stop(): CastResult<Unit>
    suspend fun setVolume(level: Float): CastResult<Unit> // 0..1
    suspend fun startMirroring(source: MirrorSource): CastResult<Unit>
    suspend fun setMirrorPaused(paused: Boolean): CastResult<Unit>   // default Done (the capture pauses itself)
    suspend fun stopMirroring()
    val mirrorStats: StateFlow<MirrorLinkStats>
    suspend fun close()                                   // idempotent
}
// Every member except protocol, capabilities, link and close() has a default that answers NotSupported (or nothing).

enum class Canvas { Landscape, Native }

data class StreamRequest(
    val maxWidth: Int = 1920, val maxHeight: Int = 1080, val maxFps: Int = 60,
    val maxBitrate: Int = 20_000_000, val keyFrameIntervalS: Int = 2, val canvas: Canvas = Canvas.Landscape,
    val audio: AudioCodec? = AudioCodec.Aac, val audioSampleRate: Int = 48_000, val audioChannels: Int = 2,
)
data class StreamFormat(val video: VideoFormat, val audio: AudioFormat?)
data class CaptureStats(val width: Int?, val height: Int?, val fps: Int?, val bitrate: Int?)

interface MirrorSource {
    val bus: FrameBus
    suspend fun open(request: StreamRequest): CastResult<StreamFormat>
    fun requestKeyFrame()
    fun setBitrate(bitsPerSecond: Int)
    val stats: StateFlow<CaptureStats>
}
```

### What the controller does with a connection

- **Mirroring** (`CastController.startMirroring(device, source)`):
  1. Starts `MirrorService` as a `connectedDevice` service, then asks for the capture consent: `requests` emits
     `Request.Consent`, `MainActivity` shows RECORD_AUDIO (only when « Son sur la TV » is on) and the system dialog,
     then calls `onConsent(grant)`.
  2. « Connexion en cours » opens at step 0. The capture starts (`MirrorService` → `ScreenCapture`).
  3. `protocol.connect(device, endpoint, ctx)` runs with `ctx.job == Mirror`. Call `ctx.progress(Secured)` when the
     session is set up (TLS, pairing, the receiver app launched). Call `ctx.requestPin(n)` if the TV shows a code.
  4. The controller moves to step 2 and calls `connection.startMirroring(source)`. It should return once the first
     picture is on its way. Then the session is `Live` and the session page opens.
  5. While live, the controller follows `link`. On `Lost(e)` with `e.retryable`, it retries with a backoff of 1, 2, 4,
     8 and 15 s (`ScreenSession.retry`, « Nouvelle tentative… »). Each retry closes the old connection, calls
     `connect()` again (no progress shown) and `startMirroring()` again with the **same** capture. `Closed` ends the
     session (« La TV a arrêté la diffusion »). « Réessayer » on the lost page restarts the retries.
  6. Pause: the capture stops drawing new frames (the encoder repeats the last one), and audio turns to silence. The
     controller then calls `setMirrorPaused(true)`.
  7. Stop: the run's own capture first (`CastHost.stopCapture(capture)`, local and instant), then `stopMirroring()`
     and `close()` (which can take seconds on a TV slow to answer its TEARDOWN), then the run's coroutines; the
     pages leave before the network teardown. The service stops and the volume is given back once it runs no other
     capture. A new session waits for the previous one's teardown (5 s at most, `RELEASE_WAIT_MS`) before its
     consent: a TV may serve one sender at a time. A stop names its capture, so a late teardown never closes the
     capture of the session that replaced it.
- **Media** (`CastController.play(item, device)`): the player opens at once with `buffering = true`. Then:
  1. A connection with `ctx.job == Media` is opened, or the open one is reused when it is the same device and protocol
     and its link is `Connected`.
  2. The core serves the file. `RemoteMedia.url` is `http://<wifi-ip>:<port>/<token>/media/<id>.<ext>`. It supports
     GET and HEAD, Range (206), `Accept-Ranges` and CORS. `artworkUrl` is a 512 px JPEG from the gallery's thumbnail.
  3. `connection.load(media)` is called. Report the receiver's state through `status`; the player follows it (state,
     position at `at`, duration, volume).
  4. Put a receiver error in `status.error`: the player closes with its message. `MediaNotSupported` says « La TV ne
     peut pas lire ce fichier ».
  5. When the link is lost, the core reconnects up to 3 times and calls `load(media.copy(startMs = position))`.
- **Fallback to the next protocol.** A device often speaks several protocols (a Philips TV: Google Cast and
  AirPlay). When the protocol picked fails at connection time, the controller tries the device's next protocol that
  can do the job, in the same fixed ranking: `CastRegistry.best(device, need, except = tried)` (which checks `jobs`
  and `supports()`). Each protocol is tried once per cast, so it never loops.
  - It falls back after `Refused`, `NotSupported`, `MediaNotSupported`, `Failed`, `Unreachable` and `Timeout`
    (`CastError.fallsBack`): this protocol will not work with this device now, or did not answer on its port while
    another service may. Not after `PairingCancelled` (the user left the code screen), `PairingFailed`, `NoWifi`,
    `LocalNetworkDenied` or `CaptureFailed`, nor after the user cancels.
  - Mirroring: a failure of `connect()` or of `startMirroring()` (the connection is then stopped and closed) moves to
    the next protocol with the **same** capture. « Connexion en cours » stays up; `ConnectState.protocol` names the
    protocol tried now, its step back at 0. A code screen of the next protocol (AirPlay) shows as usual. « Annuler »
    cancels whichever protocol is being tried. A loss later reconnects through the protocol that worked. A failed
    protocol's teardown never stops the capture; if the capture itself died meanwhile (`ended` set), the cast fails
    with that `CaptureFailed` (a `Capture · Ended` line) instead of starting the next protocol on a dead capture.
  - Media: a failure of `connect()` or of `load()` moves to the next protocol, with the file already served;
    `PlayerState.protocol` follows. A protocol that could not connect is skipped for the next items on the same device
    while the media run lasts (in memory only); one that could not play a file is not (the next file may suit it).
    Errors reported later in `status` do not fall back.
  - When every protocol failed, only the last error is shown (one snackbar). The browser mode has one protocol and
    does not fall back.
- **Browser mode** (`openBrowser()`): the consent is asked first. The device is a pseudo-device
  (`CastController.BROWSER_DEVICE_ID`). The connection's `viewerAddress` shows on the browser page. Its `link` starts
  `Waiting` and becomes `Connected` when a browser opens the page. Then `startMirroring()` is called and the session
  page opens.

### What each protocol must implement

| | Google Cast | DLNA | AirPlay | Browser |
|---|---|---|---|---|
| `jobs` | Mirror, Media | Media, Mirror (delayed) | Mirror (live on CoreUtils receivers, else delayed), Media | Mirror, Media (one shared page per browser) |
| connect | TLS 8009, CASTV2, launch receiver; `progress(Secured)` | SOAP AVTransport/RenderingControl; `progress(Secured)` after GetProtocolInfo | pairing (`requestPin`), FairPlay-free; for Mirror on a receiver with `liveScreen`, a screen-mirroring session; `progress(Secured)` | `ctx.http()`, `lease.claimRoot()`, `viewerAddress`, `link = Waiting` |
| media | `load` → default media receiver LOAD of `RemoteMedia.url`; status from MEDIA_STATUS | SetAVTransportURI + Play (DIDL-Lite with `mimeType`, `sizeBytes`, `artworkUrl`); poll GetPositionInfo for `status` | `/play` with `Content-Location`, `/scrub` for status | — |
| mirror | Cast Streaming: `open(StreamRequest(canvas = Landscape, audio = Aac, keyFrameIntervalS = 1))`, then subscribe to `bus` for RTP | `TsLiveOutput` (or `HlsLiveStream`), its URL in SetAVTransportURI | live: streams 96 and 110, then `MirrorStream` subscribes to `bus` (H.264, ChaCha20-Poly1305 per picture); else `HlsLiveStream(container = Ts)`, `playlistUrl` to the play queue or `/play` | `Fmp4LiveOutput` → `WebSocket.send`, or `TsLiveOutput` for mpegts.js |
| measured stats | latency from RTCP → `mirrorStats` | none (null) | none (null) | echo round trip → `mirrorStats` |

## 4. Local HTTP server (`stream/`)

- `LocalServer(context, preferredPort = 8080)` is shared by everything (`AndroidCastHost.lease()`, i.e.
  `CastContext.http()`). It binds to the **Wi-Fi IPv4 address only**, on 8080 when free, else on a port the system
  picks. It stops when the last lease closes, and starts a new server when the Wi-Fi address changes. With several
  Wi-Fi or Ethernet networks (no VPN), it takes the address on the TV's subnet (`lease(peer)`, the endpoint's IPv4
  literal, never a name lookup), else the default network's, else the first.
- `HttpServer(bindAddress, preferredPort = 0, clientFilter = LanAddress::isLocal, maxConnections = 32, idleTimeoutMs = 20000)`
  is HTTP/1.1 on a plain `ServerSocket`, one thread per connection. It does keep-alive, GET, HEAD and OPTIONS
  (a 204 CORS preflight), and sends `Access-Control-Allow-Origin: *`. Errors:
  - a non-LAN client gets 403;
  - when over `maxConnections`, 503;
  - `/` redirects (302) to the lease that claimed the root, else 403;
  - an unknown token gets 403, an unknown name 404, oversized headers 431.
- `HttpLease` is one connection's namespace: `http://<ip>:<port>/<128-bit random token>/<name>`.
  - `publish(name, resource): String` (URL), `unpublish(name)`, `url(name)`.
  - `claimRoot()`: the browser mode's typed address goes to this lease.
  - `baseUrl`, `address`, `port`, `onClose { }`, `close()` (removes everything it published).
- Resources (`fun interface HttpResource { fun serve(exchange: HttpExchange) }`):
  - `SeekableResource(source: SeekableSource, mime, headers, logEach = false)`: 200, single-range 206 (suffix
    ranges `bytes=-N` included), 416. Multi-range is answered 200 whole. A size below 0 is streamed. Each request
    opens its own stream at the range's start and copies it through a 256 KiB buffer straight to the socket, flushed
    once at the end; one thread per connection, so a TV's parallel ranges (the `moov` at the end of a phone MP4
    while it reads the start) are answered at once, even while it stalls another connection. `logEach`: a media
    file, each request of it written in full in the journal.
  - `ContentUriSource(resolver, uri)` reads a MediaStore item through `openFileDescriptor`, and seeks with the
    channel. The manifest's `PROPERTY_MEDIA_CAPABILITIES` (`res/xml/media_capabilities.xml`) declares every format
    (HEVC, HDR, slow motion) supported, so Android 12+ never transcodes a camera video on open before its first byte.
    `FileSource(file)` does the same for a file on disk (the tests).
  - Serving a resource again under another name, in-process: `HttpLease.localResource(url)` finds the resource of
    any lease of the same server, `HttpExchange.overrideHeaders(map)` lays headers over its own (`Content-Type` only
    where it gives one). DLNA's `DlnaMediaResource` does this (the renderer's MIME spelling, `transferMode.dlna.org`,
    `contentFeatures.dlna.org`) rather than fetching the file again over a loopback socket. It also sets
    `HttpExchange.closeDelimited`: a source of unknown size (its stat failed) is then sent close-delimited, not
    chunked, to the TV.
  - `BytesResource(bytes, mime, headers)`.
  - `DynamicResource(mime, headers) { bytes? }` (404 while null, no-cache).
  - `LiveResource(mime, framing = Chunked | CloseDelimited, headers, bufferBytes = 8 MB, onReaderJoined)`: a growing
    stream.
    - `write(data, startPoint)` adds data; `preamble` is an fMP4 init segment.
    - Each reader starts at the latest start point, and a reader that falls behind skips to the newest one.
    - HTTP/1.0 readers are always close-delimited (the right choice for DLNA renderers).
  - `WebSocketResource(maxMessageBytes = 1 MB) { ws -> }` follows RFC 6455.
    - `WebSocket.send(ByteArray | String)`, `close(code)`, `listener` (`onText`, `onBinary`, `onClose`).
    - Masking is enforced (1002), ping gets a pong, fragments are joined, an oversized message gets 1009.
  - `MimeTypes.forName(name)`, `normalize(type)`, `extension(type)`.

## 5. Frames, muxers, live outputs

`capture/FrameBus.kt`, one encode for many consumers:

- `EncodedFrame(track: Track, data: ByteArray, ptsUs: Long, key: Boolean, generation: Int)`:
  - video is an H.264 Annex-B access unit, and a key frame starts with SPS and PPS;
  - audio is a raw AAC-LC frame (no ADTS) or PCM 16-bit;
  - `ptsUs` is CLOCK_MONOTONIC µs (`System.nanoTime() / 1000`);
  - `generation` goes up when the encoder restarts with a new format (quality change, rotation on a native canvas).
- `bus.video: StateFlow<VideoFormat?>`, with `VideoFormat(width, height, fps, bitrate, sps, pps, generation)` and
  `codecString`.
- `bus.audio: StateFlow<AudioFormat?>`, with `AudioFormat(sampleRate, channels, codec, config /* ASC */, bitrate)`.
- `bus.subscribe(name, tracks = {Video, Audio}, maxLatencyMs = 1500, maxBytes = 8 MB): FrameSubscription`:
  - a subscription gets nothing before the next key frame, and a key frame is asked for;
  - over `maxLatencyMs` of queued video, or over `maxBytes`, the queue is cleared and the subscription waits for the
    next key frame (`dropped`, `resets`);
  - read it with `receive()` (suspend), `poll(timeoutMs)`, or `pumpOnThread(name) { frame -> }`;
  - `close()` ends it.
- `bus.requestKeyFrame(force = false)` is debounced to 500 ms unless forced.

`stream/Bitstream.kt`:
- `H264`: `nals`, `annexB`, `avcc`, `toAvccSample` (drops AUD, SPS and PPS), `avccToAnnexB`, `isKeyFrame`,
  `parseSps` (`width`, `height`, profile, level, chroma, bit depth), `codecString`.
- `Aac`: `config(rate, channels)`, `parseConfig`, `adtsHeader`, `withAdts`, `splitAdts`.

`stream/TsMuxer.kt`, `TsMuxer(video, audio, psiIntervalMs = 100, ptsDelayMs = 200)`:
- `write(frame): ByteArray` returns whole 188-byte packets: PAT and PMT (CRC-32/MPEG-2) every 100 ms and on each key
  frame, PCR on video, AUD, SPS and PPS added to an IDR that lacks them, ADTS audio;
- `reset(video, audio)` re-sends the PSI after a format change;
- `rebase()` restarts the timeline and sets `discontinuity_indicator` on the PCR PID;
- PIDs: PMT 0x1000, video 0x100 (type 0x1B), audio 0x101 (type 0x0F).

`stream/Fmp4Muxer.kt`:
- `Fmp4Muxer(video, audio)`:
  - `initSegment()`;
  - `fragment(track, samples, baseDecodeTime)` gives `moof` + `mdat`, with default-base-is-moof, `tfdt` v1 and trun
    flags 0x701;
  - `mimeType` is for `MediaSource.addSourceBuffer`.
- `Fmp4Fragmenter(muxer, mode = PerFrame | PerSegment)`:
  - `write(frame): List<ByteArray>`, where a video frame is held back one frame so that its duration is known;
  - `cut()` and `cutBefore()` (HLS).
- Decode time starts at 0 on the first frame of each fragmenter. After a new generation, an MSE client has to reset its
  SourceBuffer or set `timestampOffset`.

`stream/Hls.kt`:
- `HlsLiveStream(lease, bus, prefix = "hls", container = Ts | Fmp4, targetDurationS = 2, windowSize = 6, keepAfter = 4)`:
  - `start()`, `playlistUrl`, `ready`, `awaitReady(timeoutMs)`, `close()` (EXT-X-ENDLIST);
  - the playlist has a fixed TARGETDURATION, PROGRAM-DATE-TIME, and DISCONTINUITY plus DISCONTINUITY-SEQUENCE after a
    format change;
  - fMP4 adds EXT-X-MAP.
- Open the source with `keyFrameIntervalS == targetDurationS`.
- `HlsSegmenter`, `HlsPlaylist.render(...)` are the building blocks.

`stream/LiveOutputs.kt`:
- `TsLiveOutput(lease, bus, name = "live.ts", framing = Chunked, headers = {}, mimeType = MPEG_TS)`: `start()`, `url`,
  `close()`. A key frame is asked for each time a reader joins. For DLNA, pass `framing = CloseDelimited` if the
  renderer chokes on chunked bodies, and add the `transferMode.dlna.org` / `contentFeatures.dlna.org` headers.
- `Fmp4LiveOutput(bus) { bytes, isInit -> }`: `start()`, `mimeType`, `close()`.

## 6. Capture (`capture/`)

- `MirrorService` is the foreground service:
  - `prepare()` starts it as `connectedDevice` before the consent;
  - `start(grant, …)` promotes it to `mediaProjection|connectedDevice`, then calls `getMediaProjection`, then creates
    the `ScreenCapture`;
  - it holds a dim wake lock when « Garder l’écran allumé » is on, and Wi-Fi low-latency and high-performance locks;
  - the notification's Pause and Arrêter call the controller;
  - one capture at a time: a new `start` closes the capture before it; `stop(capture)` closes that capture, and stops
    the service only when it is the one running (null: a run with no capture, which lets the service go when it runs
    none and no start is pending); `stopSelf(startId)` never cuts a start asked meanwhile; a run cancelled while its
    start is pending gets no projection (or has the one just started closed).
- `ScreenCapture : CaptureHandle (MirrorSource + preview, protectedContent, ended, setPaused, setSoundOnTv, setQuality)`:
  - The projection callback is registered before the single VirtualDisplay (`AUTO_MIRROR`), as Android 14 requires.
    Rotations resize the display. `onStop` sets `ended`, and the controller then ends the session (« La duplication
    de l’écran s’est arrêtée »).
  - `GlRelay` (EGL, OES texture) draws each display frame into the encoder's surface at the content rectangle, black
    around it: a portrait phone on a landscape canvas is pillar-boxed. Without EGL, the display feeds the encoder
    directly (no preview, no protected detection).
  - The relay also takes a 240 px readback every 250 ms. It feeds the session page's preview (1 per second) and
    `BlackFrameDetector`: at least 97 % of pixels at or below 2/255 for 2 s means `SessionStatus.Protected`.
  - `VideoEncoder` is the hardware H.264 encoder fed by a Surface. Settings: priority 0, no B-frames, CBR when
    supported, previous frame repeated after 100 ms, IDR every `keyFrameIntervalS`, SPS and PPS before every IDR. It
    falls back to simpler settings, then to 3/4 of the size. `requestKeyFrame` and `setBitrate` act at once.
  - `QualityPolicy` sets the size and rate:

    | Qualité | Lines | Frame rate | Bits per pixel |
    |---|---|---|---|
    | « Fluide » | 720 | up to 60 fps | 0.08 |
    | « Haute qualité » | up to « Résolution maximale » | 30 fps | 0.16 |
    | « Auto » | 1080 | 30 fps | 0.10 |

    Everything is capped by the `StreamRequest`.
  - `AudioCapture` uses AudioPlaybackCapture (USAGE_MEDIA, GAME, UNKNOWN) at 48 kHz stereo, encoded to AAC-LC or kept
    as PCM. The track always runs: silence when « Son sur la TV » is off, when paused, or without RECORD_AUDIO.
  - `PhoneSilencer` mutes STREAM_MUSIC while the sound goes to the TV (« Le téléphone reste silencieux ») and gives it
    back at the end. The saved volume is kept in preferences until it is given back, so that a crash cannot leave the
    phone muted (`AllcastApplication.onCreate`).
- `ProjectionConsent.intent(context, source)` asks for the whole default display (« Écran entier »), or lets the user
  pick an app (« Une seule appli », Android 14+).

## 7. Session UX

- `CastController` flows, read by `MainViewModel`:
  - `connect: StateFlow<ConnectState?>` (« Connexion en cours », steps 0-3);
  - `session: StateFlow<ScreenSession?>` (`status` Live, Paused, Lost or Protected, `retry`, `pausedTotalMs`, `stats`
    with each field null until measured, `soundOnTv`);
  - `preview: StateFlow<Bitmap?>`;
  - `player: StateFlow<PlayerState?>` (`durationMs`, `buffering`);
  - `pin: StateFlow<PinRequest?>`, `browserAddress`, `requests` (for `MainActivity`), `events` (navigation and
    snackbar notices).
- Notification (`session/CastNotifications.kt`):
  - mirroring: « Diffusion de l’écran en cours », « Sur <TV> · mm:ss », with Pause or Reprendre, and Arrêter;
  - media: the platform MediaStyle (`MediaPlaybackService`, a `mediaPlayback` foreground service with a MediaSession,
    where the volume keys set the TV's volume when the protocol exposes it).
- Quick Settings tile (`session/CastTileService.kt`, « Allcast »):
  - active with the TV's short name during a cast, and a tap stops the cast;
  - inactive otherwise, and a tap opens Allcast on its home screen (there is no « last TV » to resume, since nothing is
    remembered).
- Technical log (`cast/CastJournal.kt`, `CastController.journal`): the last 150 steps of the core, newest first. Each
  entry has the wall-clock time, the device's name, the protocol, the job, the step (`Begin` with the device's
  endpoints, `Connect`, `StartMirroring`, `Load`, `Capture`, `Serve`, `Link`, `Status`, `Fallback`), the outcome
  (`Started`, `Ok`, `Failed`, `Cancelled`, `Ended`), the `CastError`'s name (`CastError.code`, written out so R8 does
  not rename it) and its `detail`, cut at 400 characters.
  - In memory only: Allcast is amnesic, the log is never written to disk and is gone when the process dies. It
    leaves the phone only when the user copies it.
  - `Serve` lines (`cast/ServeJournal.kt`): the server's address for a cast's lease (`server http://<ip>:<port> for
    <TV>`), every URL handed out with its token left out (`url http://<ip>:<port>/…/airplay/index.m3u8`), and what the
    TV fetches: client IP, method, path, Range, status, bytes, duration, HTTP version, User-Agent. The first request
    of each kind (method, path with its numbers folded, status) is written in full; the later ones are counted into
    one summary line every 10 s and when the lease closes. A media file's requests (`HttpExchange.logEach`) are
    each written in full, the first 40 per lease: the TV's reading order (HEAD, a GET left early, the Range to the
    end for the `moov`, the ranges back) with `2.1 MB of 48.0 MB` when it left early and the request's average
    throughput (`9.4 MB/s`) past 256 kB. A connection refused because all are held is a `503` line. A live body is written when it opens and when it ends
    (`HttpLease.requestListener`, `publishListener`).
  - A mirroring teardown writes `Link · Ended · closed by Allcast in N ms`; a new session that waited 5 s for the
    previous one's teardown writes a `Timeout` line.
  - A protocol adds its own lines through `CastContext.journal(step, outcome, detail)` (written under the device's
    name, the protocol and the job): what only it sees, such as AirPlay's session mode, the receiver's
    `/playback-info` or play-queue reports, the requests the TV makes for the HLS stream and the session's teardown.
    Changes only, never one line per poll; local addresses, never a URL token.
  - Réglages › Application › « Journal technique » opens `Page.Journal` (`ui/settings/JournalScreen.kt`, not in the
    mockups: Réglages' top bar and segmented rows). The lines are technical and untranslated (for the developer);
    the page's own texts are resources (`strings_settings.xml`). « Copier » puts `MainViewModel.journalText()` on the
    clipboard: a line with Allcast's version, Android's version and the phone's model, then one line per entry.
- Test seams: `MainViewModel.seedConnection`, `seedSession`, `seedPlayer`, `seedBrowserAddress` and `seedJournal` go
  to `CastController.seed*` (internal).

## 8. Tests

- `stream/`:
  - `HttpServerTest`: ranges, HEAD, tokens, CORS, keep-alive, HTTP/1.0, LAN filter, live streams, WebSocket;
  - `MediaServingTest`: a phone video read as a TV reads it (HEAD, a GET left early, a suffix range, ranges on one
    keep-alive connection, 416), parallel ranges while a connection stalls, the DLNA headers in-process, what the
    journal is told, and a 50 MB file's loopback throughput above 60 MB/s (directly and under a DLNA lease);
  - `BitstreamTest`, `TsMuxerTest`, `Fmp4MuxerTest`, `HlsTest` (structure, packet by packet and box by box);
  - `FfprobeValidationTest`: real x264 and AAC streams made by ffmpeg at test time, muxed to TS, fMP4 and HLS (TS and
    fMP4 segments), then decoded by ffmpeg and counted by ffprobe. It is skipped when ffmpeg is missing.
- `capture/`: `FrameBusTest`, `QualityPolicyTest`, `BlackFrameDetectorTest`.
- `cast/`: `CastControllerTest`. A fake protocol and host drive consent, PIN, cancel, failure, loss and backoff,
  retry by hand, end by the TV or the system, pause, protected content, stats, sound permission, and media. Fake
  Google Cast, AirPlay and DLNA on one TV drive the fallback: Cast refused then AirPlay mirrors (and reconnects
  through AirPlay), every protocol fails with one message, no loop after `Unreachable`, `startMirroring` refused,
  no fallback when the code screen is closed, cancel during the fallback, a code on the second protocol, media
  falling back to DLNA (Cast skipped for the next item) and a file no protocol can play. The capture survives a
  fallback, a capture that died is reported rather than fallen back from, an old session's slow (or hanging) teardown
  never stops the new one, and the lease's address and URLs reach the journal. `CastJournalTest`: bounded,
  newest first, error names and details, the copied text. `ServeJournalTest`: requests over loopback, first of each
  kind in full, then summaries; a live body when it opens and ends. `stream/LocalServerTest`: the address picked.
- Screenshots: `SettingsScreenshotTest` adds the « Journal technique » page (seeded, light and dark, and empty).
