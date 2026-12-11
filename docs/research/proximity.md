# Proximity: ranking TVs by signal strength (dBm)

Research date: 2026-12-11. Scope: what a normal Android app (no system privileges, no Play services, minSdk 31,
targetSdk 37) can read as an RSSI for a nearby TV, dongle or box, and how to tie that reading to the device Allcast
found on the LAN (mDNS / SSDP, see `google-cast.md`, `airplay.md`, `dlna-browser.md`). Permission-group facts already
settled in `android-platform.md` (NEARBY_DEVICES group, pre-grant of `ACCESS_LOCAL_NETWORK`) are not repeated.

Labels: **VERIFIED** (source URL or AOSP code path, read for this report), **LIKELY** (strong indirect evidence),
**UNKNOWN** (no reliable source; needs an on-device capture).

AOSP code below was read from `android.googlesource.com`, branch `main` (December 2026):
- Bluetooth: `packages/modules/Bluetooth/android/app/src/com/android/bluetooth/le_scan/ScanController.java`,
  `.../le_scan/ScanManager.java`, `.../btservice/AdapterService.java`, `.../Utils.java`.
- Wi-Fi: `packages/modules/Wifi/service/java/com/android/server/wifi/WifiServiceImpl.java`,
  `.../util/WifiPermissionsUtil.java`, `.../ScanRequestProxy.java`.

---

## 0. Summary

1. **On the LAN there is no per-device distance.** The phone and the TV each talk to the access point, so Wi-Fi gives
   the phone's RSSI to the *AP*, not to the TV. Ping RTT, ARP, mDNS answer time and the like measure the network,
   not the distance. No LAN-side measurement can rank TVs by distance (§4).
2. **The only usable signal is something the TV itself broadcasts over the air**, which the phone hears directly:
   - **BLE advertisements** (best option; one cheap permission, works with location off);
   - **Wi-Fi beacons of a TV-run soft AP / Wi-Fi Direct group** (costly permission: fine location *and* location
     switched on; heavily throttled; most TVs do not run one permanently).
3. **Matching is the hard part, not reading the dBm.** Only one case is clean: **Apple TV's AirPlay Target BLE message
   carries the Apple TV's IPv4 address** (VERIFIED), so it maps 1:1 to the mDNS AirPlay entry. For every other family
   the match is by name, by a MAC address that a protocol reports, or not at all.
4. **For the owner's three devices, the honest expectation is low:** no BLE proximity signal is documented for the
   Freebox Player Pop, the Samsung Tizen TV or the AirPlay-only Philips. Samsung is the most promising (LIKELY BLE
   presence for SmartThings), Philips the least. A 10-minute capture with a BLE scanner app on the owner's phone
   (procedure in §6.5) settles it before any code is written.
5. **Recommendation:** implement BLE proximity as an optional *bonus* signal (asked together with the other Nearby
   devices permissions, so no extra dialog), never as a requirement; do **not** ask for location to read Wi-Fi scans.
   When no device has a proximity reading, rank by the other logical criteria (on and idle, capabilities, protocol
   quality) and never pretend to know distance.

---

## 1. Bluetooth LE scanning

### 1.1 Permissions and the "neverForLocation" filter

- On API 31+, BLE scanning needs `BLUETOOTH_SCAN` (runtime, NEARBY_DEVICES group). If it is declared with
  `android:usesPermissionFlags="neverForLocation"`, no location permission is needed. VERIFIED
  (https://developer.android.com/develop/connectivity/bluetooth/bt-permissions).
- **What `neverForLocation` filters out** — VERIFIED in AOSP:
  - `Utils.hasDisavowedLocationForScan()` sets `ScanClient.mHasDisavowedLocation` when the package declared the flag
    (or renounced `ACCESS_FINE_LOCATION` in its attribution chain).
  - `ScanController` then drops every result matching `mLocationDenylistPredicate` for such clients (MAC denylist +
    advertising-data denylist).
  - The default advertising-data denylist, `AdapterService.DeviceConfigListener.DEFAULT_LOCATION_DENYLIST_ADVERTISING_DATA`,
    is `"⊈0016AAFE40/00FFFFFFF0,⊆0016AAFE/00FFFFFF,⊆00FF4C0002/00FFFFFFFF"`. Its comment says it "matches Eddystone
    (except for Eddystone-E2EE-EID) and iBeacon payloads". The iBeacon rule matches AD type `0xFF`, company `0x004C`
    **and first payload byte `0x02`** only.
  - **Consequence:** Apple Continuity messages other than iBeacon (type `0x02`) are *not* filtered. An AirPlay Target
    message (type `0x09`) passes, as do Samsung (`0x0075`), LG (`0x00C4`) and Google service-data adverts. VERIFIED
    (code). The denylists are DeviceConfig-tunable (`location_denylist_*` keys), so an OEM or Google could widen
    them; nothing suggests they do. LIKELY.
- **Location switch:** `ScanManager.requiresLocationOn()` returns `!client.mHasDisavowedLocation && !isFiltered`, so a
  `neverForLocation` client scans with location *off*. VERIFIED (code).
- **Bluetooth must be on.** `BluetoothLeScanner` is only obtainable and usable while the adapter is on. The "BLE-only"
  state (`BluetoothAdapter.enableBLE`, used by "Bluetooth scanning" in location settings) is a system API, not
  available to Allcast. LIKELY (well known; no single doc sentence quoted). Asking the user to switch Bluetooth on
  needs `ACTION_REQUEST_ENABLE` plus `BLUETOOTH_CONNECT` on 31+. Recommendation: don't ask; see §6.3.

### 1.2 Scan modes, quotas, screen off

All VERIFIED in `ScanManager.java` / `AdapterService.java` unless noted.

| Mode | Window / interval (ms) | Duty cycle |
|---|---|---|
| `SCAN_MODE_LOW_LATENCY` | 100 / 100 | 100 % |
| `SCAN_MODE_BALANCED` | 183 / 730 | ~25 % |
| `SCAN_MODE_LOW_POWER` | 140 / 1400 | 10 % |
| Screen off, `SCAN_MODE_SCREEN_OFF` | 512 / 10240 | 5 % |
| Screen off, `SCAN_MODE_SCREEN_OFF_BALANCED` | 183 / 730 | ~25 % |

- **Background:** an app that is not in the foreground gets `SCAN_MODE_APP_IN_BACKGROUND = SCAN_MODE_LOW_POWER`.
- **Screen off:** `handleScreenOff()` suspends scans that `requiresScreenOn()`, i.e. **unfiltered**, non-opportunistic
  scans; filtered scans continue in a screen-off mode. Allcast only needs proximity while its device list or the cast
  sheet is visible, so this is irrelevant in practice, but **use `ScanFilter`s anyway** (they also lower power).
- **Start quota:** `DEFAULT_SCAN_QUOTA_COUNT = 5` starts per `DEFAULT_SCAN_QUOTA_WINDOW_MILLIS = 30 s`. Beyond that,
  starts are silently ignored. Start once when the list opens and stop when it closes; never restart per refresh.
- **Timeout:** after `DEFAULT_SCAN_TIMEOUT_MILLIS = 10 min`, an unfiltered scan becomes opportunistic (gets nothing of
  its own) and a filtered one is downgraded. Irrelevant for a list screen; matters if a scan is left running.
- **Battery:** a LOW_LATENCY scan for the 5–20 s the list is open costs little. LIKELY: order of tens of mA while
  running, which is negligible over seconds. Use `SCAN_MODE_LOW_LATENCY` while the list is in the foreground
  (it needs a reading within 1–2 s), and stop on `onStop`.
- **Filters to use:** `ScanFilter.Builder().setManufacturerData(0x004C, byteArrayOf())` (Apple),
  `setManufacturerData(0x0075, …)` (Samsung), `setManufacturerData(0x00C4, …)` (LG), and
  `setServiceUuid`/`setServiceData` for Google UUIDs (§1.5). With empty data the filter should match "any payload from
  that company". LIKELY; verify on device. Do **not** filter on Continuity type `0x09` with a data prefix: Apple packs
  several TLVs in one manufacturer field, and `0x09` is not always first. LIKELY (furiousMAC captures show
  multi-TLV payloads).

### 1.3 Apple Continuity (company 0x004C)

- **AirPlay Target, type `0x09`, length `0x06`:** Flags (1 byte), Configuration Seed (1 byte), **IPv4 address
  (4 bytes)**. VERIFIED (https://github.com/furiousMAC/continuity/blob/master/messages/airplay_target.md; also the
  Wireshark `btcommon.apple.*` fields that page cites, and the `apple-ble` crate, which parses it to `Ipv4Addr`:
  https://docs.rs/crate/apple-ble/latest/source/src/advertisement.rs).
- Apple itself documents it: Apple TV broadcasts its AirPlay capability "using a Bluetooth Low Energy (BTLE)
  advertisement" that "contains the IP address of the Apple TV", so nearby Apple devices can start AirPlay over the
  existing network. VERIFIED (Apple Platform Deployment, https://support.apple.com/guide/deployment/dep9151c4ace/web).
- **AirPlay Source, type `0x0A`, length `0x01`, data `0x00`:** sent by an *Apple sender* while its device picker is
  open. It concerns iPhones and Macs, not TVs, and is of no use to Allcast. VERIFIED
  (https://github.com/furiousMAC/continuity/blob/master/messages/airplay_source.md).
- **Matching:** the IPv4 in the advert equals the A record of the `_airplay._tcp` service → exact match. Apple uses
  resolvable private BLE addresses that rotate, so never key on the BLE MAC; key on the IP (and re-key when DHCP
  changes it). VERIFIED for the payload; the rotation is LIKELY for Apple TV (it is documented for iOS devices in the
  Celosia & Cunche and Martin et al. papers, https://arxiv.org/abs/1904.10600).
- **Non-Apple AirPlay 2 TVs (Samsung, LG, Philips, Sony, Vizio, Roku):** no source shows them sending `0x09`. Apple's
  page only names Apple TV, and furiousMAC only says "AirPlay-compatible devices". The licensed AirPlay 2 SDK for TVs
  is not public. **UNKNOWN, rather unlikely** (LIKELY not sent): those TVs advertise AirPlay over mDNS only, as far
  as all open receivers (pyatv's scan, shairport-sync, UxPlay) are concerned. Measure on the Philips (§6.5).
- Bonus: whatever the BLE side, the AirPlay `deviceid` TXT / `/info` `deviceID` is the receiver's MAC (see
  `airplay.md`). That helps the Wi-Fi BSSID matching of §2.3 but not BLE matching.

### 1.4 Samsung TVs (company 0x0075)

- 0x0075 is Samsung Electronics' Bluetooth SIG company ID. VERIFIED (Bluetooth SIG assigned numbers,
  https://www.bluetooth.com/specifications/assigned-numbers/).
- Samsung's SmartThings help pages say the phone's **Bluetooth must be on for SmartThings to detect a TV**, and Tap View
  asks to "Allow phone presence detection" when the phone is brought "closer to the TV". On 2021–2023 TVs Tap View
  can wake a TV that is off. VERIFIED that the pages say this
  (https://www.samsung.com/us/support/answer/ANS00086463, https://www.samsung.com/uk/support/tv-audio-video/what-is-tap-view/,
  https://www.samsung.com/ae/support/tv-audio-video/tv-or-projector-does-not-show-up-during-smartthings-discovery-process).
  This shows a BLE link between Galaxy phones and Samsung TVs, but **not who advertises**. For Tap View it may well be
  the phone advertising and the TV scanning.
- **No public decoding of a Samsung TV's 0x0075 advert was found** (TV name? model? Wi-Fi MAC? state?). Whether it
  advertises in standby is also unknown. **UNKNOWN.** LIKELY: recent Tizen TVs do send a 0x0075 advert at least while
  on, for SmartThings "nearby device" cards; its content is probably a Samsung-proprietary, possibly encrypted,
  structure.
- **Matching options, best first** (all need the capture to validate):
  1. A field of the advert equals the TV's Wi-Fi MAC, which the TV reports itself in `http://<ip>:8001/api/v2/` →
     `device.wifiMac` (VERIFIED that the field exists, e.g. https://forum.developer.samsung.com/t/sending-control-remote-commands-to-tv-using-websocket-and-smartviewsdk/37328).
  2. The BLE public address is the Wi-Fi MAC ± a small offset (common on combo Wi-Fi/BT chips). LIKELY on some
     models, never guaranteed.
  3. The BLE local name equals the TV's friendly name (`[TV] Samsung …`, the same name as in DLNA `friendlyName` and
     `api/v2` `name`).
  4. Fallback: there is only one Samsung TV on the LAN and one 0x0075 TV advert → match by elimination.
     Acceptable, but never across brands.

### 1.5 Google Cast / Chromecast / Google TV / Android TV / Freebox Player Pop

- **`0xFE2C` is Fast Pair.** Providers advertise it while in Bluetooth pairing mode (≤ 100 ms interval).
  VERIFIED (https://developers.google.com/nearby/fast-pair/specifications/service/provider). A TV is not a Fast Pair
  provider; at most it is a Fast Pair *seeker* for headphones. Not useful.
- **`0xFEF3`, `0xFE9F`:** Google-assigned 16-bit UUIDs (Bluetooth SIG member list). VERIFIED that they are Google's.
  Unprovisioned Chromecasts and Google TV devices use BLE for setup with the Google Home app. LIKELY, widely observed.
  **Whether a set-up Cast device keeps advertising anything that a third party can tie to it: UNKNOWN.** No primary
  source; pychromecast, openscreen and the Cast docs never use BLE for discovery.
- **Android TV in general:** BLE is used by the TV as a *central* (remotes, game pads). A TV advertising on its own is
  not part of Android TV. LIKELY.
- **Freebox Player Pop:** Android TV box with Chromecast built-in and a Bluetooth remote. No source says it
  advertises over BLE. **UNKNOWN, LIKELY no** (except during Google TV/Cast setup).
- **Matching:** if an advert exists, it would be by name only (`friendly_name`/`fn` in the `_googlecast._tcp` TXT, see
  `google-cast.md`). The Cast device's MAC is no longer available to third parties (eureka_info on port 8443 needs
  auth; see `google-cast.md`). So any match would be fragile.

### 1.6 Philips (TP Vision) and LG webOS

- **Philips:** Android/Google TV models behave as in §1.5. The owner's AirPlay-only Philips is LIKELY a Titan OS or
  Saphi set. No source documents BLE advertising from either. **UNKNOWN, LIKELY none.**
- **LG webOS (0x00C4):** LG documents a BLE **GATT client** API for TV apps
  (https://webostv.developer.lge.com/develop/references/ble-gatt), i.e. the TV as a central. Nothing documents LG TVs
  advertising for phones in a stable, decodable form. LG ThinQ setup does use BLE. **UNKNOWN.**

### 1.7 RSSI quality

- `ScanResult.getRssi()` is in dBm; `getTxPower()` is often `127` (`TX_POWER_NOT_PRESENT`) for legacy adverts.
  VERIFIED (https://developer.android.com/reference/android/bluetooth/le/ScanResult). Without the transmit power
  you cannot turn RSSI into metres, only compare readings over time or between devices of the same family.
- Body shadowing, the phone's orientation and the TV's metal back easily swing BLE RSSI by 10–20 dB; a single reading
  is meaningless. LIKELY (widely reported; consistent with the BLE RSSI ranging literature). Section 5 handles
  smoothing.

---

## 2. Wi-Fi scan results (`WifiManager.startScan` / `getScanResults`)

### 2.1 Permissions — location is still required on every API level

- `WifiServiceImpl.getScanResults()` calls `WifiPermissionsUtil.enforceCanAccessScanResults()`. That method:
  - throws `"Location mode is disabled for the device"` if location is off;
  - throws `"has no location permission"` unless the app holds location (fine for targetSdk ≥ Q) or the
    `PEERS_MAC_ADDRESS` privilege;
  - checks the `OPSTR_WIFI_SCAN` app-op.
  `NEARBY_WIFI_DEVICES` is **not** consulted on this path, so `neverForLocation` gives nothing here. VERIFIED (code,
  `main`). The same check guards `startScan()` (VERIFIED, `WifiServiceImpl` ~L1023).
- So reading SSID/BSSID/level of TV access points needs **`ACCESS_FINE_LOCATION` + the location switch on**, on API
  31 to 37 alike. The Android 13 `NEARBY_WIFI_DEVICES` change only covers Wi-Fi Direct, Aware, SoftAP etc.
  (https://developer.android.com/develop/connectivity/wifi/wifi-permissions). VERIFIED.

### 2.2 Throttling

- `ScanRequestProxy`: a foreground app may call `startScan()` **4 times per 120 s**
  (`SCAN_REQUEST_THROTTLE_MAX_IN_TIME_WINDOW_FG_APPS = 4`, `..._TIME_WINDOW_FG_APPS_MS = 120 000`). Background apps
  get 1 per 30 min. VERIFIED (code). Throttling can be turned off only from developer options.
- `getScanResults()` still returns the system's last cached scan (other apps' and the system's periodic scans), so
  reading without starting is free. A typical freshness is 10–60 s. LIKELY.

### 2.3 What TVs broadcast, and matching

- A TV appears in scan results only if it runs an AP: a Wi-Fi Direct group owner (`DIRECT-xx-<name>`) or a soft AP.
  Most TVs start one **only while a Wi-Fi Direct / Miracast session or setup is active**, not permanently. Some
  Roku and older Samsung sets were reported to broadcast one at random. LIKELY / anecdotal
  (https://community.roku.com/discussions/tv-and-players/tv-broadcasting-a-wifi-access-point-despite-device-connect-being-disabled/936407).
  A Samsung "[TV] Samsung" soft AP that is always visible could not be confirmed. UNKNOWN.
- **BSSID ↔ LAN MAC:** with wpa_supplicant-based stacks, the P2P interface address is commonly the station MAC with
  the locally-administered bit (`0x02`) set in the first octet, sometimes with another octet changed. LIKELY (common
  pattern, not a rule). The TV's station MAC comes from AirPlay `deviceid` or Samsung `api/v2` `wifiMac`. Rule:
  equal after masking bit 1 of octet 0, **or** last octet within ±2; plus the name in the SSID matching the friendly
  name.
- `ScanResult.level` is in dBm; AP beacons are sent at higher power (typically 15–20 dBm) than BLE (0–10 dBm), so the
  thresholds differ (§5).
- **Verdict:** high permission cost (fine location + location on, which Allcast otherwise never needs and which
  contradicts "nothing about location"), rare signal, throttled. **Do not use** in v1.

---

## 3. Wi-Fi Direct peers, Wi-Fi Aware, RTT, Ranging module

- **`WifiP2pDevice` has no RSSI.** Its public surface is `deviceAddress`, `deviceName`, device types, `status`,
  `getWfdInfo()`, `getVendorElements()`, `getIpAddress()`, bootstrapping flags. VERIFIED
  (https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pDevice). P2P discovery still tells Allcast
  that a Miracast sink is *in radio range* (it answered a probe), which is a weak "nearby, not on the other floor"
  hint but no dBm. The name match for Miracast is by `deviceName` (see `android-platform.md`).
- **Wi-Fi RTT (802.11mc/az) to an AP:** needs the AP to be an RTT responder (`ScanResult.is80211mcResponder()`) and
  fine location. TVs are not RTT responders. LIKELY. Not applicable.
- **Wi-Fi Aware (NAN):** both sides must run an Aware app. TVs do not. Not applicable. VERIFIED by design
  (https://developer.android.com/develop/connectivity/wifi/wifi-aware).
- **`android.ranging` (API 36+; Wi-Fi Proximity Detection on 37):** UWB, BT channel sounding, Wi-Fi NAN RTT and BT RSSI
  ranging, permission `RANGING`. Every technology needs a **cooperating peer** with an OOB exchange (default spec
  `source.android.com/docs/core/connect/ranging-oob-spec`); third-party background ranging is UWB-only. VERIFIED
  (https://developer.android.com/develop/connectivity/ranging). TVs do not implement the responder side. Not
  applicable today; worth re-checking if Google TV ever exposes it.

---

## 4. LAN-side "proxies" do not give distance

- **Ping/TCP RTT, mDNS or SSDP response time:** they depend on the AP, the TV's CPU and power-saving state (a TV in
  network standby answers slowly), never on the phone-TV distance. Not proximity. LIKELY (physics: propagation over
  a few metres is ns; Wi-Fi scheduling is ms).
- **Phone's own RSSI to its AP** (`WifiInfo.getRssi()`): distance to the AP, not to any TV.
- **ARP / neighbour table:** gives MACs, not distance, and is closed to apps (`/proc/net` restricted since Android 10,
  https://developer.android.com/about/versions/10/privacy/changes; netlink neighbour dumps blocked for newer targets).
  LIKELY for the exact cut-off levels.
- **Router APIs (e.g. Freebox OS lists Wi-Fi stations with their signal):** the TV's signal *at the router*, not to the
  phone, and it needs an app token authorised on the box. Not proximity.
- Conclusion for the UI: **never show a distance or "close" label derived from these.**

---

## 5. From dBm to a ranking

1. **Sources kept separate.** Keep one reading per (device, source) with `source ∈ {BLE, WIFI_AP}`. Never compare a
   BLE dBm with a Wi-Fi dBm; never compare across brands on raw dBm unless both are in the same bucket.
2. **Smoothing:** the median of the readings over the last 5 s, then an EMA (α ≈ 0.3) on the medians. Drop a device's
   proximity when there has been no advert for 15 s (BLE) / 60 s (Wi-Fi cache). Require ≥ 3 readings before showing
   anything.
3. **Buckets (BLE), with 5 dB hysteresis:**
   - `PROCHE` ("near", same room, roughly ≤ 3 m): ≥ −60 dBm
   - `MOYEN` ("same floor"): −60 to −75 dBm
   - `LOIN` ("far"): < −75 dBm
   - `INCONNU` ("unknown"): no reading.
   For Wi-Fi AP beacons, shift by about +10 dB (`PROCHE` ≥ −50). These are starting points (LIKELY typical values for
   a TV at 0–8 dBm transmit power), to tune on the owner's devices.
4. **Rank by bucket, not by raw dBm.** Within a bucket, use the other logical criteria. Two TVs at −58 and −61 dBm
   are "both near", not ordered. Only reorder when the bucket changes, so the list does not jump while the user is
   about to tap.
5. **Composite order** (the owner's idea), proximity being one key among several:
   1. on and idle, ready to receive (from the protocol status: Cast `RECEIVER_STATUS` with only the idle/backdrop app,
      AirPlay reachable, DLNA `TransportState` `NO_MEDIA_PRESENT`/`STOPPED`);
   2. proximity bucket (`PROCHE` > `MOYEN` > `INCONNU` > `LOIN`: unknown must not be pushed below a measured
      "far", otherwise devices without BLE are always penalised);
   3. capability for the requested content (mirroring > media only);
   4. busy (casting something else) and standby last.
6. **No numbers in the UI.** Show at most a "Près de vous" / "Nearby" chip for `PROCHE`, and only when it is from a
   measured match. Distance in metres is never shown: without the transmit power it would be invented.

---

## 6. Strategy

### 6.1 Signals to use

| Signal | Use? | Why |
|---|---|---|
| BLE adverts, `BLUETOOTH_SCAN` + `neverForLocation` | **Yes, as a bonus** | Same permission group as `ACCESS_LOCAL_NETWORK` / `NEARBY_WIFI_DEVICES` (no extra dialog), works with location off, cheap. |
| Wi-Fi scan results | **No** | Needs fine location + location on; rare signal; 4 scans / 2 min. |
| Wi-Fi Direct peers | Presence only | No RSSI; already used for Miracast detection. |
| RTT / Aware / Ranging | No | TVs do not cooperate. |
| LAN timing | Never as proximity | Not a distance. |

### 6.2 Matching rule per family

| Family | Rule | Confidence |
|---|---|---|
| Apple TV (AirPlay Target `0x09`) | IPv4 in the advert == IPv4 of the `_airplay._tcp` / `_raop._tcp` host. Exact. | VERIFIED |
| AirPlay 2 TVs (Philips, Samsung, LG…) | Only if a `0x09` advert is ever seen from them; then the same IPv4 rule. Otherwise the brand rule below or none. | UNKNOWN |
| Samsung Tizen | In order: advert contains `api/v2` `wifiMac` → BLE address = `wifiMac` ± 2 on the last octet → BLE name == friendly name → single Samsung on LAN and single 0x0075 TV advert. | UNKNOWN until captured |
| Chromecast / Google TV / Android TV / Freebox | BLE name == Cast `fn` exactly, only if some stable advert exists. Otherwise none. | UNKNOWN, LIKELY none |
| LG webOS | Same pattern as Samsung with 0x00C4, after a capture. | UNKNOWN |
| Others | None: proximity `INCONNU`. | — |

General rules: never match on a name *prefix*; when two LAN devices could match one advert, match neither; never
carry a BLE↔LAN match across sessions (no saved devices, as the owner wants; also, BLE addresses rotate).

### 6.3 Permissions, asked at the right moment

- Manifest: `BLUETOOTH_SCAN` with `android:usesPermissionFlags="neverForLocation"`. No `ACCESS_FINE_LOCATION`, no
  `BLUETOOTH_CONNECT` (Allcast never connects over Bluetooth and does not need to switch it on).
- Ask `BLUETOOTH_SCAN` **in the same request as `ACCESS_LOCAL_NETWORK` (API 37) / `NEARBY_WIFI_DEVICES`**, when the user
  first opens the device search. They share the NEARBY_DEVICES group, so the user sees **one** "Nearby devices"
  dialog (see `android-platform.md` §permissions). On API 31–36, `BLUETOOTH_SCAN` is the only NEARBY_DEVICES
  permission besides `NEARBY_WIFI_DEVICES` (33+); request them together the same way.
- If denied: everything works, proximity stays `INCONNU`. No re-ask loop; one line in the settings / help explaining
  what "Nearby" ranking needs.
- Bluetooth off: do not prompt to turn it on. Optionally a discreet hint in the list footer ("Activez le Bluetooth pour
  classer les appareils par proximité"), only once a family that *does* advertise has been seen on the LAN (e.g. an
  Apple TV), otherwise the hint promises nothing.

### 6.4 Lifecycle

Start one filtered LOW_LATENCY scan when the device list / cast sheet becomes visible (`onStart`), stop it in
`onStop`. Filters: manufacturer 0x004C, 0x0075, 0x00C4, plus any service UUID the capture reveals. Never more than
one start per screen opening (5 starts / 30 s quota). Parse Continuity TLVs for `0x09`. Feed `(matchedDeviceId,
rssi, timestamp)` into the smoother. Nothing is logged, stored or sent anywhere.

### 6.5 Before writing code: a 10-minute capture on the owner's hardware

With a generic BLE scanner app on the owner's phone (any app that shows raw advertising data), stand 1 m from each
TV, then 5 m away, then in another room. Do it with each TV **on**, then **in standby**. Note for each advert: address,
name, company ID / service UUIDs, raw bytes, RSSI. Also check the phone's Wi-Fi list for any `DIRECT-…` or TV-named
network. Compare the bytes with the Samsung `api/v2` `wifiMac` and the Freebox's / Philips' MACs (router's device
list). This answers every UNKNOWN in §1.4–1.6 for the devices that matter.

### 6.6 Honest coverage estimate for the owner's devices

| Device | BLE proximity | Wi-Fi AP proximity | Expected |
|---|---|---|---|
| Freebox Player Pop (Android TV, Cast, UPnP) | UNKNOWN, LIKELY none after setup | LIKELY none (Wi-Fi client or Ethernet) | **No proximity** (≈ 80 %) |
| Samsung Tizen TV | UNKNOWN, LIKELY some 0x0075 advert at least while on; matchable only if it carries the MAC or the name, or by elimination | Only during Wi-Fi Direct / mirroring | **Maybe** (≈ 40–50 % usable) |
| Philips AirPlay-only | UNKNOWN, LIKELY none (no evidence that non-Apple AirPlay TVs send `0x09`) | LIKELY none | **No proximity** (≈ 85 %) |
| (for reference) Apple TV | VERIFIED `0x09` with IPv4 | — | **Yes**, exact |

Percentages are judgement, not measurement. Practical consequence: on the owner's setup, "logical" ranking will rest
mostly on **state** (on and idle vs busy vs standby) and capability; proximity will at best separate the Samsung from
the others. The code must make that graceful: `INCONNU` is the normal case, never a penalty.

---

## 7. Open questions (need a device)

1. Does the Samsung Tizen TV advertise 0x0075 when on / in standby, with what content, and does it contain its Wi-Fi
   MAC or name?
2. Does the Freebox Player Pop (or any set-up Google TV) advertise anything stable over BLE?
3. Does any non-Apple AirPlay 2 TV (the Philips) send Continuity `0x09`?
4. Does `ScanFilter.setManufacturerData(id, empty)` match any payload of that company on the owner's phone (OEM
   offload filters sometimes differ)?
5. Real RSSI spread at 1 m / 5 m / other room for each advertising TV, to set the bucket thresholds.

## Sources

- AOSP Bluetooth (`main`): `le_scan/ScanController.java` (`mLocationDenylistPredicate`, `mHasDisavowedLocation`),
  `le_scan/ScanManager.java` (scan modes, `requiresScreenOn`, `requiresLocationOn`, `handleScreenOff`, timeout),
  `btservice/AdapterService.java` (`DEFAULT_LOCATION_DENYLIST_ADVERTISING_DATA`, scan quota and timeout defaults),
  `Utils.java` (`hasDisavowedLocationForScan`) — https://android.googlesource.com/platform/packages/modules/Bluetooth/
- AOSP Wi-Fi (`main`): `WifiServiceImpl.getScanResults/startScan`, `WifiPermissionsUtil.enforceCanAccessScanResults`,
  `ScanRequestProxy` throttle constants — https://android.googlesource.com/platform/packages/modules/Wifi/
- https://developer.android.com/develop/connectivity/bluetooth/bt-permissions
- https://developer.android.com/develop/connectivity/wifi/wifi-permissions
- https://developer.android.com/reference/android/net/wifi/p2p/WifiP2pDevice
- https://developer.android.com/reference/android/bluetooth/le/ScanResult
- https://developer.android.com/develop/connectivity/ranging
- https://developer.android.com/develop/connectivity/wifi/wifi-aware
- https://github.com/furiousMAC/continuity (messages `airplay_target.md`, `airplay_source.md`)
- https://docs.rs/crate/apple-ble/latest/source/src/advertisement.rs
- https://support.apple.com/guide/deployment/dep9151c4ace/web
- https://arxiv.org/abs/1904.10600 (Martin et al., "Handoff All Your Privacy", Continuity analysis)
- https://developers.google.com/nearby/fast-pair/specifications/service/provider
- https://www.samsung.com/us/support/answer/ANS00086463 ; https://www.samsung.com/uk/support/tv-audio-video/what-is-tap-view/ ;
  https://www.samsung.com/ae/support/tv-audio-video/tv-or-projector-does-not-show-up-during-smartthings-discovery-process
- https://forum.developer.samsung.com/t/sending-control-remote-commands-to-tv-using-websocket-and-smartviewsdk/37328
- https://webostv.developer.lge.com/develop/references/ble-gatt
- https://community.roku.com/discussions/tv-and-players/tv-broadcasting-a-wifi-access-point-despite-device-connect-being-disabled/936407
- https://developer.android.com/about/versions/10/privacy/changes

---

## Skeptic review

Review date: 2026-12-11. Twelve claims the implementation depends on most, each re-checked against primary sources
(AOSP `main` read from `android.googlesource.com` on the review date, official docs, reference write-ups). The
report above is left as written; corrections are listed at the end.

| # | Claim (section) | Verdict | Evidence / correction |
|---|---|---|---|
| 1 | `BLUETOOTH_SCAN` + `neverForLocation` needs no location permission, and the only adverts withheld are Eddystone and iBeacon; Apple `0x09` passes (§1.1) | **CONFIRMED** | `Utils.hasDisavowedLocationForScan()` reads `REQUESTED_PERMISSION_NEVER_FOR_LOCATION` on `BLUETOOTH_SCAN`; `ScanController.hasScanResultPermission()` returns `true` for `mHasDisavowedLocation`; the default denylist string is exactly as quoted (`AdapterService.java` ~L6972). `ScanRecord.matchesAnyField()` tests each AD structure as `[length, type, data…]`, and `BytesMatcher` (`frameworks/libs/modules-utils`, `⊆` = prefix accept) makes `⊆00FF4C0002/00FFFFFFFF` match only when the Apple field *starts* with TLV type `0x02`. |
| 2 | A `neverForLocation` client scans with the location switch off (§1.1) | **CONFIRMED** | `ScanManager.requiresLocationOn()` = `!mHasDisavowedLocation && !isFiltered`; used in `handleSuspendScans()` and at start (L419). Note: any *filtered* scan is also exempt. |
| 3 | Scan-mode window/interval table and background downgrade to `LOW_POWER` (§1.2) | **CONFIRMED** | `ScanManager.java` L85–97 (100/100, 183/730, 140/1400, 512/10240, 183/730) and L122 `SCAN_MODE_APP_IN_BACKGROUND = SCAN_MODE_LOW_POWER`. |
| 4 | Quota 5 starts / 30 s; "beyond that, starts are **silently ignored**" (§1.2) | **REFUTED (detail)** | The numbers are right (`DEFAULT_SCAN_QUOTA_COUNT = 5`, `DEFAULT_SCAN_QUOTA_WINDOW_MILLIS = 30 s`, `AppScanStats.isScanningTooFrequently()`), but the start is *not* silent: `ScanController` (~L1115) calls `onScannerRegistered(SCAN_FAILED_SCANNING_TOO_FREQUENTLY, -1)`, so the app gets `ScanCallback.onScanFailed(6)`. Same in Android 12 (`packages/apps/Bluetooth` `android12-release`, `GattService` L2210). |
| 5 | Unfiltered scans are suspended with the screen off; filtered scans continue (§1.2) | **CONFIRMED** | `requiresScreenOn()` = not opportunistic and not filtered; `handleSuspendScans()` stops such clients when `!mScreenOn`. |
| 6 | `ScanFilter.setManufacturerData(id, byteArrayOf())` matches any payload of that company (§1.2, open question 4) | **CONFIRMED in the framework; offload UNCERTAIN** | `ScanFilter.matches()` → `matchesPartialData(data, null, parsed)` returns `true` for an empty `data` whenever the company's field is present (null field → `false`). A filter with only a manufacturer ID is not `isAllFieldsEmpty()`, so it counts as a valid filter for `isFilteredScan()`. Hardware (APCF) offload behaviour with a zero-length pattern is not verifiable from AOSP; keep the on-device check. |
| 7 | "Bluetooth must be on"; `BluetoothLeScanner` is only usable while the adapter is on; BLE-only mode is out of reach (§1.1) | **REFUTED (partly)** | `enableBLE()` is indeed `@SystemApi` (`BluetoothAdapter.java` ~L1405). But `getBluetoothLeScanner()` uses `getLeAccess()`, true in `STATE_ON` **and `STATE_BLE_ON`**, and `startScan()` only checks `isLeEnabled()` (ON, BLE_ON, TURNING_ON/OFF). So if the system keeps BLE on while the user toggle is off (location "Bluetooth scanning" with some app holding BLE), a third-party app can scan. Without Play services nothing may hold BLE, so it is usually off; do not rely on it, but do not gate on `isEnabled()` either. |
| 8 | AirPlay Target (`0x09`, len 6): flags, seed, **IPv4** (§1.3) | **CONFIRMED (format); UNCERTAIN (when sent)** | furiousMAC `messages/airplay_target.md` (fields `btcommon.apple.airplay.flags/seed/ip`); Apple Platform Deployment: Apple TV broadcasts a BTLE advertisement "that contains the IP address of the Apple TV". But furiousMAC says it is sent "to Apple devices that are actively seeking to send media to them", i.e. possibly only while an Apple sender broadcasts AirPlay Source (`0x0A`). Apple's page does not say how often. A passive Android scanner may therefore never hear it; the §6.5 capture must include an Apple TV with no iPhone picker open, if one is available. |
| 9 | Wi-Fi scan results need `ACCESS_FINE_LOCATION` + location on, `NEARBY_WIFI_DEVICES` is not consulted (§2.1) | **CONFIRMED** | `WifiPermissionsUtil.enforceCanAccessScanResults()` L568–625: location-mode check, then `checkCallersLocationPermission(..., coarseForTargetSdkLessThanQ = true)` (fine for targetSdk ≥ Q), then `OPSTR_WIFI_SCAN`; no `NEARBY_WIFI_DEVICES`. `WifiServiceImpl.startScan()` calls it at L1023. |
| 10 | `startScan()` throttled to 4 per 120 s in the foreground, 1 per 30 min in background (§2.2) | **CONFIRMED** | `ScanRequestProxy.java` L86–90. |
| 11 | `WifiP2pDevice` exposes no RSSI (§3) | **CONFIRMED** | No RSSI field or getter in `framework/java/android/net/wifi/p2p/WifiP2pDevice.java`. The public list in §3 omits `getInterfaceMacAddress()` and `getVendorData()`; neither gives a signal level. |
| 12 | `ScanResult.getRssi()` in dBm; `getTxPower()` often `127` (§1.7) | **CONFIRMED** | `ScanResult.TX_POWER_NOT_PRESENT = 0x7F`. ("Often" for legacy adverts is LIKELY: legacy PDUs have no TxPower field in the extended header.) |
| 13 | On API 31–36, `BLUETOOTH_SCAN` is the only NEARBY_DEVICES permission besides `NEARBY_WIFI_DEVICES`; one dialog when requested together with `ACCESS_LOCAL_NETWORK` (§6.3) | **REFUTED (detail); grouping UNCERTAIN for `ACCESS_LOCAL_NETWORK`** | `PermissionController` `PermissionMapping.kt` puts `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN`, `UWB_RANGING` (S+), `NEARBY_WIFI_DEVICES` (T+) and `RANGING` (flagged) in NEARBY_DEVICES. The `main` copy fetched today has no `ACCESS_LOCAL_NETWORK` entry, so its membership rests on the developer reference cited in `android-platform.md` §6.1, not on AOSP code. The "one dialog" result is standard group behaviour (LIKELY); still check each permission's grant separately. |
| 14 | `0xFE2C` is Fast Pair, advertised in pairing mode at ≤ 100 ms (§1.5) | **CONFIRMED** | Fast Pair provider spec: "The UUID shall be the Fast Pair Service UUID of 0xFE2C"; interval "no larger than 100ms". (Providers also advertise `0xFE2C` account-key data when *not* discoverable; still headphones, not TVs, so the conclusion holds.) |

### Corrections to apply

1. §1.2 quota: replace "starts are silently ignored" with "the start fails with `ScanCallback.onScanFailed(SCAN_FAILED_SCANNING_TOO_FREQUENTLY = 6)`". Handle that code: keep proximity `INCONNU` for this screen opening, no retry loop.
2. §1.1 / §6.3 Bluetooth state: do not test `BluetoothAdapter.isEnabled()` to decide whether to scan. Call `getBluetoothLeScanner()`; if non-null, try to start (catch `IllegalStateException`). It also works in `STATE_BLE_ON`. Show the "turn Bluetooth on" hint only when the scanner is null.
3. §1.3 / §6.2 Apple TV: keep the IPv4 match, but downgrade "Apple TV → **Yes**, exact" (§6.6) to "exact *if* heard": the `0x09` advert may be sent only while an Apple sender is looking (furiousMAC). Allcast must not advertise Apple's AirPlay Source message itself (it would imitate Apple devices and needs `BLUETOOTH_ADVERTISE`).
4. §6.3: drop "the only NEARBY_DEVICES permission besides `NEARBY_WIFI_DEVICES`"; the group also holds `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE`, `UWB_RANGING`, `RANGING`. Allcast requests only `BLUETOOTH_SCAN`, `NEARBY_WIFI_DEVICES` (33+) and `ACCESS_LOCAL_NETWORK` (37), so the plan is unchanged; just check each grant individually.
5. §1.1: add that *any* valid filtered scan (not only `neverForLocation`) is exempt from the location-on and screen-on suspensions; one more reason to always pass filters.
6. §3: the `WifiP2pDevice` method list should also name `getInterfaceMacAddress()` and `getVendorData()` (no impact: no RSSI).
