# 04 · Onboarding, Réglages & system surfaces — implementation spec

Scope: **Onboarding-1** (bienvenue), **Onboarding-2** (autorisations), **Onboarding-3** (c’est prêt), **Reglages** (390 × 1980), **Notification** (Quick Settings shade + Allcast tile + persistent notification). Light and dark (`-sombre`) files were diffed line by line. For every screen in this group, the light and dark files are **structurally identical**: only colours and `href` targets (`X.dc.html` → `X-sombre.dc.html`) differ. Layout, sizes, type and animations are the same in both themes.

Sources: `design/maquette/<Name>.dc.html`, `design/maquette/<Name>-sombre.dc.html`, `design/maquette-png/<Name>(-sombre).png`, `design/maquette/canvas.json`. Tokens, shapes and base components are defined in `01-foundations-home.md` (cited below as "spec 01"). This file reuses those token names and only adds what is new.

## 0. Conventions

- 1 CSS px = 1 dp. `font-size` px = sp. `line-height` px = sp line height.
- Colour notation: `light / dark`.
- "Rendered at" = x,y of the top-left corner, then w × h, measured in headless Chrome on the frame (390 × 844, or 390 × 1980 for Reglages). These numbers are for checking the layout, not absolute positioning.
- "≈" = estimated from the PNG or inferred, not read from the HTML.
- French strings are verbatim. In this group the only no-break spaces (U+00A0) are inside the guillemets of Onboarding-3 (`« Maison »`, Kotlin `«\u00A0Maison\u00A0»`). Apostrophes are U+2019 `’`. `–` is U+2013 (en dash in device names). `·` is U+00B7. No narrow no-break space (U+202F) is used.
- Icons: every inline icon path was matched **byte for byte** against `@material-symbols/svg-400` v0.50.0 (Material Symbols **Rounded**, wght 400, GRAD 0, opsz 48 paths). "FILL 1" means only the `-fill` variant matches. "FILL 0" means only the plain variant matches. "—" means both variants have the same path.
- Every screen root is `overflow:hidden`, background **surface** `#FFF8F7 / #191113`, default text **onSurface** `#22191B / #EFDFE1`, default font Roboto Flex. Every phone screen starts with a **32 dp empty spacer** for the status bar. In Compose, use `WindowInsets.statusBars`.
- Keyframes `spin`, `spinr`, `pulse` and `blink` are declared in every file (definitions in spec 01 §1.6). In this group only `spin` and `spinr` are used. `pulse` and `blink` are declared but **unused**, so there are no live dots here.
- No element in this group has a drop shadow. The only `box-shadow` is the 1 dp inset border of the "Accordée" pill (Onboarding-2).

Designer annotations from `canvas.json` for this group:

- Section titles (`title1`): `Onboarding` (t-1) and `Système et réglages` (t-5).
- Sticky note s-5 (orange), next to Notification/Reglages: `Tuile Allcast : un appui reprend la diffusion sur la dernière TV, un appui long ouvre Allcast. Pendant une diffusion, elle affiche la TV et la notification reste jusqu’à « Arrêter ».` (canvas text; it uses ordinary spaces inside « », not NBSP).
- Artboard titles (also the HTML `<title>`): `Onboarding · bienvenue · clair/sombre`, `Onboarding · autorisations · clair/sombre`, `Onboarding · c’est prêt · clair/sombre`, `Réglages · clair/sombre` (390 × 1980), `Notification et tuile · clair/sombre`.
- In `canvas.json`, all of them except the two Notification artboards are `is_interactive: true`. Notification is a static illustration.

### 0.1 Colour roles used in this group

The Rose roles come from spec 01 §1.2. The two rows marked **new** are not used elsewhere and only appear on the Notification board.

| Role | Light | Dark | Used here for |
|---|---|---|---|
| `primary` | `#8C4A5A` | `#FFB1C1` | CTA pill, "Passer", active page dot, section headers, selected segment, switch track, filled favourite star, QS active tiles and brightness fill, notification app icon circle and "Arrêter" button, Onboarding-3 cookie |
| `onPrimary` | `#FFFFFF` | `#551D2D` | content on primary, switch thumb |
| `surface` | `#FFF8F7` | `#191113` | screen background |
| `onSurface` | `#22191B` | `#EFDFE1` | titles, row titles, back arrow |
| `onSurfaceVariant` | `#524345` | `#D7C1C4` | body text, subtitles, settings leading icons, trailing chevrons, drag handles, rank numbers, edit / outline star |
| `outlineVariant` | `#D7C1C4` | `#524345` | inactive page dots, "Accordée" pill border, gesture handle (Notification) |
| `surfaceContainerLow` | `#FCF0F1` | `#22191B` | permission rows, settings rows |
| `surfaceContainerHigh` | `#F1E4E5` | `#312829` | segmented-control track; notification "Pause" button (light only); notification card (dark only) |
| `surfaceContainerHighest` | `#EBDEE0` | `#3C3234` | "À chaque fois" tag, QS inactive tiles, brightness track; notification "Pause" button (dark only) |
| **new** `surfaceContainer` (≈ role) | `#F6EAEB` | — | QS shade background (light) |
| **new** shade background dark (≈ `surfaceContainerLowest` dark) | — | `#140C0E` | QS shade background (dark) |
| notification card | `#FFFFFF` (≈ `surfaceContainerLowest` light) | `#312829` (`surfaceContainerHigh`) | notification card |

Alpha tints:

- `rgba(47,106,62,0.12)` / `rgba(151,213,160,0.12)`: DLNA accent at 12 %, the privacy-note background (Onboarding-2). It composites to ≈ `#E6E7E1` on light surface and ≈ `#282924` on dark surface.
- `rgba(255,255,255,0.8)` / `rgba(85,29,45,0.8)`: onPrimary at 80 %, the QS active-tile secondary label. It composites to ≈ `#E8DBDE` / ≈ `#773B4B` on primary.

### 0.2 Protocol colour mapping in this group

Protocol tones (spec 01 §1.3) used here:

| Protocol | Accent / on-accent (L) | Accent / on-accent (D) | Container / on-container (L) | Container / on-container (D) | Icon in this group |
|---|---|---|---|---|---|
| Google Cast | `#3A5BA9` / `#FFFFFF` | `#B1C5FF` / `#002C71` | `#DAE2FF` / `#001946` | `#23438F` / `#DAE2FF` | `cast` FILL 1 (protocol, dongle), `tv` FILL 1 (TV device) |
| AirPlay | `#5E4DB2` / `#FFFFFF` | `#CBBEFF` / `#2F1A83` | `#E6DEFF` / `#1A0063` | `#46339A` / `#E6DEFF` | `airplay` FILL 1 |
| Miracast | `#006A6A` / `#FFFFFF` | `#80D5D4` / `#003737` | `#9CF1F0` / `#002020` | `#004F4F` / `#9CF1F0` | `connected_tv` FILL 1 |
| DLNA | `#2F6A3E` / `#FFFFFF` | `#97D5A0` / `#003919` | `#B2F1BA` / `#00210C` | `#155129` / `#B2F1BA` | `live_tv` FILL 1 (canonical name; spec 01 now uses it too) |
| Navigateur web | `#7F5700` / `#FFFFFF` | `#F8BD49` / `#432C00` | `#FFDEA6` / `#281800` | `#604100` / `#FFDEA6` | `language` (— both fills share the path) |

Where each protocol colour is used, by screen:

| Screen | Element | Colour used |
|---|---|---|
| Onboarding-1 | 4 hero shapes | **accent** fill + **on-accent** glyph: Google Cast, AirPlay, Miracast, Navigateur web. DLNA is absent. |
| Onboarding-2 | "Réseau local" icon tile | Google Cast **container / on-container**. Not a protocol meaning, just a tint. |
| Onboarding-2 | "Notifications" icon tile + "Autoriser" button | AirPlay **container / on-container** (tile). AirPlay **accent / on-accent** (button). |
| Onboarding-2 | "Capture d’écran" icon tile | Miracast **container / on-container** |
| Onboarding-2 | "Accordée" pill text, check icon; privacy-note icon and 12 % background | DLNA **accent** (green, used as a "success / safe" semantic) |
| Onboarding-3 | 5 found-device chips | the **container / on-container** of each device's protocol |
| Reglages | priority-row tiles, "Mes appareils" tiles (history, not in the app: §4) | **container / on-container** of the protocol |
| Notification | large icon (TV du salon) | Google Cast **container / on-container** |

Everything else in this group uses Rose roles (§0.1).

### 0.3 Typography inventory for this group

GSF = Google Sans Flex, RF = Roboto Flex. Token names reuse spec 01 where the style is identical. **New** tokens are marked.

| Token | Family | Size/Line | Weight | LS | Used by |
|---|---|---|---|---|---|
| **`onboardingTitle`** (new) | GSF | 36/44 | 500 | −0.5 | Onboarding-1 h1 |
| **`pageTitle`** (new) | GSF | 32/40 | 500 | 0 | "Autorisations", "C’est prêt" |
| **`topBarTitle`** (new) | GSF | 22/28 | 500 | 0 | "Réglages" |
| **`onboardingBody`** (new) | RF | 16/24 | 400 | 0 | Onboarding-1 paragraph |
| `stateBody` (spec 01) | RF | 15/22 | 400 | 0 | Onboarding-2 lead, Onboarding-3 paragraph |
| **`skipLink`** (new) | RF | 15/20 | 600 | 0 | "Passer" |
| `buttonLarge` (spec 01) | RF | 16/20 | 600 | 0 | CTA pill (Commencer / Continuer / Ouvrir l’app) |
| **`permissionTitle`** (new) | RF | 15/20 | 600 | 0 | Onboarding-2 row titles |
| **`permissionSubtitle`** (new) | RF | **12/17** | 400 | 0 | Onboarding-2 row subtitles |
| **`pillLabel`** (new) | RF | 13/18 | **700** | 0 | "Accordée", "Autoriser" |
| `badge` (spec 01) | RF | 12/16 | 700 | +0.3 | "À chaque fois" |
| `tipTitle` (spec 01) | RF | 14/20 | 600 | 0 | "Rien n’est enregistré" |
| `supporting` (spec 01) | RF | 13/18 | 400 | 0 | privacy body, settings subtitles, device subtitles, notification text |
| **`topBarSubtitle`** (new) | RF | 12/16 | 400 | 0 | "Allcast 1.0" under "Réglages" |
| `sectionHeader` (spec 01) | RF | 14/20 | 600 | 0 | settings section headers (padding differs from spec 01, see §4) |
| **`settingsTitle`** (new) | RF | 16/22 | **500** | 0 | settings row titles, protocol names, device names |
| **`segmentLabel`** (new) | RF | 14/18 | 600 | 0 | segmented-control labels |
| **`rankNumber`** (new) | RF | 14/20 | 700 | 0 | priority ranks 1–5, `tnum` |
| **`footnote`** (new) | RF | 12/18 | 400 | 0 | Reglages footer |
| **`qsDate`** (new, system) | RF | 14/20 | 500 | 0 | "Vendredi 11 décembre" |
| **`qsTileLabel`** (new, system) | RF | 14/18 | 600 | 0 | QS tile label |
| **`qsTileSubtitle`** (new, system) | RF | 12/16 | 400 | 0 | QS tile secondary label |
| **`notifHeader`** (new, system) | RF | 12/16 | 500 | 0 | "Allcast · maintenant" |
| **`notifTitle`** (new, system) | RF | 15/20 | 600 | 0 | notification title |
| **`notifAction`** (new, system) | RF | 14/20 | 600 | 0 | "Pause" / "Arrêter" |

Letter-spacing is `normal` (0) unless listed.

### 0.4 Motion in this group

| Element | Animation |
|---|---|
| Onboarding-1 · Google Cast Cookie 9 (137 dp) | `spin 24s linear infinite` (clockwise) |
| Onboarding-1 · AirPlay Clover 4 (137 dp) | `spinr 30s linear infinite` (counter-clockwise) |
| Onboarding-1 · Miracast Cookie 12 (137 dp) | `spin 36s linear infinite` (clockwise) |
| Onboarding-1 · Navigateur web Cookie 7 (137 dp) | `spinr 42s linear infinite` (counter-clockwise) |
| Onboarding-3 · primary Cookie 9 (160 dp) | `spin 30s linear infinite` (clockwise) |

Only the shape layer rotates. Glyphs stay upright. All rotations start at 0° with no delay. The mockup defines no other motion: no page transition, page-dot morph, switch or segment animation, or drag animation. For those, use M3 Expressive defaults (≈).

---

## 1. Screen: Onboarding-1 · bienvenue — `Onboarding-1(-sombre).dc.html`

**Purpose**: the first-launch welcome page. It introduces the promise (phone → big screen, any protocol) with the 4 protocol shapes.

### 1.1 Interaction map

| Element | Kind | Target |
|---|---|---|
| "Passer" (top right) | `<a>` | `Main` (`Main-sombre` in dark). Skips the whole onboarding. |
| "Commencer →" CTA | `<a>` | `Onboarding-2` (`Onboarding-2-sombre`) |

There are no other interactive elements. The page dots are decorative (`span`s).

### 1.2 Layout tree (top → bottom)

```
Root 390×844, surface
└─ Column (absolute, fills root)
   ├─ StatusBarSpacer h32
   └─ Content column  flex:1, padding 16 (top) 24 (left/right) 40 (bottom)    → content box x24…366, y48…804
      ├─ TopRow  h40, Row, justify end
      │   └─ SkipLink "Passer"  h44, padding 12×16, radius 22, margin −2 top / −8 right     rendered 295.2,46 78.8×44
      │        (no background; the radius is for the ripple. Text right edge at x 358 = 32 dp from the screen edge)
      ├─ ShapeGrid  margin-top 32, width 288, centred (auto margins), CSS grid 2 cols × 137, gap 14     rendered 51,120 288×288
      │   ├─ [r1c1] Google Cast · Cookie 9      137×137   rendered 51,120
      │   ├─ [r1c2] AirPlay · Clover 4          137×137   rendered 202,120
      │   ├─ [r2c1] Miracast · Cookie 12        137×137   rendered 51,271
      │   └─ [r2c2] Navigateur web · Cookie 7   137×137   rendered 202,271
      ├─ Spacer flex:1  (140 dp at 844)
      ├─ h1 onboardingTitle, onSurface, 2 lines       rendered 24,548 342×88
      ├─ p  onboardingBody, onSurfaceVariant, margin-top 12, 3 lines     rendered 24,648 342×72
      └─ BottomRow  margin-top 28, Row, align centre      rendered 24,748 342×56
          ├─ PageIndicator  Row gap 8, flex:1 (page 1 of 3 active)   rendered 24,772
          └─ CtaPill "Commencer" + arrow_forward   h56     rendered 190,748 176×56
```

**Shape cell** (each of the 4): a 137 × 137 box with content centred. The shape SVG (`viewBox 0 0 100 100`) is absolute, fills the box and is the only rotating layer. On top, a **52 dp** glyph sits centred and static (glyph/shape ratio 0.38).

| Cell | Shape (geometry in spec 01 §1.5) | Fill L / D | Glyph (52 dp) | Glyph colour L / D | Rotation |
|---|---|---|---|---|---|
| r1c1 | **Cookie 9** (9 bumps, one at 12 o'clock; mid 45.62, amp 4.34 of 50, as spec 01 §1.5) | `#3A5BA9` / `#B1C5FF` | `cast` FILL 1 | `#FFFFFF` / `#002C71` | `spin 24s` CW |
| r1c2 | **Clover 4** (4 circles r 30 at (30,30), (70,30), (30,70), (70,70)) | `#5E4DB2` / `#CBBEFF` | `airplay` FILL 1 | `#FFFFFF` / `#2F1A83` | `spinr 30s` CCW |
| r2c1 | **Cookie 12** (12 bumps; mid 46.29, amp 3.71) | `#006A6A` / `#80D5D4` | `connected_tv` FILL 1 | `#FFFFFF` / `#003737` | `spin 36s` CW |
| r2c2 | **Cookie 7** (7 bumps; mid 44.07, amp 5.89) | `#7F5700` / `#F8BD49` | `language` | `#FFFFFF` / `#432C00` | `spinr 42s` CCW |

Note: this shape-to-protocol pairing **differs from the Fondations board and Main** (Miracast = Cookie 7, DLNA = Cookie 12, Navigateur = Orbite). Here Miracast takes Cookie 12 and Navigateur takes Cookie 7. The speeds also differ from Main, protocol by protocol: Cast 24 s here vs 30 s on Main, AirPlay 30 s vs 40 s, Miracast 36 s CW vs 24 s CCW, Navigateur 42 s CCW (whole shape) vs the Main orbit whose dashed ring alone spins 8 s. See Open questions.

**PageIndicator** (shared by all 3 onboarding pages): Row, gap 8, vertically centred, takes the remaining width.

- Active page: pill **28 × 8**, radius 4, `primary` (`#8C4A5A / #FFB1C1`).
- Inactive page: dot **8 × 8**, radius 4, `outlineVariant` (`#D7C1C4 / #524345`).
- Order on Onboarding-1: [active, inactive, inactive] → rendered 24,772 28×8; 60,772; 76,772.

**CtaPill**: height **56**, radius **28**, background `primary`, content `onPrimary` (`#FFFFFF / #551D2D`). Padding 0 × **28**, gap **8**, content centred vertically, `white-space: nowrap`, width hugs content. Label `buttonLarge` (RF 16/20 600), then a **trailing** `arrow_forward` icon 22 dp in onPrimary. Right-aligned in the bottom row (right edge x 366). Rendered widths: Commencer 176, Continuer 158.2, Ouvrir l’app 170.3. Label rendered 218,766 90×20; arrow 316,765.

### 1.3 Typography & strings

| Element | Style | Colour L / D | Text (verbatim) |
|---|---|---|---|
| Skip link | `skipLink` RF 15/20 600 | `#8C4A5A` / `#FFB1C1` | `Passer` |
| Title | `onboardingTitle` GSF 36/44 500, ls −0.5 | `#22191B` / `#EFDFE1` | `Votre téléphone sur le grand écran` (wraps after "sur") |
| Body | `onboardingBody` RF 16/24 400 | `#524345` / `#D7C1C4` | `Photos, vidéos, musique ou l’écran entier, vers n’importe quelle TV ou navigateur. Vous choisissez l’appareil, Allcast s’occupe du reste.` |
| CTA | `buttonLarge` RF 16/20 600 | `#FFFFFF` / `#551D2D` | `Commencer` |

No string here contains a no-break space.

### 1.4 States

Static. The shapes rotate continuously. No pressed or disabled states are drawn.

---

## 2. Screen: Onboarding-2 · autorisations — `Onboarding-2(-sombre).dc.html`

**Purpose**: explains and requests the 3 accesses Allcast needs. Each row shows the current permission state with a trailing pill. A privacy note follows.

### 2.1 Interaction map

| Element | Kind | Target / action |
|---|---|---|
| "Passer" | `<a>` | `Main` (`Main-sombre`) |
| "Autoriser" (Notifications row) | `<button type=button>`, no `aria-label` (label is its text) | no target in the mock. Should launch the notification permission request (≈). |
| "Accordée" (Réseau local) | `span` (not interactive) | — status only |
| "À chaque fois" (Capture d’écran) | `span` (not interactive) | — informational tag |
| "Continuer →" CTA | `<a>` | `Onboarding-3` (`Onboarding-3-sombre`) |

### 2.2 Layout tree

```
Root 390×844, surface
└─ Column
   ├─ StatusBarSpacer h32
   └─ Content column  flex:1, padding 16/24/40   (same as Onboarding-1)
      ├─ TopRow h40 + SkipLink "Passer" → Main      (identical to 1.2)
      ├─ h1 pageTitle "Autorisations", margin-top 8          rendered 24,96 342×40
      ├─ p  stateBody, onSurfaceVariant, margin-top 8, 2 lines     rendered 24,144 342×44
      ├─ PermissionList  Column gap 6, margin-top 22            rendered 24,210 342×246
      │   ├─ PermissionRow #1 (first)   radius 24 24 8 8        rendered 24,210 342×78
      │   ├─ PermissionRow #2 (middle)  radius 8                 rendered 24,294 342×78
      │   └─ PermissionRow #3 (last)    radius 8 8 24 24         rendered 24,378 342×78
      ├─ PrivacyNote wrapper margin-top 16                        rendered 24,472 342×82
      ├─ Spacer flex:1  (166 dp at 844)
      └─ BottomRow margin-top 28: PageIndicator [inactive, ACTIVE, inactive] + CtaPill "Continuer"    rendered 207.8,748 158.2×56
```

**PermissionRow**: Row, align centre, gap **12**, background `surfaceContainerLow` (`#FCF0F1 / #22191B`), padding **12 12 12 14** (top/right/bottom/left). No border, no shadow. The height comes from the content: 78 dp here because the subtitles wrap to 2 lines.

1. **Icon tile** 44 × 44, radius **14**, protocol container colour, 24 dp glyph in on-container, centred. Rendered at x 38, y = row y + 17.
2. **Text column**: `flex:1; min-width:0`, starts at x 94. Title `permissionTitle` RF 15/20 600 onSurface. Subtitle `permissionSubtitle` RF 12/17 400 onSurfaceVariant (`#524345 / #D7C1C4`), no gap, may wrap.
3. **Trailing state control** (right edge x 354). See below.

| # | Icon (24) | Tile bg / glyph L | Tile bg / glyph D | Title | Subtitle | Trailing |
|---|---|---|---|---|---|---|
| 1 | `lan` FILL 1 | `#DAE2FF` / `#001946` (Cast container) | `#23438F` / `#DAE2FF` | `Réseau local` | `Trouver les TV et box de la maison` | **Granted pill** "Accordée" |
| 2 | `notifications` FILL 1 | `#E6DEFF` / `#1A0063` (AirPlay container) | `#46339A` / `#E6DEFF` | `Notifications` | `Garder la diffusion sous la main` | **Request button** "Autoriser" |
| 3 | `screen_share` FILL 1 | `#9CF1F0` / `#002020` (Miracast container) | `#004F4F` / `#9CF1F0` | `Capture d’écran` | `Android la demande à chaque duplication` | **Info tag** "À chaque fois" |

**Trailing state variants** (3 pill styles):

| Variant | Spec | Colours L / D | Rendered |
|---|---|---|---|
| **Granted** "Accordée" | `inline-flex`, align centre, gap 4, **h36**, padding **0 12 0 8**, radius **18**, **1 dp inset border** (`box-shadow: inset 0 0 0 1px`) in `outlineVariant`, no fill. Leading `check` icon **18 dp**. Label `pillLabel` RF 13/18 700. | border `#D7C1C4` / `#524345`. Text and icon = DLNA accent `#2F6A3E` / `#97D5A0`. | 253.9,231 100.1×36; icon at x 261.9 |
| **Request** "Autoriser" | `button` with margin −4 0 and padding 4 0 → **44 dp touch target** around a **36 dp** visual pill: padding 0 × **14**, radius **18**, filled. Label `pillLabel` RF 13/18 700. No icon. | bg = AirPlay accent `#5E4DB2` / `#CBBEFF`; text `#FFFFFF` / `#2F1A83` | button 270.3,311 83.7×44; pill 83.7×36 |
| **Info** "À chaque fois" | `inline-flex`, **h28**, padding 0 × **10**, radius **14**, `nowrap`, `flex-shrink:0`. Label `badge` RF 12/16 700 ls +0.3. No icon (gap 4 declared, unused). | bg `surfaceContainerHighest` `#EBDEE0` / `#3C3234`; text onSurfaceVariant `#524345` / `#D7C1C4` | 253.6,403 100.4×28 |

**PrivacyNote**: radius **24**, background DLNA accent @ 12 % (`rgba(47,106,62,0.12)` / `rgba(151,213,160,0.12)`, ≈ `#E6E7E1` / ≈ `#282924` once composited). Padding **12 4 12 16**. Row aligned **top**, gap **12**.

- Icon `verified_user` **FILL 0**, 22 dp, DLNA accent `#2F6A3E / #97D5A0`, in a wrapper with padding-top 2 (icon rendered 40,486).
- Text column (`flex:1`, gap 2, x 74, width 288):
  - Title `tipTitle` RF 14/20 600 onSurface: `Rien n’est enregistré`
  - Body `supporting` RF 13/18 400 onSurfaceVariant, 2 lines: `L’image part directement du téléphone vers l’écran, sans passer par Internet.`
- Same geometry as spec 01's `TipCard` (padding 12/4/12/16, gap 12, top-aligned, icon 22 with pt 2) but **without the close button** and with a green DLNA tint instead of primary.

### 2.3 Strings (verbatim)

| Element | Text |
|---|---|
| Skip | `Passer` |
| Title | `Autorisations` |
| Lead | `Trois accès, et c’est tout. Vous pourrez changer d’avis à tout moment dans les réglages.` |
| Row 1 | `Réseau local` / `Trouver les TV et box de la maison` / `Accordée` |
| Row 2 | `Notifications` / `Garder la diffusion sous la main` / `Autoriser` |
| Row 3 | `Capture d’écran` / `Android la demande à chaque duplication` / `À chaque fois` |
| Note | `Rien n’est enregistré` / `L’image part directement du téléphone vers l’écran, sans passer par Internet.` |
| CTA | `Continuer` |

### 2.4 States shown and implied

- The mock shows one combined state: Réseau local granted, Notifications not yet requested, Capture d’écran always asked by the system.
- Per-row state machine (≈ inferred): `NotRequested → [Autoriser] → Granted ("Accordée")`. A denied state is not drawn. Screen capture is never "granted" permanently: MediaProjection consent is requested at each mirroring, hence the static tag.
- "Continuer" is always enabled in the mock.

---

## 3. Screen: Onboarding-3 · c’est prêt — `Onboarding-3(-sombre).dc.html`

**Purpose**: confirms setup. A discovery scan has already found devices on the current Wi-Fi. Shows a big check cookie, a summary sentence and one chip per found device.

### 3.1 Interaction map

| Element | Kind | Target |
|---|---|---|
| "Ouvrir l’app →" CTA | `<a>` | `Main` (`Main-sombre`) |
| Device chips row | `div aria-label="Appareils trouvés"` containing 5 `span`s | not interactive |

There is **no "Passer"** on this page. The top row is kept as an empty 40 dp box so the layout does not shift.

### 3.2 Layout tree

```
Root 390×844, surface
└─ Column
   ├─ StatusBarSpacer h32
   └─ Content column flex:1, padding 16/24/40
      ├─ TopRow h40 (empty)
      ├─ Centre column  flex:1, Column, align centre, justify centre, text-align centre, text-wrap: balance   (y 88…720)
      │   ├─ Hero cookie 160×160                      rendered 115,230
      │   │    Cookie 9, fill primary #8C4A5A / #FFB1C1, spin 30s CW
      │   │    glyph `check` 72 dp, onPrimary #FFFFFF / #551D2D, static, centred
      │   ├─ h1 pageTitle "C’est prêt", margin-top 28      rendered 122.7,418 144.6×40
      │   ├─ p stateBody, onSurfaceVariant, margin-top 8, max-width 320, 2 balanced lines     rendered 35,466 320×44
      │   └─ DeviceChipRow  Row gap 8, margin-top 20, aria-label "Appareils trouvés"          rendered 59,530 272×48
      │        5 × DeviceChip 48×48 (x 59, 115, 171, 227, 283)
      └─ BottomRow margin-top 28: PageIndicator [inactive, inactive, ACTIVE] + CtaPill "Ouvrir l’app"   rendered 195.7,748 170.3×56
```

The content block (cookie → chips, 348 dp) is vertically centred in the 632 dp column. That puts its top at y 230.

**DeviceChip**: 48 × 48, radius **16**, protocol container background, 22 dp glyph in on-container, centred. These are the 5 devices of Main, in Main's order:

| # | Device (from Main) | Glyph (22) | Bg / glyph L | Bg / glyph D |
|---|---|---|---|---|
| 1 | TV du salon – Philips (Google Cast) | `tv` FILL 1 | `#DAE2FF` / `#001946` | `#23438F` / `#DAE2FF` |
| 2 | Apple TV Chambre (AirPlay) | `airplay` FILL 1 | `#E6DEFF` / `#1A0063` | `#46339A` / `#E6DEFF` |
| 3 | Chromecast Bureau (Google Cast) | `cast` FILL 1 | `#DAE2FF` / `#001946` | `#23438F` / `#DAE2FF` |
| 4 | Freebox Player (DLNA) | `live_tv` FILL 1 | `#B2F1BA` / `#00210C` | `#155129` / `#B2F1BA` |
| 5 | TV Cuisine – Samsung (Miracast) | `connected_tv` FILL 1 | `#9CF1F0` / `#002020` | `#004F4F` / `#9CF1F0` |

### 3.3 Strings (verbatim)

| Element | Text | Kotlin literal |
|---|---|---|
| Title | `C’est prêt` | `"C’est prêt"` |
| Body | `5 appareils trouvés sur votre Wi-Fi « Maison ». Touchez-en un pour commencer.` (NBSP after `«` and before `»`) | `"5 appareils trouvés sur votre Wi-Fi «\u00A0Maison\u00A0». Touchez-en un pour commencer."` |
| Chips a11y label | `Appareils trouvés` | |
| CTA | `Ouvrir l’app` | `"Ouvrir l’app"` |

Dynamic parts (≈): `5` = device count, `Maison` = SSID. The same quoting pattern appears on Main (`Recherche sur le Wi-Fi « Maison »…`, Kotlin `"Recherche sur le Wi-Fi «\u00A0Maison\u00A0»…"`).

---

## 4. Screen: Réglages — `Reglages(-sombre).dc.html` (390 × 1980)

**Purpose**: app settings, as one long scrolling page (the artboard is 1980 dp tall to show the whole list). There are 5 sections: Apparence, Diffusion, Protocoles (priority order), Mes appareils, Application. A footer closes the page.

> **Not in the app (history).** « Protocoles » (rows 7–12, §4.6: a priority order the user sets by dragging) and
> « Mes appareils » (rows 13–17, §4.7: saved devices, favourites, rename, « Ajouter par adresse IP ») stay in the
> mockup and here as history. Allcast ranks a device's protocols by fixed logic (state, capability, live before
> delayed, what failed this run), recommends and preselects the first on the selected home card, and lets the user pick
> another one for that selection only; it keeps no device (amnesic). The app's Réglages has Apparence, Diffusion and
> Application.

Entry points (from other files): the `settings` header button (`aria-label="Réglages"`) on **Main**, **Accueil-selection**, **Etat-aucun-appareil** and **Etat-wifi**. Also **Ajout-IP**'s back button (`aria-label="Retour"`) returns here.

### 4.1 Interaction map

| Element | Kind | `aria-*` | Target / effect |
|---|---|---|---|
| Back arrow | `<a>` | `aria-label="Retour"` | `Main` (`Main-sombre`) |
| Help | `<button>` | `aria-label="Aide"` | no target |
| Thème segments Système / Clair / Sombre | 3 `<button>` | `aria-pressed` true/false/false | single-select |
| Couleurs dynamiques switch | `<button role="switch">` | `aria-checked="true"`, `aria-label="Couleurs dynamiques"` | toggle |
| Qualité par défaut segments Auto / Fluide / Haute qualité | 3 `<button>` | `aria-pressed` true/false/false | single-select |
| Résolution maximale segments 720p / 1080p / 4K | 3 `<button>` | `aria-pressed` false/true/false | single-select |
| Son sur la TV switch | `role="switch"` | `aria-checked="true"`, `aria-label="Son sur la TV"` | toggle |
| Écran toujours allumé switch | `role="switch"` | `aria-checked="true"`, `aria-label="Écran toujours allumé"` | toggle |
| Drag handles ×5 | `<button>` | `aria-label="Déplacer Google Cast"`, `…AirPlay`, `…DLNA`, `…Miracast`, `…Navigateur web` | reorder (drag) |
| Favourite toggles ×4 | `<button>` | `aria-label="Retirer des favoris"` (×2, filled star) / `"Ajouter aux favoris"` (×2, outline star) | toggle favourite |
| Rename ×4 | `<button>` | `aria-label="Renommer"` | no target (rename dialog not designed) |
| "Ajouter par adresse IP" row | `<a>` (whole row) | — | `Ajout-IP` (`Ajout-IP-sombre`) |
| Retour haptique switch | `role="switch"` | `aria-checked="true"`, `aria-label="Retour haptique"` | toggle |
| "Journal des nouveautés" row | `div` (chevron shown) | — | no target |
| "À propos" row | `div` (chevron shown) | — | no target |

Every switch in the mock is **on** and every theme toggle shows one state, including dark mode.

### 4.2 Page skeleton

```
Root 390×1980, surface
└─ Column
   ├─ StatusBarSpacer h32
   ├─ TopAppBar <header>  h64, Row align centre, gap 4, padding 0 8 0 4              rendered 0,32 390×64
   │   ├─ IconButton "Retour"  48×48 circle, transparent, arrow_back 24 onSurface      rendered 4,40
   │   ├─ Title block flex:1, min-width 0                                               rendered 56,42 274×44
   │   │    "Réglages"  topBarTitle GSF 22/28 500, onSurface, 1 line ellipsis
   │   │    "Allcast 1.0"  topBarSubtitle RF 12/16 400, onSurfaceVariant, 1 line ellipsis
   │   └─ IconButton "Aide"  48×48 circle, transparent, help (FILL 0) 24 onSurfaceVariant   rendered 334,40
   └─ <main>  Column, gap 0, padding 4 (top) 16 (sides) 40 (bottom)                     rendered 0,96 390×1844
       ├─ SectionHeader "Apparence"       y 100
       ├─ Group (2 rows)                   y 140…352
       ├─ SectionHeader "Diffusion"       y 352
       ├─ Group (4 rows)                   y 392…790
       ├─ SectionHeader "Protocoles"      y 790
       ├─ Group (1 + 5 rows)               y 830…1242
       ├─ SectionHeader "Mes appareils"   y 1242
       ├─ Group (4 + 1 rows)               y 1282…1614
       ├─ SectionHeader "Application"     y 1614
       ├─ Group (3 rows)                   y 1654…1862
       └─ Footer <p>                       y 1862…1900   (main ends at 1940; 40 dp of empty surface below, to 1980)
```

The top app bar has no background colour of its own (it shows surface). No scroll behaviour is specified (≈ pinned M3 small top app bar, see Open questions).

### 4.3 Section header and group styles

**SectionHeader** (`<h2>`): margin 0, padding **16 4 4** (top, sides, bottom). `sectionHeader` RF 14/20 600 in `primary` `#8C4A5A / #FFB1C1`. Height 40, text at x 20. (Spec 01's Recherche section header uses padding 8 4 0; this is a different variant. Main itself has no section header.)

**Group**: Column, gap **2** (the gaps show the surface colour, which gives the "segmented list" look). Each row has background `surfaceContainerLow` `#FCF0F1 / #22191B`, no border, no shadow. Corner radii by position:

- first: **24 24 6 6**
- middle: **6**
- last: **6 6 24 24**
- (a single-row group would be ≈ 24 on all corners; none is drawn)

Note: Onboarding-2 uses the same pattern with inner radius **8** and gap **6**. Spec 01 search results use inner radius 8 and gap 4.

**Standard SettingsRow** (used by every row except the priority and device rows):

- Container: padding **12 16**. Rows with a segmented control are a block: header line + control.
- Header line: Row, align centre, gap **16**, min-height **44**.
  - Leading icon **24 dp**, `onSurfaceVariant` `#524345 / #D7C1C4` (x 32).
  - Text block `flex:1; min-width:0` (x 72). Title `settingsTitle` RF 16/22 500 onSurface. Optional subtitle `supporting` RF 13/18 400 onSurfaceVariant, which wraps freely.
  - Trailing (optional): **Switch** (§4.5) or **chevron_right 22 dp** onSurfaceVariant (x 336).
- Optional bottom slot: a segmented control in a wrapper with padding **12 0 0 40**. The 40 dp indent aligns the control with the text column (x 72).
- Heights: 68 (single-line subtitle or no subtitle), 82 (2-line subtitle), 128 (with segmented control).

### 4.4 Rows in order

| # | Section / position | Leading icon (24) | Title | Subtitle | Trailing / bottom control & state | Row rendered |
|---|---|---|---|---|---|---|
| 1 | Apparence · first | `contrast` (—) | `Thème` | `Suit le réglage Android par défaut` | Bottom: segmented, **equal widths**, with icons: **`Système`** (selected, `brightness_auto` FILL 1 18) · `Clair` (`light_mode` FILL 0 18) · `Sombre` (`dark_mode` FILL 0 18) | 16,140 358×128 |
| 2 | Apparence · last | `palette` FILL 0 | `Couleurs dynamiques` | `Les couleurs suivent votre fond d’écran` (2 lines) | Switch **on** | 16,270 358×82 |
| 3 | Diffusion · first | `high_quality` FILL 0 | `Qualité par défaut` | `Auto s’adapte à votre Wi-Fi` | Bottom: segmented, **content-proportional widths** (`flex: 1 1 auto`), no icons: **`Auto`** (selected) · `Fluide` · `Haute qualité` (rendered widths 68.1 / 77.6 / 124.3) | 16,392 358×128 |
| 4 | Diffusion · middle | `aspect_ratio` FILL 0 | `Résolution maximale` | `Baissez-la si l’image saccade` | Bottom: segmented, equal widths (90 each), no icons: `720p` · **`1080p`** (selected) · `4K` | 16,522 358×128 |
| 5 | Diffusion · middle | `volume_up` FILL 0 | `Son sur la TV` | `Le son part avec l’image` | Switch **on** | 16,652 358×68 |
| 6 | Diffusion · last | `mobile_lock_portrait` FILL 0 | `Écran toujours allumé` | `Pendant une diffusion` | Switch **on** | 16,722 358×68 |
| 7 | Protocoles · first (history) | `swap_vert` (—) | `Ordre de priorité` | `Quand un appareil en parle plusieurs, Allcast prend le premier de la liste` (2 lines) | none (explanatory header row) | 16,830 358×82 |
| 8–12 | Protocoles · middle ×4, last ×1 (history) | — | ProtocolPriorityRow ×5 (§4.6) | | | 16,914 / 980 / 1046 / 1112 / 1178, each 358×64 |
| 13–16 | Mes appareils · first, middle ×3 (history) | — | SavedDeviceRow ×4 (§4.7) | | | 16,1282 / 1348 / 1414 / 1480, each 358×64 |
| 17 | Mes appareils · last (history) | `add` (—) | `Ajouter par adresse IP` | — | `chevron_right` 22. **Whole row is a link** → `Ajout-IP` | 16,1546 358×68 |
| 18 | Application · first | `mobile_vibrate` FILL 0 | `Retour haptique` | `Vibrations sur les actions importantes` | Switch **on** | 16,1654 358×68 |
| 19 | Application · middle | `release_alert` FILL 0 | `Journal des nouveautés` | — | `chevron_right` 22 (no target) | 16,1724 358×68 |
| 20 | Application · last | `info` FILL 0 | `À propos` | — | `chevron_right` 22 (no target) | 16,1794 358×68 |

Footer `<p>`: margin 0, padding **20 24 0**, centred. `footnote` RF 12/18 400 onSurfaceVariant: `Allcast 1.0 · Rien ne quitte votre réseau local.` (rendered 16,1862 358×38).

### 4.5 Controls

**Segmented control** (rows 1, 3, 4):

- Track: Row, gap **4**, padding **4**, radius **24**, `surfaceContainerHigh` `#F1E4E5 / #312829`. Height 48 (rendered 72,208 286×48 for row 1).
- Each segment is a `<button>` with margin −2 0 and padding 2 0, which gives a **44 dp** touch target around a **40 dp** visual pill. Equal widths: `flex: 1 1 0; min-width: 0`. Content-proportional (row 3 only): `flex: 1 1 auto`.
- Pill: height **40**, radius **16**, padding 0 × 8, content centred, gap **4**, `nowrap`. Label `segmentLabel` RF 14/18 600. Optional leading icon **18 dp**.
  - Selected: background `primary` `#8C4A5A / #FFB1C1`, label and icon `onPrimary` `#FFFFFF / #551D2D`.
  - Unselected: transparent, label and icon `onSurfaceVariant` `#524345 / #D7C1C4`.
- The selected segment shows no check mark (unlike the default M3 `SegmentedButton`). The selected segment's icon is **FILL 1** (`brightness_auto`); unselected icons are FILL 0.

**Switch** (rows 2, 5, 6, 18), shown **checked** only:

- `<button role="switch">` with margin −6 0 and padding 6 0 → 52 × **44** touch target (rendered 306,289 for row 2).
- Track **52 × 32**, radius 16, `primary` `#8C4A5A / #FFB1C1`.
- Thumb **24 dp** circle at left 24, top 4 (4 dp from the right end), `onPrimary` `#FFFFFF / #551D2D`.
- Thumb icon `check` **16 dp** in `primary` `#8C4A5A / #FFB1C1`.
- These are M3 `Switch` metrics with `thumbContent`. Colours: `checkedTrackColor = primary`, `checkedThumbColor = onPrimary`, `checkedIconColor = primary`. Unchecked is not drawn, so use M3 defaults (≈).

### 4.6 ProtocolPriorityRow (rows 8–12): history, not in the app

> History: the app has no user-set priority (see the note at the top of §4). Kept as the mockup drew it.

Row, align centre, gap **12**, padding **8 8 8 16**, background `surfaceContainerLow`. Radius 6, except the last row: 6 6 24 24. Height 64.

1. **Rank**: width 24, text centred, `rankNumber` RF 14/20 **700**, `font-variant-numeric: tabular-nums`, onSurfaceVariant (x 32).
2. **Protocol tile**: 36 × 36, radius **12**, protocol container, glyph **20 dp** in on-container (x 68).
3. **Name**: `flex:1`, `settingsTitle` RF 16/22 500 onSurface (x 116, width 190).
4. **Drag handle**: 48 × 48 circle button, transparent, `drag_indicator` 24 dp onSurfaceVariant, `aria-label="Déplacer <nom>"` (x 318).

| Rank | Name (verbatim) | Glyph | Tile bg / glyph L | Tile bg / glyph D | Drag aria-label |
|---|---|---|---|---|---|
| `1` | `Google Cast` | `cast` FILL 1 | `#DAE2FF` / `#001946` | `#23438F` / `#DAE2FF` | `Déplacer Google Cast` |
| `2` | `AirPlay` | `airplay` FILL 1 | `#E6DEFF` / `#1A0063` | `#46339A` / `#E6DEFF` | `Déplacer AirPlay` |
| `3` | `DLNA` | `live_tv` FILL 1 | `#B2F1BA` / `#00210C` | `#155129` / `#B2F1BA` | `Déplacer DLNA` |
| `4` | `Miracast` | `connected_tv` FILL 1 | `#9CF1F0` / `#002020` | `#004F4F` / `#9CF1F0` | `Déplacer Miracast` |
| `5` | `Navigateur web` | `language` | `#FFDEA6` / `#281800` | `#604100` / `#FFDEA6` | `Déplacer Navigateur web` |

No drag state (lifted row, elevation, drop indicator) is drawn. Ranks presumably renumber after a drop (≈).

### 4.7 SavedDeviceRow (rows 13–16): history, not in the app

> History: the app keeps no device, so no saved devices, favourites or rename (see the note at the top of §4). Kept
> as the mockup drew it.

Row, align centre, gap **12**, padding **10 4 10 16**, background `surfaceContainerLow`. Radius: first 24 24 6 6, then 6. Height 64.

1. **Device tile**: 40 × 40, radius **14**, protocol container, glyph **22 dp** on-container (x 32).
2. **Text block**: `flex:1; min-width:0` (x 84, width 174). Name `settingsTitle` RF 16/22 500 onSurface, **single line with ellipsis**. Subtitle `supporting` RF 13/18 400 onSurfaceVariant, `<Pièce> · <Protocole>`.
3. **Favourite toggle**: 44 × 44 circle button, transparent, 24 dp star (x 270).
   - Favourite: `star` **FILL 1** in `primary` `#8C4A5A / #FFB1C1`, `aria-label="Retirer des favoris"`.
   - Not favourite: `star` **FILL 0** in onSurfaceVariant, `aria-label="Ajouter aux favoris"`.
4. **Rename**: 44 × 44 circle button, `edit` FILL 0 24 dp onSurfaceVariant, `aria-label="Renommer"` (x 326, 12 dp after the star; 4 dp right padding).

| Name (verbatim) | Subtitle (verbatim) | Glyph | Tile bg / glyph L | Tile bg / glyph D | Favourite |
|---|---|---|---|---|---|
| `TV du salon – Philips` | `Salon · Google Cast` | `tv` FILL 1 | `#DAE2FF` / `#001946` | `#23438F` / `#DAE2FF` | ★ yes |
| `Apple TV Chambre` | `Chambre · AirPlay` | `airplay` FILL 1 | `#E6DEFF` / `#1A0063` | `#46339A` / `#E6DEFF` | ★ yes |
| `Chromecast Bureau` | `Bureau · Google Cast` | `cast` FILL 1 | `#DAE2FF` / `#001946` | `#23438F` / `#DAE2FF` | ☆ no |
| `Freebox Player` | `Salon · DLNA` | `live_tv` FILL 1 | `#B2F1BA` / `#00210C` | `#155129` / `#B2F1BA` | ☆ no |

The fifth device found on Main ("TV Cuisine – Samsung", Miracast) is **not** listed (see Open questions).

### 4.8 Strings (verbatim, in order)

`Réglages` · `Allcast 1.0` · `Apparence` · `Thème` · `Suit le réglage Android par défaut` · `Système` · `Clair` · `Sombre` · `Couleurs dynamiques` · `Les couleurs suivent votre fond d’écran` · `Diffusion` · `Qualité par défaut` · `Auto s’adapte à votre Wi-Fi` · `Auto` · `Fluide` · `Haute qualité` · `Résolution maximale` · `Baissez-la si l’image saccade` · `720p` · `1080p` · `4K` · `Son sur la TV` · `Le son part avec l’image` · `Écran toujours allumé` · `Pendant une diffusion` · `Protocoles` · `Ordre de priorité` · `Quand un appareil en parle plusieurs, Allcast prend le premier de la liste` · `1`…`5` · `Google Cast` · `AirPlay` · `DLNA` · `Miracast` · `Navigateur web` · `Mes appareils` · `TV du salon – Philips` · `Salon · Google Cast` · `Apple TV Chambre` · `Chambre · AirPlay` · `Chromecast Bureau` · `Bureau · Google Cast` · `Freebox Player` · `Salon · DLNA` · `Ajouter par adresse IP` · `Application` · `Retour haptique` · `Vibrations sur les actions importantes` · `Journal des nouveautés` · `À propos` · `Allcast 1.0 · Rien ne quitte votre réseau local.`

Accessibility-only strings: `Retour`, `Aide`, `Déplacer Google Cast`, `Déplacer AirPlay`, `Déplacer DLNA`, `Déplacer Miracast`, `Déplacer Navigateur web`, `Retirer des favoris`, `Ajouter aux favoris`, `Renommer`. The switches reuse their row titles as labels.

No string here contains a no-break space. `Quand un appareil en parle plusieurs` is the designer's wording (verbatim).

### 4.9 Light vs dark

These are the only differences (one-to-one colour map, structure identical): `#FFF8F7→#191113`, `#22191B→#EFDFE1`, `#524345→#D7C1C4`, `#8C4A5A→#FFB1C1`, `#FFFFFF→#551D2D`, `#FCF0F1→#22191B`, `#F1E4E5→#312829`, and the protocol containers and on-containers from §0.2. In dark mode the switch thumb is `#551D2D` and its check is `#FFB1C1`.

---

## 5. Screen: Notification et tuile — `Notification(-sombre).dc.html`

**Purpose**: shows how Allcast appears in **Android System UI** during a cast: (a) the **Allcast Quick Settings tile** in its active state, (b) the **ongoing cast notification** with Pause / Arrêter. Everything else on this board is a stand-in for system UI. The board is not interactive (no `href`, no handlers). The designer note s-5 describes the behaviour.

### 5.1 What is ours vs system

| Element | Owner | Android API (≈ mapping) |
|---|---|---|
| Shade background, date, edit/settings buttons, brightness slider, Internet / Bluetooth / Ne pas déranger / Lampe de poche / Rotation auto tiles, gesture handle | **System** (context only, do not implement) | — |
| **Allcast QS tile**: label `Allcast`, subtitle `TV du salon`, icon `cast_connected`, active state | **Ours** (content and state); shape, colours and typography are drawn by System UI | `TileService` + `Tile.setLabel("Allcast")`, `Tile.setSubtitle("TV du salon")` (API 29+), `Tile.setState(STATE_ACTIVE)`, `Tile.setIcon(cast_connected)` (monochrome vector; the system tints it) |
| Tile behaviour (note s-5) | **Ours** | Tap: resume casting on the **last** TV. Long-press: open Allcast (activity declared for `android.service.quicksettings.action.QS_TILE_PREFERENCES`). While casting, the tile shows the TV name. |
| Notification card frame, app-name row, timestamp, expand chevron, action-button rendering | **System** | — |
| Notification **content**: small icon, title, text, large icon, actions, ongoing behaviour | **Ours** | Foreground-service notification (`mediaProjection` type for mirroring; ≈ `MediaStyle` + `MediaSession` for media casting). `setSmallIcon(cast)`, `setContentTitle`, `setContentText`, `setLargeIcon(...)`, `addAction(pause)`, `addAction(stop)`, `setOngoing(true)`. It stays until "Arrêter" (note s-5). `setColor(primary)` for the accent. |

The mock styles the tile and notification with the app's Rose roles. On a real device, System UI applies its own (wallpaper-based) colours and button styles. Treat the visual values below as the design intent for **our** content and as an approximation of the system chrome.

### 5.2 Layout tree

```
Root 390×844, background surface #FFF8F7 / #191113, fully covered by:
└─ Shade layer (absolute, fills root)  background #F6EAEB / #140C0E, Column
   ├─ StatusBarSpacer h32
   ├─ Column  padding 0×16, gap 16
   │   ├─ Header row  Row space-between, align centre, padding 8 4 0        rendered 16,32 358×52
   │   │   ├─ Date  qsDate RF 14/20 500, onSurfaceVariant          rendered 20,52
   │   │   └─ Row gap 4: IconButton 44 "Modifier les tuiles" (edit FILL 0, 20 dp) + IconButton 44 "Paramètres" (settings FILL 0, 20 dp),
   │   │        both onSurfaceVariant      rendered 278,40 and 326,40
   │   ├─ Brightness slider  h48, radius 24, surfaceContainerHighest #EBDEE0 / #3C3234, overflow hidden, aria-hidden     rendered 16,100 358×48
   │   │   └─ Fill  absolute left, width 62 % (222 dp), radius 24, primary #8C4A5A / #FFB1C1, padding-left 14,
   │   │        icon light_mode FILL 1 22 dp onPrimary #FFFFFF / #551D2D       icon rendered 30,113
   │   ├─ Tile grid  2 equal columns (minmax(0,1fr)), gap 8                       rendered 16,164 358×232
   │   │   └─ 6 × QS tile 175×72 (rows at y 164, 244, 324; columns at x 16, 199)
   │   ├─ Spacer h1
   │   └─ Notification card <section aria-label="Notification Allcast">           rendered 16,429 358×170
   └─ Gesture handle  absolute, bottom 16, centred, 40×4, radius 2, #D7C1C4 / #524345     rendered 175,824
```

### 5.3 QS tiles

**Tile geometry** (all 6): height **72**, radius **36** (full pill), padding **0 16 0 14**, Row, align centre, gap **12**, `min-width:0`. Icon **24 dp**. Text block: label `qsTileLabel` RF 14/18 600, then subtitle `qsTileSubtitle` RF 12/16 400. Both are single-line with ellipsis. Label x = tile x + 50.

| State | Background L / D | Label & icon L / D | Subtitle L / D |
|---|---|---|---|
| **Active** | `primary` `#8C4A5A` / `#FFB1C1` | `onPrimary` `#FFFFFF` / `#551D2D` | onPrimary @ 80 %: `rgba(255,255,255,0.8)` / `rgba(85,29,45,0.8)` |
| **Inactive** | `surfaceContainerHighest` `#EBDEE0` / `#3C3234` | `onSurface` `#22191B` / `#EFDFE1` | `onSurfaceVariant` `#524345` / `#D7C1C4` |

| Pos | Icon | Label | Subtitle | State | Owner |
|---|---|---|---|---|---|
| r1c1 | `wifi` (—) | `Internet` | `Maison` | active | system |
| r1c2 | `bluetooth` (—) | `Bluetooth` | `Activé` | active | system |
| **r2c1** | **`cast_connected` FILL 1** | **`Allcast`** | **`TV du salon`** | **active** | **ours** (rendered 16,244 175×72) |
| r2c2 | `do_not_disturb_on` FILL 0 | `Ne pas déranger` | `Désactivé` | inactive | system |
| r3c1 | `flashlight_on` FILL 0 | `Lampe de poche` | `Désactivée` | inactive | system |
| r3c2 | `mobile_rotate` FILL 0 | `Rotation auto` | `Activée` | inactive styling (see Open questions) | system |

The Allcast tile subtitle is the **short device name** `TV du salon`, not the full `TV du salon – Philips` used in the notification.

### 5.4 Notification card

Card: radius **28**, background `#FFFFFF` / `#312829`, padding **14 16 16**, no shadow. Content width 326 (x 32…358).

1. **Header row** (Row, align centre, gap 8, `notifHeader` RF 12/16 500, default colour onSurfaceVariant `#524345 / #D7C1C4`). Rendered 32,443 326×24.
   - App icon: **24 dp circle**, `primary` `#8C4A5A / #FFB1C1`, with `cast` FILL 1 **14 dp** in onPrimary `#FFFFFF / #551D2D`. System-drawn from our small icon + `setColor`.
   - App name `Allcast` in onSurface `#22191B / #EFDFE1`.
   - Timestamp `· maintenant` in onSurfaceVariant (8 dp gap after the app name).
   - Flexible spacer, then the expand chevron `keyboard_arrow_up` (—) **20 dp** onSurfaceVariant at the right. This is the expanded state; the chevron is system-drawn.
2. **Content row**: margin-top **10**, Row, align centre, gap **12**. Rendered 32,477 326×48.
   - Text column `flex:1` (266 wide):
     - Title `notifTitle` RF 15/20 600 onSurface: `Diffusion de l’écran en cours`
     - Text (margin-top 2) `supporting` RF 13/18 400 onSurfaceVariant: `Sur TV du salon – Philips · 12:47`
   - **Large icon**: 48 × 48, radius **14**, Google Cast container `#DAE2FF / #23438F`, with `tv` FILL 1 **26 dp** in on-container `#001946 / #DAE2FF`. Rendered 310,477. This is ours: a bitmap built from the device-type glyph on its protocol container.
3. **Actions row**: margin-top **14**, Row, gap **8**. Rendered 32,539 h44.
   - Button geometry: height **44**, radius **22**, padding 0 × **18**, gap **6**, leading icon **18 dp**, label `notifAction` RF 14/20 600.
   - **Pause**: `pause` FILL 1. Background `#F1E4E5` / `#3C3234` (surfaceContainerHigh light / surfaceContainerHighest dark, one step above the card), content onSurface `#22191B / #EFDFE1`. Rendered 32,539 99.6×44.
   - **Arrêter**: `stop` FILL 1. Background `primary` `#8C4A5A / #FFB1C1`, content onPrimary `#FFFFFF / #551D2D`. Rendered 139.6,539 104.1×44.

The card ends at y 599 (16 bottom padding).

### 5.5 Strings (verbatim)

| Element | Text | Owner |
|---|---|---|
| Date | `Vendredi 11 décembre` | system |
| Header buttons (a11y) | `Modifier les tuiles`, `Paramètres` | system |
| Tiles | `Internet` / `Maison`, `Bluetooth` / `Activé`, `Ne pas déranger` / `Désactivé`, `Lampe de poche` / `Désactivée`, `Rotation auto` / `Activée` | system |
| Allcast tile | `Allcast` / `TV du salon` | **ours** |
| Notification region (a11y) | `Notification Allcast` | mock only |
| App name / time | `Allcast` / `· maintenant` | system (app label + relative time) |
| Notification title | `Diffusion de l’écran en cours` | **ours** |
| Notification text | `Sur TV du salon – Philips · 12:47` (`12:47` ≈ elapsed session time mm:ss; same figure as the Session metric `12:47 · 8,4 Mb/s`) | **ours** |
| Actions | `Pause`, `Arrêter` | **ours** |

### 5.6 Light vs dark

`#FFF8F7→#191113` (root, hidden), shade `#F6EAEB→#140C0E`, `#524345→#D7C1C4`, `#8C4A5A→#FFB1C1`, `#FFFFFF→#551D2D` (content on primary), `rgba(255,255,255,.8)→rgba(85,29,45,.8)`, `#EBDEE0→#3C3234`, `#22191B→#EFDFE1`. Notification card `#FFFFFF→#312829`. Pause button `#F1E4E5→#3C3234`. Large icon `#DAE2FF/#001946 → #23438F/#DAE2FF`. Gesture handle `#D7C1C4→#524345`.

---

## 6. Icon index for this group

Material Symbols Rounded, wght 400. "Path start" lets you check against the source.

| Symbol | Fill | Size(s) dp | Where | Path start |
|---|---|---|---|---|
| `cast` | 1 | 52, 22, 20, 14 | O1 Cast shape; O3 chip 3; priority row 1; device row Chromecast; notification app icon | `M881-220q0 24.75-17.62 42.37…` |
| `airplay` | 1 | 52, 22, 20 | O1 AirPlay shape; O3 chip 2; priority row 2; device row Apple TV | `M328-119q-10.73 0-16.87-7…` |
| `connected_tv` | 1 | 52, 22, 20 | O1 Miracast shape; O3 chip 5; priority row 4 | `M140-200q-24 0-42-18t-18-42v-520q0…` (longer than `tv`) |
| `language` | — | 52, 20 | O1 Navigateur shape; priority row 5 | `M323-111.5Q250-143 196-197…` |
| `tv` | 1 | 26, 22 | O3 chip 1; device row TV du salon; notification large icon | `M140-200q-24 0-42-18t-18-42v-520q0…` |
| `live_tv` | 1 | 22, 20 | O3 chip 4; priority row 3; device row Freebox (DLNA) | `m429-379 181-116q14-9 14-25…` |
| `arrow_forward` | — | 22 | CTA trailing arrow (all onboarding pages) | `M686-450H190q-13 0-21.5-8.5…` |
| `check` | — | 72, 18, 16 | O3 hero; "Accordée"; switch thumb | `m378-332 363-363q9-9 21.5-9…` |
| `lan` | 1 | 24 | Réseau local | `M120-140v-150q0-24.75 17.63-42.38…` |
| `notifications` | 1 | 24 | Notifications row | `M190-200q-13 0-21.5-8.5T160-230…` |
| `screen_share` | 1 | 24 | Capture d’écran row | `M449-533h81v52q0 5.25 4.5 7.12…` |
| `verified_user` | 0 | 22 | privacy note | `m439-433-79-79q-9-9-22-9…` |
| `arrow_back` | — | 24 | Reglages back | `m274-450 227 227q9 9 9 21…` |
| `help` | 0 | 24 | Reglages "Aide" | `M511-258.03q11-11.03 11-27…` |
| `contrast` | — | 24 | Thème | `M324-111.5Q251-143 197-197…` |
| `brightness_auto` | 1 | 18 | segment "Système" (selected) | `M346.16-160H220q-24.75 0-42.37-17…` |
| `light_mode` | 0 | 18 | segment "Clair" | `M579-380.76q41-40.77 41-99…` |
| `light_mode` | 1 | 22 | QS brightness slider (system) | `M338.5-338.5Q280-397 280-480…` |
| `dark_mode` | 0 | 18 | segment "Sombre" | `M480-120q-150 0-255-105…` |
| `palette` | 0 | 24 | Couleurs dynamiques | `M480-80q-82 0-155-31.5…` |
| `high_quality` | 0 | 24 | Qualité par défaut | `M595-357v40q0 10.83 7.12 17.92…` |
| `aspect_ratio` | 0 | 24 | Résolution maximale | `M708-334H607q-12.75 0-21.37 8.68…` |
| `volume_up` | 0 | 24 | Son sur la TV | `M780-481q0-94-52.5-169…` |
| `mobile_lock_portrait` | 0 | 24 | Écran toujours allumé | `M260-40q-24.75 0-42.37-17.63…` |
| `swap_vert` | — | 24 | Ordre de priorité | `M331.5-458.5Q323-467 323-480v-286…` |
| `drag_indicator` | 0 | 24 | priority drag handles | `M349.91-160q-28.91 0-49.41-20.59…` |
| `star` | 1 | 24 | favourite (Retirer des favoris) | `M480-269 294-157q-8 5-17 4.5…` |
| `star` | 0 | 24 | not favourite (Ajouter aux favoris) | `m323-245 157-94 157 95-42-178…` |
| `edit` | 0 | 24, 20 | Renommer; QS "Modifier les tuiles" (system) | `M180-180h44l472-471-44-44…` |
| `add` | — | 24 | Ajouter par adresse IP | `M450-450H230q-12.75 0-21.37-8.68…` |
| `chevron_right` | — | 22 | trailing chevrons | `M530-481 353-658q-9-9-8.5-21…` |
| `mobile_vibrate` | 0 | 24 | Retour haptique | `M301-120q-24.75 0-42.37-17.63…` |
| `release_alert` | 0 | 24 | Journal des nouveautés | `m332-84-62-106-124-25q-11-2-18.5-1…` |
| `info` | 0 | 24 | À propos | `M504.5-288.63q8.5-8.62 8.5-21.37…` |
| `settings` | 0 | 20 | QS "Paramètres" (system) | `M421-80q-14 0-25-9t-13-23l-15-94…` |
| `wifi` | — | 24 | QS Internet (system) | `M417-154q-27-27-27-63…` |
| `bluetooth` | — | 24 | QS Bluetooth (system) | `M450-136v-272L277-235…` |
| `cast_connected` | 1 | 24 | **Allcast QS tile (ours)** | `M741-630v300q0 12.75-8.62 21.37…` |
| `do_not_disturb_on` | 0 | 24 | QS Ne pas déranger (system) | `M310-453h340q12.75 0 21.38-8.68…` |
| `flashlight_on` | 0 | 24 | QS Lampe de poche (system) | `M330-140v-383l-80-117…` |
| `mobile_rotate` | 0 | 24 | QS Rotation auto (system) | `m530-892 107 107q9 9 9 21…` |
| `keyboard_arrow_up` | — | 20 | notification expand chevron (system) | `M480-554 304-378q-9 9-21 8.5…` |
| `pause` | 1 | 18 | notification "Pause" | `M615-200q-24.75 0-42.37-17.63…` |
| `stop` | 1 | 18 | notification "Arrêter" | `M240-300v-360q0-24.75 17.63-42.38…` |

The `mobile_*` names are the current Material Symbols names. If you use the frozen `material-icons-extended` set, pick the visually equivalent legacy icon (≈: `screen_lock_portrait`, `vibration`, `screen_rotation`) or, better, ship the Material Symbols Rounded variable font or SVGs.

---

## 7. Components (one composable each)

Components from spec 01 that are reused are marked "(spec 01)". Dimensions are in dp.

| Component | Spec |
|---|---|
| **OnboardingScaffold(page, showSkip, onSkip, ctaLabel, onCta, content)** | Status-bar inset, then a column with padding 16 top / 24 sides / 40 bottom. **TopRow** h40: `SkipLink` right-aligned when `showSkip` (pages 1–2), empty on page 3. Then `content` (which decides where its own `weight(1f)` spacer goes). **BottomRow** margin-top 28, h56: `PageIndicator(3, page)` with weight 1, then `CtaPill`. |
| **SkipLink("Passer")** | Text button h44, padding 12 × 16, ripple radius 22, no fill, `skipLink` RF 15/20 600 in `primary`. Offset −2 top and −8 end, so the text ends 32 dp from the screen edge. |
| **PageIndicator(count, current)** | Row gap 8. Current = 28 × 8 pill, radius 4, `primary`. Others = 8 × 8, radius 4, `outlineVariant`. A width animation between states is not specified (≈ M3 spring). |
| **CtaPill(label, trailingIcon = arrow_forward)** | h56, radius 28, `primary` / `onPrimary`, padding 0 × 28, gap 8, `buttonLarge` RF 16/20 600 single line, then the **trailing** 22 icon. Width hugs content. Same metrics as spec 01 `PrimaryPillButton` (which has a *leading* 22 icon), so make one composable with a `leading`/`trailing` icon slot. |
| **ProtocolShape(protocol / shape, size, glyph, glyphSize, rotation)** (spec 01) | Used at **137** (glyph 52, Onboarding-1) and **160** (glyph 72, Onboarding-3, primary colours). Shape-layer-only rotation with per-instance duration and direction (§0.4). |
| **ProtocolIconTile(protocol, size, radius, glyphSize)** | Rounded square in the protocol **container** colour, glyph in **on-container**. Presets in this group: 36/r12/20 (priority row, history), 40/r14/22 (saved device, history), 44/r14/24 (permission row, tint only), 48/r14/26 (notification large icon), 48/r16/22 (Onboarding-3 chip). |
| **SegmentedListItem(position, gap, innerRadius)** | Background `surfaceContainerLow`, outer radius 24, inner radius 6 (Réglages) or 8 (Onboarding-2, spec 01 search). Position = first / middle / last / single. Group gap 2 (Réglages), 6 (Onboarding-2) or 4 (spec 01). |
| **PermissionRow(icon, tint, title, subtitle, state)** | `SegmentedListItem` (inner r 8, gap 6). Padding 12 12 12 14, gap 12. 44/r14 `ProtocolIconTile` + title `permissionTitle` 15/20 600 + subtitle `permissionSubtitle` 12/17 onSurfaceVariant + trailing `PermissionStatePill`. |
| **PermissionStatePill(state)** | **Granted**: h36, padding 0 12 0 8, radius 18, 1 dp `outlineVariant` border, `check` 18 + gap 4 + RF 13/18 700, colour = success (DLNA accent `#2F6A3E / #97D5A0`). **Request**: button (44 touch) with 36-high filled pill, padding 0 × 14, radius 18, accent bg (AirPlay accent in the mock) and on-accent text RF 13/18 700. **Info**: h28, padding 0 × 10, radius 14, `surfaceContainerHighest` / `onSurfaceVariant`, RF 12/16 700 ls 0.3. |
| **InfoNote(icon, title, body, tint)** | Radius 24, tint @ 12 % bg, padding 12 4 12 16 (in the app 12 16 12 16, as it has no close button), Row top-aligned, gap 12. Icon 22 in tint (top padding 2). Column gap 2: title 14/20 600 onSurface, body 13/18 onSurfaceVariant. Same geometry as spec 01 `TipCard` and 02 `TintedBanner` (one composable) with the close button optional. |
| **DeviceChip(device)** | 48 × 48, radius 16, protocol container, 22 glyph on-container. Row gap 8, centred, a11y group label `Appareils trouvés`. Not clickable in the mock. |
| **SettingsTopAppBar(title, subtitle, onBack, action)** (= 02 §1.2 `DeviceTopBar`, canonical) | h64, padding 0 8 0 4, gap 4. 48 back `IconButton` (arrow_back, onSurface). Title GSF 22/28 500 + subtitle RF 12/16 onSurfaceVariant, both single line with ellipsis. 48 trailing `IconButton` (help, onSurfaceVariant). Transparent over surface. |
| **SettingsSectionHeader(text)** | Padding 16 4 4, RF 14/20 600 `primary`. (Spec 01's `SectionHeader` on Recherche uses padding 8 4 0, and Ajout-IP's « Pièce » label uses 0 4 0: same composable, different padding.) |
| **SettingsRow(icon, title, subtitle?, trailing?, bottom?)** | `SegmentedListItem` (inner r 6, gap 2), padding 12 16. Header Row gap 16, min-h 44: 24 icon onSurfaceVariant, title RF 16/22 500 onSurface + optional subtitle RF 13/18 onSurfaceVariant, trailing = `AllcastSwitch` / `chevron_right` 22 onSurfaceVariant / none. Optional `bottom` slot with padding 12 0 0 40. The whole row can be a click target (link rows). |
| **SegmentedControl(options, selected, equalWidths, icons?)** | Track padding 4, gap 4, radius 24, `surfaceContainerHigh`, h48. Segments: 40 visual / 44 touch, radius 16, padding 0 × 8, gap 4, RF 14/18 600, optional 18 icon. Selected = `primary` / `onPrimary` (icon FILL 1). Unselected = transparent / `onSurfaceVariant` (icon FILL 0). Widths equal (`weight(1f)`) or content-proportional. Single-select, `Role.RadioButton` semantics (≈). Same component as spec 02's `SegmentedRow`, but spec 02 uses the protocol accent for the selected segment instead of primary. |
| **AllcastSwitch(checked, accent = primary)** | M3 `Switch`: track 52 × 32, thumb 24 with a 16 `check` when checked. Checked: track `primary`, thumb `onPrimary`, icon `primary`. 44 touch height. Unchecked uses M3 defaults (≈). |
| **SettingsFooter(text)** | Padding 20 24 0, centred, RF 12/18 400 onSurfaceVariant. |
| **AllcastTileService** (not a composable) | Label `Allcast`. Subtitle = current or last TV short name (`TV du salon`). Icon `cast_connected` while casting (≈ `cast` when idle). `STATE_ACTIVE` while casting. Tap / long-press behaviour per note s-5. |
| **CastNotification** (not a composable; `NotificationCompat`) | Small icon `cast`. Title `Diffusion de l’écran en cours`. Text `Sur <nom complet> · <durée>`. Large icon = 48/r14 bitmap of the device glyph (26) on its protocol container. Actions `Pause` (`pause`) and `Arrêter` (`stop`). Ongoing FGS. Accent colour `primary`. |

---

## 8. Open questions

1. **Onboarding-1 shape mapping vs board**: the Fondations board and Main pair Miracast with **Cookie 7**, DLNA with **Cookie 12** and Navigateur web with the **Orbite**. Onboarding-1 uses **Cookie 12 for Miracast** and **Cookie 7 for Navigateur web**, and leaves DLNA out. Rotation speeds also differ (here Cast 24 s, AirPlay 30 s, Miracast 36 s CW, Navigateur 42 s CCW; on Main Cast 30 s, AirPlay 40 s, Miracast 24 s CCW, DLNA 36 s, Navigateur orbit ring 8 s). Is this a deliberate decorative composition, or should the hero follow the board (which would need an orbit and a different glyph scale for Navigateur)?
2. ~~**DLNA icon name**~~ *Resolved*: the glyph matches Material Symbols **`live_tv`** FILL 1 exactly; spec 01 has been aligned to `live_tv` (it previously said `ondemand_video`).
3. **"Réseau local" permission**: which runtime permission backs it (e.g. `NEARBY_WIFI_DEVICES` on Android 13+, or the newer local-network permission on recent Android versions)? On versions where it needs no prompt, is the row shown already "Accordée"?
4. **Permission states not drawn**: the denied / "permanently denied" state (label? link to system settings?), the "Notifications" row on Android < 13 (no runtime permission), and whether "Continuer" is blocked until local-network access is granted.
5. **Request-button colour**: "Autoriser" uses the AirPlay accent, matching its row's AirPlay-tinted tile. If "Réseau local" were not yet granted, would its button be Cast blue (the row tint) or always violet? Is the green used for "Accordée" and the privacy note a semantic `success` token (= DLNA accent)?
6. **"Passer" behaviour**: it skips straight to Main from pages 1 and 2. Are permissions then asked just in time (first scan, first cast)? Does skipping mark onboarding as completed?
7. **Onboarding paging**: are the pages a swipeable `HorizontalPager` (dots then reflect swipe progress) or a button-only flow as in the mock? Is there back navigation between pages?
8. **Onboarding-3 dynamics**: the count, plural forms (`1 appareil trouvé` / zero → empty state?), behaviour while the scan is still running, SSID unknown, more than 5 devices (overflow chip?). The text says `Touchez-en un pour commencer` but the chips are not interactive. Should tapping a chip open Main with that device selected?
9. **Réglages theme vs mock**: "Système" + "Couleurs dynamiques" on, yet the screen renders in Rose. Confirm that turning dynamic colour on re-themes the app (spec 01 Q13: protocol accents stay fixed). Does "Couleurs dynamiques" hide or disable itself below Android 12?
10. **Segment widths**: "Qualité par défaut" uses content-proportional widths (`flex 1 1 auto`), while "Thème" and "Résolution maximale" use equal widths. Is this intentional (long `Haute qualité` label) or should all be equal? Only "Thème" has icons.
11. **Unchecked switch / unselected states**: no unchecked switch is drawn. Use M3 defaults with Rose roles?
12. ~~**Priority reorder**~~ *Not in the app*: no user-set priority (§4 note). Was: drag handle only, or long-press anywhere on the row? What visual feedback while dragging (elevation, scale, colour)? What are the a11y alternative actions (e.g. "Monter" / "Descendre", strings not provided)? Can a protocol be disabled, not just reordered?
13. ~~**"Mes appareils"**~~ *Not in the app*: no saved devices (§4 note). Was: the list shows 4 devices; "TV Cuisine – Samsung" (Miracast) from Main is missing. Is the list "remembered devices" (Miracast sinks not remembered?) or a curated set? How are devices removed (swipe, menu)? The rename dialog is not designed. Do favourites affect sorting or the "Recommandé" logic on Main?
14. **Rows without targets**: "Aide", "Journal des nouveautés" and "À propos" have no destination screens. The footer and the top-bar subtitle both show `Allcast 1.0`: should both use `BuildConfig.VERSION_NAME`?
15. **Top app bar behaviour** on a 1980 dp scroll: pinned, or collapsing with a scrolled-container colour? No scrolled state is drawn.
16. **List radius / header padding inconsistency**: inner corners are 6 (Réglages), 8 (Onboarding-2, Recherche). Gaps are 2 / 6 / 4. Section headers use padding 16 4 4 here vs 8 4 0 on Recherche (spec 01 §4; Main has no section header). Should these be unified into one `SegmentedListItem` / `SectionHeader` spec?
17. **QS tile states**: only the active, casting state is drawn. Idle label and subtitle: `Allcast` + last TV name? `Allcast` + `Inactif`? What is the unavailable state when Wi-Fi is off? Should the idle icon be `cast`? The subtitle uses the short name `TV du salon`: is there a "short name" field per device, or is the brand suffix after ` – ` stripped?
18. **QS mock inconsistency (system only)**: the "Rotation auto" tile reads `Activée` but is styled inactive. It has no impact on our code, but flag it if the board is reused for marketing.
19. **Notification template**: the mock shows tonal and filled pill actions with icons, an app-tinted header and a rounded large icon. Standard Android templates render actions as plain text (or icon-only in `MediaStyle`), and only colourise foreground-service or media notifications with `setColorized`. Should we use `MediaStyle` + `MediaSession` (media casting, gives system media controls) or a standard FGS notification (screen mirroring)? Is `12:47` an elapsed timer (then `setUsesChronometer(true)` with `setWhen(start)` instead of text)? What does "Pause" do during screen mirroring (freeze the frame on the TV?), and what does the notification show while paused (`Reprendre`)?
20. **Notification variants**: only "screen mirroring, expanded" is drawn. What about the collapsed state, media casting (photo / video / music title, thumbnail as the large icon), browser mode, and connection-lost states?
