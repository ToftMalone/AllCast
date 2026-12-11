# Allcast: DLNA/UPnP renderer control, live screen to DLNA, browser receiver, local server, shared mux pipeline

> **Removed from the app (December 2026, the owner's decision):** Allcast no longer has DLNA/UPnP nor the browser mode; this report is kept for the record.

Research date: 11 December 2026. Target: Kotlin + Compose app, minSdk 31, targetSdk 37 (Android 17).

**Evidence labels**
- **VERIFIED**: a primary source says so: a spec, official docs, the source code of the named project, or artifact metadata I fetched myself.
- **LIKELY**: secondary sources agree, or it follows directly from verified facts.
- **UNKNOWN**: no reliable evidence was found. It needs device testing.

Sibling reports: `research/google-cast.md` and `research/airplay.md`. Where this report touches their topics (the Cast custom receiver and AirPlay HLS), it only covers how the shared pipeline feeds them.

---

## 0. Summary and decisions

1. **Android 17 adds a platform gate that affects all of this (VERIFIED).** For apps targeting SDK 37, all LAN traffic needs the runtime permission `ACCESS_LOCAL_NETWORK` (permission group `NEARBY_DEVICES`). That covers SSDP multicast send/receive, outgoing TCP to the TV, **and accepting incoming TCP connections**, which is our HTTP server for both TVs and browsers. Without it, UDP fails with `EPERM` and TCP times out. The NsdManager picker exemption does not cover SSDP or our server, so Allcast **must** ask for the permission before DLNA or browser mode. Source: https://developer.android.com/privacy-and-security/local-network-permission
2. **DLNA control.** Write a small Kotlin control point (SSDP + description XML + SOAP + optional GENA), about 1.5–2.5k LOC. Reasons: jUPnP is alive, but it is CDDL-licensed, OSGi-oriented, and its Android bundle pulls in Jetty 9 and javax.servlet. Cling is dead. Use go2tv (MIT, active Dec 2026), async_upnp_client (Apache-2.0) and minidlna as behaviour references.
3. **Files to TVs.** Serve with exact `Content-Length`, `Accept-Ranges: bytes`, correct 206/416 handling, HEAD support, `transferMode.dlna.org`, and `contentFeatures.dlna.org`. Put a full DIDL-Lite in `SetAVTransportURI` with `protocolInfo` = `http-get:*:<mime>:<DLNA params>`. Images: `DLNA.ORG_PN=JPEG_LRG/MED/SM` plus `OP=01` and interactive-mode flags. MP3: `DLNA.ORG_PN=MP3`. MP4 video: no `PN`, `OP=01;CI=0;FLAGS=01700000…`.
4. **Live screen to DLNA TVs is possible but fragile and high-latency.** It is the only realistic "mirroring" for TVs without Cast or AirPlay. Send an endless H.264+AAC MPEG-TS **without chunked encoding and without Content-Length (close-delimited)**. Treat it as best-effort per model and probe it for real before claiming support. Expect **~2–10 s latency** (LIKELY, varies by TV). Some 2012–2018 sets (notably Philips) reportedly accept only MPEG-PS/MPEG-2, which Android cannot produce in hardware. For those, report "not supported" honestly.
5. **`MediaMuxer` cannot write MPEG-TS (VERIFIED).** It supports MPEG_4, WEBM, 3GPP, HEIF and OGG only. `MediaRecorder.OutputFormat.MPEG_2_TS` exists, but it cannot take AudioPlaybackCapture audio and gives no per-frame control, so it is not usable. Write a TS muxer of about 400–700 LOC. RootEncoder's Apache-2.0 Kotlin `mpeg2ts` package is a good template.
6. **Browser mode: serve plain `http://<phone-ip>:<port>/<token>`.** The page is therefore *not a secure context*, so **WebCodecs is unavailable** (`[SecureContext]` in the spec, VERIFIED). MSE, ManagedMediaSource and RTCPeerConnection are available (no `[SecureContext]`, VERIFIED).
   - **Recommended:** WebSocket push of the same stream, played with MSE.
   - **MVP:** send the *DLNA MPEG-TS stream* over WebSocket and play it with **mpegts.js** (Apache-2.0, 60 KB gzipped, latency chasing, iOS 17.1+ ManagedMediaSource). This reuses the TS muxer.
   - **Phase 2:** a native per-frame **fMP4** muxer fed straight to MSE. The Cast custom receiver and HLS-fMP4 (AirPlay) also need this muxer.
   - **Do not use Media3's `FragmentedMp4Muxer` for MSE.** It writes no `tfdt`, uses absolute `base-data-offset`, and cuts fragments only at keyframes (VERIFIED from source). The MSE ISOBMFF byte-stream spec requires `tfdt` and movie-fragment-relative addressing.
   - WebRTC is a later option. It adds about 5.2 MB compressed / 11 MB installed per arm64 ABI and needs its own capture and encode path.
   - HLS via hls.js costs 3–6 s latency. Keep it only as the iOS fallback below 17.1.
7. **Local server.** Write a tiny server on `ServerSocketChannel` (HTTP/1.1 GET/HEAD/Range, close-delimited live bodies, RFC 6455 WebSocket). This gives exact control of the DLNA quirks, no dependency, and only a few hundred KB of code.
   - NanoHTTPD is unmaintained: last release 2.3.1, Aug 2016 (VERIFIED).
   - Ktor server CIO 3.6.2 works on Android in practice (ScreenStream ships it) but is not listed as an Android platform in Ktor's engine table. It is an acceptable alternative for the browser part only.
   - QR codes: Nayuki `io.nayuki:qrcodegen:1.8.0` (MIT, 38 KB jar) rather than ZXing core (Apache-2.0, 596 KB jar).
8. **Pipeline.** One capture → encode stage (MediaProjection → VirtualDisplay → MediaCodec H.264, AudioPlaybackCapture → AAC) feeds an `EncodedFrame` bus. Packetizers (TS, fMP4) sit on the bus, and sinks hang off them: DLNA HTTP, browser WebSocket, Cast receiver WebSocket, HLS segmenter (AirPlay / iOS fallback). Each sink starts at an IDR, has its own timestamp base and a bounded queue, and drops frames until the next IDR when it falls behind.

---

## 1. UPnP/DLNA MediaRenderer control from Android

### 1.1 Permissions and sockets (Android 17)
- **`ACCESS_LOCAL_NETWORK`** (VERIFIED, https://developer.android.com/privacy-and-security/local-network-permission). The page's table lists "Making an outgoing TCP connection – yes; Accepting an incoming TCP connection – yes; Sending a UDP unicast, multicast, broadcast – yes; Receiving … – yes".
  - Raw-socket SSDP/mDNS is named explicitly.
  - It is in the `NEARBY_DEVICES` group. If the user already granted e.g. a Bluetooth permission in that group, there is no second prompt.
  - Errors: UDP gives `EPERM`; TCP "typically result[s] in a timeout".
  - The Output Switcher / NsdManager picker exemptions do not help SSDP or our server.
  - The page also says: "Many media casting scenarios depend on access to the local network … Future APIs and guidance for dealing with casting scenarios will be provided at a later Android Release."
  - Apps targeting below 37 get an implicit grant, but our targetSdk is 37.
- **`WifiManager.MulticastLock`** (VERIFIED, https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock): "Normally the Wifi stack filters out packets not explicitly addressed to this device. Acquiring a MulticastLock will cause the stack to receive packets addressed to multicast addresses … noticeable battery drain."
  - Needs `CHANGE_WIFI_MULTICAST_STATE`, a normal permission.
  - Acquire it only while discovering, or while listening for `NOTIFY`, then release it.
  - M-SEARCH responses are *unicast* to our socket, so they often arrive without the lock. Passive `NOTIFY ssdp:alive/byebye` needs the lock (LIKELY; jUPnP's Android docs describe the same split on the emulator).
- **Socket hygiene (LIKELY, standard practice):**
  - Bind the discovery socket to the Wi-Fi `Network`: `network.bindSocket(datagramSocket)`, or `MulticastSocket.setNetworkInterface(wlanIf)`. When cellular is the default network this matters.
  - Use IPv4. TTL 2 is recommended by UDA (VERIFIED below).
  - Use one ephemeral-port socket for M-SEARCH and responses, and optionally a second socket joined to 239.255.255.250:1900 (with `SO_REUSEADDR`) for NOTIFY.
  - Phone-as-hotspot: the interface is `ap0`/`swlan0`. Enumerate `NetworkInterface`s.

### 1.2 SSDP M-SEARCH (UPnP Device Architecture 1.1, VERIFIED, https://openconnectivity.org/upnp-specs/UPnP-arch-DeviceArchitecture-v1.1.pdf)

Send to the multicast group:
```
M-SEARCH * HTTP/1.1\r\n
HOST: 239.255.255.250:1900\r\n
MAN: "ssdp:discover"\r\n
MX: 2\r\n
ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n
USER-AGENT: Android/17 UPnP/1.1 Allcast/1.0\r\n
\r\n
```
- MX: "MUST be greater than or equal to 1 and SHOULD be less than 5 inclusive". Devices delay their reply by a random 0..MX seconds.
- "Due to the unreliable nature of UDP, control points SHOULD send each M-SEARCH message more than once." Send it 2–3 times about 300–500 ms apart and keep listening for MX+1 s.
- "The TTL for the IP packet SHOULD default to 2."
- Version matching: a device of type `…:xyz:2` "MUST respond to search requests for both that type and …:xyz:1". So `MediaRenderer:1` also finds :2/:3 renderers.
- Responses are `HTTP/1.1 200 OK` with `LOCATION` (the description URL), `ST`, `USN` (`uuid:…::urn:…`), `CACHE-CONTROL: max-age=N`, and `SERVER`. Deduplicate by UDN and expire entries after max-age.
- Also search with `ST: urn:schemas-upnp-org:service:AVTransport:1`. Some renderers are embedded devices, e.g. AV receivers and soundbars (LIKELY).

### 1.3 Device description XML (UDA 1.1, VERIFIED)
`GET LOCATION`. Parse `<root xmlns="urn:schemas-upnp-org:device-1-0">` with `XmlPullParser`, namespace-aware and tolerant:
- `device/deviceType` (`urn:schemas-upnp-org:device:MediaRenderer:1`), `friendlyName`, `manufacturer`, `modelName`, `modelNumber`, `UDN` (`uuid:…`), and `iconList` (show the PNG icon).
- `device/serviceList/service`: `serviceType`, `serviceId`, `SCPDURL`, `controlURL`, `eventSubURL` for `AVTransport:1`, `RenderingControl:1` and `ConnectionManager:1`.
- Recurse into `deviceList` for embedded devices.
- URL resolution: relative URLs resolve against `URLBase` if present (UDA 1.0, deprecated in 1.1), otherwise against the `LOCATION` URL.
- DLNA extras: `<dlna:X_DLNADOC xmlns:dlna="urn:schemas-dlna-org:device-1-0">DMR-1.50</dlna:X_DLNADOC>` shows a DLNA-certified renderer. Samsung exposes `sec:` elements.
- Optionally fetch each `SCPDURL` and read `allowedValueList` for `A_ARG_TYPE_SeekMode` (`REL_TIME` / `ABS_TIME` / `TRACK_NR`) and `allowedValueRange` for `Volume`. This avoids guessing.

### 1.4 ConnectionManager `GetProtocolInfo`
`GetProtocolInfo` → `Sink` is a CSV of `protocol:network:contentFormat:additionalInfo` entries, e.g. `http-get:*:video/mp4:*`, `http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG`.
- Use it to pick the MIME type the TV lists. Error 714 "Illegal MIME-type" in AVTransport v1 means "The specified resource has a MIME-type which is not supported" (VERIFIED, AVTransport v1 spec).
- async_upnp_client also uses the Sink list to decide whether to send `*` or detailed DLNA features (VERIFIED, source below).
- Caveat: a listed format is not proof the player can play it. MirrorCast found "The GetProtocolInfo response proudly lists MPEG-TS profiles — yet the file player rejects them" (LIKELY, Philips-era sets).

### 1.5 AVTransport SOAP (AVTransport:1 Service Template, VERIFIED, https://upnp.org/specs/av/UPnP-av-AVTransport-v1-Service.pdf)

**Required actions:** `SetAVTransportURI`, `GetMediaInfo`, `GetTransportInfo`, `GetPositionInfo`, `GetDeviceCapabilities`, `GetTransportSettings`, `Stop`, `Play`, `Seek`, `Next`, `Previous`.
**Optional actions:** `Pause`, `SetNextAVTransportURI`, `SetPlayMode`, `GetCurrentTransportActions`, `Record`.
**Seek modes:** only `TRACK_NR` is required. `REL_TIME` and `ABS_TIME` are optional. Check the SCPD and feature-detect.

**Transport states:** `STOPPED`, `PLAYING`, plus optional `TRANSITIONING`, `PAUSED_PLAYBACK`, `NO_MEDIA_PRESENT`, …

**Error codes:**

| Code | Meaning |
|---|---|
| 701 | Transition not available |
| 702 | No contents |
| 704 | Format not supported |
| 705 | Transport locked |
| 714 | Illegal MIME-type |
| 715 | Content BUSY |
| 716 | Resource not found |
| 718 | Invalid InstanceID |

Envelope (UDA 1.1 §3, VERIFIED header names):
```
POST <controlURL> HTTP/1.1
HOST: 192.168.1.50:9197
CONTENT-TYPE: text/xml; charset="utf-8"
SOAPACTION: "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI"
CONTENT-LENGTH: <n>
USER-AGENT: Android/17 UPnP/1.1 Allcast/1.0

<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"
            s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
 <s:Body>
  <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
   <InstanceID>0</InstanceID>
   <CurrentURI>http://192.168.1.23:8765/m/7f3c…/clip.mp4</CurrentURI>
   <CurrentURIMetaData>&lt;DIDL-Lite …&gt;…&lt;/DIDL-Lite&gt;</CurrentURIMetaData>
  </u:SetAVTransportURI>
 </s:Body>
</s:Envelope>
```
- Use the exact `serviceType` from the description, normally `:1`, in both `SOAPACTION` and `xmlns:u`.
- go2tv retries with `M-POST` when the device rejects POST, which UDA allows (VERIFIED in go2tv `soapcalls`).
- Parse faults: `s:Fault/detail/UPnPError/errorCode`.

Other actions (arguments VERIFIED in the spec):
- `Play`: `InstanceID=0`, `Speed=1`.
- `Pause`: `InstanceID=0`. Optional, so if it fails with 401/602, hide the pause button for that TV.
- `Stop`: `InstanceID=0`.
- `Seek`: `InstanceID=0`, `Unit=REL_TIME`, `Target=H:MM:SS` (e.g. `0:01:23`). Fall back to `ABS_TIME` if the SCPD lists only that.
- `GetPositionInfo` → `Track`, `TrackDuration`, `TrackMetaData`, `TrackURI`, `RelTime`, `AbsTime`, `RelCount`, `AbsCount`. Values may be `NOT_IMPLEMENTED`.
- `GetTransportInfo` → `CurrentTransportState`, `CurrentTransportStatus` (`OK` / `ERROR_OCCURRED`), `CurrentSpeed`.
- `GetMediaInfo` → `CurrentURI`, `MediaDuration`, …. Use it to detect that another controller took over the TV.

**DIDL-Lite for `CurrentURIMetaData`.** XML-escape the whole document inside the SOAP body.
```xml
<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
           xmlns:dc="http://purl.org/dc/elements/1.1/"
           xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"
           xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/"
           xmlns:sec="http://www.sec.co.kr/">
 <item id="0" parentID="-1" restricted="1">
  <dc:title>IMG_2041</dc:title>
  <upnp:class>object.item.imageItem.photo</upnp:class>   <!-- videoItem / audioItem.musicTrack -->
  <res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000"
       size="2481123" resolution="4000x3000">http://192.168.1.23:8765/m/…/IMG_2041.jpg</res>
 </item>
</DIDL-Lite>
```
- For video add `duration="0:03:12.000"`. For audio add `upnp:artist` and `upnp:album`, and `upnp:albumArtURI` if wanted.
- async_upnp_client builds exactly this shape: `id="0" parent_id="-1"`, `protocol_info = "http-get:*:{mime}:{dlna_features}"` (VERIFIED, https://github.com/StevenLooman/async_upnp_client, `profiles/dlna.py`).
- Sony's DLNA examples also send a populated DIDL (https://github.com/sonydevworld/audio_control_api_examples/blob/master/DLNA/AVTransport/play_file.adoc).
- **Never send empty metadata.** An LG webOS user got SOAP faults with an empty `CurrentURIMetaData` (LIKELY, Stack Overflow 51728337).

**State loop:** poll `GetTransportInfo` and `GetPositionInfo` at 1 Hz while the UI is visible, and every 5 s in the background service. Many TVs go `TRANSITIONING` → `PLAYING`. For images several TVs report `PLAYING` or `STOPPED` inconsistently, so for photos treat a successful `SetAVTransportURI` + `Play` as success (UNKNOWN per model).

### 1.6 RenderingControl (VERIFIED, https://upnp.org/specs/av/UPnP-av-RenderingControl-v1-Service.pdf)
- `GetVolume`, `SetVolume`, `GetMute` and `SetMute` are all **optional**. Only `ListPresets` and `SelectPreset` are required.
- `SetVolume(InstanceID=0, Channel=Master, DesiredVolume=<ui2>)`. Read the range from the SCPD's `allowedValueRange`, typically 0–100.
- Hide volume controls if the actions are absent or fault. Some TVs accept the call and ignore it (UNKNOWN per model).

### 1.7 GENA eventing (optional) (UDA 1.1 §4, VERIFIED)
- Subscribe:
  ```
  SUBSCRIBE <eventSubURL> HTTP/1.1
  HOST: …
  CALLBACK: <http://phone:port/evt/<id>>
  NT: upnp:event
  TIMEOUT: Second-1800
  ```
  The response carries `SID` and `TIMEOUT`. Renew before expiry with `SUBSCRIBE` + `SID`, and end with `UNSUBSCRIBE`.
- Events arrive as `NOTIFY` with `NT: upnp:event`, `NTS: upnp:propchange`, `SID` and `SEQ`. The body is a `propertyset` whose `LastChange` holds an escaped `<Event xmlns="urn:schemas-upnp-org:metadata-1-0/AVT/"><InstanceID val="0"><TransportState val="PLAYING"/>…`. `LastChange` is a *required* state variable in AVTransport v1 (VERIFIED).
- Recommendation: polling is the source of truth. GENA only shortens reaction time, e.g. end of track. It needs our HTTP server to accept incoming connections, which needs the Android 17 permission anyway.

### 1.8 DLNA `protocolInfo` 4th field and HTTP headers

**Parameters.** The DLNA guidelines are paywalled. The definitions below come from the bit tables in async_upnp_client (Apache-2.0) and minidlna (GPL), which agree.
- `DLNA.ORG_PN=<profile>`: media format profile. Examples: `JPEG_SM` (≤640×480), `JPEG_MED` (≤1024×768), `JPEG_LRG` (≤4096×4096), `JPEG_TN` (≤160×160), `PNG_LRG`, `MP3`, `AAC_ISO_320`, `AAC_ISO`, `AVC_MP4_*`, `AVC_TS_*_ISO`.
  - JPEG size limits are VERIFIED from gupnp-dlna `data/jpeg.xml` (https://gitlab.gnome.org/GNOME/gupnp-dlna).
  - *Omit* PN when you cannot guarantee conformance. A wrong PN is worse than none (LIKELY).
- `DLNA.ORG_OP=ab`: a=time-seek (`TimeSeekRange.dlna.org`), b=byte-range (`Range`). `01` = byte seek only. This is what we support for files. `00` = no seek, which suits live streams.
- `DLNA.ORG_PS`: play speeds. Omit it.
- `DLNA.ORG_CI=0|1`: 1 = transcoded/converted. go2tv and Clementine set `CI=1` for streams generated on the fly.
- `DLNA.ORG_FLAGS=<8 hex digits><24 zeros>` (VERIFIED, async_upnp_client `DlnaOrgFlags`; minidlna `upnpglobalvars.h`):

  | Bit | Hex | Meaning |
  |---|---|---|
  | 31 | 80000000 | sender-paced |
  | 30 | 40000000 | limited-op time seek |
  | 29 | 20000000 | limited-op byte seek |
  | 28 | 10000000 | play-container |
  | 27 | 08000000 | S0 increasing |
  | 26 | 04000000 | Sn increasing |
  | 25 | 02000000 | RTSP pause |
  | 24 | 01000000 | streaming transfer mode |
  | 23 | 00800000 | interactive transfer mode |
  | 22 | 00400000 | background transfer mode |
  | 21 | 00200000 | connection stalling |
  | 20 | 00100000 | DLNA v1.5 |

- minidlna's defaults (VERIFIED in code): `DLNA_V1_5 | HTTP_STALLING | TM_B`, plus `TM_S` for A/V or `TM_I` for images. That gives **`01700000…` for audio/video** and **`00f00000…` for images**. Clementine's DLNA PR uses the same `01700000…` "covering streaming, background and stalled transfers, DLNA 1.5" (https://github.com/clementine-player/Clementine/pull/7644).

**Recommended `protocolInfo` strings for Allcast.** Each starts with `http-get:*:`.

| Media | MIME | 4th field | Status |
|---|---|---|---|
| JPEG photo (re-encoded ≤ 4096²) | `image/jpeg` | `DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=00f00000000000000000000000000000` (use `JPEG_MED`/`JPEG_SM` when smaller) | LIKELY: minidlna serves images this way |
| PNG | `image/png` | `DLNA.ORG_PN=PNG_LRG;DLNA.ORG_OP=01;…FLAGS=00f0…` | LIKELY. Safer to send JPEG. |
| MP4/H.264(+AAC) file | `video/mp4` | `DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000` (no PN) | LIKELY |
| MP3 | `audio/mpeg` | `DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=0170…` | LIKELY: Clementine notes some renderers need `PN=MP3`, and minidlna does the same |
| AAC in M4A | `audio/mp4` (some TVs list `audio/x-m4a`; pick whichever the Sink lists) | `DLNA.ORG_PN=AAC_ISO_320;OP=01;CI=0;FLAGS=0170…`. Drop PN if bitrate > 320 kb/s. | LIKELY |
| Live TS (screen) | `video/mpeg` first; also try `video/mp2t` if listed | `DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000` (no PN at first) | LIKELY / UNKNOWN per TV |

Fallback: if `SetAVTransportURI` fails with 714 or the TV refuses to play, retry once with the 4th field `*`. async_upnp_client does this when the Sink lists `*` for the MIME type.

**Per-brand notes**

*Samsung (Tizen; older Orsay)*
- Requests carry a User-Agent containing `SEC_HHP_…`. minidlna and Jellyfin detect Samsung with it (VERIFIED in code/profiles).
- Samsung sends `getcontentFeatures.dlna.org: 1` and `getCaptionInfo.sec: 1`, and **may send two HEAD probes before the GET** (VERIFIED as an implementer comment in go2tv `httphandlers.go`: "Single-use stream: a HEAD probe (Samsung sends two) must not close it").
- Older Samsung models send `transferMode.dlna.org: Interactive` for video. minidlna tolerates it (VERIFIED in code).
- 2012 models speak HTTP/1.0 and reject chunked bodies (VERIFIED, Gerbera PR 3954, UE55ES8000).
- Subtitles: `sec:CaptionInfoEx` in DIDL and a `CaptionInfo.sec` response header.
- MIME quirks: `video/x-mkv` for MKV and `audio/x-flac` (VERIFIED, Jellyfin profile).
- Direct-play containers in the Jellyfin profile: MP4 (H.264/MPEG-4 + AAC/MP3); TS (H.264/MPEG-2 + AC3/AAC/MP3/E-AC3); JPEG.

*LG (webOS)*
- User-Agent contains `LG`.
- Jellyfin's LG profile serves TS as `video/mpeg` and plays TS/MP4 with H.264/HEVC + AAC/AC3/MP3 (VERIFIED, profile XML).
- `TimelineOffsetSeconds=10` in Jellyfin's LG profile suggests position reporting quirks (UNKNOWN meaning).
- On webOS 26 the native player range-requests the end of an MPEG-TS to compute duration, and a malformed `Content-Range` broke playback. This is a NextPVR forum report from July 2026 (LIKELY). A separate report has TS live streams freezing after 1–2 s in IPTV apps on webOS 26 (LIKELY, LG developer forum, Aug–Oct 2026; not DLNA-specific).

*Sony (Bravia; Android/Google TV)*
- Has a built-in DLNA renderer: Settings → Network & Internet → Home network setup → Renderer, with "Renderer function" and "Renderer access control". The default is automatic access permission, and a "Custom settings" option exists (VERIFIED, Sony help guide, e.g. https://helpguide.sony.net/tv/kaep1/v1/en/06-03_01.html).
- Requests carry `X-AV-Client-Info` with the model. Jellyfin's Sony 2014 profile uses `AVC_TS_HD_*_ISO` PNs with `video/mpeg` (188-byte TS) and `*_T` PNs with `video/vnd.dlna.mpeg-tts` (192-byte timestamped TS) (VERIFIED, profile XML).

*Philips*
- Setting: "Digital Media Renderer – DMR", on by default; the manuals say to switch it on "to receive multimedia files from smartphones or tablets" (VERIFIED, Philips manuals, e.g. https://www.documents.philips.com/assets/20230412/7ca98a42ee5042d9980dafe200c07e64.pdf).
- Android-based Philips sets appear as "Philips TV DMR" (LIKELY).
- For 2012–2018 non-Android Philips sets, MirrorCast found live MPEG-TS rejected and MPEG-PS (MPEG-2 + AC3) working (LIKELY).

*Freebox*
- The Freebox Révolution (V6) Player gained a DLNA renderer role in 2014, and BubbleUPnP lists it as "Freebox Player" (LIKELY: Next INpact / Univers Freebox articles, e.g. https://www.universfreebox.com/article/51077/Envoyez-tous-vos-medias-de-votre-mobile-sur-votre-Freebox-BubbleUPnP-se-met-a-jour).
- Pop/Ultra Players are Android TV/Google TV based. Whether they have a DLNA renderer is UNKNOWN; use Cast there if available.
- The Freebox Player also offers AirMedia (AirPlay) (LIKELY).

*Panasonic*
- User-Agent `Panasonic MIL DLNA`. DMR must be enabled in TV settings (LIKELY: Jellyfin profile; AirBeamTV docs).

**HTTP header rules for our media server** (VERIFIED from minidlna/go2tv code unless marked)
- Every A/V response, GET or HEAD:
  - `Content-Type`
  - `transferMode.dlna.org: Streaming` for audio/video, `Interactive` for images. minidlna answers **406** when a client asks for Streaming on an image, and for Interactive on non-images unless the client is Samsung. Echo the requested mode if it is valid.
  - `contentFeatures.dlna.org: <same 4th field as in DIDL>`. Send it at least when the request has `getcontentFeatures.dlna.org: 1`; sending it always is harmless (LIKELY).
  - `realTimeInfo.dlna.org: DLNA.ORG_TLAG=*` (minidlna and go2tv send it)
  - `Accept-Ranges: bytes` (files only)
  - `Connection: close` or keep-alive
  - `Server:`
- **HEAD** must return exactly the GET headers, including `Content-Length` for files, and no body.
- **Range** (RFC 9110 §14, https://www.rfc-editor.org/rfc/rfc9110#section-14):
  - `Range: bytes=a-b` / `a-` / `-n` → `206 Partial Content` with `Content-Range: bytes a-b/size` and `Content-Length: b-a+1`.
  - Unsatisfiable → `416` with `Content-Range: bytes */size`.
  - Answer `bytes=0-` with 206; some renderers expect it (LIKELY).
  - Multi-range: answer only the first range, or send a 200 full body. Ignoring Range is allowed.
  - "Bounded range probes need exact answers"; anything else aborts playback (LIKELY, MirrorCast).
  - Phone MP4s may keep `moov` at the end, so TVs *will* jump to the end. Range support is mandatory.
- `TimeSeekRange.dlna.org`: do not advertise it (`OP=01`). If a client sends it anyway, answer 406 or ignore it.
- **Sizes:** some renderers mishandle lengths ≥ 2³¹ (MirrorCast saw a 4 GB length wrap into a nonsense range). For files over 2 GiB this is UNKNOWN per TV; test and warn.
- **URL hygiene** (LIKELY):
  - Use an IPv4 literal, not a hostname. The HA DLNA docs recommend an IP.
  - Use a short ASCII path ending with the right extension (`/m/<id>/video.mp4`). No spaces or apostrophes; upmpdcli had an apostrophe bug.
  - Use a **new URL per cast**, because TVs cache.
- **Photos:**
  - Decode HEIC/HEIF and rotate per EXIF on the phone, then re-encode JPEG ≤ 3840×2160 or ≤ 4096² for `JPEG_LRG`. TV support for HEIC and EXIF orientation is UNKNOWN per model, so do not rely on it.
  - Serve with exact `Content-Length`.
- **Phone videos are often HEVC and/or HDR (HLG, HDR10+, Dolby Vision).**
  - `GetProtocolInfo` tells us MIME types, not codecs.
  - Offer "convert for this TV" (Media3 Transformer → H.264 SDR) as a real feature after a failed attempt, or for known-incompatible files.
  - The photo picker can transcode HDR to SDR only for videos ≤ 1 minute (VERIFIED, https://developer.android.com/training/data-storage/shared/photo-picker), so it is not a general solution.

### 1.9 Open-source references

| Project | Role | Licence | Status (Dec 2026) | Use for |
|---|---|---|---|---|
| **go2tv** (https://github.com/alexballas/go2tv) | DLNA + Cast sender, includes desktop screencast to DLNA | MIT | Active, last commit 8 Dec 2026 (VERIFIED, clone) | Best behavioural reference: SOAP builders, GetProtocolInfo check, DLNA headers, HEAD and live-stream handling, `video/mpeg` live TS |
| async_upnp_client (https://github.com/StevenLooman/async_upnp_client) | Python UPnP/DLNA control point (Home Assistant) | Apache-2.0 | Active | DLNA flag enums, DIDL construction, Sink-based feature choice |
| minidlna / ReadyMedia (https://sourceforge.net/projects/minidlna/) | DMS | GPL-2.0 | Maintenance | Header/flag behaviour with Samsung quirks (read, do not copy) |
| Gerbera (https://github.com/gerbera/gerbera) | DMS | GPL-2.0 | Active | PR 3954: close-delimited transcoded streams for Samsung 2012 |
| Jellyfin DLNA plugin (https://github.com/jellyfin/jellyfin-plugin-dlna) | DMS + device profiles | GPL-3.0 | Active (Oct 2026) | Per-brand profiles: MIME quirks, PNs, TS vs MP4 |
| jUPnP (https://github.com/jupnp/jupnp) | Java UPnP stack, Cling fork | CDDL-1.0 | Active (4.0.0.M1, Nov 2026; commit 11 Dec 2026) | Candidate stack; its Android bundle depends on Jetty 9 + javax.servlet. Heavy for our needs. |
| Cling (4thline) | Java UPnP stack | LGPL/CDDL | **Dead** ("no-longer maintained", per the jUPnP README) | Do not use |
| gupnp / gupnp-av / gupnp-dlna / Rygel (GNOME) | C UPnP stack, DMS/DMR | LGPL | Active | DLNA profile data (`gupnp-dlna/data/*.xml`), renderer behaviour |
| upmpdcli, gmrender-resurrect | Audio DMR | LGPL/GPL | Active | Test renderers on a Raspberry Pi/Linux PC |
| Kodi (Platinum UPnP) | DMR/DMS | GPL | Active | Test renderer; plays almost anything |
| BubbleUPnP | Android controller | Closed | Active | Black-box compatibility reference; it lists the Freebox Player |

**Decision.** Write our own control point: about 300 LOC SSDP, 300 LOC description/SCPD parsing, 400 LOC SOAP actions, 200 LOC DIDL, 300 LOC GENA (optional). It is small, dependency-free and Apache/MIT-clean. Test against Kodi, Rygel and gmrender-resurrect on a PC, then real TVs.

---

## 2. Live screen to DLNA renderers

### 2.1 What TVs accept: evidence

| Evidence | What it shows | Status |
|---|---|---|
| go2tv "Cast Desktop" (MIT, Dec 2026) | Serves the screencast to DLNA as plain 188-byte MPEG-TS with **`Content-Type: video/mpeg`** ("DLNA uses video/mpeg for this wire format"), `transferMode.dlna.org: Streaming`, `realTimeInfo.dlna.org: DLNA.ORG_TLAG=*`, `contentFeatures` with `CI=1`, **no Content-Length**. HEAD probes must not consume the live reader. | VERIFIED (code). Which TVs work is not documented. |
| Gerbera PR 3954 | Samsung UE55ES8000 (2012) sends `HEAD … HTTP/1.0` with `getcontentFeatures.dlna.org: 1` and said "file not supported" for all chunked transcoded streams. Switching to **no Content-Length, no chunked, end = connection close** made them play. | VERIFIED (PR text with test table) |
| Clementine PR 7644 | Sends streams to DLNA renderers "without chunked encoding … the body runs until the connection closes", `OP=00;CI=1;FLAGS=01700000…`. Rationale: "many TVs can't handle chunked responses". Tested only on Rygel. | LIKELY |
| MirrorCast for macOS (PolyForm-NC) | Philips-era sets: "Endless chunked responses are refused." It serves the live stream with a fake `Content-Length` (< 2³¹), `Accept-Ranges` and exact range answers, plus about 20 MiB (~20 s) pre-fill. The default container is MPEG-PS (MPEG-2 + AC3) because the TS profiles were rejected. | LIKELY (README; no per-model log) |
| pulseaudio-dlna | Has `--fake-http-content-length` (100 GB) for renderers that need a length. | LIKELY |
| Emby forum | A Samsung TV resets the TCP connection after ~20 packets of a transcoded `mp2t` stream with length 0. | LIKELY (anecdote) |
| AirBeamTV "Mirror for Samsung TV" | Vendor claims 1–3 s latency on Samsung 2012+ without a TV app. Protocol undisclosed. | UNKNOWN mechanism |
| LG webOS 26 | Native player probes the end of TS streams; IPTV TS freezes after 1–2 s in Aug–Oct 2026 reports. | LIKELY (anecdotes) |
| Sony Bravia | Jellyfin profile accepts H.264/AAC-or-AC3 in TS with `AVC_TS_*_ISO` PNs. Live endless behaviour UNKNOWN. | VERIFIED profile / UNKNOWN live |
| Freebox Révolution Player | DLNA renderer exists; live TS behaviour UNKNOWN. | UNKNOWN |

**Conclusion.**
- No primary source guarantees that any TV brand accepts an endless TS.
- The most compatible delivery is **HTTP/1.1 200, `Content-Type: video/mpeg`, no `Content-Length`, no `Transfer-Encoding`, `Connection: close`**. Use the same response for HTTP/1.0 requests.
- Keep a **"fake length" mode** (`Content-Length: 2147483000`, exact answers to bounded range probes from a byte-addressed ring buffer) as fallback #2 for sets that refuse length-less bodies.
- **Chunked transfer as fallback #3.**
- Remember per TV which mode worked, keyed by UDN and model.
- Product rule ("never fake"): run a **real probe**. Start the stream, check that the TV issues a GET and keeps reading at roughly the stream bitrate for more than 5 s, and that the transport state is `PLAYING`. If any check fails, tell the user that this TV does not support live mirroring and offer Cast, AirPlay or the browser instead.

### 2.2 Recommended live endpoint

`GET /live/<token>.ts`. Answer HEAD with the same headers, no body, without attaching a reader.
```
HTTP/1.1 200 OK
Content-Type: video/mpeg
transferMode.dlna.org: Streaming
contentFeatures.dlna.org: DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=01700000000000000000000000000000
realTimeInfo.dlna.org: DLNA.ORG_TLAG=*
Cache-Control: no-cache
Connection: close
Server: Android/17 UPnP/1.0 Allcast/1.0
```
- Ignore `Range` on the live URL and answer 200; ignoring Range is allowed by RFC 9110.
- Each new GET gets its own cursor into a shared ring buffer. It starts with PAT+PMT, then waits for the next IDR, or starts at the last cached IDR. Do not refuse second connections, because TVs often reconnect. go2tv returns 503 on concurrent readers; a fan-out ring buffer is better.
- DIDL for the live stream:
  - `upnp:class` = `object.item.videoItem` (some servers use `videoItem.videoBroadcast`; UNKNOWN which is safer)
  - `dc:title` = "Allcast – Screen"
  - `<res protocolInfo="http-get:*:video/mpeg:DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=0170…">`
  - no `size`, no `duration`
- Sender-paced flag (bit 31): semantically right for live but UNKNOWN support. Keep it off by default.

### 2.3 HLS on DLNA renderers
- No source shows Samsung, LG, Sony or Philips DMRs accepting `application/vnd.apple.mpegurl` via `SetAVTransportURI`.
- A JRiver thread notes "the majority of DLNA renderers are unlikely to know how to handle a HLS stream" (LIKELY).
- BubbleUPnP does "no video transcoding for DLNA renderers (TVs in particular)" (LIKELY).
- Samsung's AVPlay supports HLS inside Tizen *apps*, but that is not the DMR (VERIFIED docs, https://developer.samsung.com/smarttv/develop/guides/multimedia/adaptive-streaming.html).
- **Status: UNKNOWN or unlikely. Do not rely on it.** An optional experiment: if the Sink list contains `application/vnd.apple.mpegurl` or `application/x-mpegURL`, try HLS. It would not be lower latency anyway.

### 2.4 Expected latency
- LIKELY 2–10 s, and higher on TVs that pre-buffer heavily. MirrorCast's approach implies about 20 s.
- Components: encoder GOP (1–2 s IDR interval needed for joining), the TV's demux/probe buffer (often 1–3 MB or several seconds), and the HTTP reconnect probes.
- TS cannot get much below about 1.5 s on TV players. Measured on a GStreamer TV (Philips 55OLED760): 7.3 s from its GET to PLAYING whatever the byte rate: GStreamer 1.18 playbin3 buffers 5 s of wall time plus ~2.2 s, caught up afterwards by slowing the stream's media clock; see §2.7. **Label this mode "Screen to TV (delayed)", not "mirroring",** unless measurements show otherwise.

### 2.5 MuxerTS: why custom, and what it needs
- **`MediaMuxer` output formats:** `MUXER_OUTPUT_MPEG_4`, `WEBM`, `3GPP`, `HEIF`, `OGG`. **No TS** (VERIFIED, https://developer.android.com/reference/android/media/MediaMuxer.OutputFormat).
- `MediaRecorder.OutputFormat.MPEG_2_TS` ("H.264/AAC data encapsulated in MPEG2/TS") exists (VERIFIED, https://developer.android.com/reference/android/media/MediaRecorder.OutputFormat). However, MediaRecorder cannot take an AudioPlaybackCapture `AudioRecord` as its source, and gives no keyframe or frame control. Not suitable.
- Media3 `media3-muxer` 1.11.x/1.12.0-rc01 has `Mp4Muxer` and `FragmentedMp4Muxer` only (VERIFIED, https://developer.android.com/reference/androidx/media3/muxer/package-summary).
- FFmpeg via ffmpeg-kit: ffmpeg-kit was retired in 2025 (LIKELY), and LGPL/GPL obligations plus 10+ MB size make it a poor fit.

**Minimal H.264 + AAC TS muxer checklist**
- **Packets:** 188 bytes, sync `0x47`; 13-bit PID; `payload_unit_start_indicator` on the first packet of each PES or section; a 4-bit `continuity_counter` per PID, incremented only on packets with payload. Fill the last packet of a PES with **adaptation-field stuffing (0xFF)**, never payload padding.
- **PSI:**
  - PAT on PID 0: `table_id 0x00`, program 1 → PMT PID e.g. `0x1000`.
  - PMT: `table_id 0x02`, `PCR_PID` = video PID `0x100`; ES loop `stream_type 0x1B` (H.264) PID `0x100`, `stream_type 0x0F` (AAC ADTS) PID `0x101`.
  - `pointer_field 0x00` before each section, then CRC-32/MPEG-2 (poly 0x04C11DB7, init 0xFFFFFFFF, no reflection, no final XOR).
  - Send PAT+PMT **before every IDR and at least every 100–500 ms**. ETSI TR 101 290 flags PAT/PMT gaps > 0.5 s (VERIFIED, https://www.etsi.org/deliver/etsi_tr/101200_101299/101290/01.04.01_60/tr_101290v010401p.pdf). RootEncoder resends PSI every 40 packets or on keyframes (VERIFIED).
- **PCR:** in the video PID's adaptation field (`PCR_flag`): 33-bit base (90 kHz) + 6 reserved bits + 9-bit extension (27 MHz). Interval **≤ 100 ms**; TR 101 290 says the old 40 ms limit was removed in 2005 (VERIFIED). Keep PCR monotonic, a little behind DTS. Muxers commonly use a 0.1–0.7 s PTS-to-PCR offset (LIKELY; ffmpeg `muxdelay` defaults to 0.7 s). For latency use about 100–200 ms and test on TVs.
- **Random access:** set `random_access_indicator` (adaptation field) on the first packet of each IDR PES.
- **PES:**
  - `00 00 01`, `stream_id 0xE0` (video) / `0xC0` (audio), `PES_packet_length`. 0 (unbounded) is allowed for video; give the exact length for audio.
  - Flags `0x80`, then `PTS_DTS_flags` (`0x80` PTS only when there are no B-frames, `0xC0` when DTS ≠ PTS), header length, 5-byte PTS/DTS with marker bits.
  - Timestamps are 90 kHz, 33-bit wrap. TR 101 290: PTS interval ≤ 700 ms.
- **H.264 payload:**
  - Annex-B with start codes, which MediaCodec already outputs.
  - **Prepend an AUD NAL `00 00 00 01 09 F0` to every access unit.** H.222.0 §2.14 requires an access unit delimiter in each AVC access unit in TS/PS (LIKELY: quoted from the Amd.3 text on x264-devel and a GNOME bug; current edition paywalled). RootEncoder does this (VERIFIED).
  - **SPS+PPS before every IDR.** Use `MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES = 1` (API 29, VERIFIED, https://developer.android.com/reference/android/media/MediaFormat#KEY_PREPEND_HEADER_TO_SYNC_FRAMES; "the component will fail to configure" if unsupported). Otherwise inject them from `csd-0`/`csd-1`.
- **AAC payload:**
  - MediaCodec `audio/mp4a-latm` outputs **raw AAC frames** ("this is raw AAC packets, not packaged in LATM!", VERIFIED, https://developer.android.com/reference/android/media/MediaCodec), and `csd-0` = AudioSpecificConfig.
  - For TS, wrap each frame in a 7-byte **ADTS** header: syncword 0xFFF, MPEG-4, `protection_absent=1`, `profile=objectType-1`, sampling-frequency index, channel configuration, 13-bit frame_length including the header, buffer fullness 0x7FF.
  - Packing 1–4 frames per PES is a trade-off between overhead and latency.
- **Always include an audio track.** Encode silence when nothing is playing or capture is not allowed. Several TVs stall or refuse video-only streams (LIKELY: go2tv "Audio is always captured so the renderer receives a complete stream"; MirrorCast "keeps audio flowing on static screens").
- **Static screens:** a VirtualDisplay produces no frames when nothing changes. Set `KEY_REPEAT_PREVIOUS_FRAME_AFTER` (µs) on the surface-input encoder (VERIFIED, MediaFormat docs) so frames keep flowing, e.g. 100 ms.
- **Optional M2TS (192-byte) variant** for `video/vnd.dlna.mpeg-tts`: prepend a 4-byte arrival timestamp to each packet. Only if a TV lists only that MIME (LIKELY Sony).

**Open-source TS muxers to learn from**

| Project | Language | Licence | Notes |
|---|---|---|---|
| **RootEncoder** `srt/src/main/java/com/pedro/srt/mpeg2ts/*` (https://github.com/pedroSG94/RootEncoder) | Kotlin | Apache-2.0 | `MpegTsPacketizer`, `Pes`, `psi/{Pat,Pmt,Sdt,PsiManager}`, `packets/{H264Packet,H265Packet,AacPacket,OpusPacket}`. Inserts AUD `09 F0` and SPS/PPS on keyframes; builds ADTS; PTS only (no DTS); PAT every 40 packets or on keys. Active (commit 25 Nov 2026). (VERIFIED) |
| mux.js (videojs) | JS | Apache-2.0 | TS→fMP4 transmuxer in JS (demux side); good for reading PES/PSI rules |
| hls.js `src/demux/tsdemuxer.ts` | TS | Apache-2.0 | Robust TS demux; tells you what browsers tolerate |
| mpegts.js | TS/JS | Apache-2.0 | TS demux + fMP4 remux for MSE (also our browser player, see §3) |
| FFmpeg `libavformat/mpegtsenc.c` | C | LGPL-2.1+ | Reference behaviour (PCR, PSI cadence); do not link |

**Validation tools:** `ffprobe -show_packets`, `tsduck` (`tsanalyze`), and VLC; check TR 101 290 priority-1/2 errors. Then test on TVs.

### 2.6 Encoder settings for TV compatibility (LIKELY; validate per device)
- H.264 **High or Main profile, level 4.0/4.1**, 1920×1080 (or 1280×720) at 30 fps.
- Bitrate: VBR/CBR 4–8 Mb/s at 1080p; Wi-Fi to the TV is the bottleneck.
- `KEY_I_FRAME_INTERVAL` = 1 s for TS sinks, because TVs join and recover at IDRs.
- `KEY_MAX_B_FRAMES = 0` (the default, VERIFIED).
- `KEY_PREPEND_HEADER_TO_SYNC_FRAMES = 1`.
- `KEY_REPEAT_PREVIOUS_FRAME_AFTER = 100_000`.
- `KEY_LATENCY = 1` if supported (VERIFIED key; check the output format).
- `KEY_PRIORITY = 0` (realtime).
- **Fixed output canvas:** keep 1920×1080 landscape and letterbox portrait content with GL rather than renegotiating the resolution on rotation. TVs handle mid-stream SPS resolution changes poorly (LIKELY).
- AAC-LC 48 kHz stereo at 128–192 kb/s. AC3 would be safer on some old Samsungs (Jellyfin transcodes TS to H.264+AC3 for Samsung), but Android has no AC3 encoder (LIKELY), so AAC is the only option.

### 2.7 Latency on GStreamer renderers: playbin3 buffers 7 s of wall time; caught up by the media clock (Philips 55OLED760, 2026-12)

**Observation (journals of 2026-12, Philips 55OLED760/12, Google TV; its renderer is built on the Portable SDK for UPnP
1.14.6 and fetches with `GStreamer souphttpsrc 1.18.3 libsoup/2.70.0`).** The live MPEG-TS plays, 6–7 s late (the
owner's measure). Without padding: about 7 s from the TV's GET to PLAYING at a still screen's 220 kB/s. With the
stream padded to 12 Mbit/s with null packets and a 1 MB burst (Allcast at the time): `TV's GET → PLAYING 7.3 s,
Play → PLAYING 8.0 s (±500 ms)`, `stream 1.5 MB/s with padding (+ burst 1.0 MB), 723.5 kB/s without`. Six times the
byte rate, the same wait: **the player does not wait for a byte count**. The first reading of this section (a byte
threshold of ~1.5 MB, LIKELY at the time) was wrong.

**Bench (2026-12, in the development container, not on the TV).** GStreamer 1.18.3 (gstreamer, gst-plugins-base, -good,
-bad, tags `1.18.3`) built from source, and a player written like a TV app: playbin (or playbin3) on the `http://`
URI, PAUSED until `BUFFERING 100 %`, PAUSED again when it drops below 100 %. The sender is a Python live TS sender
shaped like Allcast's TsMuxer/LiveResource: H.264 (x264 zerolatency, from appsrc) + AAC, PAT/PMT before IDRs, AUD,
PCR on every video frame, PTS = t + 200 ms, close-delimited HTTP/1.1, DLNA headers, padding and burst options, and
PTS tricks. Each frame carries a 16-bit counter painted in its pixels, so the latency is measured exactly: the wall
time the player renders a frame less the wall time it was sent. GStreamer 1.24 was used for an emulation and for the
1.24 pipelines.

| 1.18.3 player and sender | GET → PLAYING | steady latency |
|---|---|---|
| playbin (uridecodebin, queue2 2 s / 2 MB), plain | 2.36 s | 2.30 s |
| **playbin3, plain** (the TV's 7.3 s) | **7.32 s** | **7.26 s** |
| playbin3, padding 12 Mbit/s + 1 MB burst (Allcast before) | 7.29 s | 7.24 s |
| playbin3, padding 12 Mbit/s alone | 7.02 s | 6.97 s |
| playbin3, 1 MB burst alone | 10.96 s | 10.92 s |
| playbin3, video only (no audio) | 5.86 s | 5.80 s |
| playbin3, GOP 10 frames instead of 30 | 7.14 s | 7.10 s |
| playbin3, chunked / HTTP/1.0 / `video/mp2t` / icy headers / no DLNA headers + `Accept-Ranges: none` | 7.27–7.32 s | |
| playbin3, `Content-Length: 10^11` | 10.86 s | |

**Why 7.3 s (VERIFIED in the 1.18.3 sources).** playbin3's `urisourcebin` puts a `queue2` before the demuxer with
`max-size-time` 5 s, `max-size-bytes` 10 MB, watermarks 0.01/0.99 and `use-rate-estimate` on
(`gsturisourcebin.c` 209–213 and 1116–1141). queue2's level is the maximum of bytes, time and `rate_time` =
queued bytes ÷ average input byte rate (`gstqueue2.c` 1010–1066, 1235–1300); souphttpsrc's bytes carry no
timestamps, so it is `rate_time` that counts: when nothing downstream consumes, it is the wall time since data
started to queue, **whatever the byte rate** (padding raises bytes and rate together; a burst inflates the rate and
makes it slower). Before queue2 starts filling, decodebin3's multiqueue absorbs ~2.2 s: it forces a 5 s interleave
until both streams are active (`gstmultiqueue.c` 1582, 1624; `gstdecodebin3.c` 623–624), ~0.65 s with video only.
2.2 s + 5 s = 7.3 s, and the pipeline keeps that much queued: the TV reads at real time from then on (TCP
backpressure), so the 7 s stay for good. Nothing a server sends can declare an HTTP stream live (`gstsouphttpsrc.c`
1175–1222 reads only Content-Length, Accept-Ranges and icy-*). Bursts of 10 MB or more fill the byte limit and start
playback at 1.3 s, but then rebuffer endlessly (84–129 rebuffers, ending 12–15 s late).

**What works: the media clock.** The buffer is measured in wall time but drained in media time. If the sender makes
PTS (and PCR) advance slower than real time after PLAYING, the player plays its backlog faster than real time:

| 1.18.3 playbin3, PTS at k × real time from 9 s until X s are gained | steady latency |
|---|---|
| X = 4 s, k = 0.8 | 3.26 s |
| X = 5 s | 2.17 s |
| X = 6 s, k = 0.8 | 1.17 s |
| **X = 6 s, k = 0.5** | **1.27 s** |
| X = 6.5 s, k = 0.8 | 0.76 s |
| X = 6 s, k = 0.5, PCR drained too (PTS − PCR constant) | 1.27 s |
| X = 7 s | 5.40 s, 101 rebuffers |
| X = 8 s | 4.42 s, rebuffers |
| drain from 0.5 s, before PLAYING | PLAYING 8.21 s, 2.17 s |

Every frame shown, no gap over 50 ms, no rebuffer up to X = 6.5 s. Draining 7 s or more empties queue2 and the
pipeline rebuffers back to 4.4–5.4 s. Elsewhere it overshoots sooner: on 1.18 playbin (2 s queue2) a 2 s drain gives
48 rebuffers; on 1.24 playbin3 (its multiqueue buffers on PTS time) 2.5–3 s at k = 0.5 give 65–68 rebuffers. A
one-shot backward PTS jump works up to 4 s (3.23 s latency) and storms beyond (4.5 s: 101 rebuffers); jumping PTS and
PCR together with `discontinuity_indicator` does nothing (tsdemux keeps its output continuous). The audio in the bench
went to a fakesink: how a real audio sink takes slowed AAC timestamps was not tested. The renderer is identified by
the exact timing match (7.3 s) and its User-Agent only: nothing public documents TP Vision's DMR/GStreamer stack.

**What Allcast does (DlnaConnection, TsMuxer, TsLiveOutput).**
- **No padding, no burst** (they cost 12 Mbit/s of Wi-Fi for nothing, or worse). `LivePadding` and
  `TsMuxer.nullPacket` stay in the code, used by no renderer.
- **The catch-up** (`DlnaConnection.LIVE_CATCH_UP`, the one place it is chosen; the journal's `Play sent` line names
  the variant). After the watchdog's proof, only when the TV's GET → PLAYING is at least 5 s (playbin3's signature;
  a short buffer overshoots at once on the bench):
  - `TsMuxer.drain(rate, max)`: from the next video frame, the media time is the capture time less a gain that grows
    by (1 − rate) per µs, capped. PTS = media + 200 ms, PCR = media: PTS − PCR constant, no discontinuity, never
    backwards. **The sound is not written while the clock runs slow** (slowed AAC timestamps would overlap in the
    audio sink), and resumes on the drained timeline: about 2 × the gain without sound (12 s for 6 s).
  - Closed loop on RelTime: each start point carries its media time, so the TV's latency is now − the capture time
    of the frame at (start frame's media time + RelTime). RelTime in whole seconds (`0:00:03.000`, as this TV) counts
    at its edges, placed halfway between two 0.5 s polls (±0.25 s). The drain starts at rate 0.5 when the latency is
    over 3 s and agrees with GET → PLAYING within 1.5 s; it gains latency − 1.5 s, at most GET → PLAYING − 1.5 s and
    6 s (5.8 s on this TV: under the 6.5 s the bench found safe). It stops at once, and for the rest of the
    connection, if RelTime stalls for 2 s or goes back, or the TV leaves PLAYING: a rebuffer, which on playbin3 costs
    5 s more.
  - Without a usable RelTime: an open loop of GET → PLAYING − 2.5 s, at most 5 s, stopped if the TV leaves PLAYING.
  - Journal: `drain started: latency ≈ X s (RelTime r, start frame's media time m), target T, at most D, rate k`,
    `latency ≈ X s, drained D s` once a second, then `drain done: D s drained, latency ≈ X s`, or `drain stopped: …`.
    When no drain runs, a `no catch-up: …` line says why (preroll too short, latency already low, a rebuffer earlier,
    or, before the drain, the TV left PLAYING, stopped answering or opened another GET).
- **Once per connection**, the journal gives the renderer's whole `GetProtocolInfo` Sink list (its transports and
  containers: `http-get`, `rtsp-rtp-udp`…) and the DLNA fields Allcast sends (live, files, photos), over several lines
  as a journal line holds 400 characters: the counts, the live fields, the file and photo fields, then `Sink i/n: …`.

**Expected on the Philips:** from ~7.3 s to ~1.3–2 s, about 12 s after PLAYING, the video shown at 2× while it
catches up, without sound meanwhile. To check: the `drain` lines; a `drain stopped` line means a rebuffer (then try
rate 0.67–0.8, or a smaller gain). If the TV's decoder cannot show 1080p at 2× (60 fps), use rate 0.67–0.8 and
accept a longer catch-up. Not shipped, as the bench showed no gain or harm: byte bursts of any size, HTTP header
variants, the one-shot PTS jump, PCR discontinuities, a shorter GOP; a video-only stream saves 1.4 s but loses the
sound.

**Watchdog.** As for AirPlay, a successful Play is not proof. After Play, Allcast polls GetTransportInfo and
GetPositionInfo every 0.5 s; proof is a GET for the stream, then PLAYING for 3 s with RelTime moving or the stream
read steadily: on one reader (a new GET restarts the window), at least 75 % of the stream's own bytes, over the whole
window and over its last second on its own, with no skip for falling behind. Without proof 15 s after Play (the
~7.3 s with room, + 3 s + polls), the attempt stops; a renderer that never sent a GET gets no second framing; the cast
fails with `NotSupported` and the detail, and the core goes on with the next protocol. The journal records the time
from the TV's GET to PLAYING and the stream's byte rate, at the proof and when the stream ends.

---

## 3. Browser mode (Chrome / Edge / Firefox / Safari incl. iOS)

### 3.1 Platform constraints of a page served from `http://192.168.x.y:port`
- **Not a secure context**, so **WebCodecs is unavailable.** Every WebCodecs interface is `[Exposed=(Window,DedicatedWorker), SecureContext]` (VERIFIED, https://w3c.github.io/webcodecs/). A WebCodecs + canvas player is ruled out unless we serve HTTPS with a trusted certificate, which we cannot do on a LAN IP without a CA.
- **MSE and ManagedMediaSource are not `[SecureContext]`.** `[Exposed=(Window,DedicatedWorker)] interface MediaSource` / `ManagedMediaSource` (VERIFIED, https://w3c.github.io/media-source/).
- **RTCPeerConnection** is `[Exposed=Window]` without `SecureContext` (VERIFIED, https://w3c.github.io/webrtc-pc/). Receive-only WebRTC works on http pages; `getUserMedia` would not, and we do not need it.
- **Browser support** (MDN browser-compat-data, VERIFIED, https://github.com/mdn/browser-compat-data):

  | API | Chrome | Firefox | Safari macOS | iOS Safari |
  |---|---|---|---|---|
  | `MediaSource` | 31 | 42 (Android 41) | 8 | iPad only from 13, "not on iPhone" |
  | `ManagedMediaSource` | no | no | 17 | **17.1** |
  | `VideoDecoder` | 94 | 130 (desktop) | 16.4 | 16.4 (unusable here: secure context only) |
  | `RTCPeerConnection` | 56 | 44 | 11 | 11 |

- **Chrome Local Network Access** (Chrome 142+). Permission is needed only when a request goes "from a *less private* address space into a *more private* address space". "Local Network Access permissions are denied automatically in insecure (`http://`) top-level contexts" (VERIFIED, https://developer.chrome.com/docs/modern-web-guidance/guides/security/local-network-access). Our page and its WebSocket are both in the local space, so **no prompt and no block** (LIKELY, inferred from that rule). Do not load anything from public origins; it would not need LNA, but the "nothing leaves the LAN" rule forbids it anyway.
- **Chrome "HTTPS by default"** (Chrome 154, Oct 2026) warns before HTTP navigations to *public* sites. "Non-unique hostnames, local IP addresses, and single-label hostnames will also not show warnings" (VERIFIED, https://chromium.googlesource.com/chromium/src/+/main/docs/security/ask-before-http/ask-before-http-adoption-guide.md). So `http://192.168.1.23:8765` is fine.
- **Security:**
  - Put a 128-bit random token in the URL path (it is in the QR code) and check it on every HTTP and WS request. Check `Origin` on the WS upgrade.
  - Show viewer count and a "kick" button, and optionally a 4-digit PIN (ScreenStream offers one).
  - Bundle all JS/CSS in the APK `assets/`. No CDN.

### 3.2 Option A: WebSocket + MSE with fragmented MP4 (native muxer on phone)

**Bytes on the wire.** One binary WS message per box group:
1. Init segment `ftyp` + `moov` (sent on connect and whenever SPS/PPS or resolution changes):
   - `ftyp`: major `iso5` (or `isom`), compat `iso5 iso6 isom avc1 mp41`.
   - `moov` = `mvhd`(timescale 1000, duration 0) + per track `trak`:
     - `tkhd` (flags 3; width/height 16.16)
     - `mdia`: `mdhd` (video timescale 90000, audio 48000), `hdlr` (`vide`/`soun`)
     - `minf`: `vmhd`/`smhd`, `dinf/dref(url ,flags=1)`
     - `stbl`: `stsd` (`avc1` → **`avcC`**: version 1, profile/compat/level from SPS bytes 1–3, `0xFF` (4-byte NAL lengths), `0xE1` + SPS, `0x01` + PPS; `mp4a` → **`esds`**: ES_Descriptor(3) → DecoderConfigDescriptor(4, objectType 0x40, streamType 0x05) → DecoderSpecificInfo(5) = `csd-0` AudioSpecificConfig → SLConfig(6)=0x02), plus empty `stts`/`stsc`/`stsz`/`stco`
   - + `mvex` with one `trex` per track.
2. Media fragments `moof` + `mdat`, **one video frame per fragment** (or ~2–3 frames / ~50 ms if a browser struggles):
   - `mfhd`(sequence)
   - `traf` = `tfhd` (flags `0x020000` **default-base-is-moof**, no base-data-offset), **`tfdt` v1** (baseMediaDecodeTime, 64-bit), `trun` (flags `0x000001` data-offset + `0x000100` duration + `0x000200` size + `0x000400` sample-flags; sync sample flags `0x02000000`, non-sync `0x01010000`)
   - `mdat` with **AVCC length-prefixed** NALs: convert start codes to 4-byte lengths; drop AUD/SPS/PPS from samples since they live in `avcC`.
   - Audio: one or a few 1024-sample AAC frames per fragment (duration 1024 at 48 kHz).
- The MSE ISOBMFF byte-stream format **requires** each `traf` to have a `tfdt`, and **requires movie-fragment-relative addressing** (`default-base-is-moof`, or a single traf without `base-data-offset`). Otherwise the UA runs the append error algorithm (VERIFIED, https://w3c.github.io/mse-byte-stream-format-isobmff/).
- **Sample durations:** a sample's duration is only known when the next frame arrives. Either hold back one frame (adds ≤ 1 frame interval, ≤ 100 ms with frame repeat), or emit with the nominal duration and let the next `tfdt` correct it. Holding back is safer against overlaps and gaps (LIKELY).
- **Codec string:** `video/mp4; codecs="avc1.PPCCLL"` from the SPS (e.g. `avc1.640028` = High@4.0), and `mp4a.40.2` for AAC-LC.

**Why not Media3 `FragmentedMp4Muxer`** (VERIFIED from `androidx/media` source, `FragmentedMp4Writer.java` and `Boxes.java`, release branch):
- `traf` contains only `tfhd` + `trun`, with **no `tfdt`**.
- `tfhd` sets `0x000001 base-data-offset-present` with the absolute channel position.
- With a video track, a fragment is only flushed when "the next sample is a key frame" and the pending duration ≥ `fragmentDurationMs` (default 2000 ms). Fragments are therefore whole GOPs, which means GOP latency.
- It is `@UnstableApi`.
- It suits files, not MSE live. Write our own fMP4 writer, about 500–700 LOC; Media3's `Boxes.java` (Apache-2.0) is a good box-layout reference.

**Player JS** (about 200 lines, our own):
```js
const v = document.querySelector('video'); v.muted = true; v.playsInline = true; v.autoplay = true;
const MS = window.ManagedMediaSource || window.MediaSource;
if (window.ManagedMediaSource) v.disableRemotePlayback = true; // required for MMS on Safari
const ms = new MS(); v.src = URL.createObjectURL(ms);  // (MMS: also works via <source>)
ms.addEventListener('sourceopen', () => {
  const sbV = ms.addSourceBuffer('video/mp4; codecs="avc1.640028"'); sbV.mode = 'segments';
  const sbA = ms.addSourceBuffer('audio/mp4; codecs="mp4a.40.2"');   // separate SBs: video can run alone
  const ws = new WebSocket(`ws://${location.host}/ws/${TOKEN}`); ws.binaryType = 'arraybuffer';
  // queue per SB; appendBuffer when !updating; on 'updateend' drain queue
});
setInterval(() => {                     // live-edge control
  const b = v.buffered; if (!b.length) return;
  const lag = b.end(b.length - 1) - v.currentTime;
  if (lag > 1.0) v.currentTime = b.end(b.length - 1) - 0.1;        // jump
  else v.playbackRate = lag > 0.3 ? 1.08 : 1.0;                     // gentle catch-up
  // trim: if (!sbV.updating && v.currentTime > 10) sbV.remove(0, v.currentTime - 10)
}, 250);
```
- **`mode`:** use `'segments'` with real `tfdt` values, rebased to 0 per viewer. `'sequence'` ignores timestamps and makes the UA build them; it is handy after encoder restarts but risky for A/V sync with two tracks. The google-cast report uses `'sequence'` for a video-only receiver; either works for video-only.
- **Joining:** a new viewer gets the init segment, then fragments starting at an IDR. Request one with `MediaCodec.setParameters(Bundle{PARAMETER_KEY_REQUEST_SYNC_FRAME: 0})` (debounced, at most 1 per 500 ms), rather than replaying an old GOP, which adds latency.
- **Backpressure:** per-viewer bounded queue (for example 1 s of data or 2 MB). On overflow, drop to the next IDR and request one.
- **Hidden tabs:** when the page is hidden, browsers throttle. On `visibilitychange` to visible, jump to the live edge.
- **iOS 17.1+ ManagedMediaSource:**
  - Requires `disableRemotePlayback = true`, or an AirPlay `<source>` alternative, otherwise "the `sourceopen` event will not fire".
  - The UA "can evict content … at any time".
  - It fires `startstreaming`/`endstreaming`. For a live push we keep appending regardless; the buffer stays tiny.
  - (VERIFIED, https://developer.mozilla.org/en-US/docs/Web/API/ManagedMediaSource)
  - **iPhone below iOS 17.1 has no MSE at all.** Fall back to native HLS (§3.5).
- **Latency (LIKELY, needs measurement):** about 150–400 ms glass-to-glass on a good 5 GHz LAN. That is capture ~16–33 ms + HW encode ~10–30 ms + 1-frame hold + Wi-Fi + the browser's MSE pre-roll and decode (~100–250 ms). Reports: moof-per-frame was "the best way to reduce latency" in Chrome (Stack Overflow 56691908, 2019); a Google slide deck claims "<200 ms"; per-frame appends are inefficient in old Firefox (bug 1290840, 2016).

**Alternative A-bis, browser-side muxing.** Send raw Annex-B H.264 + ADTS AAC over WS and mux in JS with **jMuxer** (MIT, 2.1.4 from Sep 2026, 12 KB gzipped). Less phone code, more JS. It needs per-frame duration metadata, and jMuxer's internal `flushingTime`/`maxDelay` (500 ms defaults) need tuning to 0 or low values. A fallback if we delay the native fMP4 muxer.

### 3.3 Option A′ (recommended MVP): WebSocket + MPEG-TS + mpegts.js
- **mpegts.js** 1.8.2 (Aug 2026), Apache-2.0, `dist/mpegts.js` 269 KB raw / **60 KB gzipped** (VERIFIED, npm/jsDelivr). It "transmux[es] MPEG2-TS stream into ISO BMFF … through Media Source Extensions".
- Features: H.264/H.265 + AAC "over http(s) or WebSocket"; "Extremely low latency of less than 1 second in the best case"; "iOS Safari with iOS 17.1+ through … ManagedMediaSource" (v1.8.0); MSE in Workers.
- Latency knobs (VERIFIED, `docs/api.md`): `isLive`, `enableStashBuffer:false` ("realtime (minimal latency)"), `liveBufferLatencyChasing` (max 1.5 s / min-remain 0.5 s defaults), `liveSync` (target 0.8 s, rate 1.2).
- **Why it is the MVP:** it reuses **exactly the TS muxer needed for DLNA**, so the phone has one packetizer. It covers Chrome, Edge, Firefox, Safari and iOS 17.1+, and A/V sync and latency chasing come ready-made.
- Costs: JS transmux CPU (small at 1080p30), about 3–5 % TS overhead, and LIKELY 0.5–1 s latency rather than 0.2–0.4 s.
- Keep the TS settings browser-friendly: AUD + SPS/PPS on IDR, PAT/PMT on every IDR, and IDR on viewer join.

### 3.4 Option B: WebRTC
- **libwebrtc builds (Maven Central metadata, VERIFIED):**
  - Google's own `org.webrtc:google-webrtc` has been frozen at 1.0.32006 since 2020 (LIKELY, discuss-webrtc).
  - `io.github.webrtc-sdk:android` **150.7871.10**, published 8 Dec 2026, AAR 48 MB.
  - `io.getstream:stream-webrtc-android` **1.3.10**, Sep 2025, AAR 20 MB.
  - Measured in the Stream AAR: `libjingle_peerconnection_so.so` arm64-v8a **11.0 MB uncompressed / 5.2 MB compressed**, armeabi-v7a 6.3/3.8 MB; `classes.jar` 0.5 MB; minSdk 21; ELF LOAD alignment 0x4000, i.e. 16 KB-page compatible (VERIFIED, `readelf`).
  - Licence: libwebrtc BSD-3-Clause; the webrtc-sdk build repo is MIT.
- **Capture:** libwebrtc ships `org.webrtc.ScreenCapturerAndroid`, which implements `VideoCapturer` on top of `MediaProjection` (VERIFIED, https://webrtc.googlesource.com/src/+/refs/heads/main/sdk/android/api/org/webrtc/ScreenCapturerAndroid.java). WebRTC wants to own capture, encoding and rate control. Our MediaCodec/TS/fMP4 pipeline would run in parallel, or we would need a custom pass-through `VideoEncoder`, which is fragile.
- **Audio:** AudioPlaybackCapture needs a custom audio device module or audio source; it is not built in (LIKELY). Opus encoding is internal.
- **Signalling:** our WebSocket (SDP offer/answer + trickle ICE). No STUN or TURN on the LAN. The phone offers its host candidates; Chrome and Safari expose **mDNS `.local` host candidates** instead of IPs (Chrome since M73 experiment, https://groups.google.com/g/discuss-webrtc/c/6stQXi72BEU; IETF draft-ietf-mmusic-mdns-ice-candidates). ICE still succeeds because the browser's checks to the phone's real IP create peer-reflexive candidates (LIKELY). Resolving `.local` from the app would itself need the local-network permission (VERIFIED in the Android LNP page).
- **Latency:** LIKELY 100–250 ms with congestion control and packet-loss resilience. This is the best UX, at the highest cost: about 5 MB download per ABI, a second media path, and keeping pace with WebRTC releases.

### 3.5 Option C: HLS (hls.js, or native on Safari)
- hls.js 1.7.5 (Apache-2.0, `hls.light.min.js` 117 KB gzipped) plays fMP4 or TS segments and LL-HLS (parts, blocking reload, delta updates), with MMS on iOS 17.1+ (VERIFIED README).
- Defaults: `liveSyncDurationCount: 3` target durations behind live; `lowLatencyMode: true`; `maxLiveSyncPlaybackRate: 1` (no catch-up unless raised).
- **Latency:** regular HLS with 1 s segments is about 3–5 s, LIKELY (RFC 8216 hold-back is 3× target duration). LL-HLS with 200–333 ms parts is about 1–2 s, but needs blocking playlist reload, `EXT-X-PRELOAD-HINT` and a part server. Complex.
- **Role:** iPhone below iOS 17.1 (native `<video src=".m3u8">`), and the AirPlay path (see airplay.md). The same fMP4 fragments become CMAF parts and segments.

### 3.6 Comparison and recommendation

| | A′ TS + mpegts.js | A fMP4 + MSE (native) | B WebRTC | C HLS / LL-HLS |
|---|---|---|---|---|
| Latency (LAN) | ~0.5–1 s (LIKELY) | ~0.15–0.4 s (LIKELY) | ~0.1–0.25 s (LIKELY) | 3–5 s / 1–2 s |
| Chrome/Edge/Firefox | yes | yes | yes | yes (hls.js) |
| Safari macOS | yes | yes | yes | native |
| iOS ≥ 17.1 | yes (MMS) | yes (MMS) | yes | native |
| iOS < 17.1 | no | no | yes | **yes** |
| Phone code | reuse DLNA TS muxer | +fMP4 muxer (~600 LOC) | +libwebrtc (~5 MB/ABI) + parallel pipeline | +segmenter/playlist (+LL parts) |
| Browser code | 60 KB lib + glue | ~200 lines own JS | ~150 lines | 117 KB lib |
| Loss resilience | TCP (stalls, then catch-up) | TCP | RTP + congestion control | TCP |
| Reuse for other sinks | DLNA, HLS-TS | Cast receiver, HLS-fMP4/AirPlay | none | AirPlay |

**Recommendation.**
1. Ship **A′** first: one TS muxer for DLNA and the browser.
2. Then add the **native fMP4 packetizer (A)**. Use it as the browser default where lower latency matters and as the Cast custom receiver feed; the google-cast report found Cast shell allows `ws://` from an HTTPS receiver: VERIFIED in Chromium Cast shell code, LIKELY on firmware. It also feeds HLS-fMP4 for AirPlay and iOS below 17.1.
3. Consider **B** only if measured MSE latency is unacceptable.

### 3.7 Audio in the browser and autoplay
- AAC-LC in fMP4: `mp4a.40.2`, `esds` with ASC from `csd-0`. MSE support for AAC is universal in Chrome, Edge, Safari and Firefox (LIKELY; Firefox uses OS decoders).
- Use separate audio and video SourceBuffers, so playback continues video-only if audio fails or is muted.
- Autoplay:
  - Chrome: "Muted autoplay is always allowed"; sound needs user interaction with the domain, MEI, or an installed PWA (VERIFIED, https://developer.chrome.com/blog/autoplay).
  - WebKit/iOS: muted or silent `<video>` can autoplay; "If a `<video>` element gains an audio track or becomes un-muted without a user gesture, playback will pause"; `playsinline` avoids fullscreen on iPhone (VERIFIED, https://webkit.org/blog/6784/new-video-policies-for-ios/).
  - Firefox: blocks audible autoplay by default and allows muted (`media.autoplay.allow-muted`).
  - `navigator.getAutoplayPolicy('mediaelement')` → `allowed` / `allowed-muted` / `disallowed` (VERIFIED, https://developer.mozilla.org/en-US/docs/Web/Media/Guides/Autoplay).
- **Pattern:** `<video autoplay muted playsinline>`, start muted, show a large "Tap for sound" overlay, and set `muted = false` plus `play()` in the click handler. Offer a "fullscreen" button using `requestFullscreen`, or `webkitEnterFullscreen` on iPhone.

---

## 4. Local HTTP + WebSocket server on Android

### 4.1 Requirements
- `GET`/`HEAD` with **exact header control**, including DLNA header names.
- Range/206/416 for files.
- **Close-delimited** endless bodies (no chunking) for DLNA live; chunked only as an option.
- Static assets: the player page, JS, icons.
- Serving `content://` URIs efficiently.
- WebSocket (binary push, ping/pong, per-client backpressure).
- HLS playlists and segments with CORS (`Access-Control-Allow-Origin: *`) for Cast and AirPlay.
- GENA `NOTIFY` callbacks.
- Token auth.
- About 16 concurrent connections.
- IPv4 bound to the Wi-Fi or hotspot address.

### 4.2 Options

| Option | Facts | Verdict |
|---|---|---|
| **NanoHTTPD** `org.nanohttpd:nanohttpd:2.3.1` (+websocket) | Last Maven release **12 Aug 2016** (VERIFIED, maven-metadata). BSD-3. 50 KB + 21 KB jars. GitHub shows ~162 issues / 41 PRs and no releases since. | **Avoid**: unmaintained for 10 years |
| **Ktor server CIO** `io.ktor:ktor-server-cio-jvm:3.6.2` (26 Nov 2026) | Apache-2.0. The engine table lists CIO for "JVM, Native, GraalVM, JavaScript, WasmJs" and does **not list Android**; no HTTP/2 (VERIFIED, https://ktor.io/docs/server-engines.html). **ScreenStream** (MIT, mature Android screen-to-browser app) ships `ktor-server-cio` + `ktor-server-websockets` 3.6.2 (VERIFIED, `gradle/libs.versions.toml`). Jar sizes before R8 (VERIFIED, Maven Central): server-core 999 KB, http 448 KB, utils 389 KB, io 299 KB, network 197 KB, http-cio 133 KB, server-cio 118 KB, websockets 55 KB, partial-content 47 KB, about 2.7 MB in total; LIKELY ~0.8–1.2 MB after R8. Range via the `PartialContent` plugin. | Viable for browser + WS. Less control for DLNA quirks: CIO picks chunked for unknown lengths, and whether it can do close-delimited bodies or exact header-name casing is UNKNOWN. |
| Java-WebSocket `org.java-websocket:Java-WebSocket:1.6.0` (Dec 2024) | WS only | Not needed |
| **Custom server** on `ServerSocketChannel` (blocking) + coroutines | ~800–1,500 LOC: request-line and header parser (8 KB limit, timeouts), router, file/`content://` responder with Range, live responder (close-delimited), RFC 6455 WS. Handshake: `Sec-WebSocket-Accept = base64(SHA-1(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))`; server frames unmasked, client frames masked; ping/pong/close (https://www.rfc-editor.org/rfc/rfc6455). | **Recommended**: exact DLNA behaviour, zero dependencies, tiny |

**Decision: custom server.** If the team prefers a framework for the browser side, Ktor CIO is the fallback. Even then, keep the DLNA endpoints on the raw socket path: a second small listener, or an upgrade-style hijack.

### 4.3 Serving `content://` media efficiently (VERIFIED APIs)
- `contentResolver.openAssetFileDescriptor(uri, "r")` (or `openFileDescriptor`). Then:
  - `ParcelFileDescriptor.getStatSize()`: "Returns -1 if the fd is not a file" (VERIFIED, https://developer.android.com/reference/android/os/ParcelFileDescriptor#getStatSize()). Use it for `Content-Length`. If it is -1 (a pipe or cloud provider), copy to a cache file first, or serve without length/Range only to non-DLNA clients.
  - `FileInputStream(pfd.fileDescriptor).channel` → `position(start)` → `FileChannel.transferTo(start, len, socketChannel)` for zero-copy sendfile. Open **a fresh FD per request**; each request has its own offset (go2tv does the same on mobile).
- `contentResolver.getType(uri)` for the MIME type, then normalise to the DLNA-preferred one: `video/mp4`, `audio/mpeg`, `audio/mp4`, `image/jpeg`.
- Access:
  - **Photo picker** (`PickVisualMedia` / `PickMultipleVisualMedia`) needs no permission. Access lasts "until the device is restarted or until your app stops"; persist with `takePersistableUriPermission`; max 5,000 grants (VERIFIED, https://developer.android.com/training/data-storage/shared/photo-picker).
  - **Audio** is not in the photo picker. Use `READ_MEDIA_AUDIO` + MediaStore, or `ACTION_OPEN_DOCUMENT`.
- Keep a registry `mediaId → (uri, mime, size, dlnaFeatures)` and serve only registered IDs. This prevents path traversal.

### 4.4 QR code

| Library | Licence | Jar | Verdict |
|---|---|---|---|
| ZXing `com.google.zxing:core:3.5.4` (Nov 2025) | Apache-2.0 | 596 KB | Mostly decoder code; R8 strips much of it, but it is still heavy |
| **Nayuki QR Code generator** `io.nayuki:qrcodegen:1.8.0` (2022, stable) | **MIT** (VERIFIED POM) | **38 KB** | **Recommended** |

Usage: `QrCode.encodeText(url, QrCode.Ecc.MEDIUM)`, then draw the modules on a Compose `Canvas` with a quiet zone of at least 4 modules.

### 4.5 Networking details (LIKELY, standard practice)
- Address:
  - Read the IPv4 address from `ConnectivityManager.getLinkProperties(wifiNetwork)`.
  - For DLNA, pick the local address on the **same subnet as the TV**; the SSDP response source tells us the TV's address.
  - For hotspot mode, use the AP interface address.
  - Re-publish the QR and URLs when the network changes.
- Port: try a fixed port such as 8765, falling back to an ephemeral one. Bind to the Wi-Fi address or `0.0.0.0`.
- Foreground service:
  - Screen mirroring needs `mediaProjection` (VERIFIED).
  - For casting files while backgrounded, `connectedDevice` fits "interactions with external devices that require a … network connection". It needs `FOREGROUND_SERVICE_CONNECTED_DEVICE` plus a prerequisite such as `CHANGE_WIFI_MULTICAST_STATE` (VERIFIED, https://developer.android.com/develop/background-work/services/fgs/service-types). `mediaPlayback` is the alternative. Final choice: see the platform report (LIKELY).
- Wake/Wi-Fi locks while streaming: `WifiManager.WifiLock` with `WIFI_MODE_FULL_LOW_LATENCY`, API 29 (LIKELY).

---

## 5. One capture → encode → mux pipeline with pluggable sinks

```
 MediaProjection ─► VirtualDisplay ─► [optional GL: rotate/letterbox/scale, frame repeat]
                                       │ Surface
                                       ▼
                         MediaCodec H.264 encoder #1 (TV profile: 1080p30, IDR 1 s)
                         MediaCodec H.264 encoder #2 (optional low-latency profile: IDR on demand)
 AudioPlaybackCapture ─► AudioRecord PCM 48k ─► MediaCodec AAC-LC  (silence when idle)
                                       │ EncodedFrame{track, ptsUs, dtsUs, key, annexB/raw, csd, encoderId}
                                       ▼
                          FrameBus (per encoder: ring buffer of last GOP + hot flow)
                    ┌──────────────────┼────────────────────┐
             TsPacketizer         Fmp4Packetizer        (WebRTC: separate, optional)
          (PAT/PMT/PCR/AUD/ADTS)  (init + moof/mdat per frame)
            │        │              │        │          │
   DLNA HTTP live  Browser WS   Browser WS  Cast recv   HLS segmenter (CMAF segments+parts,
   (close-delim)   (mpegts.js)  (MSE)       WS (MSE)     init.mp4, m3u8) → AirPlay / iOS<17.1
```

**Interfaces** (sketch):
```kotlin
data class EncodedFrame(val track: Track, val ptsUs: Long, val dtsUs: Long, val isKey: Boolean,
                        val data: ByteBuffer /* Annex-B for video, raw AAC for audio */, val encoderId: Int)
interface Packetizer { fun onConfig(cfg: StreamConfig): ByteArray?   // TS: PAT/PMT; fMP4: init segment
                       fun onFrame(f: EncodedFrame): List<ByteBuffer> } // TS packets / moof+mdat
interface Sink { val wantsKeyframeOnJoin: Boolean; fun offer(chunk: Chunk): OfferResult /* OK | OVERFLOW */
                 fun close() }
```

**Rules:**
1. **Timestamps.** VirtualDisplay/encoder PTS are on `System.nanoTime` (CLOCK_MONOTONIC). Align audio with `AudioRecord.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC)` (LIKELY). Each sink rebases to its own zero: 90 kHz for TS, 90000/48000 timescales for fMP4.
2. **Join and recovery.** Each sink starts at an IDR. On join or overflow, ask `KeyframeArbiter` for a sync frame (`PARAMETER_KEY_REQUEST_SYNC_FRAME`), debounced. TS sinks also get PAT/PMT first.
3. **Backpressure.** Every sink has a bounded queue. On overflow it drops to the next IDR. A slow TV must never stall the browser viewer, or the reverse.
4. **Bitrate.** Adjust per encoder with `PARAMETER_KEY_VIDEO_BITRATE` (VERIFIED API) based on the slowest sink attached to that encoder.
5. **Two encoders only when needed**, e.g. TV TS (IDR 1 s, level 4.1) at the same time as a low-latency browser (long GOP, IDR on demand). Check `MediaCodecInfo.CodecCapabilities.getMaxSupportedInstances()` (VERIFIED; "a hint for an upper bound") and fall back to one shared encoder with a 1 s IDR interval.
6. **Reconfiguration** (rotation, resolution, encoder restart): prefer a fixed canvas (GL letterbox). If the encoder must restart, TS sinks get a `discontinuity_indicator` and fresh PAT/PMT; fMP4 sinks get a new init segment (MSE accepts new init segments; LIKELY).
7. **Static content.** `KEY_REPEAT_PREVIOUS_FRAME_AFTER` keeps frames flowing; an audio silence track keeps PCR and PTS advancing.
8. **Reuse map:**
   - DLNA live → TS
   - Browser MVP → TS over WS (mpegts.js)
   - Browser low-latency → fMP4 over WS
   - Cast custom receiver → fMP4 over WS (google-cast.md, Option a)
   - AirPlay live / iOS below 17.1 → HLS-fMP4 (CMAF) or HLS-TS segments cut at IDRs from the same packetizers (airplay.md)
9. **Testing harness:**
   - A desktop JVM test feeds recorded `EncodedFrame` dumps into the packetizers.
   - Validate TS with `tsanalyze`/`ffprobe` and fMP4 with `mp4dump`/Chrome `chrome://media-internals`.
   - Use Kodi, Rygel and gmrender as renderers, then a device matrix (Samsung 2016–2025, LG webOS 6–26, Sony Google TV, Philips Android and non-Android, Freebox Révolution).

**Phasing:**
1. DLNA files: control point, server and DIDL.
2. TS muxer, with the live DLNA probe and browser A′.
3. fMP4 muxer, with browser A, the Cast receiver and HLS-fMP4.
4. Optional WebRTC.

---

## 6. Open questions and risks (UNKNOWN until device-tested)
- Which TV models accept endless TS at all: close-delimited vs fake-length vs chunked, `video/mpeg` vs `video/mp2t` vs M2TS, with or without `PN=AVC_TS_*_ISO`. Real latency per brand.
- webOS 26 TS regressions (freeze after 1–2 s; end-of-stream range probes) and whether they hit DMR playback.
- Freebox Pop/Ultra Player: is there any DLNA renderer?
- Image handling quirks per TV: does `Play` need to follow `SetAVTransportURI` for photos; EXIF rotation; HEIC.
- `REL_TIME` vs `ABS_TIME` seek and `GetPositionInfo` accuracy per model; RenderingControl volume honoured or not.
- MSE per-frame append performance on Firefox Android and low-end Chromebooks. iOS MMS behaviour under continuous live appends (eviction, `endstreaming`).
- Android 17 `ACCESS_LOCAL_NETWORK` UX. The docs promise "future APIs and guidance for casting". If a system picker for SSDP/DLNA appears, revisit.
- Ktor CIO's ability to emit close-delimited responses (only relevant if we pick Ktor).

## 7. Sources (primary first)
- Android local network permission (Android 17): https://developer.android.com/privacy-and-security/local-network-permission
- MediaMuxer.OutputFormat: https://developer.android.com/reference/android/media/MediaMuxer.OutputFormat
- MediaRecorder.OutputFormat: https://developer.android.com/reference/android/media/MediaRecorder.OutputFormat
- MediaFormat keys: https://developer.android.com/reference/android/media/MediaFormat
- MediaCodec (CSD, raw AAC): https://developer.android.com/reference/android/media/MediaCodec
- CodecCapabilities.getMaxSupportedInstances: https://developer.android.com/reference/android/media/MediaCodecInfo.CodecCapabilities
- WifiManager.MulticastLock: https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock
- ParcelFileDescriptor.getStatSize: https://developer.android.com/reference/android/os/ParcelFileDescriptor
- Photo picker: https://developer.android.com/training/data-storage/shared/photo-picker
- FGS types: https://developer.android.com/develop/background-work/services/fgs/service-types
- Media3 muxer: https://developer.android.com/reference/androidx/media3/muxer/FragmentedMp4Muxer, https://developer.android.com/reference/androidx/media3/muxer/FragmentedMp4Muxer.Builder; source https://github.com/androidx/media/blob/release/libraries/muxer/src/main/java/androidx/media3/muxer/FragmentedMp4Writer.java and `Boxes.java`
- UPnP Device Architecture 1.1: https://openconnectivity.org/upnp-specs/UPnP-arch-DeviceArchitecture-v1.1.pdf
- AVTransport:1: https://upnp.org/specs/av/UPnP-av-AVTransport-v1-Service.pdf; RenderingControl:1: https://upnp.org/specs/av/UPnP-av-RenderingControl-v1-Service.pdf; AVTransport:3: https://openconnectivity.org/wp-content/uploads/2015/11/UPnP-av-AVTransport-v3-Service.pdf
- ETSI TR 101 290 v1.4.1: https://www.etsi.org/deliver/etsi_tr/101200_101299/101290/01.04.01_60/tr_101290v010401p.pdf
- H.222.0 / ISO 13818-1 §2.14 (paywalled; TOC): https://www.itu.int/dms_pubrec/itu-t/rec/h/T-REC-H.222.0-202308-S!!TOC-HTM-E.htm; AUD discussion: https://mailman.videolan.org/pipermail/x264-devel/2005-April/000469.html
- RFC 9110 (Range): https://www.rfc-editor.org/rfc/rfc9110#section-14; RFC 6455: https://www.rfc-editor.org/rfc/rfc6455
- WebCodecs spec: https://w3c.github.io/webcodecs/; MSE spec: https://w3c.github.io/media-source/; ISOBMFF byte stream: https://w3c.github.io/mse-byte-stream-format-isobmff/; WebRTC spec: https://w3c.github.io/webrtc-pc/
- MDN BCD: https://github.com/mdn/browser-compat-data; ManagedMediaSource: https://developer.mozilla.org/en-US/docs/Web/API/ManagedMediaSource; Autoplay guide: https://developer.mozilla.org/en-US/docs/Web/Media/Guides/Autoplay
- Chrome LNA: https://developer.chrome.com/docs/modern-web-guidance/guides/security/local-network-access; HTTPS-by-default guide: https://chromium.googlesource.com/chromium/src/+/main/docs/security/ask-before-http/ask-before-http-adoption-guide.md; autoplay: https://developer.chrome.com/blog/autoplay; WebKit iOS video policy: https://webkit.org/blog/6784/new-video-policies-for-ios/
- mDNS ICE: https://datatracker.ietf.org/doc/html/draft-ietf-mmusic-mdns-ice-candidates; Chrome PSA: https://groups.google.com/g/discuss-webrtc/c/6stQXi72BEU
- libwebrtc ScreenCapturerAndroid: https://webrtc.googlesource.com/src/+/refs/heads/main/sdk/android/api/org/webrtc/ScreenCapturerAndroid.java; builds: https://github.com/webrtc-sdk/android, https://github.com/GetStream/webrtc-android; official AAR freeze: https://groups.google.com/g/discuss-webrtc/c/oa13f4Tgb8U
- Ktor engines: https://ktor.io/docs/server-engines.html; ScreenStream: https://github.com/dkrivoruchko/ScreenStream
- NanoHTTPD: https://github.com/NanoHttpd/nanohttpd and https://repo1.maven.org/maven2/org/nanohttpd/nanohttpd/maven-metadata.xml
- jUPnP: https://github.com/jupnp/jupnp (Android docs: `website/docs/android.md`)
- go2tv: https://github.com/alexballas/go2tv (`httphandlers/httphandlers.go`, `utils/dlnatools.go`, `internal/gui/dlna_screencast.go`, `soapcalls/`)
- async_upnp_client: https://github.com/StevenLooman/async_upnp_client/blob/development/async_upnp_client/profiles/dlna.py
- minidlna (mirror): https://github.com/azatoth/minidlna (`upnphttp.c`, `upnpglobalvars.h`, `upnpsoap.c`)
- gupnp-dlna profiles: https://gitlab.gnome.org/GNOME/gupnp-dlna (`data/*.xml`)
- Jellyfin DLNA profiles: https://github.com/jellyfin/jellyfin-plugin-dlna/tree/master/src/Jellyfin.Plugin.Dlna/Profiles/Xml
- Gerbera PR 3954: https://github.com/gerbera/gerbera/pull/3954; Clementine PR 7644: https://github.com/clementine-player/Clementine/pull/7644
- MirrorCast macOS: https://github.com/greensteindesign/mirrorcast-macos
- NextPVR webOS 26: https://forums.nextpvr.com/showthread.php?pid=610800; LG webOS 26 TS freeze: https://forum.webostv.developer.lge.com/t/bug-report-live-iptv-streams-freeze-after-1-2-seconds-on-webos-26/28360
- Sony renderer settings: https://helpguide.sony.net/tv/kaep1/v1/en/06-03_01.html; Philips DMR manual: https://www.documents.philips.com/assets/20230412/7ca98a42ee5042d9980dafe200c07e64.pdf
- Freebox DLNA renderer: https://next.ink/news/85367-la-freebox-revolution-se-met-a-jour-infomusic-et-serveur-rendu-dnla.htm, https://www.universfreebox.com/article/51077/Envoyez-tous-vos-medias-de-votre-mobile-sur-votre-Freebox-BubbleUPnP-se-met-a-jour
- HLS on DLNA renderers: https://yabb.jriver.com/interact/index.php/topic,96007.0.html; BubbleUPnP group: https://groups.google.com/g/bubbleupnp
- RootEncoder: https://github.com/pedroSG94/RootEncoder (`srt/src/main/java/com/pedro/srt/mpeg2ts/`)
- mpegts.js: https://github.com/xqq/mpegts.js (README, `docs/api.md`); hls.js: https://github.com/video-dev/hls.js (README, `docs/API.md`); jMuxer: https://github.com/samirkumardas/jmuxer
- MSE latency anecdotes: https://bugzilla.mozilla.org/show_bug.cgi?id=1290840; Stack Overflow 56691908 (moof per frame)
- Nayuki QR: https://github.com/nayuki/QR-Code-generator, https://repo1.maven.org/maven2/io/nayuki/qrcodegen/1.8.0/; ZXing: https://github.com/zxing/zxing
- Samsung AVPlay HLS (apps, not DMR): https://developer.samsung.com/smarttv/develop/guides/multimedia/adaptive-streaming.html

---

## Skeptic review

Reviewed 11 December 2026. I picked the 14 claims that most affect architecture or feasibility and tried to refute each one against primary sources: specs, official docs, source code, and shipped artifacts I downloaded myself. Verdicts are **CONFIRMED**, **REFUTED** (wholly or in a load-bearing part), or **UNCERTAIN** (no primary evidence either way).

### Verdicts

| # | Claim (report section) | Verdict | Evidence and correction |
|---|---|---|---|
| 1 | Android 17 `ACCESS_LOCAL_NETWORK` gates all LAN traffic for targetSdk 37, including **accepting incoming TCP**. It is in the `NEARBY_DEVICES` group. UDP fails with `EPERM` and TCP times out. Apps below 37 get an implicit grant. (§0.1, §1.1) | **CONFIRMED** | https://developer.android.com/privacy-and-security/local-network-permission has the table "Accepting an incoming TCP connection – yes" and says the gate applies to "all networking APIs". It also confirms the split-permission table, the NEARBY_DEVICES pre-grant, and the EPERM and timeout errors. **Nuances the report under-weights:** (a) connections to IPs obtained through the `NsdManager` `FLAG_SHOW_PICKER` flow "don't require the ACCESS_LOCAL_NETWORK permission". The page does not say whether that covers *incoming* connections from the picked device, such as a TV fetching from our server. (b) The Output Switcher exemption is for Cast and comes with "more guidance to come". (c) A "permission request reset counter" lets an app re-ask after a denial. |
| 2 | `MediaMuxer` cannot write MPEG-TS. `MediaRecorder` `MPEG_2_TS` exists but cannot take AudioPlaybackCapture audio. (§0.5, §2.5) | **CONFIRMED** | `MediaMuxer.OutputFormat` lists only 3GPP, HEIF, MPEG_4, OGG and WEBM. `MediaRecorder.OutputFormat.MPEG_2_TS` is "H.264/AAC data encapsulated in MPEG2/TS". `MediaRecorder` has only `setAudioSource(int)`, with no `AudioPlaybackCaptureConfiguration` or `AudioRecord` input path. Custom TS muxer stands. |
| 3 | The page is served over plain http, so WebCodecs is unavailable (`[SecureContext]`). MSE, ManagedMediaSource and RTCPeerConnection are not `[SecureContext]`. (§0.6, §3.1) | **CONFIRMED, with one correction** | I extracted the IDL from https://w3c.github.io/webcodecs/: `AudioDecoder`, `VideoDecoder`, `VideoEncoder` and `ImageDecoder` are `[Exposed=(Window,DedicatedWorker), SecureContext]`. **Correction:** "every WebCodecs interface" is wrong, because `EncodedVideoChunk` and `VideoFrame` are *not* SecureContext. The conclusion still holds, since no decoder means no WebCodecs player. MSE spec: `MediaSource` and `ManagedMediaSource` are `[Exposed=(Window,DedicatedWorker)]`. WebRTC spec: `RTCPeerConnection` is `[Exposed=Window]`. The implementations agree. Blink `media_source.idl` has no SecureContext, and Blink `video_decoder.idl` has SecureContext. WebKit `ManagedMediaSource.idl` has no SecureContext, and `MediaSource::enabledForContext` returns true for documents. |
| 4 | Media3 `FragmentedMp4Muxer` "writes no `tfdt`, uses absolute base-data-offset, cuts fragments only at keyframes", citing "media3-muxer 1.11.x/1.12.0-rc01". (§0.6, §2.5, §3.2) | **REFUTED in part** | I downloaded `media3-muxer-1.12.0-rc01.aar` from Google Maven, and `Boxes.class` and `FragmentedMp4Writer.class` contain `tfdt`. The 1.11.1 AAR does not. The Media3 `RELEASENOTES.md` on `main` lists, under **1.12.0 (2026-12-09)**: "Write `tfdt` … box by default in `traf` boxes". The GitHub `release` branch the researcher read is still 1.11.1. **Still true in 1.12.0-rc01:** `javap` shows that `tfhd` writes flags `0x000001` (base-data-offset-present) with `moofBoxStartPosition`, so it violates the MSE "movie-fragment relative addressing" rule, and fragments are cut only at key frames. `main` adds `setFragmentsMustStartWithKeyFrame` (unreleased). **Net:** the decision to write our own fMP4 writer stands, but the reason is the base-data-offset flag and GOP-sized fragments, not a missing `tfdt`. Re-check this if a future Media3 offers default-base-is-moof. |
| 5 | The MSE ISOBMFF byte stream *requires* `tfdt` in every `traf` and movie-fragment-relative addressing. Otherwise the UA runs the append error algorithm. (§3.2) | **CONFIRMED** | https://w3c.github.io/mse-byte-stream-format-isobmff/ says: "The user agent MUST run the append error algorithm if … The Movie Fragment Box does not use movie-fragment relative addressing … At least one Track Fragment Box does not contain a Track Fragment Decode Time Box (tfdt)". Relative addressing means either every traf has default-base-is-moof, or there is a single traf without base-data-offset-present. |
| 6 | The `http://192.168.x.y` page and its `ws://` get no Chrome Local Network Access prompt or block, and Chrome 154's "HTTPS by default" does not warn for local IPs. (§3.1) | **CONFIRMED** | The LNA guide says checks run "**only** when a request crosses from a *less private* address space into a *more private* address space", and that LNA "also govern[s] `WebSocket`". The `local-network` permission is required only from public origins. Chromium `services/network/public/cpp/features.cc` has `kLocalNetworkAccessChecks` and `kLocalNetworkAccessChecksWebSockets` both `FEATURE_ENABLED_BY_DEFAULT`, so this is the live code path. The Chromium ask-before-HTTP guide says the feature arrives "by default in Chrome 154" and that "Non-unique hostnames, local IP addresses, and single-label hostnames will also not show warnings." The LNA guide gives no version number; "142+" comes from elsewhere. |
| 7 | iPhone has no `MediaSource`. ManagedMediaSource arrived in iOS 17.1 and needs `disableRemotePlayback` or an AirPlay `<source>`, otherwise `sourceopen` never fires. mpegts.js 1.8.2 supports iOS 17.1+ through MMS and has the listed latency knobs. (§3.1–3.3) | **CONFIRMED** | MDN BCD `api/MediaSource.json`: safari_ios 13 partial, "Exposed in Mobile Safari on iPad but not on iPhone". `ManagedMediaSource.json`: safari_ios 17.1, Chrome and Firefox `false`. MDN MMS page gives the `disableRemotePlayback` and `sourceopen` sentence and the eviction note. npm: mpegts.js latest 1.8.2 (2026-08-14), Apache-2.0. Its README has the iOS 17.1 MMS line, and `docs/api.md` gives the defaults (`liveBufferLatencyMaxLatency` 1.5, `MinRemain` 0.5, `liveSyncTargetLatency` 0.8, `liveSyncPlaybackRate` 1.2; `liveSyncMaxLatency` is 1.2). **Caveat:** 1.8.0 dates from Dec 2024, not 2026. |
| 8 | go2tv is evidence for the recommended live framing: `video/mpeg`, "no Content-Length", `contentFeatures` with `CI=1`. It is listed alongside close-delimited evidence. (§2.1 table, §0.4) | **REFUTED in part** | Cloned go2tv (HEAD `ef7d3bb`, 8 Dec 2026, MIT). `video/mpeg` is confirmed (`internal/gui/dlna_screencast.go`), as are the 503 on concurrent readers and the HEAD-probe comment. **However:** (a) the live stream goes through Go `net/http` `io.Copy` with no Content-Length and no `Transfer-Encoding: identity`. Go's `server.go` then sets `cw.chunking = true` for every HTTP/1.1 request, and closes the connection to end the body only for HTTP/1.0. **So go2tv's live TS is chunked on HTTP/1.1 renderers.** It is evidence *for chunked* working on whatever TVs its users have, not for close-delimited. (b) The screencast payload uses `Transcode: false`, so `contentFeatures.dlna.org` is `DLNA.ORG_CI=0`, with no OP and no FLAGS, not CI=1. (c) The screencast file is built only for desktop (`//go:build !(android \|\| ios)`) and uses ffmpeg. |
| 9 | "2012 [Samsung] models speak HTTP/1.0 and reject chunked bodies" and the TV "said 'file not supported' for all chunked transcoded streams" (Gerbera PR 3954). This underpins "close-delimited first, chunked last". (§1.8, §2.1) | **REFUTED (mischaracterised)** | PR text (https://github.com/gerbera/gerbera/pull/3954, merged 1 Oct 2026): the resource was declared `UPNP_USING_CHUNKED` and libupnp "rejects that for any request that is not HTTP/1.1", so **the server returned 406** to the TV's HTTP/1.0 HEAD and GET. The TV never received a chunked body. The fix (`UPNP_UNTIL_CLOSE`) is what RFC 9112 already requires for HTTP/1.0 clients. It shows nothing about HTTP/1.1 TVs refusing chunked. The PR was also about finite transcoded files, not endless streams. **Correction:** the fallback order "close-delimited → fake length → chunked" has no primary support. The only claim that chunked is refused is MirrorCast's README for Philips sets. Pick framing by request version: HTTP/1.0 must be close-delimited. For HTTP/1.1, treat close-delimited and chunked as equal candidates, and test both on devices. |
| 10 | The Cast shell allows `ws://` to the phone from an HTTPS receiver: "VERIFIED in Chromium Cast shell code, LIKELY on firmware" (repeated from google-cast.md). (§3.6) | **UNCERTAIN** | `chromecast/browser/cast_web_contents_impl.cc:695-699` does set `allow_mixed_content = true`. But Blink `MixedContentChecker::IsWebSocketAllowed` starts from the `AllowRunningOfInsecureContent` pref and lets the frame's content-settings client override it, so the outcome depends on per-app config (see google-cast.md's own skeptic row 9). **New finding:** current Blink also allows a `ws://` to a local or loopback target past the mixed-content check when `kLocalNetworkAccessChecksWebSockets` is on (`IsWebSocketLNAAllowed`, enabled by default on `main`). Recent Cast firmware may therefore allow it regardless, while older firmware may not. Only hardware can settle this. Do not call it VERIFIED. |
| 11 | One capture feeds two H.264 encoders, with the GL stage marked "optional". (§5 diagram, rule 5) | **REFUTED (architecture gap)** | `MediaProjection` docs: for target SDK U (34) and up, a `SecurityException` is thrown if "this instance has already taken a recording through `createVirtualDisplay`". So there is one VirtualDisplay per projection, and a VirtualDisplay renders into exactly one `Surface`. Feeding two encoders, or swapping the encoder on restart without re-prompting, **requires** a GL fan-out stage (SurfaceTexture → two EGL window surfaces) or `VirtualDisplay.setSurface`. GL is mandatory for the two-encoder design and for letterboxing. |
| 12 | UPnP facts: AVTransport required and optional actions, only `TRACK_NR` seek required, RenderingControl volume and mute optional (only `ListPresets` and `SelectPreset` required), UDA MX ≥ 1 and < 5, TTL 2, send M-SEARCH more than once, a `:2` device answers `:1` searches. (§1.2, §1.5, §1.6) | **CONFIRMED** | `pdftotext` of the official PDFs. AVTransport v1 action table: Pause, Record, SetNextAVTransportURI, SetPlayMode, SetRecordQualityMode and GetCurrentTransportActions are `O`. Seek, Next and Previous are `R`. "Only value 'TRACK_NR' is required." RenderingControl v1: ListPresets and SelectPreset are `R`; Get/SetVolume and Get/SetMute are `O`. UDA 1.1: "MUST be greater than or equal to 1 and SHOULD be less than 5", "TTL … SHOULD default to 2", "SHOULD send each M-SEARCH message more than once", and the xyz:2 → xyz:1 rule. |
| 13 | Library facts: NanoHTTPD last release 2.3.1 in Aug 2016; Ktor's engine table lists CIO without Android; ScreenStream ships Ktor 3.6.2; jUPnP is CDDL-1.0 and its Android bundle depends on Jetty 9 + javax.servlet; Cling is unmaintained; RootEncoder `mpeg2ts` is Apache-2.0 Kotlin with AUD, PSI every 40 packets and PTS only. (§1.9, §4.2, §2.5) | **CONFIRMED** | The NanoHTTPD 2.3.1 jar on Maven Central is `Last-Modified: 12 Aug 2016`. The ktor.io engines table shows CIO for "JVM, Native, GraalVM, JavaScript, WasmJs", and Android appears nowhere on the page. ScreenStream `libs.versions.toml` has `ktor = "3.6.2"`. Ktor CIO's latest on Maven Central is 3.6.2. jUPnP clone: CDDL `LICENSE.txt`; `bundles/org.jupnp.android/pom.xml` depends on `org.jupnp.transport.jetty9` and `org.jupnp.transport.javax.servlet`; the README says "forked from the no-longer maintained Cling project". RootEncoder clone (25 Nov 2026): Apache-2.0; `H264Packet.kt` inserts `0x09` AUD and SPS/PPS on keyframes; `PsiManager.patPeriod = 40`; `Pes.kt` is PTS only. qrcodegen 1.8.0 jar is 38,132 bytes. |
| 14 | Philips 2012–2018 sets reject live MPEG-TS and accept only MPEG-PS (MPEG-2 + AC3). MirrorCast's approach "implies about 20 s" latency. (§0.4, §2.1, §2.4) | **UNCERTAIN** | The MirrorCast README exists (PolyForm-NC) and says the GetProtocolInfo response "lists MPEG-TS profiles — yet the file player rejects them", "Endless chunked responses are refused", and "pre-fills ~20 MiB (≈20 s)". It is one vendor README with no per-model logs. **Correction:** the same README says "Latency is a few seconds", so "implies about 20 s" is the researcher's inference and contradicts the source. Keep Philips non-Android as "expect failure, probe honestly". Platform FGS facts were also re-checked and **confirmed**: `connectedDevice` prerequisites include `CHANGE_WIFI_MULTICAST_STATE`, and photo-picker HDR→SDR transcoding has "a 1 minute limit on video length". |

### Corrections to apply to the body of this report
1. In §0.6, §2.5 and §3.2, replace "writes no `tfdt`" with: "1.12.0 writes `tfdt`, but still sets `base-data-offset-present` with an absolute offset, which breaks the MSE movie-fragment-relative rule, and cuts only GOP-sized fragments at keyframes". Also note that Google Maven listed only up to `1.12.0-rc01` when this was checked, although the release notes date 1.12.0 to 2026-12-09.
2. In §2.1, change the go2tv row to "chunked on HTTP/1.1 (Go net/http default), close-delimited on HTTP/1.0, `contentFeatures` = `DLNA.ORG_CI=0`". Change the Gerbera row to "server returned 406 to HTTP/1.0 for chunked resources; close-delimited fixed it". In §1.8 remove "2012 models … reject chunked bodies".
3. In §2.1's conclusion, drop the claim that close-delimited is "most compatible". Choose framing by HTTP version (HTTP/1.0 must be close-delimited), and treat chunked and close-delimited as equal first candidates for HTTP/1.1 until device data exists. Keep fake-length as the last resort.
4. In §3.1, replace "Every WebCodecs interface is SecureContext" with "the codec interfaces (`VideoDecoder`, `AudioDecoder`, `VideoEncoder`, `ImageDecoder`) are SecureContext".
5. In §3.6, downgrade "Cast shell allows ws://" from VERIFIED to UNCERTAIN.
6. In §5, make the GL stage mandatory whenever more than one encoder or encoder restarts are needed, because of the one-VirtualDisplay-per-MediaProjection rule on targetSdk ≥ 34.
7. In §2.4, MirrorCast reports "a few seconds", not ~20 s.

### Important unanswered questions
- **LNP and incoming connections from picked devices:** if a TV or Chromecast is chosen through the Output Switcher or the NSD picker, can it open TCP connections *to* our HTTP server without `ACCESS_LOCAL_NETWORK`? Local-file casting to Cast needs this even when Cast control goes through the switcher. The docs are silent, so test it on Android 17.
- **LNP scope on hotspot and Wi-Fi Direct interfaces** (`ap0`/`swlan0`/`p2p-*`): are these "local network" for the gate? Miracast and hotspot mode depend on the answer.
- **Live framing per TV:** which of chunked, close-delimited or fake-length works on Samsung 2016–2025, LG webOS 6–26, Sony and Philips Android? No primary source answers this, and only a device matrix can.
- **Probe validity:** a TV that pre-buffers a few MB and then stalls can pass the "reads for >5 s and reports PLAYING" probe. What exact probe avoids false "supported" claims, per the product rule "never fake"?
- **Encoder concurrency:** can two hardware H.264 sessions plus GL fan-out run alongside screen capture on mid-range SoCs? `getMaxSupportedInstances()` is only "a hint for an upper bound".
- **`KEY_PREPEND_HEADER_TO_SYNC_FRAMES` support rate:** the docs say an unsupported encoder "will fail to configure". The fallback of injecting csd-0/csd-1 must be the default path, not an afterthought.
- **Cast receiver `ws://`** on real firmware (Chromecast gen 3, CCwGTV, Google TV Streamer, Nest Hub, third-party Cast TVs), and whether a sufficiently recent firmware takes the `IsWebSocketLNAAllowed` path.
- **iOS MMS under continuous low-latency appends:** does WebKit evict or fire `endstreaming` with a sub-second buffer, and does per-frame `appendBuffer` hold 30 fps on older iPhones?

Primary sources fetched in this review: developer.android.com (local-network-permission, MediaMuxer.OutputFormat, MediaRecorder, MediaRecorder.OutputFormat, MediaFormat, MediaCodec, CodecCapabilities, MediaProjection, FGS service types, photo picker); W3C specs (webcodecs, media-source, webrtc-pc, mse-byte-stream-format-isobmff); Chromium source (`cast_web_contents_impl.cc`, `mixed_content_checker.cc`, `services/network/public/cpp/features.cc`, ask-before-http guide); WebKit `ManagedMediaSource.idl` and `MediaSource.cpp`; MDN BCD JSON; Google Maven `media3-muxer` 1.11.1 and 1.12.0-rc01 AARs and Media3 `RELEASENOTES.md`; Go `net/http/server.go`; clones of go2tv, jUPnP and RootEncoder; UPnP AVTransport:1, RenderingControl:1 and UDA 1.1 PDFs; Gerbera PR 3954; MirrorCast README; the LG webOS forum thread; npm registry; Maven Central.
