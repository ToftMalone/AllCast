# Allcast: Android platform research (minSdk 31, targetSdk 37), December 2026

> **Note (December 2026):** DLNA/UPnP and the browser mode were removed from the app on the owner's decision; what this report says of them is kept for the record.

Scope: platform facts for a Kotlin/Compose casting app that mirrors the screen (MediaProjection, MediaCodec H.264, AudioPlaybackCapture) or serves media from a local HTTP server to Google Cast, AirPlay, UPnP/DLNA, Miracast (detection only) and web browsers.

Product constraints, kept verbatim:
- "no tracking, nothing leaves the local network except what a protocol requires"
- "never fake a feature that does not really work"

Evidence labels:
- **[VERIFIED]**: read in a primary source, either developer.android.com, Google Play Console Help, or AOSP source on android.googlesource.com. AOSP was fetched in December 2026 from `main` unless a branch is named.
- **[LIKELY]**: secondary sources, reports that agree with each other, or an inference from VERIFIED code that has not been tested on a device.
- **[UNKNOWN]**: no reliable source was found; it needs a device test.

Caveat: AOSP `main` can differ from what OEMs ship, especially Samsung One UI, Xiaomi HyperOS and Oppo/OnePlus ColorOS. Every LIKELY item that comes from AOSP code should be checked on a Pixel and on a Samsung device that runs Android 16 and Android 17.

---

## 0. Executive summary (decisions)

1. **Target API 37 (Android 17).** It is stable and has shipped since June 2026.
   - Targeting 37 turns on enforcement of `ACCESS_LOCAL_NETWORK`.
   - Allcast must declare that permission, request it at runtime, and file the Play "Media casting" declaration by **Aug 25, 2027**.
   - Plan for the stricter background audio rules: a while-in-use (WIU) FGS is required for volume changes.
2. **Mode picker "Écran entier / Une seule appli".**
   - **API 37+:** the new `MediaProjectionConfig.Builder` can preselect the source (`setInitiallySelectedSource`) or offer only one source (`setSourceEnabled`).
   - **API 34-36:** `createConfigForDefaultDisplay()` (full screen only; OEMs may override it) or `createConfigForUserChoice()`. Single-app cannot be preselected, so the UI must tell the user what to pick in the system dialog.
   - **API 31-33:** full screen only. Hide "Une seule appli".
3. **Black-frame detection.** Route the VirtualDisplay through a SurfaceTexture (GL OES) and draw it into the encoder input surface. About once per second, read back a 64x36 downsample. The readback costs almost nothing; the GL hop costs one extra full-frame texture pass.
   - Treat the result as a hint ("l'écran transmis est noir; une appli protège peut-être son contenu"), never as certainty.
   - Android 15+ also blacks out windows marked sensitive, and apps that posted OTP notifications, during full-screen projection.
4. **H.264 low latency.**
   - Encoder side: `KEY_PRIORITY=0`, `KEY_MAX_B_FRAMES=0`, CBR when supported, `KEY_REPEAT_PREVIOUS_FRAME_AFTER`, `KEY_PREPEND_HEADER_TO_SYNC_FRAMES`, on-demand `PARAMETER_KEY_REQUEST_SYNC_FRAME`, runtime `PARAMETER_KEY_VIDEO_BITRATE`, and intra refresh where `FEATURE_IntraRefresh` exists.
   - `KEY_LOW_LATENCY` is for **decoders only**.
5. **Audio.**
   - `AudioPlaybackCaptureConfiguration` (USAGE_MEDIA/GAME/UNKNOWN) feeds `AudioRecord` at 48 kHz stereo PCM16, then AAC-LC via MediaCodec. Use Opus where the protocol wants it.
   - Requires RECORD_AUDIO plus the projection token. Apps can opt out.
   - AOSP renders captured audio on the phone too (`ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER`).
   - "Le téléphone reste silencieux" can only be done by muting STREAM_MUSIC during the session. AOSP keeps the capture path at unity gain, so this is LIKELY to work, but it must be verified per device and shown truthfully.
6. **FGS types.**
   - Mirroring uses `mediaProjection`, optionally combined with `connectedDevice`.
   - Photo/video/music casting uses `mediaPlayback`, with a Media3 `MediaSessionService` driving a remote `Player`.
   - A Quick Settings tile may start a trampoline activity with `startActivityAndCollapse(PendingIntent)`. Consent is still required on every session.
7. **Miracast.**
   - No third-party source API exists: `setWfdInfo` requires `CONFIGURE_WIFI_DISPLAY`, which is signature|knownSigner.
   - Allcast can only *detect* sinks (`WifiP2pDevice.getWfdInfo()`, API 30+) and hand off to the system cast UI (`Settings.ACTION_CAST_SETTINGS`, guarded) or explain how to reach the OEM's own cast feature (Samsung Smart View, Xiaomi Cast).
8. **Screen stays on.**
   - Since Android 15 QPR1, a projection stops when the device locks.
   - While mirroring, hold a (deprecated but working) `SCREEN_DIM_WAKE_LOCK` from the FGS process. AOSP only disables screen wake locks for cached processes.
   - Add `WIFI_MODE_FULL_LOW_LATENCY`, which works only while Allcast's own UI is in the foreground, plus `WIFI_MODE_FULL_HIGH_PERF` (deprecated) as the background fallback.

---

## 1. Android 17 / API 37 status in December 2026

| Claim | Status | Source |
|---|---|---|
| Android 17 is API level 37, codename `CINNAMON_BUN` | VERIFIED | https://developer.android.com/about/versions/17/release-notes ; NsdManager reference mentions "target CINNAMON_BUN" |
| Timeline: Beta 1 on Feb 13, 2026; Beta 3 on Mar 26, 2026 reached **platform stability** (final APIs); Beta 4 on Apr 16; Beta 4.1 on Jun 1 | VERIFIED | https://developer.android.com/about/versions/17/release-notes |
| Stable release to Pixel phones on **June 16, 2026** | LIKELY (press reports; consistent with the release-notes timeline) | https://9to5google.com/2026/06/16/google-android-17-pixel-launch/ |
| Android 17 QPR2 (SDK 37.2) is live in AOSP; minor SDK versions 37.0, 37.1 and 37.2 exist; QPR2 adds e.g. `REASON_MEMORY_LIMITER` and ECH `required` mode | VERIFIED | https://developer.android.com/blog/posts/android-17-qpr-2-is-live-in-aosp ; https://developer.android.com/privacy-and-security/security-config |
| Google Play will require target 37 for updates around Aug 2027 (yearly pattern) | UNKNOWN (no 2027 announcement found) | - |

**Changes for apps that target 37** (https://developer.android.com/about/versions/17/behavior-changes-17), with relevance to Allcast:

| Change | Allcast impact | Status |
|---|---|---|
| **Local network protection**: `ACCESS_LOCAL_NETWORK` is enforced | Critical. All discovery, control and streaming is LAN traffic (section 5) | VERIFIED |
| **Background audio hardening**: playback, volume APIs and audio focus fail silently in the background unless there is a visible activity or a non-`shortService` FGS that has WIU capability | Affects the "téléphone silencieux" volume mute (section 4.5) | VERIFIED (https://developer.android.com/about/versions/17/changes/bg-audio) |
| Background activity launch hardening (new `MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE`) | Tile → trampoline activity, and notification action → activity. Use the documented `startActivityAndCollapse(PendingIntent)` and `PendingIntent` content intents | VERIFIED that the change exists; exact effect on the tile path is LIKELY nil (the system UI is the visible sender) |
| ECH enabled by default; certificate transparency on by default | No impact on the LAN (no public TLS). Allcast makes no Internet calls | VERIFIED (https://developer.android.com/privacy-and-security/security-config) |
| `static final` fields can't be changed by reflection; safer native dynamic code loading; lock-free MessageQueue | Don't use reflection hacks into hidden audio/projection APIs. Test any `Handler` internals usage | VERIFIED (behavior-changes-17) |
| Large-screen orientation/resizability opt-out removed | The Compose UI must handle resizing and orientation on tablets/foldables | VERIFIED |
| RemoteViews bitmap memory limit | Keep notification artwork small, which matters for the MediaStyle album art | VERIFIED |

**Changes for all apps on Android 17** (https://developer.android.com/about/versions/17/behavior-changes-all):
- app memory limits (the new `REASON_MEMORY_LIMITER` exit reason in QPR2);
- cross-profile loopback traffic blocked (irrelevant unless Allcast runs in a work profile);
- keystore key limits;
- WebOTP protection;
- a deprecation path for `android:usesCleartextTraffic`, so a Network Security Config file should be used instead.

All VERIFIED as listed on that page. The exact cleartext timeline is LIKELY "attribute deprecated, NSC preferred".

**Network Security Config facts relevant to a LAN app** [VERIFIED, https://developer.android.com/privacy-and-security/security-config]:
- Cleartext is off by default for targetSdk >= 28. Enable it with `<base-config cleartextTrafficPermitted="true">`.
- `<domain>` matches host names or IP literals only, with no CIDR ranges. A per-domain config therefore cannot express "all RFC1918 addresses". Use `base-config`.
- From API 37 there is an implicit localhost config that allows cleartext to loopback.
- The policy is applied by HTTP stacks such as HttpURLConnection, OkHttp and WebView. Raw `Socket`/`DatagramSocket` traffic (SSDP, RTSP/AirPlay) is not subject to it [LIKELY; NetworkSecurityPolicy describes the flag as best effort].

---

## 2. MediaProjection

### 2.1 Android 14 (API 34) rules that apply to target 37 [VERIFIED]
Sources: https://developer.android.com/about/versions/14/behavior-changes-14 ; https://developer.android.com/media/grow/media-projection

- **User consent for every capture session.** The `Intent` returned by `createScreenCaptureIntent()` and the `MediaProjection` token are single-use.
  - Calling `createVirtualDisplay()` more than once on the same `MediaProjection` instance throws `SecurityException`.
  - Calling `getMediaProjection()` again with the same result data also throws `SecurityException`.
- **Register `MediaProjection.Callback` before `createVirtualDisplay()`.** Otherwise it throws `IllegalStateException`.
- **Resize** with `VirtualDisplay.resize(w, h, dpi)` and `VirtualDisplay.setSurface(...)`; never create a second VirtualDisplay. Consequence: you cannot attach a second consumer such as an ImageReader through a second VirtualDisplay. That shapes black-frame detection (section 3).
- **FGS order:**
  1. `createScreenCaptureIntent()`;
  2. the user consents;
  3. start the service and call `startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`;
  4. call `getMediaProjection(resultCode, data)`.

  Calling `getMediaProjection` without a running mediaProjection FGS throws `SecurityException`. The type `mediaProjection` needs `FOREGROUND_SERVICE_MEDIA_PROJECTION` (normal permission, API 34). Source: https://developer.android.com/develop/background-work/services/fgs/service-types
- **Callbacks** (API 34): `onCapturedContentResize(width, height)`, `onCapturedContentVisibilityChanged(isVisible)` and `onStop()`.
  - `onStop()` means the projection is over and the user must consent again.
  - Source: https://developer.android.com/reference/android/media/projection/MediaProjection.Callback
- **Uniform scaling** (12L+): if the VirtualDisplay size differs from the captured content, the system scales uniformly and letterboxes [VERIFIED, media-projection guide].

### 2.2 App screen sharing (single-app), Android 14 QPR2+ [VERIFIED]
- The consent dialog has a dropdown: share one app or the entire screen.
  - Single app: the user picks an app from a recents-style picker, and that app's task is launched and captured.
  - Only that app's window content is recorded, regardless of windowing mode.
- `MediaProjectionConfig.createConfigForDefaultDisplay()` (API 34) asks for full screen only.
- `MediaProjectionConfig.createConfigForUserChoice()` (API 34) lets the user choose. It is the same as the default intent.
- **OEM override** `OVERRIDE_DISABLE_MEDIA_PROJECTION_SINGLE_APP_OPTION`:
  - Device makers can force the user-choice dialog even if the app asks for default-display.
  - Per-app compat override; apps cannot opt out.
  - So "Écran entier" requested via default-display may still show the choice on some devices.
  - Source: https://developer.android.com/guide/practices/device-compatibility-mode
- `onCapturedContentVisibilityChanged(false)` fires when the captured app is no longer visible, for example because the user switched away in single-app mode.
  - In that case the stream keeps showing the last frame or nothing.
  - Allcast should show an honest "L'appli partagée n'est plus visible" state on the receiver or phone UI [VERIFIED API; UI suggestion].
- **Which mode did the user pick?** There is no public API before 37 that reports it. `onCapturedContentResize` gives the captured bounds, which equal the display bounds for a fullscreen app.
  - Therefore do not claim a mode in the UI unless you requested default-display (and even then the OEM override applies).
  - UNKNOWN whether API 37 exposes the chosen source.

### 2.3 Changes in Android 15, 16 and 17
- **Android 15 / 15 QPR1** [VERIFIED, media-projection guide and Android 15 features]:
  - A **status bar chip** shows during screen sharing and lets the user stop it.
  - **The projection stops automatically when the device locks** (15 QPR1).
  - Consequence: mirroring needs the screen kept on (section 8), and the UI must say that locking the phone ends the mirroring.
  - `WindowManager.addScreenRecordingCallback` (API 35, `DETECT_SCREEN_RECORDING`) lets the *captured* app know it is being recorded. Apps may react, for example banking apps hiding content.
  - **Screen share protections** (section 3.1): sensitive views (`View.setContentSensitivity`, API 35), windows of apps that posted sensitive/OTP notifications, and OTP notification contents are hidden during full-screen projection.
- **Android 16** [VERIFIED, https://developer.android.com/about/versions/16/behavior-changes-16]:
  - no new projection rule was found that affects Allcast;
  - edge-to-edge opt-out removed (UI work);
  - predictive back;
  - the large-screen changes start there.
- **Android 17 (API 37)** [VERIFIED, https://developer.android.com/sdk/api_diff/37/changes/pkg_android.media.projection and https://developer.android.com/reference/android/media/projection/MediaProjectionConfig.Builder]. New `MediaProjectionConfig.Builder` with:
  - `setSourceEnabled(int source, boolean enabled)`
  - `setInitiallySelectedSource(int source)`
  - `setAudioRequested(boolean)`
  - `setOwnAppContentProvided(boolean)`
  - `setRequesterHint(String)`

  Source constants: `PROJECTION_SOURCE_DISPLAY = 2`, `PROJECTION_SOURCE_APP = 8`, `PROJECTION_SOURCE_APP_CONTENT = 16`.

  New classes: `AppContentProjectionService`, `AppContentProjectionSession`, `AppContentRequest`, `MediaProjectionAppContent(.Builder)`.
  - These let an app offer its *own* content as a shareable source to another app.
  - The service must be protected by `MANAGE_MEDIA_PROJECTION`, which is signature-level [VERIFIED, AOSP core/res/AndroidManifest.xml].
  - Allcast cannot use this to capture other apps, and does not need it.
  - An early AOSP change gated the builder behind the `app_content_sharing` aconfig flag. It is public in the API-37 diff, but whether every OEM dialog honors `setInitiallySelectedSource` is **UNKNOWN**.
  - Android 17 also redesigned the screen-recording toolbar [VERIFIED, 17 release notes].

### 2.4 Presenting "Écran entier / Une seule appli"
Recommended UX: Allcast shows its own two-choice sheet first, then the system consent. Branch by API level:

| Device API | "Écran entier" | "Une seule appli" | Preselect? |
|---|---|---|---|
| 31-33 | `createScreenCaptureIntent()` | not available on this Android version, so hide the option (do not fake it) | - |
| 34-36 | `createScreenCaptureIntent(createConfigForDefaultDisplay())`; OEM may still show the chooser | `createScreenCaptureIntent(createConfigForUserChoice())`. The system dialog defaults to its own choice (on Pixel, single app appears to be the default [LIKELY]), so tell the user: "Dans la fenêtre suivante, choisissez « Une seule appli »" | No [VERIFIED: no API] |
| 37+ | Builder: `setSourceEnabled(APP,false)` or `setInitiallySelectedSource(DISPLAY)` | Builder: `setInitiallySelectedSource(APP)` (keep DISPLAY enabled so the user can still change) | Yes [VERIFIED API; OEM honoring UNKNOWN] |

```kotlin
// Sketch. Check names against the compileSdk 37 stubs.
fun captureIntent(mpm: MediaProjectionManager, mode: Mode, hint: String): Intent = when {
    Build.VERSION.SDK_INT >= 37 -> {
        val src = if (mode == Mode.FULL) MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY
                  else MediaProjectionConfig.PROJECTION_SOURCE_APP
        val cfg = MediaProjectionConfig.Builder()
            .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY, true)
            .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_APP, true)
            .setInitiallySelectedSource(src)
            .setAudioRequested(wantsAudio)          // matches the "Son" toggle in our UI
            .setRequesterHint(hint)                 // e.g. "Salon TV"
            .build()
        mpm.createScreenCaptureIntent(cfg)
    }
    Build.VERSION.SDK_INT >= 34 -> mpm.createScreenCaptureIntent(
        if (mode == Mode.FULL) MediaProjectionConfig.createConfigForDefaultDisplay()
        else MediaProjectionConfig.createConfigForUserChoice())
    else -> mpm.createScreenCaptureIntent()        // full screen only on 31-33
}
```

**Full projection flow (all API levels)**

```kotlin
// 1) In a visible Activity (or a translucent trampoline started from the tile):
val launcher = registerForActivityResult(StartActivityForResult()) { r ->
    if (r.resultCode == RESULT_OK && r.data != null) {
        // 2) Start the FGS with the projection data. The service calls startForeground(MEDIA_PROJECTION)
        //    first, then getMediaProjection().
        ContextCompat.startForegroundService(this,
            Intent(this, MirrorService::class.java).putExtra("code", r.resultCode).putExtra("data", r.data))
    } else showCancelled()   // the user declined: say so, do not retry automatically
}
launcher.launch(captureIntent(mpm, mode, receiverName))

// 3) In MirrorService.onStartCommand:
ServiceCompat.startForeground(this, NOTIF_ID, notif,
    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
val projection = mpm.getMediaProjection(code, data)                 // single use
projection.registerCallback(object : MediaProjection.Callback() {   // BEFORE createVirtualDisplay
    override fun onStop() = stopSession(reason = Reason.SYSTEM_STOPPED)   // chip, lock, revoked
    override fun onCapturedContentResize(w: Int, h: Int) = reconfigure(w, h)          // API 34
    override fun onCapturedContentVisibilityChanged(v: Boolean) = ui.setAppHidden(!v) // API 34
}, mainHandler)
val vd = projection.createVirtualDisplay("allcast", w, h, dpi,
    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, mainHandler)  // only once
```

- **Single-app result timing:** after the user picks an app, the system brings that app to the front.
  - Whether the requester's `ActivityResult` arrives before the requester's activity is resumed, and whether the FGS start is then allowed from the background, is **UNKNOWN** for OEM builds.
  - Conferencing apps rely on it working.
  - **Mitigation [LIKELY]:** start `MirrorService` as a `connectedDevice` FGS while the Allcast UI is still visible (before launching consent). In the result callback, call `startForeground()` again with `MEDIA_PROJECTION | CONNECTED_DEVICE`; an already-running FGS is not subject to the background *start* restriction.
  - `connectedDevice` needs `FOREGROUND_SERVICE_CONNECTED_DEVICE` plus one of `CHANGE_WIFI_MULTICAST_STATE` / `CHANGE_NETWORK_STATE` / `CHANGE_WIFI_STATE`, etc. [VERIFIED, service-types].
  - Test on Pixel 17 and One UI 8/9.
- `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR` with a projection mirrors the default display. The projection token supplies the permission that would otherwise be `CAPTURE_VIDEO_OUTPUT`, which is signature-level [VERIFIED protection level in AOSP manifest; LIKELY flag semantics].
- A **secure** VirtualDisplay (`VIRTUAL_DISPLAY_FLAG_SECURE`) needs `CAPTURE_SECURE_VIDEO_OUTPUT` (signature|role). Allcast therefore always gets a non-secure display, and FLAG_SECURE windows are black [VERIFIED protection level in AOSP `core/res/AndroidManifest.xml`].

---

## 3. FLAG_SECURE / protected content: black frames, detection and cost

### 3.1 What turns black in an Allcast mirror
- Windows with `WindowManager.LayoutParams.FLAG_SECURE`. FLAG_SECURE content is not shown on non-secure displays, and the projection VirtualDisplay is non-secure [VERIFIED, section 2.4].
  - Examples: banking apps, password managers, many DRM video apps, and the system lock screen.
- Secure video surfaces: Widevine L1 output through secure decoders [LIKELY].
- **Android 15+ screen share protections** [VERIFIED from AOSP `frameworks/base/services/core/java/com/android/server/SensitiveContentProtectionManagerService.java`]:
  - During a non-exempt projection, the service calls `WindowManager.addBlockScreenCaptureForApps(...)` for:
    - packages showing views marked `View.setContentSensitivity(View.CONTENT_SENSITIVITY_SENSITIVE)` (API 35); and
    - packages that posted notifications classified as sensitive (OTP).
  - Their windows become black in the capture.
  - Exemptions:
    - bugreport-allowlisted packages;
    - holders of `RECORD_SENSITIVE_CONTENT` (protectionLevel **signature**, so not Allcast);
    - the autofill-service recorder;
    - the developer option `Settings.Global.DISABLE_SCREEN_SHARE_PROTECTIONS_FOR_APPS_AND_NOTIFICATIONS` (Developer options, "Disable screen share protections").
  - Flutter's doc describes the same behavior for app developers: https://docs.flutter.dev/platform-integration/android/sensitive-content
- **Sensitive notification redaction in SystemUI** [VERIFIED from AOSP `packages/SystemUI/.../SensitiveNotificationProtectionControllerImpl.java`]:
  - During full-screen projection, sensitive notifications are redacted in the shade and heads-up.
  - Exempt:
    - **single-app projection** (`launchCookie != null` means "exempt for single app screenshare");
    - the projecting app's own FGS notification;
    - the emergency assistance package, SystemUI and bugreport handlers;
    - the developer option above.
- Allcast's own UI: if Allcast marks its PIN/connection screens sensitive, they become black too. Do not use FLAG_SECURE on screens the user is likely to mirror.

### 3.2 Detection options

| Option | How | Cost | Reliability |
|---|---|---|---|
| **A. GL pass-through + periodic downsample (recommended)** | VirtualDisplay → `SurfaceTexture` (OES texture) → draw into the encoder's input `Surface` via EGL (with `EGL_RECORDABLE_ANDROID`). Every ~1 s, also draw into a 64x36 FBO and `glReadPixels` (9 KB) | GL hop: one extra full-frame texture read+write per frame (about 8 MB + 8 MB at 1080p RGBA, so about 1 GB/s at 60 fps): modest GPU/memory power, sub-ms per frame on current SoCs [LIKELY]. Readback at 1 Hz: negligible, ~1 ms with a pipeline sync; use a PBO to avoid the stall [LIKELY] | Good for full-screen black. Can also detect a large exactly-black rectangle (a secure window in split screen, a black video surface in an otherwise visible app) [LIKELY] |
| B. IDR-size heuristic | Request a sync frame every N s (`PARAMETER_KEY_REQUEST_SYNC_FRAME`) and look at the size of the encoded IDR; a uniformly black 1080p IDR is tiny (a few KB) | Free | Weak: a dark scene or a black video fade gives false positives; partial blackouts are invisible [LIKELY] |
| C. Swap the VD surface to an ImageReader briefly | `VirtualDisplay.setSurface(imageReaderSurface)` for one frame, then back | Drops a frame, may glitch on some encoders | Hacky; not recommended [LIKELY] |
| D. CPU path (ImageReader as the only consumer, then feed the encoder by ByteBuffer) | - | Very expensive (CPU copy + color conversion) | Not recommended |

There is no API that reports "this frame was blacked by FLAG_SECURE" to the capturing app [LIKELY; none found in MediaProjection, VirtualDisplay or WindowManager references].

Classifier sketch (option A):
- Sample the 64x36 RGBA buffer and count the pixels with `max(r,g,b) <= 2`.
- If more than 97% of the frame is exactly black, there are no near-black noise pixels, and this lasts at least 2 s while `onCapturedContentVisibilityChanged(true)`, then set state `PROBABLY_PROTECTED`.
- Video "black" decodes to limited-range Y=16, which also maps to RGB 0. So use the duration plus a soft message, not a hard claim.
- On the receiver and phone UI: "L'écran transmis est noir. Certaines applis (vidéo protégée, banque, mots de passe) masquent leur contenu pendant le partage. Ce n'est pas réglable par Allcast." This is honest and does not fake anything.

The GL path also gives Allcast:
- rotation/letterbox control;
- scaling to the negotiated stream size;
- re-emitting the last frame for static screens (beyond `KEY_REPEAT_PREVIOUS_FRAME_AFTER`);
- a place to draw an honest "Pause" or "Appli masquée" card when `onCapturedContentVisibilityChanged(false)`.

```kotlin
// Core of option A (EGL setup elided). glHandler thread owns the EGL context.
val oes = GlUtil.createOesTexture()
val st = SurfaceTexture(oes).apply { setDefaultBufferSize(w, h) }
val vdSurface = Surface(st)
st.setOnFrameAvailableListener({
    st.updateTexImage(); st.getTransformMatrix(texMatrix)
    eglMakeCurrent(encoderEglSurface); drawOes(oes, texMatrix, w, h)
    EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, st.timestamp)
    EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
    if (SystemClock.uptimeMillis() - lastProbe >= 1000) {
        lastProbe = SystemClock.uptimeMillis()
        bindFbo(probeFbo); drawOes(oes, texMatrix, 64, 36)
        GLES20.glReadPixels(0, 0, 64, 36, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, probeBuf)
        blackDetector.onSample(probeBuf)
    }
}, glHandler)
```

---

## 4. MediaCodec low-latency H.264 (encoder) [VERIFIED keys and API levels]

Sources:
- https://developer.android.com/reference/android/media/MediaFormat
- https://developer.android.com/reference/android/media/MediaCodec
- https://developer.android.com/reference/android/media/MediaCodecInfo.CodecCapabilities
- https://developer.android.com/reference/android/media/MediaCodecInfo.EncoderCapabilities
- https://developer.android.com/reference/android/media/MediaCodecInfo.VideoCapabilities

API levels were taken from `data-version-added` on the reference pages.

### 4.1 Keys

| Key / API | Added | Use for Allcast |
|---|---|---|
| `KEY_COLOR_FORMAT = COLOR_FormatSurface` + `createInputSurface()` | 18 | Surface input from the VirtualDisplay or GL |
| `createPersistentInputSurface()` + `setInputSurface()` | 23 | Keep one Surface while recreating the encoder (resolution change on rotation or receiver renegotiation) |
| `KEY_BIT_RATE`, `KEY_FRAME_RATE` | 16 | Required. Frame rate is a hint for rate control with surface input |
| `KEY_BITRATE_MODE` = `BITRATE_MODE_CBR` (21) / `BITRATE_MODE_CBR_FD` (31) / VBR / CQ | 21 | Prefer CBR for Wi-Fi streaming if `EncoderCapabilities.isBitrateModeSupported(CBR)` (21). CBR_FD allows frame drops |
| `KEY_I_FRAME_INTERVAL` | 16 (float since 25) | 1-2 s for receivers joining late, or large plus intra refresh. Negative means only the first frame is a key frame |
| `KEY_INTRA_REFRESH_PERIOD` + `FEATURE_IntraRefresh` | 24 | Spreads intra cost over N frames, so there are no IDR bitrate spikes. Check the feature first |
| `KEY_PRIORITY` = 0 (realtime) | 23 | Ask for realtime scheduling |
| `KEY_OPERATING_RATE` | 23 | Set to the target fps (e.g. 60) to boost clocks. Some codecs reject absurd values, so fall back if configure() fails [LIKELY] |
| `KEY_LATENCY` | 26 | Encoder output latency in frames (set 1); often ignored by vendor codecs [LIKELY] |
| `KEY_MAX_B_FRAMES` = 0 | 29 | No B-frames (default 0). Required for low latency |
| `KEY_PREPEND_HEADER_TO_SYNC_FRAMES` = 1 | 29 | SPS/PPS before each IDR, which helps late joiners and the MPEG-TS/HLS/fMP4 muxers |
| `KEY_REPEAT_PREVIOUS_FRAME_AFTER` (µs) | 19 | Surface input: re-send the last frame after e.g. 100 000 µs of no new frames (a static screen), which keeps receivers alive |
| `KEY_MAX_FPS_TO_ENCODER` | 29 | Cap at 30/60 fps from the surface |
| `KEY_CREATE_INPUT_SURFACE_SUSPENDED` / `PARAMETER_KEY_SUSPEND` | 29 / 19 | Pause frames while the receiver reconnects |
| `KEY_ALLOW_FRAME_DROP` | 31 | Surface-input frame drop control |
| `KEY_VIDEO_QP_MAX` etc. + `FEATURE_QpBounds` | 31 | Bound quality and size |
| `PARAMETER_KEY_VIDEO_BITRATE` ("video-bitrate") via `setParameters` | 19 | Adaptive bitrate at runtime (works in CBR/VBR) |
| `PARAMETER_KEY_REQUEST_SYNC_FRAME` ("request-sync", value 0) | 19 | IDR on demand (a receiver joins, packet loss) |
| `PARAMETER_KEY_QP_OFFSET_RECTS` / `_MAP`, `FEATURE_Roi` | 35 | Optional ROI (e.g. sharper text) |
| `KEY_LOW_LATENCY` + `FEATURE_LowLatency` | 30 | **Decoder only.** Not for the encoder |
| `MediaCodecInfo.isHardwareAccelerated()` / `isSoftwareOnly()` / `isVendor()` | 29 | Choose a hardware AVC encoder; avoid `c2.android.avc.encoder` (software) for mirroring |
| `VideoCapabilities.getSupportedPerformancePoints()` / `areSizeAndRateSupported()` / `getAchievableFrameRatesFor()` | 29 / 21 / 23 | Choose 1080p60 vs 1080p30 vs 720p per device |

Android 17 notes [VERIFIED, 17 release notes]:
- an encoder temporal-layering fix (issue 306222291);
- a new HE-AAC software encoder `c2.android.xheaac.encoder` (audio).

### 4.2 Configuration sketch

```kotlin
fun pickAvcEncoder(w: Int, h: Int, fps: Int): MediaCodecInfo? =
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes }
        .filter { it.isHardwareAccelerated }                                   // API 29
        .firstOrNull { it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            .videoCapabilities.areSizeAndRateSupported(w, h, fps.toDouble()) }

fun avcFormat(info: MediaCodecInfo, w: Int, h: Int, fps: Int, bps: Int): MediaFormat {
    val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
    return MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bps)
        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        if (caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_IntraRefresh)) {
            setInteger(MediaFormat.KEY_INTRA_REFRESH_PERIOD, fps)        // ~1 s refresh wave
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 10f)
        } else setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, 2f)
        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh) // fall back to Main/ConstrainedBaseline if absent in caps.profileLevels
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
        setInteger(MediaFormat.KEY_LATENCY, 1)
    }
}
// Runtime:
codec.setParameters(bundleOf(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE to newBps))
codec.setParameters(bundleOf(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME to 0))
```

Practical notes [LIKELY]:
- Align width/height to `VideoCapabilities.getWidthAlignment()` / `getHeightAlignment()`; multiples of 16 are safest. Odd or unaligned sizes from `onCapturedContentResize` (single-app windows) must be rounded before `configure()`.
- If `configure()` throws with the optional keys, retry without them: some vendor encoders reject `KEY_OPERATING_RATE`/`KEY_LATENCY`, and `KEY_PROFILE` needs `KEY_LEVEL` on some.
- Use `MediaCodec.setCallback` (async mode) on a dedicated `HandlerThread`. Timestamps from surface input are in the `System.nanoTime()` (CLOCK_MONOTONIC) base, which is the same base as `AudioTimestamp.TIMEBASE_MONOTONIC`. That makes A/V sync straightforward.
- Profile: High with 0 B-frames is fine for Chromecast, AirPlay and browsers (MSE). Some DLNA TVs only accept Main/Baseline in MPEG-TS. Make the profile a per-receiver capability, not a global setting.

---

## 5. AudioPlaybackCapture

### 5.1 Requirements and opt-outs [VERIFIED]
Sources:
- https://developer.android.com/media/platform/av-capture
- https://developer.android.com/reference/android/media/AudioPlaybackCaptureConfiguration

- API 29+.
- The app needs `RECORD_AUDIO` (runtime) plus a `MediaProjection` token, and must run in the same user profile as the captured app.
- Only players with usage **`USAGE_MEDIA`, `USAGE_GAME` or `USAGE_UNKNOWN`** can be captured. Calls, notifications, alarms and assistant audio are not captured.
- Filters: `addMatchingUsage`/`excludeUsage` are mutually exclusive, and so are `addMatchingUid`/`excludeUid`. A usage filter and a UID filter can be combined.
- **Capture policy.** The most restrictive of these wins:
  - the manifest `android:allowAudioPlaybackCapture` (default `true` for targetSdk >= 29; apps targeting <= 28 are not capturable by default);
  - `AudioManager.setAllowedCapturePolicy(...)`;
  - per-player `AudioAttributes.Builder.setAllowedCapturePolicy(ALLOW_CAPTURE_BY_ALL | ALLOW_CAPTURE_BY_SYSTEM | ALLOW_CAPTURE_BY_NONE)` (API 29).
  - Many streaming and DRM apps opt out, so mirroring them gives video, possibly black (section 3), with no sound.
- Privileged capture alternatives such as `CAPTURE_AUDIO_OUTPUT` and `CAPTURE_MEDIA_OUTPUT` are signature|privileged|role and not available [VERIFIED AOSP manifest].
- scrcpy confirms the same limits: "Android apps can opt-out (so they are not captured)". scrcpy's `output` source (REMOTE_SUBMIX) mutes the device, but it relies on shell privileges, not on a third-party API [VERIFIED, https://github.com/Genymobile/scrcpy/blob/master/doc/audio.md].

### 5.2 What happens inside (AOSP) [VERIFIED code; runtime behavior LIKELY]
- `AudioPlaybackCaptureConfiguration.createAudioMix()` builds a `MIX_TYPE_PLAYERS` mix with **`ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER`**. The captured audio keeps playing on the phone as well. Source: `frameworks/base/media/java/android/media/AudioPlaybackCaptureConfiguration.java`.
- Audio policy (`frameworks/av/services/audiopolicy/common/managerdefinitions/src/AudioOutputDescriptor.cpp`): `SwAudioOutputDescriptor::isFixedVolume()` returns true for a `REMOTE_SUBMIX` output with a policy mix, with the comment "unit gain if rerouting to external policy". The capture leg is therefore at full scale regardless of the phone's media volume.
- Permission path in AOSP `main`:
  - `AudioService` only checks that the projection is current and `canProjectAudio()` when the AudioPolicy is registered.
  - audioserver's `isRecordOpRequired(AUDIO_SOURCE_REMOTE_SUBMIX)` returns false, and `MixType::PUBLIC_CAPTURE_PLAYBACK` is described as "validated in audio service with a MediaProjection token".
  - Sources: `services/core/java/com/android/server/audio/AudioService.java`, `frameworks/av/media/utils/ServiceUtilities.cpp`, `frameworks/av/services/audiopolicy/service/AudioPolicyInterfaceImpl.cpp`.
  - **LIKELY consequence:** playback capture keeps working while Allcast is in the background inside its mediaProjection FGS. No `microphone` FGS type is needed, and it probably shows no microphone privacy indicator. Still request RECORD_AUDIO, because the docs require it and older or OEM builds may check it. Whether audioserver enforces RECORD_AUDIO on 16/17 OEM builds is **UNKNOWN**.
- **Single-app mode:** whether playback capture is limited to the selected app is **UNKNOWN**. The capture config does not reference the captured task, so all capturable apps are LIKELY captured. The 37 `setAudioRequested()` hint suggests the system dialog now shows an audio choice.

### 5.3 Capture + AAC sketch

```kotlin
val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
    .addMatchingUsage(AudioAttributes.USAGE_GAME)
    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
    .excludeUid(Process.myUid())               // never loop Allcast's own sounds
    .build()
val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    .setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
val rec = AudioRecord.Builder().setAudioFormat(fmt)
    .setBufferSizeInBytes(4 * AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT))
    .setAudioPlaybackCaptureConfig(cfg).build()          // needs RECORD_AUDIO granted

val aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2).apply {
    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
    setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
}
// Feed 1024-sample frames; PTS from rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) (API 24).
// Output: csd-0 = AudioSpecificConfig (BUFFER_FLAG_CODEC_CONFIG). Add a 7-byte ADTS header per frame
// for MPEG-TS/HLS; raw AUs + esds for fMP4.
```

Per-protocol codec notes [LIKELY; details belong to the protocol reports]:
- AirPlay screen mirroring audio uses AAC-ELD (`AACObjectELD`), and RAOP uses ALAC/AAC.
- Cast Streaming (mirroring) uses Opus. The Opus encoder (`c2.android.opus.encoder`) is present on Android 10+ devices, as the scrcpy doc suggests.
- AAC-LC is the safe default for HLS/fMP4 to browsers and DLNA.

Honest detection of "no sound captured" [LIKELY]:
- If `AudioManager.isMusicActive()` is true but the captured RMS is ~0 for more than 3 s, the playing app probably opted out. Say "Cette appli ne permet pas de transmettre son son".
- `AudioManager.getActivePlaybackConfigurations()` (API 26) exposes `AudioAttributes.getAllowedCapturePolicy()` (API 29), but manifest-level opt-outs are applied per UID in audio policy and are not visible there. Use the RMS heuristic plus soft wording.

### 5.4 "Le téléphone reste silencieux"
A third-party app cannot turn off local rendering of captured audio, because the mix has `ROUTE_FLAG_RENDER` hard-coded [VERIFIED]. The only practical approach is to **mute the phone's media stream for the duration of the session**:

```kotlin
// Start of session (while UI visible or from the WIU FGS):
saved = Saved(am.getStreamVolume(AudioManager.STREAM_MUSIC), am.isStreamMute(AudioManager.STREAM_MUSIC))
if (!am.isVolumeFixed) {                                    // API 21: fixed-volume devices can't mute
    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
}
val reallyMuted = am.isStreamMute(AudioManager.STREAM_MUSIC) ||
                  am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
ui.silentPhone = reallyMuted          // show the real state, never assume it
// End of session (and in onStop / process death recovery): restore saved volume/mute.
```

Why it should work [LIKELY]:
- The capture leg goes to the remote submix through a tee / secondary output, with fixed unity gain (see `isFixedVolume`).
- Stream volume is applied only on the primary (speaker/headset) output.
- **Test on device:** capture RMS before and after muting must be identical.

Caveats:
- **Android 17 hardening:** when targeting 37, `adjustStreamVolume`/`setStreamVolume` from the background fail silently unless a non-shortService FGS *with WIU* is running. "With WIU" means the FGS was started while Allcast was visible or from an exemption. Start the FGS from the visible activity or tile trampoline. Test with `adb shell cmd audio set-enable-hardening throw` and look for `AudioHardening` in logcat [VERIFIED, https://developer.android.com/about/versions/17/changes/bg-audio].
- The user's hardware volume keys will unmute the phone while another app is in front. Poll `isStreamMute` / `getStreamVolume` about every 1 s and update the toggle truthfully. Do not fight the user by re-muting.
- Bluetooth absolute volume: muting changes the headset volume. Restore on disconnect.
- Fixed-volume devices (`isVolumeFixed`) or OEM minimum volume (`getStreamMinVolume`, API 28): if muting is impossible, do not show the option as working.
- Always restore the volume. Persist the saved values so they can be restored after a crash; Allcast's process may die while muted.
- Allcast's own MediaSession with `PLAYBACK_TYPE_REMOTE` could receive the volume keys only while it is the active session. During mirroring, the foreground app's local session usually wins [LIKELY], so do not promise "les touches de volume règlent la TV" during mirroring.

---

## 6. Local network permission (Android 16/17) and the other permissions

### 6.1 `ACCESS_LOCAL_NETWORK` [VERIFIED]
Sources:
- https://developer.android.com/privacy-and-security/local-network-permission
- https://developer.android.com/reference/android/Manifest.permission#ACCESS_LOCAL_NETWORK
- https://developer.android.com/about/versions/16/behavior-changes-16

- `android.permission.ACCESS_LOCAL_NETWORK`: added in API 37, **dangerous**, in the **NEARBY_DEVICES** permission group.
- The reference text: "Required to be able to advertise and connect to local network devices. A local network refers to an IP network that utilizes a broadcast-capable network interface, such as Wi-Fi or Ethernet, but excludes cellular (WWAN) or VPN connections."
- **Enforced only for targetSdk >= 37.** Apps targeting less than 37 keep an implicit grant through INTERNET and should not request it.
- Gated traffic:
  - outgoing *and incoming* TCP and UDP (unicast, multicast and broadcast) to local addresses;
  - it is enforced at the network-stack level, so every library is covered (sockets, OkHttp, Cronet, WebView);
  - mDNS / `NsdManager` and `.local` resolution are also gated.
  - Exceptions: DNS on port 53 to the local resolver, and Output Switcher flows.
- Local ranges (Android 16 doc):
  - `169.254/16`, `100.64/10`, `10/8`, `172.16/12`, `192.168/16`;
  - IPv6 link-local and directly-connected prefixes;
  - multicast `224/4` and `ff00::/8`;
  - broadcast `255.255.255.255`.
- **Failure modes:**
  - UDP calls return `EPERM`; TCP connects typically *time out*.
  - NDK `android_getnetworkblockedreason(fd)` returns `ANDROID_NETWORK_BLOCKED_REASON_LNP`.
  - Check the permission before network work and show a clear state ("Accès au réseau local refusé"). Do not report "aucun appareil trouvé" when the cause is the permission.
- **Path A, no permission:**
  - The Output Switcher (Cast SDK; not used by Allcast for privacy reasons).
  - The `NsdManager` system picker. `DiscoveryRequest.Builder(serviceType).setFlags(...)` (T Extensions 22) with `FLAG_SHOW_PICKER`=2, `FLAG_NO_PICKER`=1, `FLAG_USER_APPROVED_ONLY`=4. `NsdManager.checkPermissionForService(...)` and `FAILURE_PERMISSION_DENIED` are also available.
  - Per-service grants persist across reboots.
  - Without the permission and with no flag, a picker is shown. `FLAG_NO_PICKER` without the permission fails for target 37.
  - Sources: https://developer.android.com/reference/android/net/nsd/DiscoveryRequest.Builder and https://developer.android.com/reference/android/net/nsd/NsdManager
- **Path B, runtime permission:** this is the one Allcast needs. The NSD picker does not cover any of the following:
  - SSDP (UDP multicast 239.255.255.250:1900, raw sockets);
  - UPnP SOAP/HTTP control;
  - inbound HTTP connections from TVs and browsers to Allcast's server;
  - CASTV2 TLS on 8009;
  - AirPlay RTSP/HTTP;
  - unicast responses.
- **Android 16:** opt-in testing only (`adb shell am compat enable RESTRICT_LOCAL_NETWORK <pkg>` plus a reboot). This is now superseded.
- **Google Play policy** [VERIFIED, https://support.google.com/googleplay/android-developer/answer/14115180]:
  - ACCESS_LOCAL_NETWORK is a restricted permission with a declaration form, and "Media casting" is a listed use case.
  - Timeline: announced Oct 29, 2026; Play Console prompts from June 2027; compliance by **Aug 25, 2027**.
- Permission-group behavior [LIKELY]: ACCESS_LOCAL_NETWORK, NEARBY_WIFI_DEVICES and BLUETOOTH_SCAN share NEARBY_DEVICES. A later request for another permission in the group may be granted without a second dialog. Still check each permission individually.

Rationale text (FR, honest, no tracking claim needed beyond the truth): "Allcast a besoin d'accéder au réseau local pour trouver vos téléviseurs et leur envoyer l'image. Rien ne sort de votre réseau Wi-Fi."

### 6.2 NsdManager and multicast lock
- `NsdManager.registerServiceInfoCallback(...)` replaces `resolveService` (deprecated in API 34).
  - It was added in API 34, also via T Extensions 7, so it is available on updated Android 13 devices.
  - The `DiscoveryRequest` overload is T Extensions 22, which "covers all Android 14+ devices" through mainline updates [VERIFIED, NsdManager reference].
  - Check with `SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 22`.
- **Multicast lock:**
  - NsdManager on T-Ext 7+ does its own mDNS without a multicast lock [VERIFIED].
  - Allcast's own SSDP/mDNS sockets still need `WifiManager.MulticastLock` and `CHANGE_WIFI_MULTICAST_STATE` (normal permission) [VERIFIED, https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock].
  - Hold the lock only during discovery windows and while a protocol needs multicast, because it costs battery.

```kotlin
val nsd = getSystemService(NsdManager::class.java)
if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 22) {
    val req = DiscoveryRequest.Builder("_googlecast._tcp")
        .setFlags(if (hasLocalNetworkPermission()) DiscoveryRequest.FLAG_NO_PICKER else 0)
        .build()
    nsd.discoverServices(req, executor, discoveryListener)
} else nsd.discoverServices("_googlecast._tcp", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
// Resolve: nsd.registerServiceInfoCallback(serviceInfo, executor, callback) (T-Ext 7 / API 34)
```

### 6.3 Other permissions
| Permission | Level / API | Allcast need | Status |
|---|---|---|---|
| `INTERNET` | normal | Required for any socket, including LAN | VERIFIED |
| `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | normal | Wi-Fi state, link properties, SSID-less checks | VERIFIED |
| `CHANGE_WIFI_MULTICAST_STATE` | normal | MulticastLock for SSDP/mDNS sockets; also satisfies the `connectedDevice` FGS prerequisite | VERIFIED |
| `ACCESS_LOCAL_NETWORK` | dangerous, 37 | Everything on the LAN (6.1) | VERIFIED |
| `NEARBY_WIFI_DEVICES` | dangerous, 33 | Only for Wi-Fi Direct/Miracast scans. Declare `android:usesPermissionFlags="neverForLocation"`, otherwise `ACCESS_FINE_LOCATION` is also needed for P2P scans when targeting 33+ | VERIFIED (https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pManager) |
| `POST_NOTIFICATIONS` | dangerous, 33 | FGS notification and stop action. If it is denied, the FGS still runs and appears in the Task Manager, and the projection chip still shows | VERIFIED permission; behavior LIKELY |
| `RECORD_AUDIO` | dangerous | Only when the user enables "Son" for mirroring. The system dialog wording is "record audio", so explain that the microphone is not used | VERIFIED (requirement) |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION` (34), `FOREGROUND_SERVICE_MEDIA_PLAYBACK` (34), `FOREGROUND_SERVICE_CONNECTED_DEVICE` (34) | normal | FGS types | VERIFIED |
| `WAKE_LOCK` | normal | Section 8 | VERIFIED |
| `READ_MEDIA_IMAGES` / `READ_MEDIA_VIDEO` | dangerous, 33 | Avoid; use the Photo Picker. Play's Photo/Video permissions policy allows them only for apps whose core purpose needs broad access (gallery-type), with a declaration | VERIFIED (Play policy, compliance since May 28, 2025) |
| `READ_MEDIA_VISUAL_USER_SELECTED` | dangerous, 34 | Only if READ_MEDIA_IMAGES/VIDEO is requested. Without it, partial access shows a confusing "full grant" until the app goes to the background | VERIFIED |
| `READ_MEDIA_AUDIO` | dangerous, 33 | Music library browsing. Not covered by the photo/video policy [LIKELY]. Alternative: SAF `ACTION_OPEN_DOCUMENT` / `OpenMultipleDocuments` with `audio/*`, which needs no permission | VERIFIED permission |

**Photo Picker** [VERIFIED, https://developer.android.com/training/data-storage/shared/photopicker]:
- `ActivityResultContracts.PickVisualMedia` / `PickMultipleVisualMedia` (androidx.activity 1.7.0+). Available on Android 11+ via Google system updates, so it covers all of minSdk 31.
- `MediaStore.getPickImagesMaxLimit()`.
- Returned URIs are readable until process death. `takePersistableUriPermission` keeps them, with a limit of 5000 grants.
- **No audio support.**
- Android 17 adds `PhotoPickerUiCustomizationParams` [VERIFIED, 17 features].

Serving picker URIs over HTTP: open with `contentResolver.openAssetFileDescriptor(uri, "r")`. Support HTTP Range from the file descriptor, using its length and seeking. TVs and Cast receivers need Range for video seeking [LIKELY].

---

## 7. FGS types, starting from a Quick Settings tile, tiles and notifications

### 7.1 FGS types [VERIFIED unless noted]
Sources:
- https://developer.android.com/develop/background-work/services/fgs/service-types
- https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- https://support.google.com/googleplay/android-developer/answer/13392821

| Session | Type | Notes |
|---|---|---|
| Screen mirroring | `mediaProjection` (+ `connectedDevice` optional) | Consent before `startForeground` with this type. The guide says: "If your app performs a projection... use the media projection type" |
| Photo/video/music casting (phone = HTTP server + controller) | `mediaPlayback` | The Play policy describes mediaPlayback as continuing "audio or video playback... including streaming" for the user. Media3's `CastPlayer` inside a `MediaSessionService` is Google's own precedent for remote playback [VERIFIED, https://developer.android.com/media/media3/cast/create-castplayer]. Alternative: `connectedDevice` [LIKELY acceptable] |
| Discovery only | none | Discovery should run only while the UI is visible. Do not hold an FGS just to scan |

- Several types can be combined: `startForeground(id, notif, TYPE_A or TYPE_B)`. Each type requires its own `FOREGROUND_SERVICE_*` permission and prerequisites.
- Background start is forbidden (`ForegroundServiceStartNotAllowedException`), except for the listed exemptions:
  - a visible activity;
  - the user acting on a notification, widget or activity;
  - the app being able to start an activity from the background;
  - SYSTEM_ALERT_WINDOW with a *visible overlay* (when targeting 35+);
  - BOOT_COMPLETED, which since Android 15 can no longer start `mediaProjection` or `mediaPlayback`.
- **Play Console:** each FGS type needs a declaration with a description and a **video** of the feature [VERIFIED, answer 13392821].

### 7.2 Starting from a TileService [VERIFIED code; LIKELY end-to-end]
- AOSP `TileLifecycleManager.onClick()` temporarily allowlists the tile's package for **15 s** with reason `REASON_TILE_ONCLICK` (`TILE_SERVICE_ONCLICK_ALLOW_LIST_DEFAULT_DURATION_MS = 15_000`), so the tile can start an FGS. Source: `frameworks/base/packages/SystemUI/src/com/android/systemui/qs/external/TileLifecycleManager.java`.
  - Tiles are bound with `BIND_AUTO_CREATE | BIND_FOREGROUND_SERVICE_WHILE_AWAKE | BIND_WAIVE_PRIORITY`.
- **The MediaProjection consent still requires an Activity**, so the tile must launch a translucent trampoline activity:
  - API 34+: `startActivityAndCollapse(PendingIntent)`. The `Intent` overload throws `UnsupportedOperationException` when targeting 34+.
  - API 31-33: the deprecated `startActivityAndCollapse(Intent)`.
- On a locked device, use `unlockAndRun {}`. Mirroring cannot run while locked (15 QPR1+), and consent needs an unlocked device anyway.

```kotlin
class CastTileService : TileService() {
    override fun onStartListening() {
        qsTile?.run {
            state = if (Sessions.active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = getString(R.string.tile_label)                 // <= ~18 chars
            subtitle = Sessions.receiverName ?: getString(R.string.tile_idle)   // API 29
            stateDescription = Sessions.describe(this@CastTileService)          // API 30
            updateTile()
        }
    }
    override fun onClick() {
        if (Sessions.active) { startService(Intent(this, MirrorService::class.java).setAction(ACTION_STOP)); return }
        val go = { launchTrampoline() }
        if (isLocked) unlockAndRun(go) else go()
    }
    private fun launchTrampoline() {
        val i = Intent(this, ProjectionTrampolineActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34)
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else @Suppress("DEPRECATION") startActivityAndCollapse(i)
    }
}
```

Tile best practices [VERIFIED, https://developer.android.com/develop/ui/views/quicksettings-tiles]:
- `ACTIVE_TILE` meta-data, so the tile gets updates only when Allcast calls `requestListeningState`.
- `TOGGLEABLE_TILE` meta-data, for an accessible switch semantic.
- A short label, plus `subtitle` and `stateDescription`.
- Long-press opens the activity filtered by `android.service.quicksettings.action.QS_TILE_PREFERENCES`.
- `StatusBarManager.requestAddTileService(...)` (API 33) lets the app offer to add the tile.
- `showDialog()` for short choices.
- A `TILE_CATEGORY` meta-data is documented on recent versions; pick the connectivity category [LIKELY].
- A tile must reflect the real state. A tile that shows "active" when no session runs would violate the "never fake" rule.

### 7.3 Notifications: MediaStyle vs. ongoing
- **Mirroring:** a plain ongoing FGS notification (`CATEGORY_SERVICE`, `setOngoing(true)`, `FOREGROUND_SERVICE_IMMEDIATE`, action "Arrêter", content intent to the session screen). Do not use MediaStyle, because there is no media session to control. The system projection chip (15 QPR1+) already gives a stop affordance [VERIFIED].
- **Media casting:** `MediaSession` (Media3 `MediaSessionService` + `MediaStyle` notification generated by Media3). The `Player` represents the remote renderer:
  - `SimpleBasePlayer` reports `DeviceInfo(PLAYBACK_TYPE_REMOTE, min, max)` and supports `COMMAND_SET_DEVICE_VOLUME`;
  - so lock-screen, Output Switcher and volume-key UIs control the TV, not the phone [LIKELY; Media3 CastPlayer is the reference implementation].
- **Android 14:** non-dismissible notifications became dismissible. Exceptions: lock screen, "Clear all", CallStyle, DPC, and **media** notifications [VERIFIED, 14 behavior changes]. FGS notifications became user-dismissible in Android 13 while the service keeps running [LIKELY].
- **Live Updates** (Android 16+): need `POST_PROMOTED_NOTIFICATIONS` and `setRequestPromotedOngoing(true)`.
  - Only Standard, BigText, Call, Progress and Metric styles qualify, not MediaStyle.
  - They are meant for ongoing user-initiated activities such as navigation, calls or rides [VERIFIED, https://developer.android.com/develop/ui/views/notifications/live-update].
  - A mirroring session *could* qualify, but this is optional and policy-reviewed. Skip it for v1 [LIKELY].

---

## 8. Miracast

### 8.1 No public source API [VERIFIED]
- `WifiP2pManager.setWfdInfo(...)` requires `android.permission.CONFIGURE_WIFI_DISPLAY`. In AOSP `core/res/AndroidManifest.xml` its protectionLevel is **`signature|knownSigner`**. The WFD RTSP source stack lives in system_server: hidden `DisplayManager.connectWifiDisplay`, `WifiDisplayController`.
- A Play-store app cannot advertise itself as a WFD source or run a WFD session. Implementing RTSP/WFD over a P2P group without the WFD IE would not interoperate reliably with sinks [LIKELY].
- Allcast must not claim "Miracast" as a cast target it drives. It can only *detect* Miracast TVs and *hand off*.

### 8.2 Detecting sinks [VERIFIED API]
Sources:
- https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pDevice
- https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pWfdInfo

- `WifiP2pManager.discoverPeers()` → `requestPeers()` → `WifiP2pDevice.getWfdInfo()` (**API 30**) → `WifiP2pWfdInfo`:
  - `isEnabled()`, `getDeviceType()` (`DEVICE_TYPE_WFD_SOURCE`, `PRIMARY_SINK`, `SECONDARY_SINK`, `SOURCE_OR_PRIMARY_SINK`), `isSessionAvailable()`, `getControlPort()` (RTSP, usually 7236), `getMaxThroughput()`, `isContentProtectionSupported()` (HDCP);
  - R2 on API 31: `isR2Supported()`, `getR2DeviceType()`, `getDeviceInfo()` with `DEVICE_INFO_*` masks.
- `WifiP2pDevice.getIpAddress()` is API 35, and `getWifiP2pConnectionInfo()` is API 37. Allcast needs neither.
- Permissions: `NEARBY_WIFI_DEVICES` with `neverForLocation` on targetSdk 33+, and Wi-Fi must be on.
- Whether sinks include the WFD IE in probe responses to a phone that is *not* advertising WFD (Allcast cannot call `setWfdInfo`) is **UNKNOWN**.
  - The framework's own scan sets WFD info first.
  - If `getWfdInfo()` is null for real sinks, the only fallback is a weak name/`primaryDeviceType` heuristic (e.g. `7-0050F204-1` = Display). Label the result "Peut-être compatible Miracast".
- Keep P2P discovery short (10-15 s, then `stopPeerDiscovery`). Scanning on another channel can reduce throughput on the current Wi-Fi link [LIKELY].

### 8.3 Handing off to the system or OEM cast UI
- `Settings.ACTION_CAST_SETTINGS` (`"android.settings.CAST_SETTINGS"`, API 21). The docs say: "In some cases, a matching Activity may not exist, so ensure you safeguard against this" [VERIFIED].
  - Use `resolveActivity` / catch `ActivityNotFoundException`.
  - On Pixel, this screen lists Cast devices. Pixels do not support Miracast at all (removed since Android 6) [LIKELY], so do not show a Miracast hand-off on Pixels.
- **Samsung Smart View:** package `com.samsung.android.smartmirroring`. It has no launcher entry on recent One UI [LIKELY, https://sysapps.bayton.org/packages/com.samsung.android.smartmirroring]. On One UI, `ACTION_CAST_SETTINGS` opens a bare "Google Cast" page that finds no Miracast screen [VERIFIED on a Galaxy S25, 2026-12-09, https://github.com/brunokinast/stremio-turbo/commit/025545b ; also the owner's report]. What Allcast tries (ui/miracast/SystemCast.kt), in order:
  1. `ACTION_MAIN` + component `com.samsung.android.smartmirroring/.CastingDialog`: Smart View's device picker, exported [VERIFIED from a third-party app on a Galaxy S25, same commit]. Samsung's own code opens it the same way: Samsung Music and Gallery (`startWfdPickerDialog`, `StartSmartViewCmd`), `SemShareConstants.SMART_VIEW_COMP`, and One UI 8's `KeyGestureController` (keyboard shortcut) [VERIFIED in decompiled Samsung code on GitHub: AyraHikari/SamsungMusicPort, SameerAlSahab/GalaxyAIForEveryone, 488315/samsung_framework, SameerAlSahab/twentysixification].
  2. Smart View's launcher activity, if `getLaunchIntentForPackage` finds one (needs the package in `<queries>`).
  3. Component `.CastingActivity`: worked on One UI 3 (Galaxy A50, Android 11), "Activity not found" on a Tab S8 with Android 13 [LIKELY old only, https://pulse.soti.net/community/thread/aebc2976-1f38-4064-b630-1259e8b1001c].
  4. Action `com.samsung.wfd.LAUNCH_WFD_PICKER_DLG`: the picker of Samsung's Settings before Smart View (Android 4 to 6); still what Samsung Music sends when its Smart View flag is off [LIKELY legacy only].
  - None opened: the page tells the user to open Smart View from Quick settings. Never Android's cast settings while Smart View is installed.
  - Not used: `.settings.DeveloperOptionActivity` (unexported; Google Cast toggle), `.player.SecondScreenPlayer` (exported, but a receiver player), `SmartMirroringService` / `ControllerService` (`signatureOrSystem` permission) [VERIFIED, https://github.com/Morishima-Yoru/Mirax/blob/HEAD/docs/research/app-entrypoints.md , One UI 8 on a Fold 5]. Guessed names seen in other apps (`SmartMirroringActivity`, `CaptureActivity`, `SmartViewActivity`, `controller.*`, `com.samsung.android.smartmirroring.action.SMART_VIEW`) have no source [UNKNOWN].
- **AOSP `android.settings.WIFI_DISPLAY_SETTINGS`:** not declared anywhere in AOSP Settings' manifest (main); `Settings$WifiDisplaySettingsActivity` answers `CAST_SETTINGS` only [VERIFIED, packages/apps/Settings/AndroidManifest.xml]. Many apps try it first; what it opens on Samsung is UNKNOWN, so Allcast does not use it.
- **Oppo / OnePlus (ColorOS):** `com.oplus.cast/.ui.DeviceListActivity` (action `oplus.intent.action.cast.device.display`) is exported but needs `com.oplus.permission.safe.CONNECTIVITY` [VERIFIED, aapt dump of HeyCast in pepetercha/confund]: not usable by Allcast.
- **Xiaomi:** `com.milink.service` (Interconnectivity / "Cast") [LIKELY, https://sysapps.bayton.org/packages/com.milink.service]. No documented intent; the class names other apps guess (`com.milink.service.ui.MiPlayActivity`, `com.miui.circulate.world.CirculateActivity`) have no source [UNKNOWN].
- Huawei and Motorola cast intents: **UNKNOWN**. Use the cast settings, then instructions, not guessed deep links.
- Never route the user into a flow that Allcast cannot confirm works. On devices where no system Miracast UI exists, say "Ce téléphone ne gère pas Miracast; utilisez Chromecast/AirPlay/DLNA ou le navigateur de la TV".

---

## 9. Screen on, wake locks and Wi-Fi locks

### 9.1 Keeping the screen on while mirroring
- Requirement: since 15 QPR1, locking the device stops the projection [VERIFIED, media-projection guide], and the stream is only useful while the screen is on.
- `FLAG_KEEP_SCREEN_ON` / Compose `View.keepScreenOn` only works while Allcast's window is visible. During mirroring another app is usually in front.
- **AOSP `PowerManagerService.setWakeLockDisabledStateLocked`** only disables *screen* wake locks when `mDisableScreenWakeLocksWhileCached` is on and the process is inactive with `procState >= PROCESS_STATE_TOP_SLEEPING` (cached) [VERIFIED, `frameworks/base/services/core/java/com/android/server/power/PowerManagerService.java`].
  - A process running an FGS is far below that threshold.
  - So a `PowerManager.SCREEN_DIM_WAKE_LOCK` (deprecated since API 17, still functional) held by the mirroring FGS keeps the display on [LIKELY at runtime; verify on Samsung, whose power manager is customized].
  - The power button still turns the screen off and ends the projection. Tell the user.
- An option for "Écran du téléphone éteint/assombri pendant la recopie": there is no way to turn off the phone panel while keeping the projection. Do not offer it. A dim wake lock lowers brightness after timeout.

```kotlin
@Suppress("DEPRECATION")
val screenLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "allcast:mirror")
screenLock.acquire(/* timeout */ 4 * 60 * 60 * 1000L)  // re-acquire per session; always release in stopSession()
```

### 9.2 Media casting (phone may sleep)
- Hold a `PARTIAL_WAKE_LOCK` only while a receiver is actively fetching or streaming from the HTTP server, or while live-transcoding.
- AOSP disables partial wake locks in Doze only for processes with procState > `BOUND_FOREGROUND_SERVICE`, so an FGS keeps them [VERIFIED code]. Network access in Doze is likewise allowed for FGS processes [LIKELY].

### 9.3 Wi-Fi locks [VERIFIED from AOSP `packages/modules/Wifi/service/java/com/android/server/wifi/WifiLockManager.java` + reference]
- `WIFI_MODE_FULL_LOW_LATENCY` (API 29) is effective only when Wi-Fi is connected, the screen is on, **and the app is foreground**.
  - `isAppForeground()` requires `importance == IMPORTANCE_FOREGROUND`. An FGS does not count; the only exemption is apps with the automotive-projection companion permission.
  - So it is **inactive during mirroring while another app is in front**.
- `WIFI_MODE_FULL_HIGH_PERF`:
  - Deprecated in API 34. On U+ it is converted to low-latency when the device config `isHighPerfLockDeprecated()` is set.
  - Otherwise it is still honored whenever Wi-Fi is connected, independent of foreground state (the `getStrongestLockMode()` code path).
- `createWifiLock(String)` (WIFI_MODE_FULL) is a no-op [VERIFIED reference].
- Recommendation [LIKELY]: during a session, acquire **both** a LOW_LATENCY lock, which helps when Allcast's UI is in front, and a HIGH_PERF lock (`@Suppress("DEPRECATION")`), which disables power save where still honored. Use `setWorkSource` if needed and release at the end. Measure jitter. Do not claim an "ultra-low latency mode" in the UI.

---

## 10. Manifest skeleton (target 37)

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
  <uses-permission android:name="android.permission.INTERNET"/>
  <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE"/>
  <uses-permission android:name="android.permission.ACCESS_WIFI_STATE"/>
  <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE"/>
  <uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK"/>             <!-- API 37 -->
  <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
      android:usesPermissionFlags="neverForLocation"/>                                    <!-- Miracast detection only -->
  <uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>
  <uses-permission android:name="android.permission.RECORD_AUDIO"/>                      <!-- playback capture only -->
  <uses-permission android:name="android.permission.READ_MEDIA_AUDIO"/>                  <!-- optional: music library -->
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE"/>
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"/>
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK"/>
  <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE"/>
  <uses-permission android:name="android.permission.WAKE_LOCK"/>

  <queries>
    <package android:name="com.samsung.android.smartmirroring"/>
    <package android:name="com.milink.service"/>
    <intent><action android:name="android.settings.CAST_SETTINGS"/></intent>
  </queries>

  <application
      android:networkSecurityConfig="@xml/network_security_config"
      android:allowAudioPlaybackCapture="false"   >  <!-- Allcast's own UI sounds are never captured -->
    <service android:name=".mirror.MirrorService" android:exported="false"
        android:foregroundServiceType="mediaProjection|connectedDevice"/>
    <service android:name=".media.CastMediaService" android:exported="true"
        android:foregroundServiceType="mediaPlayback">
      <intent-filter><action android:name="androidx.media3.session.MediaSessionService"/></intent-filter>
    </service>
    <service android:name=".tile.CastTileService" android:exported="true"
        android:icon="@drawable/ic_tile" android:label="@string/tile_label"
        android:permission="android.permission.BIND_QUICK_SETTINGS_TILE">
      <intent-filter><action android:name="android.service.quicksettings.action.QS_TILE"/></intent-filter>
      <meta-data android:name="android.service.quicksettings.ACTIVE_TILE" android:value="true"/>
      <meta-data android:name="android.service.quicksettings.TOGGLEABLE_TILE" android:value="true"/>
    </service>
    <activity android:name=".mirror.ProjectionTrampolineActivity" android:exported="false"
        android:theme="@style/Theme.Allcast.Translucent" android:excludeFromRecents="true"
        android:taskAffinity="" android:launchMode="singleInstance"/>
  </application>
</manifest>
```

`res/xml/network_security_config.xml`:

```xml
<network-security-config>
  <!-- LAN devices (UPnP/DIAL/HTTP control) are addressed by IP; domain-config cannot express CIDR. -->
  <base-config cleartextTrafficPermitted="true"/>
</network-security-config>
```

Extra privacy guard [LIKELY good practice]:
- Wrap Allcast's socket/HTTP client creation so it refuses non-local destinations: `isSiteLocalAddress`, `isLinkLocalAddress`, `isLoopbackAddress`, `isMulticastAddress`, 100.64/10 and IPv6 ULA/link-local.
- Allcast should have no Firebase, Play Services analytics or crash SDKs. That enforces "nothing leaves the local network" in code, not just by policy.

---

## 11. Risks
1. The OEM override (`OVERRIDE_DISABLE_MEDIA_PROJECTION_SINGLE_APP_OPTION`) can turn "Écran entier" into a user choice. The API-37 builder preselection may be ignored by OEM dialogs [UNKNOWN]. The UI must never assert which mode is active.
2. Single-app consent result and FGS start timing from the background is not documented [UNKNOWN]. Mitigate by starting the FGS before consent as `connectedDevice`.
3. Projection auto-stops on lock (15 QPR1+). Keeping the screen on relies on a deprecated SCREEN_DIM wake lock, which OEM power managers may restrict [LIKELY works].
4. Black frames from FLAG_SECURE, sensitive views and OTP-notification apps during *full-screen* mirroring. Detection is heuristic, so the wording must stay tentative.
5. Playback-capture opt-outs (many video/music apps), plus the RECORD_AUDIO dialog wording ("enregistrer de l'audio"), may scare users.
6. Phone silence uses a muting workaround. It is untested across OEMs, subject to the Android 17 background-audio hardening (WIU FGS needed), and undone by volume keys. It must show the real state and always restore the volume.
7. Whether playback capture needs or checks RECORD_AUDIO or the microphone app-op on OEM builds is uncertain [UNKNOWN]. Adding a `microphone` FGS type would add a mic indicator and a Play declaration. Avoid unless needed.
8. `ACCESS_LOCAL_NETWORK` denial breaks everything. TCP failures look like timeouts, so diagnose with a permission check first. The Play declaration ("Media casting") is due by Aug 25, 2027.
9. Wi-Fi low-latency lock is inactive whenever another app is in front (the normal mirroring case). The HIGH_PERF fallback is deprecated and is converted on some devices, so expect jitter on some phones.
10. Miracast: no source API exists, WFD IE visibility to non-WFD scanners is UNKNOWN, and Samsung/Xiaomi deep links are undocumented. The feature is reduced to detection plus instructions.
11. Play declarations: FGS types (mediaProjection, mediaPlayback, connectedDevice) each need a video. Restricted media permissions (prefer Photo Picker) and ACCESS_LOCAL_NETWORK are also declared.
12. The `MediaProjectionConfig.Builder` API surface (37) is new and was flag-gated during development. Verify the exact method names against the compileSdk 37 stubs before coding.
13. Vendor encoders differ in which keys they honor (`KEY_LATENCY`, `KEY_OPERATING_RATE`, intra refresh, CBR). A configure-retry ladder and per-device testing are needed.
14. Android 17 app memory limits: a GL pipeline, encoder buffers and the HTTP server must stay lean (the new memory limiter exit reason).

---

## 12. Sources (primary unless noted)
- Android 17: https://developer.android.com/about/versions/17/release-notes ; https://developer.android.com/about/versions/17/behavior-changes-17 ; https://developer.android.com/about/versions/17/behavior-changes-all ; https://developer.android.com/about/versions/17/changes/bg-audio ; https://developer.android.com/about/versions/17/features ; https://developer.android.com/blog/posts/android-17-qpr-2-is-live-in-aosp ; secondary: https://9to5google.com/2026/06/16/google-android-17-pixel-launch/
- Network: https://developer.android.com/privacy-and-security/local-network-permission ; https://developer.android.com/privacy-and-security/security-config ; https://developer.android.com/about/versions/16/behavior-changes-16 ; https://developer.android.com/reference/android/Manifest.permission ; https://developer.android.com/reference/android/net/nsd/NsdManager ; https://developer.android.com/reference/android/net/nsd/DiscoveryRequest ; https://developer.android.com/reference/android/net/nsd/DiscoveryRequest.Builder ; https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock ; https://support.google.com/googleplay/android-developer/answer/14115180
- MediaProjection: https://developer.android.com/media/grow/media-projection ; https://developer.android.com/reference/android/media/projection/MediaProjectionConfig ; https://developer.android.com/reference/android/media/projection/MediaProjectionConfig.Builder ; https://developer.android.com/sdk/api_diff/37/changes/pkg_android.media.projection ; https://developer.android.com/reference/android/media/projection/MediaProjection.Callback ; https://developer.android.com/guide/practices/device-compatibility-mode ; https://developer.android.com/about/versions/14/behavior-changes-14 ; https://developer.android.com/about/versions/14/behavior-changes-all ; https://developer.android.com/about/versions/15/features
- Screen-share protections (AOSP): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/SensitiveContentProtectionManagerService.java ; https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/packages/SystemUI/src/com/android/systemui/statusbar/policy/SensitiveNotificationProtectionControllerImpl.java ; https://docs.flutter.dev/platform-integration/android/sensitive-content (secondary)
- Audio: https://developer.android.com/media/platform/av-capture ; https://developer.android.com/reference/android/media/AudioPlaybackCaptureConfiguration ; AOSP: frameworks/base media/java/android/media/AudioPlaybackCaptureConfiguration.java, media/java/android/media/AudioRecord.java, services/core/java/com/android/server/audio/AudioService.java ; frameworks/av services/audiopolicy/common/managerdefinitions/src/AudioOutputDescriptor.cpp, services/audiopolicy/service/AudioPolicyInterfaceImpl.cpp, media/utils/ServiceUtilities.cpp ; https://github.com/Genymobile/scrcpy/blob/master/doc/audio.md (secondary)
- Codec: https://developer.android.com/reference/android/media/MediaFormat ; https://developer.android.com/reference/android/media/MediaCodec ; https://developer.android.com/reference/android/media/MediaCodecInfo ; https://developer.android.com/reference/android/media/MediaCodecInfo.CodecCapabilities ; https://developer.android.com/reference/android/media/MediaCodecInfo.EncoderCapabilities ; https://developer.android.com/reference/android/media/MediaCodecInfo.VideoCapabilities
- FGS/tiles/notifications: https://developer.android.com/develop/background-work/services/fgs/service-types ; https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start ; https://developer.android.com/develop/background-work/services/fgs/launch ; https://support.google.com/googleplay/android-developer/answer/13392821 ; https://developer.android.com/media/media3/cast/create-castplayer ; https://developer.android.com/develop/ui/views/quicksettings-tiles ; https://developer.android.com/develop/ui/views/notifications/live-update ; AOSP TileLifecycleManager.java (frameworks/base/packages/SystemUI/src/com/android/systemui/qs/external/)
- Miracast: https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pWfdInfo ; https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pDevice ; https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pManager ; https://developer.android.com/reference/android/provider/Settings#ACTION_CAST_SETTINGS ; AOSP core/res/AndroidManifest.xml (CONFIGURE_WIFI_DISPLAY, CAPTURE_SECURE_VIDEO_OUTPUT, RECORD_SENSITIVE_CONTENT, MANAGE_MEDIA_PROJECTION, CAPTURE_AUDIO_OUTPUT) ; secondary: https://sysapps.bayton.org/packages/com.samsung.android.smartmirroring ; https://forum.developer.samsung.com/t/i-want-to-go-smart-view-in-my-app/27850 ; https://pulse.soti.net/community/thread/0b5ce554-59a1-47bf-b639-a95a941043ba ; https://sysapps.bayton.org/packages/com.milink.service
- Power/Wi-Fi: https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_LOW_LATENCY ; AOSP packages/modules/Wifi service/java/com/android/server/wifi/WifiLockManager.java ; frameworks/base services/core/java/com/android/server/power/PowerManagerService.java
- Media access: https://developer.android.com/training/data-storage/shared/photopicker

---

## Skeptic review

Reviewer pass, December 11, 2026. I tried to refute the claims that matter most for architecture and feasibility, using primary sources only: developer.android.com reference and guide pages, the Google Play Console Help page, and AOSP source from the `android17-qpr2-release` branch. AOSP `main` on android.googlesource.com is stale: its `MediaProjectionConfig.java` has no Builder at all. Quote AOSP from `android17-release` or `android17-qpr2-release`, not from `main`. Section 0 says the AOSP code was fetched from `main`; for the Android 17 APIs that cannot be right.

Verdicts:
- **CONFIRMED**: primary source agrees.
- **CORRECTED**: primary source agrees with the core claim but refutes a detail.
- **REFUTED**: primary source contradicts the claim.
- **UNCERTAIN**: no primary evidence either way.

### S1. `ACCESS_LOCAL_NETWORK` (sections 0.1, 6.1): CONFIRMED, with corrections
Evidence:
- https://developer.android.com/privacy-and-security/local-network-permission
- AOSP `core/res/AndroidManifest.xml` (android17-qpr2-release), line ~2735: `protectionLevel="dangerous"`, `featureFlag="android.permission.flags.access_local_network_permission_enabled"`.

Confirmed:
- Enforced only for targetSdk >= 37.
- Part of the NEARBY_DEVICES group.
- Gates outgoing and incoming TCP, and UDP unicast, multicast and broadcast, "deep in the networking stack", so it covers all networking APIs.
- `.local` resolution is gated.
- Exceptions: DNS on port 53, and Output Switcher.
- Failure modes: TCP times out; UDP returns `EPERM`; `android_getnetworkblockedreason` returns `ANDROID_NETWORK_BLOCKED_REASON_LNP`.

Corrections:
1. **The group pre-grant is VERIFIED, not LIKELY.** The doc says: "If a user has already granted another permission in this group (such as Bluetooth permissions), they won't be re-prompted for local network access."
   - Consequence: once the user grants `NEARBY_WIFI_DEVICES` for Miracast detection, `ACCESS_LOCAL_NETWORK` comes silently, and the reverse also holds.
   - The UI must not describe the two as separate consents.
2. **New fact the report misses: a "permission request reset counter".** After a NEARBY_DEVICES denial, the platform gives the app extra chances to call `requestPermissions()` for `ACCESS_LOCAL_NETWORK`.
3. **WebView:** the doc says WebView traffic "will inherit permission state from the host app". The report is consistent with that.
4. **The report overstates what the NSD picker does not cover (6.1, Path B).**
   - The doc says that once a service is picked, "NsdServiceInfo.getHostAddresses() can now be connected to without ACCESS_LOCAL_NETWORK permission". It also says: "Connections to IP addresses obtained this way don't require the ACCESS_LOCAL_NETWORK permission."
   - So outbound CASTV2 on 8009 and AirPlay RTSP on 7000 to a *picker-selected* receiver are covered.
   - Still **not** covered:
     - SSDP/DLNA discovery;
     - multi-device listing: `FLAG_SHOW_PICKER` calls `onServiceFound` "at most once", per service type, so `_googlecast` and `_airplay` would each need their own picker;
     - inbound connections from the TV to Allcast's HTTP server, which is UNKNOWN (the doc only says "connected to");
     - UDP streaming to the picked address, also UNKNOWN.
   - The conclusion (Path B, runtime permission) still stands, but for these reasons, not because the picker cannot cover CASTV2 or AirPlay.

### S2. Play policy for `ACCESS_LOCAL_NETWORK` (6.1, risk 8): CONFIRMED, with an extra risk
Evidence: https://support.google.com/googleplay/android-developer/answer/14115180 ("Understanding Restricted Permissions with minimum scope alternatives").

Confirmed:
- A declaration is required for apps targeting 17+.
- "Media casting" is listed as use case 4: user-initiated streaming or casting to local network devices.
- Dates: announced October 29, 2026; Play Console prompts from June 2027; compliance on **August 25, 2027**, with a 30-day self-extension.

Missed by the report:
- The permission is allowed only if it is "necessary for their core functionality".
- The form asks the developer to explain **why a device picker is not enough**.
- The page notes that Cast SDK apps can use the System Output Switcher instead.

Allcast needs a written justification: SSDP/DLNA discovery, inbound HTTP from TVs and browsers, AirPlay, one unified device list, and no Google Play services. Rejection is a real schedule risk.

### S3. `MediaProjectionConfig.Builder` (API 37) (0.2, 2.3, 2.4): CONFIRMED names and values; two code-level errors REFUTED
Evidence:
- https://developer.android.com/reference/android/media/projection/MediaProjectionConfig.Builder
- https://developer.android.com/reference/android/media/projection/MediaProjectionConfig
- https://developer.android.com/sdk/api_diff/37/changes/pkg_android.media.projection
- AOSP `media/java/android/media/projection/MediaProjectionConfig.java` (android17-qpr2-release)

Confirmed:
- `setSourceEnabled`, `setInitiallySelectedSource`, `setAudioRequested`, `setOwnAppContentProvided`, `setRequesterHint`.
- `PROJECTION_SOURCE_DISPLAY = 2`, `PROJECTION_SOURCE_APP = 8`, `PROJECTION_SOURCE_APP_CONTENT = 16`.
- `MANAGE_MEDIA_PROJECTION` is `signature`, so `AppContentProjectionService` is not for Allcast.

Refuted or corrected:
1. **Table 2.4: `setSourceEnabled(APP,false)` does NOT make a full-screen-only request.**
   - In AOSP the Builder starts with `mOptions = 0`. `setSourceEnabled(APP,false)` leaves it at 0.
   - The config constructor then turns `projectionSource == 0` into `DEFAULT_PROJECTION_SOURCES = DISPLAY | APP`. Both choices are still offered.
   - Full screen only needs `setSourceEnabled(PROJECTION_SOURCE_DISPLAY, true)` and nothing else. That is exactly what `createConfigForDefaultDisplay()` does on 37.
   - Also, `setInitiallySelectedSource(X)` "will have no effect" unless X is enabled. With a bare Builder both DISPLAY and APP are enabled by default, so preselection works.
2. **`MediaProjectionConfig.Builder()` throws `UnsupportedOperationException("Flag FLAG_APP_CONTENT_SHARING disabled")`** when the aconfig flag `app_content_sharing` is off.
   - On API 37 the legacy `createConfigFor*()` paths switch on the same flag.
   - Wrap the Builder in `try/catch(UnsupportedOperationException)` and fall back to `createConfigForDefaultDisplay()` / `createConfigForUserChoice()`. Do not assume that every OEM 37 build ships the flag on.
3. **"UNKNOWN whether API 37 exposes the chosen source" (2.2) is resolved as: no public API.**
   - The API-37 diff for `android.media.projection` changes only `MediaProjectionConfig` and adds the Builder and the AppContent classes.
   - `MediaProjection` and `MediaProjection.Callback` are unchanged (AOSP `MediaProjection.java` exposes only `onStop`, `onCapturedContentResize` and `onCapturedContentVisibilityChanged`).
   - The UI still must not claim which mode is active.
4. Whether the user switched the audio toggle off after `setAudioRequested(true)` is **not reported** by any public API found. Treat "no audio" as a heuristic (RMS), as in 5.3.

### S4. Android 17 background audio hardening (section 1 table, 5.4): CONFIRMED, scope corrected
Evidence: https://developer.android.com/about/versions/17/changes/bg-audio and https://developer.android.com/about/versions/17/behavior-changes-all

- The report lists it under "changes for apps that target 37". In fact the base rule applies to **all apps on Android 17**: a visible activity, or a non-`SHORT_SERVICE` FGS, is required.
- Targeting 37 adds the **while-in-use** FGS requirement.
- `setStreamVolume`, `setStreamMute`, `adjustStreamVolume`, `adjustVolume`, `adjustSuggestedStreamVolume` and `setRingerMode` are "silently ignored".
- `adb shell cmd audio set-enable-hardening <enable|disable|throw>` and the logcat tag `AudioHardening` are confirmed.

### S5. "Projection stops when the device locks (15 QPR1+)" (2.3, 9.1): CONFIRMED, with more stop reasons
Evidence:
- https://developer.android.com/media/grow/media-projection ("screen projection automatically stops when the device screen is locked")
- AOSP `services/core/java/com/android/server/media/projection/MediaProjectionStopController.java` (android17-qpr2-release)

The report misses several things in AOSP:
1. **`STOP_REASON_CALL_END`.** If a projection is running when a phone call ends, the projection is stopped. The exception is a projection created *after* the call started.
2. **`STOP_REASON_DISPLAY_REMOVED`.**
3. **`isStartForbidden()`:** a projection cannot start while the keyguard is locked.
4. Exemptions:
   - the developer option `DISABLE_SCREEN_SHARE_PROTECTIONS_FOR_APPS_AND_NOTIFICATIONS`;
   - `RECORD_SENSITIVE_CONTENT` (signature);
   - the `OP_PROJECT_MEDIA` app-op, granted via shell;
   - the CDM `DEVICE_PROFILE_APP_STREAMING` role;
   - bugreport-allowlisted packages.

   None of these is realistically available to a Play app. The `OP_PROJECT_MEDIA` exemption is adb-only and must not be offered as a user feature.

The UI should explain the call-end stop as well as the lock stop.

### S6. Screen-share protections and the single-app exemption (3.1): CONFIRMED
Evidence:
- AOSP `packages/SystemUI/src/com/android/systemui/statusbar/policy/SensitiveNotificationProtectionControllerImpl.java`: "Launch cookie only set (non-null) if sharing single app/task", then "exempt for single app screenshare".
- AOSP `services/core/java/com/android/server/SensitiveContentProtectionManagerService.java` (`addBlockScreenCaptureForApps`).
- AOSP manifest: `RECORD_SENSITIVE_CONTENT` is `signature`.

### S7. Miracast source is impossible for a Play app (0.7, 8.1): CONFIRMED
Evidence:
- AOSP manifest (android17-qpr2-release): `CONFIGURE_WIFI_DISPLAY` has `protectionLevel="signature|knownSigner"` and `android:knownCerts="@array/wifi_known_signers"`. That array is an OEM-overlay resource, empty in AOSP.
- https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pManager : `setWfdInfo` is public but "Requires CONFIGURE_WIFI_DISPLAY".
- `CAPTURE_SECURE_VIDEO_OUTPUT` is `signature|role` and `CAPTURE_VIDEO_OUTPUT` is `signature`, both confirmed.
- `WifiP2pDevice.getWfdInfo()`, `getIpAddress()` and `getWifiP2pConnectionInfo()` exist (reference page).

Detection-only plus hand-off stands. WFD IE visibility to a non-WFD scanner remains **UNCERTAIN**.

### S8. Playback capture renders on the phone too, and muting STREAM_MUSIC keeps the capture leg (0.5, 5.2, 5.4): CONFIRMED in code, stronger than "LIKELY"
Evidence (AOSP android17-qpr2-release):
- `AudioPlaybackCaptureConfiguration.createAudioMix()` uses `setRouteFlags(AudioMix.ROUTE_FLAG_LOOP_BACK | AudioMix.ROUTE_FLAG_RENDER)`.
- `SwAudioOutputDescriptor::isFixedVolume()` contains the comment "unit gain if rerouting to external policy" for `REMOTE_SUBMIX` with a policy mix.
- In `AudioPolicyManager::checkAndSetVolume()`, if `isFixedVolume`, `volumeDb = 0.0f`. With the `ring_my_car` flag, `muted = curves.isMuted() && !outputDesc->isFixedVolume(...)`.
- A comment in AudioPolicyManager states: "skip LOOPBACK mixes which use AUDIO_DEVICE_OUT_REMOTE_SUBMIX as they are unaffected by device/stream volume".

So in AOSP, muting STREAM_MUSIC (index 0 or the mute flag) does not mute the capture leg. An OEM device test is still required. Per-player volume set by the playing app (for example `MediaPlayer.setVolume`) affects both legs.

### S9. Playback-capture permission path (5.2, risk 7): CONFIRMED for 17; corrected for older OS versions
Evidence:
- AOSP `frameworks/av/services/audiopolicy/service/AudioPolicyInterfaceImpl.cpp` (17-qpr2): `MixType::PUBLIC_CAPTURE_PLAYBACK` is described as "validated in audio service with a MediaProjection token, and doesn't rely on regular permissions".
- In `media/utils/ServiceUtilities.cpp` (17-qpr2), `isRecordOpRequired(REMOTE_SUBMIX) == false`.
- **On Android 12** (`android12-release` `AudioPolicyInterfaceImpl.cpp`), `getInputForAttr` unconditionally calls `recordingAllowed(...)`. That function checks the RECORD_AUDIO permission, with the op mapped to `OP_RECORD_AUDIO_OUTPUT` for `REMOTE_SUBMIX`.

So:
- RECORD_AUDIO **is** enforced by audioserver on at least API 31. Requesting it is mandatory, not just "because the docs say so".
- The app-op is `RECORD_AUDIO_OUTPUT`, not `RECORD_AUDIO`. That makes "no microphone privacy indicator" LIKELY on 12+, but it is not verified on device.
- Android 13 to 16 were not checked.

### S10. Starting the FGS before consent as `connectedDevice`, then re-calling `startForeground(MEDIA_PROJECTION | CONNECTED_DEVICE)` from the background (2.4 mitigation): CONFIRMED in code, reasoning corrected
Evidence (AOSP `services/core/java/com/android/server/am/ActiveServices.java` and `services/core/java/com/android/server/am/psc/CapabilityController.java`, 17-qpr2):

- The report says "an already-running FGS is not subject to the background *start* restriction". **This is wrong as stated.**
  - On the second and later `startForeground()` calls, ActiveServices re-runs `setFgsRestrictionLocked(...)` ("Check for app state again").
  - If that check is denied, it throws `ForegroundServiceStartNotAllowedException`.
- It passes anyway, for a different reason:
  - CapabilityController gives `PROCESS_CAPABILITY_BFSL` to a process with a non-short FGS ("Grant BFSL for regular (non-short) FGS").
  - `shouldAllowFgsStartForegroundNoBindingCheckLocked` allows `uidBfsl && procstate <= PROCESS_STATE_BOUND_FOREGROUND_SERVICE`.
  - There is also a short `REASON_ACTIVITY_VISIBILITY_GRACE_PERIOD` after the activity becomes invisible.
- The `mediaProjection` type is separately checked through `isAllowedMediaProjectionNoOpCheck(callerUid)` (the custom FGS-type permission), which is satisfied after consent.
- Still UNCERTAIN: whether the WIU capability survives that re-promotion. That matters for S4: volume mute from the background.

### S11. Wi-Fi locks (0.8, 9.3): CONFIRMED, with one more caveat
Evidence: AOSP `packages/modules/Wifi/service/java/com/android/server/wifi/WifiLockManager.java` (17-qpr2).

Confirmed:
- `isAppForeground()` requires `IMPORTANCE_FOREGROUND`. Exemptions exist only for Android Auto projection apps and XR apps.
- `WIFI_MODE_FULL_HIGH_PERF` is converted to `LOW_LATENCY` when `isHighPerfLockDeprecated()` is set on U+.

Caveat: on such devices the "background fallback" HIGH_PERF lock becomes a foreground-only low-latency lock and does nothing during mirroring.

### S12. Other items checked: CONFIRMED
- **Single-use token and callback requirement (2.1):** `createVirtualDisplay` throws `SecurityException` on a second call or a reused token (target 34+), and `IllegalStateException` without a registered callback. Sources: AOSP `MediaProjection.java` Javadoc and code; https://developer.android.com/media/grow/media-projection
- **`startActivityAndCollapse(Intent)` (7.2):** deprecated in 34, "Throws UnsupportedOperationException if called in versions UPSIDE_DOWN_CAKE and up". The reference wording is version-based, not targetSdk-based; use the PendingIntent overload on 34+ either way. `META_DATA_TILE_CATEGORY` with `CATEGORY_CONNECTIVITY` exists, so the report's LIKELY becomes VERIFIED. Source: https://developer.android.com/reference/android/service/quicksettings/TileService
- **`KEY_LOW_LATENCY` is decoder-only; `KEY_LATENCY` is encoder-only and "ignored if the video encoder does not support" it (4.1).** Source: AOSP `MediaFormat.java`.
- **NsdManager (6.2):** `FLAG_NO_PICKER=1`, `FLAG_SHOW_PICKER=2`, `FLAG_USER_APPROVED_ONLY=4` in T Extensions 22. Correction: the `DiscoveryRequest` class itself is T Extensions 12; only the flags, filters and display-name attribute are T Ext 22. `FLAG_NO_PICKER` without the permission at target `CINNAMON_BUN` fails with `FAILURE_PERMISSION_DENIED`. Source: https://developer.android.com/reference/android/net/nsd/DiscoveryRequest
- **Network Security Config (1):**
  - the implicit localhost config from API 37 (cleartext allowed, no CT, no pinning);
  - CT on by default from 37;
  - ECH "enabled" by default for target 37, with `required` mode from 37.2;
  - `usesCleartextTraffic` deprecation "in a future release" (behavior-changes-all), which the Beta 1 notes say is "gated on the future SDK level".

  "Raw sockets are not subject to NSC" remains LIKELY; no primary statement was found.
- **`SCREEN_DIM_WAKE_LOCK` from an FGS process (9.1):** AOSP `PowerManagerService.setWakeLockDisabledStateLocked` disables screen locks only for cached (`>= PROCESS_STATE_TOP_SLEEPING`, inactive) or frozen processes, or for an attributed cached UID. An FGS process qualifies for none of these. Code confirmed; runtime on Samsung is still LIKELY.
- **FGS types (7.1):** the `connectedDevice` prerequisites list includes `CHANGE_WIFI_MULTICAST_STATE`. `mediaProjection`, `mediaPlayback` and `phoneCall` cannot be launched from `BOOT_COMPLETED` when targeting 15+. The mediaProjection entry suggests the Cast SDK as the "alternative". Source: https://developer.android.com/develop/background-work/services/fgs/service-types
- **Android 17 timeline (1):** Beta 1 on Feb 13, Beta 3 platform stability on Mar 26, Beta 4 on Apr 16, Beta 4.1 on Jun 1, 2026, all confirmed. The stable date (June 16, 2026) stays LIKELY: it was not on the release-notes page.

### Corrections to apply to the plan
1. Table 2.4, row 37+ "Écran entier": replace `setSourceEnabled(APP,false)` with `setSourceEnabled(DISPLAY,true)` only, or just `createConfigForDefaultDisplay()`.
2. Wrap `MediaProjectionConfig.Builder()` in `try/catch(UnsupportedOperationException)` and fall back to the static factories.
3. Section 6.1: rewrite "the NSD picker does not cover CASTV2 / AirPlay". The real blockers for the picker path are SSDP, multi-device lists, inbound HTTP from receivers (UNKNOWN) and UDP (UNKNOWN).
4. Section 6.1: the NEARBY_DEVICES group pre-grant is VERIFIED. Document the reset-counter behavior.
5. Section 1 table: background audio hardening applies to all apps on 17. Target 37 adds WIU.
6. Sections 2.3 and 9.1: add the call-end stop, the display-removed stop, and "cannot start while locked".
7. Section 2.4 mitigation: fix the reasoning. Re-promotion is re-checked, and passes thanks to the BFSL capability of a running non-short FGS.
8. Section 5.2: RECORD_AUDIO is enforced by audioserver on at least API 31 (`recordingAllowed`). It is no longer enforced in the 17 AOSP path for PUBLIC_CAPTURE_PLAYBACK.
9. Section 0 / evidence header: AOSP `main` is stale for Android 17. Cite `android17-release` or `android17-qpr2-release`.

### Important unanswered questions
1. Does a picker grant (`FLAG_SHOW_PICKER`) also allow **inbound** TCP from the selected device, such as a TV fetching media from Allcast's HTTP server, and UDP to it, such as Cast Streaming RTP? This decides whether a no-broad-permission mode is possible for Cast and AirPlay.
2. Is `ACCESS_LOCAL_NETWORK` enforced on Wi-Fi Direct (p2p0) and on hotspot/tethering interfaces where the phone is the AP? A "phone hotspot + TV" setup is common.
3. Will Play accept a "Media casting" declaration from an app that deliberately avoids the Output Switcher? What justification text passes review?
4. Is the `app_content_sharing` flag on in all shipping OEM Android 17 builds (Samsung One UI 9, Xiaomi, Oppo)? Do OEM consent dialogs honor `setInitiallySelectedSource`, `setSourceEnabled` and `setAudioRequested`?
5. When `setAudioRequested(true)` is used and the user turns audio off in the dialog, what does `AudioPlaybackCapture` do: silence, an exception, or still capture? Can the app detect it?
6. In single-app mode, is playback capture limited to the selected app's UID? (Still UNKNOWN; no AOSP evidence was found in this pass.)
7. Does the WIU capability survive re-promoting the FGS from the background (S10)? Without it, volume mute fails silently on 17 when targeting 37.
8. Is there a mic privacy indicator or "recording" app-op UI for `OP_RECORD_AUDIO_OUTPUT` on Android 12 to 16 OEM builds, and is RECORD_AUDIO still enforced there?
9. When is the Play target-API-37 deadline for app updates? (No 2027 announcement found.)
