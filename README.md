# 📺 Allcast

**Your phone's screen on the TV, in two taps.**

Allcast finds the TVs and boxes on your Wi-Fi and sends them your phone's screen: the whole screen or a single app. A
photo or a video goes to the TV the same way, on the mirrored screen. You pick a TV, never a protocol: Allcast knows what each device understands (Google Cast,
AirPlay, Miracast) and picks the best way by itself.

> 🇫🇷 [Version française](README.fr.md)
>
> From the studio of [All Radio Tools](https://github.com/ToftMalone/All-Radio-Tools): same design system, same
> conventions.

---

## 🚧 Status

Allcast is being built step by step ([the plan](docs/PLAN.md)). Each step only ships what really works.

| Step | What | State |
| --- | --- | --- |
| 1 | Skeleton, theme and every screen of the mockup that the app keeps, light and dark; what the removed features left behind (code, icons, texts) cleaned up; the floating dock, the icons and the animations made exactly All Radio Tools' (icon stroke, dock shadow, squash and tab animation, cards and rows rising in, banners unfolding and folding away, page transitions, haptics, splash) | ✅ done |
| 2 | Device discovery: Google Cast and AirPlay on the Wi-Fi (a Samsung TV's own answer gives its power state), Miracast screens over Wi-Fi Direct (any WFD sink: TVs, dongles, boxes, the Xbox's Wireless Display app; never phones, printers or sources; scanned every minute, each peer seen and why it is listed or not in the technical log, once per state, a lasting scan failure once); one card per TV, its protocol not shown (in search results either): tapping it, or a search result, selects it on Home (the dock comes up with nothing selected, its close button deselects) and the card lists the TV's protocols, the one Allcast recommends marked and preselected, another one can be picked for this TV (forgotten once it is deselected); AirPlay asked directly on a Cast TV (unicast mDNS, `/info`); automatic ranking (on and free, then busy, then standby) | ✅ done, Freebox Player Pop checked on real hardware; the Philips Google TV found over AirPlay (the owner mirrors to it); the Xbox (Wireless Display app) to check |
| 3 | Casting core: local server for the screen's streams, screen and sound capture, session, notification, Quick Settings tile; when a device refuses its best protocol, its next one is tried (screen: the live protocols first, Google Cast then AirPlay's own screen mirroring, then AirPlay's 15–20 s delayed one; a protocol picked by the user goes first, the rest of the ranking after it); the connecting and screen pages name the protocol actually used; a technical log in Settings (in memory only) to copy for the developer, with what the TV fetches from the phone (or asks in vain); the screen capture survives a fallback and a quick restart; coming back to the app during a cast no longer shows a black screen for seconds: the cast's pages keep its TV while discovery finds it again, the devices found stay listed on a return to the same network, and the capture's work runs off the main thread (a capture that ends while it starts answers at once, never leaves the cast waiting); the technical log gives the time from the app's return to its first frame; while the screen is cast, a photo or a video open in a gallery app fills the TV (« Gallery photos fullscreen on the TV » in Settings, with Android's usage access to know the gallery is in front; the photo found between black bars, then shown alone); while its sound goes to the TV the phone is muted, only once the capture hears real sound and a protocol carries it (if muting also silences the capture on that phone, its lowest volume step instead), and its volume is given back when the cast ends, fails, pauses or falls back to a protocol without sound, while the capture hears only silence for 5 s (an app that forbids capture is then heard on the phone rather than nowhere), or at the next start after a crash; without the audio recording permission the screen page says the sound stays on the phone; the technical log says whether real sound or silence is captured and every mute and restore, and plainly why the phone was or was not muted (what it waited for, Do Not Disturb, a fixed volume, a refused mute, which then tries the lowest step at once); a phone volume that comes back right after the mute, or with a volume key, is muted again rather than taken for the user's; while the sound goes to the TV and the cast is not paused (by the user, a call, the lock screen or heat), the phone's volume keys and the volume panel drive the TV's volume (Google Cast's receiver volume, AirPlay's live screen in dB, as Google Cast apps do; the phone stays muted; one log line per burst of keys; checked on the computer that Android's key presses reach Allcast, and that the keys go back to the phone when the cast ends even while the TV is still answering one); "Sound sync" on the session page moves the sound against the picture from −300 to +300 ms by 20 ms, kept as an app setting: live for the sound coming later, the picture's share (sound sooner) from the next connection, not on AirPlay's delayed screen, and the page says which; a call (ringing or in progress, phone or VoIP, read from Android's audio mode: no extra permission) pauses the picture on the TV, and the end of the call resumes it a few seconds later, once the dialer no longer shows the caller (Resume during the call shows it all the same); the lock screen pauses it until the phone is unlocked (Android 15 QPR1 and later stop the capture when the phone locks: the app then says so); while the TV is lost nothing is encoded, the Wi-Fi high-performance lock is let go once the attempts are over, and the notification and the Quick Settings tile offer Reconnect (the tile also shows « Connecting… » and a tap cancels it); the notification's running time is its own chronometer, posted again only when what it shows changes; a hot phone (severe heat) gets fewer frames per second, then fewer lines (never by restarting the encoder while the picture is paused), a pause at the critical level, and its quality back a step per minute once cooled down, said on the screen page and in the technical log | ✅ done; the return during a cast, the gallery photos fullscreen, the phone's mute, the volume keys on the TV and the sound sync to check on the phone; the pause during a call, on locking, the heat steps and Reconnect from the notification and the tile to check on the phone |
| 4 | Google Cast: screen mirroring | ✅ built and tested on the computer against a simulated receiver; to check on the Freebox Player Pop; the Philips Google TV calls its receiver apps unavailable: Allcast still tries to launch them once, then falls back, with the TV's own status in the technical log; not fixed: to check on the TV (basic TV mode, Chromecast built-in, Android System WebView) |
| 5 | AirPlay: code pairing, live screen, then delayed screen | ✅ built and tested on the computer against a simulated receiver. AirPlay's own screen mirroring, live, works on the owner's Philips TV (it aims at about 0.1 s behind instead of 6 to 20 s: each picture's time carries a 100 ms lead; the delay itself not measured), on receivers that take it without Apple's FairPlay (the screen-mirroring feature, HomeKit-style pairing and no FairPlay feature: the Philips, Roku, LG and other TVs built on Apple's receiver kit); each picture is encrypted with a key from the code pairing, as the open-source sender doubletake does on a TCL Roku TV whose features differ from the Philips' by one bit; the simulated receiver decrypts and checks every picture; the phone's sound goes with it (built, not yet heard on the TV: the first try played nothing there, and the phone kept playing): uncompressed ALAC at 44.1 kHz in AirPlay's screen audio stream (PCM for a TV that lists only PCM), each packet sent with the two before it as the SETUP announces, encrypted with that stream's own key, timed on the pictures' clock and played 170 ms after capture as Apple's senders do on Wi-Fi (0.07 s after the picture), the TV's volume for the new stream set right after RECORD (asked, then sent back; −20 dB when unknown or muted), silence when "Sound on the TV" is off or the sound cannot be captured; the simulated receiver decrypts it and checks every sample, the packets' numbering and the timing announcements, a packet it says it lost is sent again, a TV that refuses the audio stream's layout gets the other one, and a TV that refuses the sound keeps the pictures; the technical log gives the codec and SETUP sent, the TV's answer and volume, and the share of packets that carried real sound; it counts as sent, not as confirmed shown, once the TV has kept the stream 3 s and asked the phone's clock (a TV that never asks it goes on with AirPlay's delayed screen); the technical log gives each step's answer (SETUPs, ports, pictures sent, their delay from capture to sending, why the TV refused it); a stop while it starts leaves nothing running; a TV that refuses it is skipped for the rest of the app's run and the cast goes on with AirPlay's delayed screen (Google Cast, when the TV has it, is tried before AirPlay). Delayed screen: on the Philips TV it connects but its play queue answers the item with "unhandledURL" (it asks the phone to fetch the URL for it) and never fetches the playlist: Allcast then sends the same stream by `/play` in the same session (a play queue that also has `/play` and fetches nothing within 5 s gets `/play` too), and gives up only if `/play` is refused, answers "unhandledURL" too or fetches nothing within 5 s either; 4 s segments and a legal live start, clean teardown, receiver reports in the technical log; a receiver that accepts the screen but whose playback position does not move within 20 s (10 s if it shows no sign of life) is stopped and the cast fails (no protocol comes after it); the delayed screen to check again on the Philips |
| 6 | Miracast: hand-off to the system's cast panel (on a Samsung, Smart View's own picker, never Google's cast settings; the technical log says what opened) | ✅ done; Smart View's picker to check on the owner's Samsung |
| 7 | Finishing and release v0.1: release notes in All Radio Tools' form, signed APK published on GitHub (the signing secret is read whatever was pasted around it, and the log says what was set aside), in-app update checked at every launch, a test makes sure of it (silent offline); the release runs the unit tests first and refuses a tag that differs from the app's version, a CI runs the tests and the debug build on every push to `main`, the GitHub Actions moved to Node 24; the messages that still said mirroring and AirPlay pairing « come in a later version » now say what really happened (the device left the network, none of its protocols receives a screen, the TV no longer waits for a code) | ✅ v0.1 published (signed with Allcast's own key); Freebox Player Pop and the Samsung/Xbox hand-off to check on the TV |
| 8 | Video quality, told as it is: each protocol sends the largest size and the highest rate that the TV says it takes, the phone's encoder makes and the settings allow, and the technical log gives what the TV allowed and what is sent. 4K only on Google Cast (the TV's answer must allow it), and offered in Settings only on a phone whose encoder makes 4K and whose screen has the lines for it (« Up to 4K when the phone and the TV allow it (Google Cast only) »; elsewhere a 4K chosen before shows and sends as 1080p); AirPlay's live screen stays at 1080p at most (H.264: Apple's senders send more only as HEVC), its delayed screen at 1080p30. « Smooth » asks 60 fps and gets it where the TV allows it (Google Cast's answer, AirPlay's `maxFPS`), else 30, as its line in Settings and on the screen page says; the encoder never gets more frames than the agreed rate (a 120 Hz screen no longer sends 120) | ✅ built and tested on the computer against the simulated receivers (a 4K 60 Hz TV over Google Cast and AirPlay); 4K and 60 fps to check on a real TV and phone |

DLNA/UPnP (former step 5) and the web-browser receiver (former step 7) were built, then removed at the owner's
request: Allcast keeps Google Cast, AirPlay and Miracast. Media casting (the Media tab with the phone's photos,
videos and music, and the remote player) was removed too, at the owner's request: Allcast casts the screen only, and
no longer asks for access to your photos and videos.

Today the app finds the screens around it and mirrors the phone's screen to them. It keeps no device in memory: no
saved devices, no history, no user-set priority. The protocol picked for a TV is kept only while it is selected.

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
