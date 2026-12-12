# AirPlay sender from Android (Allcast), without Apple DRM — research report

Date: 2026-12-11. Scope: what a non-Apple Android sender (Kotlin, minSdk 31, targetSdk 37) can do with AirPlay receivers today, with no FairPlay.

Evidence labels:
- **VERIFIED**: a primary source says so. Primary sources here are official docs, source code of a working implementation, or a spec text.
- **LIKELY**: secondary sources or consistent implementer test reports. Unmerged PRs and issue threads fall here.
- **UNKNOWN**: no reliable evidence. Needs on-device testing.

Sources were read as of December 2026. They include pyatv master at `b277a4c` (0.18.0, 2026-06-19) and its open PRs #2846, #2941 and #2942 (fetched with git). Also read: OwnTone master (29.4, 2026-11-22), UxPlay master (2026-12-09), the openairplay spec repo, Apple and Android docs, and RFC 8216 / rfc8216bis-22.

---

## 0. TL;DR

1. **The classic AirPlay 1 HTTP `POST /play` is effectively dead on current Apple TVs and was never on third-party AirPlay 2 TVs.**
   - Apple TV on tvOS 18 and tvOS 26/27: `POST /play` returns 200, but `/playback-info` returns 500/403 and the TV never fetches the media. Status: LIKELY, from several independent pyatv reports.
   - LG webOS TVs answer 404 to `/play` and `/playback-info`. Status: VERIFIED, from pyatv issues and PR docs.
   - **What works is the "AirPlay video v2 / play-queue" flow that macOS Safari uses.** It runs over an encrypted RTSP session: SETUP of a remote-control stream (type 130), then `POST /command` with `insertPlayQueueItem` and `setRate`.
   - Reported working on Apple TV tvOS 26.5/27.x, LG OLED C2 (2022), and a Samsung Frame 2025. This includes **HLS live**. Status: LIKELY, from implementer tests in unmerged pyatv PRs #2846 and #2941.
2. **Pairing is mandatory and implementable.**
   - The "Saisissez le code affiché sur la TV" prompt is HAP-style pair-setup: `POST /pair-pin-start` makes the TV show a 4-digit code, then SRP-6a 3072/SHA-512 + Ed25519 + X25519 + ChaCha20-Poly1305 + HKDF-SHA-512. It is done once; every later session runs pair-verify.
   - Speakers usually accept **transient** pairing (fixed PIN 3939, no UI).
   - Kotlin + BouncyCastle (lightweight API) covers every primitive. The one catch: BC's SRP6 `M1` formula is not the HAP one, so it must be hand-written. Estimate **~2–3 person-weeks** for pairing and the encrypted channel, test vectors included.
3. **True AirPlay screen mirroring needs Apple FairPlay on receivers with the legacy AES key holder; not on CoreUtils receivers.** Status: corrected 2026-12-11, see §4.1.
   - On Apple TVs, UxPlay/RPiPlay and AirServer (feature bit 14, FairPlay SAP), the mirroring SETUP must carry a 72-byte FairPlay-encrypted AES key (`ekey`), negotiated through `/fp-setup`.
   - On TVs built on Apple's receiver SDK with CoreUtils pairing and **no bit 14** (Philips, Roku, LG, TCL, Hisense…), the screen's frames are keyed from the pair-verify secret with ChaCha20-Poly1305: no FairPlay. Allcast implements this ("live screen", §4.1).
   - No open-source or licensable sender-side FairPlay exists. Receivers such as UxPlay only emulate the server side, with a library of "unclear legal status".
   - **Do not build it.** It is not feasible legally or practically for Allcast.
   - The honest alternative is a **"live screen (delayed)" HLS stream** served from the phone and queued with `mediaType: "streaming"`. Expect **~5–6 s latency with 1 s segments and ~8–10 s with 2 s segments**. These figures are derived from RFC 8216 rules and still need measurement. Label the feature as delayed, never as "mirroring".
4. **Music.**
   - Phase 1: play-queue URL to video-capable receivers (Apple TV, AirPlay TVs). This is cheap and reuses the video path.
   - Phase 2, optional: AirPlay 2 realtime audio (RTP type 96, PCM/ALAC, NTP timing, transient pairing) plus RAOP v1 fallback for speakers. This is proven by pyatv and OwnTone, but it is a large, fragile surface (OwnTone 29.4 had to fix "AirPlay to HomePod OS 27 not working").
   - PTP-only speakers (Sonos Era, Samsung speakers, shairport-sync AirPlay 2) need UDP 319/320. Android apps reportedly gained access to those ports in 2026 (LIKELY, heise/Android Authority). Must be tested.
5. **Android 17 (API 37).** All of this traffic needs `ACCESS_LOCAL_NETWORK`: mDNS, outgoing RTSP, the incoming HTTP fetches from the TV, and the incoming UDP timing. Status: VERIFIED.

---

## 1. Discovery and capability detection

### 1.1 mDNS services

**`_airplay._tcp` (port normally 7000).** TXT keys: `deviceid`, `features` (or `ft`), `flags`, `model`, `osvers`, `srcvers`, `protovers`, `pi`, `psi`, `pk`, `gid`, `igl`, `gcgl`, `acl`, `act`, `vv`. Source: pyatv protocols.md, https://pyatv.dev/documentation/protocols/ (VERIFIED).

**`_raop._tcp` (instance name `MAC@Name`).** TXT keys:
- `et` (encryption types): 0 = none, 1 = RSA, 3 = FairPlay, 4 = MFiSAP, 5 = FairPlay SAPv2.5
- `cn` (codecs): 0 = PCM, 1 = ALAC, 2 = AAC, 3 = AAC-ELD, 4 = OPUS
- `ss`, `sr`, `ch`, `tp`, `vn`, `pw`, `ft`, `sf`, `am`

Source: same page (VERIFIED).

**tvOS 18+ note.** "For an Apple TV with tvOS 18 or later, AirPlay receivers no longer advertise their device ID (MAC address)" (VERIFIED, Apple Platform Deployment, https://support.apple.com/guide/deployment/dep9151c4ace/web). Do not key devices on `deviceid`. Use the `pi`/`psi` UUIDs plus the service name.

### 1.2 Feature bits that matter

The `features` value is `0xLOWER,0xUPPER`, i.e. a 64-bit value `(upper<<32)|lower`. LG does not zero-pad the lower word (`0x7F8AD0,0xB8BCF46`), and naive string concatenation breaks the parse (VERIFIED, pyatv PR #2942 commit `41bb1ee`).

Bit names come from https://openairplay.github.io/airplay-spec/features.html and pyatv `pyatv/protocols/airplay/utils.py`.

| bit | meaning |
|---|---|
| 0 | Video (AirPlay 1 `/play`) |
| 1 | Photo (`PUT /photo`) |
| 4 | VideoHTTPLiveStreams |
| 5 | Slideshow |
| 7 | Screen (mirroring) |
| 9 | Audio |
| 27 | SupportsLegacyPairing |
| 38 | SupportsUnifiedMediaControl / CoreUtils (pyatv treats 38 or 48 as "AirPlay 2") |
| 40 | Buffered audio |
| 41 | PTP |
| 43 | System pairing |
| 46 | HomeKit pairing and access control |
| 48 | Transient pairing / CoreUtils pairing and encryption |
| 49 | **SupportsAirPlayVideoV2** (play-queue video) |
| 51 | UnifiedPairSetupAndMFi |

Real feature strings decoded (my decoding of strings found in primary sources):

| Device (source) | features | 0 video v1 | 1 photo | 4 HLS | 7 screen | 41 PTP | 48 transient | 49 video v2 |
|---|---|---|---|---|---|---|---|---|
| Apple TV 4K `AppleTV6,2`, tvOS 14.7 (pyatv protocols.md) | `0x4A7FDFD5,0x3C155FDE` | yes | **no** | yes | yes | yes | yes | no |
| Apple TV 3 (pyatv tests) | `0x5A7FFFF7,0xE` | yes | yes | yes | yes | no | no | no |
| LG webOS TV (pyatv PR #2942) | `0x7F8AD0,0xB8BCF46` | **no** | **no** | yes | yes | yes | yes | **yes** |
| HomePod-class speaker (pyatv atvremote.md) | `0x4A7FCA00,0xBC354BD0` | no | no | no | no | yes | yes | no |

- **No modern receiver sample advertises the Photo bit.** Treat `PUT /photo` as legacy-only (see §2.4).
- No tvOS 26 feature string was found. Whether bit 0 is still set on tvOS 26 is UNKNOWN. Even if it is, `/play` does not work there (see §2.2).

### 1.3 Status flags (`flags`/`sf` TXT, or `statusFlags` in `GET /info`)

These come from the OwnTone `src/outputs/airplay.c` enum (VERIFIED) and pyatv `utils.py` (VERIFIED):
- `0x8`: PIN required (every time)
- `0x80`: password required
- `0x200`: one-time pairing required
- `0x400`: HomeKit access control

The Apple TV sample `flags=0x244` has `0x200` set. It needs a one-time on-screen-code pairing, which is the "Saisissez le code affiché sur la TV" flow.

TXT `acl=1` means access is limited to the Home. pyatv marks this as `PairingRequirement.Disabled`, and a third party cannot pair (VERIFIED, pyatv `update_service_details`). `act=2` ("current user") is marked Unsupported (VERIFIED, pyatv `get_pairing_requirement`).

On tvOS 26+, `GET /info` over plain HTTP returns 403. It returns 200 only over the encrypted RTSP channel after pair-verify (LIKELY, pyatv PR #2846 comments).

---

## 2. Question 1: what a third-party sender can do (video, photo)

There are three different "play a URL" protocols. Pick per receiver at runtime.

### 2.1 Protocol A: AirPlay 1 HTTP (port 7000, no RTSP, optional legacy pairing)

This comes from the openairplay spec (https://openairplay.github.io/airplay-spec/, repo `openairplay/airplay-spec`, `src/video/http_requests.md` and `src/photos/http_requests.md`). Status: VERIFIED as a spec, last updated 2020.

- `GET /server-info` returns an XML plist with `deviceid`, `features`, `model`, `protovers`, `srcvers`.
- `POST /play`. Body is either `Content-Type: text/parameters` with `Content-Location: <url>\nStart-Position: <0..1 fraction>`, or `application/x-apple-binary-plist` with the same keys. Header `X-Apple-Session-ID: <uuid>`. The spec says "MP4 movies are supported using progressive download. HTTP Live Streaming might be supported as well, as indicated by the VideoHTTPLiveStreams feature flag".
- pyatv comment: "The Apple TV requires the request to stay open during the entire play duration" (VERIFIED, pyatv `AirPlayStream.play_url`).
- `POST /scrub?position=<seconds>`; `GET /scrub` returns `duration: x\nposition: y`.
- `POST /rate?value=0.000000|1.000000`.
- `POST /stop`.
- `GET /playback-info` returns a plist with `duration`, `position`, `rate`, `readyToPlay`, `loadedTimeRanges`, `seekableTimeRanges`, `playbackBufferEmpty/Full`, `playbackLikelyToKeepUp`.
- `PUT /photo` sends the JPEG body. Headers: `X-Apple-AssetKey: <uuid>`, optional `X-Apple-Transition: Dissolve`, and `X-Apple-AssetAction: cacheOnly|displayCached` for caching. Related: `GET /slideshow-features`, `PUT /slideshows/1`.
- Event channel: the sender opens a second connection with `POST /reverse` (`Upgrade: PTTH/1.0`). The receiver then sends `POST /event` plists (`category=video`, `state=loading|playing|paused|stopped`).

**Who still accepts it:**
- Apple TV 2/3 and AirPlay-1-era receivers. On Apple TV 3, the "Require Device Verification" setting forces legacy pairing (§3.2).
- Cheap Miracast/AirPlay dongles (MiraScreen, AnyCast). These are LIKELY to accept it, but there is no primary source for `/play` on them.
- Not LG/Samsung AirPlay 2 TVs: no bit 0, and LG returns 404 (VERIFIED, pyatv issues #1518 and #2393).

### 2.2 Protocol B: AirPlay 2 session + `POST /play` (the "video v1 over RTSP" path)

This is pyatv `AirPlayV2.play_url`, used for receivers announcing bit 38 or 48. It worked from pyatv 0.13.3 (2023-08-03, "The play_url functionality has been restored on tvOS") through tvOS 17. Status: VERIFIED for the code, and VERIFIED that it worked then (CHANGES.md).

Sequence (pyatv `pyatv/protocols/raop/protocols/airplayv2.py`):
1. Pair-verify, which turns on the encrypted channel (§3).
2. `SETUP` with a bplist containing `deviceID`, `sessionUUID`, `timingPort`, `timingProtocol: "NTP"`, `isMultiSelectAirPlay`, `macAddress`, `model`, `name`, `osName`, `osVersion`, `sourceVersion`, and so on. The response contains `eventPort`.
3. Connect to the event channel and start `POST /feedback` every 2 s, then `RECORD`.
4. `POST /play` with a bplist containing `Content-Location`, `Start-Position-Seconds`, `uuid`, `streamType: 1`, `mediaType: "file"`, `rate: 1.0`, and so on.
5. `PUT /setProperty?isInterestedInDateRange`, `PUT /setProperty?actionAtItemEnd`, then `POST /rate?value=1.000000`. Without the rate call, playback "will start paused".
6. Poll `GET /playback-info`.

**Status on current tvOS: broken.**
- tvOS 18.0: `/playback-info` returns 500 (pyatv #2512, Oct 2024).
- tvOS 26.2: 500 (pyatv #2821, Feb 2026).
- tvOS 26.6: `/play` returns 200, but `/playback-info` returns 500, "the local HTTP server received only a GET /favicon.ico, never a request for the video file" (pyatv #2906, Aug 2026).
- tvOS 27.0: `/playback-info` returns 403 (pyatv #2906, Oct 2026).

Taken together this is LIKELY (several independent reports). **Do not rely on it. Treat it only as a fallback for tvOS ≤ 17.**

### 2.3 Protocol C: AirPlay 2 "video v2 / play queue" (the macOS flow). This is the one to implement.

Sources:
- pyatv PR #2941, which adds `docs/documentation/protocols.md` § "Video v2 (third party receivers)" and `AirPlayVideoV2Player` (opened 2026-11-08, open).
- pyatv PR #2846, the tvOS 26/27 fix using the same `/command` queue (opened 2026-04-25, open).
- dart_cast docs (https://pub.dev/documentation/dart_cast/latest/).

The protocol content below is VERIFIED as what those implementations send. Receiver behaviour is LIKELY (tested by implementers, PRs not yet merged).

Sequence, quoting the PR #2941 doc:
1. Pair-verify (or transient pair-setup), then `SETUP` (session, as in §2.2) and connect the event channel.
2. `RECORD`, then `POST /feedback` every 2 s.
3. `SETUP` a remote control stream:
   ```
   {'streams': [{'type': 130, 'controlType': 1,
                 'channelID': '<deviceid of receiver>-RCS-2',
                 'clientUUID': '<random UUID>',
                 'clientTypeUUID': 'A6B27562-B43A-4F2D-B75F-82391E250194'}]}
   ```
   The response is `{'streams': [{'streamID': 6, 'type': 130}]}`. PR #2846 sends a hard-coded `channelID`, so the value is probably not validated (LIKELY). That matters because tvOS 18+ no longer advertises `deviceid`.
4. Commands: `POST /command`, header `X-Apple-StreamID: <streamID>`, bplist body `{'params': {'data': <bplist of command>}}`. Commands macOS sends:
   ```
   {'type': 'insertPlayQueueItem',
    'item': {'uuid': '<UUID>', 'Content-Location': 'http://10.0.0.2:8765/video.mp4',
             'Start-Position': {'flags': 1, 'value': 0, 'epoch': 0, 'timescale': 1000000000},
             'mediaType': 'file', 'playbackRestrictions': 0, 'referenceRestrictions': 3,
             'supportsIntegratedTimeline': False, 'allowedCommonMediaClientDataKeys': 0,
             'snapTimeToPausePlayback': False, 'clientBundleID': 'com.apple.WebKit.GPU'}}
   {'type': 'setProperty', 'property': 'actionAtItemEnd', 'value': 1}
   {'type': 'setRate', 'rate': 1.0}     # 0.0 pauses
   {'type': 'playbackInfo', 'kind': 'request', 'messageID': 1}
   ```
   Other commands used: `seek` and `stop` (dart_cast).
5. **HLS.** Use `'mediaType': 'streaming'` and add `timeToPausePlayback` and `timeToPauseBuffering`, both set to an invalid CMTime (all zeros). "For live streams, [macOS] sends `Start-Date` (a date) instead of `Start-Position`. A live playlist sent with `'mediaType': 'file'` stays in `loading` and never starts." (PR #2941 doc, observed on LG).
6. Events arrive as `POST /command` on the event channel, which must be answered with `RTSP/1.0 200 OK`. Otherwise the receiver closes it after 30 s (VERIFIED, pyatv protocols.md). Events include `{'type': 'playbackState', 'name': 'loading|readyToPlay|playing|paused|stopped', 'params': {...position, duration...}}` and `{'type': 'notification', 'name': 'itemPlayedToEnd' | 'itemFailedToPlayToEnd'}`.
7. To stop, close the connection or send `stop`.

Additional observations from the PR #2846 thread (LIKELY):
- On tvOS 27, `Start-Position-Seconds` is ignored and the CMTime `Start-Position` is honoured.
- On tvOS 27.2, one rework revision saw "the TV closes the stream after about 30 s, every time". It was not reproduced with another revision on 27.2.1. **This is a risk to test explicitly.**
- The receiver (AppleCoreMedia) "asks for `bytes=0-1` first and then a bunch of ranges". **The phone HTTP server must support Range/206.**

Tested receivers:

| Receiver | Result | Source | Status |
|---|---|---|---|
| Apple TV 4K gen 3, tvOS 27.0 | local MP4 played to end | PR #2846 comments | LIKELY |
| AppleTV14,1, tvOS 27.2.1 | local MP4 to end, **public HLS live started** | PR #2846 | LIKELY |
| tvOS 26.5 | remote HLS, local HLS, local progressive MP4 reached `playing` | PR #2846 | LIKELY |
| Apple TV, tvOS 27.0 (#2906 commenter) | "a remote 1080p60 HLS live stream plays" | pyatv #2906 | LIKELY |
| Samsung Frame 2025 | "Manually tested play_url against AppleTV and Samsung Frame 2025" | PR #2846 description | LIKELY (one line, no detail) |
| LG OLED42C24LA (webOS, AirPlay SDK 3.72), PIN-paired | MP4 plays | PR #2941 | LIKELY |
| LG OLED65C24LA (AirPlay 3.5.0.244) | **HLS works** | PR #2941 comment, 2026-12-01 | LIKELY |
| TCL Google TV (Apple AirPlay receiver SDK) | "export no /play, /rate or /scrub", so the queue is needed | dart_cast commit, quoted in PR #2846 | LIKELY |
| Sony Bravia, Vizio, Roku, Hisense | no data | none | UNKNOWN (probably the same Apple-SDK behaviour as LG/TCL) |

**FairPlay is not involved in the URL play-queue flow.** Neither PR does `/fp-setup`, and both report working playback (LIKELY).

### 2.4 Photos

- `PUT /photo` is VERIFIED only for AirPlay 1 receivers (bit 1). The Apple TV 4K and LG samples do not advertise bit 1.
- Whether `/photo` still works on tvOS 17/18/26 is UNKNOWN. I found no report. LIKELY not supported, because it is not advertised.
- For LG/Samsung/Apple-SDK TVs: no Photo bit, so not supported (LIKELY).
- Honest workarounds:
  - (a) Encode the photo into a short H.264 MP4, or a one-segment HLS with a still frame, on the phone with MediaCodec, and queue it with `mediaType: "file"`. The receiver shows a video player UI (scrubber). This is real, but it must be shown as "photo (via video player)". Status LIKELY, because it reuses a working path.
  - (b) A slideshow as one HLS stream.
  - Queueing a raw JPEG URL with `insertPlayQueueItem` is UNKNOWN and probably fails, because AVPlayer does not render still images.

### 2.5 HTTP server on the phone: requirements

These come from the observations above and the Apple HLS authoring spec (https://developer.apple.com/documentation/http-live-streaming/hls-authoring-specification-for-apple-devices).
- Range requests with `206 Partial Content`, `Accept-Ranges: bytes`, a correct `Content-Length`, and `Content-Range`. LIKELY required, since the receiver probes `bytes=0-1`.
- MIME types:
  - `application/vnd.apple.mpegurl` for `.m3u8`
  - `video/mp2t` for TS
  - `video/mp4` or `video/iso.segment` (`.m4s`) for fMP4
  - `audio/aac` for ADTS (VERIFIED, authoring spec 10.4)
- No redirects for media (authoring spec 8.18).
- Plain HTTP on the LAN IP was used in the tests ("local HLS", "local MP4"). Status LIKELY.
- Privacy: bind to the Wi-Fi interface only. Use unguessable per-session path tokens such as `/s/<128-bit random>/seg12.ts` so other LAN hosts cannot browse media. Never log or forward requests off-LAN.

### 2.6 Android 17 local-network permission (applies to everything here)

"Starting in Android 17 (API level 37), local network protections are enforced for apps targeting Android 17 or higher." Permission: `ACCESS_LOCAL_NETWORK` (runtime, NEARBY_DEVICES group). The following are all covered: "Making an outgoing TCP connection", "Accepting an incoming TCP connection", "Sending a UDP unicast, multicast, broadcast", and "Receiving an incoming UDP …". Source: VERIFIED, https://developer.android.com/privacy/local-network-permission.

For AirPlay this means:
- mDNS discovery
- RTSP on 7000
- the event channel
- **inbound** TCP from the TV to our HTTP server
- **inbound** UDP NTP timing requests

The NSD picker path (`DiscoveryRequest.FLAG_SHOW_PICKER`) lets an app connect to the picked device without the permission. Whether *inbound* connections from that device (the TV fetching media) are also allowed is UNKNOWN. Plan to request `ACCESS_LOCAL_NETWORK`.

---

## 3. Question 2: pairing (the "enter the code shown on the TV" flow)

### 3.1 Decision tree (from OwnTone `response_handler_info_generic` and pyatv `auth/__init__.py`)

The OwnTone logic below is VERIFIED from source:

```
GET /info (or TXT flags) -> statusFlags
if acl == 1                      -> cannot pair (Home-only)            [pyatv]
elif statusFlags & 0x200 (one-time pairing):
     if stored credentials       -> pair-verify
     else                        -> POST /pair-pin-start, ask user for code, HAP pair-setup(PIN)
elif statusFlags & 0x8 (PIN every time) -> pair-pin-start + pair-setup(PIN) each session
elif statusFlags & 0x80 (password)      -> HAP pair-setup with the *password* as SRP secret, then pair-verify
else                              -> transient pair-setup (PIN 3939)
     if /pair-setup M1 answers 470 (RTSP "Connection Authorization Required") -> fall back to PIN flow
```

pyatv chooses transient credentials when no credentials are stored and the features have bit 43 or 48 (VERIFIED, `extract_credentials`). Legacy (§3.2) applies only to AirPlay-1-era devices (bit 27 without 38/48).

### 3.2 Legacy PIN pairing (Apple TV 3; "device authentication" enforced since tvOS 10.2)

Source: pyatv `protocols/airplay/auth/legacy.py` and `protocols/airplay/srp.py` (VERIFIED).

1. `POST /pair-pin-start` (no body). The TV shows a 4-digit PIN.
2. `POST /pair-setup-pin`, bplist `{method: "pin", user: <8-byte client id, hex upper>}`. The response is `{pk, salt}`.
3. SRP-6a with the **RFC 5054 2048-bit group, SHA-1** (srptools default hash), username = client id, password = PIN. The session key is non-standard: `K = SHA1(S || 00000000) || SHA1(S || 00000001)`.
4. `POST /pair-setup-pin` with `{pk: A, proof: M1}`.
5. `POST /pair-setup-pin` with `{epk, authTag}`. This is AES-128-**GCM** of our Ed25519 public key, where:
   - key = `SHA512("Pair-Setup-AES-Key" || K)[0:16]`
   - IV = `SHA512("Pair-Setup-AES-IV" || K)[0:16]` with the **last byte +1**.
6. Each session, `POST /pair-verify`:
   - Body `01 00 00 00 || X25519_pub(32) || Ed25519_pub(32)`. The response is the ATV X25519 public key (32) plus 32 bytes of data.
   - Shared key = X25519. AES-**CTR** key and IV = `SHA512("Pair-Verify-AES-Key"/"Pair-Verify-AES-IV" || shared)[0:16]`.
   - Send `00 00 00 00 || AES-CTR(data, Ed25519_sign(ourX25519pub || atvX25519pub))`.
   - Legacy pairing "is only used to verify a connection, it does not enforce any encryption" (pyatv supported_features).

### 3.3 HAP pair-setup (AirPlay 2: Apple TV tvOS 11+, LG/Samsung TVs, password case)

Sources: pyatv `protocols/airplay/auth/hap.py`, `pyatv/auth/hap_srp.py`, `hap_tlv8.py`; OwnTone `src/pair_ap/pair_homekit.c` (VERIFIED).
- Headers: `User-Agent: AirPlay/…`, `Content-Type: application/octet-stream`, `X-Apple-HKP: 3` (normal) or `4` (transient).
- TLV8 types: Method 0x00, Identifier 0x01, Salt 0x02, PublicKey 0x03, Proof 0x04, EncryptedData 0x05, State 0x06, Error 0x07, Signature 0x0A, Name 0x11, Flags 0x13 (TransientPairing = 0x10). Values longer than 255 bytes are split into consecutive TLVs of the same type.

Steps:
0. `POST /pair-pin-start`. The TV displays the code.
1. M1: `POST /pair-setup` with `{Method: 0x00, State: 0x01}`. The response M2 is `{State: 2, Salt (16 B), PublicKey B (384 B)}`.
2. SRP-6a: **RFC 5054 3072-bit group (g = 5), H = SHA-512, I = "Pair-Setup", P = PIN as ASCII digits**.
   - `M1 = H(H(N) xor H(g) | H(I) | s | A | B | K)`, with `K = H(S)` (OwnTone `calculate_M`, `hash_num`: numbers as minimal big-endian bytes).
3. M3: `{State 3, PublicKey A, Proof M1}`. M4 response: `{State 4, Proof M2}`. Verify M2 = `H(A | M1 | K)`.
4. M5: `{State 5, EncryptedData}`.
   - Inner TLV: `{Identifier: pairingId (UUID string bytes), PublicKey: our Ed25519 LTPK, Signature: Ed25519(iOSDeviceX || pairingId || LTPK)}`, optional `Name` (opack `{"name": ...}`).
   - `iOSDeviceX = HKDF-SHA512(K, salt "Pair-Setup-Controller-Sign-Salt", info "Pair-Setup-Controller-Sign-Info", 32)`.
   - Encryption: ChaCha20-Poly1305, key `HKDF(K, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info")`, nonce `"PS-Msg05"` left-padded with 4 zero bytes to 12.
5. M6 response: EncryptedData with nonce `"PS-Msg06"`. Inside are the accessory Identifier, its Ed25519 LTPK, and a Signature over `AccessoryX || id || LTPK`, where AccessoryX uses `"Pair-Setup-Accessory-Sign-Salt/Info"`. pyatv does not verify it (TODO); we should.
6. Store per receiver: accessory id, accessory LTPK, and our LTSK/LTPK and pairing id.

### 3.4 Transient pairing (speakers, HomePod; Apple TV if allowed)

pyatv `hap_transient.py` (VERIFIED):
- `POST /pair-pin-start` (pyatv sends it anyway).
- M1 is `{Method 0, State 1, Flags 0x10}`, then M2 and M3/M4 as above with **PIN 3939**.
- Stop after M4. The control keys are derived from the SRP session key K (64 bytes) with the Control-Salt HKDF.
- openairplay `pairing/hkp.md`: "Default code is 3939 … Transient Pairing … EncryptionKey is SRP shared secret".

Whether an Apple TV set to "Everyone" or "Same network" accepts transient pairing without the code is UNKNOWN. Its flags (0x200) say one-time pairing is required, and OwnTone falls back to PIN when it gets 470. Implement both paths.

### 3.5 Pair-verify (every session after a normal pair-setup)

pyatv `hap.py` / `hap_srp.verify1` (VERIFIED):
1. M1: `{State 1, PublicKey: ephemeral X25519 pub}`.
2. M2 response: `{State 2, PublicKey: accessory X25519, EncryptedData}`.
   - `shared = X25519`.
   - `key = HKDF(shared, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info")`.
   - Decrypt with nonce `"PV-Msg02"` to get `{Identifier, Signature}`.
   - Check that the identifier equals the stored id, and verify the signature over `accPub || accId || ourPub` with the stored LTPK.
3. M3: `{State 3, EncryptedData(nonce "PV-Msg03", TLV{Identifier: our pairingId, Signature: Ed25519_LTSK(ourPub || ourId || accPub)})}`. M4 response: `{State 4}`.

### 3.6 Encrypted channels

The following are VERIFIED (pyatv `auth/hap_session.py`, `auth/__init__.py`, `support/chacha20.py`, protocols.md; openairplay `pairing/hkp.md`).

**Control channel** (the same TCP connection on port 7000, right after verify):
- `out = HKDF-SHA512(shared, salt "Control-Salt", info "Control-Write-Encryption-Key", 32)`.
- `in = HKDF(…, "Control-Read-Encryption-Key")`.
- For transient, `shared` is the SRP K. For normal pairing it is the X25519 secret.
- Framing: `[len: uint16 LE (≤1024 plaintext)] [ChaCha20-Poly1305 ciphertext] [16-byte tag]`. AAD = the 2 length bytes.
- Nonce = 4 zero bytes followed by a 64-bit **little-endian** counter per direction, starting at 0 and incremented per frame.
- Requests on this channel are RTSP/1.0 or HTTP/1.1 text with bplist bodies.

**Event channel** (TCP to `eventPort`):
- Salt `"Events-Salt"`. The keys are **reversed** on the sender: we write with info `"Events-Read-Encryption-Key"` and read with `"Events-Write-Encryption-Key"`.
- Same framing.

**Data channel** (remote control, MRP):
- Salt `"DataStream-Salt<seed as unsigned 64-bit decimal>"`, info `"DataStream-Output/Input-Encryption-Key"`. Not needed for URL playback.

**Audio RTP (AirPlay 2 realtime)**:
- ChaCha20-Poly1305 with a sender-chosen 32-byte key passed as `shk` in the stream SETUP.
- AAD = RTP header bytes 4..12 (timestamp + SSRC). The 8-byte nonce counter is appended at the end of the packet (pyatv `airplayv2.send_audio_packet`).

### 3.7 Passwords

- **RAOP / AirPlay 1:** HTTP Digest (MD5). Read `realm` and `nonce` from `WWW-Authenticate` on 401. The response is `Authorization: Digest username=…, realm, nonce, uri, response=MD5(MD5(user:realm:pwd):nonce:MD5(method:uri))` (VERIFIED, pyatv `support/rtsp.py`).
- **AirPlay 2 password** (flag 0x80): OwnTone uses HomeKit *normal* pair-setup with the password as the SRP secret, without `/pair-pin-start` (VERIFIED, OwnTone source, "support password authentication for Airplay 2", 28.5/29.0).
- UxPlay's receiver-side `-pw` uses "HTTP digest Authentication" for iOS clients (VERIFIED, UxPlay README 1.72). Which method Apple TV demands is LIKELY the OwnTone one, but should be tested.

### 3.8 What is needed per receiver type and setting

| Receiver / setting | What the sender must do | Status |
|---|---|---|
| Apple TV (tvOS 11–27), Allow Access = Everyone or Same Network, no password | One-time on-screen-code HAP pair-setup (`/pair-pin-start`, user types 4 digits), then pair-verify on every connection. | VERIFIED (flags 0x200 sample; Apple: "The first time you use AirPlay with your Apple TV, you'll see an onscreen password", https://support.apple.com/102324) |
| Apple TV, Require Password | HAP pair-setup with the password (OwnTone), then verify. | LIKELY |
| Apple TV, Only People Sharing This Home (`acl=1`) | **Impossible** for a non-iCloud/Home device. Show a clear message. | VERIFIED (pyatv) |
| Apple TV 3, Require Device Verification | Legacy PIN pairing (§3.2). Unencrypted afterwards. | VERIFIED |
| LG webOS AirPlay 2 | PIN pair-setup ("Pairing: Mandatory" in pyatv #2393; PR #2941 "paired with PIN"). | LIKELY |
| Samsung AirPlay 2 ("Require code: first time only / every time / own code") | PIN pair-setup (first time or every time); password variant for "own code". | LIKELY (Samsung support pages describe the options; protocol mapping not tested) |
| HomePod, AirPlay 2 speakers (Sonos …) | Transient pairing (no UI). | VERIFIED (pyatv: HomePod remote control "only with transient credentials"; pyatv 0.13.0, 2023-06-15: "stream audio to previously unsupported receivers, like Sonos") |

### 3.9 Kotlin feasibility (BouncyCastle) and effort

All primitives exist in the BouncyCastle lightweight API (bcprov-jdk18on). I checked that these classes exist on BC `main`:
- `org.bouncycastle.crypto.agreement.srp.SRP6StandardGroups.rfc5054_3072` and `rfc5054_2048`
- `crypto.modes.ChaCha20Poly1305`
- `crypto.signers.Ed25519Signer`
- `crypto.agreement.X25519Agreement`
- `crypto.generators.HKDFBytesGenerator`

AES-GCM/CTR and SHA-512/SHA-1 come from the platform JCA. Bundle BC under its own package (or use Tink) rather than requesting the "BC" provider, which Android deprecated (https://developer.android.com/privacy-and-security/cryptography).

**Pitfall (VERIFIED, BC source `SRP6Util`):** BC's `calculateM1` is `H(PAD(A)|PAD(B)|PAD(S))` and `calculateKey` hashes padded S. HAP needs `M1 = H(H(N)^H(g) | H(I) | s | A | B | K)`, `K = H(S)` over minimal-length big-endian bytes. Use BC (or BigInteger) for `A`, `u`, `x`, `S`, and hand-write `K`, `M1` and `M2`.

Other pitfalls:
- Leading-zero handling. About 1/256 of handshakes fail if the padding is wrong.
- The 12-byte nonce layout.
- The 1024-byte frame split.
- TLV fragmentation over 255 bytes (B is 384 bytes).
- Binary plist encoding: write a small bplist writer/reader or use `dd-plist` (com.googlecode.plist).

| Work item | Estimate (person-days) |
|---|---|
| TLV8, bplist, RTSP/HTTP-over-socket client (custom framing, so OkHttp cannot be used) | 4–6 |
| SRP-6a (HAP and legacy variants), HKDF, ChaCha framing, Ed25519/X25519, with test vectors (generate them by running pyatv against its fake device on a desktop) | 5–7 |
| Pair-setup, pair-verify, transient, legacy, Digest; credential storage (app-private, optionally Keystore-wrapped AES key) | 4–6 |
| UI: code entry, error states (wrong code, Home-only, password) | 2–3 |
| **Pairing subtotal** | **~15–22 (3–4 weeks)** |

---

## 4. Question 3: screen

### 4.1 True AirPlay mirroring: FairPlay on legacy-AES receivers, the pair-verify key on CoreUtils receivers

**Correction (2026-12-11).** The first version of this section, and finding #6 of the skeptic review, generalised from
UxPlay, whose code only has the FairPlay/legacy-AES key holder. That holds for receivers with the legacy AES key holder
(Apple TV, UxPlay/RPiPlay, AirServer). **CoreUtils receivers without feature bit 14 use the pair-verify DataStream
key instead, and need no FairPlay.** Evidence (read at doubletake commit 3c768321, omarroth/doubletake, LGPL-3.0):

- doubletake `internal/airplay/discovery.go` lines 618-620: FairPlay SAP is used only when bit 14 is set; lines 539-540
  and 610-611: CoreUtils pairing = bits 38, 43, 46, 48. `fairplay.go` lines 28-31: no bit 14 → `/fp-setup` is skipped;
  `cmd/doubletake/main.go` lines 559-571 log "FairPlay SAP unsupported … continuing with pair-verify DataStream setup".
- `compatibility.go` lines 75-94: media security comes from the CoreUtils capability ("Apple's
  apsession_createKeyHolder"); with it, ChaCha20-Poly1305 and no `ekey`/`eiv` at the session root.
- `mirror.go` lines 1488-1508 and 2391-2405: the video key is HKDF-SHA512(pair-verify X25519 secret, salt
  `"DataStream-Salt" + streamConnectionID` in unsigned decimal, info `"DataStream-Output-Encryption-Key"`, 32 bytes).
  Each frame: 128-byte header (size LE at 0 including the 16-byte tag, type at 4, 0x10 at 5 for IDR, NTP time LE at 8),
  AVCC payload sealed with ChaCha20-Poly1305, header as AAD, nonce `00000000 || LE64(n)` from 0 (lines 2263-2330).
  Codec packet in the clear: type 1, 0x16 0x01 at 6-7, width/height floats at 16, 40, 56, payload `avcC` (lines
  2211-2250). Heartbeat: type 2, 0x1E at 6, once a second (lines 2410-2440).
- doubletake issue #70: a TCL 55R617 Roku TV, features `0x38bcf46007f8ad0`, confirmed working ("FairPlay SAP unsupported
  … continuing with pair-verify DataStream setup", "mirror session ready"). The Philips 55OLED760's
  `0x18bcf46007f8ad0` differs only by bit 57.

The Philips mask has bits 7 (screen), 38, 43, 46, 48 and 51, and none of 12, 14, 23, 26, 27. Remaining risks for it:
timing (bit 41 PTP is set; an app cannot bind UDP 319/320, so Allcast asks for NTP: whether the Philips accepts NTP for
mirroring is unknown), the exact SETUP shape and order (Allcast does control-first, then media-first after a 400, 405,
406, 415, 455 or 501, like doubletake), and the TV itself (not tried yet).

What Allcast does (`protocol/airplay/Mirroring.kt`, `MirrorStream.kt`): on a receiver with bit 7, CoreUtils pairing and
neither bit 12 nor 14, the Mirror job opens a screen-mirroring session (pair-verify, then SETUP with
`isScreenMirroringSession`, NTP on our port, `combinedGetInfoWithControlSetup`), the screen audio stream (type 96, its
packets below), the screen stream (type 110, `latencyMs` 100), the data connection, RECORD, then the H.264 pictures as
above, with `/feedback` every 2 s. It counts as sent once the data connection stayed open 3 s after the first picture
(the receiver reports nothing else). A receiver that refuses any of it is remembered for the app run and the core goes
on with DLNA; with no other protocol, the HLS stream of §4.2 follows. Each step goes to the technical journal.

The screen's sound (`protocol/airplay/MirrorAudio.kt`, after the first picture), checked against three sources:
doubletake at 3c768321 (`internal/airplay/audio.go`: `buildAudioPacketWithClearPrefixLocked`, `sendSyncPacketAt`,
`handleAudioControlPacket`, `play`; `latency.go`), shairport-sync master (`rtp.c` `decipher_player_put_packet` and
the 0xD4 sync reader) and UxPlay 248d3c2 (`lib/raop_rtp.c`, `lib/raop_handlers.h`).

| Point | What Allcast does | Status |
|---|---|---|
| Codec, SETUP | ALAC: `ct` 2, `spf` 352, `sr` 44100, `audioFormat` 0x40000 (16-bit stereo), `latencyMin` 0, `latencyMax` 7497, `shk` 32 random bytes. The Philips answered this SETUP 200. Apple's own senders use AAC-ELD (`ct` 8, `spf` 480, 0x1000000) for screen audio; doubletake picks ALAC when the receiver's `supportedFormats.screenStream` has it | VERIFIED (doubletake, UxPlay); the Philips' mask not read |
| Frames | Uncompressed ALAC (the decoder's « escape » element): any ALAC decoder reads it; ffmpeg decodes ours to the same PCM (test). doubletake sent only these from April to September 2026, then compressed ALAC with verbatim frames for noise; 1416 bytes for 352 samples | VERIFIED |
| RTP | 0x80, payload type 0x60 with no marker, sequence from 1, timestamp from 352 at 44 100 Hz (+352 a packet), SSRC 0 | VERIFIED (doubletake; UxPlay comments: SSRC 0) |
| Encryption | ChaCha20-Poly1305 with `shk`; AAD = RTP bytes 4-11 (timestamp, SSRC); ciphertext, 16-byte tag, then the 8-byte nonce (little-endian counter from 0), which the receiver pads with 4 zero bytes in front (RFC 8439) | VERIFIED (doubletake sends it; shairport-sync decrypts exactly so) |
| Ports | Data from a socket of its own to the answer's `dataPort`; sync from the port named in the SETUP (`controlPort`, or `streamConnectionTypeRTCP` with feature 59) to the answer's `controlPort` | VERIFIED (doubletake `plistStreamPorts`) |
| Sync | 20 bytes, 0x90 for the first (and after a timeline restart) else 0x80, 0xD4, flags 0x0004, `rtp - 7497`, NTP time (with the 1900 epoch, the clock our timing port answers with) at which sample `rtp` was captured, `rtp`; once a second | VERIFIED (doubletake mirror mode; UxPlay reads flags 4 and `next_rtp = sync_rtp + 7497` from iOS) |
| Lip-sync | The pictures play 100 ms after capture, the sound 170 ms after (doubletake's Wi-Fi profile, as Apple's): the sound 70 ms behind the picture unless the receiver evens them out | LIKELY; to check on the TV |
| Resends | Receiver asks with 0x80 0xD5 (request number, first sequence number, count); answered 0x80 0xD6 + the original packet, or 8 bytes when it is gone (512 kept) | VERIFIED (doubletake; UxPlay reads 0xD6) |
| Redundancy | Each packet sent once although the SETUP says `redundantAudio` 2 (doubletake sends each one 3 times since 2026-09-09, and sent once on CoreUtils receivers before) | LIKELY |

The earlier analysis, still right for legacy-AES receivers:

- In AirPlay 1, mirroring connects to port 7100: `POST /stream` with a bplist containing `param1` = "AES key, encrypted with FairPlay" (72 bytes) and `param2` = IV (VERIFIED, openairplay `screen_mirroring/http_requests.md`).
- In AirPlay 2, the mirroring SETUP carries `ekey` (72 bytes) and `eiv` (16). The receiver calls `fairplay_decrypt(...)` after the `/fp-setup` handshake, and with pairing it hashes the result with the ECDH secret (VERIFIED, UxPlay `lib/raop_handlers.h` lines ~756–905).
- A sender therefore needs a working **FairPlay SAP client** (the `/fp-setup` phases plus key wrapping). Open-source projects implement only the *receiver* side, via the reverse-engineered "playfair" library. UxPlay: "This project makes use of a third-party GPL library for handling FairPlay. The legal status of that library is unclear." (VERIFIED, UxPlay README). I found no open-source sender-side FairPlay (LIKELY; searches returned only receivers).
- A closed-source commercial sender exists: AirParrot 3 (Windows/macOS to Apple TV, https://www.airsquirrels.com/airparrot/features/win). How it handles FairPlay, and whether it is licensed, is UNKNOWN.
- Apple has no sender licensing path for Android. Using Apple marks is restricted to referential "compatible with" use with no implied endorsement (VERIFIED, https://www.apple.com/legal/intellectual-property/guidelinesfor3rdparties.html). Re-implementing FairPlay would mean reverse engineering Apple's DRM. Copyright and anti-circumvention risk is LIKELY, and it conflicts with the "without Apple DRM" constraint.
- Narrow exception: some cheap AirPlay-1 dongles (MiraScreen E5S/K6/G5 Plus) accept *unencrypted* AirPlay-1 mirroring. A proof of concept claims "~10–50 msec delay" (rabits/wlroots-airplay-screen-mirror README, https://github.com/rabits/wlroots-airplay-screen-mirror). Status LIKELY. This is a niche; only consider it after a device-verified whitelist.

**Verdict: true mirroring to Apple TVs (bit 14) is NOT feasible for Allcast. To CoreUtils TVs without bit 14 it is
(see the correction above), and Allcast does it.**

### 4.2 Alternative: live HLS from the phone, started through the play queue

The pipeline:
1. MediaProjection, then a VirtualDisplay into a MediaCodec H.264 encoder (High or Main, ≤ Level 4.1, `KEY_I_FRAME_INTERVAL` = segment duration so every segment starts with an IDR).
2. AudioPlaybackCapture into an AAC-LC encoder (48 kHz stereo, 128 kbit/s).
3. A segmenter that writes **MPEG-TS** (simplest, universal) or fMP4 (needs `EXT-X-MAP`).
4. A sliding-window media playlist served by the local HTTP server.
5. `insertPlayQueueItem` with `mediaType: "streaming"` and `timeToPausePlayback`/`timeToPauseBuffering` set to invalid. For a live stream, macOS sends `Start-Date`.

**Does it play?**
- Apple TV tvOS 26/27: HLS live started (remote and local). LIKELY.
- LG: HLS works with `streaming`. LIKELY. Note the observation "a live playlist sent with 'mediaType': 'file' stays in loading and never starts".
- Samsung, Sony, Roku, Vizio: UNKNOWN.
- tvOS 17 via `/play`: HLS was historically supported (feature bit 4). LIKELY.

**Playlist parameters (HLS rules):**
- `#EXT-X-TARGETDURATION:1` or `2`. Each segment must be ≤ target + 0.5 s (authoring 7.7).
- A window of **≥ 6 segments** (authoring 8.11: "You MUST provide at least six segments in a live (linear) playlist"). Keep removed segments available for a while (RFC 8216 §6.2.2).
- `EXT-X-PROGRAM-DATE-TIME` in every live playlist (authoring 8.4).
- `EXT-X-INDEPENDENT-SEGMENTS`.
- `EXT-X-DISCONTINUITY` (with `EXT-X-DISCONTINUITY-SEQUENCE`) on encoder restart or rotation change (8.13, 8.17).
- Publish a new playlist no earlier than T/2 and no later than 1.5·T (RFC 8216 §6.2.1).
- Apple's 6 s target "SHOULD" is a recommendation for App Store distribution, not a player limit.

**Latency estimate.** Status: LIKELY, derived from spec rules; not measured.
- RFC 8216 §6.3.3: "the client SHOULD NOT choose a segment that starts less than three target durations from the end of the Playlist file". In rfc8216bis-22, `HOLD-BACK` defaults to 3× target duration, and `EXT-X-START` "SHOULD NOT be within three Target Durations of the end".
- Glass-to-glass ≈ capture/encode (~0.1–0.3 s) + segment completion (≈ T) + hold-back (≈ 3T) + fetch/decoder start (~0.3–1 s).

| Target duration T | Expected delay | Notes |
|---|---|---|
| 1 s | **~4.5–6 s** | Many small requests. Some TV players may rebuffer. |
| 2 s | **~8–10 s** | Safer default for third-party TVs. |
| 6 s (Apple default) | ~25 s | Unusable for "screen". |

- **Low-Latency HLS is impractical here.** The LL-HLS server profile requires "HTTP-delivered Playlists and Segments are served via HTTP/2 or HTTP/3" (rfc8216bis-22 Appendix B), plus blocking reload, preload hints and rendition reports. Apple clients would need HTTP/2 over TLS with a trusted certificate for a LAN IP; that LL-HLS needs TLS here is LIKELY. Whether AVPlayer applies LL-HLS when the stream is started over AirPlay is UNKNOWN.
- **Limits:**
  - Several seconds of delay means no games or touch interaction. Label the feature "Live screen (≈5 s delay)", never "mirroring".
  - Latency may grow after stalls, because players do not usually re-seek to the live edge. Offer a "resync" button that re-queues with a fresh `Start-Date`. The effect of `Start-Date` is UNKNOWN and must be tested.
  - DRM-protected apps (FLAG_SECURE) render black in MediaProjection. That is expected and must be shown honestly.
  - Audio capture only covers apps that allow AudioPlaybackCapture.
  - Encoding while serving costs battery and heat.
  - Rotation changes need a discontinuity or a new stream.
- Effort: segmenter + playlist + server ≈ 8–15 person-days, plus device tuning.

---

## 5. Question 4: music to AirPlay speakers

### 5.1 Options

| Option | Receivers | Complexity | Status |
|---|---|---|---|
| A. Play-queue URL (`insertPlayQueueItem`, `mediaType: "file"`) pointing at the audio file or an AAC/ALAC/MP3 stream on the phone | Apple TV, AirPlay 2 TVs (video v2) | Low: reuses §2.3 | LIKELY for Apple TV (AVPlayer plays audio URLs); UNKNOWN for LG/Samsung audio-only items; NOT for HomePod or speakers (no bit 0/49) |
| B. RAOP / AirPlay 1 audio: RTSP `OPTIONS`, `ANNOUNCE` (SDP), `SETUP`, `RECORD`, `SET_PARAMETER`, `FLUSH`, `TEARDOWN` | AirPort Express, Apple TV, older AVRs, shairport-sync classic, many speakers still offering RAOP | Medium | VERIFIED (pyatv verified on Apple TV 3, Apple TV 4K 14.5, HomePod mini 14.5, AirPort Express 7.8.1, Yamaha RX-V773, shairport-sync 4.2) |
| C. AirPlay 2 realtime audio (stream type 96 / 0x60) | HomePod, Sonos, most AirPlay-2-only speakers | Medium-high | VERIFIED working in pyatv (PCM) and OwnTone (ALAC) |
| D. AirPlay 2 buffered audio (type 103 / 0x67, AAC/ALAC over TCP, PTP) | Apple receivers, shairport-sync | High | UNKNOWN for third-party senders: OwnTone defines 0x67 but sends 0x60 |

### 5.2 Protocol details

**RAOP v1** (pyatv protocols.md, `support/rtsp.py`, `raop/stream_client.py`; VERIFIED):
- `ANNOUNCE`: SDP with `m=audio 0 RTP/AVP 96` and either `a=rtpmap:96 L16/44100/2` (pyatv sends raw PCM) or `a=rtpmap:96 AppleLossless` + `a=fmtp:96 352 0 16 40 10 14 2 255 0 0 44100`.
- Encryption:
  - pyatv streams **unencrypted**. It supports only `et=0` and `et=4` (MFiSAP).
  - For `et=4` it sends `POST /auth-setup` with `0x01` + a static Curve25519 public key and ignores the 1076-byte response (VERIFIED).
  - RSA (`et=1`, `rsaaeskey`/`aesiv` with the public AirPort key) is only needed for old receivers that require it.
- `SETUP` transport: `RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=…;timing_port=…`.
- RTP:
  - audio packets: payload type 0x60, 0xE0 on the first packet, 352 frames per packet
  - sync: 0xD4 on the control port, about once per second
  - timing: request 0x52, answered with 0x53|0x80 (NTP-style timestamps)
  - retransmit request: 0x55
- `RECORD` with `RTP-Info: seq=…;rtptime=…`. The response includes `Audio-Latency`.
- Volume: `SET_PARAMETER` with `volume: -30..0` (−144 = mute).

**AirPlay 2 realtime:**
- pairing and verify (usually transient)
- `SETUP` session with `timingProtocol: "NTP"` and `timingPort`
- event channel, `RECORD`, and `/feedback` every 2 s
- `SETUP` streams: `[{type: 0x60, ct: 1 (PCM) or 2 (ALAC), audioFormat: 0x800 (PCM/44100/16/2) or 0x40000 (ALAC/44100/16/2), spf: 352, sr: 44100, shk: <32 B key>, controlPort, latencyMin: 11025, latencyMax: 88200, isMedia: true}]`
- The response contains `dataPort` and `controlPort`. RTP payloads are ChaCha20-Poly1305 encrypted (§3.6).

Sources: pyatv `airplayv2.setup_audio_stream` and OwnTone `airplay.c` (VERIFIED).

**Codec:** PCM avoids an ALAC encoder at about 1.4 Mbit/s. That is fine on a LAN, but marginal on poor Wi-Fi with multiple speakers. OwnTone uses ALAC.

### 5.3 Timing: NTP vs PTP is the Android-specific blocker

- OwnTone uses **PTP when the receiver announces bit 41**, otherwise NTP. Its PTP daemon "binds privileged ports 319 and 320" (VERIFIED, `src/ptpd.h`).
- OwnTone 29.1 changelog: "fix: Samsung and Sonos Era speakers via support for Airplay 2 PTP timing" and "fix: shairport-sync Airplay 2 mode via support for PTP timing". These devices therefore **need PTP** (VERIFIED by implementer changelog).
- Shairport-sync AirPlay 2 uses NQPTP, which needs exclusive ports 319/320 (VERIFIED, https://github.com/mikebrady/shairport-sync/blob/master/AIRPLAY2.md and https://github.com/mikebrady/nqptp).
- pyatv always uses NTP and still works with HomePod and Sonos (older models). VERIFIED for the devices it lists.
- Android has historically blocked app binds below 1024. Per heise (2026-06-02, https://heise.de/-11314477) and Android Authority, Google is opening **UDP 319/320 (PTP)** and 443 to apps on Android 13+ with kernel ≥ 5.15, via the May 2026 Play System Update, and in Android 17. They cite issuetracker.google.com/issues/218578943 (comments #15 and #17), which I could not open. Status: LIKELY. **Test on target devices before promising PTP-only speakers.**
- Latency: irrelevant for music. Receivers buffer about 0.25–2 s (`latencyMin`/`latencyMax` 11025/88200 samples). For video A/V sync it would matter, but we do not mix these paths.

### 5.4 Recommendation

1. **v1: music through the play queue to video-capable receivers only.** That means Apple TV, and LG/Samsung once tested. Use one queue item per track, with prefetch of the next item via another `insertPlayQueueItem`. The gapless and `actionAtItemEnd` semantics are UNKNOWN and need testing.
2. **v2, if speakers matter to users: implement AirPlay 2 realtime audio** with transient pairing, NTP, and PCM (later ALAC), **plus RAOP v1** for legacy speakers. Port pyatv/OwnTone logic and budget **15–25 person-days** plus a hardware lab. Add PTP only if the 319/320 bind works on devices; otherwise mark PTP-only speakers "not supported" in the UI.
3. Do **not** implement buffered audio (type 103) or multi-room sync in v1.

---

## 6. Question 5: summary table

Legend: ✅ feasible, ⚠️ feasible with caveats, ❌ not feasible, ❓ unknown. The status label follows. Latency is the time from user action to TV, or glass-to-glass for the screen.

| Receiver | Photo | Video file (MP4) | Music | Live screen via HLS | True mirroring (corrected 2026-12-11: ✅ LIKELY on CoreUtils TVs without bit 14, §4.1) |
|---|---|---|---|---|---|
| **Apple TV, tvOS 17** | ❓ `/photo` not advertised; ⚠️ photo-as-video LIKELY | ✅ `/play` (Protocol B) VERIFIED-in-code / LIKELY; queue also LIKELY. Start ~1–3 s | ✅ queue URL LIKELY; RAOP/AP2 audio VERIFIED (tvOS 14.5 tested) | ✅ LIKELY, ~5–6 s (T=1) / ~8–10 s (T=2) | ❌ FairPlay (VERIFIED) |
| **Apple TV, tvOS 18** | as above | ⚠️ `/play` reported broken (#2512); queue LIKELY | as above (LIKELY) | ✅ LIKELY, same latency | ❌ |
| **Apple TV, tvOS 26/27** | as above | ⚠️ queue only (Protocol C) LIKELY; watch the ~30 s close issue on 27.2 | ✅ queue URL LIKELY; AP2 audio LIKELY (OwnTone fixed HomePod OS 27 on 2026-11-22) | ✅ LIKELY (HLS live started on 26.5 and 27.2.1) | ❌ |
| **Apple TV 3 / AirPlay-1 receivers** | ✅ `PUT /photo` VERIFIED (spec, bit 1) | ✅ `/play` VERIFIED | ✅ RAOP VERIFIED | ⚠️ `/play` with HLS LIKELY (bit 4); ~5–10 s | ❌ on Apple TV 3 (FairPlay); ⚠️ unencrypted on some cheap dongles LIKELY |
| **LG webOS AirPlay 2 TVs (2019+)** | ❌ no Photo bit (VERIFIED); ⚠️ photo-as-video UNKNOWN | ✅ queue LIKELY (2 models); `/play` ❌ 404 VERIFIED | ❓ queue audio-only item UNKNOWN; AP2 audio UNKNOWN (bit 41 PTP) | ✅ LIKELY (HLS with `streaming`); latency UNKNOWN, ≥ ~5 s | ❌ (Apple SDK + FairPlay, LIKELY) |
| **Samsung AirPlay 2 TVs (2018+)** | ❓ | ⚠️ queue LIKELY (Frame 2025, one report) | ❓ | ❓ (probably like LG) | ❌ |
| **Sony / TCL / Hisense Google TV with AirPlay 2** | ❓ | ⚠️ queue LIKELY (TCL: no `/play`); Sony UNKNOWN | ❓ | ❓ | ❌ |
| **Vizio, Roku AirPlay 2** | ❓ | ❓ | ❓ | ❓ | ❌ |
| **HomePod / AirPlay 2 speakers (Sonos, etc.)** | n/a | n/a | ✅ AP2 realtime + transient VERIFIED (pyatv, OwnTone); PTP-only models need UDP 319/320 (LIKELY possible on 2026 Android, test). Buffer 0.25–2 s | n/a | n/a |
| **AirPlay-1-only speakers (AirPort Express, older AVRs)** | n/a | n/a | ✅ RAOP VERIFIED | n/a | n/a |
| **UxPlay / RPiPlay (software)** | ❌ | ❌ (UxPlay HLS "currently only supports streaming of YouTube videos", VERIFIED) | ❓ | ❌ | ❌ (FairPlay) |
| **shairport-sync** | n/a | n/a | ✅ classic RAOP VERIFIED (pyatv: v4.2); AirPlay 2 mode needs PTP | n/a | n/a |

---

## 7. Implementation plan, effort and test matrix

| Module | Person-days |
|---|---|
| mDNS (`_airplay._tcp`, `_raop._tcp`), TXT/feature/flag parsing, device model | 3–4 |
| Pairing and crypto (§3.9) | 15–22 |
| RTSP session (SETUP, RECORD, feedback, NTP timing responder, encrypted event channel with 200 replies) | 6–8 |
| Play queue (Protocol C) + `/play` fallbacks (A, B) + state machine and UI states | 6–10 |
| HTTP media server (Range/206, MIME, tokens) | 2–4 (shared with Cast/DLNA) |
| HLS live packager (TS/fMP4, playlist window, discontinuities, resync) | 8–15 |
| Photo-as-video encoder | 2–3 |
| RAOP v1 + AirPlay 2 realtime audio (optional v2) | 15–25 |
| Hardware testing and fixes | 10–15 per release cycle |
| **Total for video + live screen + pairing** | **~45–70 person-days** |
| **Plus speakers** | **+15–25** |

Hardware lab needed:
- Apple TV 4K on tvOS 26.x and 27.x (one each)
- LG webOS 2022+
- Samsung 2023+ TV
- one Google TV with AirPlay (Sony or TCL)
- HomePod mini
- one Sonos (older plus Era)
- optionally a Roku or Vizio, and an AirPort Express or shairport-sync box

Dev tooling: pyatv's fake device and `atvproxy` on a desktop, to generate crypto test vectors and capture traffic.

---

## 8. Risks

- **Undocumented, moving protocol.** Apple has broken third-party senders on tvOS 18, tvOS 26 and HomePod OS 27. The best working flow (Protocol C) lives in **unmerged** pyatv PRs from 2026. Any tvOS update can break Allcast, and the no-tracking policy rules out remote kill-switches, so fixes ship only as app updates.
- **Vendor variance.** Samsung, Sony, Vizio and Roku are almost untested by the open-source community.
- **Apple TV "Only People Sharing This Home"** cannot be supported. The UI must explain this.
- **Possible ~30 s stream close on tvOS 27.2** in one implementation. Needs a keep-alive or event handling investigation.
- **HLS live latency of 5–10 s.** The feature must be labelled honestly. The no-fake-features rule forbids calling it mirroring.
- **Android 17 `ACCESS_LOCAL_NETWORK`.** It is required for every byte of AirPlay traffic, including the TV's inbound media fetches.
- **PTP on Android** (UDP 319/320) is newly and only partially available. Some speaker families may stay unsupported.
- **Legal and trademark:**
  - no FairPlay re-implementation
  - "AirPlay" only in referential "works with" form, no Apple logos, not in the app name
  - pairing credentials stored locally only
- **Privacy.** The local HTTP server exposes media on the LAN. Use per-session random tokens, Wi-Fi interface binding, and stop the server when casting ends.

---

## 9. Sources (primary first)

- pyatv documentation:
  - protocols: https://pyatv.dev/documentation/protocols/
  - supported features: https://pyatv.dev/documentation/supported_features/
- pyatv source (github.com/postlund/pyatv @ b277a4c, 0.18.0):
  - `pyatv/protocols/airplay/{player.py,utils.py,auth/legacy.py,auth/hap.py,auth/hap_transient.py,auth/__init__.py,srp.py}`
  - `pyatv/auth/{hap_srp.py,hap_session.py,hap_tlv8.py}`
  - `pyatv/protocols/raop/protocols/{airplayv1.py,airplayv2.py}`
  - `pyatv/support/rtsp.py`
  - CHANGES.md
- pyatv PRs:
  - #2941 (video v2 play queue, LG): https://github.com/postlund/pyatv/pull/2941
  - #2846 (tvOS 26/27): https://github.com/postlund/pyatv/pull/2846
  - #2942 (feature parsing, LG string)
- pyatv issues:
  - https://github.com/postlund/pyatv/issues/2906
  - https://github.com/postlund/pyatv/issues/2821
  - https://github.com/postlund/pyatv/issues/2512
  - https://github.com/postlund/pyatv/issues/2393
  - https://github.com/postlund/pyatv/issues/1518
- openairplay spec: https://openairplay.github.io/airplay-spec/ (repo github.com/openairplay/airplay-spec: `video/`, `photos/`, `screen_mirroring/`, `features.md`, `pairing/hkp.md`)
- OwnTone (github.com/owntone/owntone-server @ 29.4): `src/outputs/airplay.c`, `src/pair_ap/pair_homekit.c`, `src/ptpd.h`, ChangeLog
- UxPlay (github.com/FDH2/UxPlay): README.md, `lib/raop_handlers.h`
- Shairport Sync AirPlay 2: https://github.com/mikebrady/shairport-sync/blob/master/AIRPLAY2.md
- NQPTP: https://github.com/mikebrady/nqptp
- dart_cast docs: https://pub.dev/documentation/dart_cast/latest/
- rabits POC: https://github.com/rabits/wlroots-airplay-screen-mirror
- Apple support and docs:
  - Apple TV AirPlay settings (tvOS 26): https://support.apple.com/en-ca/guide/tv/atvb0342111f/26/tvos/
  - AirPlay password / onscreen code: https://support.apple.com/102324
  - Apple Platform Deployment, AirPlay: https://support.apple.com/guide/deployment/dep9151c4ace/web
  - HLS authoring spec: https://developer.apple.com/documentation/http-live-streaming/hls-authoring-specification-for-apple-devices
  - Apple trademark guidelines: https://www.apple.com/legal/intellectual-property/guidelinesfor3rdparties.html
- HLS standards:
  - RFC 8216: https://www.rfc-editor.org/rfc/rfc8216.html
  - draft-pantos-hls-rfc8216bis-22: https://datatracker.ietf.org/doc/html/draft-pantos-hls-rfc8216bis
- Android:
  - local network permission: https://developer.android.com/privacy/local-network-permission
  - cryptography: https://developer.android.com/privacy-and-security/cryptography
- BouncyCastle `SRP6Util` / `SRP6StandardGroups`: https://github.com/bcgit/bc-java (core/src/main/java/org/bouncycastle/crypto/agreement/srp/)
- Secondary:
  - heise, Android opens well-known ports (2026-06-02): https://heise.de/-11314477
  - Samsung AirPlay settings: https://www.samsung.com/latin_en/support/tv-audio-video/how-to-connect-mobile-device-and-tv-with-airplay/ and https://www.samsung.com/uk/support/tv-audio-video/streaming-through-airplay
  - AirParrot: https://www.airsquirrels.com/airparrot/features/win

---

## Skeptic review

Reviewer pass on 2026-12-11. I tried to refute the 14 claims that most affect architecture or feasibility. Sources I re-read myself:
- pyatv: a git clone at `b277a4c` (0.18.0, 2026-06-19), plus PR heads `pr2846` (`8848ad3`), `pr2941` (`90c0f9d`) and `pr2942` (`41bb1ee`).
- pyatv GitHub pages: PR #2846, PR #2941 and issues #1518, #2393, #2512, #2821, #2906.
- AOSP `platform/packages/modules/Connectivity`, branches `android17-release` (`347fbd3`) and `android17-qpr2-release`.
- OwnTone master (git clone) and its ChangeLog.
- The UxPlay clone the researcher used (`248d3c2`).
- BouncyCastle `main` on GitHub.
- Apple pages: the HLS authoring spec, Platform Deployment, the Apple TV user guide for tvOS 26, and support article 102324.
- `draft-pantos-hls-rfc8216bis-22` (txt).
- developer.android.com: the local-network-permission and cryptography pages.

Verdict key: **confirmed** (a primary source agrees), **refuted** (a primary source contradicts), **uncertain** (no primary evidence either way).

### S.1 Verdicts

| # | Claim in the report | Verdict | Evidence and correction |
|---|---|---|---|
| 1 | Android 17 (API 37): `ACCESS_LOCAL_NETWORK` is a runtime permission in the NEARBY_DEVICES group and covers mDNS/NSD, outgoing TCP, **incoming** TCP and UDP. Whether the NSD picker path also allows *inbound* connections is UNKNOWN. | **confirmed**, and the UNKNOWN can now be answered: **LIKELY allowed**. | developer.android.com/privacy/local-network-permission has the table quoted in the report. The page also says "Connections to IP addresses obtained this way [FLAG_SHOW_PICKER] don't require the ACCESS_LOCAL_NETWORK permission".<br><br>**AOSP source** (android17-release): `NsdService.maybeAllowLocalNetAccess()` calls `ConnectivityManager.allowLocalNetAccess(uid, ifIndex, info.getHostAddresses())` (`service-t/src/com/android/server/NsdService.java` ~L4629). That fills `local_net_uid_host_allowlist_map`, which is keyed by **uid + ifindex + remote IP only**, with no port and no direction. `bpf/progs/netd.c` `should_block_local_network_packets()` uses `daddr` on egress and `saddr` on ingress. So inbound packets from the picked TV's IP should pass. This is VERIFIED at the eBPF level but untested on a device.<br><br>Caveats, all from the same source:<br>- The allowlist exists only with `isAtLeastB()` (Android 16+) and the `mEnablePicker` flag.<br>- Multicast is not covered, so neither our own mDNS nor PTP multicast works on the picker path.<br>- It is per address, so if the TV fetches from a different address (IPv6 vs IPv4) the fetch is blocked.<br><br>Also missed by the report: if the user already granted another NEARBY_DEVICES permission, for example `NEARBY_WIFI_DEVICES`, which Allcast needs for Wi-Fi Direct/Miracast, there is no second prompt (same page, "Pre-granted scenario"). Blocked TCP shows up as a **timeout**, not as an error, so the UI must check the permission first. **Architecture conclusion holds:** a multi-protocol device list needs `ACCESS_LOCAL_NETWORK`. |
| 2 | Android apps gained UDP 319/320 (PTP) binds in 2026 (LIKELY, from heise). | **confirmed, upgraded to VERIFIED**, with limits. | AOSP `android17-release` `bpf/progs/netd.c`: `is_unpriv_udp_port()` allows UDP 319, 320 and 443. `inet_bind()` returns `BPF_ALLOW_IGNORING_CAP_NET_BIND` **only if the kernel is ≥ 5.15**. The program is declared `DEFINE_NETD_T_BPF_PROG_KVER(bind4/bind6, …, 5_15)`, i.e. Android 13+ through the Connectivity mainline module. heise (2026-06-02) says the same.<br><br>**Correction:** this is not available on minSdk 31/32 devices (Android 12/12L) or on any kernel below 5.15. Detect it at runtime by trying to bind 319 and 320. Separately, PTP still needs `ACCESS_LOCAL_NETWORK`, because the multicast `224.0.1.129` is not covered by the picker allowlist. |
| 3 | AirPlay 1 `/play` (Protocol B) is broken on tvOS 18, 26 and 27. | **confirmed** (as consistent user reports, which is all that exists). | #2512 (2024-10-01, tvOS 18.0): `GET /playback-info` gives 500. It was closed by the reporter as a duplicate of #2403, not fixed. #2821 (2026-02-05, tvOS 26.2): 500, still open.<br><br>#2906 (2026-08-16, tvOS 26.6): `/play` 200, `/playback-info` 500, "only a GET /favicon.ico" reached the server. Comment of 2026-10-22, tvOS 27.0: 403.<br><br>The maintainer has commented on none of them. |
| 4 | Protocol C (play queue via a type-130 remote-control stream and `POST /command`) works on tvOS 26.5/27.x and on LG, HLS live included. | **confirmed as reported tests**, with four corrections. | The PR #2941 doc text and the `_queue_item()` code match the report verbatim. PR #2846 comments (jstuart0 2026-10-22, dylansallred 10-25, vanities 10-29, rickducott 11-15, nogitaldistalgico 11-17) match the table.<br><br>**Corrections:**<br>(a) **"`stop`" does not stop on tvOS. "`stop` only pauses"** (jstuart0, tvOS 27.0). To stop, close the connection. Fix §2.3 step 7.<br>(b) **Neither PR has a maintainer review.** #2941 shows "No reviews". A downstream user (thezigpc, 2026-11-22) says #2846 "fails 55 of pyatv's own tests that 0.18.0 passes". Treat the PRs as protocol notes, not reference code.<br>(c) **Gating:** #2941 picks the queue only when `SupportsAirPlayVideoV2 (bit 49) AND NOT SupportsAirPlayVideoV1 (bit 0)` (`_video_v2_only()`). Apple TV advertises bit 0, so that PR still sends Apple TVs down the broken `/play` path. The report also omits **bit 33 `SupportsAirPlayVideoPlayQueue`** (pyatv `utils.py`). Decoded, it is **set** on both the Apple TV 4K (tvOS 14.7) and the LG strings and **clear** on the HomePod. Allcast should use the queue for every receiver with bit 33 or 49, and keep `/play` only as a fallback for receivers without them, or for tvOS ≤ 17 once tested.<br>(d) The "tvOS 18: queue LIKELY" cell in §6 has **no test report**. It should read UNKNOWN. |
| 5 | LG webOS answers 404 to `/play` and needs PIN pairing. | **confirmed** | #1518 log: "HTTP/1.1 404 Not Found" (Server AirTunes/377.25.06, LG UM7300PUA, 2021). #2393 shows "Pairing: Mandatory". The 501 errors seen there come from the later `PUT /setProperty`. The PR #2941 description says the LG "does not accept transient pairing". |
| 6 | True AirPlay mirroring needs FairPlay (`ekey` of 72 bytes, `/fp-setup`); there is no open-source sender. | **confirmed for legacy-AES receivers; wrong in general (corrected 2026-12-11)** | UxPlay `lib/raop_handlers.h`: `#define EKEY_SIZE 72`, then `fairplay_decrypt(conn->fairplay, eaeskey, aeskey)`, then a SHA hash with the ECDH secret. The README says "The legal status of that library is unclear". Searches found only receivers, plus the rabits PoC, which is AirPlay 1 only, unencrypted, MiraScreen only, and lists AirPlay 2 "w/o fp-setup" as TODO.<br><br>**Nuance:** sender-side FairPlay has been built commercially. Besides AirParrot, UxPlay's code names the Windows sender **AirMyPC** as an "old protocol" client. Whether these are licensed is unknown. That does not change the verdict for Allcast: no legal or open path exists.<br><br>**Correction:** FairPlay is needed for legacy-AES receivers (feature bit 14: Apple TV, UxPlay/RPiPlay, AirServer). CoreUtils receivers without bit 14 use the pair-verify DataStream key (ChaCha20-Poly1305), with no `/fp-setup` and no `ekey`: doubletake does it, confirmed on a TCL Roku TV (issue #70). UxPlay only shows the legacy key holder. See §4.1. |
| 7 | tvOS 18+ receivers no longer advertise `deviceid`. | **confirmed** | Apple Platform Deployment, verbatim: "For an Apple TV with tvOS 18 or later, AirPlay receivers no longer advertise their device ID (MAC address)."<br><br>Consequences:<br>- PR #2941 builds `channelID` from TXT `deviceid`, so it would be `"-RCS-2"` on tvOS 18+.<br>- PR #2846 hard-codes `'36:CB:3F:E1:93:B0-RCS-1'` and still works on tvOS 27. So `channelID` is probably not validated (LIKELY, as the report says). |
| 8 | "Only People Sharing This Home" (`acl=1`) is impossible to support (VERIFIED, pyatv). | **confirmed on outcome**; the TXT mapping should be **LIKELY**, not VERIFIED. | Apple TV User Guide (tvOS 26): "Only people you've added to your home in the Home app can stream content". That needs an Apple Account and Home membership, so it is impossible for Allcast. Mapping it to `acl=1` is pyatv's inference; the code comment reads "only devices belonging to the same home (not supported by pyatv)". Apple 102324 confirms the first-time onscreen code. |
| 9 | Receivers treat the sender identity fields (`User-Agent`, `model`, `osName`, `osVersion`, `sourceVersion`) as opaque. This is implied by §2.2 and §8; the report only mentions OwnTone's HomePod OS 27 fix. | **refuted (as an implicit assumption)**. This is a new architecture risk. | OwnTone commit `34603ba` (2026-09-22, released in 29.4 on 2026-11-22): "Fix AirPlay to HomePod OS 27 not working. Sets user agent to a value the device will accept, since Apple seems to have introduced validation." Default `user_agent = "AirPlay/999.0.0"`.<br><br>pyatv master sends `User-Agent: AirPlay/550.10`, and PR #2846 changed it to `AirPlay/870.14.1`. **Every working pyatv SETUP declares `model: "iPhone14,3"`, `osName: "iPhone OS"`, `osVersion: "16.5"`.**<br><br>So Allcast may have to present an Apple-like sender identity to be accepted. That is a product and honesty decision (the no-fake rule) and a legal question. Apple can also raise the bar with a version check in any update. Add this to §8 Risks. |
| 10 | Samsung and Sonos Era speakers and shairport-sync in AirPlay 2 mode need PTP. OwnTone binds 319/320. | **confirmed** | OwnTone ChangeLog 29.1 (2026-04-15), verbatim: "fix: Samsung and Sonos Era speakers via support for Airplay 2 PTP timing" and "fix: shairport-sync Airplay 2 mode via support for PTP timing". `src/ptpd.h`: "binds priviliged ports 319 and 320". `airplay.c` feature table: `{ 41, "SupportsPTP" }`. |
| 11 | BouncyCastle's SRP6 `calculateM1` and `calculateKey` are not HAP's; the 3072-bit group exists. HAP uses SRP-6a 3072 / SHA-512 / I = "Pair-Setup", transient PIN 3939, `X-Apple-HKP` 3 or 4. | **confirmed** | bc-java `main` `SRP6Util.calculateM1()` uses `hashPaddedTriplet(A,B,S)`, and `calculateKey()` hashes padded S. `SRP6StandardGroups.rfc5054_3072` exists. `calculateX` = H(s‖H(I:P)), which *is* reusable.<br><br>pyatv `auth/hap_srp.py`: `"Pair-Setup"`, `PRIME_3072`, `hashlib.sha512`. `hap_transient.py`: `TRANSIENT_PIN = 3939`, `X-Apple-HKP: 4`. `hap.py`: `X-Apple-HKP: 3`. `extract_credentials` picks transient on bit 43 or 48. |
| 12 | HLS rules: at least 6 segments in a live playlist (8.11), a segment may exceed the target by ≤ 0.5 s (7.7), PDT in every live playlist (8.4), no redirects (8.18), the MIME types listed, and LL-HLS requires HTTP/2 or HTTP/3. | **confirmed**, with one correction and one missed risk. | Apple authoring spec, verbatim: 8.11, 7.7, 8.4, 8.18 and the 10.4 table. rfc8216bis-22 (1 May 2026) Appendix B: "HTTP-delivered Playlists and Segments are served via HTTP/2 [RFC9113] or HTTP/3"; absent HOLD-BACK "implies a value of three times the Target Duration".<br><br>**Correction:** `video/iso.segment` is not in Apple's table, which lists only `video/mp4` and `audio/mp4` for fMP4. Use `video/mp4`.<br><br>**Missed risk:** spec 11.2/11.3 say playlists and segments "SHOULD be delivered using TLS", and add "**Note: In a future release, Apple may require delivery over TLS.**" A phone cannot get a publicly trusted certificate for a LAN IP. If Apple enforces this for AirPlay-queued URLs, every phone-served path breaks: local MP4, photo-as-video, live screen and music. Add this to §8. |
| 13 | Live screen latency is about 4.5–6 s with 1 s segments and about 8–10 s with 2 s segments. | **uncertain** | The 3-target-duration hold-back is spec-confirmed (row 12). No one has measured it on an AirPlay receiver. AVPlayer's buffering policy when started via `insertPlayQueueItem`, and LG's Apple-SDK player behaviour, are unknown. Keep it labelled "estimate" until measured on hardware. |
| 14 | Version anchors: pyatv 0.18.0 (2026-06-19, `b277a4c`), OwnTone 29.4 (2026-11-22), pyatv 0.13.3 restored `play_url`, PR #2846 opened 2026-04-25, PR #2941 opened 2026-11-08. | **confirmed** | `git log`: `b277a4c … 2026-06-19 Release 0.18.0`. pyatv CHANGES.md L844/848. OwnTone ChangeLog head shows "Version 29.4 - 2026-11-22". The GitHub PR pages give the dates above. PR #2941's git author is Matteo Muratore (GitHub `kdpkke`). |

### S.2 Corrections to apply in the body

- §2.3 step 7: on tvOS, `stop` only pauses. End playback by closing the RTSP connection, or test `stop` per receiver.
- §2.3 and §1.2: add bit 33 `SupportsAirPlayVideoPlayQueue`. Gate Protocol C on bit 33 or 49, not "49 and not 0". Apple TVs advertise bit 0 but need the queue on tvOS 18+.
- §2.6: replace the UNKNOWN with the AOSP finding (row 1). The picker allowlist is per remote IP and direction-agnostic. Multicast is excluded. It needs Android 16+ and a feature flag.
- §5.3: PTP bind is VERIFIED in AOSP, but only on Android 13+ with kernel ≥ 5.15. It is never available on Android 12/12L (minSdk 31).
- §2.5: drop `video/iso.segment`.
- §6 table: "Apple TV, tvOS 18 — queue LIKELY" should be UNKNOWN (no test report).
- §3.8: the `acl=1` mapping is LIKELY. The outcome is VERIFIED by Apple's own wording.
- §8 Risks: add (a) sender identity and User-Agent validation, now proven on HomePod OS 27, and the need to claim an Apple-like identity, and (b) Apple's stated possible future TLS requirement for HLS.

### S.3 Important unanswered questions

1. **Identity:** do tvOS 26/27, LG and Samsung accept a truthful sender identity (e.g. `User-Agent: Allcast/1.0`, `model: Android`)? What is the minimum `AirPlay/x.y` version each accepts? This decides whether the no-fake rule can be met at all.
2. Does Protocol C work on **tvOS 17 and 18**? There are no reports either way.
3. What causes the ~30 s cut on tvOS 27.2 (24K122)? Is it fixed by 27.2.1, or by a keep-alive (`/feedback` cadence, `playbackInfo` polling)?
4. On the picker path, which source IP does the TV use to fetch media (IPv4 vs IPv6, or a second interface)? How long does the allowlist entry live across Wi-Fi reconnects?
5. Measured glass-to-glass latency for the HLS "live screen" on Apple TV and LG at T = 1 s and T = 2 s. Do `EXT-X-SERVER-CONTROL:HOLD-BACK` or `EXT-X-START` reduce it when the stream starts over AirPlay?
6. Apple TV with **Require Password** on tvOS 26/27: is it OwnTone's HAP-pair-setup-with-password, or something else?
7. Does an Apple TV set to "Everyone" accept **transient** pairing (no code)? LG does not.
8. Feature strings and pairing behaviour for Samsung (only a one-line Frame 2025 report), Sony, Roku, Vizio and TCL. Do they set bit 33 and/or 49?
9. Do audio-only queue items (AAC/MP3/FLAC URL) play on LG/Samsung? Is there any non-video way to show a still photo on tvOS 26+ (`PUT /photo` untested)?
10. Legal review: interoperating with a reverse-engineered protocol while sending Apple device and model strings, and "AirPlay" trademark use. Commercial senders (AirParrot, AirMyPC) exist, but their licensing status is unknown.
