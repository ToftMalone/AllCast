# Allcast: device discovery wire formats, state signals, merging and ranking (December 2026)

> **Note (December 2026):** DLNA/UPnP was removed from the app on the owner's decision; the SSDP/UPnP parts of this report no longer apply and are kept for the record.

Scope: what Allcast must send and parse to find TVs on the LAN (mDNS/DNS-SD, SSDP/UPnP, Samsung REST, Wi-Fi Direct),
which signals say whether a TV is **on, idle, busy or in standby**, how to merge one physical TV seen by several
protocols, how to probe a typed IP, and what is (and is not) possible for the owner's "closest TV first" idea
(signal strength in dBm). It builds on, and does not repeat:

- `google-cast.md` (CASTV2 connection, receivers, App IDs), `airplay.md` §1 (AirPlay TXT keys, `features` bits,
  pairing flags), `dlna-browser.md` §1.1–1.7 (SSDP M-SEARCH, description XML, AVTransport SOAP, GENA),
- `android-platform.md` §6 (`ACCESS_LOCAL_NETWORK`, NsdManager picker flags, MulticastLock) and §8 (Miracast APIs).

Labels: **VERIFIED** = read in a primary source (URL or code path given). **LIKELY** = consistent secondary evidence
or standard behaviour, not checked in a primary source. **UNKNOWN** = must be measured on the owner's hardware
(Freebox Player Pop, Samsung Tizen TV, Philips AirPlay-only TV).

---

## 0. Summary and decisions

| # | Decision | Status |
|---|---|---|
| 1 | Run **our own mDNS querier** (raw `MulticastSocket`, one DNS parser for every service type), not NsdManager. NsdManager differs too much between API 31–33 (native daemon, one resolve at a time, no TXT updates) and 34+ (Java stack, `registerServiceInfoCallback`), and it cannot report TXT changes (`st`, `rs`, `flags`) on 31–33, which are the "idle/busy" signals the ranking needs. | Recommendation (reasons in §1) |
| 2 | Two sockets: (a) a socket on an **ephemeral port** that sends queries and gets **unicast replies** (RFC 6762 §6.7 "legacy unicast"); this works without a MulticastLock; (b) while the device list is on screen, a socket on **5353** joined to 224.0.0.251, with a **MulticastLock** held, that hears announcements, TXT updates and goodbyes. | VERIFIED RFC; design |
| 3 | Idle/busy signals exist for each protocol (Cast TXT `st` + `rs`, then `RECEIVER_STATUS`; AirPlay `flags` bit 17; DLNA `GetTransportInfo`; Samsung REST `PowerState`; Miracast `isSessionAvailable`). Each has gaps on TVs (§8). | Mixed, see table §8 |
| 4 | **dBm proximity: there is no Android API that gives the signal strength between the phone and a TV on the same Wi-Fi.** The TV's radio link is to the access point, not to the phone. Partial sources exist (BLE adverts, Wi-Fi Direct/soft-AP beacons in Wi-Fi scan results), each with heavy limits (location permission, scan throttling, weak link to the LAN device). Do not build the ranking on it. | VERIFIED (APIs), analysis §9 |
| 5 | Merge key priority: **MAC address** given by a protocol (Samsung REST `wifiMac`, AirPlay `deviceid`, Android TV `bt`) > **IPv4 address** within one Wi-Fi network (with exceptions: Cast groups, Freebox Server) > friendly name (hint only). Cast `id` and UPnP UDN are per-protocol keys, never cross-protocol. | §6 |
| 6 | Manual IP: probe everything in parallel with ~1.5 s connect timeouts and a 4 s overall budget: unicast mDNS to `ip:5353`, Cast TLS `:8009`, AirPlay `GET :7000/info`, Samsung `GET :8001/api/v2/`, unicast SSDP M-SEARCH to `ip:1900`. | §7 |

---

## 1. mDNS / DNS-SD on Android: NsdManager or own querier

### 1.1 NsdManager behaviour per API level (AOSP `packages/modules/Connectivity`, VERIFIED)

Source: `service-t/src/com/android/server/NsdService.java`, `framework-t/src/android/net/nsd/NsdManager.java`,
`framework/src/android/net/connectivity/ConnectivityCompatChanges.java` (main branch,
https://android.googlesource.com/platform/packages/modules/Connectivity/).

- **Two backends.** The legacy one is the native `mdnsd` daemon. The new one is the Java `MdnsDiscoveryManager`.
  - `NsdService.Dependencies.isMdnsDiscoveryManagerEnabled()` returns `isAtLeastU() || <DeviceConfig flag>`, so on
    **Android 14+ (API 34)** the Java stack is always used.
  - On Android 13 with an updated Connectivity mainline module, a client uses the Java stack if the compat change
    `ENABLE_PLATFORM_MDNS_BACKEND` (id 270306772, `@EnabledAfter(TIRAMISU)`) is on, i.e. **targetSdk ≥ 34**, which is
    our case.
  - On **Android 12 / 12L (API 31/32)** NsdService is not in the mainline module yet (it moved in T), so the native
    daemon is used (LIKELY; the module code above is T+).
- **Concurrent resolves.** Legacy path: `if (clientInfo.mResolvedService != null) → FAILURE_ALREADY_ACTIVE`. So
  **one resolve at a time per client** (VERIFIED, `NsdService.java` around the `RESOLVE_SERVICE` handler). With ten
  TVs, each with 2–3 service types, resolving one after the other takes seconds on API 31–33. The Java path has no such
  limit (it registers one `ResolutionListener` per request). A per-client cap of `MAX_LIMIT = 200` requests applies to
  both (`ClientInfo.MAX_LIMIT`).
- **TXT changes.** `resolveService` is a one-shot. Only `registerServiceInfoCallback` (API 34, or T Extensions 7)
  reports later changes of TXT and addresses. On API 31/32 there is no way to observe `st`/`rs`/`flags` changes except
  re-resolving (serialised, see above).
- **Addresses.** `NsdServiceInfo.getHost()` gives one address (it can be IPv6, LIKELY). `getHostAddresses()` (all
  addresses) is API 34.
- **TXT access.** `NsdServiceInfo.getAttributes(): Map<String, ByteArray>` (API 21), filled only after a resolve.
- **MulticastLock.** The Java backend takes its own lock for active apps (`NsdService.updateMulticastLock()`,
  `getMulticastLockNeededUid()`, VERIFIED). The app needs none for NsdManager.
- **Android 17 (target 37).** NsdManager is gated by `ACCESS_LOCAL_NETWORK` like raw sockets, except for the system
  picker path (`android-platform.md` §6.1). Allcast needs the permission anyway (SSDP, CASTV2, AirPlay, our HTTP
  server), so the picker brings nothing.

### 1.2 Own querier: does it work for an app?

- **Binding 5353 next to the system.** The system's Java mDNS socket is a plain `java.net.MulticastSocket(port)`
  (`service-t/.../mdns/MdnsInterfaceSocket.java`, VERIFIED). `MulticastSocket` sets `SO_REUSEADDR` before binding
  (Java SE contract), so an app can also bind `MulticastSocket(5353)`; on Linux every socket joined to the group gets
  a copy of each multicast datagram (LIKELY, standard Linux behaviour). Unicast datagrams to 5353 reach only one of
  the sockets, which is why replies should go to our ephemeral port (below).
- **Receiving multicast.** Wi-Fi drivers drop multicast not addressed to the phone unless a `WifiManager.MulticastLock`
  is held (VERIFIED, `MulticastLock` reference; quoted in `dlna-browser.md` §1.1). Hold it only while the device
  list is visible or a discovery window runs.
- **Avoiding the lock for the bulk of the work: legacy unicast.** RFC 6762 §6.7 (VERIFIED,
  https://www.rfc-editor.org/rfc/rfc6762#section-6.7): "If the source UDP port in a received Multicast DNS query is
  not port 5353 … the Multicast DNS responder MUST send a UDP response directly back to the querier, via unicast, to
  the query packet's source IP address and port." The reply repeats the query ID and the question, has **no
  cache-flush bit**, and its TTLs are capped at **10 s**. A unicast reply to our ephemeral port arrives without the
  MulticastLock (the same reasoning as SSDP replies, `dlna-browser.md` §1.1, LIKELY).
- **QU bit.** Top bit of the question's `qclass` (`0x8001` for IN). From port 5353 it asks for a unicast reply; it
  SHOULD be set on the first query after start-up and not on retransmissions (RFC 6762 §5.4, VERIFIED). With the
  legacy-unicast design above it is not needed.
- **Direct unicast to one host.** A query sent to `ip:5353` (not to the group) is answered "as it would for QU
  questions" (RFC 6762 §5.5, SHOULD, VERIFIED). This is how a manually typed IP gets its TXT records (§7).
- **Query rate (RFC 6762 §5.2, VERIFIED).** For continuous monitoring, "the interval between the first two queries
  MUST be at least one second, the intervals between successive queries MUST increase by at least a factor of two",
  capped at 60 min, with Known-Answer Suppression (§7.1: list the PTRs we already hold, with their remaining TTL, in
  the answer section of the query; only answers with > half their TTL left). A user action (opening the list,
  pulling to refresh) can restart the series. Suggested schedule while the list is visible: queries at 0, 1, 3, 7,
  15, 31, 63 s, then every 64 s… (doubling). State changes between queries come from announcements on the 5353
  socket.
- **TTLs (RFC 6762 §10, VERIFIED).** Records naming a host (A, AAAA, SRV) SHOULD have TTL **120 s**; others (PTR,
  TXT) **75 min**. A **goodbye** is the same record with TTL 0: keep it 1 s, then delete. A responder MUST re-announce
  when record data change (§8.4), which is how TXT `st`/`rs`/`flags` updates reach the 5353 socket (LIKELY that TVs do
  this; to measure).
- **Cache-flush bit.** Top bit of the answer's `rrclass` (`0x8001`). When set, drop older records of the same name,
  type and class received more than 1 s earlier (RFC 6762 §10.2, VERIFIED).
- **Enumerating types (debug).** PTR query for `_services._dns-sd._udp.local` lists the service types on the link
  (RFC 6763 §9, VERIFIED, https://www.rfc-editor.org/rfc/rfc6763#section-9). Useful in a hidden diagnostics screen to
  see what the owner's TVs advertise.

### 1.3 Packet format (RFC 1035 §4, RFC 6762 §18; VERIFIED)

Header 12 bytes: `ID(16) FLAGS(16) QDCOUNT ANCOUNT NSCOUNT ARCOUNT`. Query: ID 0 for a 5353 multicast query, a
random ID for legacy unicast (the reply echoes it), FLAGS 0. Response: FLAGS `0x8400` (QR + AA).

Question: `QNAME` labels (`\x0b_googlecast\x04_tcp\x05local\x00`), `QTYPE` 12 (PTR), `QCLASS` 1 (or `0x8001` for QU).
One query packet can carry **several questions**: ask `_googlecast._tcp.local`, `_airplay._tcp.local`,
`_raop._tcp.local`, `_androidtvremote2._tcp.local` in one datagram.

Resource record: `NAME TYPE(16) CLASS(16) TTL(32) RDLENGTH(16) RDATA`.

| type | code | RDATA |
|---|---|---|
| A | 1 | 4 bytes |
| PTR | 12 | a name (the instance: `Living Room TV._googlecast._tcp.local`) |
| TXT | 16 | sequence of `<len byte><key=value bytes>`; a key without `=` is a boolean; `\x00` alone = empty TXT; keys are case-insensitive, values are raw bytes (UTF-8 in practice) (RFC 6763 §6, VERIFIED) |
| AAAA | 28 | 16 bytes |
| SRV | 33 | `priority(16) weight(16) port(16) target(name)` |
| NSEC | 47 | ignore |

**Name compression.** A label length byte with the top two bits `11` is a pointer: `((b & 0x3F) << 8) | next` is an
offset from the start of the message. Names in RDATA (PTR, SRV target) are compressed too. Guard against pointer
loops (cap 128 hops) and labels over 63 bytes. Instance names are UTF-8 and may contain dots and spaces inside the
first label (`Salon\.TV` is literal in presentation format; on the wire it is just bytes inside one label).

Responders put SRV, TXT, A and AAAA in the **additional section** of the PTR answer (RFC 6763 §12, VERIFIED). When an
item is missing, send a follow-up question (SRV+TXT for the instance name, A/AAAA for the SRV target). The TC bit
means more known answers follow; responses can also come split across several packets.

### 1.4 Recommendation

Own querier, for these reasons:
1. The ranking needs **live TXT** (`st`, `rs`, `flags`); NsdManager gives it only on 34+/T-ext 7.
2. One code path for API 31–37, no serial resolves, all types in one datagram, IPv4 always available.
3. The same DNS parser serves manual-IP probing (direct unicast queries, §7), which NsdManager cannot do.
4. Unit-testable on the JVM with captured packets (the plan asks for mDNS parsing tests).

Costs: ~400–600 lines of Kotlin (encoder, parser, cache with TTLs, scheduler), a MulticastLock while the list is
visible, and our own Known-Answer Suppression. Keep NsdManager out entirely (one fewer behaviour to test).

Kotlin sketch (sockets only; Allcast code style applies):
```kotlin
val wifi: Network = /* ConnectivityManager: the Wi-Fi network with TRANSPORT_WIFI */
val iface = NetworkInterface.getByName(linkProperties.interfaceName)
val group = InetSocketAddress(InetAddress.getByName("224.0.0.251"), 5353)

// (a) query socket: ephemeral port, unicast replies, no lock needed
val q = DatagramSocket(0).also { wifi.bindSocket(it) }
q.send(DatagramPacket(query, query.size, group))

// (b) listener, only while the list is visible
val lock = wifiManager.createMulticastLock("allcast-mdns").apply { setReferenceCounted(false); acquire() }
val l = MulticastSocket(5353).apply {
    networkInterface = iface
    joinGroup(group, iface)
    wifi.bindSocket(this)
}
```

---

## 2. Service types and TXT keys

### 2.1 `_googlecast._tcp` (Google Cast receivers, incl. Android TV / Google TV / Freebox Player Pop)

Source of truth: Open Screen `cast/common/public/receiver_info.h` and `.cc`
(https://chromium.googlesource.com/openscreen/+/refs/heads/main/cast/common/public/receiver_info.h, VERIFIED), and
Chromium `chrome/browser/media/router/discovery/mdns/media_sink_util.cc` (VERIFIED).

| key | meaning | format / example | status |
|---|---|---|---|
| `id` | receiver unique ID | "128-bit integer in hexadecimal format", 32 hex digits, no hyphens | VERIFIED (Open Screen; Chromium uses it as the sink ID, `cast:<id>`) |
| `ve` | Cast protocol version | ASCII decimal, "Begins at 2", e.g. `02`, `05` | VERIFIED |
| `ca` | capabilities bitmask | ASCII decimal. Bit 0 video out, 1 video in, 2 audio out, 3 audio in, 4 dev mode, **5 multizone group** | VERIFIED (Open Screen bits 0–4; Chromium `CastDeviceCapability` enum adds bit 5 `kMultizoneGroup`; pychromecast `CastCapability`) |
| `st` | receiver status | `0` = idle ("does not need to be connected now"); `1` = "hosting an activity and invites the sender to join" | VERIFIED (Open Screen `ReceiverStatus`) |
| `fn` | friendly name | UTF-8, e.g. `Salon` | VERIFIED |
| `md` | model name | e.g. `Chromecast`, `Google Cast Group`, TV model | VERIFIED (optional) |
| `rs` | running status: display text of the running app | e.g. `YouTube`, `Casting: Netflix`; absent or empty when idle | LIKELY (community observation, https://community.spotify.com/t5/Spotify-for-Developers/Chromecast-doesn-t-name-Spotify-when-casting-Spotify/td-p/5889288 ; rust_cast README lists it as unknown) |
| `ic` | icon path on the device's HTTP server | `/setup/icon.png` | LIKELY (rust_cast README, https://docs.rs/crate/rust_cast/0.13.1) |
| `cd`, `rm`, `bs`, `nf` | undocumented | `cd`: 32 hex; `bs`: 12 hex (looks like a MAC); `nf`: `1`; `rm`: empty or hex | UNKNOWN. Do not use. |

Rules for Allcast:
- **Groups.** `ca` bit 5 set, `md=Google Cast Group`, SRV port ≠ 8009 (32xxx), same IP as the group leader
  (pychromecast `dial.get_cast_type`: `if cast_info.port != 8009: cast_type = CAST_TYPE_GROUP`, VERIFIED). Audio-only
  groups are useless for screen/video: hide them (or list under music only).
- **Audio-only receivers.** `ca` without bit 0 (e.g. Nest speakers). pychromecast: video out → "cast", else group →
  "group", else audio out → "audio" (`discovery._cast_type_from_capabilities`, VERIFIED). Hide for screen/photo/video.
- **Idle vs casting from TXT alone.** `st=0` and no `rs` → idle. `st=1` → an app is running (YouTube, Netflix,
  another phone mirroring). TXT does **not** say whether the TV is in standby or on another HDMI input (§8.1).
- **Android TV / Google TV (Freebox Player Pop).** Same service and keys (the Cast receiver is Google's, LIKELY). The
  instance name is usually `<model>-<id>`; show `fn`, never the instance name. Whether the Pop keeps advertising
  `_googlecast` while in standby is UNKNOWN (measure; §8.1).
- **Also advertised by Android TV:** `_androidtvremote2._tcp` (port 6466). TXT `bt` = a MAC address of the TV
  (Home Assistant uses it as the device's unique ID: `homeassistant/components/androidtv_remote/config_flow.py`
  `async_step_zeroconf`, `mac := discovery_info.properties.get("bt")`, VERIFIED). Which interface's MAC (Bluetooth vs
  Wi-Fi) is UNKNOWN; use it only as an Android TV marker and an extra merge key with the same IP.

### 2.2 `_airplay._tcp` and `_raop._tcp`

Keys and `features` bits: see `airplay.md` §1.1–1.3 (not repeated). Additions:

- **Status flags** (`flags` in `_airplay`, `sf` in `_raop`, `statusFlags` in `GET /info`), full list from
  https://openairplay.github.io/airplay-spec/status_flags.html (VERIFIED as community spec) and shairport-sync
  `rtsp.c`/`shairport.c` (VERIFIED code comments):

  | bit | mask | name | use in Allcast |
  |---|---|---|---|
  | 2 | `0x4` | AudioCableAttached | ignore |
  | 3 | `0x8` | PINRequired | pairing flow (airplay.md §3) |
  | 6 | `0x40` | SupportsAirPlayFromCloud | ignore |
  | 7 | `0x80` | PasswordRequired | ask for password |
  | 9 | `0x200` | OneTimePairingRequired | on-screen code pairing |
  | 10 | `0x400` | DeviceWasSetupForHKAccessControl | see `acl` |
  | 11 | `0x800` | DeviceSupportsRelay | ignore |
  | **17** | **`0x20000`** | **ReceiverSessionIsActive**: "Set when Apple TV is receiving anything via AirPlay" | **busy signal** |

  shairport-sync clears bit 17 when a session ends and calls `mdns_update_service_records()` (so the TXT is
  re-announced), but leaves the "set" line commented out (`// config.airplay_statusflags |= (1 << 17)`), i.e. it does
  not set it itself (VERIFIED). Whether the **Philips** TV (and Samsung's AirPlay) sets bit 17 is **UNKNOWN**:
  compare `flags` before and during an AirPlay session from an iPhone. Bit 17 only covers AirPlay sessions, not "the
  TV is playing Netflix".
- **`deviceid`** = `AA:BB:CC:DD:EE:FF`. On third-party TVs it is the TV's network MAC: Home Assistant's Samsung
  integration takes `format_mac(properties["deviceid"])` as the TV's MAC (`samsungtv/config_flow.py`
  `async_step_zeroconf`, VERIFIED). tvOS 18+ Apple TVs no longer publish it (airplay.md §1.1).
- **`manufacturer`** TXT key exists on Samsung's AirPlay (Home Assistant `samsungtv/manifest.json` matches
  `_airplay._tcp.local.` with `properties.manufacturer = "samsung*"`, VERIFIED). Likely on other licensees (LIKELY).
  Use with `model` to label the device and to recognise "AirPlay on a Samsung" for merging.
- **`_raop` instance name** `MAC@Name`, e.g. `A1B2C3D4E5F6@Salon`: the hex before `@` is `deviceid` without colons
  (LIKELY; pyatv matches the two services this way). For Allcast, `_raop` adds nothing for TVs except confirming the
  same device; for speakers it is the music path (airplay.md §5).
- **Idle vs in use**: bit 17 (if set by the TV) is the only passive signal. Active alternative: `GET /info` gives the
  same `statusFlags` (airplay.md §1.3). No AirPlay field reports TV power state.

### 2.3 Other types worth asking in the same query

| type | why | status |
|---|---|---|
| `_androidtvremote2._tcp` | marks Android TV/Google TV, `bt` MAC (above) | VERIFIED |
| `_spotify-connect._tcp` | only says the Spotify app/ZeroConf is present; no state | LIKELY; low value, skip |
| `_fbx-api._tcp` | the **Freebox Server** (gateway) advertises its API; lets Allcast recognise the box at that IP and never list it as a TV | LIKELY (Freebox OS SDK, https://dev.freebox.fr/sdk/os/ ; to confirm on the owner's network) |
| DLNA | no DNS-SD type in practice; DLNA uses SSDP | LIKELY |

---

## 3. SSDP / UPnP

M-SEARCH format, MX rules, retransmission, response headers and the description XML: `dlna-browser.md` §1.2–1.3.
Additions:

### 3.1 ST values to send (one datagram each, repeated 2–3×)

| ST | finds | status |
|---|---|---|
| `urn:schemas-upnp-org:device:MediaRenderer:1` | DLNA renderers (also :2/:3, UDA version rule) | VERIFIED (dlna-browser.md) |
| `urn:dial-multiscreen-org:service:dial:1` | DIAL servers (YouTube/Netflix launch). Most Cast devices and Samsung/LG TVs. Response `LOCATION`; `GET LOCATION` returns header `Application-URL`; `GET <Application-URL><AppName>` returns XML `<state>running|stopped</state>` | LIKELY (DIAL 2.x spec, https://github.com/Netflix/dial-reference). Use only as a state hint (§8.3) |
| `urn:samsung.com:device:RemoteControlReceiver:1` | Samsung Tizen TVs (Home Assistant's `samsungtv` SSDP matcher) | VERIFIED (`samsungtv/manifest.json`) |
| `urn:samsung.com:service:MainTVAgent2:1` | older Samsung TVs | VERIFIED (same manifest) |
| `ssdp:all` | debug screen only (floods the network) | — |
| `upnp:rootdevice` | not needed | — |

### 3.2 NOTIFY (passive, needs the MulticastLock; UDA 1.1 §1.2, VERIFIED, https://openconnectivity.org/upnp-specs/UPnP-arch-DeviceArchitecture-v1.1.pdf)

Socket bound to **1900** with `SO_REUSEADDR`, joined to 239.255.255.250 on the Wi-Fi interface.
```
NOTIFY * HTTP/1.1
HOST: 239.255.255.250:1900
CACHE-CONTROL: max-age=1800
LOCATION: http://192.168.1.20:9197/dmr
NT: urn:schemas-upnp-org:device:MediaRenderer:1
NTS: ssdp:alive            (or ssdp:byebye, or ssdp:update)
SERVER: ...
USN: uuid:<UDN>::urn:schemas-upnp-org:device:MediaRenderer:1
BOOTID.UPNP.ORG: 17        (UDA 1.1 devices)
```
- `max-age` SHOULD be ≥ 1800 s; devices re-send alive before half of it elapses. **Expire an entry after max-age**
  without a new alive or search reply.
- `ssdp:byebye` (no `LOCATION`, no `CACHE-CONTROL`) when a device leaves properly. TVs cut by mains power or deep
  standby send nothing: rely on expiry, and on an active check before ranking a stale device high.
- A changed `BOOTID.UPNP.ORG` means the device rebooted: re-fetch the description.

### 3.3 Description fields used by Allcast

`friendlyName`, `manufacturer`, `modelName`, `modelNumber`, `UDN`, `deviceType`, `iconList`,
`serviceList/service/{serviceType,controlURL,eventSubURL}`, embedded `deviceList` (dlna-browser.md §1.3). Samsung
renderers name themselves `[TV] <name>`: strip the `[TV] ` prefix for display (LIKELY; the same prefix appears in the
REST `name`, §4).

### 3.4 Idle/busy for DLNA renderers

- `AVTransport#GetTransportInfo(InstanceID=0)` → `CurrentTransportState` ∈ `STOPPED`, `PLAYING`, `TRANSITIONING`,
  `PAUSED_PLAYBACK`, `PAUSED_RECORDING`, `RECORDING`, `NO_MEDIA_PRESENT`; `CurrentTransportStatus` `OK` /
  `ERROR_OCCURRED` (AVTransport:1 §2.2.1, VERIFIED, https://upnp.org/specs/av/UPnP-av-AVTransport-v1-Service.pdf).
  **Idle = `STOPPED` or `NO_MEDIA_PRESENT`.** `PLAYING`/`PAUSED_PLAYBACK` means another DLNA controller is using the
  renderer. It says nothing about the TV's own apps or tuner: a Samsung watching TV is `NO_MEDIA_PRESENT` (LIKELY).
- `GetMediaInfo` → `CurrentURI` tells whether the content is ours (compare with our server URL).
- One SOAP call per renderer, 1.5 s timeout, only when the list is shown; or GENA `LastChange` if already subscribed.
- `RenderingControl` gives volume/mute only, not power.

### 3.5 Freebox specifics (owner's network)

- The **Freebox Server** (gateway, usually `192.168.1.254` / `mafreebox.freebox.fr`) exposes UPnP AV **MediaServer**
  and IGD, not a renderer (LIKELY). It must never be listed as a target.
- The **Freebox Player** historically had an AirPlay receiver and an optional "UPnP rendering server" in the
  AirMedia app (port 54243 on the Delta per https://github.com/securechicken/homebridge-freebox-player-delta), with
  bug reports of broken DLNA rendering on the Pop (https://dev.freebox.fr/bugs/task/8199). On the **Pop** (Android
  TV), which of Cast, AirPlay/AirMedia and a DLNA renderer it advertises is **UNKNOWN**: run the debug enumeration
  (`_services._dns-sd._udp` + `ssdp:all`) on the owner's network first.

---

## 4. Samsung Tizen

### 4.1 REST `GET http://<ip>:8001/api/v2/` (HTTPS variant `https://<ip>:8002/api/v2/`)

URL scheme from samsungtvws `connection._format_rest_url` (`path=f"/api/v2/{route}"`, VERIFIED,
https://github.com/xchwarze/samsung-tv-ws-api). No token, no pairing: Home Assistant calls it before any pairing to
get the model, MAC and power state (`samsungtv/bridge.py` `async_get_device_info`, `async_is_on`, VERIFIED).

Response (2023 QN90C, posted on https://community.openhab.org/t/samsung-tv-binding-beta/130551?page=18; field list
matches Home Assistant's fixtures; **all values are strings**):
```json
{
  "device": {
    "FrameTVSupport": "false", "GamePadSupport": "true", "ImeSyncedSupport": "true",
    "Language": "en_US", "OS": "Tizen", "PowerState": "on", "TokenAuthSupport": "true",
    "VoiceSupport": "true", "WallScreenRatio": "-1", "WallService": "false",
    "countryCode": "CA", "description": "Samsung DTV RCR", "developerIP": "0.0.0.0", "developerMode": "0",
    "duid": "uuid:…", "firmwareVersion": "Unknown", "id": "uuid:…", "ip": "192.168.1.93",
    "model": "23_PONTUSM_QTV", "modelName": "QN50QN90CAFXZC", "name": "Samsung QN90CA 50",
    "networkType": "wireless", "resolution": "3840x2160", "smartHubAgreement": "true",
    "ssid": "a0:40:a0:7d:e0:26", "type": "Samsung SmartTV", "udn": "uuid:…", "wifiMac": "BC:45:5B:AE:0A:4C"
  },
  "id": "uuid:…", "isSupport": "{\"…\":\"true\", …}", "name": "Samsung QN90CA 50", "remote": "1.0",
  "type": "Samsung SmartTV", "uri": "http://192.168.1.93:8001/api/v2/", "version": "2.0.25"
}
```
- `PowerState`: `"on"`; other value(s) when the panel is off but the network is up, e.g. `"standby"` (Home Assistant
  treats anything ≠ `"on"` as off: `info["device"]["PowerState"] == "on"`, VERIFIED). The exact string is LIKELY
  `standby`. Absent on older models (2016–2017) and reported missing after some firmware updates (Home Assistant
  falls back to a WebSocket check; https://community.hubitat.com/t/release-samsung-tv-remote-2016-and-later-tvs/166829).
- `wifiMac`: the TV's MAC (Home Assistant `mac_from_device_info`, VERIFIED). Present even on wired sets
  (`networkType: "wired"` fixture has it, VERIFIED). **Best cross-protocol key for Samsung.**
- `ssid` holds the access point's **BSSID**, not the SSID (forum observation above). This is interesting for
  "same access point as the phone" (§9.3), LIKELY.
- `TokenAuthSupport: "true"` means remote control over WebSocket 8002 needs an on-screen accept; irrelevant for
  discovery.
- `udn`/`id`: Home Assistant treats REST `udn` (else `id`) as the same identifier as the SSDP UDN of the TV
  (`_strip_uuid(dev_info.get("udn", info["id"]))`, VERIFIED). Whether the **MediaRenderer** sub-device has the same
  UDN is UNKNOWN (HA stores the RenderingControl and MainTVAgent locations separately). Merge by IP and `wifiMac`.
- Older H/J (2014–2015) models need encrypted pairing on port 8000 for control; their REST answer still works
  (`model_requires_encryption`, VERIFIED). Not relevant to casting.
- In deep standby the TV may stop answering entirely (Samsung support: some 2017–2018 models appear offline in
  SmartThings when off, https://www.samsung.com/au/support/apps-services/my-samsung-tv-is-connected-to-smartthings-but-appears-offline-when-i-power-off-the-tv/).

### 4.2 What a Samsung TV accepts from a phone

| path | support | status |
|---|---|---|
| DLNA MediaRenderer (SSDP, `[TV] …`) | all Tizen TVs | VERIFIED as advertised (HA matches Samsung `RenderingControl:1`); behaviour per model in dlna-browser.md |
| DIAL (YouTube, Netflix…) | yes | LIKELY |
| AirPlay 2 (`_airplay._tcp`, `manufacturer=Samsung`) | 2018+ models | VERIFIED presence (HA manifest); model range LIKELY (Apple/Samsung marketing) |
| Google Cast (`_googlecast._tcp`) | rolled out by firmware in 2026 to 2024–2026 models (some 2023), built in on 2026 models | LIKELY (Samsung "Connect phone" page https://www.samsung.com/in/tvs/smart-tv/connect-your-phone/ ; 9to5Google 2026-04-02, https://9to5google.com/2026/04/02/google-cast-support-rolling-out-to-samsung-tvs-and-not-just-the-newest-ones/) |
| Miracast (Wi-Fi Direct sink, "Screen Mirroring") | yes | LIKELY |

So one Samsung TV can appear four to five times (Cast, AirPlay, DLNA, REST, Wi-Fi Direct): merging (§6) is
mandatory, and for the owner's set the protocol order is decided by capability, not by the user (`docs/PLAN.md`
`ProtocolRanker`).

---

## 5. Wi-Fi Direct (Miracast sinks)

APIs, device types and R2 fields: `android-platform.md` §8.2. Additions:

- **Permissions** (VERIFIED, https://developer.android.com/develop/connectivity/wifi/wifi-permissions):
  `discoverPeers()` and `requestPeers()` need `NEARBY_WIFI_DEVICES` on targetSdk 33+ (declare
  `usesPermissionFlags="neverForLocation"`) and `ACCESS_FINE_LOCATION` on API 31/32 (declare it with
  `maxSdkVersion="32"`). Both are in the **Nearby devices** group with `ACCESS_LOCAL_NETWORK`, one dialog.
  Location services must be on for P2P scans on 31/32 (LIKELY).
- **`WifiP2pDevice` has no RSSI.** Public members: `deviceName`, `deviceAddress`, `primaryDeviceType`,
  `secondaryDeviceType`, `status`, `wpsConfigMethodsSupported`, `deviceCapability`, `groupCapability`, `getWfdInfo()`,
  `getVendorElements()` (33), `getIpAddress()` (35), `getInterfaceMacAddress()`… and no signal level
  (`packages/modules/Wifi/framework/java/android/net/wifi/p2p/WifiP2pDevice.java`, VERIFIED).
- **State signal:** `WifiP2pWfdInfo.isSessionAvailable()` = the sink accepts a new session now (WFD IE "session
  available" bit). `false` while another phone mirrors to it (LIKELY by spec semantics). `status`
  (`AVAILABLE`, `CONNECTED`, `INVITED`, `FAILED`, `UNAVAILABLE`) is relative to *our* phone.
- **Device type** `7-0050F204-1` (WPS category 7 Display) for TVs; `primaryDeviceType` is the fallback when
  `getWfdInfo()` is null (android-platform.md §8.2).
- **Impact on the phone's Wi-Fi.** `p2p_find` "run[s] a single full scan in the beginning and then scan[s] only
  social channels" (1, 6, 11), alternating search and listen states (wpa_supplicant `README-P2P`, VERIFIED,
  https://git.w1.fi/cgit/hostap/plain/wpa_supplicant/README-P2P). Off-channel time reduces throughput and adds
  latency on the current link (LIKELY). **Never run P2P discovery during a cast session.** Run it for 10–15 s when
  the list opens, then `stopPeerDiscovery()`.
- **Addresses.** `deviceAddress` is the P2P device address. On many sinks it is the Wi-Fi MAC with the
  locally-administered bit (`0x02` in the first octet) set or otherwise derived; Android-based sinks randomise it
  (LIKELY). It is not a reliable link to the LAN MAC (§6).

---

## 6. Merging one physical TV seen through several protocols

### 6.1 Identifiers each protocol gives

| source | identifier | scope | stable across DHCP/reboot |
|---|---|---|---|
| Cast TXT `id` | 32 hex | Cast only (groups have their own id) | yes (VERIFIED as unique ID) |
| UPnP `UDN` | `uuid:…` | per UPnP device; a TV can have several root devices with different UDNs | yes (UDA) |
| AirPlay `deviceid` | MAC | the TV's network MAC on third-party TVs | yes, except tvOS 18+ (not published) |
| `_raop` name prefix | MAC (hex, no colons) | same as `deviceid` | yes |
| Samsung REST `wifiMac` | MAC | the TV | yes |
| Android TV `bt` | MAC | the Android TV device | yes (which interface: UNKNOWN) |
| IPv4 address | — | one network | no (DHCP), but stable within a session |
| P2P `deviceAddress` | MAC-like | Wi-Fi Direct only | often randomised or derived |
| friendly name | `fn`, `friendlyName`, `[TV] name`, AirPlay instance name, P2P `deviceName` | user-set | no |

ARP lookup (IP → MAC) is not available to apps: `/proc/net/arp` is blocked since Android 10 (VERIFIED,
https://developer.android.com/about/versions/10/privacy/changes#proc-net-filesystem). So a MAC is known only when a
protocol publishes it.

### 6.2 Merge algorithm (deterministic, re-run on every change)

1. Build **endpoints** (one per protocol instance): `{protocol, address, port, perProtocolId, mac?, name, model, state, lastSeen}`.
2. Normalise MACs (upper-case, colons). Union endpoints that share a **MAC** (after clearing the
   locally-administered bit on *both* sides only when comparing a P2P address; never for LAN MACs).
3. Union endpoints that share an **IPv4 address on the same Wi-Fi network**, except:
   - Cast **groups** (`ca` bit 5 or port ≠ 8009): never merged, and in practice hidden;
   - the **gateway IP** (`LinkProperties` default route) and anything advertising `_fbx-api._tcp`: the Freebox
     Server is never a TV;
   - endpoints whose model/manufacturer clearly disagree (rare: a NAS or Kodi box at a reused IP after DHCP churn):
     keep the newer one.
4. Wi-Fi Direct sinks have no IP before connection: attach a P2P endpoint to an existing device only if its
   `deviceName` equals (after stripping `[TV] `, case-folded) the device's friendly name. Otherwise show it as its own
   "Miracast" device.
5. Display name: Cast `fn` > Samsung REST `name` > UPnP `friendlyName` (strip `[TV] `) > AirPlay instance name >
   P2P `deviceName`.

### 6.3 Pitfalls

- **TV + dongle.** A TV with a Chromecast/Fire TV plugged in is two devices (two IPs). They cannot be merged reliably;
  show both, the dongle by its own name. (A Cast dongle's `isActiveInput` tells whether the TV shows it, §8.1.)
- **Several services on one IP that are one device**: Android TV with Cast + Kodi/BubbleUPnP renderer + AirPlay
  receiver app (e.g. Freebox AirMedia): correct to merge by IP.
- **Several devices behind one IP**: only Cast groups (leader IP) in practice, and a gateway with UPnP. Handled above.
- **Phone hotspot / guest Wi-Fi with client isolation**: nothing is found; show the isolation hint rather than
  "aucun appareil".
- **MAC randomisation on Android TV clients**: an Android TV may present a randomised MAC per network; it stays
  stable for that network (LIKELY), so it is still a usable key within the home.

---

## 7. Probing a manually typed IP

Run all probes **in parallel**, each with a 1.5 s connect timeout and 2 s read timeout, overall budget 4 s; report
every protocol that answered (the device then merges normally).

| order shown | probe | success means | notes |
|---|---|---|---|
| 1 | **Direct unicast mDNS** to `ip:5353`: one packet with PTR questions for `_googlecast._tcp.local`, `_airplay._tcp.local`, `_raop._tcp.local`, `_androidtvremote2._tcp.local` | full TXT (name, id, `st`, features, flags) | RFC 6762 §5.5 SHOULD answer (VERIFIED); cheapest and richest |
| 2 | **Cast**: TCP `:8009` + TLS (accept any cert), then CASTV2 `CONNECT` + `GET_STATUS` on `urn:x-cast:com.google.cast.receiver` | Cast receiver; `RECEIVER_STATUS` gives standby/active input/app | google-cast.md for framing |
| 3 | **Cast name**: `GET https://ip:8443/setup/eureka_info?params=name,device_info` then `http://ip:8008/…` | `name`, `device_info.manufacturer`, `capabilities.display_supported` | pychromecast tries HTTPS 8443 first, then HTTP 8008 (`dial._get_eureka_info`, VERIFIED); availability on Android TV/TV-built-in Cast is UNKNOWN |
| 4 | **AirPlay**: `GET http://ip:7000/info` | binary plist: `deviceID`, `features`, `statusFlags`, `model`, `name` | tvOS 26 returns 403 (airplay.md §1.3); third-party TVs LIKELY answer |
| 5 | **Samsung**: `GET http://ip:8001/api/v2/` | Samsung TV, `PowerState`, `wifiMac` | §4.1 |
| 6 | **SSDP unicast**: `M-SEARCH * HTTP/1.1` to `ip:1900`, `HOST: <ip>:1900`, `MAN: "ssdp:discover"`, `ST: urn:schemas-upnp-org:device:MediaRenderer:1`, **no MX** | `LOCATION` of the renderer | UDA 1.1 §1.3.2 defines unicast search (VERIFIED); UDA 1.0 devices may ignore it |
| 7 | (fallback) description guesses: `http://ip:9197/dmr` (Samsung), then give up | renderer description | LIKELY for Samsung; no other generic guess is reliable |

If nothing answers: distinguish "host unreachable" (TCP RST on every port → the TV is on but runs none of these),
"timeout everywhere" (off, wrong IP, or client isolation) and `EPERM` (permission). Typed IPs must be in a local range
(android-platform.md §6.1); refuse others.

---

## 8. State signals: on / idle / busy / standby

### 8.1 Google Cast

| signal | where | meaning | cost |
|---|---|---|---|
| TXT `st` | mDNS | 0 idle, 1 app running | free (passive) |
| TXT `rs` | mDNS | name of running app | free; LIKELY |
| `RECEIVER_STATUS.status.isStandBy` | CASTV2 after connect | display off/standby (from HDMI-CEC on dongles) | TLS connect |
| `RECEIVER_STATUS.status.isActiveInput` | CASTV2 | TV shows this device's HDMI input | TLS connect |
| `applications[0].appId` / `isIdleScreen` / `displayName` / `statusText` | CASTV2 | `E8C28D3C` = Backdrop (idle screen); otherwise the running app | TLS connect |

pychromecast parses exactly these (`controllers/receiver.py` `_parse_status`: `status.isActiveInput`,
`status.isStandBy`, `applications[0].appId/displayName/statusText`, VERIFIED) and defines idle as
`app_id in (None, "E8C28D3C")` or (video device and `is_active_input is False`) (`pychromecast/__init__.py`
`is_idle`, VERIFIED). Notes:
- `isStandBy`/`isActiveInput` come from CEC; a TV with **built-in** Cast (Freebox Pop is a set-top box, Android TV
  TVs, Samsung) may omit them (pychromecast defaults `isStandBy` to `True` when missing on video devices) (LIKELY).
- Opening a CASTV2 connection does **not** launch an app or wake the TV (LIKELY); still, do it only for the top few
  candidates and only while the list is visible, then close.
- **Standby advertising:** Android TV devices in standby (Freebox Pop) may keep advertising Cast and wake on
  `LAUNCH` (Cast "wake on cast" is part of Android TV's network standby) — UNKNOWN for the Pop; measure.

### 8.2 AirPlay

- `flags` bit 17 `0x20000` = AirPlay session active (§2.2). Philips/Samsung behaviour UNKNOWN.
- **Standby:** AirPlay 2 TVs (LG, Samsung, likely Philips) keep advertising while the panel is off and turn on when
  an AirPlay session starts (LIKELY; a feature of their "network standby/Quick Start" settings). TXT does not change
  between on and standby (LIKELY). So an AirPlay-only Philips cannot be classified on/standby passively: its state is
  "available" (castable, may wake up). Measure: does `GET /info` answer in standby, and does anything differ?
- **BLE**: Apple devices send an "AirPlay Target" BLE advert (type `0x09`, payload flags, seed, **IPv4 address**)
  (furiousMAC, https://github.com/furiousMAC/continuity/blob/master/messages/airplay_target.md, LIKELY). Seen from
  Apple devices; nothing suggests Philips sends it (UNKNOWN). See §9.

### 8.3 DLNA / UPnP and DIAL

- `ssdp:byebye` or max-age expiry → gone. `GetTransportInfo` → idle (`STOPPED`/`NO_MEDIA_PRESENT`) vs used by
  another controller (`PLAYING`/`PAUSED_PLAYBACK`/`TRANSITIONING`) (§3.4).
- DIAL `GET <Application-URL>YouTube` / `Netflix` → `<state>running</state>` means the TV is busy with that app
  (LIKELY). Optional.
- A DLNA renderer that still answers SSDP while the panel is off exists (TVs in network standby); UPnP has no power
  field. Combine with Samsung REST for Samsung.

### 8.4 Samsung

`PowerState` on/standby (§4.1) is the best power signal available on the owner's hardware: one HTTP GET, no pairing.

### 8.5 Miracast

`WifiP2pWfdInfo.isSessionAvailable()` (§5). A sink that is off does not answer P2P discovery (LIKELY).

### 8.6 State model for the UI and ranking

```
Unreachable  < Standby (advertising, wakeable) < Busy (another sender/app) < Idle (on, nothing playing) < InUseByAllcast
```
Derivation per device = best evidence across its endpoints, with freshness: a signal older than 2× its refresh
interval downgrades to "unknown", which ranks just below Idle (a device we just saw advertising is probably on).
Contradictions: power evidence (Samsung `PowerState`, Cast `isStandBy`) beats activity evidence.

---

## 9. "Closest TV first": what dBm can and cannot do

### 9.1 Facts

- A TV on the home Wi-Fi talks to the **access point**. The phone never receives its radio frames in a way an app
  can measure: no Android API returns the RSSI of another station on the same BSS (VERIFIED by absence: `WifiInfo`
  gives only our own link RSSI; `WifiP2pDevice` has no RSSI field, §5). Wired TVs (Freebox Player Pop is usually on
  Ethernet behind the Server) have no radio at all on the LAN side.
- **Wi-Fi scan results** (`WifiManager.getScanResults()`, `ScanResult.level` in dBm) list **access points and
  Wi-Fi Direct groups/soft-APs** only. Many Samsung TVs keep a Wi-Fi Direct group or soft-AP named like
  `DIRECT-xx-[TV] Samsung …` (LIKELY). Costs: `ACCESS_FINE_LOCATION` **even on 33+** ("Several Wi-Fi APIs require
  the ACCESS_FINE_LOCATION permission, even when your app targets Android 13 or higher … getScanResults(),
  startScan()", VERIFIED, wifi-permissions page), location services on, and `startScan()` throttled to 4 scans per
  2 minutes for a foreground app (VERIFIED, https://developer.android.com/develop/connectivity/wifi/wifi-scan). It
  contradicts Allcast's `neverForLocation` stance and the "nothing about location" promise.
- **BLE adverts** (`BLUETOOTH_SCAN`, can be `neverForLocation`, same Nearby devices group): Samsung TVs since 2017
  have BLE (Samsung support page, LIKELY that they advertise continuously, payload UNKNOWN); Apple AirPlay targets
  advertise their IPv4 address (above); Google TV/Chromecast advertise mainly during setup (LIKELY). With
  `neverForLocation`, "some BLE beacons are filtered from the scan results" (Android Bluetooth permissions doc,
  LIKELY wording). Linking a BLE advertiser to a LAN device is only reliable when the payload carries an IP or a
  MAC that a LAN protocol also reports; BLE addresses are usually random (LIKELY).
- RSSI as distance: ±10 dB swings from body blocking and walls are common (LIKELY, general radio knowledge); it can
  order "same room vs other floor" at best, not "2 m vs 4 m".

### 9.2 Recommendation to the owner (needs a decision)

Rank on **state and capability**, which are reliable, and use proximity only as a tie-breaker where a sound source
exists:

1. In use by Allcast now.
2. **Idle and on** (Cast `st=0` with fresh RECEIVER_STATUS not standby; Samsung `PowerState=on` and DLNA idle;
   Miracast session available).
3. On but **busy** with another app or sender (show « En cours : YouTube »; casting would interrupt it).
4. **Standby but wakeable** (Samsung `standby`, AirPlay TVs whose power is unknown, Cast `isStandBy=true`).
5. Seen only through Wi-Fi Direct (Miracast hand-off), then stale entries.

Within a tier: (a) better protocol fit for the chosen action (`ProtocolRanker`), (b) proximity *only* from BLE when
the advert carries the TV's IP/MAC (AirPlay Target; Samsung if its payload turns out to carry `wifiMac`, UNKNOWN),
(c) the device last used successfully by Allcast on this Wi-Fi. Point (c) is an implicit memory, not a saved device
or a user-set order, but the owner said he does not want saved devices: ask him whether "last used" is acceptable
or must go too. Do **not** use Wi-Fi scan RSSI (location permission) and do not use ping RTT (on one AP it reflects
power-save and load, not distance, LIKELY).

---

## 10. Implementation checklist (Kotlin)

- `discovery/mdns/`: `DnsMessage` (encode questions with known answers; decode with compression), `MdnsQuerier`
  (ephemeral socket, schedule 0/1/3/7/15… s, legacy unicast), `MdnsListener` (5353, MulticastLock while visible),
  `MdnsCache` (TTL, goodbye = 1 s, cache-flush), parsers `CastTxt`, `AirPlayTxt` (features `0xLO,0xHI`, flags bit 17).
- `discovery/ssdp/`: M-SEARCH ×3 per ST, NOTIFY listener on 1900, description fetch (1.5 s), max-age expiry,
  `GetTransportInfo` probe.
- `discovery/samsung/`: `GET :8001/api/v2/` for any device whose SSDP/AirPlay/Cast says Samsung, refresh every 10 s
  while visible.
- `discovery/p2p/`: 10–15 s `discoverPeers` on list open, `stopPeerDiscovery`, never during a session.
- `discovery/merge/`: union-find over endpoints (§6.2); state derivation (§8.6); ranking (§9.2).
- Network binding: every socket bound to the Wi-Fi `Network` (`network.bindSocket`), IPv4 first; re-start on
  network change (`ConnectivityManager.NetworkCallback`).
- Tests (JVM): captured mDNS packets (compressed names, multi-packet answers, goodbye), SSDP responses with odd
  header case, Samsung REST JSON (with/without `PowerState`), merge cases (Samsung ×5 endpoints, Cast group on a TV's
  IP, Freebox Server at the gateway).

## 11. Measurements to do on the owner's hardware (UNKNOWN items)

1. Freebox Player Pop: list of advertised mDNS types and SSDP devices; TXT `st`/`rs` while idle, in YouTube, while
   mirroring; does `_googlecast` stay advertised in standby; `isStandBy`/`isActiveInput` present?
2. Samsung: `PowerState` string in standby; does `:8001` answer in standby; Cast present after firmware; same MAC in
   AirPlay `deviceid` and REST `wifiMac`; MediaRenderer UDN vs REST `udn`; BLE advert payload (nRF Connect capture).
3. Philips: `_airplay` TXT on/standby/during an iPhone session (bit 17?), `GET /info` in standby.
4. Legacy unicast: do all three TVs answer queries sent from an ephemeral port? (If one does not, fall back to
   querying from the 5353 socket for that type.)

## 12. Sources

Primary code and specs:
- RFC 6762 Multicast DNS: https://www.rfc-editor.org/rfc/rfc6762 (§5.2, 5.4, 5.5, 6.7, 10, 10.2)
- RFC 6763 DNS-SD: https://www.rfc-editor.org/rfc/rfc6763 (§6, 9, 12)
- AOSP Connectivity module: `service-t/src/com/android/server/NsdService.java`,
  `framework-t/src/android/net/nsd/NsdManager.java`, `framework/src/android/net/connectivity/ConnectivityCompatChanges.java`,
  `service-t/src/com/android/server/connectivity/mdns/MdnsInterfaceSocket.java`
  (https://android.googlesource.com/platform/packages/modules/Connectivity/)
- AOSP Wi-Fi module: `framework/java/android/net/wifi/p2p/WifiP2pDevice.java`
  (https://android.googlesource.com/platform/packages/modules/Wifi/)
- Open Screen `cast/common/public/receiver_info.h/.cc`: https://chromium.googlesource.com/openscreen/
- Chromium `chrome/browser/media/router/discovery/mdns/media_sink_util.cc`,
  `components/media_router/common/providers/cast/channel/cast_device_capability.h`
- pychromecast `discovery.py`, `dial.py`, `controllers/receiver.py`, `__init__.py`, `const.py`:
  https://github.com/home-assistant-libs/pychromecast
- shairport-sync `rtsp.c`, `shairport.c`: https://github.com/mikebrady/shairport-sync
- AirPlay status flags: https://openairplay.github.io/airplay-spec/status_flags.html
- Home Assistant `samsungtv` (`bridge.py`, `config_flow.py`, `manifest.json`, tests) and `androidtv_remote`
  (`config_flow.py`): https://github.com/home-assistant/core
- samsungtvws: https://github.com/xchwarze/samsung-tv-ws-api
- UPnP Device Architecture 1.1: https://openconnectivity.org/upnp-specs/UPnP-arch-DeviceArchitecture-v1.1.pdf
- AVTransport:1: https://upnp.org/specs/av/UPnP-av-AVTransport-v1-Service.pdf
- wpa_supplicant README-P2P: https://git.w1.fi/cgit/hostap/plain/wpa_supplicant/README-P2P
- Android docs: https://developer.android.com/develop/connectivity/wifi/wifi-permissions ,
  https://developer.android.com/develop/connectivity/wifi/wifi-scan ,
  https://developer.android.com/about/versions/10/privacy/changes#proc-net-filesystem ,
  https://developer.android.com/reference/android/net/wifi/WifiManager.MulticastLock

Secondary (marked LIKELY where used): rust_cast README (https://docs.rs/crate/rust_cast/0.13.1), Spotify community
post on `rs`, openHAB forum (Samsung REST sample), Hubitat forum (missing `PowerState`), Samsung support pages,
9to5Google (Cast on Samsung), furiousMAC continuity (AirPlay Target BLE), homebridge-freebox-player-delta, Freebox bug
tracker.

---

## Skeptic review

Reviewed 2026-12-11. I took the 13 claims the implementation leans on most and tried to refute each one against the
primary source: code fetched from `main`/`master` on that day, plus official docs. Verdicts:

| # | Claim (section) | Verdict | Evidence / correction |
|---|---|---|---|
| 1 | Cast TXT `st`: `0` = idle, `1` = hosting an activity. `ca` bits 0–4 are video out, video in, audio out, audio in, dev mode; bit 5 is multizone group (§2.1) | **CONFIRMED** | Open Screen `cast/common/public/receiver_info.h`: `enum ReceiverStatus { kIdle = 0, kBusy = 1, kJoin = kBusy }` and `kHasVideoOutput = 1 << 0` … `kIsDevModeEnabled = 1 << 4`. Chromium `cast_device_capability.h`: enum `kVideoOut … kDevMode, kMultizoneGroup` (bit 5). pychromecast `const.py`: `MULTIZONE_GROUP = 1 << 5`. `id` is "128-bit integer in hexadecimal format" (`receiver_info.cc`, comment above the `unique_id` parse). `ve` must be between 2 and 99 there. |
| 2 | Cast group = SRV port ≠ 8009. pychromecast's `is_idle` and its default `isStandBy` (§2.1, §8.1) | **CONFIRMED**, with nuances | `discovery.py` `_cast_type_from_model_or_capabilities`: `if port != 8009: return CAST_TYPE_GROUP`. `__init__.py` `is_idle`: `status is None or app_id in (None, "E8C28D3C") or (cast_type == CAST_TYPE_CHROMECAST and status.is_active_input is False and not ignore_cec)`. `receiver.py`: `status_data.get("isStandBy", None if is_audio else True)`, so the `True` default applies to non-audio devices only. Read a missing `isStandBy` as "unknown", never as standby: a built-in Cast TV with no CEC would otherwise always rank as standby. |
| 3 | AirPlay `flags` bit 17 (`0x20000`) = ReceiverSessionIsActive; shairport-sync clears it but never sets it (§2.2, §8.2) | **CONFIRMED** | openairplay `status_flags.html` bit 17: "Set when Apple TV is receiving anything via AirPlay". shairport-sync `rtsp.c`: the clear calls come before `mdns_update_service_records()`, and every `|= (1 << 17)` line is commented out. The other bits in the table (2, 3, 6, 7, 9, 10, 11) match. **Format detail the report leaves out:** `flags`/`sf` are hex strings (`flags=0x%x` in shairport-sync `rtsp.c`; pyatv `airplay/utils.py` `_get_flags`: `properties.get("sf") or properties.get("flags") or "0x0"`, `int(flags, 16)`). |
| 4 | Samsung REST `device.PowerState == "on"` means on; `device.wifiMac` is the TV MAC; HA uses REST `udn` (else `id`) as the UDN (§4.1) | **CONFIRMED** | HA `samsungtv/bridge.py` `async_is_on`: it uses `PowerState` only if present (`_get_device_spec("PowerState") is not None`), otherwise it falls back to a WebSocket check, with the comment "On some TVs, opening a websocket turns on the TV". `mac_from_device_info` reads `info["device"]["wifiMac"]`. `config_flow.py:250`: `_strip_uuid(dev_info.get("udn", info["id"]))`. **Implementation note:** never fall back to opening the 8001/8002 WebSocket as a power probe; it can wake the TV. |
| 5 | NsdService always uses the Java backend on API 34+. On 13 the compat change `ENABLE_PLATFORM_MDNS_BACKEND` (270306772, `@EnabledAfter(TIRAMISU)`) applies. Legacy path: one resolve per client; `MAX_LIMIT = 200` (§1.1) | **CONFIRMED** | `NsdService.java` `isMdnsDiscoveryManagerEnabled`: `isAtLeastU() \|\| DeviceConfigUtils.isTetheringFeatureEnabled(...)`. `ConnectivityCompatChanges.java` lines 84–86 match. Legacy resolve: `if (clientInfo.mResolvedService != null) … FAILURE_ALREADY_ACTIVE` (around line 1174). `private static final int MAX_LIMIT = 200`. |
| 6 | `registerServiceInfoCallback` (live TXT and address updates) needs API 34 or T Extensions 7 (§1.1) | **CONFIRMED** (refined) | NsdManager reference: `registerServiceInfoCallback(NsdServiceInfo, …)` "Added in T Extensions 7". The `DiscoveryRequest` overload (discovery and resolve in one call) is T Extensions 22. This does not change the own-querier decision. |
| 7 | "The app needs no MulticastLock for NsdManager" (§1.1) | **REFUTED** for API 31/32 | NsdManager reference, "Wi-Fi Multicast Lock": "**Before T extensions 7** (Android 12 and below devices, and Android 13 devices that have not received the T extensions 7 update): Apps must manually acquire a `WifiManager.MulticastLock` … even when the app is in the foreground. Starting from T extensions 7: the system automatically manages multicast reception for apps in the foreground." This does not touch the recommendation (we do not use NsdManager), but the sentence is wrong on minSdk 31. |
| 8 | Legacy unicast (query from an ephemeral port): responders reply by unicast to our port, so no MulticastLock is needed (§0 #2, §1.2) | RFC text **CONFIRMED**; "works in practice" **UNCERTAIN** | RFC 6762 §6.7: the responder "MUST send a UDP response directly back … MUST repeat the query ID and the question"; the cache-flush bit "MUST NOT be set"; the TTL "SHOULD NOT be greater than ten seconds" (a SHOULD, not a hard cap). **Counter-example in AOSP:** the platform responder (`service-t/.../mdns/MdnsRecordRepository.java`, `getReply`) has **no legacy-unicast path**. It replies to the sender's address only when *every* question has the QU bit **and** the DeviceConfig flag `nsd_unicast_reply_enabled` is on (`MdnsFeatureFlags`). Otherwise it multicasts to 224.0.0.251:5353. Any receiver that advertises through Android's NsdManager answers on the group, which only the 5353 listener (MulticastLock) hears. Cast on Android TV is advertised by Google's own stack (not checked); Samsung and Philips AirPlay use their own responders (not checked). |
| 9 | `MulticastSocket(5353)` sets `SO_REUSEADDR`, so the app can bind 5353 next to the system's socket, which is a plain `MulticastSocket(port)` (§1.2) | **CONFIRMED** | Android `java.net.MulticastSocket(int)` reference: "When the socket is created the `DatagramSocket.setReuseAddress(boolean)` method is called to enable the SO_REUSEADDR socket option". The docs also say "Multiple MulticastSocket's may subscribe to a multicast group and port concurrently, and they will all receive group datagrams". `MdnsInterfaceSocket.java:69`: `mMulticastSocket = new MulticastSocket(port)`. On API 31–33 the native mdnsd also holds 5353; that coexistence is LIKELY but not checked. |
| 10 | Permissions: `discoverPeers`/`requestPeers` need `NEARBY_WIFI_DEVICES` on 33+ (`neverForLocation`), `ACCESS_FINE_LOCATION` with `maxSdkVersion=32` below that; `getScanResults`/`startScan` need FINE_LOCATION even on 33+; scans are throttled to 4 per 2 min in the foreground; `ACCESS_LOCAL_NETWORK` is in the Nearby devices group (§5, §9.1) | **CONFIRMED** | developer.android.com `wifi-permissions` (WifiP2pManager list includes `discoverPeers()` and `requestPeers()`; "Several Wi-Fi APIs require the ACCESS_FINE_LOCATION permission, even when your app targets Android 13 or higher … getScanResults(), startScan()"; single Nearby devices dialog). `wifi-scan`: "Each foreground app can scan four times in a 2-minute period", and Android 10+ also needs location services on for `getScanResults`. `privacy-and-security/local-network-permission`: `ACCESS_LOCAL_NETWORK` belongs to the NEARBY_DEVICES group, and `NEARBY_WIFI_DEVICES` "is not a replacement" for it. |
| 11 | `WifiP2pDevice` has no RSSI or signal field (§5, §9.1) | **CONFIRMED** | `packages/modules/Wifi/framework/java/android/net/wifi/p2p/WifiP2pDevice.java` (main): no `rssi`/`level` member or getter (`grep -i "rssi\|level"` finds only `SdkLevel` checks). |
| 12 | ARP lookup (`/proc/net/arp`) is blocked since Android 10, so a MAC is only known when a protocol publishes it (§6.1) | **CONFIRMED** | Android 10 privacy changes, "Restriction on access to /proc/net filesystem": "apps cannot access `/proc/net`". |
| 13 | HA reads Samsung's MAC from AirPlay `deviceid`, uses Android TV `_androidtvremote2` TXT `bt` as the ID, and matches Samsung by SSDP STs and AirPlay `manufacturer=samsung*` (§2.1, §2.2, §3.1) | **CONFIRMED** | `samsungtv/config_flow.py:578`: `format_mac(discovery_info.properties["deviceid"])`. `androidtv_remote/config_flow.py:177`: `mac := discovery_info.properties.get("bt")`. `samsungtv/manifest.json`: ST `urn:samsung.com:device:RemoteControlReceiver:1`, `urn:samsung.com:service:MainTVAgent2:1`, `RenderingControl:1` with manufacturer `Samsung`/`Samsung Electronics`, and zeroconf `_airplay._tcp.local.` with `manufacturer: "samsung*"`. Whether `bt` is the Bluetooth or the Wi-Fi MAC is still UNKNOWN, as the report says. |

Not refuted: the dBm conclusion (§0 #4, §9). No checked API gives the RSSI of another station on the same BSS. The
only dBm sources (Wi-Fi scan results) need `ACCESS_FINE_LOCATION`, and BLE adverts are not tied to a LAN device.

### Corrections to apply

1. **§1.1, MulticastLock bullet:** replace "The app needs none for NsdManager" with "From T Extensions 7 the system
   manages it for foreground apps; on Android 12/12L (and 13 without T ext 7) an NsdManager client must hold its own
   MulticastLock (NsdManager reference)".
2. **§0 #2 and §1.2, legacy unicast:** do not rely on it alone. (a) Also set the **QU bit** (`qclass 0x8001`) in the
   questions sent from the ephemeral port; this costs nothing and lets QU-honouring responders (AOSP when
   `nsd_unicast_reply_enabled` is on) reply to us. (b) Keep the 5353 listener (with the MulticastLock) running for the
   first discovery window, whatever the legacy replies are, because responders such as AOSP's `MdnsRecordRepository`
   answer non-QU queries by multicast only. (c) Read "TTLs are capped at 10 s" as "SHOULD NOT exceed 10 s"; the cache
   must not assume it.
3. **§2.2 / §10 `AirPlayTxt`:** parse `flags` (in `_airplay`) and `sf` (in `_raop`) as **hex strings** (`0x…`, base
   16), preferring `sf` then `flags` (pyatv). The same goes for `statusFlags` only when it comes from TXT; in
   `GET /info` it is a plist integer.
4. **§8.1:** a missing `isStandBy` in `RECEIVER_STATUS` means **unknown**, not standby. pychromecast's default
   `True` holds only for non-audio devices and would sink every built-in Cast TV without CEC to tier 4. Also treat
   `RECEIVER_STATUS` with no `applications` as idle (pychromecast: `app_id in (None, …)`).
5. **§4.1 / §8.4:** when `PowerState` is absent, do **not** fall back to a WebSocket probe (HA's fallback): HA's own
   comment says opening the socket can turn the TV on. Classify the TV as "available, power unknown" instead.
6. **§1.1, `registerServiceInfoCallback`:** say "T Extensions 7 (`NsdServiceInfo` overload) / T Extensions 22
   (`DiscoveryRequest` overload)" instead of "API 34, or T Extensions 7". The decision is unchanged.
7. **§11, new measurement 5:** check whether the Freebox Pop's `_googlecast` and the Philips/Samsung `_airplay`
   responders answer an ephemeral-port query (a) without the QU bit and (b) with it. Also check whether any reply
   arrives only on 224.0.0.251:5353.
