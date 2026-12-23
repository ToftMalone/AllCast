# Allcast

Android app (Kotlin, Jetpack Compose, Material 3 Expressive, minSdk 31, targetSdk 37) that casts the phone's screen,
or the photos and videos chosen in its own gallery, to a TV (Google Cast, AirPlay; Miracast through the system's cast
panel, screen only). It shares the design system and conventions of All Radio Tools (same studio).

## Where things are

- `design/maquette/`: the mockup (44 phone screens, light and dark, plus « Fondations »); `design/maquette-png/`: its
  renders at 1× (390 × 844 dp frames). `design/spec/`: the implementation spec extracted from it; `00-index.md` names
  the canonical component and text style for everything.
- `docs/PLAN.md`: the plan validated with the owner. `docs/research/`: protocol feasibility notes.
- `app/src/main/java/com/allcast/`:
  - `ui/theme/`: palettes (Rose, Neutral, dynamic), protocol colours, `Txt` text styles, `Sym` icon names, motion.
  - `ui/components/`: shared composables (one per spec component). Reuse them before writing a new one.
  - `ui/media/`, `data/MediaRepository.kt`, `capture/media/`: « Photos et vidéos » (the gallery page and its bar, the
    phone's MediaStore, the pictures sent to the TV). Everything goes through the cast core as a video stream, like the
    screen: no file is ever served or handed to the TV to play.
  - `ui/<family>/`: screens. `ui/AllcastApp.kt`: the shell (page host, container transform, dock, snackbar).
  - `MainViewModel.kt`: navigation (`Page`, `NavState`) and app state.
- `app/src/test/java/com/allcast/MockupData.kt`: the mockup's content, for the screenshot tests only, seeded through
  `MainViewModel.seed*` (test seams no screen calls).
  - `model/`, `data/`, `util/`.

## Conventions

- Texts: `values/` is English (default), `values-fr/` French. Every visible string is a resource, read with `S()` /
  `P()` (`util/Strings.kt`). Each screen family has its own `strings_<family>.xml` in both folders. French texts use
  the typographic apostrophe (’), guillemets with no-break spaces (« … »), and a no-break space before `? ! : ;`
  (` ` in XML), exactly as the mockup.
- Text styles come from `Txt` (named after `design/spec/00-index.md` §2.2), icons from `Sym` (Material Symbols
  Rounded font ligatures; add a glyph to `scripts/fetch_fonts.py`'s list and run it with `--icons`).
- Colours: `cs` (MaterialTheme.colorScheme) for app roles, `AllcastTheme.protocols[protocol]` /
  `AllcastTheme.accent` for protocol accents. Never hard-code a theme colour in a screen.
- The user picks a device first. Allcast ranks devices and recommends and preselects a protocol by fixed logic (state,
  capability, live before delayed, what failed this run); the user may pick another protocol of the selected device,
  and if it fails the core falls back to the rest of the ranking. Nothing of it is remembered across launches or
  even across selections (amnesic); there is no user-set priority.
- Allcast is amnesic: it keeps no device (no saved, favourite, renamed, recently used or typed-IP device). Only the
  app's own preferences (theme, colours…) and the cause of the last crash (on the phone, until cleared, never sent) are
  stored. Nor does it keep which photos were shown: no title, path or URI of a media goes in the journal or a log.
- Nothing leaves the local network except what a protocol itself requires. No analytics, no Google Play services.
- Never simulate a feature as if it worked: the app has no demo content. A feature that is not built yet says so.

## Checking a screen

Screenshot tests render the whole app with Robolectric in the mockups' frame and Rose palette
(`app/src/test/java/com/allcast/Screenshots.kt`, `shot()`); PNGs land in `app/build/screenshots/`. Compare with the
mockup: `python3 -I scripts/compare.py design/maquette-png/<Screen>.png app/build/screenshots/<name>.png out.png`.

```
./gradlew :app:testDebugUnitTest --tests 'com.allcast.*Screenshot*'
./gradlew :app:assembleDebug
```

## Git

- Every commit updates the status table of `README.md` and `README.fr.md` (where the project stands).

- Push to `main` only. No pull requests, no other branches.

## Release notes

Each release has its notes in `.github/release-notes/vX.Y.md`. The app shows them in the update window, and the
"Release notes" workflow copies them to the GitHub release.

- English first, then the French in an HTML comment: `<!-- fr` on its own line, the French notes, then `-->`.
- Cut into three sections, always in this order (leave out a section with nothing in it):
  - English: `### ✨ New`, `### 🐛 Bug fixes`, `### 🧰 Other`
  - French: `### ✨ Nouveautés`, `### 🐛 Résolutions de bugs`, `### 🧰 Autres`
- One emoji at the start of every point, nested points included (`  - ` for a nested point).
- Only what is in the released APK: a change pushed after the release goes in the next version's notes.
- Never create or change `.github/release-version` or publish a release unless explicitly asked: a push that changes
  it publishes a release.
