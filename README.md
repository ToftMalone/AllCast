# 📺 Allcast

**Your phone's screen, photos, videos and music on the TV, in two taps.**

Allcast finds the TVs and boxes on your Wi-Fi and sends them what you ask for: the whole screen, a single app, or a
photo, a video or a song. You pick a TV, never a protocol: Allcast knows what each device understands (Google Cast,
AirPlay, DLNA, Miracast) and picks the best way by itself. No TV at hand? Any web browser on the network can show
your screen too.

> 🇫🇷 [Version française](README.fr.md)
>
> From the studio of [All Radio Tools](https://github.com/ToftMalone/All-Radio-Tools): same design system, same
> conventions.

---

## 🚧 Status

Allcast is being built step by step ([the plan](docs/PLAN.md)). Each step only ships what really works.

| Step | What | State |
| --- | --- | --- |
| 1 | Skeleton, theme and every screen of the mockup, light and dark | ✅ done |
| 2 | Device discovery: Google Cast, AirPlay, DLNA/UPnP and Samsung TVs on the Wi-Fi, Miracast screens over Wi-Fi Direct; one card per TV, listing every protocol it answers to; AirPlay asked directly on a Cast or DLNA TV (unicast mDNS, `/info`); automatic ranking (on and free, then busy, then standby) | ✅ done, Freebox Player Pop checked on real hardware; AirPlay on the Philips Google TV to check again |
| 3 | Casting core: local media server, screen and sound capture, session, notification, Quick Settings tile; when a device refuses its best protocol, its next one is tried (screen: the live protocols first, Google Cast then AirPlay's own screen mirroring, then DLNA's live stream, then AirPlay's 15–20 s delayed one); a technical log in Settings (in memory only) to copy for the developer, with what the TV fetches from the phone (or asks in vain); the screen capture survives a fallback and a quick restart | ✅ done |
| 4 | Google Cast: photos, videos, music, then screen mirroring | ✅ built and tested on the computer against a simulated receiver; to check on the Freebox Player Pop; the Philips Google TV calls its receiver apps unavailable: Allcast still tries to launch them once, then falls back, with the TV's own status in the technical log; not fixed: to check on the TV (basic TV mode, Chromecast built-in, Android System WebView) |
| 5 | DLNA: media, then delayed screen | ✅ built and tested on the computer against a simulated renderer; photos and videos play on the Philips Google TV, but a short video takes long to start, cause not found yet: the technical log now records each of the TV's reads of the file (Range, bytes, throughput), so the next log shows where the time goes; the file is also served to the TV without a second fetch through the phone. The delayed screen plays on the Philips but 6–7 s late: its player (GStreamer playbin3, reproduced on a test bench) holds about 7 s of stream whatever the data rate, so the padding with empty packets did nothing and is gone; once the TV plays, the stream's clock now runs at half speed until the TV has caught up (video shown faster for about 12 s, without sound meanwhile), checked every second on the TV's position and stopped for good at the first sign of rebuffering, which should bring the delay to about 1.5 s; a TV that does not prove it plays within 15 s (PLAYING, and its position moving or the stream read steadily) is stopped and the cast goes on with the next protocol; the technical log gives the time from the TV's request to PLAYING, the catch-up step by step (or why it did not run), and the formats the TV says it takes, in full; to check again |
| 6 | AirPlay: code pairing, media, live screen, then delayed screen | ✅ built and tested on the computer against a simulated receiver. New, not tried on a real TV yet: AirPlay's own screen mirroring, live (it aims at about 0.1 s behind instead of 6 to 20 s: each picture's time carries a 100 ms lead; not measured on a TV), on receivers that take it without Apple's FairPlay (the screen-mirroring feature, HomeKit-style pairing and no FairPlay feature: the Philips, Roku, LG and other TVs built on Apple's receiver kit); each picture is encrypted with a key from the code pairing, as the open-source sender doubletake does on a TCL Roku TV whose features differ from the Philips' by one bit; it comes before DLNA; the simulated receiver decrypts and checks every picture; no sound on that path yet; it counts as sent, not as confirmed shown, once the TV has kept the stream 3 s and asked the phone's clock (a TV that never asks it goes on with DLNA); the technical log gives each step's answer (SETUPs, ports, pictures sent, their delay from capture to sending, why the TV refused it); a stop while it starts leaves nothing running; a TV that refuses it is skipped for the rest of the app's run and the cast goes on with DLNA. Delayed screen: on the Philips TV it connects but its play queue answers the item with "unhandledURL" (it asks the phone to fetch the URL for it) and never fetches the playlist: Allcast then sends the same stream (or file) by `/play` in the same session (a play queue that also has `/play` and fetches nothing within 5 s gets `/play` too), and gives up only if `/play` is refused, answers "unhandledURL" too or fetches nothing within 5 s either; 4 s segments and a legal live start, clean teardown, receiver reports in the technical log; a receiver that accepts the screen but whose playback position does not move within 20 s (10 s if it shows no sign of life) is stopped and the cast goes on with the next protocol (DLNA); to check again |
| 7 | Web browser receiver (QR code) | ✅ built and tested end to end in a real browser (Chromium) |
| 8 | Miracast: hand-off to the system's cast panel (done), photos and videos on the connected screen | 🛠️ |

Today the app finds the screens around it, shows your real photos, videos and music, and says plainly that casting
comes in the next version. It keeps no device in memory: no saved devices, no history, no user-set priority.

---

## 📲 Install

1. Download the latest `Allcast-vX.Y.apk` from the [Releases](https://github.com/ToftMalone/AllCast/releases) page.
2. Allow installs from this source when Android asks.
3. Later updates are offered **inside the app**: it compares its version with the latest GitHub release.

**Requirements:** Android 12 or later (API 31). The app targets Android 17.

---

## 🔒 Privacy

- No account, no analytics, no ads, no Google Play services.
- What you cast stays on your local network. The only requests that leave it are the update check (GitHub's API)
  and what a protocol itself needs.

---

## 🛠️ Build

```
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Screenshot tests render every screen in the mockup's frame (`app/build/screenshots/`);
`scripts/compare.py` puts one next to its mockup render from `design/maquette-png/`.

## 📄 License

[GPL-3.0](LICENSE)
