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
| 1 | Skeleton, theme and every screen on the mockup's demo content | 🛠️ in progress |
| 2 | Device discovery (mDNS, SSDP, Wi-Fi Direct, by IP address) | ⏳ |
| 3 | Google Cast: photos, videos, music | ⏳ |
| 4 | Screen capture, Google Cast mirroring, session, notification, Quick Settings tile | ⏳ |
| 5 | Web browser receiver | ⏳ |
| 6 | DLNA | ⏳ |
| 7 | AirPlay | ⏳ |
| 8 | Miracast (hand-off to the system's cast panel) | ⏳ |

Until discovery lands, the app shows the mockup's demo devices and media: nothing is sent to a TV yet.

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
