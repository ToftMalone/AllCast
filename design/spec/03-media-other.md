# 03 · Médias, Lecteur and other ways to cast (Navigateur, Miracast, Ajout par IP)

Source files (all in `/home/user/AllCast/design/maquette/`, PNGs in `../maquette-png/`):

| Screen (artboard title in `canvas.json`) | Light | Dark | Frame | Canvas group |
|---|---|---|---|---|
| Médias · galerie et mini-lecteur | `Medias.dc.html` | `Medias-sombre.dc.html` | 390 × 844 | « Médias et recherche » |
| Lecteur à distance | `Lecteur.dc.html` | `Lecteur-sombre.dc.html` | 390 × 844 | « Médias et recherche » |
| Mode navigateur | `Navigateur.dc.html` | `Navigateur-sombre.dc.html` | 390 × 844 | « Autres façons de diffuser » |
| Appareil Miracast | `Miracast.dc.html` | `Miracast-sombre.dc.html` | 390 × 844 | « Autres façons de diffuser » |
| Ajout par adresse IP | `Ajout-IP.dc.html` | `Ajout-IP-sombre.dc.html` | 390 × 844 | « Autres façons de diffuser » |

Conventions (same as `02-cast-flow.md`):
- 1 CSS px = 1 dp, font-size px = sp.
- "RF" = Roboto Flex. "GSF" = Google Sans Flex (bundled variable TTF `assets/fc002b7f02f9778e2b4c7760acf6f948.ttf`, weights 1–1000).
- Type is written `size/line-height weight`. **No `letter-spacing` is set anywhere in these 10 files**, so every style uses 0 sp tracking. Do not inherit the M3 default tracking.
- Colors are written `light / dark`.
- Positions marked "(measured)" come from laying out the HTML in headless Chrome with the real fonts. They are written `x,y w×h` from the top-left of the 390-wide frame. "≈" marks values estimated from the PNG.
- Verbatim UI strings are in backticks. They contain real NBSP characters (U+00A0) where the source has `&nbsp;`, and each one is also called out in prose. Apostrophes are U+2019 (’), ellipses are U+2026 (…), the dash in device names is an en dash U+2013 (–), and separators are a middle dot U+00B7 (·).

**Light vs dark.** I diffed each pair token by token. Every non-color segment is identical except the `<title>` and the `href`s, which point to the `-sombre` twin. There are no layout, text or icon differences. Every color pair is listed below. Illustration colors (photo placeholders, QR code) are the same in both themes.

Designer annotations on the canvas for this group: only the band titles « Médias et recherche » and « Autres façons de diffuser ». There are no sticky notes.

---

## 0. Color roles used in this group (light / dark)

### 0.1 Neutral roles (Rose palette)
| Role (proposed token, same names as 02) | Light | Dark | Used for here |
|---|---|---|---|
| `surface` | `#FFF8F7` | `#191113` | screen background; « Sur la TV » chip bg (Lecteur); bottom scrim |
| `onSurface` | `#22191B` | `#EFDFE1` | default text, back icon, transport icons, field values, banner title |
| `onSurfaceVariant` | `#524345` | `#D7C1C4` | subtitles, counts, search/help/overflow icons, unselected segment, times, volume label and icons, helper text, chip text, field leading icons |
| `outline` | `#847375` | `#9F8C8F` | 1 dp stroke of « Arrêter la diffusion » |
| `outlineVariant` | `#D7C1C4` | `#524345` | 1 dp dividers (Miracast steps), 1 dp chip strokes (Ajout-IP) |
| `surfaceContainerLow` | `#FCF0F1` | `#22191B` | volume card, waiting card, steps card, found-device card |
| `surfaceContainerHigh` | `#F1E4E5` | `#312829` | Médias tab track, filled text-field container |
| `surfaceContainerHighest` (inferred name) | `#EBDEE0` | `#3C3234` | seek-bar and volume-bar inactive track |
| `primary` (Rose) | `#8C4A5A` | `#FFB1C1` | Ajout-IP only: field label and 2 dp indicator, « Pièce » header, « Ajouter l’appareil » button |
| `onPrimary` | `#FFFFFF` | `#551D2D` | « Ajouter l’appareil » label and icon |
| `primaryContainer` | `#FFD9E0` | `#713343` | selected room chip |
| `onPrimaryContainer` | `#3A0718` | `#FFD9E0` | selected room chip label and check icon |
| `success` (= DLNA accent) | `#2F6A3E` | `#97D5A0` | « Appareil trouvé » overline and `check_circle` |
| shadow (floating) | `rgba(70,20,35,0.28)` | `rgba(0,0,0,0.6)` | dock and mini-player shadows |

`onPrimary` dark `#551D2D` is also on the Fondations board: it is the text color of the `Primaire · sombre` swatch (spec 01 §1.2).

### 0.2 Protocol color mapping (Fondations « Accents par protocole ») and on-colors seen here
| Protocol | Inherits | Accent L / D | Container L / D | onContainer L / D | onAccent L / D | Tint @12 % L / D |
|---|---|---|---|---|---|---|
| Google Cast | Wi-Fi | `#3A5BA9` / `#B1C5FF` | `#DAE2FF` / `#23438F` | `#001946` / `#DAE2FF` | `#FFFFFF` / `#002C71` | – |
| AirPlay | Bluetooth | `#5E4DB2` / `#CBBEFF` | `#E6DEFF` / `#46339A` | `#1A0063` / `#E6DEFF` (Fondations; not used here) | `#FFFFFF` / `#2F1A83` (Fondations; not used here) | – |
| **Miracast** | SDR | `#006A6A` / `#80D5D4` | `#9CF1F0` / `#004F4F` | **`#002020` / `#9CF1F0`** | **`#FFFFFF` / `#003737`** | `rgba(0,106,106,0.12)` / `rgba(128,213,212,0.12)` |
| DLNA | Réseau mobile | `#2F6A3E` / `#97D5A0` | `#B2F1BA` / `#155129` | `#00210C` / `#B2F1BA` (Fondations; not used here) | `#FFFFFF` / `#003919` (Fondations; not used here) | – |
| **Navigateur web** | GNSS | `#7F5700` / `#F8BD49` | `#FFDEA6` / `#604100` | **`#281800` / `#FFDEA6`** | `#FFFFFF` / `#432C00` (Fondations, and the `language` glyph on Main's orbit; not used on Navigateur) | – |

Two derived alpha colors appear: Cast onContainer @18 % `rgba(0,25,70,0.18)` / `rgba(218,226,255,0.18)` (mini-player progress track), and surface @0 %/92 % for the scrim.

### 0.3 Which accent tints which screen
| Screen | Accent family | Where the accent shows |
|---|---|---|
| Médias | **Google Cast** (the selected TV « TV du salon – Philips » is a Cast device) | selected tab, date section headers, dock (container + selected pill), mini-player (container, pause button, progress) |
| Lecteur | **Google Cast** | « Sur la TV » dot, seek bar, Cookie 9 play/pause, volume fill, « Arrêter la diffusion » label/icon |
| Navigateur | **Navigateur web = GNSS amber** | the whole hero card (container + onContainer for text, buttons and strokes), the pulsing waiting dot (accent). There is **no dock** on this screen |
| Miracast | **Miracast = SDR teal** | hero card, Cookie 7, « En 3 étapes » header, step number badges, the 12 % tinted « Pourquoi » banner, CTA, and the **dock** (teal container, teal selected pill, teal icons). The page background and neutral cards stay Rose-neutral (`surface`, `surfaceContainerLow`) |
| Ajout-IP | **Rose primary** for the form, plus **Google Cast** container/onContainer for the found device's icon tile and `success` green for the "found" state | – |

Rule inferred from the mocks: device-scoped screens swap the app's Rose `primary` for the device's protocol accent and container. App-level screens (Ajout-IP, reached from Réglages) keep Rose.

---

## 1. Shared chrome

### 1.1 Status-bar spacer
An empty 32 dp block (`height:32px`) at the top of every screen. Use `WindowInsets.statusBars` in Compose.

### 1.2 Top app bar (`DeviceTopBar`, see 02 §1.2), with the variants in this group
Height **64**, `Row(CenterVertically)`, gap **4**, padding **start 4 / end 8**, transparent, no elevation. Leading 48 × 48 circular icon button, icon 24. Title column `weight(1)` (measured 56,42 274×44):
- Title **GSF 22/28 500** `onSurface`, single line, ellipsis.
- Subtitle **RF 12/16 400** `onSurfaceVariant`, single line, ellipsis.

| Screen | Leading icon (aria « Retour ») → target | Title | Subtitle | Trailing (48 × 48, icon 24 `onSurfaceVariant`) |
|---|---|---|---|---|
| Médias | `arrow_back` → `Accueil-selection` | `TV du salon – Philips` | `Médias` | `search`, aria « Rechercher » → `Recherche` |
| Lecteur | **`keyboard_arrow_down`** (collapse chevron) → `Medias` | `Lecture sur la TV` | `TV du salon – Philips` | `more_vert`, aria « Plus d’options », `<button>` with no target |
| Navigateur | `arrow_back` → `Main` | `Un autre écran` | `Mode navigateur` | `help` (FILL 0), aria « Aide », `<button>` with no target |
| Miracast | `arrow_back` → `Main` | `TV Cuisine – Samsung` | `Écran · Miracast` | `help` (FILL 0), aria « Aide », no target |
| Ajout-IP | `arrow_back` → `Reglages` | `Ajouter un appareil` | `Par adresse IP` | none: a **48-dp-wide empty spacer** |

The leading icon is `onSurface` (`#22191B / #EFDFE1`). Measured: leading button at 4,40, icon at 16,52; trailing button at 334,40, icon at 346,52.

### 1.3 Content column (`main`)
`Column`, padding **top 4 (Lecteur: 8), horizontal 16, bottom 24**, content width **358**. Vertical gap per screen: Médias **12**, Lecteur **20**, Navigateur **12**, Miracast **12**, Ajout-IP **16**.

### 1.4 Device floating toolbar ("dock") and bottom scrim (Médias, Miracast)
Same component as 02 §2 `DeviceFloatingToolbar` = spec 01 §1.9 `FloatingDock` (canonical definition).
- **Scrim**: absolute, left/right/bottom 0, height **150** (measured 0,694 390×150), `pointer-events:none`. Vertical linear gradient `surface` @0 % → `surface` @92 % (at the midpoint) → `surface` @100 %. Light: `rgba(255,248,247,0)` → `rgba(255,248,247,0.92)` → `#FFF8F7`. Dark: `rgba(25,17,19,0)` → `rgba(25,17,19,0.92)` → `#191113`. Drawn above the content and below the dock and mini-player.
- **Dock** (`nav`, aria « Appareil sélectionné »): absolute, horizontally centered, **bottom 44** (top = 736), height **64**, padding **8**, gap **6**, radius **32**, bg = protocol **container**, shadow **0 8 22** in the shadow color (≈ M3 elevation level 3 with a tinted spot color). Measured 69,736 252×64.
- Items, left to right:
  1. « Tous les appareils »: `<a>` → `Main`, 48 × 48 circle, transparent, **`grid_view` FILL 0** 24, protocol onContainer.
  2. « Écran »: on Médias it is an `<a>` → `Ecran`, 48 × 48 (radius 24), transparent, **`screen_share` FILL 0** 24, onContainer. On Miracast it is the **selected pill**.
  3. « Médias »: on Médias it is the **selected pill**. On Miracast it is a **disabled** `<button aria-label="Médias">` with no target: 48 × 48, radius 24, transparent, **opacity .38**, **`photo_library` FILL 0** 24, onContainer.
- **Selected pill**: `<button>`, min-width **128**, height **48**, radius **24**, bg protocol **accent**, content protocol **onAccent**, padding h **20**, gap **6**. Filled icon 24 + label **RF 14/20 600**. Médias: **`photo_library` FILL 1** + `Médias` (measured 185,744 128×48). Miracast: **`screen_share` FILL 1** + `Écran` (measured 131,744 128×48).
- Pattern: the current destination expands into the labelled accent pill with a FILL 1 icon. The others are icon-only, FILL 0, 48 × 48. A destination the protocol cannot do is shown at 38 % opacity.

| Dock colors | Médias (Cast) | Miracast |
|---|---|---|
| container | `#DAE2FF` / `#23438F` | `#9CF1F0` / `#004F4F` |
| icons (unselected) | `#001946` / `#DAE2FF` | `#002020` / `#9CF1F0` |
| pill bg | `#3A5BA9` / `#B1C5FF` | `#006A6A` / `#80D5D4` |
| pill content | `#FFFFFF` / `#002C71` | `#FFFFFF` / `#003737` |
| shadow | `rgba(70,20,35,0.28)` / `rgba(0,0,0,0.6)` | same |

---

## 2. Médias (`Medias.dc.html`): gallery, mini-player, dock with Médias selected

**Purpose.** This is the « Médias » tab of a selected device (TV du salon – Philips, Google Cast). The user browses phone media by type (Photos / Vidéos / Musique), grouped by date, and casts an item. A **mini-player** floats above the dock while something plays on the TV.

**Interaction map**
| Element | Kind | Target / behavior |
|---|---|---|
| « Retour » (arrow_back) | `<a>` | `Accueil-selection.dc.html` |
| « Rechercher » (search) | `<a>` | `Recherche.dc.html` |
| Tab « Photos » | `<button aria-pressed="true">` | selected, single-select tab |
| Tabs « Vidéos », « Musique » | `<button aria-pressed="false">` | switch tab (content not designed) |
| Photo tiles | `<span>` (not interactive in mock) | presumably cast the item (see Open questions) |
| Mini-player body (thumbnail + texts) | `<a>` | `Lecteur.dc.html` |
| Mini-player « Mettre en pause » | `<button>` | toggle pause (no target) |
| Mini-player « Arrêter la lecture » (close) | `<button>` | stop playback (no target) |
| Dock « Tous les appareils » | `<a>` | `Main.dc.html` |
| Dock « Écran » | `<a>` | `Ecran.dc.html` |
| Dock « Médias » | `<button>` | current tab |

Incoming links: Accueil-selection (dock « Médias » tab; the selected card itself only links to Ecran and Connexion), Ecran (dock « Médias »), Lecteur (« Retour » and « Arrêter la diffusion »).

**Layout tree (top → bottom)**
```
Screen 390×844, bg surface #FFF8F7 / #191113, text onSurface, clip
├─ StatusSpacer 32
├─ DeviceTopBar  title « TV du salon – Philips », subtitle « Médias », trailing search
├─ main  Column padding 4/16/24, gap 12                         (measured 0,96 390×672.7; content overflows below, see note)
│  ├─ MediaTypeTabs (segmented, equal widths)                    16,100 358×48
│  │    track: padding 4, gap 4, radius 24, bg surfaceContainerHigh #F1E4E5 / #312829
│  │    3 buttons flex 1 1 0 (equal: 114 wide each), touch target 44 tall (margin −2 / padding 2 around the 40-tall pill)
│  │    pill: height 40, radius 16, padding h 8, gap 4, centered, RF 14/18 600, single line
│  │    ├─ « Photos » selected: bg accent #3A5BA9 / #B1C5FF, content #FFFFFF / #002C71, icon image FILL 1 18   20,104 114×40
│  │    ├─ « Vidéos »: transparent, content onSurfaceVariant #524345 / #D7C1C4, icon movie FILL 0 18      138,104
│  │    └─ « Musique »: transparent, onSurfaceVariant, icon music_note 18                                 256,104
│  └─ Sections column  margin-top 4 (16 below the tabs), gap 10   16,164 358×580.7
│     ├─ SectionHeader « Aujourd’hui » · « 3 photos »             16,164 358×20
│     ├─ MediaGrid 3 cols, gap 4 (h and v), 3 tiles              16,194 358×116.7
│     ├─ SectionHeader « Samedi 5 décembre » · « 6 photos »       16,320.7
│     ├─ MediaGrid 6 tiles (2 rows)                               16,350.7 358×237.3
│     ├─ SectionHeader « Août · Biarritz » · « 3 photos »         16,598
│     └─ MediaGrid 3 tiles                                        16,628 358×116.7 (partly under mini-player/scrim)
├─ BottomScrim 150 (§1.4)                                         0,694 390×150
├─ DeviceFloatingToolbar selected = Médias (§1.4)                69,736 252×64
└─ MiniPlayer (aria « En cours sur la TV »)                       16,660 358×64
```
Note: the grid continues under the scrim, the mini-player and the dock, and is clipped by the frame. In the app this is one scrolling grid. Bottom content padding is not specified (see Open questions); ≥ 844 − 660 = 184 dp plus a margin keeps the last row reachable.

**SectionHeader**
- `Row(CenterVertically, SpaceBetween)`, padding h **4**, height 20.
- Title `h2`: **RF 14/20 600**, color **protocol accent** `#3A5BA9 / #B1C5FF`. Texts: `Aujourd’hui`, `Samedi 5 décembre`, `Août · Biarritz` (« Month · place » grouping for older items).
- Count: **RF 12/16 400** `onSurfaceVariant`. Texts: `3 photos`, `6 photos`, `3 photos` (normal space).

**MediaGrid / MediaTile**
- `grid-template-columns: repeat(3, minmax(0,1fr))`, gap **4** in both directions. Tile = square (`aspect-ratio 1/1`), **116.67 × 116.67** at 358 wide, radius **12**, clip. The image is cropped to fill, centered (`preserveAspectRatio xMidYMid slice` = `ContentScale.Crop`).
- No selection, duration or type badges on tiles in this mock.
- **Illustrations are placeholders**: flat vector drawings in a 100 × 100 viewBox that stand in for real photos. They are theme-independent and use the same colors in dark. Contents, in reading order:
  1. Christmas tree with star, ornaments and gift on dark slate `#22394A`.
  2. Black cat sitting, on beige `#E9DCCB`.
  3. Birthday cake with three candles, on pink `#F7D6E0`.
  4. Night city skyline with crescent moon, navy `#23284A`.
  5. Striped sunset over the sea (`#F9B27A`, `#F48C6A`, `#C85C74`, sun `#FFD08A`, sea `#5A4B7A`).
  6. Green hills, sun and pine trees, on cream `#F6E7C8`.
  7. Three flowers (pink, lilac, orange), on `#FDE7EE`.
  8. Puppy, on mint `#CFE8D8`.
  9. Snowy mountains and a lake, on `#CFE3F5`.
  10. Beach with red/white parasol, sun and sea, on sky `#9ED3F0`. This is the "Vacances à Biarritz" image and is reused in the mini-player and the Lecteur.
  11. Repeat of 5.
  12. Repeat of 6.

  In Compose, load real thumbnails (MediaStore) with `ContentScale.Crop`. Use a `surfaceContainerHigh` placeholder while loading.

**MiniPlayer** (floats above the dock; this is not a bottom-sheet peek)
- Position: absolute, **left 16, right 16, bottom 120**. Top is at y = 660, so there is a **12 dp gap** above the dock (dock top 736). Width 358, height **64**.
- Container: radius **20**, bg Cast **container** `#DAE2FF / #23438F`, content color Cast **onContainer** `#001946 / #DAE2FF`, padding **8**, `Row(CenterVertically)` gap **4**, clip. Shadow **0 6 18** in the shadow color `rgba(70,20,35,0.28) / rgba(0,0,0,0.6)` (≈ elevation level 2–3, tinted).
- Children:
  1. Clickable area (`<a>` → Lecteur), `weight(1)`, `Row(CenterVertically)` gap **12** (measured 24,668 246×48):
     - Thumbnail **48 × 48**, radius **12**, crop (beach illustration).
     - Text column (measured 84,674 186×36, vertically centered):
       - Title `Vacances à Biarritz`: **RF 14/20 600**, onContainer, single line, ellipsis.
       - Subtitle `Sur TV du salon · 2:14 / 8:31`: **RF 12/16 400**, onContainer at **opacity .85**, `nowrap`. The mock sets no ellipsis here; add one.
  2. Pause button « Mettre en pause »: **44 × 44** circle, bg Cast **accent** `#3A5BA9 / #B1C5FF`, icon **`pause` FILL 1** (solid bars) **22 dp**, onAccent `#FFFFFF / #002C71`. Measured 274,670.
  3. Stop button « Arrêter la lecture »: **44 × 44** circle, transparent, icon **`close`** **24 dp**, onContainer. Measured 322,670.
- **Progress line** (decorative, `aria-hidden`): absolute, **left 20, right 20, bottom 0**, height **3**, radius 2. Track = onContainer @18 % `rgba(0,25,70,0.18) / rgba(218,226,255,0.18)`. Fill = Cast accent at **26 %** width (2:14 of 8:31), radius 2. Measured 36,721 318×3, fill 82.7 wide. The 20-dp insets equal the container's corner radius, so the line spans exactly the straight part of the bottom edge and is clipped flush to it.
- Draw order (DOM): scrim → dock → mini-player (the mini-player is on top).

**Animations:** none on this screen.

**State variants seen:** selected vs unselected segment; dock selected pill vs icon-only items.

---

## 3. Lecteur (`Lecteur.dc.html`): remote player

**Purpose.** Full-screen remote control for media playing on the TV. It is opened from the mini-player. The down-chevron back button suggests it expands from the mini-player and collapses back to it. It has no dock and no mini-player.

**Interaction map**
| Element | Kind | Target / behavior |
|---|---|---|
| « Retour » (`keyboard_arrow_down`) | `<a>` | `Medias.dc.html` (collapse) |
| « Plus d’options » | `<button>` | no target (menu not designed) |
| Artwork (role img, aria « Vacances à Biarritz ») | static | – |
| « Reculer de 10 secondes » | `<button>` | seek −10 s |
| « Précédent » | `<button>` | previous item |
| « Mettre en pause » (cookie) | `<button>` | toggle play/pause |
| « Suivant » | `<button>` | next item |
| « Avancer de 10 secondes » | `<button>` | seek +10 s |
| Seek bar, volume bar | `aria-hidden` spans | visual only in the mock (should be sliders) |
| « Arrêter la diffusion » | `<a>` | `Medias.dc.html` |

Incoming: Medias (mini-player body).

**Layout tree**
```
Screen bg surface, text onSurface
├─ StatusSpacer 32
├─ DeviceTopBar  leading keyboard_arrow_down, title « Lecture sur la TV », subtitle « TV du salon – Philips », trailing more_vert
└─ main  Column padding 8/16/24, gap 20                                (measured 0,96 390×631.4)
   ├─ ArtworkCard  width fill, aspect 16:9, radius 24, clip             16,104 358×201.4
   │   ├─ image (beach illustration, crop/center), contentDescription « Vacances à Biarritz »
   │   └─ StatusChip overlay at left 12, top 12                         28,116 81.3×28
   │        h 28, padding h 10, radius 14, bg surface #FFF8F7 / #191113, gap 6
   │        dot 8×8 circle, Cast accent #3A5BA9 / #B1C5FF (static)
   │        label « Sur la TV »  RF 12/16 500 onSurface
   ├─ Title block                                                       16,325.4 358×52
   │   ├─ « Vacances à Biarritz »  GSF 24/32 500 onSurface
   │   └─ « Vidéo · août · 8:31 · Full HD »  RF 14/20 400 onSurfaceVariant
   ├─ SeekBar block                                                     16,397.4 358×38
   │   ├─ bar row height 16 (align center)
   │   │   ├─ inactive track: full width, h 8, radius 4, surfaceContainerHighest #EBDEE0 / #3C3234
   │   │   ├─ active track: left 0, width 26 %, h 8, radius 4, Cast accent         (16,401.4 93.1×8)
   │   │   └─ handle: 4 × 24, radius 2, Cast accent, centered on 26 % (margin-left −2)  (107.1,393.4; overflows the 16-tall row by 4 above and below)
   │   └─ times row  margin-top 6, SpaceBetween, RF 12/16 500 tabular-nums onSurfaceVariant
   │       « 2:14 » (elapsed)   « -6:17 » (remaining, ASCII hyphen-minus)
   ├─ TransportControls  Row(CenterVertically, SpaceBetween), padding h 4, height 88   16,455.4 358×88
   │   ├─ « Reculer de 10 secondes »: 48 circle, replay_10 24 onSurface            20,475.4
   │   ├─ « Précédent »: 48 circle, skip_previous FILL 1 32 onSurface             85.5,475.4
   │   ├─ « Mettre en pause »: 88×88 CookiePlayButton                             151,455.4
   │   │     Cookie 9 shape 88×88, fill Cast accent #3A5BA9 / #B1C5FF, STATIC (no rotation)
   │   │     icon pause FILL 1 40 dp, onAccent #FFFFFF / #002C71, centered (175,479.4)
   │   ├─ « Suivant »: 48 circle, skip_next FILL 1 32 onSurface                   256.5,475.4
   │   └─ « Avancer de 10 secondes »: 48 circle, forward_10 24 onSurface          322,475.4
   ├─ VolumeCard (section)  radius 24, bg surfaceContainerLow #FCF0F1 / #22191B, padding 12/16/14   16,563.4 358×72
   │   ├─ « Volume de la TV »  RF 12/16 500 onSurfaceVariant                      32,575.4
   │   └─ Row(CenterVertically) margin-top 6, gap 12                              32,597.4 326×24
   │       ├─ volume_down FILL 0 24 onSurfaceVariant
   │       ├─ track weight 1, h 8, radius 4, surfaceContainerHighest; fill 60 %, radius 4, Cast accent (no handle)   68,605.4 254×8 (fill 152.4)
   │       └─ volume_up FILL 0 24 onSurfaceVariant
   └─ StopCastingButton (<a> → Medias)  AccentOutlinedButton 48                   16,655.4 358×48
        h 48, radius 24, transparent, inset 1 dp stroke outline #847375 / #9F8C8F,
        content Cast accent #3A5BA9 / #B1C5FF, padding h 18, gap 8, RF 15/20 600, single line
        icon stop FILL 0 (hollow square) 20 + « Arrêter la diffusion »
```
The area below the stop button (≈ y 704–844) is empty.

**Expressive shape: Cookie 9 (play/pause)**. It is the same 270-point polygon as Fondations « Cookie 9 »: 9 lobes, one pointing straight up (−90°), a lobe every 40°, inner radius ≈ 41.3 % and outer radius 50 % of the box (inner/outer ≈ 0.826). Use `MaterialShapes.Cookie9Sided` if it matches, otherwise `RoundedPolygon.star(9, innerRadius ≈ 0.826, …)` with rounding. Here it does **not** rotate (no animation property). The glyph stays upright.

**Seek bar vs M3 Expressive slider:** the handle is a 4 × 24 vertical bar (Expressive style), but the active track butts directly against the handle. There is no gap around the handle and no stop indicator at the end. Track height 8 is the "XS" Expressive track.

**Animations:** none in the mock.

**State variants seen:** playing (pause icon shown). The paused/play state is not drawn (expected `play_arrow` FILL 1).

---

## 4. Navigateur (`Navigateur.dc.html`): browser mode, waiting state

**Purpose.** "Cast" to any other screen (computer, tablet, unsupported TV) through its web browser. Allcast serves a page on the local network. The user scans the QR code or types the IP:port on the other device. The screen shows the **waiting** state until a browser connects. The whole hero uses the **Navigateur web / GNSS amber** accent family.

**Interaction map**
| Element | Kind | Target / behavior |
|---|---|---|
| « Retour » | `<a>` | `Main.dc.html` |
| « Aide » (help) | `<button>` | no target |
| QR code (role img, aria « Code QR de l’adresse ») | static | – |
| « Copier » | `<button>` | copy the URL to the clipboard (no feedback designed) |
| « Partager » | `<button>` | Android share sheet (no target) |

Incoming: Main (card « Un autre écran ? » / « Ouvrez Allcast dans n’importe quel navigateur »).

**Layout tree**
```
Screen bg surface, text onSurface. No dock, no scrim.
├─ StatusSpacer 32
├─ DeviceTopBar  title « Un autre écran », subtitle « Mode navigateur », trailing help (« Aide »)
└─ main  Column padding 4/16/24, gap 12                                 (measured 0,96 390×574)
   ├─ HeroCard (section)  radius 32, padding 20 (all sides)                16,100 358×416
   │    bg GNSS container #FFDEA6 / #604100, content color GNSS onContainer #281800 / #FFDEA6
   │   ├─ QrTile  216×216, centered (margin 0 auto), radius 24, bg #FFFFFF (both themes), padding 16   87,120
   │   │    └─ QR code 184×184 (viewBox 0 0 25 25 → 25×25 modules, 7.36 dp/module, crispEdges)
   │   │         modules #1A1113 (both themes). Decodes to « http://192.168.1.24:8080 ».   103,136
   │   ├─ Instruction  margin-top 16, centered, RF 14/20 400, opacity .85        36,352 318×40 (2 lines)
   │   │    `Scannez-le avec l’autre écran, ou ouvrez cette adresse dans son navigateur :`  (NBSP before « : »)
   │   ├─ Address  margin-top 4, centered, GSF 30/36 500, tabular-nums           36,396 318×36
   │   │    `192.168.1.24:8080`
   │   └─ Button row  margin-top 16, gap 8, two buttons weight 1                 36,448 318×48
   │       ├─ OnContainerOutlinedButton « Copier »   155×48                     36,448
   │       └─ OnContainerOutlinedButton « Partager » 155×48                     199,448
   │            h 48, radius 24, transparent, inset 1 dp stroke = onContainer #281800 / #FFDEA6,
   │            content onContainer, gap 8, RF 15/20 600; icon 20: content_copy FILL 1 / share
   ├─ WaitingCard (section)  radius 24, bg surfaceContainerLow #FCF0F1 / #22191B, padding 16,
   │    Row(Top) gap 14                                                       16,528 358×90
   │   ├─ PulseDot 12×12, margin-top 4                                        32,548
   │   │    solid dot 12 circle, GNSS accent #7F5700 / #F8BD49
   │   │    + ring 12 circle, 2 dp border GNSS accent, animation pulse 1.8 s (see below)
   │   └─ Column                                                               58,544 300×58
   │       ├─ `En attente d’un écran…`  RF 15/20 600 onSurface  (… = U+2026)
   │       └─ margin-top 2, RF 13/18 400 onSurfaceVariant (2 lines)
   │            `Laissez cette page ouverte : la diffusion démarre dès que l’adresse est ouverte.`  (NBSP before « : »)
   └─ Footnote <p>  centered, RF 12/16 400 onSurfaceVariant                     16,630 358×16
        `Chrome, Edge, Firefox ou Safari, sur le même Wi-Fi « Maison ».`  (NBSP inside the guillemets)
```
The area below the footnote (≈ y 646–844) is empty.

**Animation: `pulse`** (the ring only, behind the solid dot): keyframes `0%: scale .6, opacity .7` → `100%: scale 2.2, opacity 0`. Duration **1.8 s**, easing **cubic-bezier(0.2, 0, 0, 1)**, delay 0, infinite, one ring. The ring grows from 7.2 to 26.4 dp diameter, the 2 dp border scales with it, and it overflows the 12 dp box. Same keyframes as Connexion's PulseRings (02), with a different size and period.

**Dynamic values:** the IP:port, the QR payload (`http://<ip>:<port>`) and the Wi-Fi name « Maison » are runtime data. Generate the QR at runtime (25 × 25 = QR version 2 here). Keep the white tile and the dark modules in both themes so it scans.

**State variants seen:** waiting only. A "connected" state is not designed.

---

## 5. Miracast (`Miracast.dc.html`): redirect to Smart View

**Purpose.** For a Miracast TV, Allcast cannot cast directly: Miracast needs Wi-Fi Direct, which only Android itself drives. The page explains this and redirects to the system tool (here Samsung Smart View) in 3 steps. The **whole page is tinted with the Miracast (SDR teal) accent**: hero, shape, section header, step badges, tinted banner, CTA and the dock.

**Interaction map**
| Element | Kind | Target / behavior |
|---|---|---|
| « Retour » | `<a>` | `Main.dc.html` |
| « Aide » | `<button>` | no target |
| CTA « Ouvrir Smart View » | `<button>` | launch the system cast / Smart View (no target in mock) |
| Dock « Tous les appareils » | `<a>` | `Main.dc.html` |
| Dock « Écran » | `<button>` | current tab (selected) |
| Dock « Médias » | `<button>`, **opacity .38** | disabled (Miracast mirrors only) |

Incoming: Main (device card « TV Cuisine – Samsung » / « Cuisine · Miracast »).

> **In the app, departing from the mockup:** the button comes right after `NumberedStepsCard`, before the banners. With
> a Roku's note, a fourth step or the protocol choice, it went under the dock, and it is the page's only action, which
> step 1 names. The step rows have a padding of 10 above and below (a one-line row keeps its 48), so a step of two or
> three lines does not touch the hairlines, and the banners, without a close button, have 16 at their end.

**Layout tree**
```
Screen bg surface (Rose neutral, NOT teal), text onSurface
├─ StatusSpacer 32
├─ DeviceTopBar  title « TV Cuisine – Samsung », subtitle « Écran · Miracast », trailing help (« Aide »)
├─ main  Column padding 4/16/24, gap 12                                   (measured 0,96 390×616)
│  ├─ HeroCard (section)  radius 32, padding 20/20/16 (top/h/bottom)        16,100 358×200
│  │    bg Miracast container #9CF1F0 / #004F4F, content Miracast onContainer #002020 / #9CF1F0
│  │   ├─ ExpressiveShapeIcon 56×56 (start-aligned)                          36,120
│  │   │    Cookie 7, fill Miracast accent #006A6A / #80D5D4, animation spinr 24 s linear infinite (counter-clockwise)
│  │   │    icon connected_tv FILL 1 28 dp, Miracast onAccent #FFFFFF / #003737, upright (not rotating)
│  │   ├─ Title  margin-top 14, GSF 24/30 500                                36,190 318×30
│  │   │    `Cette TV utilise Miracast`
│  │   └─ Body   margin-top 4, RF 14/20 400, opacity .85 (3 lines)           36,224 318×60
│  │        `Android sait déjà y dupliquer votre écran : Allcast vous ouvre le bon outil, Smart View sur ce Samsung.`  (NBSP before « : »)
│  ├─ NumberedStepsCard (section)  radius 24, bg surfaceContainerLow #FCF0F1 / #22191B, padding 6/16/8   16,312 358×196
│  │   ├─ Header  min-height 36, CenterVertically, RF 14/20 600, Miracast accent #006A6A / #80D5D4
│  │   │    `En 3 étapes`
│  │   ├─ Row 1  min-h 48, CenterVertically, gap 14 (no divider)                32,354 326×48
│  │   ├─ Row 2  same + border-top 1 dp outlineVariant #D7C1C4 / #524345         32,402 326×49
│  │   └─ Row 3  same + border-top 1 dp                                         32,451 326×49
│  │        NumberBadge 28×28 circle, bg Miracast container #9CF1F0 / #004F4F, text Miracast onContainer
│  │          #002020 / #9CF1F0, RF 13/16 700, centered: « 1 », « 2 », « 3 »
│  │        Label RF 15/20 400 onSurface:
│  │          1 `Touchez « Ouvrir Smart View »`          (NBSP inside guillemets)
│  │          2 `Choisissez « TV Cuisine – Samsung »`    (NBSP inside guillemets, en dash)
│  │          3 `Pour arrêter, touchez la bulle Smart View`
│  ├─ TintedBanner (no dismiss)                                              16,520 358×100
│  │    radius 24, bg Miracast accent @12 % rgba(0,106,106,0.12) / rgba(128,213,212,0.12),
│  │    padding 12/4/12/16 (top/end/bottom/start), Row(Top) gap 12
│  │   ├─ icon help FILL 0 22, Miracast accent, padding-top 2                  32,534
│  │   └─ Column gap 2, weight 1                                              66,532 304×76
│  │       ├─ `Pourquoi pas directement ici ?`  RF 14/20 600 onSurface  (NBSP before « ? »)
│  │       └─ `Miracast passe par le Wi-Fi Direct du téléphone, que seul Android peut piloter. L’image sera tout aussi belle.`
│  │            RF 13/18 400 onSurfaceVariant (3 lines)
│  └─ AccentButton Large (56), full width                                    16,632 358×56
│       h 56, radius 28, bg Miracast accent #006A6A / #80D5D4, content Miracast onAccent #FFFFFF / #003737,
│       padding h 28, gap 8, RF 16/20 600, icon open_in_new 22 + `Ouvrir Smart View`
├─ BottomScrim 150                                                           0,694
└─ DeviceFloatingToolbar (Miracast colors), selected = Écran, Médias disabled  69,736 252×64
```

**Expressive shape: Cookie 7**. It is the same polygon as Fondations « Cookie 7 »: 270 points, **7 lobes**, one pointing straight up (−90°), a lobe every ≈ 51.4°, inner radius ≈ 38.2 % and outer radius 50 % of the box (inner/outer ≈ 0.764, a deeper scallop than Cookie 9). Use `MaterialShapes.Cookie7Sided` if it matches.

**Animation: `spinr`**: `rotate(0 → −360°)`, **24 s, linear, infinite**, counter-clockwise. It applies to the shape only.

**State variants seen:** the dock « Médias » item is disabled at 38 % opacity.

---

## 6. Ajout-IP (`Ajout-IP.dc.html`): add a device by IP address

**Purpose.** Manual add when discovery fails. The user types the TV's IP (with recent IPs offered as chips). Allcast probes it and shows the found device (name, protocols). The user names it, picks a room, and adds it. This is an app-level form, so it uses **Rose primary**. Only the found device's icon tile uses its protocol (Cast) colors, and the "found" state uses `success` green.

**Interaction map**
| Element | Kind | Target / behavior |
|---|---|---|
| « Retour » | `<a>` | `Reglages.dc.html` |
| IP field (`input`, value « 192.168.1.47 », read-only in mock) | text field | edit IP |
| « Effacer » (cancel icon) | `<button>` | clear the IP field |
| History chips « 192.168.1.31 », « 192.168.1.12 » | `<span>` (not interactive in mock) | presumably fill the IP field |
| Found-device card | `<section>` (static) | – |
| « Nom » field (value « TV de la chambre d’amis ») | text field | edit name |
| Room chips « Salon », « Chambre », « Bureau », « Cuisine », « Chambre d’amis », « Autre… » | `<button aria-pressed>` (single-select; « Chambre d’amis » is pressed) | select room; « Autre… » presumably opens a custom-room input |
| « Ajouter l’appareil » | `<a>` | `Main.dc.html` |

Incoming: Reglages (« Ajouter par adresse IP »), Etat-aucun-appareil (« Ajouter par adresse IP »).

**Layout tree**
```
Screen bg surface, text onSurface. No dock.
├─ StatusSpacer 32
├─ DeviceTopBar  title « Ajouter un appareil », subtitle « Par adresse IP », trailing 48-dp spacer
└─ main  Column padding 4/16/24, gap 16                                    (measured 0,96 390×560)
   ├─ Intro <p>  RF 15/22 400 onSurfaceVariant (2 lines)                     16,100 358×44
   │    `Votre TV n’apparaît pas ? Saisissez son adresse IP : elle se trouve dans ses réglages réseau.`
   │    (NBSP before « ? » and before « : »)
   ├─ FilledTextField « Adresse IP de l’appareil »                           16,160 358×58
   │    Row(CenterVertically) gap 12, radius 16/16/4/4 (top-start, top-end, bottom-end, bottom-start),
   │    bg surfaceContainerHigh #F1E4E5 / #312829, padding 8/4/6/16 (top/end/bottom/start),
   │    active indicator = inset 2 dp bottom line, primary #8C4A5A / #FFB1C1 (drawn inside the shape)
   │   ├─ leading icon router FILL 0 24 onSurfaceVariant                     32,178
   │   ├─ Column weight 1                                                     68,170 246×40
   │   │   ├─ label `Adresse IP de l’appareil`  RF 12/16 500 primary
   │   │   └─ value `192.168.1.47`  RF 16/24 400 onSurface (input, no border/background)
   │   └─ trailing IconButton 44×44 circle « Effacer », icon cancel FILL 0 22 onSurfaceVariant   326,168
   ├─ History chips  Row gap 8, margin-top −4 (→ 12 below the field)          16,230
   │    HistoryChip: h 32, padding start 8 / end 12, radius 8, transparent, inset 1 dp stroke outlineVariant
   │    #D7C1C4 / #524345, content onSurfaceVariant, gap 4, RF 13/18 500, icon history 18
   │    « 192.168.1.31 » (16,230 119.1×32), « 192.168.1.12 » (143.1,230)
   ├─ FoundDeviceCard (section)  radius 24, bg surfaceContainerLow #FCF0F1 / #22191B,
   │    padding 14/16 (v/h), Row(CenterVertically) gap 14                    16,278 358×84
   │   ├─ IconTile 44×44, radius 14, bg Cast container #DAE2FF / #23438F,
   │   │    icon tv FILL 1 24, Cast onContainer #001946 / #DAE2FF              32,298
   │   ├─ Column weight 1                                                     90,292 230×56
   │   │   ├─ `Appareil trouvé`  RF 12/16 600 success #2F6A3E / #97D5A0
   │   │   ├─ `Sony Bravia KD-55X85J`  RF 16/22 600 onSurface
   │   │   └─ `Google Cast · aussi DLNA`  RF 13/18 400 onSurfaceVariant
   │   └─ check_circle FILL 1 24, success                                     334,308
   ├─ FilledTextField « Nom »  (same style; no clear button)                  16,378 358×54
   │   ├─ leading icon edit FILL 0 24 onSurfaceVariant                        32,394
   │   ├─ label `Nom` (primary) / value `TV de la chambre d’amis` (onSurface)  68,386 278×40
   │   └─ trailing 12-dp spacer (so the end inset is 4 + 12 = 16)
   ├─ Section label <h2>  RF 14/20 600 primary #8C4A5A / #FFB1C1, padding h 4 (top 0)   16,448 (text at x 20)
   │    `Pièce`
   ├─ Room chips  FlowRow, gap 8 (h and v), margin-top −4 (→ 12 below the header)   16,480 358×72
   │    each chip is wrapped in a 44-tall touch target (margin −6 / padding 6 around the 32-tall chip)
   │    Row 1 (y 480): Salon 60.5 · Chambre 80.7 · Bureau 68.7 · Cuisine 70.8 (widths)
   │    Row 2 (y 520): Chambre d’amis 137.4 (selected) · Autre… 85.9
   │    Unselected FilterChip: h 32, padding h 14, radius 8, transparent, inset 1 dp stroke outlineVariant,
   │      content onSurfaceVariant, RF 13/18 600, single line
   │    Selected FilterChip: padding start 8 / end 14, bg primaryContainer #FFD9E0 / #713343,
   │      content onPrimaryContainer #3A0718 / #FFD9E0, no stroke, leading check 18, gap 4
   │    « Autre… »: unselected style with padding start 8, leading add 18 onSurfaceVariant
   └─ Button wrapper margin-top 8 (→ 24 below the chips)
       └─ PrimaryButton Large (56) <a> → Main, full width                     16,576 358×56
            h 56, radius 28, bg primary #8C4A5A / #FFB1C1, content onPrimary #FFFFFF / #551D2D,
            padding h 28, gap 8, RF 16/20 600; icon add 22 + `Ajouter l’appareil`
```
The area below the button (≈ y 632–844) is empty.

Field heights: the IP field is **58** (8 + 44 clear button + 6). The Nom field is **54** (8 + 40 text column + 6). The M3 `TextField` minimum is 56, so a custom container is needed to match. Both fields are drawn with the **focused** treatment (primary label + 2 dp indicator). See Open questions.

**Animations:** none.

**State variants seen:** selected vs unselected filter chip; the device-found state.

---

## 7. Icons used in this group (Material Symbols Rounded, `viewBox 0 -960 960 960`)

I identified each icon by rendering every distinct path and checking its aria context. Every path is byte-identical to `@material-symbols/svg-400` 0.50.0 (Rounded, wght 400; e.g. `arrow_back` starts `m274-450 227 227…`), so names can be checked by path string. "FILL 1" means only the `-fill` variant matches; "—" means FILL 0 and FILL 1 share the same path (fill-agnostic).

| Icon | FILL | Size(s) dp | Where |
|---|---|---|---|
| `arrow_back` | — | 24 | top bar back (Médias, Navigateur, Miracast, Ajout-IP) |
| `keyboard_arrow_down` (not `expand_more`, which is a different glyph) | — | 24 | Lecteur back/collapse |
| `search` | — | 24 | Médias top bar « Rechercher » |
| `more_vert` | — | 24 | Lecteur « Plus d’options » |
| `help` | 0 | 24 / 22 | top bar « Aide » (Navigateur, Miracast), « Pourquoi » banner (22) |
| `image` (alias `photo`) | **1** | 18 | « Photos » tab (selected) |
| `movie` | 0 | 18 | « Vidéos » tab (unselected) |
| `music_note` | — (solid in both variants) | 18 | « Musique » tab |
| `grid_view` | 0 | 24 | dock « Tous les appareils » |
| `screen_share` | 0 / **1** | 24 | dock « Écran »: FILL 0 when unselected (Médias), FILL 1 in the selected pill (Miracast) |
| `photo_library` | **1** / 0 | 24 | dock « Médias »: FILL 1 in the selected pill (Médias), FILL 0 when disabled (Miracast) |
| `pause` | **1** (solid bars) | 22 / 40 | mini-player pause, Lecteur cookie |
| `close` | — | 24 | mini-player « Arrêter la lecture » |
| `replay_10` | — | 24 | « Reculer de 10 secondes » |
| `forward_10` | — | 24 | « Avancer de 10 secondes » |
| `skip_previous` | **1** (solid triangle) | 32 | « Précédent » |
| `skip_next` | **1** | 32 | « Suivant » |
| `volume_down` | 0 | 24 | volume card, left |
| `volume_up` | 0 | 24 | volume card, right |
| `stop` | 0 (hollow square) | 20 | « Arrêter la diffusion » |
| `content_copy` | **1** | 20 | « Copier » |
| `share` | **1** (only the `-fill` path matches) | 20 | « Partager » |
| `connected_tv` | **1** (TV with cast waves cut out) | 28 | Miracast Cookie 7 |
| `open_in_new` | — | 22 | « Ouvrir Smart View » |
| `router` | 0 | 24 | IP field leading |
| `cancel` | 0 (circled ×) | 22 | IP field « Effacer » |
| `history` | — | 18 | IP history chips |
| `tv` | **1** | 24 | found-device icon tile |
| `check_circle` | **1** | 24 | found-device confirmation |
| `edit` | 0 | 24 | « Nom » field leading |
| `check` | — | 18 | selected room chip |
| `add` | — | 18 / 22 | « Autre… » chip (18), « Ajouter l’appareil » (22) |

Note the pause icon: Session (02) uses `pause` FILL 0 in an outlined button, while Médias and Lecteur use FILL 1 on an accent background. `stop` is FILL 1 in Session's filled button and FILL 0 in Lecteur's outlined button. The rule is a solid glyph on filled accent and an outline glyph on transparent buttons. Exceptions: the transport `skip_*` icons are FILL 1 on transparent, and `content_copy` and `share` are FILL 1 inside outlined buttons.

---

## 8. Expressive shapes and animations in this group

| Item | Shape | Size | Fill | Motion |
|---|---|---|---|---|
| Lecteur play/pause | **Cookie 9** (9 lobes, inner/outer ≈ 0.826, top lobe at −90°) | 88 × 88 | Cast accent `#3A5BA9 / #B1C5FF` | **none** (static) |
| Miracast hero icon | **Cookie 7** (7 lobes, inner/outer ≈ 0.764, top lobe at −90°) | 56 × 56 | Miracast accent `#006A6A / #80D5D4` | `spinr`: −360°, **24 s linear infinite** (counter-clockwise). The icon does not rotate |
| Navigateur waiting dot | circle 12 + pulsing ring | 12 (ring grows to 26.4) | GNSS accent `#7F5700 / #F8BD49` | `pulse`: scale .6 → 2.2, opacity .7 → 0, **1.8 s cubic-bezier(0.2,0,0,1) infinite** |

The `spin` and `blink` keyframes are declared in every file's stylesheet but are not used by these five screens. No transitions or hover/press animations are defined.

Compose mapping: `rememberInfiniteTransition().animateFloat(0f, -360f, infiniteRepeatable(tween(24_000, easing = LinearEasing)))` applied with `graphicsLayer { rotationZ = … }` to the shape only. For the pulse: `tween(1_800, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))` drives scale and alpha.

---

## 9. Typography used in this group

| Use | Family | Size/LH | Weight | Extras |
|---|---|---|---|---|
| Top-bar title | GSF | 22/28 | 500 | single line, ellipsis |
| Top-bar subtitle | RF | 12/16 | 400 | `onSurfaceVariant`, ellipsis |
| Lecteur media title | GSF | 24/32 | 500 | |
| Miracast hero title | GSF | 24/30 | 500 | (Écran hero in 02 is 26/32) |
| Navigateur address | GSF | 30/36 | 500 | tabular-nums |
| Button large (56) | RF | 16/20 | 600 | |
| Text-field value | RF | 16/24 | 400 | |
| Found-device name | RF | 16/22 | 600 | |
| Button medium (48), waiting title | RF | 15/20 | 600 | |
| Step label | RF | 15/20 | 400 | |
| Intro paragraph (Ajout-IP) | RF | 15/22 | 400 | |
| Section header, banner title, « En 3 étapes », « Pièce », mini-player title | RF | 14/20 | 600 | |
| Body on hero, Lecteur meta | RF | 14/20 | 400 | hero body at opacity .85 |
| Segment label | RF | 14/18 | 600 | |
| Dock pill label | RF | 14/20 | 600 | |
| Chips (history) | RF | 13/18 | 500 | |
| Chips (room filter) | RF | 13/18 | 600 | |
| Body small, device meta | RF | 13/18 | 400 | |
| Step number badge | RF | 13/16 | 700 | |
| Counts, mini-player subtitle, footnote | RF | 12/16 | 400 | mini subtitle opacity .85 |
| Status chip, volume label, field label, times | RF | 12/16 | 500 | times tabular-nums |
| « Appareil trouvé » overline | RF | 12/16 | 600 | |

Letter-spacing is 0 for every style.

---

## 10. Components (one composable each)

Names that match 02 are the same component; only the variants needed here are listed.

1. **`DeviceTopBar(title, subtitle, leading = Back | Collapse, trailing = Overflow | Search | Help | None)`**: h 64, padding start 4 / end 8, gap 4. 48-dp circular buttons with 24-dp icons. Leading `arrow_back` or `keyboard_arrow_down` in `onSurface`. Trailing `more_vert` / `search` / `help` in `onSurfaceVariant`, or a 48-dp spacer. Title GSF 22/28 500 over subtitle RF 12/16 400.
2. **`MediaTypeTabs(selected: Photos|Videos|Music)`** (equal-width variant of 02's `SegmentedRow`): track h 48, padding 4, gap 4, radius 24, `surfaceContainerHigh`. Segments `weight(1)`, pill h 40, radius 16, padding h 8, gap 4, icon 18 + RF 14/18 600. Selected: accent bg, onAccent content, FILL 1 icon. Unselected: transparent, `onSurfaceVariant`, FILL 0 icon. 44-dp touch targets.
3. **`MediaSectionHeader(title, count)`**: Row SpaceBetween, padding h 4, title RF 14/20 600 accent, count RF 12/16 400 `onSurfaceVariant`. Gap 10 to the grid below and to the next header.
4. **`MediaTile(thumbnail)`** / **`MediaGrid`**: `LazyVerticalGrid(GridCells.Fixed(3))`, spacing 4/4, square tiles, radius 12, `ContentScale.Crop`.
5. **`MiniPlayer(thumbnail, title, subtitle, progress, isPlaying, onOpen, onPlayPause, onStop)`**: floating card, h 64, horizontal margins 16, bottom offset 120 (12 above the dock), radius 20, protocol container / onContainer, padding 8, gap 4, shadow 0/6/18 tinted. Thumbnail 48 r 12. Text gap 12 from the thumbnail: title RF 14/20 600, subtitle RF 12/16 400 at α .85. Play/pause 44 circle accent with a 22-dp FILL 1 icon in onAccent. Stop 44 transparent with `close` 24 onContainer. Progress line h 3 r 2, inset 20/20 at the bottom edge, track onContainer @18 %, fill accent.
6. **`DeviceFloatingToolbar(selected = Ecran | Medias, mediasEnabled = true, colors = protocol)`** + **`BottomScrim(height 150)`**: see §1.4. A disabled item uses alpha .38.
7. **`ArtworkCard(image, statusChip)`**: 16:9, radius 24, crop. The overlay chip is 12 dp from the top and start edges.
8. **`StatusChip(dotColor, label)`** (02 #4): h 28, padding h 10, radius 14, bg `surface`, dot 8, gap 6, RF 12/16 500 `onSurface`. Here: dot = Cast accent, « Sur la TV ».
9. **`ExpressiveSeekBar(progress)`**: 16-tall row. Inactive track h 8 r 4 `surfaceContainerHighest`. Active track h 8 r 4 accent. Handle 4 × 24 r 2 accent, centered on progress. Time labels 6 below: RF 12/16 500 tnum `onSurfaceVariant`, elapsed at the start and « -remaining » at the end. Build it on M3 `Slider` with a custom `thumb`/`track`, or as a custom component.
10. **`TransportControls(onReplay10, onPrev, onPlayPause, onNext, onForward10, isPlaying)`**: Row SpaceBetween, padding h 4, h 88. 48-dp circular icon buttons (24-dp replay/forward, 32-dp skip FILL 1) in `onSurface`. Center **`CookiePlayButton`** 88 dp: Cookie 9 accent with a 40-dp FILL 1 `pause`/`play_arrow` in onAccent.
11. **`VolumeCard(level)`**: radius 24, `surfaceContainerLow`, padding 12/16/14. Label RF 12/16 500 `onSurfaceVariant`. Row margin-top 6, gap 12: `volume_down` 24, track h 8 r 4 (`surfaceContainerHighest`, fill accent, no handle), `volume_up` 24, all icons `onSurfaceVariant`.
12. **`AccentOutlinedButton(48, icon, label)`** (02 #9): h 48, r 24, 1 dp `outline` inset stroke, accent content, padding h 18, gap 8, RF 15/20 600, icon 20. Here: `stop` « Arrêter la diffusion ».
13. **`HeroCard(container, onContainer, padding)`** (02 #3): radius 32, padding 20 (Navigateur) or 20/20/16 (Miracast).
14. **`QrCodeTile(payload)`**: 216 × 216, radius 24, bg `#FFFFFF` fixed, padding 16, QR 184 × 184 with modules `#1A1113` fixed and crisp edges.
15. **`OnContainerOutlinedButton(icon, label)`**: h 48, r 24, transparent, 1 dp inset stroke and content = the hero's **onContainer**, gap 8, RF 15/20 600, icon 20. Used in pairs with `weight(1)` and gap 8.
16. **`PulseDot(color, size = 12, period = 1.8 s)`**: solid dot + one 2-dp ring with `pulse` (scale .6 → 2.2, alpha .7 → 0, CubicBezier(0.2,0,0,1)).
17. **`StatusCard(leading, title, body)`** (waiting card): radius 24, `surfaceContainerLow`, padding 16, Row(Top) gap 14. Title RF 15/20 600 `onSurface`. Body (2 dp below) RF 13/18 400 `onSurfaceVariant`.
18. **`ExpressiveShapeIcon(shape = Cookie7 | Cookie9, size, fill, rotation = None | Spin(period) | SpinReverse(period), icon, iconSize, iconTint)`** (02 #12): here Cookie 7 at 56 dp with a 28-dp icon, SpinReverse 24 s. Cookie 9 at 88 dp is static (as the play button).
19. **`NumberedStepsCard(header, steps)`** (sibling of 02's `InfoListCard`): radius 24, `surfaceContainerLow`, padding 6/16/8. Header min-h 36, RF 14/20 600 accent. Rows min-h 48 (in the app padding 10 vertical, for steps of several lines), gap 14, 1 dp `outlineVariant` top border from row 2. **`NumberBadge`**: 28 circle, protocol container bg, protocol onContainer text, RF 13/16 700.
20. **`TintedBanner(icon, title, body, tint, onDismiss = null)`** (02 #7): radius 24, tint @12 %, padding 12/4/12/16 (in the app 12/16/12/16 without `onDismiss`), gap 12, icon 22 tint with a 2-dp top offset, title RF 14/20 600 `onSurface`, body RF 13/18 400 `onSurfaceVariant`, gap 2. Here: `help` with the Miracast tint, no dismiss.
21. **`AccentButton(Large56, icon, label, colors)`** (02 #8): h 56, r 28, padding h 28, gap 8, RF 16/20 600, icon 22. Colors = protocol accent/onAccent (Miracast) or Rose primary/onPrimary (Ajout-IP).
22. **`AllcastFilledTextField(label, value, leadingIcon, trailing = Clear | None)`**: shape RoundedCorner(16, 16, 4, 4), bg `surfaceContainerHigh`, padding 8/4/6/16, Row gap 12. Leading icon 24 `onSurfaceVariant`. Label RF 12/16 500 (`primary` when focused). Value RF 16/24 400 `onSurface`. Focused indicator: 2 dp `primary` line at the bottom, inside the shape. Trailing: 44-dp clear button with `cancel` 22 `onSurfaceVariant`, or a 12-dp spacer. Unfocused and error states are not drawn.
23. **`HistoryChip(label)`** (M3 AssistChip/SuggestionChip-like): h 32, r 8, padding start 8 / end 12, 1 dp `outlineVariant` stroke, gap 4, icon `history` 18, RF 13/18 500 `onSurfaceVariant`.
24. **`RoomFilterChip(label, selected, leadingIcon?)`** (M3 FilterChip): h 32 (44 touch), r 8, RF 13/18 600. Unselected: padding h 14 (start 8 with icon), 1 dp `outlineVariant` stroke, `onSurfaceVariant`. Selected: `primaryContainer` bg, `onPrimaryContainer` content, `check` 18, padding start 8 / end 14. In a `FlowRow` with 8/8 spacing.
25. **`FoundDeviceCard(protocolColors, name, protocolsText)`**: radius 24, `surfaceContainerLow`, padding 14/16, Row gap 14. **`DeviceIconTile`** 44 × 44, r 14, protocol container with a 24-dp `tv` FILL 1 in protocol onContainer. Texts: overline RF 12/16 600 `success`, name RF 16/22 600, meta RF 13/18 400 `onSurfaceVariant`. Trailing `check_circle` FILL 1 24 `success`.
26. **`SectionLabel(text, color = primary)`**: RF 14/20 600, padding h 4.

---

## 11. Open questions

1. **Médias tabs:** the « Vidéos » and « Musique » contents are not designed (duration badges on video tiles? a list layout for music with album art?). Does the selected tab's icon switch to FILL 1 (`movie` FILL 1 when Vidéos is selected), as « Photos » suggests?
2. **Tile tap:** photo tiles have no target. Does a tap cast immediately (and show the mini-player), or open a preview? Is there a multi-select / slideshow mode? What does the mini-player look like for a **photo** (no time or progress)?
3. **Section grouping rules:** « Aujourd’hui », then a weekday date (« Samedi 5 décembre »), then « Month · place » (« Août · Biarritz »). What are the thresholds, and where does the place come from (EXIF/location)? Plural handling for counts (« 1 photo »)?
4. **Grid bottom padding:** not specified. Proposal: `contentPadding.bottom` ≈ 200 dp when the mini-player is visible, and ≈ 124 dp (dock + 16) when it is not. Does the 150-dp scrim stay when there is no mini-player?
5. **Mini-player stop semantics:** the close button is « Arrêter la lecture » (stop the media), while the Lecteur button is « Arrêter la diffusion » (end the cast session?). Are these the same action? After stopping, does the mini-player disappear with an animation?
6. **Lecteur transition:** the `keyboard_arrow_down` back icon implies an expand/collapse from the mini-player (container transform / shared element). Confirm the motion and whether swipe-down dismisses.
7. **Cookie play button:** static in the mock, while Fondations says « formes expressives qui tournent lentement ». Should it rotate while playing (and stop when paused), or morph on press (M3 Expressive shape morph)? The paused state (`play_arrow` FILL 1) is not drawn.
8. **Seek and volume:** are both draggable? The seek handle has no gap around it (unlike the default M3 Expressive slider). The volume bar has no handle. Should the hardware volume keys drive the TV volume while Lecteur is open? Should the remaining time use a true minus « − » (U+2212) instead of « - »?
9. **« Plus d’options »** (Lecteur) and **« Aide »** (Navigateur, Miracast) have no targets. Menu and help content are not designed.
10. **Navigateur:** the connected state (a browser has opened the address) and the error state (port busy, no Wi-Fi) are not designed. Copy feedback (snackbar « Adresse copiée » ?) is not designed. The QR encodes `http://192.168.1.24:8080` (plain HTTP); confirm the scheme and the port policy. Confirm there is no dock here (it is not a device).
11. **Miracast:** which intent does « Ouvrir Smart View » fire (`Settings.ACTION_CAST_SETTINGS`, Samsung Smart View, Quick Settings)? What copy is used on non-Samsung phones (« Smart View sur ce Samsung » refers to the phone's OEM tool)? Should the disabled dock « Médias » explain itself on tap (tooltip/snackbar)?
12. **Ajout-IP states:** both text fields are drawn focused at once (primary label + 2 dp indicator). The unfocused style, the probing/loading state, the "not found" and invalid-IP error states, and the disabled « Ajouter l’appareil » state (before a device is found) are not designed. Are the history chips tappable? What does « Autre… » open? The « Nom » field has no clear button (12-dp spacer instead). Is that intentional?
13. **Ajout-IP back target** is always `Reglages`, even when the screen is opened from « Aucun appareil trouvé ». Should back return to the previous screen instead?
14. **Theming rule:** Ajout-IP keeps Rose primary, while device screens use protocol accents. Confirm this rule. Confirm also that the found-device tile takes the colors of the device's primary protocol (Cast here, although it is « aussi DLNA »).
15. **Mini-player subtitle** has `nowrap` without ellipsis in the mock. Assume ellipsis.
16. ~~On-colors for the other protocols~~ *Resolved*: the Fondations board gives every protocol's onAccent and onContainer as swatch text colors (spec 01 §1.3); they are now filled in §0.2.
