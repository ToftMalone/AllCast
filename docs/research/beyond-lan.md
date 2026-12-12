# Allcast: devices reachable outside the LAN (Wi-Fi Direct, Bluetooth, cable, NFC), December 2026

Scope: what a Play-store app (minSdk 31, targetSdk 37, no Google Play services) can **really** find and **really** do
with devices that are not on the phone's Wi-Fi network. LAN discovery is in `discovery.md`. BLE/Wi-Fi RSSI proximity
is in `proximity.md`. Miracast detection details are in `android-platform.md` §8, which this report extends but does
not repeat.

Markers: **VERIFIED** (primary source named), **LIKELY** (strong indirect evidence or consistent behaviour, not
tested), **UNKNOWN** (to measure on the test hardware).

API sources read for this report (AOSP `main`, December 2026):
- `packages/modules/Wifi/framework/api/current.txt` (WifiP2pManager, WifiP2pDevice, WifiManager);
- `packages/modules/Bluetooth/framework/api/current.txt` and `system-current.txt`;
- `frameworks/base/core/api/current.txt` (Settings), `core/res/AndroidManifest.xml` (protection levels);
- `frameworks/base/services/core/java/com/android/server/media/MediaRouter2ServiceImpl.java` (main, and the
  `android12/13/14-release` branches for history);
- `frameworks/support/mediarouter/.../app/SystemOutputSwitcherDialogController.java` (androidx-main);
- `androidx/media` `ExoPlayer.java` (release branch).

---

## 0. Executive summary

| Family | Discover | Action Allcast can honestly offer | Confidence |
|---|---|---|---|
| **Miracast sinks** seen as Wi-Fi Direct peers (Samsung, LG, some Sony/Philips/Hisense/TCL, Windows PCs, dongles) | `WifiP2pManager.discoverPeers` + `getWfdInfo()` / device type `7-…` | **Hand-off** to the system or OEM screen-cast UI. After the system connects, the TV is a **presentation display** that Allcast can draw on (photos, video player full screen on the TV, phone as remote) | Hand-off VERIFIED (API); Presentation over Wi-Fi Display VERIFIED (docs); OEM UI availability per brand LIKELY/UNKNOWN |
| **Wi-Fi Direct "connect then cast"** (P2P group with the TV, then DLNA/Cast/AirPlay over it) | same scan | **Do not offer** in v1. No evidence that current TVs run DLNA, Cast or AirPlay on their P2P interface; Miracast sinks expect an RTSP/WFD source and drop non-WFD clients. Keep as an experiment behind a debug flag | UNKNOWN (likely negative on 2016+ TVs) |
| **Bluetooth audio** (A2DP / LE Audio speakers, headphones, soundbars, TVs in "Sound mirroring" / BT-sink mode) | `AudioManager.getDevices(GET_DEVICES_OUTPUTS)`, `BluetoothA2dp`/`BluetoothLeAudio.getConnectedDevices`, `BluetoothAdapter.getBondedDevices`, `MediaRouter2` system routes | **Play Allcast's own media there** (`ExoPlayer.setPreferredAudioDevice`); on Android 14+ with BT permissions **switch the system media output** (`MediaRouter2.transferTo` on a system route); otherwise / for a bonded-but-disconnected device: **open the system Output Switcher** | VERIFIED (API + AOSP code); end-to-end LIKELY |
| **Auracast / LE Audio broadcast** | — | **Not possible** for a third-party app (system API, `BLUETOOTH_PRIVILEGED`). Show nothing, or point to the system "Audio sharing" if present | VERIFIED |
| **TVs seen only over BLE** (off, in standby, or on another network) | BLE scan (see `proximity.md`) | **Information only**: "À proximité, pas sur votre Wi-Fi", with a fix-it hint. No wake, no control (proprietary, undocumented) | VERIFIED that no public protocol exists for wake; Samsung BLE wake exists but is undocumented |
| **Wired external display** (USB-C DisplayPort alt mode → HDMI, USB dock, DeX, Android 16 QPR3 connected displays) | `DisplayManager.getDisplays(DISPLAY_CATEGORY_PRESENTATION)` + `DisplayListener` | **Cast media to it** with a `Presentation` (the phone stays a remote); screen mirroring is already done by the system | VERIFIED (API) |
| Chromecast **guest mode** (cast without Wi-Fi) | — | **Gone** (removed 2023); never existed on Google TV | VERIFIED |
| **NFC tap-to-cast** (Samsung Tap View), Google "tap to transfer" | — | **Not available** to third-party apps (Samsung SmartThings / Google system features) | LIKELY |

Permission moments (details §5): Bluetooth permissions (`BLUETOOTH_CONNECT` + `BLUETOOTH_SCAN`, both in
`NEARBY_DEVICES`) when the user first opens the device list (they also unlock Android 14+ system-route switching), and
`NEARBY_WIFI_DEVICES` in the same request on API 33+. Because the three share the `NEARBY_DEVICES` group with
Android 17's `ACCESS_LOCAL_NETWORK`, a single "Appareils à proximité" dialog covers LAN, Wi-Fi Direct and Bluetooth
(VERIFIED in `android-platform.md` S1). On API 31/32, Wi-Fi Direct scanning additionally needs
`ACCESS_FINE_LOCATION` **and** the location toggle: ask for it only when the user asks for Miracast devices.

---

## 1. Wi-Fi Direct (WifiP2pManager)

### 1.1 What the API gives (VERIFIED, `packages/modules/Wifi/framework/api/current.txt`)

`WifiP2pDevice` public fields and methods:
- `deviceName`, `deviceAddress` (P2P interface MAC), `primaryDeviceType`, `secondaryDeviceType` (WPS strings
  `"<category>-<OUI>-<subcategory>"`, e.g. `7-0050F204-1` = Display / Television), `status`
  (`CONNECTED=0`, `INVITED=1`, `FAILED=2`, `AVAILABLE=3`, `UNAVAILABLE=4`);
- `isGroupOwner()`, `isServiceDiscoveryCapable()`, `wpsPbcSupported()`, `wpsKeypadSupported()`,
  `wpsDisplaySupported()`;
- `getWfdInfo()` (API 30; Miracast role, RTSP port, session availability, HDCP, R2 info: see `android-platform.md`
  §8.2);
- `getVendorElements()` (API 33): the raw vendor-specific IEs the peer sent. Useful to recognise brands (Samsung,
  LG and Microsoft add their own OUI-tagged IEs; contents UNKNOWN, to capture on the Samsung TV);
- `getIpAddress()` (API 35, flagged `android_v_wifi_api`), Wi-Fi Direct R2 bootstrapping methods (flag
  `wifi_direct_r2`, API 36+).

`WifiP2pManager`: `discoverPeers`, `discoverPeersOnSocialChannels`, `discoverPeersOnSpecificFrequency`,
`requestPeers`, `stopPeerDiscovery`, `connect`, `cancelConnect`, `createGroup`, `removeGroup`,
`requestConnectionInfo`, `requestGroupInfo`, service discovery (`addServiceRequest`, `discoverServices`,
`setDnsSdResponseListeners`, `setUpnpServiceResponseListener`). All scan/connect calls carry
`@RequiresPermission(allOf={NEARBY_WIFI_DEVICES, ACCESS_FINE_LOCATION}, conditional=true)`: `NEARBY_WIFI_DEVICES`
(with `neverForLocation`) on API 33+, `ACCESS_FINE_LOCATION` on API 31/32. `setWfdInfo` requires
`CONFIGURE_WIFI_DISPLAY` (signature|knownSigner): Allcast cannot advertise itself as a Miracast source.
`WifiManager.isP2pSupported()` and `isWifiDisplayR2Supported()` are public.

Concurrency (LIKELY, standard on every phone chipset since ~2014): P2P runs alongside the infrastructure Wi-Fi
connection (STA + P2P); the phone does **not** leave its Wi-Fi. If the P2P group lands on another channel the radio
time-shares (MCC), which halves throughput on both links. Discovery scans the social channels 1/6/11 and also hurts the
current link while it runs: keep scans short (10-15 s) and only while the device sheet is open.

### 1.2 Which TVs and boxes appear as P2P peers

| Device | Appears as a P2P peer? | What it runs on that link | Confidence |
|---|---|---|---|
| **Samsung Tizen TVs** | Yes, while "Screen mirroring"/Smart View source is listening (typically always when on): name `[TV] Samsung …`, display category 7 | Miracast sink (with Samsung extensions used by Smart View). On 2012-2014 models (pre-Tizen and early Tizen, menu *Network → Wi-Fi Direct*) the link also carried AllShare/DLNA: Samsung's F-series (2013) guide connects the phone in *Wi-Fi Direct*, then sends photos with the Gallery's "Data share link". Whether 2016+ TVs still expose the DLNA renderer on the P2P interface is **UNKNOWN** | LIKELY / UNKNOWN |
| **LG webOS** ("Screen Share") | Yes when Screen Share is open | Miracast sink only | LIKELY |
| **Sony Bravia** | Older Linux and early Android TV models: Wi-Fi Direct + Miracast. Sony says Android TV / Google TV models released after 2020 do not support Screen mirroring | Miracast sink | LIKELY (Sony support article 00161193, read via search summary; the page itself refused the fetch) |
| **Philips** | Android TV and Saphi models historically had Miracast; the owner's Philips TV "only does AirPlay" | — | UNKNOWN: check whether it shows in a P2P scan |
| **Android TV / Google TV boxes** (Freebox Player Pop, Chromecast with Google TV, Google TV Streamer) | Usually **no**: Google's TV builds ship Cast, not a Miracast sink. Some OEM Android TV builds add one | — | LIKELY; **UNKNOWN for the Freebox Pop** (scan it) |
| **Chromecast** (Cast-only) | Only for the old guest-mode beacon, removed in 2023 | — | VERIFIED (§4.2) |
| **Windows 10/11 PCs** ("Projecting to this PC" / Wireless Display app) | Yes when the receiver is open: `pri_dev_type=7-0050F200-0` (category 7 with Microsoft's OUI and an undefined subcategory 0), `wfd_dev_info=0x0011` (primary sink, session available, port 7236), manufacturer Microsoft, name the PC's | Miracast sink; also MS-MICE (Miracast over the LAN, mDNS `_display._tcp`, TCP 7250) | VERIFIED (wpa_supplicant and `iw` captures: GNOME Network Displays issues 156 and 249) |
| **Xbox** (Microsoft's "Wireless Display" app) | Yes, but only while the app is open and listening (`MiracastReceiver`'s NotListening / TemporarilyDisabled states). No public capture: most likely Windows' pattern (`7-0050F200-0`, WFD primary sink, port 7236, manufacturer Microsoft, the console's name, "XboxOne" by default); WPS category 9 (Gaming, subcategory 1 Xbox) is possible but seen in no capture. Samsung Smart View lists it; Allcast before December 2026 did not (cause not settled: filter, scan window or discovery) | Miracast sink on Windows' Wireless Projection stack (Microsoft names the Xbox among the devices that run it), so also MS-MICE on the LAN | Stack VERIFIED (Microsoft docs); P2P values LIKELY; MS-MICE on the Xbox LIKELY (Hanselman's report); the real values to read from the owner's technical journal |
| **Miracast dongles** (AnyCast, Mirascreen, Microsoft Wireless Display Adapter) | Yes: Netgear PTV3000 `7-0050F204-1`; Mirascreen, Q-WH-D1 and HP's Pro Tablet Dock `8-0050F204-5` (Multimedia, media extender), WFD primary sink | Miracast sink | VERIFIED for those listed (GNOME issues 37 and 129, the AOSP Miracast wiki); Microsoft's adapter UNKNOWN |
| **Fire TV / Android-based sticks and tablets as receivers** | Yes: `10-0050F204-5` (Android's default "smartphone" type) with WFD `0x0011` (primary sink), `0x0001` while busy | Miracast sink | VERIFIED (GNOME issues 285 and 459, hostap list 2024-01) |
| **Projectors, printers, phones** | Yes; printers are category 3 with no WFD info, phones category 10 with WFD source (`0x0010`) | Filter them out | VERIFIED (WPS category list, captures) |

Allcast's rule (`Miracast.verdict`, December 2026), from the WFD role first as Android's own `WifiDisplayController`
does (it ignores the WPS category; VERIFIED in AOSP): a peer whose WFD info says primary sink (or source-or-primary
sink) is listed whatever its category, except input devices, printers, cameras, storage and network gear (2–6) and a
phone (10) that is also a source; a WFD source or secondary sink never is. With no WFD info (a third-party app cannot
turn WFD on, item 4 of the skeptic review), only a display (7), a set-top box or media extender (8-x-4/5) or a game
console (9). The technical journal writes every peer seen, with its type, WFD role, session, port, address and the
verdict, once per state, so one copy settles what the Xbox really advertises.

First recommended filter (superseded by the rule above, which also lists category 8 dongles, 9 consoles and
category-10 pure sinks such as Fire TV): keep peers whose `getWfdInfo()` is enabled with a sink role, **or** whose
`primaryDeviceType` starts with `7-` (Display), **or** `1-` (Computer) only when `wfdInfo` says sink. Do not list
phones (`10-`) or printers (`3-`).

### 1.3 "Connect then cast" over a P2P group

What an app can technically do (VERIFIED API): `connect(channel, WifiP2pConfig{deviceAddress, wps=PBC}, …)`. The
TV shows an accept prompt (PBC) or a PIN. After group formation, `requestConnectionInfo` gives the group owner IP
(`192.168.49.1` when the phone is GO, the TV's own address otherwise) and the phone gets a `p2p-wlan0-x` interface.
Plain sockets work over it.

What actually runs on the TV side once connected:
- **Miracast sinks** wait for the **source** to open RTSP (port from `wfdInfo.getControlPort()`, usually 7236) and
  negotiate WFD capabilities. A source that never sends RTSP is LIKELY dropped after a timeout, and Allcast cannot
  speak WFD as a recognised source (no `setWfdInfo`, no HDCP keys, sinks often check the source's WFD IE). Building
  our own RTSP/WFD source over the group is not reliable (see `android-platform.md` §8.1). **Not viable.**
- **DLNA over P2P**: plausible only on TVs whose renderer binds all interfaces and that keep a non-WFD client in the
  group (Samsung 2012-2014 evidence above). An SSDP M-SEARCH on the `p2p-wlan0-x` interface would show it in
  seconds. **UNKNOWN on current TVs; measure on the Samsung Tizen TV.**
- **Google Cast over P2P**: no evidence. The Cast receiver on Android TV listens on the LAN interface; guest mode
  used a beacon to *find* the device, then still needed a network path. **Not viable.**
- **AirPlay over P2P**: AirPlay's off-network mode ("peer-to-peer AirPlay") uses Apple's AWDL, which Android does not
  implement and Wi-Fi Direct does not interoperate with. **Not viable.**
- **Service discovery over P2P** (`WifiP2pDnsSdServiceRequest` / `WifiP2pUpnpServiceRequest`): the API is there,
  but no source shows a TV answering it (it is used between phones and by printers). **UNKNOWN; one 10 s probe on
  each test TV settles it.**
- **Legacy-client groups** (`DIRECT-xx-…` SSIDs some TVs and projectors broadcast, with a WPA2 passphrase on the TV
  screen): an app can join a local-only network with `WifiNetworkSpecifier` (system approval dialog). Only on phones
  where `WifiManager.isStaConcurrencyForLocalOnlyConnectionsSupported()` (API 31) is true does the phone keep its
  main Wi-Fi; elsewhere the phone loses internet. Too fragile for v1.
- **Third-party apps doing it**: no evidence found that BubbleUPnP or the "Screen Mirroring" Play apps cast over Wi-Fi
  Direct. The Play mirroring apps use DLNA/Cast/vendor protocols on the LAN, or hand off to the system cast panel.
  UNKNOWN beyond that.

Conclusion: in v1, a Wi-Fi Direct peer gets the **Miracast hand-off** only. A "Connecter puis caster" experiment
(P2P connect → SSDP probe on the P2P interface → if a renderer answers, use the normal DLNA path) can sit behind a
debug flag until the Samsung test shows whether it works. Never show it to users as a feature before that.

Unknown kept from `android-platform.md`: does Android 17's `ACCESS_LOCAL_NETWORK` gate traffic on `p2p-*`
interfaces? It is moot for Allcast. `NEARBY_WIFI_DEVICES` and `ACCESS_LOCAL_NETWORK` share `NEARBY_DEVICES`, so
granting one grants the other without a second dialog (VERIFIED, local-network-permission page).

### 1.4 Miracast: hand-off, then draw on the TV

- No third-party source API (VERIFIED, `android-platform.md` §8.1, S7). Hand-off to `Settings.ACTION_CAST_SETTINGS`
  (guarded), or explain Samsung Smart View / Xiaomi Cast (`android-platform.md` §8.3).
- **New point:** once the system has connected a Miracast sink, Android exposes it as a secondary display.
  `Presentation`'s reference says to try presentations "using an HDMI or Wifi display" (VERIFIED,
  developer.android.com/reference/android/app/Presentation). Allcast can listen with
  `DisplayManager.registerDisplayListener`. When a display with `FLAG_PRESENTATION` appears, it can show a
  `Presentation` on it: a photo slideshow, or the video full screen on the TV while the phone shows the remote. The
  `Display.getType()` constants are hidden, but `Display.getName()` usually carries the sink's name (LIKELY), so the
  card can say "Connecté via Miracast". Same code path as cable (§3.1).
- Without a Presentation, Miracast simply mirrors the phone, which the user already gets from the system.
- Pixels have no Miracast. On a phone with no system Miracast UI, show no Miracast hand-off. Keep the peer listed as
  "Visible en Wi-Fi Direct, ce téléphone ne sait pas s'y connecter", or hide it (a product decision; see §6).

---

## 2. Bluetooth

### 2.1 Listing audio outputs (VERIFIED API)

| Source | What it gives | Permission |
|---|---|---|
| `AudioManager.getDevices(GET_DEVICES_OUTPUTS)` + `AudioDeviceCallback` (API 23) | Currently **connected** outputs: `TYPE_BLUETOOTH_A2DP`, `TYPE_BLE_HEADSET`/`TYPE_BLE_SPEAKER` (API 31), `TYPE_BLE_BROADCAST` (API 33), `TYPE_HEARING_AID`, `getProductName()` | none. `getAddress()` for BT is LIKELY anonymised without `BLUETOOTH_CONNECT` |
| `BluetoothAdapter.getBondedDevices()` | All **paired** devices, name, MAC, `BluetoothClass` (major `AUDIO_VIDEO`; `AUDIO_VIDEO_LOUDSPEAKER`, `…_HEADPHONES`, `…_VIDEO_DISPLAY_AND_LOUDSPEAKER` for TVs) | `BLUETOOTH_CONNECT` |
| `BluetoothProfile` proxies `BluetoothA2dp` / `BluetoothLeAudio` / `BluetoothHearingAid`.`getConnectedDevices()` | Which bonded devices have the audio profile up | `BLUETOOTH_CONNECT` |
| `MediaRouter2` system routes (`getSystemController()`, `getRoutes()`) | Speaker, wired, each connected BT audio device as a `MediaRoute2Info` | see 2.2 |

Merge the sources by BT MAC. "Connected" comes from the profile/AudioDeviceInfo, "paired but off" from bonded minus
connected.

### 2.2 Sending audio there: three honest ways

**(a) Allcast's own playback to a chosen device, without touching the system route.**
`AudioTrack.setPreferredDevice` / `MediaPlayer.setPreferredDevice` (API 23, `AudioRouting`) and Media3
`ExoPlayer.setPreferredAudioDevice(AudioDeviceInfo)` (`@UnstableApi`, VERIFIED in `androidx/media`
`ExoPlayer.java`). The preference is a request: check `getRoutedDevice()` and `OnRoutingChangedListener` (VERIFIED,
`AudioRouting` docs). With A2DP, only the **active** A2DP device can actually be routed to. Since Android 12, routing
to one device of a type while another of the same type is active is better supported (VERIFIED,
source.android.com "Combined audio device routing"), but a non-active A2DP sink is LIKELY not reachable this way.
Good for: "Écouter cette musique sur l'enceinte JBL" when the JBL is the connected BT output while the phone stays on
its speaker for everything else. Use case: Allcast's music/video player in "local" mode.

**(b) Switch the system media output (Android 14+), like the Output Switcher does.** VERIFIED in AOSP
`MediaRouter2ServiceImpl.java` (`main`):
```java
/** Contains the list of bluetooth permissions that are required to do system routing.
 *  Alternatively, apps that hold MODIFY_AUDIO_ROUTING are also allowed to do system routing. */
private static final String[] BLUETOOTH_PERMISSIONS_FOR_SYSTEM_ROUTING =
        new String[] { Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN };
...
private boolean checkCallerHasSystemRoutingPermissions(int pid, int uid) {
    return checkCallerHasModifyAudioRoutingPermission(pid, uid)
            || checkCallerHasBluetoothPermissions(pid, uid);
}
```
With both permissions, a local `MediaRouter2` sees every system route (speaker, wired, each BT device) and may
`transferTo` one. Without them, `getSystemRoutes` returns only `DEFAULT_ROUTE`, and a transfer to another system
route fails with "MODIFY_AUDIO_ROUTING permission is required". This bluetooth-permission path exists on
`android14-release` but not on `android13-release` or `android12-release` (VERIFIED by reading the three branches).
So on API 31-33 an app cannot switch the system route. `MODIFY_AUDIO_ROUTING` is
`signature|privileged|role`, and `MEDIA_CONTENT_CONTROL` is `signature|privileged` (VERIFIED, AndroidManifest.xml).
Proxy routers (`getInstance(ctx, pkg, …)`) need `MEDIA_CONTENT_CONTROL` or `MEDIA_ROUTING_CONTROL`, so Allcast cannot
switch *another app's* output. It switches the system route, which in practice moves all media playback.
Caveat: the system routes list connected BT devices; a bonded device that is off or disconnected is LIKELY absent.

**(c) Open the system Output Switcher.** VERIFIED in androidx `SystemOutputSwitcherDialogController.showDialog`:
- API 34+: `MediaRouter2.showSystemOutputSwitcher()` (public; returns false if the app is in the background;
  overload with a `MediaSession.Token`).
- API 31-33: broadcast `com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG` to `com.android.systemui` with extra
  `package_name`, sent only if a *system* receiver resolves. Fallback: activity
  `com.android.settings.panel.action.MEDIA_OUTPUT` with extra `com.android.settings.panel.extra.PACKAGE_NAME`.
- There is **no** public `Settings.ACTION_MEDIA_OUTPUT` (absent from `core/api/current.txt` and `Settings.java` on
  `main`). Use the androidx helper rather than re-implementing the intents.
- On Pixel and Samsung, the switcher also lists bonded-but-disconnected BT devices and can connect them (LIKELY).
  That makes it the only honest path for "paired, not connected".

**Connecting a bonded A2DP device yourself:** not possible. `BluetoothA2dp.connect` is not even in `system-current.txt`
(hidden). `setActiveDevice` needs `BLUETOOTH_PRIVILEGED` + `MODIFY_PHONE_STATE`, and `setConnectionPolicy` needs
`BLUETOOTH_PRIVILEGED` (VERIFIED, Bluetooth `system-current.txt`). `BLUETOOTH_PRIVILEGED` is
`signature|privileged`. A new device can be paired with `BluetoothDevice.createBond()` (public, `BLUETOOTH_CONNECT`),
or through `CompanionDeviceManager.associate` (system chooser, no scan permission needed). After bonding, the system
usually connects audio profiles by itself (LIKELY). Simpler UX: "Associer dans les réglages Bluetooth"
(`Settings.ACTION_BLUETOOTH_SETTINGS`).

### 2.3 LE Audio / Auracast broadcast

`BluetoothLeBroadcast` and `BluetoothLeBroadcastAssistant` are in `system-current.txt` only. Their methods require
`BLUETOOTH_PRIVILEGED` (e.g. `getAllBroadcastMetadata`, `getMaximumNumberOfBroadcasts`) (VERIFIED). A third-party app
can neither start an Auracast broadcast nor act as a broadcast assistant. `BluetoothLeAudio` (unicast) has a public
read-only part (`getConnectedDevices`). The system's own "Audio sharing" (Android 15/16 on Pixel and some OEMs) is a
Settings/SystemUI feature; when it is active, `AudioManager` LIKELY shows a `TYPE_BLE_BROADCAST` output. Allcast can
reflect that it is active, not start it. **Out of scope.**

### 2.4 TVs and boxes seen over BLE but not on the Wi-Fi

What is real:
- Samsung TVs keep Bluetooth on and advertise over BLE. Samsung's power-on log has a reason "BLE – Turned on by the
  Wake up function of a BT device" (VERIFIED, Samsung support "TV powers on/off automatically"). SmartThings powers the
  TV on, gated by the TV's "Power on with Mobile" setting (VERIFIED, Samsung support). The **BLE wake protocol is
  undocumented** and specific to Samsung/SmartThings: UNKNOWN, and reverse-engineering it would breach "never simulate"
  if it is unreliable. Do not implement.
- Google TV / Chromecast BLE advertising serves setup (and the remote), not casting. Pairing a BLE remote is not
  casting.
- AirPlay receivers advertise over BLE for Apple devices only (LIKELY). No use on Android.

What Allcast can offer: list such a TV **only when it matches a device Allcast has already seen on a LAN before**
(stored identity, §6), as a dimmed card: "À proximité, mais pas sur votre Wi-Fi" + hint "Allumez le téléviseur ou
connectez-le au même réseau". An unknown BLE advertiser is noise (BLE names are often absent), so it is not listed. The
RSSI/proximity logic belongs to `proximity.md`.

### 2.5 Bluetooth permissions (VERIFIED, developer.android.com Bluetooth permissions page)

- `BLUETOOTH_SCAN` with `android:usesPermissionFlags="neverForLocation"`: no location needed on any API ≥ 31. Some BLE
  beacons are filtered from results with this flag. That is acceptable: TVs are not beacons (LIKELY).
- `BLUETOOTH_CONNECT`: bonded list, profile proxies, names, `createBond`.
- Both are needed for the Android 14+ system-route path (2.2 b).
- Both are in `NEARBY_DEVICES` with `NEARBY_WIFI_DEVICES` and `ACCESS_LOCAL_NETWORK`.

---

## 3. Other non-LAN paths

### 3.1 Cable: USB-C DisplayPort alt mode, docks, DeX, Android 16 connected displays — **real, in scope**

- `DisplayManager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)` + `registerDisplayListener`, then
  `android.app.Presentation` (public since API 17) (VERIFIED, Presentation reference). Default system behaviour on a
  phone is mirroring. A Presentation replaces the mirror on that display with Allcast's own content.
- Since Android 16 (`BAKLAVA`), `FLAG_PRESENTATION` can also be on built-in displays (foldables' outer screen)
  (VERIFIED, same page). Filter: external displays only, i.e. `Display.DEFAULT_DISPLAY` excluded and not a built-in
  rear display (check `Display.getFlags()`/name; LIKELY).
- Android 16 QPR1 brought a developer preview of desktop windowing on connected displays; it reached general
  availability with 16 QPR3 (VERIFIED, Android Developers Blog, June 2025 and March 2026). There the external display
  is an extended desktop, and Allcast could also be launched on it (`ActivityOptions.setLaunchDisplayId`).
  Presentation stays the simple path (LIKELY).
- DP alt mode hardware: Samsung Galaxy S/Note/Tab (DeX), Pixel 8 and later (LIKELY; Pixel enabled video out with a
  2023-2024 update), many Motorola/Xiaomi flagships. Budget phones (USB 2.0) have none.
- Offer: a "Câble HDMI / USB-C" device card appears **only while such a display is attached**. Actions: photos,
  videos (local player on the presentation display, audio follows the system output, i.e. HDMI), and "Écran: géré par
  Android" (no Allcast mirroring needed). Same component serves the Miracast-after-hand-off case (§1.4).

### 3.2 Chromecast guest mode / "cast without Wi-Fi" — **dead**

Guest mode (beacon over Wi-Fi + ultrasonic/BT, PIN fallback) existed only on Cast-firmware Chromecasts. It was dropped
from Google Home speakers in January 2020, and from Chromecast in 2023. Google's help page says guest mode "is no longer
supported" and guests must join the host's Wi-Fi. Chromecast with Google TV never had it (VERIFIED, 9to5Google
2023-08-23, Google support answer 6109286). It also depended on Google Play services. **Out of scope.**

### 3.3 NFC / tap-to-cast — **not available to us**

- Samsung **Tap View**: enabled in SmartThings, Galaxy phone only. Samsung pages describe NFC (The Serif) or a tap on
  the frame detected by the phone, with Bluetooth for the handshake and Smart View mirroring after it. On 2021-2025
  Samsung TVs it can wake the TV (VERIFIED as described by Samsung support pages; mechanism details LIKELY).
  Proprietary, no API.
- Google's tap-to-transfer media (Pixel ↔ Nest Hub/Pixel Tablet) relies on UWB/system media transfer, not a public
  API (LIKELY).
- What Allcast *could* do itself: write its own NFC tag ("Allcast: salon") that opens Allcast on that device. That is
  a shortcut, not a new transport. Not worth v1.

### 3.4 Others considered

- **Phone hotspot with the TV as a client:** that is a LAN (interface `ap0`/`swlan0`). It belongs to `discovery.md`.
  Whether `ACCESS_LOCAL_NETWORK` gates it is UNKNOWN (`android-platform.md` open question 2).
- **Wi-Fi Aware (NAN):** no TV or speaker implements it as a media sink (LIKELY). Skip.
- **Wired USB audio / USB-C to 3.5 mm:** a system output, handled by 2.2 (a)/(c) like BT; nothing to discover.

---

## 4. What the test hardware should tell us (measurement plan, about 1 hour)

1. P2P scan (15 s) near each TV: Freebox Player Pop, Samsung Tizen, Philips. Log `deviceName`, `deviceAddress`,
   `primaryDeviceType`, `getWfdInfo()` (null or not, from a non-WFD app), `getVendorElements()` OUIs.
2. Samsung only: `connect()` with PBC, accept on the TV, then (a) SSDP M-SEARCH on the P2P interface for
   `urn:schemas-upnp-org:device:MediaRenderer:1`, (b) `WifiP2pUpnpServiceRequest` and `WifiP2pDnsSdServiceRequest`
   before connecting, (c) how long the TV keeps the group without RTSP.
3. Compare MACs: TV's LAN MAC (from ARP, Samsung `GET http://<ip>:8001/api/v2/` field `device.wifiMac` (LIKELY
   field name), AirPlay `deviceid`), P2P `deviceAddress`, BT MAC from a BLE scan/bonding. Establish the offset or
   locally-administered-bit pattern per brand (used in §6).
4. Bluetooth: pair a speaker. Check that on Android 14+ `MediaRouter2.getRoutes()` lists it once BT permissions are
   granted and that `transferTo` switches output. On API 31-33, check that `showDialog()` opens the switcher. Check
   `ExoPlayer.setPreferredAudioDevice` with the speaker connected but not active.
5. Miracast hand-off on a Samsung phone: Smart View → Samsung TV, then verify that a `FLAG_PRESENTATION` display appears
   and a `Presentation` renders on the TV.

---

## 5. Permission moments

| Moment | Request | Why |
|---|---|---|
| First open of the device list (onboarding "Trouver vos appareils") | One request: `ACCESS_LOCAL_NETWORK` (37), `NEARBY_WIFI_DEVICES` (33+), `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`. All are `NEARBY_DEVICES`, so the user sees one dialog | LAN + P2P + BT lists, and Android 14+ audio switching |
| User taps "Afficher les écrans Miracast" on API 31/32 | `ACCESS_FINE_LOCATION`, plus prompt to turn Location on | P2P scans need it before 33 (VERIFIED, conditional `@RequiresPermission`) |
| Denied Bluetooth | Keep LAN working; BT section shows "Autoriser l'accès aux appareils à proximité" and the Output Switcher button (needs no permission) | graceful |
| Never | `ACCESS_BACKGROUND_LOCATION`, `BLUETOOTH_ADVERTISE` (Allcast does not advertise), `CHANGE_WIFI_STATE` beyond what P2P needs | — |

Manifest additions on top of `android-platform.md` §10:
```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="32" />
<uses-feature android:name="android.hardware.bluetooth" android:required="false" />
<uses-feature android:name="android.hardware.wifi.direct" android:required="false" />
```
`ACCESS_WIFI_STATE`/`CHANGE_WIFI_STATE` are already needed for P2P (normal permissions).

---

## 6. Recommendation

### 6.1 Device families Allcast lists, and the action each gets

| Card | Shown when | Primary action | Secondary |
|---|---|---|---|
| **TV/box on the LAN** (Cast, AirPlay, DLNA, browser) | LAN discovery | Cast media / mirror screen (existing) | — |
| **Écran Miracast** (Wi-Fi Direct sink) | P2P peer with WFD sink info or display category, **and** the phone has a system Miracast UI | "Recopier l'écran" → system/OEM cast UI hand-off with instructions; afterwards Allcast offers "Afficher vos photos/vidéos sur le téléviseur" via Presentation | if the same TV is also on the LAN, the Miracast entry is just one more way inside that TV's card |
| **Enceinte / casque Bluetooth** (connected) | `AudioManager` BT output present | "Écouter ici": on Android 14+ with permissions, `transferTo` its system route; else play Allcast's own media there (`setPreferredAudioDevice`) | "Autres sorties" → Output Switcher |
| **Bluetooth, associé mais déconnecté** | bonded, `AUDIO_VIDEO` class, not connected | "Connecter" → Output Switcher (or Bluetooth settings on phones where it does not list them) | — |
| **Câble HDMI / USB-C** | presentation display attached | Show photos/videos on it (Presentation) | Screen: "Déjà recopié par Android" |
| **Téléviseur connu, hors réseau** | BLE sighting matching a stored LAN identity (proximity.md) | none; hint "Allumez-le ou connectez-le à votre Wi-Fi" | — |

Not listed: Auracast, guest mode, NFC/Tap View, "connect then cast" over P2P (until §4 step 2 says it works),
unknown BLE advertisers, phones and printers seen in P2P.

Every card states the transport only as information ("Wi-Fi", "Wi-Fi Direct", "Bluetooth", "Câble"), in line with "the
user picks a device, never a protocol".

### 6.2 One device, several transports: merge rules

A physical TV may show up as: Cast/AirPlay/DLNA services on the LAN (already merged by `discovery.md`), a P2P peer, a
BLE advertiser, and a bonded BT audio sink (Samsung "Sound mirroring"). Keep **one card per physical device** with a
set of `Endpoint`s (`lan:cast`, `lan:airplay`, `lan:dlna`, `p2p`, `bt-audio`, `ble`).

Matching, from strongest to weakest:
1. **Same hardware address family.** Normalise MACs (lower-case, colon form) and compare:
   - LAN MAC (ARP/`ip neigh`, AirPlay `deviceid`, Samsung `wifiMac`) vs P2P `deviceAddress`. The P2P address is
     usually the Wi-Fi MAC with the locally-administered bit (0x02 in the first octet) set, or ±1 in the last octet
     (LIKELY, vendor-specific: confirm per brand in §4 step 3). Accept a match only on an exact pattern.
   - BT MAC vs Wi-Fi MAC: often adjacent (±1/±2 in the last octet) on combo chips (LIKELY). Treat it as a hint, not a
     proof.
2. **Vendor identifiers.** Samsung's LAN API exposes the device id and MAC. Cast exposes `id`/UUID. These only match
   other LAN endpoints. Use them to keep the stored identity stable across sessions.
3. **Name + brand + co-presence.** Normalised name equality (strip `[TV]`, `DIRECT-xx-`, trailing ` (2)`, case and
   spacing) **and** compatible brand (P2P vendor IE OUI / BT class / LAN manufacturer) **and** seen in the same scan
   window. Samsung uses the same "[TV] Samsung Q80 Series (55)" string on LAN, P2P and BT (LIKELY).
4. **Never merge** two LAN devices on name alone, nor two P2P peers, nor anything that matches several candidates. In
   doubt, show two cards. A wrong merge sends the user's photos to the wrong room's TV.

Persist the merged identity (`known_devices`: stable id, all MACs and names seen, last transport) so that a BLE-only
sighting can be shown as "known TV, off-network" and a P2P peer can join an existing card.

Card state when merged: the card's primary action follows the best available transport. LAN protocol first (per
`discovery.md`'s ranking), then Miracast hand-off, then Bluetooth audio. Other transports are listed as information,
e.g. "Aussi disponible: Miracast, Bluetooth".

### 6.3 What to tell the owner, plainly

- Allcast **can** show and use what it sees outside the Wi-Fi in four ways: Miracast screens (hand-off, then drawing
  on them), Bluetooth speakers/headphones/soundbars (play there, or switch output on Android 14+), cable-attached
  screens, and a "known TV nearby but off-network" hint.
- Allcast **cannot**: drive Miracast itself, broadcast Auracast, connect a paired speaker by itself (the system panel
  does it), wake TVs over Bluetooth, or cast to a TV over Wi-Fi Direct with Cast/AirPlay. DLNA over Wi-Fi Direct is the
  one open question, to test on the Samsung TV.

---

## 7. Sources

Primary:
- AOSP Wi-Fi API: https://android.googlesource.com/platform/packages/modules/Wifi/+/refs/heads/main/framework/api/current.txt
- AOSP Bluetooth API: https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/heads/main/framework/api/current.txt and `system-current.txt`
- AOSP `MediaRouter2ServiceImpl.java` (main, android12/13/14-release): https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/media/MediaRouter2ServiceImpl.java
- AOSP permissions: https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/res/AndroidManifest.xml
- AOSP `Settings.java`, `core/api/current.txt` (no `ACTION_MEDIA_OUTPUT`; `ACTION_CAST_SETTINGS` present)
- androidx `SystemOutputSwitcherDialogController`: https://android.googlesource.com/platform/frameworks/support/+/refs/heads/androidx-main/mediarouter/mediarouter/src/main/java/androidx/mediarouter/app/SystemOutputSwitcherDialogController.java
- Media3 `ExoPlayer.setPreferredAudioDevice`: https://github.com/androidx/media/blob/release/libraries/exoplayer/src/main/java/androidx/media3/exoplayer/ExoPlayer.java
- MediaRouter2 reference: https://developer.android.com/reference/android/media/MediaRouter2
- Presentation reference: https://developer.android.com/reference/android/app/Presentation
- AudioRouting reference: https://developer.android.com/reference/android/media/AudioRouting ; combined routing: https://source.android.com/docs/core/audio/combined-audio-routing
- Wi-Fi Direct guide: https://developer.android.com/develop/connectivity/wifi/wifi-direct
- Connected displays: https://android-developers.googleblog.com/2025/06/developer-preview-enhanced-android-desktop-experiences-connected-displays.html ; https://android-developers.googleblog.com/2026/03/android-devices-extend-seamlessly-to.html
- Local network permission (NEARBY_DEVICES pre-grant): https://developer.android.com/privacy-and-security/local-network-permission

Vendor / secondary:
- Samsung Wi-Fi Direct (TV menu, F-series photo sharing): https://www.samsung.com/in/support/tv-audio-video/how-to-share-pictures-via-wifi-direct-in-samsung-f-series-smart-tv/ ; https://www.manualslib.com/manual/619814/Samsung-Tv.html?page=38
- Samsung BLE wake / SmartThings power-on: https://www.samsung.com/au/support/tv-audio-video/tv-powers-on-off-automatically ; https://www.samsung.com/au/support/tv-audio-video/power-tv-with-the-smartthings-app/
- Samsung Tap View: https://www.samsung.com/uk/support/tv-audio-video/what-is-tap-view/ ; https://www.samsung.com/us/support/answer/ANS10005260/
- Sony, screen mirroring on Android/Google TV after 2020: https://www.sony.ca/en/electronics/support/televisions-projectors/articles/00161193 (via search summary; fetch refused)
- Chromecast guest mode removal: https://9to5google.com/2023/08/23/chromecast-guest-mode/ ; https://support.google.com/chromecast/answer/6109286
- LE Audio broadcast system APIs: https://android.googlesource.com/platform/packages/modules/Bluetooth/+/4f9d902028%5E%21/

---

## Skeptic review

Method: each claim the implementation leans on was checked against primary sources, read on 2026-12-11: AOSP
`main` API files (`packages/modules/Wifi/framework/api/current.txt`, `packages/modules/Bluetooth/framework/api/current.txt`
and `system-current.txt`, `frameworks/base/core/api/current.txt`, `core/res/AndroidManifest.xml`); AOSP service code
(`WifiP2pServiceImpl.java`, `WifiPermissionsUtil.java`, `MediaRouter2ServiceImpl.java` on `main`, `android14-release`
and `android13-release`, client `MediaRouter2.java` on `android14-release`, `BluetoothDeviceRoutesManager.java`,
`AudioManagerRouteController.java`, `WifiDisplayAdapter.java`, `frameworks/av/media/utils/ServiceUtilities.cpp`);
the Wi-Fi module `current.txt` on `android12/13/14/15-release` for API levels; androidx
`SystemOutputSwitcherDialogController.java`; Media3 `ExoPlayer.java` (`release`); developer.android.com
(`WifiP2pDevice`, `Presentation`, local-network-permission page).

| # | Claim (section) | Verdict | Evidence / correction |
|---|---|---|---|
| 1 | P2P scan and connect need `NEARBY_WIFI_DEVICES` on API 33+ and `ACCESS_FINE_LOCATION` on API 31/32 (§1.1, §5) | **CONFIRMED** | `current.txt`: `discoverPeers`, `requestPeers`, `connect`, `requestGroupInfo` carry `@RequiresPermission(allOf={NEARBY_WIFI_DEVICES, ACCESS_FINE_LOCATION}, conditional=true)`. `WifiP2pServiceImpl.getPeers()` uses `checkCanAccessWifiDirect(…, needLocationModeEnabled=true)` when the *platform* is below T, so on 31/32 the location toggle must be on too (`WifiPermissionsUtil`). Precision: `requestConnectionInfo` has no permission annotation, and `REQUEST_GROUP_INFO` passes `needLocationModeEnabled=false`. Without the permission, `requestPeers` silently returns an **empty list**, not an error, so the UI must check the permission itself. |
| 2 | "`ACCESS_WIFI_STATE`/`CHANGE_WIFI_STATE` are already needed for P2P" (§5) | **REFUTED (as an instruction)** | `WifiP2pServiceImpl.getMessenger()` calls `enforceAccessPermission()` **and** `enforceChangePermission()`, so `WifiP2pManager.initialize()` throws `SecurityException` without `CHANGE_WIFI_STATE`. `android-platform.md` §10 declares `ACCESS_WIFI_STATE` but **not** `CHANGE_WIFI_STATE`. It must be added to the manifest. |
| 3 | `getWfdInfo()` (API 30), `getVendorElements()` (API 33), `getIpAddress()` (API 35, flagged) (§1.1) | **CONFIRMED** | Wi-Fi module `current.txt`: `getWfdInfo` present on `android12-release`, `getVendorElements` first on `android13-release`, `InetAddress getIpAddress()` first on `android15-release` with `@FlaggedApi("com.android.wifi.flags.android_v_wifi_api")`. Guard each call with `Build.VERSION.SDK_INT`. |
| 4 | A non-WFD app sees peers' `wfdInfo`, which makes the "sink" filter work (§1.2, §4 step 1) | **UNCERTAIN** | Service side CONFIRMED: `getPeers()` returns `new WifiP2pDeviceList(mPeers)` unfiltered once the permission check passes (no WFD-specific stripping). Whether wpa_supplicant fills the peer's WFD sub-elements when the phone's own Wi-Fi Display is off was not verified. Keep the `primaryDeviceType` `7-` fallback, and keep §4 step 1 as the decider. |
| 5 | Allcast cannot become a Miracast source: `setWfdInfo` needs `CONFIGURE_WIFI_DISPLAY` (§1.1, §1.3) | **CONFIRMED** | `setWfdInfo` is public API but `@RequiresPermission(CONFIGURE_WIFI_DISPLAY)`, and the manifest gives `protectionLevel="signature|knownSigner"`. |
| 6 | Once the system connects a Miracast sink, it becomes a presentation display that Allcast can draw on (§1.4) | **CONFIRMED for AOSP, UNCERTAIN on OEM stacks** | `WifiDisplayAdapter` builds the device with `deviceFlags = DisplayDeviceInfo.FLAG_PRESENTATION` (plus `FLAG_SECURE` only when the sink reports HDCP). `Display.getType()`/`TYPE_WIFI` are absent from `core/api/current.txt` (hidden), and `getName()` is public: CONFIRMED. Samsung Smart View and Xiaomi Cast use their own stacks, so whether they create a display with `FLAG_PRESENTATION` stays UNKNOWN (§4 step 5). |
| 7 | `FLAG_PRESENTATION` can be on built-in displays since Android 16 (§3.1) | **CONFIRMED** | Presentation reference: "starting from `Build.VERSION_CODES.BAKLAVA`, `Display.FLAG_PRESENTATION` can now also be attached to built-in internal displays". The external-only filter is therefore required, not optional. |
| 8 | On Android 14+, `BLUETOOTH_CONNECT` + `BLUETOOTH_SCAN` let a normal app list and `transferTo` system routes. Not on 12/13 (§2.2 b) | **CONFIRMED, with an implementation correction** | `BLUETOOTH_PERMISSIONS_FOR_SYSTEM_ROUTING` and `hasSystemRoutingPermission() = mHasModifyAudioRoutingPermission \|\| mHasBluetoothRoutingPermission` exist on `android14-release` and `main`. On `android13-release` the only check is `MODIFY_AUDIO_ROUTING`. Without the permissions, `getSystemRoutes` adds only `getDefaultRoute()` (`main`). **Correction:** a local `MediaRouter2` filters `getRoutes()` by the registered `RouteDiscoveryPreference` (`filterRoutesWithIndividualPreference` keeps only routes with a preferred feature). System routes carry `FEATURE_LIVE_AUDIO` and `FEATURE_LOCAL_PLAYBACK` (`AudioManagerRouteController`, `BluetoothDeviceRoutesManager`). So Allcast must `registerRouteCallback` with a preference that includes `MediaRoute2Info.FEATURE_LIVE_AUDIO`, or the BT routes never show up. Note also that `BLUETOOTH_SCAN` is required even if Allcast never scans for this feature. |
| 9 | A bonded but disconnected BT device is absent from system routes (§2.2 b, caveat) | **CONFIRMED** (was LIKELY) | `BluetoothDeviceRoutesManager` iterates `getBondedDevices()` and adds a route only `if (device.isConnected())` and it has at least one connected audio profile. The Output Switcher (or Bluetooth settings) stays the only way to reach "paired, not connected". |
| 10 | Output Switcher: `MediaRouter2.showSystemOutputSwitcher()` on 34+, returns false in the background, "overload with a `MediaSession.Token`". On 31-33, a SystemUI broadcast with a Settings-panel fallback (§2.2 c) | **CONFIRMED, except the overload (REFUTED)** | `core/api/current.txt` has a single public `boolean showSystemOutputSwitcher()`: there is **no** public token overload. `MediaRouter2ServiceImpl.showOutputSwitcher()` returns false when `getPackageImportance(pkg) > IMPORTANCE_FOREGROUND`. androidx `showDialog()` branches: `>= UPSIDE_DOWN_CAKE` uses MR2. `>= S` sends `LAUNCH_MEDIA_OUTPUT_DIALOG` (extra `package_name`) or falls back to the R-era `com.android.settings.panel.action.MEDIA_OUTPUT`. The intents go only to system apps (`FLAG_SYSTEM`/`FLAG_UPDATED_SYSTEM_APP` check). No `ACTION_MEDIA_OUTPUT` in `core/api/current.txt`: CONFIRMED. |
| 11 | A third-party app cannot connect or activate a bonded A2DP device (§2.2) | **CONFIRMED, with a precision** | `BluetoothA2dp` in `current.txt` exposes only `getConnectedDevices`, `getConnectionState`, `getDevicesMatchingConnectionStates`, `isA2dpPlaying` (+ a privileged `getSupportedCodecTypes`). `connect` is in neither API file (hidden). `BluetoothA2dp.setConnectionPolicy` is `@SystemApi` with `BLUETOOTH_CONNECT` + `BLUETOOTH_PRIVILEGED`. The `setActiveDevice` listed in `system-current.txt` is **`BluetoothAdapter.setActiveDevice(device, profiles)`**, with `BLUETOOTH_CONNECT` + `BLUETOOTH_PRIVILEGED` + `MODIFY_PHONE_STATE`. The A2DP-level `setActiveDevice` is plain `@hide`. `BLUETOOTH_PRIVILEGED` is `signature|privileged`. `getBondedDevices` and `createBond` need `BLUETOOTH_CONNECT`. |
| 12 | Allcast cannot drive another app's route: proxy routers need `MEDIA_CONTENT_CONTROL` or `MEDIA_ROUTING_CONTROL`, and `MODIFY_AUDIO_ROUTING` is `signature\|privileged\|role` (§2.2 b) | **CONFIRMED, with a nuance** | The manifest protection levels match. `MEDIA_ROUTING_CONTROL` is `signature\|appop`, and `Settings.ACTION_REQUEST_MEDIA_ROUTING_CONTROL` is public (flagged). Its manifest comment, however, says "Only for use by role COMPANION_DEVICE_WATCH", so it is not reachable for Allcast. The conclusion stands. |
| 13 | LE Audio broadcast (Auracast) is system-only (§2.3) | **CONFIRMED** | `BluetoothLeBroadcast` and `BluetoothLeBroadcastAssistant` exist only in `system-current.txt`. `getAllBroadcastMetadata` needs `BLUETOOTH_CONNECT` + `BLUETOOTH_PRIVILEGED`, and `getMaximumNumberOfBroadcasts` needs `BLUETOOTH_PRIVILEGED`. `BluetoothLeAudio` in `current.txt` is read-only (`getConnectedDevices`, `getGroupId`, …). |
| 14 | `AudioDeviceInfo.getAddress()` for BT is anonymised without `BLUETOOTH_CONNECT` (§2.1) | **CONFIRMED on `main`; start API UNCERTAIN** | `frameworks/av/media/utils/ServiceUtilities.cpp` (`main`): `mustAnonymizeBluetoothAddressLegacy` returns `!checkBluetoothPermission(...)` for app UIDs, and Java `AudioService.anonymizeAudioDeviceAttributesList` has the same rule. The string is absent from `ServiceUtilities.cpp` on `android13/14/15-release`, so older releases may anonymise elsewhere or not at all. In every case, merging BT outputs by MAC requires `BLUETOOTH_CONNECT`. |
| 15 | `ExoPlayer.setPreferredAudioDevice` is `@UnstableApi` (§2.2 a) | **CONFIRMED** | `ExoPlayer.java` (`release`): `@UnstableApi void setPreferredAudioDevice(@Nullable AudioDeviceInfo)`. Opt in with `@OptIn(UnstableApi::class)`. |
| 16 | "Only the active A2DP device can actually be routed to" with `setPreferredDevice` (§2.2 a) | **UNCERTAIN** | No primary source found either way. Keep §4 step 4 as the test, and don't promise "Écouter ici" on a connected but non-active sink until it passes. |
| 17 | The three Nearby permissions share `NEARBY_DEVICES` with `ACCESS_LOCAL_NETWORK`, so one dialog covers all, and "granting one grants the other" (§0, §1.3, §5) | **CONFIRMED, wording corrected** | The local-network-permission page says `ACCESS_LOCAL_NETWORK` "is part of the `NEARBY_DEVICES` permission group. If a user has already granted another permission in this group … they won't be re-prompted." That means no **second dialog**. It does not mean an automatic grant: each permission must still be declared and passed to `requestPermissions()`, and checked one by one. Requesting them together in one call is the right pattern. (In the AOSP manifest these permissions show `permissionGroup="UNDEFINED"`: the grouping is applied by PermissionController, as the docs state.) |

### Corrections to apply

1. **§5 manifest:** add `<uses-permission android:name="android.permission.CHANGE_WIFI_STATE"/>`. Without it,
   `WifiP2pManager.initialize()` throws `SecurityException` (`WifiP2pServiceImpl.getMessenger` enforces
   `ACCESS_WIFI_STATE` and `CHANGE_WIFI_STATE`). Replace "already needed" with "must be declared; not in
   `android-platform.md` §10".
2. **§2.2 (b):** when using `MediaRouter2` for BT switching, register a `RouteCallback` whose `RouteDiscoveryPreference`
   includes `MediaRoute2Info.FEATURE_LIVE_AUDIO`. Otherwise the local router filters the system/BT routes out of
   `getRoutes()`.
3. **§2.2 (b) caveat:** upgrade "bonded device that is off or disconnected is LIKELY absent" to VERIFIED
   (`BluetoothDeviceRoutesManager` only adds `isConnected()` devices with a connected audio profile).
4. **§2.2 (c):** delete "overload with a `MediaSession.Token`". `MediaRouter2.showSystemOutputSwitcher()` has no
   public overload.
5. **§2.2 "Connecting a bonded A2DP device yourself":** the `setActiveDevice` in `system-current.txt` is
   `BluetoothAdapter.setActiveDevice(BluetoothDevice, int)`. `BluetoothA2dp.setActiveDevice` is `@hide`. The conclusion is
   unchanged.
6. **§1.1 / UI:** without the Nearby permission, `requestPeers` returns an empty list rather than failing. Check the
   permission before showing "Aucun écran Miracast".
7. **§1.3 / §0 / §5 wording:** "granting one grants the other" → "a later request for another permission in the
   `NEARBY_DEVICES` group is granted without a second dialog". Still declare, request and check each permission.
8. **§1.4:** keep "Presentation over Miracast" VERIFIED only for the AOSP `WifiDisplayAdapter` path. Samsung Smart View
   and other OEM stacks stay UNKNOWN until §4 step 5.
9. **§2.1:** the BT address anonymisation is VERIFIED on `main` (`ServiceUtilities.cpp`), with the start API
   UNKNOWN. State that `BLUETOOTH_CONNECT` is required for MAC-based merging (§6.2).
10. **§2.2 (b), note:** `MEDIA_ROUTING_CONTROL` is `signature|appop` with a public `ACTION_REQUEST_MEDIA_ROUTING_CONTROL`,
    but reserved to the `COMPANION_DEVICE_WATCH` role, so it is not an option for Allcast.
