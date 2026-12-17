# Google Cast research for Allcast (Android, Kotlin/Compose, minSdk 31)

Researched 2026-12-11. Labels used throughout:

- **VERIFIED**: a primary source says so (Google docs, the Google Maven artifact itself, Chromium/Open Screen source, or the source code of the project being described).
- **LIKELY**: secondary sources, consistent reports, or an inference from primary sources that was not tested on a device.
- **UNKNOWN**: no reliable source found. Test on real hardware.

---

## 0. Executive summary

| Question | Answer | Status |
|---|---|---|
| Latest Android Cast sender | `com.google.android.gms:play-services-cast-framework:23.0.0`, released 2026-10-19. It depends on `androidx.mediarouter:mediarouter:1.9.0-beta01`, and mediarouter `1.9.0` stable followed on 2026-11-18. The AAR declares minSdk 24. | VERIFIED |
| Own device picker with the official SDK | Supported. Run your own `MediaRouter` discovery, map each `RouteInfo` to a device with `CastDevice.getFromBundle(route.extras)`, match on `getInetAddress()` (or `getDeviceId()`), then call `MediaRouter.selectRoute(route)`. `SessionManager` then starts the `CastSession`. | VERIFIED (API and docs), LIKELY (id equals TXT `id`) |
| Connect by IP only with the official SDK | Not possible. There is no public API to build a `CastDevice` from an address. Routes come only from Play services discovery. | VERIFIED (no such API in the reference) |
| No Google Play services | The Cast framework is a thin client over a GMS "dynamite" module. Without GMS, `CastContext.getSharedInstance(ctx, executor)` fails (`ModuleUnavailableException`) and no Cast routes appear. microG has a partial re-implementation. | VERIFIED / LIKELY |
| Default Media Receiver (`CC1AD845`) | Plays MP4/H.264/AAC, MP3, WebM/VP8/VP9, Ogg, WAV, MPEG-TS, HLS, DASH, and JPEG/PNG/WebP/GIF/BMP images (images shown at up to 1280x720). Google says media "may be served over HTTP". It cannot queue images. No CORS needed for progressive files; CORS needed for HLS/DASH. | VERIFIED |
| Mixed content on Cast receivers | Chromium's Cast shell always allows mixed content (`allow_mixed_content = true`) and forces Local Network Access to "allow". The Fuchsia Cast runner (Nest Hub) sets `allow-running-insecure-content` and `disable-mixed-content-autoupgrade`. So `http://` XHR/fetch and `ws://` to a LAN IP from an HTTPS receiver are allowed. | VERIFIED in open-source Cast shell code; LIKELY on shipping firmware (test it) |
| Mirroring via custom receiver | (a) MSE fed by `ws://` works on every Cast device, latency about 0.2 to 1 s (UNKNOWN until measured). (b) WebRTC is the lowest-latency custom-receiver option but is documented only on Chromecast with Google TV and Nest displays. (c) LL-HLS/HLS is 2 to 10 s and not suitable for interactive mirroring. **Of the three, use (a) MSE over WebSocket.** | mixed, see section 3 |
| Better mirroring option (not in the question list) | **Cast Streaming**, the RTP/UDP protocol Chrome and Android use, to Google's built-in mirroring receiver app `0F5096E8`. It needs no custom receiver, no console registration, and no $5 fee. Latency is about 100 to 400 ms and it works on classic Chromecasts too. It needs our own CASTV2 client plus a Cast RTP/RTCP/AES-CTR sender. Open Screen (BSD) is the reference implementation, and several 2025-26 open-source projects already do this. | VERIFIED (protocol and app IDs in Open Screen); LIKELY (works from third-party senders, per multiple projects) |
| Developer Console | Go to https://cast.google.com/publish. The account costs a one-time, non-refundable **US$5**. Choose Add New Application, then Custom Receiver, and give an HTTPS URL (GitHub Pages works) to get an 8-hex-digit App ID. Register test devices by serial number, wait 15 minutes, then reboot them. Unpublished apps run only on registered devices. Publishing has no documented review. | VERIFIED |
| Own CASTV2 implementation | Feasible and well trodden: VLC (C++), pychromecast 14.1.1 (Nov 2026), go-chromecast, and the Kotlin ScreenCast app. It gains connect-by-IP, no GMS, no Google SDK telemetry, and access to Cast Streaming. It loses Output Switcher/system integration and Google's built-in device authentication (we can re-implement it), and brings ToS/branding questions. | VERIFIED / LIKELY |

**Overall recommendation** (details in section 6). Build our own small CASTV2 client in Kotlin and use it for all Cast devices:

- **Photos, videos and music** (removed from the app since, see §2): the Default Media Receiver (`CC1AD845`), loading `http://<phone-ip>:<port>/...` from our local server.
- **Mirroring:** Cast Streaming to `0F5096E8`.
- **Fallback for devices that refuse `0F5096E8`:** an MSE-over-WebSocket custom receiver.

This route works by IP and on non-GMS phones. It sends nothing to Google from the phone. On the TV, the device still fetches Google's receiver apps; that is inherent to the protocol. It also avoids the Cast SDK's terms, which require the official Cast button (5.1.1) and forbid letting senders cast without the SDK (3.4.2).

The official Cast SDK becomes an optional extra rather than the foundation. It is worth keeping only if we want Output Switcher/system-UI integration on GMS phones. If we keep it, we accept its analytics logger (section 1.6) and the cast-button rule.

---

## 1. Cast SDK for Android (sender)

### 1.1 Versions (VERIFIED)

- From `https://dl.google.com/android/maven2/com/google/android/gms/play-services-cast-framework/maven-metadata.xml`, the newest version is **23.0.0** (lastUpdated 2026-10-19). Earlier versions: 22.3.1 (2026-04-07), 22.3.0 (2026-02-11), 22.2.0 (2025-10-20), 22.1.0 (2025-05-12), 22.0.0 (2024-10-28).
- Release notes (https://developers.google.com/cast/docs/release-notes) for Android Sender 23.0.0:
  - depends on `androidx.mediarouter:mediarouter:1.9.0-beta01`
  - deprecates `PrecacheManager` / `CastContext#getPrecacheManager()`
  - `MediaMetadata` now exports all metadata keys to the receiver
- 22.3.0 added `CastOptions.Builder#setShowSystemOutputSwitcherOnCastIconClick(...)` (Android 13+). 22.1.0 added support for MediaRouter `RouteInfo#connect()/disconnect()` and `setMediaTransferRestrictedToSelfProviders`.
- `androidx.mediarouter:mediarouter` **1.9.0** stable is on Google Maven (lastUpdated 2026-11-18). There is no Compose artifact in `androidx.mediarouter` (only `mediarouter` and `mediarouter-testing`).
- The 23.0.0 POM pulls in:
  - `play-services-cast:[23.0.0]`, `play-services-base:18.11.0`, `play-services-basement:18.12.0`
  - `androidx.media:media:1.6.0`, `androidx.appcompat:1.0.0`, `androidx.fragment:1.1.0`, `androidx.recyclerview`
  - **`com.google.android.datatransport:transport-api/transport-runtime/transport-backend-cct`**, Google's logging transport (see 1.6)
- The AAR manifest: `minSdkVersion 24`, permissions `ACCESS_NETWORK_STATE` and `FOREGROUND_SERVICE`, `<queries><package android:name="com.google.android.gms.policy_cast_dynamite"/></queries>`, `MediaIntentReceiver`, and `ReconnectionService`.

```kotlin
// build.gradle.kts
implementation("com.google.android.gms:play-services-cast-framework:23.0.0")
implementation("androidx.mediarouter:mediarouter:1.9.0")
```

### 1.2 CastOptionsProvider and CastContext (VERIFIED)

Source: https://developers.google.com/cast/docs/android_sender/integrate and the `CastContext` reference.

- Implement `OptionsProvider`. `getCastOptions(context)` returns `CastOptions`, and `getAdditionalSessionProviders` may return `null`.
- Declare it in the manifest as `<meta-data android:name="com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME" android:value="...CastOptionsProvider"/>`.
- `setReceiverApplicationId(...)` both filters discovery and selects what gets launched. For the DMR use `CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID` (= `"CC1AD845"`, VERIFIED in the `CastMediaControlIntent` reference).
- Initialise with `CastContext.getSharedInstance(context, executor)`, which returns `Task<CastContext>`. It "can fail with `ModuleUnavailableException` when the SDK can't load its internal Cast module". The synchronous `getSharedInstance(Context)` throws `IllegalStateException` for setup errors. All `CastContext` calls must run on the main thread.
- `castContext.mergedSelector` gives the `MediaRouteSelector` the framework uses. `castContext.setReceiverApplicationId(id)` switches app IDs at runtime and ends any active session if the ID changes.

```kotlin
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder()
            .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setStopReceiverApplicationWhenEndingSession(true)
            .setCastMediaOptions(
                CastMediaOptions.Builder()
                    // we post our own MediaSession notification -> keep or disable the SDK one
                    .setNotificationOptions(null)
                    .build()
            )
            .build()
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
```

### 1.3 Our own picker: programmatic route selection (VERIFIED for API and docs)

The Cast docs (https://developers.google.com/cast/docs/android_sender/advanced, "Managing Session Lifecycle") say:

- "SessionManager listens to Android MediaRouter route selection state changes to start, resume and end sessions."
- Custom Cast dialogs must "call `MediaRouter.selectRoute(MediaRouter.RouteInfo)` when a user selects a device" and "`MediaRouter.unselect(int)` when the user stops casting".
- A custom chooser must handle the zero-devices state.

So a Compose picker is an officially supported pattern:

```kotlin
val router = MediaRouter.getInstance(appContext)
val selector = CastContext.getSharedInstance()!!.mergedSelector!!   // or categoryForCast(appId)

val cb = object : MediaRouter.Callback() {
    override fun onRouteAdded(r: MediaRouter, route: MediaRouter.RouteInfo) = publish()
    override fun onRouteChanged(r: MediaRouter, route: MediaRouter.RouteInfo) = publish()
    override fun onRouteRemoved(r: MediaRouter, route: MediaRouter.RouteInfo) = publish()
}
// while our picker is visible:
router.addCallback(selector, cb, MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY)

fun castRoutes() = router.routes.filter { !it.isDefaultOrBluetooth && it.matchesSelector(selector) }

fun selectByAddress(addr: InetAddress) {
    val route = castRoutes().firstOrNull { CastDevice.getFromBundle(it.extras)?.inetAddress == addr }
    route?.let { router.selectRoute(it) }    // SessionManager -> CastSession
}
// stop: router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
```

- `CastDevice` (https://developers.google.com/android/reference/com/google/android/gms/cast/CastDevice) offers:
  - `getFromBundle(Bundle)`, `getDeviceId()`, `getInetAddress()` (`getIpAddress()` is deprecated), `getServicePort()`
  - `getFriendlyName()`, `getModelName()`, `hasCapability(CAPABILITY_VIDEO_OUT=1 | AUDIO_OUT=4 | MULTIZONE_GROUP=32 ...)`
  - `isOnLocalNetwork()`, `isSameDevice()`
- **Matching our NSD results to routes:** match primarily on `getInetAddress()`, which is VERIFIED to exist. Whether `getDeviceId()` equals the mDNS TXT `id` value is LIKELY, not VERIFIED. microG's re-implementation builds `CastDevice` from TXT `id` (https://raw.githubusercontent.com/microg/GmsCore/master/play-services-cast/core/src/main/java/org/microg/gms/cast/CastMediaRouteProvider.java), and Open Screen calls TXT `id` the device's unique ID. Our NSD list and the SDK's route list come from two separate discoveries, so a device can appear in one before the other. Show our list, and if no matching route exists yet, keep discovery running and wait.
- **Compose:** there is no Compose Cast button (VERIFIED: no artifact). Use `AndroidView { MediaRouteButton(it).also { b -> CastButtonFactory.setUpMediaRouteButton(it, b) } }`; the host must be a `FragmentActivity`. Expose `SessionManagerListener` / `RemoteMediaClient.Callback` as a `callbackFlow`/`StateFlow` for Compose.
- **ToS constraint (VERIFIED):** the Cast SDK Additional Developer Terms (https://developers.google.com/cast/docs/terms) clause 5.1.1 says "Your application must use the cast button available in the Get Started guide as the button users press to initiate a Cast session". 5.1.2 says it must be top-level, not in a drop-down menu, and 5.1.3 says it must appear on all pages with castable content.
  - So "no Cast button at all" is not allowed **if we use the SDK**.
  - The compliant way to keep our own picker is to show the official `MediaRouteButton` and give it a custom `MediaRouteDialogFactory` that opens our Compose picker, which then calls `selectRoute`.
  - Clause 3.4.9 also requires reasonable compliance with the Cast Design Checklist.

### 1.4 Connect by IP only (VERIFIED: not possible with the official SDK)

- The `CastDevice` reference lists no public constructor and no factory that takes an address. Instances come only from `getFromBundle` on a route that Play services' discovery produced.
- The SDK docs describe only discovery-based flows. Discovery troubleshooting (https://developers.google.com/cast/docs/discovery) treats a working mDNS network as a prerequisite.
- So a manual "Add by IP" for networks that block multicast (guest Wi-Fi, VLANs, AP isolation) cannot use the official SDK. It needs our own CASTV2 client (section 5).

### 1.5 Phones without Google Play services (VERIFIED / LIKELY)

- The framework AAR queries the package `com.google.android.gms.policy_cast_dynamite`. The Cast implementation is a dynamically loaded GMS module, and discovery runs inside GMS (`CastMediaRouteProviderService`). (VERIFIED from the AAR manifest.)
- Without GMS (Huawei/HMS, Amazon Fire, de-Googled ROMs):
  - `getSharedInstance(ctx, executor)` fails with `ModuleUnavailableException` (VERIFIED in the reference).
  - No Cast routes appear in MediaRouter (LIKELY).
  - The app must check `GoogleApiAvailability.isGooglePlayServicesAvailable()` and hide or replace Cast-via-SDK.
- microG (e.g. /e/OS) ships its own `CastMediaRouteProvider`/`CastDeviceControllerImpl` built on `su.litvak.chromecast` (chromecast-java-api-v2). That is partial and not a dependable target (LIKELY).
- GrapheneOS with sandboxed Google Play behaves like a GMS phone (LIKELY).

### 1.6 Privacy note: SDK telemetry (VERIFIED code presence, LIKELY behaviour)

Decompiling the 23.0.0 AAR shows:

- class `com.google.android.gms.internal.cast.zzj` creates a `com.google.android.datatransport.Transport` with log source **`CAST_SENDER_SDK`**, `Encoding` `proto`, through `CCTDestination`
- `SharedPreferences` keys such as `analytics_session_id`, `receiver_metrics_id`, `device_model_name`, `device_capabilities`, `application_id`
- a check named `AnalyticsConsent`

The CCT backend posts to Google's Firebase logging endpoint. We could not determine which user setting `AnalyticsConsent` maps to. Using the official framework therefore very likely sends Cast session analytics to Google, beyond what the Cast protocol itself needs. That conflicts with the "no tracking" rule and should be flagged to the product owner.

### 1.7 Android 17 local network permission: affects every option (VERIFIED)

https://developer.android.com/privacy-and-security/local-network-permission:

- For apps with targetSdk 37 (Android 17), the **`ACCESS_LOCAL_NETWORK`** runtime permission (group `NEARBY_DEVICES`) is required for these local-network operations:
  - outgoing TCP and **accepting incoming TCP**
  - UDP unicast, multicast and broadcast, in both directions
  - `NsdManager`
- Cast apps that use Output Switcher as their picker do not need it. That exemption does not help us, because the TV must connect to **our HTTP server** (incoming TCP) and we run our own mDNS/SSDP.
- **Conclusion:** Allcast must declare and request `ACCESS_LOCAL_NETWORK` whatever the Cast approach. Because the official SDK no longer saves us that prompt, it loses one of its advantages.

---

## 2. Default Media Receiver (`CC1AD845`) for photos, videos and music

> **Removed from the app (December 2026, the owner's decision):** Allcast casts the screen only. Media casting (photos,
> videos and music through the Default Media Receiver) is gone, and a photo or a video goes to the TV by mirroring.
> This section, and what sections 0 and 6 say of the Default Media Receiver, are kept for the record.

### 2.1 What it is (VERIFIED)

From https://developers.google.com/cast/docs/web_receiver: a prebuilt receiver hosted by Google. It "does not require you to register with the Google Cast SDK Developer Console" and "you cannot customize any of the UI". The Styled Media Receiver is the same thing with your CSS, and needs registration.

### 2.2 Supported media (VERIFIED, https://developers.google.com/cast/docs/media)

- **Images:** APNG, BMP, GIF, JPEG, PNG, WebP. They have a "display size limitation of 720p (1280x720)", so downscale on the phone to at most 1280x720 for the DMR.
- **Containers:** MP2T, MP3, MP4, OGG, WAV, WebM.
- **Video codecs** by device:

| Device | H.264 | Other codecs |
|---|---|---|
| Chromecast 1st/2nd gen | High@4.1 (1080p30 / 720p60) | VP8 |
| Chromecast 3rd gen | High@4.2 (1080p60) | VP8 |
| Ultra | 1080p60 | HEVC and VP9 to 4K60 |
| Chromecast with Google TV | High@5.1 | HEVC Main/Main10 and VP9 Profile 2 to 4K60 |
| Google TV Streamer | High@5.2 | adds AV1 Main@5.1 |
| Nest Hub | High@4.1 (720p60) | VP9 |

  HEVC is "not supported on Transport Stream containers". **H.264 High@4.1 in MP4 with AAC-LC is the safe universal target.**
- **Audio:** the page lists FLAC (up to 96 kHz/24-bit), HE-AAC, LC-AAC, MP3, Opus, Vorbis and WAV (LPCM) explicitly for Chromecast Audio and Google Home/Mini.
  - FLAC on video Chromecasts and TVs is not documented. It is LIKELY to work because Chromium has a FLAC decoder, but it is UNKNOWN per device. A bare `.flac` container is not in the container list.
  - To stay honest, probe and, if needed, decode FLAC with `MediaCodec` and serve WAV/LPCM or AAC.
- **Streaming protocols:** progressive download, HLS (AES-128, SAMPLE-AES), DASH and Smooth Streaming. DRM needs a custom receiver.
  - HLS defaults to TS. CMAF/fMP4 needs the segment format set: `MediaInfo.Builder.setHlsSegmentFormat()` / `setHlsVideoSegmentFormat()`.
  - Web Receiver 3.0.0150/0156 (2026) made **Shaka the default HLS player** (release notes). The `CastReceiverOptions` reference still says `useShakaForHls` defaults to false, so the documentation is inconsistent here.

### 2.3 `http://` media from the phone's LAN server (VERIFIED)

- From https://developers.google.com/cast/docs/registration: "Although the Web Receiver app must be served over SSL (HTTPS) when published, **the content loaded on the Web Receiver app may be served over HTTP.**"
- Why that works in the runtime (VERIFIED in Chromium source):
  - `chromecast/browser/cast_web_contents_impl.cc` contains: "Always allow mixed content (https and http in the same page) for cast", then `content_settings->allow_mixed_content = true;`
  - `chromecast/browser/cast_content_browser_client.cc` returns `LocalNetworkAccessRequestPolicyOverride::kForceAllow` from `ShouldOverrideLocalNetworkAccessRequestPolicy`, with the comment "Some Cast apps hosted over HTTP needs to access the local network so that media can be streamed from a local media server." So Chrome's new Local Network Access prompts and Private Network Access preflights do not apply.
  - The Fuchsia Cast runner (`fuchsia_web/runners/cast/cast_runner.cc`, Nest Hub) passes `allow-running-insecure-content` and `disable-mixed-content-autoupgrade`.
  - The same `chromecast/` code has `IS_ANDROID` branches; that build is the "Chromecast built-in" app on Google TV/Android TV.
  - Shipping firmware is built from Google-internal branches, so treat this as LIKELY for every device and confirm on a Chromecast gen 3, a Chromecast with Google TV and a Google TV Streamer.
- **Real-world corroboration:** VLC's Chromecast module launches `CC1AD845` and serves the stream from its own HTTP server on port 8010 (VERIFIED in `modules/stream_out/chromecast/chromecast.h`). ScreenCast serves HLS to the DMR from `http://<phone-ip>:<port>/c/<token>/stream.m3u8` (README).

### 2.4 Server requirements on our side

- **Range requests (VERIFIED, Chromium `resource_multi_buffer_data_provider.cc`):** the media stack sends `Range:` headers. It treats `206 Partial Content` or `Accept-Ranges: bytes` as range support and needs it for seeking in progressive files. Implement `Range`, `206`, `Content-Range`, `Accept-Ranges: bytes`, `HEAD`, and correct `Content-Type`.
- **CORS (VERIFIED, https://developers.google.com/cast/docs/web_receiver/basic):** "Streaming protocols fetch content with XMLHttpRequest", so HLS/DASH playlists and segments and subtitles (WebVTT) need `Access-Control-Allow-Origin` (use `*`, plus `Access-Control-Allow-Headers: Range` if ranges are used). Progressive `<video src>` playback does not need CORS (LIKELY; it is standard browser behaviour).
- **Capability URLs:** bind to the Wi-Fi interface only and use random per-session tokens in paths, as ScreenCast does.

### 2.5 Messages, metadata, queue, seek, volume, status (VERIFIED)

The media protocol (https://developers.google.com/cast/docs/media/messages) runs on namespace `urn:x-cast:com.google.cast.media`.

- **Commands:** `LOAD` (`media`, `autoplay`, `currentTime`), `PAUSE`, `PLAY`, `SEEK` (`currentTime`, `resumeState` `PLAYBACK_START|PLAYBACK_PAUSE`), `STOP`, `GET_STATUS`, `VOLUME` (`volume.level` 0..1, `muted`).
- **`MediaInformation`:** `contentId` (max 1k, usually the URL; CAF also accepts `contentUrl`), `streamType` (`NONE|BUFFERED|LIVE`), `contentType` (MIME), `metadata`, `duration`.
- **Metadata types:** `metadataType` 0 Generic (`title`, `subtitle`, `images`), 1 Movie, 2 TvShow, 3 MusicTrack (`title`, `artist`, `albumName`, `albumArtist`, `trackNumber`, `images`...), 4 Photo (`title`, `artist`, `location`, `width`, `height`, `creationDateTime`). `images` is a list of `{url, width, height}`, which can also be `http://` on our server.
- **Status:** `MEDIA_STATUS` is broadcast with `mediaSessionId`, `playerState` (`IDLE|PLAYING|BUFFERING|PAUSED`), `idleReason` (`CANCELLED|INTERRUPTED|FINISHED|ERROR`), `currentTime`, `supportedMediaCommands`, `volume`. Errors: `LOAD_FAILED`, `LOAD_CANCELLED`, `INVALID_PLAYER_STATE`, `INVALID_REQUEST`.
- **SDK equivalents** (`RemoteMediaClient` reference):
  - `load(MediaLoadRequestData)` (the older `load(MediaInfo, ...)` overloads are deprecated)
  - `queueLoad(items, startIndex, repeatMode, playPosition, customData)`, `queueInsertItems`, `queueNext/Prev`
  - `seek(MediaSeekOptions)`, `setStreamVolume(double)`, `setStreamMute`
  - `registerCallback(Callback)`, `addProgressListener(listener, periodMs)`, `getApproximateStreamPosition()`
  - Device (master) volume uses `CastSession.setVolume`, which is the receiver namespace `SET_VOLUME`.
- **Queue:** the CAF queue (`QUEUE_LOAD`, `QUEUE_INSERT`...) works for audio and video in the DMR. Per the react-native-google-cast docs (secondary), the DMR and Styled receivers "do not support a queue of images", and a 2018 report shows a four-image queue displaying only one image. So a photo slideshow on the DMR has to be phone-driven: one `LOAD` per photo. It is LIKELY that the DMR idles out after several minutes on a still photo. A Google Issue Tracker report (282046056, only partly readable without sign-in) says about 10 minutes on Chromecast with Google TV; work around it by re-sending.

---

## 3. Screen mirroring through a CUSTOM Web Receiver

### 3.1 Platform facts that apply to all three options

- **`ws://` and `http://` to the phone's LAN IP from the HTTPS-hosted receiver:** allowed. Same evidence as 2.3: in Chromium's Cast shell, `allow_mixed_content = true` and LNA is `kForceAllow`. Blink's `MixedContentChecker::IsWebSocketAllowed` asks the content-settings client, which then permits it. VERIFIED in open-source code, LIKELY on shipping devices. **Make "ws:// from receiver to phone" the first thing we test on real hardware.** If it fails on some firmware, the fallback is `wss://` with a self-signed certificate, which would not be trusted, so that is not a real fallback. The real fallback is the Cast message channel (64 KiB per message, JSON/base64 only from the Android SDK), which is too slow for video.
- **Receiver boilerplate (VERIFIED):**
  - Load `//www.gstatic.com/cast/sdk/libs/caf_receiver/v3/cast_receiver_framework.js`. Google says "Do not self-host".
  - Start with `cast.framework.CastReceiverContext.getInstance().start(options)`.
  - Relevant `CastReceiverOptions` (reference):
    - `customNamespaces` (map namespace to `MessageType.JSON`)
    - `disableIdleTimeout` ("intended only for non-media apps"; without it CAF closes an app with no media-element playback after about 5 minutes, per the ScreenCast receiver comments)
    - `maxInactivity` (sender heartbeat, minimum 5 s, default 10 s)
    - `skipPlayersLoad` (skip MPL and Shaka when we drive MSE or WebRTC ourselves)
  - Custom messages use `context.addCustomMessageListener('urn:x-cast:<our.ns>', cb)`.
- **Message size:** CASTV2 frames are limited to 65,536 bytes of body (Open Screen `message_framer.cc`, `kMaxBodySize = 65536`).
- **ToS:** a custom receiver must include burn-in protection (clause 3.4.4) and must not store data persistently on the receiver (3.4.10).

### 3.2 Option (a): MSE fed by a WebSocket from the phone

- **How it works:** the phone encodes H.264 with `MediaCodec` (low-latency mode) and audio as AAC or Opus. It packages each access unit as a short fMP4 fragment (`moof`+`mdat`, one frame per fragment), or sends Annex-B and muxes in JS (jMuxer-style). The receiver opens `new WebSocket("ws://<phone-ip>:<port>/m/<token>")`, uses `MediaSource` + `SourceBuffer.appendBuffer()` in `"sequence"` mode, keeps the buffer to about 100 to 300 ms, and catches up by seeking to the live edge or nudging `playbackRate`. Signalling (phone IP, port, token) arrives over a custom Cast namespace when the session starts.
- **Device support:** every Cast receiver. CAF's own players are MSE-based, so MSE is present everywhere (LIKELY with near certainty).
- **Latency:** no Cast-specific measurement found (UNKNOWN). Desktop jMuxer/MSE reports range from about 0.1 s to about 1 s. Expect about 200 to 700 ms on TV hardware: TV decoders and the Cast media backend add buffering, and keyframe bursts add jitter. Measure it.
- **Pros:** reuses our existing MediaCodec/AudioPlaybackCapture pipeline. The same receiver code doubles as our "web browser" receiver. It needs no extra native libraries.
- **Cons:** we must write fMP4 muxing and live-edge control. MSE was not designed for real time, so it has no packet-loss concealment. It depends on the mixed-content behaviour above.

### 3.3 Option (b): WebRTC, with signalling over a custom Cast namespace

- **How it works:** SDP offer/answer and trickle ICE (host candidates only, `iceServers: []`) travel as JSON on `urn:x-cast:<our.ns>`. Media flows over SRTP/UDP. This is exactly ddagunts/ScreenCast's WebRTC mode (Apache-2.0; namespace `urn:x-cast:io.github.ddagunts.screencast.webrtc`; receiver in `receiver/receiver.js`). Its README claims "sub-second" latency.
- **Device support:** Google's own Home developer docs state "WebRTC is currently supported on the Google Nest Smart Display and Chromecast with Google TV devices" (https://developers.home.google.com/cloud-to-cloud/traits/camerastream). The classic-chromecast-caster README says custom-receiver WebRTC "works only on Google TV and Nest displays, not classic pucks". So **classic Chromecast gen 1–3 and Ultra are LIKELY unsupported**, and TVs with Chromecast built-in are UNKNOWN.
- **Latency:** LIKELY about 100 to 300 ms where supported.
- **Pros:** real-time transport with jitter buffer, NACK and PLI, so it handles Wi-Fi loss well.
- **Cons:**
  - On the phone it needs libwebrtc (about 18 MB per ScreenCast) plus custom capture and audio-device plumbing for MediaProjection and AudioPlaybackCapture.
  - Codec negotiation (H.264 vs VP8) varies by TV.
  - Chrome's mDNS-obfuscated (`.local`) host candidates on the receiver may need handling (UNKNOWN).
  - It does not cover classic Chromecasts.

### 3.4 Option (c): Low-latency HLS or fMP4 through the CAF player

- **How it works:** the phone writes CMAF segments and partial segments and serves an LL-HLS playlist. A custom receiver sets `PlaybackConfig.shakaConfig` (VERIFIED property: merged into CAF's Shaka config), for example `streaming.lowLatencyMode`. The DMR cannot take such config.
- **Latency:**
  - plain HLS to the DMR: about **5 to 10 s** (ScreenCast README)
  - progressive live fMP4 over HTTP: about 0.5 to 0.8 s steady state on Google TV, but about 4 s to start (peters/horizon PR #1361, secondary)
  - LL-HLS with a custom receiver: LIKELY about 2 to 3 s at best (UNKNOWN on Cast hardware)
- **Pros:** works on all devices, uses the standard media pipeline, and the DMR variant needs no custom receiver.
- **Cons:** latency is unusable for interactive mirroring (UI, games, presentations with a pointer).

### 3.5 What existing apps and projects do

| Project | Approach | Latency claim | Source |
|---|---|---|---|
| ddagunts/ScreenCast (Android, Kotlin, Apache-2.0) | Own CASTV2 in pure Kotlin (TLS 8009, no Play services). Default: HLS to DMR `CC1AD845`. Optional: WebRTC custom receiver (App ID `9098830C`, or your own). | HLS 5–10 s; WebRTC "sub-second" | https://github.com/ddagunts/ScreenCast |
| RikvdReijen/classic-chromecast-caster (Windows) | **Cast Streaming** to `0F5096E8` on `urn:x-cast:com.google.cast.webrtc`; encrypted RTP; H.264 (NVENC/QSV/AMF) or VP8; Opus audio; HLS fallback | playout delay 60 ms default, adapted from RTCP | https://github.com/RikvdReijen/classic-chromecast-caster |
| peters/horizon PR #1361 (Rust) | **Cast Streaming** to `0F5096E8`; H.264 + AAC (ADTS needed); AES-128-CTR per frame; RTCP sender reports twice a second; NACK history 1 s | Playing after 0.6–1.2 s; receiver plays 100 ms behind; tested on Google TV and Sony BRAVIA | https://github.com/peters/horizon/pull/1361 |
| dabde/cast-mirror-rs (macOS) | **Cast Streaming** to any Cast receiver; WebRTC for browsers | about 100 ms (TV game mode) vs about 300 ms from Chrome | https://github.com/dabde/cast-mirror-rs |
| Chrome tab/desktop casting; Android system "Cast screen" | Cast Streaming via Open Screen. App IDs: `0F5096E8` (A/V), `85CDB22F` (audio-only); Android mirroring `674A0243`/`015B5861`, audio `8E6C866D` | Open Screen default target playout delay 400 ms | Open Screen `cast/common/public/cast_streaming_app_ids.h`, `cast/streaming/public/constants.h` |
| VLC | Own CASTV2 (C++), DMR `CC1AD845`, HTTP server on port 8010, transcodes when needed (no mirroring) | n/a | videolan/vlc `modules/stream_out/chromecast/` |
| Commercial "Screen Mirroring for Chromecast" apps | Undisclosed; typically custom receivers | UNKNOWN | – |

### 3.6 Cast Streaming to the built-in mirroring receiver (not in the question list, but the best mirroring option)

- **What it is:** the protocol Chrome and Android use. Its open reference implementation is **Open Screen** (`chromium.googlesource.com/openscreen`, BSD-3). The flow (VERIFIED, Open Screen `cast/docs/protocol_flow.md`):
  1. mDNS discovery
  2. TLS on 8009 + CASTV2
  3. `LAUNCH` app `0F5096E8`
  4. `OFFER`/`ANSWER` JSON on `urn:x-cast:com.google.cast.webrtc` (the Cast Streaming Control Protocol)
  5. RTP/RTCP over **UDP**
  6. `STOP`
- **OFFER** (key names VERIFIED in Open Screen `offer_messages.cc` and `message_fields.h`):
  ```json
  {"type":"OFFER","seqNum":1,"offer":{"castMode":"mirroring","supportedStreams":[
    {"index":0,"type":"audio_source","codecName":"aac","rtpProfile":"cast","rtpPayloadType":97,
     "ssrc":1001,"targetDelay":100,"aesKey":"<32 hex>","aesIvMask":"<32 hex>",
     "timeBase":"1/48000","channels":2,"bitRate":128000,"receiverRtcpEventLog":true},
    {"index":1,"type":"video_source","codecName":"h264","rtpProfile":"cast","rtpPayloadType":101,
     "ssrc":2001,"targetDelay":100,"aesKey":"<32 hex>","aesIvMask":"<32 hex>","timeBase":"1/90000",
     "maxFrameRate":"30000/1000","maxBitRate":8000000,"resolutions":[{"width":1920,"height":1080}]}]}}
  ```
  The **ANSWER** contains `udpPort`, `sendIndexes`, `ssrcs`, and optional `constraints`/`display` (VERIFIED key names in `answer_messages.cc`).
- **RTP details** (VERIFIED, `cast/streaming/impl/rtp_defines.h`):
  - Payload types 96 Opus, 97 AAC, 100 VP8, 101 H.264, 103 VP9, 104 AV1. "Some AndroidTV receivers require" audio PT 127 and video PT 96.
  - After the 12-byte RTP header there is a Cast header: K (key frame) bit, R (reference frame id present) bit, extension count, frame ID, packet ID, max packet ID.
  - Maximum packet size 1472 bytes over IPv4.
  - Frames are AES-128-CTR encrypted with the per-stream `aesKey`/`aesIvMask` (VERIFIED field names; the per-frame nonce derivation is described in horizon PR #1361).
  - RTCP carries sender reports, Cast feedback (ACK/NACK) and picture-loss requests.
- **Sender authentication:** none. The receiver does not authenticate the sender; only the sender optionally authenticates the receiver (Open Screen: "the sender authenticates that the receiver is an official Cast receiver device"). Third-party senders reach `0F5096E8` on classic Chromecasts, Google TV and Sony BRAVIA per three independent projects (LIKELY).
- **Latency:** `targetDelay` is set by the sender; projects run 60 to 100 ms. Expect about 100 to 300 ms glass-to-glass (LIKELY).
- **Cost:**
  - needs our own CASTV2 client (section 5), because the official SDK cannot drive another app's UDP media
  - clause 3.4.1 forbids launching "any application ... other than the application from which the user is trying to cast" through the SDK
  - plus an RTP packetizer, AES-CTR, RTCP handling and a retransmit buffer: about 2 to 4 kLOC of Kotlin, using Open Screen and the projects above as references
  - the protocol is not publicly specified by Google beyond Open Screen code, so Google could change receiver behaviour

### 3.7 Recommendation for mirroring

- **Among the three custom-receiver options, choose (a) MSE over WebSocket.** It is the only one that works on every Cast device, it reuses our H.264/AAC pipeline, it is shared with the browser receiver, and it has no native dependency. Add (b) WebRTC later only if measurements show MSE above about 500 ms on Google TV.
- **Overall, make Cast Streaming to `0F5096E8` the primary mirroring path.** It has the lowest latency, works on classic pucks, and needs no receiver hosting or console. Keep the MSE custom receiver as the fallback for any device that rejects `0F5096E8` or for features Cast Streaming lacks.
- Do not ship HLS-based "mirroring" as if it were real-time. If it is offered at all, label it as delayed (about 5 to 10 s), in line with the "never fake a feature" rule.

---

## 4. Google Cast SDK Developer Console: what the owner must do

Sources: https://developers.google.com/cast/docs/registration (VERIFIED unless marked).

1. **Create the developer account.** Sign in with a Google account at **https://cast.google.com/publish**, accept the Cast SDK terms, and pay the **US$5 one-time fee** ("The $5 developer account registration fee is non-refundable").
2. **Host the receiver.** Use a static HTML/JS site over HTTPS.
   - **GitHub Pages works**: it is HTTPS by default, e.g. `https://<user>.github.io/allcast-receiver/`.
   - "During development, the URL can use HTTP but when the app is published it has to use HTTPS."
   - "It's okay for your Web Receiver to be on an internal (NAT-registered) IP address, but not on localhost."
   - Load the CAF SDK from gstatic; do not self-host it.
   - The receiver page is fetched by the TV from the internet. That is inherent to Cast, and the TV also fetches Google's CAF script.
3. **Register the application.** Choose **Add New Application**, then the type:
   - **Custom Receiver:** your own HTML5 app with full control. This is what MSE/WebRTC mirroring and any custom UI (slideshow, burn-in protection) need.
   - **Styled Media Receiver:** Google's media player skinned with your CSS (HTTPS CSS URL). Media only, no custom logic, so it cannot do mirroring. It also cannot queue images.
   - (The console also offers Android TV receiver types for Cast Connect; not relevant here.)

   Enter the name and Receiver Application URL, then **Save**. The **Application ID** (8 hex characters) is shown; put it in `CastOptions.setReceiverApplicationId()` or in our own `LAUNCH`. In **Sender Details**, the Android package name is optional metadata.
4. **Register test devices.**
   - Choose **Add New Device** and enter the serial number and a description.
   - To read the serial: cast the console page to the device (it reads the serial aloud and shows it), or for Android TV use the *software (Cast) serial number*, which "changes when an ATV device is factory reset".
   - "Wait fifteen minutes" until the status reads *Ready for Testing*, then **reboot the device** by unplugging it.
   - Registered devices also allow remote debugging of the receiver with Chrome DevTools (LIKELY: CAF debugging docs, `chrome://inspect`).
5. **Unpublished vs published.**
   - Unpublished App IDs launch only on registered devices. Elsewhere, discovery filters the device out or `LAUNCH` fails.
   - "Publishing the application makes it available to all Cast devices worldwide."
   - Edits require **re-publishing**. Propagation time is not documented (UNKNOWN; reports suggest minutes).
6. **Publishing and review.** Fill in the required fields, click **Publish**, check the preview, and click **Publish** again. The documentation describes **no review process**. Google can de-register an app "with or without notice" (terms 2.4).
7. **Not needed for the DMR.** `CC1AD845` and Cast Streaming (`0F5096E8`) require **no** console registration and no fee. The console and fee are needed only if we ship a custom (or styled) receiver.

Legal and brand points for the owner (VERIFIED text, https://developers.google.com/cast/docs/terms; interpretation is not legal advice):

- 3.4.2: an app using the SDK "must not create a means by which applications can cast content to a Cast device without incorporating the Google Cast SDK".
  - A CAF-based custom receiver is "using the SDK". Driving it from our own non-SDK CASTV2 sender is a grey area and needs a decision from the owner or a lawyer.
  - DMR and Cast Streaming used from our own client involve no SDK use at all.
- 5.1.x: the official cast button is mandatory when the SDK is used. 5.3: the "Google Cast" phrase and badges may be used only under the UX guidelines.
- Without the SDK, avoid Google trademarks such as "Chromecast" and "Google Cast" in the app name or branding, and use descriptive wording like "works with Chromecast-enabled TVs" only after checking Google's brand rules.
- "AllCast" is also the name of a long-standing Android casting app by ClockworkMod (LIKELY). Run a trademark check.

---

## 5. Implementing CASTV2 directly (no Play services)

### 5.1 Protocol (VERIFIED unless marked)

Sources: Open Screen `cast/common/channel/proto/cast_channel.proto`, `message_framer.cc`, `message_util.h`; node-castv2 README; VLC source.

- **Discovery:**
  - mDNS `_googlecast._tcp.local`. TXT records include `id` (unique ID), `fn` (friendly name), `md` (model), `ca` (capabilities bitmask), `st`, `ve`. SRV gives the port: 8009 for single devices; Cast groups use other ports (LIKELY 32xxx).
  - We already do NSD.
  - Manual entry means simply `IP:8009`.
- **Transport:**
  - TLS to port 8009. The device presents a self-signed per-device certificate, so accept any certificate at the TLS layer and authenticate with device auth (below).
  - Each frame is a **4-byte big-endian length** followed by a protobuf `CastMessage`, with body at most **65,536 bytes**.
- **`CastMessage` (proto2, LITE):**
  - `protocol_version` (`CASTV2_1_0`=0)
  - `source_id` (e.g. `sender-0` or our random ID), `destination_id` (`receiver-0`, or the app's `transportId`, or `*`)
  - `namespace`, `payload_type` (`STRING`=0/`BINARY`=1), `payload_utf8`/`payload_binary`
  - optional `continued`/`remaining_length` for chunking
- **Namespaces:** `urn:x-cast:com.google.cast.tp.connection` (`CONNECT`/`CLOSE`), `...tp.heartbeat` (`PING`/`PONG`, about every 5 s; VLC sends a PING if none arrives within 6 s), `...tp.deviceauth`, `...receiver`, `...media`, plus `...webrtc` (Cast Streaming) and `...remoting`.
- **Minimal flow:**
  1. `CONNECT` to `receiver-0`
  2. `GET_STATUS` / `LAUNCH {appId:"CC1AD845", requestId}` on `...receiver`
  3. read `RECEIVER_STATUS.status.applications[0].transportId` / `sessionId`
  4. `CONNECT` to `transportId`
  5. send media `LOAD`
  6. track `MEDIA_STATUS`
  7. `STOP {sessionId}` on `...receiver` to quit the app
  8. `CLOSE`

  Device volume is `SET_VOLUME {volume:{level|muted}}` on `...receiver`. Status reason strings include `USER_PENDING_AUTHORIZATION` / `USER_NOT_ALLOWED` (Open Screen `message_util.h`), so some receivers can make a new sender wait for user approval (UNKNOWN which devices).
- **Device authentication:**
  - The sender sends `DeviceAuthMessage{challenge{sender_nonce, signature_algorithm, hash_algorithm}}` and the device returns `AuthResponse{signature, client_auth_certificate, intermediate_certificate[], crl}`.
  - The sender checks that the signature covers the TLS peer certificate and that the chain roots in Google's Cast root CAs (Open Screen `cast/sender/channel/cast_auth_util.h`, "certificate used to sign is rooted to a trusted CA").
  - This is optional for third-party senders: VLC and node-castv2 skip it, and receivers do not authenticate senders. We can implement it with the Open Screen root certificates (BSD) to resist spoofed "Chromecasts" on hostile networks.
  - **Allcast does it (2026-12, `protocol/googlecast/DeviceAuth.kt`, `CastCertPath.kt`, `CastRoots.kt`)**, as Chrome does, on every connection right after TLS and before CONNECT:
    - The challenge is Chrome's: a fresh 16-byte `sender_nonce` per connection, `hash_algorithm = SHA256`, `signature_algorithm` unset (PKCS#1 v1.5). Binary payload from `sender-0` to `receiver-0`.
    - Signed data: `response.sender_nonce || DER(the receiver's TLS certificate of this connection)`, RSASSA-PKCS1-v1_5 with the response's hash (absent: SHA1). The TLS certificate must be valid now and for at most 4 days more (`kMaxSelfSignedCertLifetimeInDays`).
    - Chain: device certificate + intermediates to one of the two roots Chrome and Open Screen trust, Cast Root CA (SHA-256 `809af147…d6ca`) and Eureka Root CA (`caf6d1e3…bc46`), with Open Screen's rules (key usage, basic constraints, path length, RSA ≥ 2048, critical extensions, SHA-1 allowed) and its long-term grace for old devices (dates only, certificates made for more than 5 years: checked at the earliest notAfter minus 7 days, up to 15 years). The audio-only policy `1.3.6.1.4.1.11129.2.5.2` is read. Name constraints and the Cast CRL are not checked (a chain with name constraints is "unverified", never refused).
    - A nonce in the answer that is not ours is refused (stricter than Chrome, which records it); a missing nonce is accepted, as in Chrome.
    - Policy: a positive failure ("forged") would refuse the device (`CastError.NotAuthentic`, no fallback); no answer, an `AuthError`, a reply that does not parse or a date failure is "unverified" and the cast goes on encrypted, not authenticated. After signs that the TV restarted (where the TLS certificate is no longer required), the device key proved earlier is required. **`DeviceAuth.ENFORCE` is off in the first build**: until a real receiver (the owner's Freebox Player Pop) has answered `deviceauth ok` in the technical journal, refusals are only written there as `deviceauth WOULD REFUSE`. UNVERIFIED on real hardware.
    - **Limit, even with `ENFORCE` on: it is not protection against an impostor.** Only a receiver that answers the challenge wrongly is refused. One that never answers (5 s), answers an `AuthError`, or closes the connection after the challenge is "unverified": on a first connection the cast goes on (in the closed case the connection is reopened once with no challenge at all), so an impostor gets past the check by simply not answering. Only a reconnection after signs of a restart (a device key expected) refuses "unverified". The UI therefore says the link is "encrypted", never "authenticated", and release notes must never call this check authentication or protection. Possible later step, once real receivers are seen to always answer: refuse "unverified" when `ENFORCE` is on, or at least for a receiver that answered deviceauth earlier in the run.

### 5.2 Open-source references (checked 2026-12)

| Library | Lang | Status | Notes |
|---|---|---|---|
| home-assistant-libs/pychromecast | Python | **Active**: 14.1.1 on PyPI, 2026-11-03, MIT | Most complete behavioural reference (media, groups, apps) |
| vishen/go-chromecast | Go | v0.3.4 (2025-04-21) | CLI and library; useful for message samples |
| vitalidze/chromecast-java-api-v2 | Java | 0.11.3 (2020); README: "work in progress... a lot of bugs"; Apache-2.0 | Used by microG; JVM-compatible but stale |
| thibauts/node-castv2 / castv2-client | JS | 0.1.10 / 1.2.0, unmaintained; MIT | Best concise protocol write-up in its README |
| VLC `modules/stream_out/chromecast` | C++ | Active (VLC) | Production-grade DMR control and HTTP streaming |
| ddagunts/ScreenCast | Kotlin (Android) | Active 2026; Apache-2.0; "vibe-coded and unchecked" | Pure-Kotlin CASTV2 on Android; HLS and WebRTC mirroring |
| Open Screen (Chromium) | C++ | Active; BSD-3 | Authoritative for CASTV2, device auth and **Cast Streaming** |

### 5.3 Feasibility, gains and losses

- **Feasibility:** high. The control plane is roughly 800 to 1,500 lines of Kotlin: `SSLSocket`, protobuf-lite (or hand-written proto encoding for the six fields), a coroutine reader/writer, a heartbeat, and a JSON model. Cast Streaming adds about 2 to 4 kLOC. All of it runs inside our foreground service.
- **Gains:**
  - **connect by IP / manual add**
  - works on **non-GMS phones**
  - **no Google SDK telemetry** from the phone (1.6)
  - full control of timeouts and reconnection
  - access to **Cast Streaming (`0F5096E8`)** for low-latency mirroring
  - one code path for every Android phone
  - no console or fee when we use only the DMR and Cast Streaming
- **Losses:**
  - no system **Output Switcher** or system-UI Cast integration, and no automatic session takeover between apps
  - we must build our own `MediaSession`, notification and lock-screen controls
  - no Google-maintained discovery quirks handling (groups, guest mode, IPv6, cloud-assisted discovery)
  - device-auth verification is ours to implement
  - Google can change undocumented receiver behaviour (Cast Streaming in particular)
  - no "Google Cast" branding rights (5.3)
  - grey-area ToS if paired with a CAF custom receiver (3.4.2)
  - We still need `ACCESS_LOCAL_NETWORK` on Android 17, but we need it anyway (1.7).

---

## 6. Recommended architecture (Cast part of Allcast)

1. **`CastV2Client` (Kotlin, own implementation)** used for every Cast device found by our NSD scan or entered by IP. Optionally verify device auth against the Open Screen Cast root CAs.
2. **Media casting:** launch the DMR `CC1AD845`, then `LOAD` `http://<wifi-ip>:<port>/<token>/<file>` from our local server.
   - Server must support `Range`/`206`, CORS for HLS, and correct MIME types.
   - Photos: phone-driven slideshow, one `LOAD` per photo, downscaled to 1280x720.
   - Audio: MP3/AAC directly; FLAC only after a device probe, otherwise transcode honestly.
   - Video: H.264/AAC MP4 directly; other codecs only where the device's capability table supports them, otherwise offer transcoding or report "not supported".
3. **Mirroring:** Cast Streaming to `0F5096E8`, with MediaProjection, H.264 from `MediaCodec` (low-latency, intra-refresh or short GOP, keyframe on PLI), AAC-LC or Opus from AudioPlaybackCapture, AES-128-CTR, Cast RTP/RTCP over UDP, and `targetDelay` of about 100 ms.
   - Fallback: a custom CAF receiver on GitHub Pages using MSE over `ws://`. This needs the console steps in section 4 and the $5 fee, and the 3.4.2 question must be resolved first.
4. **Official Cast SDK: optional and off by default.** Add it only if Output Switcher integration on GMS phones is judged worth its telemetry and Cast-button obligations. If added, use a `MediaRouteButton` with a custom dialog that opens our Compose picker and calls `selectRoute`.
5. **Validate on hardware before committing:** Chromecast gen 3, Chromecast with Google TV, Google TV Streamer, a Sony/TCL Google TV, and a Nest Hub. Test:
   - (i) `http://` media and images from the phone in the DMR
   - (ii) `ws://` from a custom receiver
   - (iii) `0F5096E8` launch plus H.264/AAC Cast Streaming
   - (iv) FLAC in the DMR
   - (v) DMR idle timeout on photos
   - (vi) end-to-end latency for each mirroring path

---

## 7. Sources

**Google Cast docs:**
- https://developers.google.com/cast/docs/release-notes
- https://developers.google.com/cast/docs/android_sender/integrate
- https://developers.google.com/cast/docs/android_sender/advanced
- https://developers.google.com/cast/docs/android_sender/output_switcher
- https://developers.google.com/android/reference/com/google/android/gms/cast/CastDevice
- https://developers.google.com/android/reference/com/google/android/gms/cast/framework/CastContext
- https://developers.google.com/android/reference/com/google/android/gms/cast/CastMediaControlIntent
- https://developers.google.com/android/reference/com/google/android/gms/cast/framework/media/RemoteMediaClient
- https://developers.google.com/android/reference/com/google/android/gms/cast/CastRemoteDisplayLocalService (Remote Display is deprecated and "will be removed")
- https://developers.google.com/cast/docs/media
- https://developers.google.com/cast/docs/media/messages
- https://developers.google.com/cast/docs/web_receiver
- https://developers.google.com/cast/docs/web_receiver/basic
- https://developers.google.com/cast/docs/web_receiver/streaming_protocols
- https://developers.google.com/cast/docs/reference/web_receiver/cast.framework.CastReceiverOptions
- https://developers.google.com/cast/docs/reference/web_receiver/cast.framework.PlaybackConfig
- https://developers.google.com/cast/docs/registration
- https://developers.google.com/cast/docs/terms
- https://developers.google.com/cast/docs/discovery

**Android and Google Home docs:**
- https://developer.android.com/privacy-and-security/local-network-permission
- https://developers.home.google.com/cloud-to-cloud/traits/camerastream

**Maven artifacts:**
- https://dl.google.com/android/maven2/com/google/android/gms/play-services-cast-framework/maven-metadata.xml
- `.../play-services-cast-framework/23.0.0/play-services-cast-framework-23.0.0.pom` and `.aar` (manifest and classes inspected)
- https://dl.google.com/android/maven2/androidx/mediarouter/mediarouter/maven-metadata.xml

**Chromium source:**
- https://chromium.googlesource.com/chromium/src/+/main/chromecast/browser/cast_web_contents_impl.cc (`allow_mixed_content = true`)
- https://chromium.googlesource.com/chromium/src/+/main/chromecast/browser/cast_content_browser_client.cc (LNA `kForceAllow`)
- https://chromium.googlesource.com/chromium/src/+/main/fuchsia_web/runners/cast/cast_runner.cc
- https://chromium.googlesource.com/chromium/src/+/main/third_party/blink/renderer/core/loader/mixed_content_checker.cc
- https://chromium.googlesource.com/chromium/src/+/main/third_party/blink/renderer/platform/media/resource_multi_buffer_data_provider.cc

**Open Screen source:**
- https://chromium.googlesource.com/openscreen/+/refs/heads/main/cast/docs/protocol_flow.md
- `.../cast/common/channel/proto/cast_channel.proto`
- `.../cast/common/channel/message_framer.cc`
- `.../cast/common/channel/message_util.h`
- `.../cast/common/public/cast_streaming_app_ids.h`
- `.../cast/streaming/public/offer_messages.cc`, `answer_messages.cc`, `constants.h`
- `.../cast/streaming/message_fields.h`
- `.../cast/streaming/impl/rtp_defines.h`
- `.../cast/sender/channel/cast_auth_util.h`

**Projects:**
- https://github.com/ddagunts/ScreenCast (and raw `receiver/receiver.js`)
- https://github.com/RikvdReijen/classic-chromecast-caster
- https://github.com/peters/horizon/pull/1361
- https://github.com/dabde/cast-mirror-rs
- https://github.com/thibauts/node-castv2
- https://github.com/vitalidze/chromecast-java-api-v2
- https://pypi.org/project/PyChromecast/ (14.1.1)
- https://proxy.golang.org/github.com/vishen/go-chromecast/@latest (v0.3.4)
- https://raw.githubusercontent.com/videolan/vlc/master/modules/stream_out/chromecast/chromecast.h
- https://raw.githubusercontent.com/microg/GmsCore/master/play-services-cast/core/src/main/java/org/microg/gms/cast/CastMediaRouteProvider.java

**Secondary:**
- https://react-native-google-cast.github.io/docs/guides/queueing
- https://dev.to/olly_08beff75f1fe547dcb92/how-a-web-page-can-stream-multi-gb-local-files-to-a-chromecast-without-uploading-them-27ip

---

## Skeptic review

Reviewed 2026-12-11 by a second agent. I tried to refute the claims that matter most for the architecture, using primary sources only: Google Maven artifacts (downloaded and unpacked), Google and Android docs (fetched), Chromium and Open Screen source (fetched from `chromium.googlesource.com` with `?format=TEXT`), and project source or READMEs. Verdicts:

- **CONFIRMED**: a primary source says so.
- **CORRECTED**: the core holds, but the report states it wrongly or too strongly.
- **UNCERTAIN**: no primary evidence either way.

### Verdicts

| # | Claim in the report | Verdict | Evidence and correction |
|---|---|---|---|
| 1 | `play-services-cast-framework` 23.0.0 (2026-10-19) is the newest. It depends on `mediarouter:1.9.0-beta01`; `mediarouter` 1.9.0 stable came out 2026-11-18; the AAR has minSdk 24. | CONFIRMED | `maven-metadata.xml`: `<latest>23.0.0</latest>`, lastUpdated `20261019172459`. The 23.0.0 POM lists `mediarouter 1.9.0-beta01`, `play-services-cast [23.0.0]`, `transport-api 3.0.0`, `transport-runtime 3.1.3` and `transport-backend-cct 3.1.3`. The AAR manifest has `minSdkVersion="24"`. The `mediarouter` metadata lists `1.9.0`, lastUpdated `20261118180326`. Release notes: "Android Sender 23.0.0 (October 19, 2026) ... depend on androidx.mediarouter:mediarouter:1.9.0-beta01". |
| 2 | A custom (Compose) device picker is officially supported through `MediaRouter.selectRoute()` / `unselect()`. | CONFIRMED | `cast/docs/android_sender/advanced` says: "call `MediaRouter.selectRoute(MediaRouter.RouteInfo)` when a user selects a device", "call `MediaRouter.unselect(int)` when the user stops casting", and the dialog "should properly handle the case of zero devices". The ToS cast-button duty (5.1.1 to 5.1.3) still applies. |
| 3 | You cannot connect by IP with the official SDK. | CONFIRMED (no public API) | The `CastDevice` reference lists no constructor and no builder. The only factory is `getFromBundle(Bundle)`. `CastDevice` is `Parcelable`, so a hand-built Parcel or a fake `MediaRouteProvider` route would be an unsupported hack; do not rely on it. microG builds a `CastDevice(id, name, host, port, ...)`, but only inside its own GMS re-implementation. |
| 4 | Without GMS, `getSharedInstance(ctx, executor)` fails with `ModuleUnavailableException` (marked VERIFIED). | CORRECTED to LIKELY | The reference says only that "ModuleUnavailableException could be thrown when the SDK fails to load the internal Cast module". It never names "no Google Play services" as the cause. The AAR does query `com.google.android.gms.policy_cast_dynamite`, so the inference is sound, but it is an inference. |
| 5 | The SDK has analytics telemetry: log source `CAST_SENDER_SDK` through the CCT transport, and an `AnalyticsConsent` check. | CONFIRMED, with additions | In the unpacked 23.0.0 `classes.jar`: `internal/cast/zzj` holds `CAST_SENDER_SDK`, `CCTDestination`, `ClientCastAnalytics`, and server flags `FLAG_CLIENT_ANALYTICS_ENABLED`, `FLAG_CLIENT_SESSION_ANALYTICS_ENABLED` and `FLAG_ANALYTICS_CONSENT_TIMEOUT_SECONDS`. `zzo` holds `analytics_session_id` and `receiver_metrics_id`. `zzcn` holds `AnalyticsConsent`, "get checkbox consent failed/timed out".<br>**Addition:** `transport-backend-cct 3.1.3` (`CCTDestination`) hides its endpoints as interleaved strings. They decode to `https://firebaselogging.googleapis.com/v0cc/log/batch?format=json_proto` and `https://firebaselogging-pa.googleapis.com/v1/firelog/legacy/batchlog`.<br>The "checkbox consent" wording suggests that `AnalyticsConsent` is the GMS "Usage & diagnostics" checkbox (LIKELY, not proven). Upload is also gated by server-side flags. |
| 6 | ToS: 5.1.1 to 5.1.3 (official cast button, top level, every page); 3.4.1 (do not launch any other app); 3.4.2 (no casting means without the SDK); 3.4.4 (burn-in); 3.4.10 (no persistent storage); 2.4 (de-registration). | CONFIRMED | Fetched `developers.google.com/cast/docs/terms`; each clause matches the quoted text. The page shows no "last updated" date. Whether 3.4.2 binds a non-SDK sender that drives a CAF receiver is still a legal question, as the report says. |
| 7 | Android 17: targetSdk 37 needs `ACCESS_LOCAL_NETWORK` (group `NEARBY_DEVICES`) for outgoing and incoming TCP, UDP and `NsdManager`. Output Switcher apps are exempt. So Allcast must request it whatever approach it takes. | CORRECTED (the facts hold; the conclusion is too absolute) | `local-network-permission` confirms the table (incoming TCP: "yes"), the Output Switcher exemption ("more guidance to come"), "dangerous" protection level, and that `<37` targets get an implicit grant.<br>**Missed:** `DiscoveryRequest.FLAG_SHOW_PICKER` / `FLAG_USER_APPROVED_ONLY` (T Extensions 22). The reference says: "If neither FLAG_NO_PICKER nor FLAG_SHOW_PICKER is set, the picker will be shown if the app does not have ACCESS_LOCAL_NETWORK". It also says: "Connections to IP addresses obtained this way don't require the ACCESS_LOCAL_NETWORK permission". So without the permission, `NsdManager` shows a system picker instead of failing.<br>The conclusion probably still holds: SSDP multicast has no picker, the TV's incoming HTTP fetch and Cast Streaming UDP may not be covered, and one picker per protocol is poor UX. Whether picker-approved hosts may also connect *to us* is **UNKNOWN**.<br>**Useful extra:** the permission is in the same group as `NEARBY_WIFI_DEVICES`, which Wi-Fi Direct/Miracast needs, and "if a user has already granted another permission in this group ... they won't be re-prompted". |
| 8 | DMR: "content ... may be served over HTTP"; images APNG/BMP/GIF/JPEG/PNG/WebP limited to 720p; the DMR cannot queue images; codec table. | CONFIRMED, and one item upgraded | The `registration` page quote is exact; it also says DMR apps need no registration. `cast/docs/media` matches: Ultra has H.264 High@4.2 and the TV Streamer has AV1 Main@5.1. FLAC is listed only for Chromecast Audio/Home/Home Mini.<br>**Upgrade:** "no image queue" is primary, not just secondary. Google's `android_sender/queueing` says "The Styled Media Receiver and Default Media Receiver do not support a queue of images; only a queue of audio or video streams is supported". |
| 9 | The Cast shell always allows mixed content and forces LNA allow, so `http://` fetch/XHR and **`ws://`** to the phone's LAN IP from an HTTPS receiver are allowed (VERIFIED in code, LIKELY on devices). The summary table states it flatly: "(a) MSE fed by `ws://` works on every Cast device". | CORRECTED: the code lines exist, the inference is weaker, and the summary overstates | Confirmed: `cast_web_contents_impl.cc:695-700` sets `allow_mixed_content = true`, and `cast_content_browser_client.cc:871-879` returns `kForceAllow`. But:<br>(1) Blink's WebSocket and fetch mixed-content check (`mixed_content_checker.cc`, `IsWebSocketAllowed`) starts from `settings->GetAllowRunningOfInsecureContent()` (pref, default false). It is then overridden only by the frame's `WebContentSettingsClient`.<br>(2) On Cast, that client (`chromecast/renderer/cast_content_settings_client.cc`, which returns `allow_insecure_content_` = true and disables auto-upgrade) is installed only when the platform enables the per-app feature `track_control_renderer_feature_use` (`feature_manager_on_associated_interface.cc:28-41`). That is set by Google-internal config we cannot see.<br>(3) The browser-side `CastWebViewDefault::ShouldAllowRunningInsecureContent` simply `return allowed_per_prefs;`.<br>(4) Cast has no worker content-settings client. A `ws://` opened **inside a Web Worker** probably falls back to the pref and is blocked. Newer Chromium has an LNA exemption for WebSockets (`IsWebSocketLNAAllowed`), but only behind `kLocalNetworkAccessChecksWebSockets`, which old firmware lacks. Open the socket on the main thread.<br>**Real-world evidence for fetch:** ScreenCast serves HLS to the HTTPS-hosted DMR from `http://<phone-ip>` (README), and HLS playlists are fetched with XHR/fetch, so active mixed content works on the devices its author used. No primary or real-world evidence was found for `ws://`. Keep it LIKELY, make it hardware test #1, and change the summary row from "works on every Cast device" to "expected to work; unverified". |
| 10 | Custom-receiver WebRTC is documented only on Chromecast with Google TV and Nest displays; classic pucks are LIKELY unsupported. | UNCERTAIN (the source is misapplied) | The quoted sentence ("WebRTC is currently supported on the Google Nest Smart Display and Chromecast with Google TV devices") is from the Google Home **CameraStream trait** doc. It describes Google's own camera playback, not `RTCPeerConnection` in third-party Web Receivers. On that page, the custom-receiver guidance covers only hls/dash/smooth/progressive. The only other support is the classic-chromecast-caster README, which asserts it without proof. No primary source either way, so this is UNKNOWN until tested. It does not change the recommendation. |
| 11 | Cast Streaming facts: app IDs `0F5096E8` / `85CDB22F` / Android `674A0243`, `015B5861`, `8E6C866D`; namespace `urn:x-cast:com.google.cast.webrtc`; OFFER/ANSWER; RTP payload types 96/97/100/101/103/104 with the AndroidTV hack 127/96; IPv4 max packet 1472; default playout delay 400 ms; CASTV2 body max 65,536. | CONFIRMED, with additions | `cast_streaming_app_ids.h`, `rtp_defines.h:94-117` ("Some AndroidTV receivers require ... 127 ... 96"), `kMaxRtpPacketSizeForIpv4UdpOnEthernet = 1500 - 20 - 8`, `constants.h` (`kDefaultTargetPlayoutDelay(400)`), `message_framer.cc` (`kMaxBodySize = 65536`), and `protocol_flow.md` all match.<br>**Additions:**<br>- The AES-CTR nonce is specified in primary source: `cast/streaming/impl/frame_crypto.cc` writes `frame_id.lower_32_bits()` big-endian at bytes 8..11 of a 16-byte block, then XORs it with `aesIvMask`. Use that instead of horizon PR #1361.<br>- Open Screen also lists `96084372` (Android app streaming) and `BFD92C23` (iOS).<br>- `constants.h` has `kDefaultSessionInactivityTimeout(15 s)` and video bit-rate defaults of 300 kbps to 10 Mbps. |
| 12 | Third-party (non-Chrome) senders can use `0F5096E8` on classic Chromecasts, Google TV and Sony BRAVIA, with about 100 to 300 ms latency. | CONFIRMED as LIKELY (no Google statement exists) | horizon PR #1361 is real and was merged 2026-10-07. It reports "Real receiver (Google TV 12, Sony BRAVIA)" and a 100 ms target delay, and says "The receiver crashed on raw AAC frames and plays ADTS ones". So **AAC must carry ADTS headers**, which matters for our `MediaCodec` AAC output. The classic-chromecast-caster README says it mirrors 1080p30 to Gen 1/2/3/Ultra using `0F5096E8`. The cast-mirror-rs README claims about 100 ms (TV game mode) vs about 300 ms for Chrome. These are three independent, consistent but self-reported sources. Google documents none of this and can change it. |

Other spot checks, all CONFIRMED:

- Developer Console: `cast.google.com/publish`, "$5 ... non-refundable", serial number shown and read aloud, "Wait fifteen minutes", power-cycle, "available to all Cast devices", no review process described. HTTP is allowed only during development, and an internal (NAT) IP is fine but localhost is not.
- Web Receiver 3.0.0150 (2026-04-06) and 3.0.0156 (2026-07-16) "Default `useShakaForHls` to `true`". The `CastReceiverOptions` reference still says "Defaults to `false`", so the inconsistency is real.
- `maxInactivity` "minimum value is 5 seconds ... Default value is 10 seconds".
- pychromecast 14.1.1 was uploaded 2026-11-03 (MIT). go-chromecast v0.3.4 is from 2025-04-21.
- VLC `chromecast.h` has `HTTP_PORT 8010` and `APP_ID "CC1AD845"`. microG builds `CastDevice` from TXT `id`.
- Open Screen `message_util.h` has `USER_PENDING_AUTHORIZATION` / `USER_NOT_ALLOWED`. `protocol_flow.md` confirms that only the sender authenticates the receiver.

### Corrections to carry into the architecture

1. In section 0, change the mirroring row "(a) MSE fed by `ws://` works on every Cast device" to "expected to work (Cast shell code allows mixed content when Google's per-app config enables it; HTTP fetch is proven by HLS-to-DMR apps); `ws://` unverified". Open WebSockets on the receiver's main thread, not in a Worker.
2. For section 1.7, add a fallback design. If the user denies `ACCESS_LOCAL_NETWORK`, use `NsdManager` with `FLAG_SHOW_PICKER` for `_googlecast._tcp` and test whether the selected TV can then fetch from our HTTP server and receive our UDP. Request `NEARBY_WIFI_DEVICES` (Miracast) and `ACCESS_LOCAL_NETWORK` together, since they are in one group.
3. Cast Streaming: AAC frames must be ADTS-framed (horizon PR). Take the crypto details from Open Screen `frame_crypto.cc`.
4. In 1.5, label the no-GMS failure mode LIKELY, not VERIFIED.
5. Treat WebRTC device support in 3.3 as UNKNOWN on every device until tested. The Google sentence is about Google Home camera streams.

### Important unanswered questions

- **LNP picker scope:** on Android 17 without `ACCESS_LOCAL_NETWORK`, does a host chosen in the NSD system picker (or Output Switcher) also allow *inbound* TCP from that host (the TV fetching our HTTP server) and outbound UDP to it (Cast Streaming RTP/RTCP)? This decides whether Cast can work without the broad prompt. Neither doc says.
- **`ws://` and `http://` from a published HTTPS custom receiver:** does it work on Chromecast gen 3, Chromecast with Google TV, Google TV Streamer, Nest Hub (Fuchsia), and third-party TVs with Chromecast built-in? Is the `track_control_renderer_feature_use` feature on for third-party app IDs? Only hardware can answer.
- **`0F5096E8` coverage and stability:** does it accept non-Chrome senders on TVs with Chromecast built-in from vendors other than Sony (TCL, Hisense, Philips, Vizio) and on Nest Hub? Does any 2026 firmware ask the user for approval (`USER_PENDING_AUTHORIZATION`) or require extra fields? Which per-device limits (resolution, fps, Opus vs AAC) apply, and how should mid-stream rotation or aspect changes be handled (re-OFFER)?
- **SDK telemetry:** does the `CAST_SENDER_SDK` upload happen when the GMS "Usage & diagnostics" setting is off, and can the app disable it? This matters only if the official SDK is kept as an option.
- **Legal and ToS:** does driving a CAF custom receiver from a non-SDK sender breach 3.4.2? Does using Google's built-in mirroring receiver from a third-party sender breach any device or Google terms beyond the SDK terms? Trademark use of "Chromecast" and the "AllCast" name: needs counsel.
- **`wss://` fallback:** the only valid-certificate fallback is a public hostname with a public certificate that resolves to a LAN IP (the Plex `*.plex.direct` pattern). That conflicts with the "nothing leaves the LAN" rule, because the TV would make a public DNS lookup. The product owner must decide whether `ws://` failure on some devices is acceptable.
- **DMR behaviour on photos:** what is the real idle timeout for a still photo in the DMR? Issue 282046056 could not be read in full.

---

## 8. Receivers that call every app unavailable (Philips 55OLED760/12, checked 2026-12-11)

What the hardware said: the TV answers CASTV2 on port 8009 and RECEIVER_STATUS, but GET_APP_AVAILABILITY calls
`0F5096E8`, `674A0243` and even the Default Media Receiver `CC1AD845` APP_UNAVAILABLE. Before that check existed, a
LAUNCH of `0F5096E8` was answered LAUNCH_ERROR. Chrome never launches an app called unavailable; Allcast now still
tries LAUNCH once, with the ordinary launch timeout (an Android TV receiver may answer availability wrongly for a
sender that is not Chrome; a receiver that means it answers LAUNCH_ERROR at once, and one that says nothing may be
cold-starting the app, which a shorter wait would leave to come up over the fallback), keeps both answers in the journal (`CC1AD845 APP_UNAVAILABLE; LAUNCH -> …`), and adds a summary of the
receiver's own status (`isStandBy`, `isActiveInput`, volume, running apps, unknown keys such as `userEq`). Either way
a failure is NotSupported, so the core then falls back to AirPlay or DLNA.

What the web says about Google TV / Android TV builds that refuse casts:

- **Basic TV mode (VERIFIED for Google TV):** Google's help page lists « Cast content from another device » among the
  things basic TV cannot do, and going back to the full Google TV needs a factory reset. Sony's support says the same
  for its Google TV sets: « the cast function will be invalid if set up with Basic TV mode ». A Philips Google TV set
  up without a Google account is in this mode. That the receiver still answers on 8009 but calls every app
  unavailable in that mode is **LIKELY** (it matches what this TV does, and `674A0243`, a non-web app, is refused too,
  which points to a receiver-wide block rather than one app missing), not documented.
- **Chromecast built-in app disabled or broken (VERIFIED as a cause of failed casts, UNKNOWN as the cause here):**
  Philips' own Google TV page asks to check Settings > Apps > See all apps > Show system apps > Chromecast built-in
  and enable it, then reboot. Sony gives the same path and adds clearing the data of, or uninstalling the updates of,
  Android System WebView and Chromecast built-in (the Default Media Receiver is a web app run in WebView). A fully
  disabled Chromecast built-in would most likely not answer on 8009 at all, so on this TV the broken-WebView case
  fits better than the disabled one.
- **No Philips-specific « Chromecast built-in » switch was found** in Philips' documentation for 2023-25 Google TV
  sets; Google says Chromecast built-in is turned on automatically on Android TV and Google TV devices.
- **Nothing documents GET_APP_AVAILABILITY depending on the sender** (UNKNOWN): Google's Android TV receiver
  troubleshooting only covers Cast Connect apps (serial number, package name, LaunchRequestChecker), where the Web
  Receiver opens instead of the native app; it says nothing of a web app being refused.

What the owner can check on the TV: whether it was set up as « basic TV » (no Google account on the home screen);
the Chromecast built-in and Android System WebView system apps (enabled, updated); then cast once from Chrome or
YouTube to see whether Google's own senders get through. The journal line now shows the receiver's status to tell
these apart (an idle Backdrop app running with every app unavailable fits basic TV).

Sources:

- Google TV help, « Use basic TV »: https://support.google.com/googletv/answer/10408998
- Sony, « Google cast feature fails when casting from mobile devices or computers to the TV »:
  https://www.sony.ca/en/electronics/support/televisions-projectors-lcd-tvs-android-/articles/00114152
- Philips, « How do I cast to my Philips Google TV? »: https://acc.usa.philips.com/c-f/XC000020880/how-do-i-cast-to-my-philips-google-tv
- Google, Chromecast built-in setup essentials: https://support.google.com/chromecastbuiltin/answer/7020323
- Google Cast, Android TV receiver troubleshooting: https://developers.google.com/cast/docs/android_tv_receiver/troubleshooting
- 9to5Google, « Google TV basic TV mode » (2021): https://9to5google.com/2021/02/24/google-tv-basic-tv-mode/

## 9. HEVC next to H.264 in the mirroring OFFER (checked 2026-12-17)

- **Chrome's order (VERIFIED, Chromium `components/mirroring/service/openscreen_session_host.cc`, `main`):**
  `kSupportedVideoCodecs` is « listed in order of priority »: HEVC, AV1, VP9, H.264, VP8. `NegotiateMirroring` offers
  first every codec with a hardware encoder for the resolution, in that order, then (unless
  `kCastStreamingOfferHardwareFirst` holds them back) the software ones. So a Chrome with hardware HEVC puts HEVC first.
  Allcast does the same: HEVC first, then H.264.
- **Open Screen's receiver choice (VERIFIED, `cast/streaming/impl/receiver_session.cc`, `SelectStream`):** for each codec
  of the receiver's own `video_codecs`, in its order, the first offered stream of that codec whose `codecParameter` it
  supports. One video stream is named in the ANSWER. The OFFER's order does not matter to it. Its default
  `video_codecs` (`receiver_constraints.h`) is VP8, H.264: HEVC is chosen only by an embedder that lists it, and only
  ahead of H.264 if it lists it first.
- **Not known (to check in the journal):** what the Google Cast receiver of an Android TV box such as the Freebox Player
  Pop lists, and whether it chooses by its own order or by position. The journal line « video: offered HEVC up to … and
  H.264 up to …; receiver took HEVC (stream 1) » or « … took H.264 (stream 2) » says which stream it took.
- **Not detected:** a receiver that takes HEVC and acknowledges its frames but shows a black or garbled picture. Cast
  feedback acknowledges frames received, not decoded. The journal gives, for an HEVC stream, at 5 s and 30 s, the frames
  sent and acknowledged, the key frames asked (PLI) and the playout delay, to compare with an H.264 cast.
