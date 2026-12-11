# 01 · Foundations & Home (Accueil) — implementation spec

Scope: **Fondations** board (tokens), **Main** (Accueil), **Accueil-selection** (TV selected + express button + floating dock), **Recherche**, **Etat-aucun-appareil**, **Etat-wifi**. Light and dark (`-sombre`) variants were diffed line by line; the only differences between light and dark files are colours and the `href` targets (`X.dc.html` → `X-sombre.dc.html`). Layout, sizes, type and animations are identical in both themes.

Sources: `design/maquette/<Name>.dc.html`, `design/maquette/<Name>-sombre.dc.html`, `design/maquette-png/<Name>(-sombre).png`, `design/maquette/canvas.json`.

## 0. Conventions

- 1 CSS px = 1 dp. `font-size` px = sp. `line-height` px = sp line height.
- Coordinates in "rendered at" notes are measured in headless Chrome on the 390 × 844 frame (x, y of the top-left corner, then w × h). They are given so the layout can be checked. They are not absolute-positioning instructions.
- French strings are verbatim. They contain real U+00A0 no-break spaces before `!` `?` `:` `»` and after `«`, and U+2019 `’` apostrophes. They also contain U+2013 `–` (en dash in device names), U+00B7 `·` (middle dot separators) and U+2026 `…`. Each string that has an NBSP also has a Kotlin literal with `\u00A0`. No narrow no-break spaces (U+202F) are used anywhere.
- Colour notation: `light / dark`.
- "≈" marks a value estimated from a PNG or inferred, not read from the HTML.
- All screen roots: `390 × 844`, `overflow:hidden`, background **surface** (`#FFF8F7 / #191113`), default text colour **onSurface** (`#22191B / #EFDFE1`), default font Roboto Flex.
- Every phone screen starts with a **32 dp empty spacer** that stands in for the status bar. In Compose, use `WindowInsets.statusBars` instead of a fixed 32 dp.

Designer annotations from `canvas.json` that apply to this group:

- Section title (t-0): `Parcours principal : Accueil → TV → Écran → Dupliquer → Session`
- Sticky note (s-0, teal): `Parcours express en 2 taps : touchez la TV recommandée, puis « Dupliquer l’écran » dans sa carte.` / `Parcours complet : carte → onglet Écran → Dupliquer → connexion → session.` / `Les écrans sont reliés : lancez Play depuis Accueil (clair ou sombre).` (The canvas notes use ordinary spaces, not NBSP.)
- Section title (t-4): `États vides et erreurs` (this band also holds Connexion perdue and Contenu protégé, specified in 02). Section title (t-fondations): `Fondations`.
- Section title (t-2): `Médias et recherche`. On the canvas, **Recherche** sits in this band (next to Médias and Lecteur, spec 03), not in the main-path band.
- Artboard titles: `Accueil · clair` / `Accueil · sombre` (Main), `Accueil · TV sélectionnée · clair/sombre`, `Recherche · clair/sombre`, `Aucun appareil trouvé · clair/sombre`, `Wi-Fi désactivé · clair/sombre`, `Fondations · couleurs, type, formes` (1200 × 1240, light only).

---

## 1. Foundations

### 1.1 Fonts

| Family | Source in mockup | Axes | Used for |
|---|---|---|---|
| **Google Sans Flex** | Bundled `assets/fc002b7f02f9778e2b4c7760acf6f948.ttf`, declared `@font-face { font-family:'Google Sans Flex'; font-weight: 1 1000 }`. fc-scan reports the internal family name "Google Sans Flex 18pt": a **variable** font with a `wght` axis and named instances Thin … Black. | wght | Brand title, page/state titles, metrics (tabular figures). Always weight **500** in this group. |
| **Roboto Flex** | Google Fonts `Roboto+Flex:wght@100..1000` | wght | Everything else (body, labels, cards, buttons). |

Fallback stack in the mockup: `'Google Sans Flex','Roboto Flex',system-ui,sans-serif` and `'Roboto Flex',Roboto,system-ui,sans-serif`.
Compose: ship both as variable fonts in `res/font` and use `FontVariation.weight(...)`. Tabular figures use `fontFeatureSettings = "tnum"`.

### 1.2 Base palette "Rose" (board section `Palette de base · Rose`)

The board shows every swatch with a label, a hex value and an on-colour (the swatch text colour). M3 role mapping is the proposed Compose `ColorScheme` slot.

| Board label (verbatim) | Hex | Text colour on swatch | Proposed M3 role |
|---|---|---|---|
| `Primaire` | `#8C4A5A` | `#FFFFFF` | light `primary` / `onPrimary` |
| `Primaire · sombre` | `#FFB1C1` | `#551D2D` | dark `primary` / `onPrimary` |
| `Conteneur primaire` | `#FFD9E0` | `#3A0718` | light `primaryContainer` / `onPrimaryContainer` |
| `Conteneur primaire · sombre` | `#713343` | `#FFD9E0` | dark `primaryContainer` / `onPrimaryContainer` |
| `Surface` | `#FFF8F7` | `#22191B` | light `surface` (= `background`) / `onSurface` |
| `Surface · sombre` | `#191113` | `#EFDFE1` | dark `surface` / `onSurface` |
| `Surface basse` | `#FCF0F1` | `#22191B` | light `surfaceContainerLow` |
| `Surface basse · sombre` | `#22191B` | `#EFDFE1` | dark `surfaceContainerLow` |
| `Surface haute` | `#F1E4E5` | `#22191B` | light `surfaceContainerHigh` |
| `Surface haute · sombre` | `#312829` | `#EFDFE1` | dark `surfaceContainerHigh` |
| `Erreur` | `#BA1A1A` | `#FFFFFF` | light `error` / `onError` |
| `Erreur · sombre` | `#FFB4AB` | `#690005` | dark `error` / `onError` |

Additional neutral roles used by the screens in this group but **not shown on the board**:

| Role (proposed) | Light | Dark | Where used |
|---|---|---|---|
| `onSurfaceVariant` | `#524345` | `#D7C1C4` | subtitles, status line, header icon tint, list secondary text, board captions |
| `outline` | `#847375` | `#9F8C8F` | idle status dot (search finished) |
| `outlineVariant` | `#D7C1C4` | `#524345` | 1 dp border of unselected filter chips |
| `surfaceContainerHighest` | `#EBDEE0` | `#3C3234` | neutral media tags; 120 dp empty-state cookie |
| `primary @ 12 %` | `rgba(140,74,90,0.12)` | `rgba(255,177,193,0.12)` | "Astuce" tip card background (primary with 12 % alpha) |
| caret | `#8C4A5A` | `#FFB1C1` | search field caret (= primary) |

The board's lead text says the app supports `palette Rose (ou couleurs dynamiques)`: dynamic colour (Material You) is an allowed alternative to Rose. Protocol accents (1.3) are fixed brand colours and do **not** follow dynamic colour (≈, inferred).

### 1.3 Protocol accents (board section `Accents par protocole`)

Each protocol has 4 tones per theme. **Accent** fills the expressive shape, primary buttons, the badge and the selected dock item. **On-accent** is used for the icon and text on top of an accent. **Conteneur** is the card or dock background. **On-conteneur** is the text and icons on the container.

| Protocol | Board descriptor (verbatim) | Light Accent / on | Light Conteneur / on | Dark Accent / on | Dark Conteneur / on | Shape | Protocol icon |
|---|---|---|---|---|---|---|---|
| **Google Cast** | `Reprend l’accent Wi-Fi` | `#3A5BA9` / `#FFFFFF` | `#DAE2FF` / `#001946` | `#B1C5FF` / `#002C71` | `#23438F` / `#DAE2FF` | Cookie 9 | `cast` (device-dependent, see note) |
| **AirPlay** | `Reprend l’accent Bluetooth` | `#5E4DB2` / `#FFFFFF` | `#E6DEFF` / `#1A0063` | `#CBBEFF` / `#2F1A83` | `#46339A` / `#E6DEFF` | Trèfle 4 (clover) | `airplay` |
| **Miracast** | `Reprend l’accent SDR` | `#006A6A` / `#FFFFFF` | `#9CF1F0` / `#002020` | `#80D5D4` / `#003737` | `#004F4F` / `#9CF1F0` | Cookie 7 | `connected_tv` |
| **DLNA** | `Reprend l’accent Réseau mobile` | `#2F6A3E` / `#FFFFFF` | `#B2F1BA` / `#00210C` | `#97D5A0` / `#003919` | `#155129` / `#B2F1BA` | Cookie 12 | `live_tv` |
| **Navigateur web** | `Reprend l’accent GNSS` | `#7F5700` / `#FFFFFF` | `#FFDEA6` / `#281800` | `#F8BD49` / `#432C00` | `#604100` / `#FFDEA6` | Orbite | `language` |

On the board, swatch labels are `Accent` and `Conteneur`, under the sub-headings `Clair` and `Sombre`. Each swatch's text colour is the on-colour listed above. In dark mode the icon on an accent shape is the **dark on-accent**, e.g. `#002C71` on `#B1C5FF`, not white.

Note on icons: the device icon inside the shape depends on the **device type**, not only the protocol. On Main, "TV du salon – Philips" (Google Cast TV) uses `tv` and "Chromecast Bureau" (Google Cast dongle) uses `cast`.

### 1.4 Typography

#### Styles shown on the board (`Typographie` section; sample → caption, verbatim)

| Sample (verbatim) | Spec caption (verbatim) | Family | Size/Line | Weight | Letter-spacing | Other |
|---|---|---|---|---|---|---|
| `Allcast` | `Google Sans Flex 32/40 · titre de l’accueil` | Google Sans Flex | 32/40 | 500 | −0.3 px | — |
| `Que montrer sur la TV ?` | `Google Sans Flex 26/32 · titres d’état et de page` | Google Sans Flex | 26/32 | 500 | 0 | — |
| `12:47 · 8,4 Mb/s` | `Google Sans Flex 28/32 chiffres tabulaires · métriques` | Google Sans Flex | 28/32 | 500 | 0 | `font-variant-numeric: tabular-nums` |
| `TV du salon – Philips` | `Roboto Flex 18/24 600 · cartes` | Roboto Flex | 18/24 | 600 | 0 | — |
| `Bonjour ! Sur quel écran on projette aujourd’hui ?` | `Roboto Flex 14/20 · textes` | Roboto Flex | 14/20 | 400 | 0 | — |

Board captions use Roboto Flex 12/16 400 `#524345`.

#### Complete style inventory for this group (proposed token names)

| Token (proposed) | Family | Size/Line | Weight | LS | Used by |
|---|---|---|---|---|---|
| `brandTitle` | GSF | 32/40 | 500 | −0.3 | "Allcast" home header |
| `stateTitle` | GSF | 26/32 | 500 | 0 | Empty-state titles (`text-wrap: balance`) |
| `metric` | GSF | 28/32 | 500 | 0 | metrics (tnum). Board only in this group. |
| `cardTitleLarge` | RF | 18/24 | 600 | 0 | Hero/recommended card title |
| `cardTitle` | RF | 17/22 | 600 | 0 | Grid tile titles, "Un autre écran ?", board protocol names |
| `listTitle` | RF | 16/22 | 600 | 0 | Search result rows (single line, ellipsis) |
| `input` | RF | 16/24 | 400 | 0 | Search field text |
| `buttonLarge` | RF | 16/20 | 600 | 0 | 56 dp primary pill button |
| `stateBody` | RF | 15/22 | 400 | 0 | Empty-state description (max-width 300, balance) |
| `body` | RF | 14/20 | 400 | 0 | Home greeting |
| `button` | RF | 14/20 | 600 | 0 | Express 40 dp button, dock selected pill label |
| `sectionHeader` | RF | 14/20 | 600 | 0 | "Appareils"/"Médias" headers (primary colour), board h2 |
| `tipTitle` | RF | 14/20 | 600 | 0 | "Astuce" |
| `statusLabel` | RF | 13/18 | 500 | 0 | Discovery status line |
| `supporting` | RF | 13/18 | 400 | 0 | Card subtitles (opacity .85), list subtitles, tip body |
| `chipLabel` / `textButton` | RF | 13/18 | 600 | 0 | Filter chips, text buttons |
| `countLabel` | RF | 12/16 | 600 | 0 | "5 appareils" |
| `badge` | RF | 12/16 | **700** | +0.3 | "Recommandé" badge |
| `tag` | RF | 11/14 | 600 | 0 | Protocol/media tags in search rows |
| `caption` | RF | 12/16 | 400 / 500 / 600 | 0 | Board only: descriptors 400, shape labels 500, "Clair/Sombre" 600 |
| `swatch` | RF | 11/14 | 600 (name) / 400 tnum (hex, opacity .85) | 0 | Board only |
| `boardTitle` | GSF | 48/56 | 500 | −0.5 | Board only: "Allcast · fondations" |
| `boardLead` | RF | 16/24 | 400 | 0 | Board only, `#524345`, max-width 760 |

### 1.5 Expressive shapes (board section `Formes`)

All shapes are drawn in a `viewBox 0 0 100 100` that is scaled to the container (56 dp in cards and board headers, 72 dp in the board shape row, 120 dp in empty states). The glyph sits on top, centred: 28 dp in a 56 shape, 26 dp in the orbit of the "browser" card, 32 dp in a 72 shape, and 52 dp in a 120 shape.

Board row (verbatim labels, left → right, gap 40, every item a 72 dp shape in `#8C4A5A` with a white `cast` 32 dp glyph and a label 10 dp below): `Cookie 9`, `Trèfle 4`, `Cookie 12`, `Cookie 7`, `Carré arrondi`, `Orbite`.

#### Cookies (SVG `<path>` polygons of 270 points)

Analysing the path coordinates shows that each cookie is a **pure sinusoidal radius modulation** around (50, 50):

`r(θ) = mid + amp · cos(N · (θ + 90°))`, sampled every 1.333° (270 vertices). There is one bump pointing straight **up** (12 o'clock). The fit residual is ≤ 0.04 units.

| Shape | N bumps | Outer r (of 50) | Inner r | Inner/outer | mid | amp | Normalised (radius = 1) | Protocol |
|---|---|---|---|---|---|---|---|---|
| **Cookie 9** | 9 (every 40°) | 49.95 | 41.28 | **0.826** | 45.62 | 4.34 | mid 0.912, amp 0.087 | Google Cast; also the empty-state illustration |
| **Cookie 12** | 12 (every 30°) | 50.00 | 42.58 | **0.852** | 46.29 | 3.71 | mid 0.926, amp 0.074 | DLNA |
| **Cookie 7** | 7 (every 51.43°) | 49.96 | 38.18 | **0.764** | 44.07 | 5.89 | mid 0.881, amp 0.118 | Miracast |

Because the bump count is odd, Cookie 9 and Cookie 7 are not vertically symmetric. Their bounding box is 0.06…97.33 (C9) and 0.07…95.77 (C7) in y. The shape is still centred on (50, 50), not on its bounding box.
Compose: either build a `Shape`/`Path` from the formula above (exact match), or use the M3 Expressive `MaterialShapes.Cookie9Sided / Cookie12Sided / Cookie7Sided` (close, not identical, see Open questions).

#### Trèfle 4 (Clover 4)

The union of 4 circles of r = 30 centred at (30,30), (70,30), (30,70) and (70,70) in the 100 box. The bounding box is the full 100 × 100. Concave notches sit at the middle of each side, 7.64 units deep: the circle edge at x = 50 is y = 30 − √(30² − 20²) ≈ 7.64. The centre is fully covered. It is not rotated, so the lobes sit at the diagonals. Equivalent to M3 `MaterialShapes.Clover4Leaf` rotated 45° (≈).

#### Carré arrondi (rounded square) + pulse ring

- A square of **0.857 × container** with corner radius **≈ 0.355 × its side**: 48 dp with r 17 in a 56 container, 62 dp with r 22 in a 72 container. The square is filled with the accent and centred.
- A **pulse ring** sits behind it: a circle of 40 dp in a 56 container (51 dp in 72), border **2 dp** accent, no fill, animated with `pulse`.
- The square rotates (`spin 30s`).

#### Orbite (orbit)

- A static filled disc: **44 dp in a 56 container** (57 dp in 72; ratio 0.786), accent colour.
- A dashed ring: SVG `viewBox 0 0 56 56`, `circle cx 28 cy 28 r 27`, `stroke-width 2`, `stroke-dasharray 5 4`, no fill, accent colour. It scales with the container, so the stroke is ≈ 2.57 dp at 72. The ring rotates (`spin 8s linear infinite`).

### 1.6 Motion

Keyframes are defined in every file (only `spin`, `spinr` and `pulse` are used in this group; `blink` is defined but unused here):

| Keyframe | Definition | Easing |
|---|---|---|
| `spin` | `to { transform: rotate(360deg) }` | `linear`, infinite (clockwise) |
| `spinr` | `to { transform: rotate(-360deg) }` | `linear`, infinite (counter-clockwise) |
| `pulse` | `0% { scale(.6); opacity .7 } → 100% { scale(2.2); opacity 0 }` | `cubic-bezier(.2,0,0,1)` (= M3 "standard" easing), infinite, delay 0 |
| `blink` | `0%,100% { opacity 1 } 50% { opacity .25 }` | unused in this group |

Usages in this group:

| Element | Animation |
|---|---|
| Google Cast Cookie 9 (hero card) | `spin 30s linear infinite` |
| AirPlay Clover 4 | `spinr 40s linear infinite` |
| Google Cast rounded square (Chromecast tile) | square `spin 30s`; ring `pulse 2.4s cubic-bezier(.2,0,0,1)` |
| DLNA Cookie 12 | `spin 36s linear infinite` |
| Miracast Cookie 7 | `spinr 24s linear infinite` |
| Navigateur Orbit dashed ring | `spin 8s linear infinite` (the disc does not rotate) |
| Empty-state Cookie 9 (120 dp) | `spin 40s linear infinite` |
| Discovery "live" dot ring | `pulse 1.8s cubic-bezier(.2,0,0,1) infinite` |
| Board: Fondations protocol header shapes | **static** (except the Orbit ring `spin 8s`) |
| Board: `Formes` row | static, except Carré arrondi (`spin 30s` + `pulse 2.4s`) and Orbite (`spin 8s`) |

Only the shape layer rotates. The glyph on top stays upright. No transitions between screens are defined in the mockup.

### 1.7 Elevation, shadows, scrims

| Use | Light | Dark |
|---|---|---|
| Selected card shadow | `0 10px 24px rgba(70,20,35,0.28)` | `0 10px 24px rgba(0,0,0,0.6)` |
| Floating dock shadow | `0 8px 22px rgba(70,20,35,0.28)` | `0 8px 22px rgba(0,0,0,0.6)` |
| Bottom fade scrim behind the dock | `linear-gradient(to bottom, rgba(255,248,247,0), rgba(255,248,247,0.92), #FFF8F7)`, height 150 | `linear-gradient(to bottom, rgba(25,17,19,0), rgba(25,17,19,0.92), #191113)` |

All other cards are flat (tonal colour only, no shadow, no border). The light shadow colour is `#461423` at 28 % (a rose-tinted shadow).

### 1.8 Fondations board layout (1200 × 1240, light only)

- Root: background `#FFF8F7`, text `#22191B`. Inner column padding **56 (top/bottom) × 64 (left/right)**, gap **48**.
- **Header**: h1 `Allcast · fondations` (GSF 48/56 500, ls −0.5). Then p (margin-top 8, max-width 760, RF 16/24 400 `#524345`): `Le système d’All Radio Tools appliqué à la diffusion : palette Rose (ou couleurs dynamiques), Google Sans Flex et Roboto Flex, formes expressives qui tournent lentement. Chaque protocole hérite de l’accent d’un réseau.`
- **Section h2 style** (all 4 sections): RF 14/20 600 `#8C4A5A`, margin-bottom 16. Texts: `Accents par protocole`, `Palette de base · Rose`, `Typographie`, `Formes`.
- **Accents par protocole**: grid of 5 equal columns, gap 24 (column ≈ 195 wide). Each column is a vertical stack with gap 8:
  1. Header row (gap 12, centred vertically): 56 dp shape in the light accent with a white 28 dp protocol glyph. Next to it, a name (RF 17/22 600) and a descriptor (RF 12/16 400 `#524345`).
  2. `Clair` (RF 12/16 600 `#524345`, margin-top 6).
  3. Swatch `Accent` (light).
  4. Swatch `Conteneur` (light).
  5. `Sombre` (same style as `Clair`).
  6. Swatch `Accent` (dark).
  7. Swatch `Conteneur` (dark).

  **Swatch**: height 44, radius 12, padding 6 × 10, column centred vertically. Name RF 11/14 600, hex RF 11/14 400 tnum at opacity .85. Text colour = on-colour.
- A 2-column grid (gap 48) holds:
  - Left, **Palette de base · Rose**: a 3-column grid with gap 12. Each cell is a light swatch, a 6 dp spacer, then a dark swatch. Row 1: Primaire, Conteneur primaire, Surface. Row 2: Surface basse, Surface haute, Erreur. The label `Conteneur primaire · sombre` wraps to 2 lines and overflows its 44 dp swatch (mockup artefact).
  - Right, **Typographie**: a column with gap 10 of sample/caption pairs (see 1.4).
- **Formes**: a row with gap 40. Each item is a column (centred, gap 10) with a 72 dp shape and a label (RF 12/16 500 `#524345`).

### 1.9 Floating dock (`nav aria-label="Appareil sélectionné"`)

This is the per-device bottom bar shown once a device is selected (Accueil-selection, and also Ecran / Medias / Miracast). It is a pill that floats above the content.

| Property | Value |
|---|---|
| Position | `absolute`, centred horizontally (`left 50%`, `translateX(-50%)`), **bottom 44 dp** from the frame bottom |
| Size | height **64**. Width hugs content: **252 dp** in every observed state (48 + 6 + 128 + 6 + 48 + 2×8). Rendered at 69,736 252×64. |
| Padding / gap | padding **8** all sides; gap **6** between items; items centred vertically |
| Corner radius | **32** (full pill) |
| Background | **protocol container** of the selected device: Google Cast `#DAE2FF / #23438F`; Miracast `#9CF1F0 / #004F4F` |
| Shadow | `0 8 22 rgba(70,20,35,0.28)` light / `0 8 22 rgba(0,0,0,0.6)` dark |
| Behind it | the full-width 150 dp bottom fade scrim (1.7), `pointer-events:none` |

Items, left → right:

1. **Leading circle button**: 48 × 48, radius 50 %, transparent, 24 dp icon in on-container (`#001946 / #DAE2FF`).
   - Accueil-selection: icon `close`, `aria-label="Désélectionner"`, links to **Main**. It clears the selection.
   - Ecran / Medias / Miracast (other specs): icon `grid_view` (outline), `aria-label="Tous les appareils"`, links to Main.
2. **Écran tab** and 3. **Médias tab**. The **selected** tab expands into a labelled pill and the other tab collapses to icon only:
   - **Selected**: min-width **128**, height **48**, radius **24**, background **protocol accent** (`#3A5BA9 / #B1C5FF`), content on-accent (`#FFFFFF / #002C71`). Padding 0 × 20, gap 6, content centred. Icon 24 dp **filled** (`screen_share` FILL 1 for Écran, `photo_library` FILL 1 for Médias). Label RF 14/20 600 (`Écran` / `Médias`).
   - **Unselected**: 48 × 48, radius 24, transparent. Icon 24 dp **outline** (FILL 0) in on-container. `aria-label` = tab name (`Médias` / `Écran`).
   - **Disabled** (Miracast, where Médias is unavailable): the unselected style at `opacity .38`, rendered as a `button`.
   - In Accueil-selection the selected tab is **Écran** (link to `Ecran`) and the Médias tab links to `Medias`.

Compose: one `FloatingDock(protocol, selectedTab, leading = Dismiss|AllDevices, mediaEnabled)` composable. Specs 02 and 03 call the same component `DeviceFloatingToolbar`; this section is the canonical definition. Selection changes could animate the pill width (≈, not specified).

---

## 2. Screen: Main (Accueil) — `Main.dc.html` / `Main-sombre.dc.html`

**Purpose**: home screen. It shows the live discovery status on the current Wi-Fi, the recommended (last-used) TV as a hero card, the other discovered devices as protocol-coloured tiles, and an entry point to the web-browser receiver.

### 2.1 Interaction map

| Element | Target (light / dark) | Label |
|---|---|---|
| Search icon button | `Recherche.dc.html` / `Recherche-sombre.dc.html` | `aria-label="Rechercher"` |
| Settings icon button | `Reglages.dc.html` / `Reglages-sombre.dc.html` | `aria-label="Réglages"` |
| Hero card "TV du salon – Philips" (whole card) | `Accueil-selection(-sombre).dc.html` (selects the TV) | — |
| Tile "Apple TV Chambre" | `Connexion-PIN(-sombre).dc.html` (AirPlay code pairing) | — |
| Tile "Chromecast Bureau" | **not interactive** in the mockup (`div`) | — |
| Tile "Freebox Player" | **not interactive** in the mockup (`div`) | — |
| Tile "TV Cuisine – Samsung" | `Miracast(-sombre).dc.html` | — |
| Row card "Un autre écran ?" | `Navigateur(-sombre).dc.html` | — |

### 2.2 Layout tree (top → bottom)

```
Root 390×844, bg surface (#FFF8F7 / #191113), column
├─ Spacer h32 (status bar)
├─ HeaderRow  padding 12 (top) 12 (right) 0 (bottom) 24 (left), row, align top, gap 8   [rendered 0,32 390×96]
│  ├─ TitleBlock (weight 1)
│  │  ├─ h1 "Allcast"  brandTitle, onSurface                                [24,44 242×40]
│  │  └─ p greeting   body 14/20, onSurfaceVariant, margin-top 4 (wraps to 2 lines)  [24,88 242×40]
│  ├─ IconButton 48×48 circle, bg surfaceContainerHigh (#F1E4E5 / #312829), icon search 24 onSurfaceVariant (#524345 / #D7C1C4)  [274,44]
│  └─ IconButton 48×48 circle, same style, icon settings 24                  [330,44]
└─ Main  padding 20 (top) 16 (sides) 16 (bottom), column, gap 12            [starts y=128]
   ├─ DiscoveryStatusRow  h32, padding 0×4, row, centred, gap 10            [16,148 358×32]
   │  ├─ LiveDot 10×10: filled circle primary (#8C4A5A / #FFB1C1) + ring 10×10, border 2 primary, anim pulse 1.8s
   │  ├─ Text (weight 1) statusLabel 13/18 500 onSurfaceVariant
   │  └─ Text countLabel 12/16 600 onSurfaceVariant
   ├─ HeroDeviceCard (Google Cast, recommended)  min-h 156, radius 28, padding 16, column   [16,192 358×156]
   │     bg container #DAE2FF / #23438F, content colour on-container #001946 / #DAE2FF
   │  ├─ Row space-between, align top, gap 8
   │  │  ├─ ProtocolShape 56: Cookie 9 accent (#3A5BA9 / #B1C5FF), spin 30s; glyph tv 28 on-accent (#FFFFFF / #002C71)
   │  │  └─ Badge "Recommandé": h28, padding 0×10, radius 14, bg accent, fg on-accent, gap 4,
   │  │       star (filled) 16 + text badge 12/16 700 ls .3, nowrap   [237,208 121×28]
   │  ├─ Spacer flex 1, min 12 (22 here because of the 156 min-height)
   │  ├─ Title cardTitleLarge 18/24 600                                       [32,286]
   │  └─ Subtitle supporting 13/18 400, opacity .85, margin-top 4             [32,314]
   ├─ Grid 2 equal columns, gap 12 (column 173 wide)                          [16,360 358×344]
   │  ├─ DeviceTile AirPlay "Apple TV Chambre"     [16,360 173×166]
   │  ├─ DeviceTile Google Cast "Chromecast Bureau" [201,360 173×166]
   │  ├─ DeviceTile DLNA "Freebox Player"          [16,538 173×166]
   │  └─ DeviceTile Miracast "TV Cuisine – Samsung" [201,538 173×166]
   └─ BrowserRowCard  min-h 80, radius 28, padding 12 12 12 16, row, centred, gap 14   [16,716 358×84]
      bg #FFDEA6 / #604100, content #281800 / #FFDEA6
      ├─ Orbit 56: disc 44 accent (#7F5700 / #F8BD49) + dashed ring (spin 8s) accent; glyph language 26 on-accent (#FFFFFF / #432C00)
      ├─ Column (weight 1): title cardTitle 17/22 600; subtitle supporting 13/18, opacity .85, margin-top 2 (wraps 2 lines)
      └─ chevron_right 24, colour on-container (#281800 / #FFDEA6)
   (main ends at y = 816; nothing below; no bottom bar on Main)
```

**DeviceTile** (grid tile): min-height **164**, radius **28**, padding **16**, column. Background = protocol container, content colour = on-container. Contents:

1. ProtocolShape 56.
2. Spacer (flex 1, min 12).
3. Title: cardTitle 17/22 600. It may wrap to 2 lines: "Apple TV Chambre", "Chromecast Bureau" and "TV Cuisine – Samsung" wrap in the 141 dp text width.
4. Subtitle: 13/18 400, opacity .85, margin-top 4.

Tiles in a row stretch to equal height (166 here). A 1-line title is pushed to the bottom by the spacer.

| Tile | Container / on (light) | Container / on (dark) | Shape (accent L / D) | Animation | Glyph (on-accent L / D) |
|---|---|---|---|---|---|
| Apple TV Chambre | `#E6DEFF` / `#1A0063` | `#46339A` / `#E6DEFF` | Clover 4 (`#5E4DB2` / `#CBBEFF`) | `spinr 40s` | `airplay` FILL1 28 (`#FFFFFF` / `#2F1A83`) |
| Chromecast Bureau | `#DAE2FF` / `#001946` | `#23438F` / `#DAE2FF` | Rounded square 48 r17 + pulse ring 40, 2 dp (`#3A5BA9` / `#B1C5FF`) | square `spin 30s`, ring `pulse 2.4s` | `cast` FILL1 28 (`#FFFFFF` / `#002C71`) |
| Freebox Player | `#B2F1BA` / `#00210C` | `#155129` / `#B2F1BA` | Cookie 12 (`#2F6A3E` / `#97D5A0`) | `spin 36s` | `live_tv` FILL1 28 (`#FFFFFF` / `#003919`) |
| TV Cuisine – Samsung | `#9CF1F0` / `#002020` | `#004F4F` / `#9CF1F0` | Cookie 7 (`#006A6A` / `#80D5D4`) | `spinr 24s` | `connected_tv` FILL1 28 (`#FFFFFF` / `#003737`) |

### 2.3 Strings (verbatim)

| Key (proposed) | Text | Kotlin literal |
|---|---|---|
| app_title | `Allcast` | |
| home_greeting | `Bonjour ! Sur quel écran on projette aujourd’hui ?` | `"Bonjour\u00A0! Sur quel écran on projette aujourd’hui\u00A0?"` |
| discovery_searching | `Recherche sur le Wi-Fi « Maison »…` (the SSID `Maison` is dynamic) | `"Recherche sur le Wi-Fi «\u00A0%1$s\u00A0»…"` |
| discovery_count | `5 appareils` (plural: `%d appareils`) | |
| badge_recommended | `Recommandé` | |
| device names | `TV du salon – Philips`, `Apple TV Chambre`, `Chromecast Bureau`, `Freebox Player`, `TV Cuisine – Samsung` (U+2013 en dash) | |
| device subtitles | `Salon · Google Cast · utilisée hier soir`, `Chambre · AirPlay`, `Bureau · Google Cast`, `Salon · DLNA`, `Cuisine · Miracast` (pattern `Pièce · Protocole[ · dernière utilisation]`) | |
| browser_title | `Un autre écran ?` | `"Un autre écran\u00A0?"` |
| browser_subtitle | `Ouvrez Allcast dans n’importe quel navigateur` | |
| cd_search / cd_settings | `Rechercher` / `Réglages` | |

### 2.4 States

- Live discovery: the dot pulses (1.8s). Compare with Etat-aucun-appareil, where the dot is static grey `outline` and the text changes.
- Card press/hover states are not specified in the mockup. Use the M3 default ripple in on-container (≈).

---

## 3. Screen: Accueil-selection (TV selected) — `Accueil-selection(-sombre).dc.html`

**Purpose**: the result of tapping the recommended TV on Main. The TV card is lifted and outlined and gains the express action **« Dupliquer l’écran »**. All other cards are dimmed and become non-interactive. The floating dock appears. This is the 2-tap express path from annotation s-0.

> **Owner's decision (December 2026), overriding the mockup:** the dock comes up with **no tab selected** (as in All
> Radio Tools: the user then picks what to do, « Écran »); the cards no longer name the protocol (their subtitle is
> the state only); the selected card lists the device's protocols as a single choice between its subtitle and the
> express button (« Diffuser avec », one h40 r20 row each, the picked one in the accent, a star on the recommended
> one, then « Recommandé · en direct » or how the picked one mirrors). The recommended protocol is preselected; a
> pick lasts while the card stays selected. The Médias tab is gone (Allcast casts the screen only).

### 3.1 Interaction map

| Element | Target (light / dark) | Label |
|---|---|---|
| Search / Settings header buttons | `Recherche` / `Reglages` (same as Main) | `Rechercher` / `Réglages` |
| Selected card, top area (shape, badge, title, subtitle) | `Ecran(-sombre).dc.html` (device screen page) | — |
| Button "Dupliquer l’écran" | `Connexion(-sombre).dc.html` (connecting → session) | — |
| Dimmed tiles and browser card | **not interactive** (rendered as `div`) | — |
| Dock: close | `Main(-sombre).dc.html` | `aria-label="Désélectionner"` |
| Dock: Écran pill (selected) | `Ecran(-sombre).dc.html` | text `Écran` |
| Dock: Médias | `Medias(-sombre).dc.html` | `aria-label="Médias"` |

### 3.2 Layout tree (differences from Main)

The header, status row (still live and pulsing), main padding and grid are **identical to Main**. Changes:

```
Main column (as Main; content now overflows below the frame and is clipped: main runs 128→860)
├─ DiscoveryStatusRow (unchanged)
├─ SelectedDeviceCard  layout 358×200 at 16,192; column; min-h 156; radius 28; padding 16
│     bg #DAE2FF / #23438F; content #001946 / #DAE2FF
│     position relative, z-index 1
│     transform scale(1.03) about the centre        → visual 368.7×206 at 10.6,189
│     outline 3 dp solid accent (#3A5BA9 / #B1C5FF), outline-offset 3 dp (ring follows the 28 corner radius,
│        so the ring is ≈ 3–6 dp outside the edge with ≈ 31–34 dp radii; the surface shows in the 3 dp gap)
│     shadow 0 10 24 rgba(70,20,35,.28) / rgba(0,0,0,.6)
│  ├─ Link area (flex 1, column): identical content to the Main hero (Cookie 9 spin 30s + tv glyph, "Recommandé" badge,
│  │     spacer min 12, title 18/24 600, subtitle 13/18 .85 margin-top 4)
│  └─ Wrapper margin-top 14
│     └─ ExpressButton: width 100% (326), height 40, radius 20, bg accent (#3A5BA9 / #B1C5FF), fg on-accent (#FFFFFF / #002C71),
│          padding 0×16, row centred, gap 8; icon cast (FILL1) 18; label button 14/20 600, nowrap
├─ Grid (same 2×2, gap 12) — each tile: opacity .5, transform scale(.96) about its own centre, non-interactive
└─ BrowserRowCard — opacity .5, scale(.96), non-interactive (mostly hidden under the scrim and dock)
Overlay (absolute, last in z-order):
├─ BottomScrim  full width, height 150, bottom 0, gradient surface→transparent (see 1.7), no pointer events   [0,694 390×150]
└─ FloatingDock (section 1.9): bg #DAE2FF / #23438F; [close] [Écran pill selected, accent] [photo_library outline]   [69,736 252×64]
```

Dimmed tiles keep their spin and pulse animations (≈ the CSS still animates them). Grid rows: 404–570 and 582–748 (layout). The browser card is at 760–844 (layout).

### 3.3 Strings

| Key | Text |
|---|---|
| action_mirror_screen | `Dupliquer l’écran` |
| dock_tab_screen | `Écran` |
| dock_tab_media / cd | `Médias` |
| cd_deselect | `Désélectionner` |
| dock_semantics | `Appareil sélectionné` (nav `aria-label`) |

### 3.4 State variants summary

| State | Opacity | Scale | Outline | Shadow | z |
|---|---|---|---|---|---|
| Normal card (Main) | 1 | 1 | — | — | 0 |
| Selected card | 1 | **1.03** | 3 dp accent, offset 3 | yes | 1 |
| Dimmed card (another card is selected) | **.5** | **.96** | — | — | 0 |

---

## 4. Screen: Recherche — `Recherche(-sombre).dc.html`

**Purpose**: unified search across discovered devices and local media. This is a static frame with the query `salon` and the filter `Tout` active. There is no keyboard or IME in the mockup.

### 4.1 Interaction map

| Element | Target | Label |
|---|---|---|
| Back arrow | `Main(-sombre).dc.html` | `aria-label="Retour"` |
| Clear button | none (button) — clears the query | `aria-label="Effacer"` |
| Search field | readonly `input`, value `salon` | `aria-label="Rechercher un appareil ou un média"` |
| Chips `Tout` / `Appareils` / `Médias` | toggle buttons (`aria-pressed` true/false/false) — single-select filter | — |
| Row "TV du salon – Philips" | `Ecran(-sombre).dc.html` | — |
| Row "Freebox Player" and the 3 media rows | not interactive in the mockup (`div`) | — |

**Allcast note**: the app departs from the mockup here. A device row shows no protocol Tag (the protocol is chosen on
Home), and a tap goes back to Home with the device selected (`Accueil-selection`: its card with « Diffuser avec », the
dock with nothing chosen), not to `Ecran`. The media rows and the `Médias` filter are gone (screen casting only).

### 4.2 Layout tree

```
Root 390×844, bg surface, column
├─ Spacer h32
├─ SearchBar  margin 8 (top) 12 (right) 8 (bottom) 8 (left) → 370×56 at 8,40; radius 28; bg surfaceContainerHigh (#F1E4E5 / #312829);
│     row centred, NO inner padding
│  ├─ IconButton 48×48 transparent circle: arrow_back 24, onSurface (#22191B / #EFDFE1)
│  ├─ TextField (weight 1): input 16/24 400 onSurface, transparent, no border, caret primary (#8C4A5A / #FFB1C1)
│  └─ IconButton 48×48 transparent: close 24, onSurfaceVariant (#524345 / #D7C1C4)
├─ FilterChipRow  padding 0×16, row, gap 8; chips 32 high at y 104 (each button has ±6 invisible vertical padding → 44 touch target)
│  ├─ Chip selected "Tout": h32, padding 0 14 0 8, radius 8, bg primaryContainer (#FFD9E0 / #713343), fg onPrimaryContainer (#3A0718 / #FFD9E0),
│  │     gap 4, leading check 18 (same fg), label chipLabel 13/18 600   [16,104 70.3×32]
│  ├─ Chip "Appareils": h32, padding 0×14, radius 8, no fill, 1 dp inset border outlineVariant (#D7C1C4 / #524345),
│  │     label 13/18 600 onSurfaceVariant (#524345 / #D7C1C4)   [94.3,104 84.7×32]
│  └─ Chip "Médias": same as Appareils   [187,104 72.2×32]
└─ Main  padding 12 (top) 16 (sides) 24 (bottom), column, gap 8
   ├─ SectionHeader "Appareils": sectionHeader 14/20 600 primary (#8C4A5A / #FFB1C1), padding 8 4 0 (h 28)   [16,148]
   ├─ Group column gap 4                                                    [16,184 358×140]
   │  ├─ ResultRow (first)  radius 24 24 8 8   [16,184 358×68]
   │  └─ ResultRow (last)   radius 8 8 24 24   [16,256 358×68]
   ├─ SectionHeader "Médias" (same style + margin-top 8 → 16 above it)      [16,340]
   └─ Group column gap 4                                                    [16,376 358×212]
      ├─ ResultRow (first)  radius 24 24 8 8
      ├─ ResultRow (middle) radius 8
      └─ ResultRow (last)   radius 8 8 24 24
```

**ResultRow** (a segmented list item; corners depend on position in the group):

- Padding 12 × 14, row centred, gap 14, background surfaceContainerLow (`#FCF0F1 / #22191B`). Height 68.
- Leading **44 × 44, radius 14**:
  - Device row: a tile with bg = protocol container and a 24 dp glyph in on-container.
  - Media row: a 44 × 44 thumbnail, clipped to radius 14.
- Text column (weight 1):
  - Title: listTitle 16/22 600 onSurface, single line with ellipsis.
  - Subtitle: supporting 13/18 400 onSurfaceVariant, single line with ellipsis.
- Trailing **Tag**: radius 999 (pill), padding 4 × 10, tag 11/14 600, h 22.
  - Device: bg protocol container, fg on-container.
  - Media: bg surfaceContainerHighest (`#EBDEE0 / #3C3234`), fg onSurfaceVariant (`#524345 / #D7C1C4`).

| Row | Leading | Title | Subtitle | Tag (light bg/fg; dark bg/fg) |
|---|---|---|---|---|
| 1 | tile `#DAE2FF`/`#23438F`, glyph `tv` FILL1 24 `#001946`/`#DAE2FF` | `TV du salon – Philips` | `Salon · prête` | `Google Cast` `#DAE2FF`/`#001946`; `#23438F`/`#DAE2FF` |
| 2 | tile `#B2F1BA`/`#155129`, glyph `live_tv` FILL1 24 `#00210C`/`#B2F1BA` | `Freebox Player` | `Salon · prête` | `DLNA` `#B2F1BA`/`#00210C`; `#155129`/`#B2F1BA` |
| 3 | thumbnail "flowers" | `Déco du salon` | `Album · 24 photos` | `Photos` (neutral) |
| 4 | thumbnail "birthday cake" | `Anniversaire au salon` | `Vidéo · 3:42 · samedi 5 déc.` | `Vidéo` (neutral) |
| 5 | thumbnail "vinyl" | `Salon jazz` | `Playlist · 18 titres` | `Musique` (neutral) |

Media thumbnails are placeholder illustrations (inline SVG, 100 × 100 viewBox, `slice`). They are **identical in dark mode**:

- Flowers: bg `#FDE7EE`; stems `M30 100V58 M52 100V46 M72 100V62`, stroke `#5E8C5A` 3. Each flower is 4 circles of r 6, with a centre circle of r 4 in `#FFD166`. Pink `#F48FB1` @ (30,56), lavender `#B39DDB` @ (52,44), orange `#FFB074` @ (72,60).
- Cake: bg `#F7D6E0`; floor rect y74 h26 `#E8B4C4`; cake rect x24 y50 w52 h28 rx4 `#FFF3E6`; frosting drip path `#F29CB6`; candles 4 × 14–16 rx1.5 (`#7FB3E8`, `#9ED3A0`, `#7FB3E8`); flames `#FFC24D`.
- Vinyl: bg `#2B2320`; ring r34 stroke `#E3A75B` width 10; label r14 `#F6E1C3`; hole r4 `#2B2320`.

In the app, these are real media thumbnails (≈).

### 4.3 Strings

| Key | Text |
|---|---|
| cd_back | `Retour` |
| cd_clear | `Effacer` |
| search_hint / cd | `Rechercher un appareil ou un média` (field label; no visible placeholder in the mockup) |
| filter_all / filter_devices / filter_media | `Tout` / `Appareils` / `Médias` |
| section_devices / section_media | `Appareils` / `Médias` |
| device_ready | `Salon · prête` (pattern `Pièce · prête`) |
| media subtitles | `Album · 24 photos`, `Vidéo · 3:42 · samedi 5 déc.`, `Playlist · 18 titres` |
| media type tags | `Photos`, `Vidéo`, `Musique` |
| protocol tags | `Google Cast`, `DLNA` |

---

## 5. Screen: Etat-aucun-appareil (no device found) — `Etat-aucun-appareil(-sombre).dc.html`

**Purpose**: the Home empty state after a finished scan that found nothing. It offers a rescan, a manual IP entry and a dismissible tip.

### 5.1 Interaction map

| Element | Target | Label |
|---|---|---|
| Search / Settings | `Recherche` / `Reglages` (same as Main) | `Rechercher` / `Réglages` |
| Primary button "Relancer la recherche" | `Main(-sombre).dc.html` (restarts discovery) | — |
| Text button "Ajouter par adresse IP" | `Ajout-IP(-sombre).dc.html` | — |
| Tip close | button (dismisses the tip) | `aria-label="Masquer ce conseil"` |

### 5.2 Layout tree

```
Root column (full height)
├─ Spacer 32
├─ HeaderRow (identical to Main)                                   [0,32 390×96]
├─ StatusWrapper padding 20 16 0
│  └─ StatusRow h32, padding 0×4, gap 10
│     ├─ Dot 10×10 static, outline colour (#847375 / #9F8C8F) — no pulse ring
│     └─ Text statusLabel 13/18 500 onSurfaceVariant (weight 1) — no count
├─ CenterRegion (weight 1, content centred vertically)             [y 180→712]
│  └─ Column centred, padding 0×16, text-align centre               [block 0,261 390×370]
│     ├─ EmptyShape 120×120: Cookie 9 fill surfaceContainerHighest (#EBDEE0 / #3C3234), spin 40s linear;
│     │     glyph wifi_find 52 onSurfaceVariant (#524345 / #D7C1C4)    [135,261]
│     ├─ Title stateTitle GSF 26/32 500 onSurface, margin-top 28, balance   [y 409]
│     ├─ Body stateBody 15/22 400 onSurfaceVariant, margin-top 10, max-width 300, balance (2 lines)   [45,451 300×44]
│     ├─ margin-top 28 → PrimaryPillButton: h56, radius 28, padding 0×28, gap 8, bg primary (#8C4A5A / #FFB1C1),
│     │     fg onPrimary (#FFFFFF / #551D2D); icon refresh 22; label buttonLarge 16/20 600, nowrap   [72.3,523 245.4×56]
│     └─ margin-top 8 → TextButton: h44, radius 22, padding 0×12, gap 2, transparent, fg primary (#8C4A5A / #FFB1C1),
│           textButton 13/18 600   [117.1,587 155.7×44]
└─ TipWrapper padding 0 16 32
   └─ TipCard radius 24, bg primary @12 % (rgba(140,74,90,.12) / rgba(255,177,193,.12)), padding 12 4 12 16,
        row align top, gap 12                                       [16,712 358×100]
      ├─ Icon wrapper padding-top 2: lightbulb 22, primary (#8C4A5A / #FFB1C1)
      ├─ Column (weight 1), gap 2: title tipTitle 14/20 600 onSurface; body supporting 13/18 400 onSurfaceVariant (3 lines)
      └─ IconButton 44×44 circle transparent (margin −4 0): close 22, onSurface (#22191B / #EFDFE1)
```

### 5.3 Strings

| Key | Text | Kotlin literal |
|---|---|---|
| discovery_done | `Recherche terminée sur « Maison »` | `"Recherche terminée sur «\u00A0%1$s\u00A0»"` |
| empty_title | `Aucun appareil trouvé` | |
| empty_body | `Vérifiez que la TV est allumée et reliée au même Wi-Fi que ce téléphone : « Maison ».` | `"Vérifiez que la TV est allumée et reliée au même Wi-Fi que ce téléphone\u00A0: «\u00A0%1$s\u00A0»."` |
| action_rescan | `Relancer la recherche` | |
| action_add_ip | `Ajouter par adresse IP` | |
| tip_title | `Astuce` | |
| tip_deep_sleep | `Une TV en veille profonde ne répond pas : allumez-la avec sa télécommande, puis relancez.` | `"Une TV en veille profonde ne répond pas\u00A0: allumez-la avec sa télécommande, puis relancez."` |
| cd_dismiss_tip | `Masquer ce conseil` | |

---

## 6. Screen: Etat-wifi (Wi-Fi off) — `Etat-wifi(-sombre).dc.html`

**Purpose**: the Home blocking state when Wi-Fi is disabled. Discovery is impossible, so there is **no status row**.

### 6.1 Interaction map

| Element | Target | Label |
|---|---|---|
| Search / Settings | `Recherche` / `Reglages` | `Rechercher` / `Réglages` |
| Primary button "Activer le Wi-Fi" | `button`, no target in the mockup. Expected: turn Wi-Fi on (Android 10+: `Settings.Panel.ACTION_WIFI` panel) (≈) | — |
| Text button "Paramètres Wi-Fi" | `button`, no target. Expected: open system Wi-Fi settings (`Settings.ACTION_WIFI_SETTINGS`) (≈) | — |

### 6.2 Layout tree

```
Root column
├─ Spacer 32
├─ HeaderRow (identical to Main)
└─ CenterRegion (weight 1, centred vertically, padding-bottom 72 → optical centre raised)   [y 128→844]
   └─ Column centred, padding 0×16, text centred                    [block 0,265 390×370]
      ├─ EmptyShape 120: Cookie 9 surfaceContainerHighest (#EBDEE0 / #3C3234), spin 40s; glyph wifi_off 52 onSurfaceVariant
      ├─ Title (margin-top 28) stateTitle 26/32 500 onSurface
      ├─ Body (margin-top 10, max-width 300, balance) stateBody 15/22 onSurfaceVariant (2 lines)
      ├─ margin-top 28 → PrimaryPillButton (as 5.2): icon power_settings_new 22   [97.1,527 195.8×56]
      └─ margin-top 8 → TextButton (as 5.2)                          [131.8,591 126.5×44]
```

### 6.3 Strings

| Key | Text |
|---|---|
| wifi_off_title | `Le Wi-Fi est désactivé` |
| wifi_off_body | `Allcast trouve vos écrans sur le Wi-Fi de la maison. Activez-le pour commencer.` |
| action_enable_wifi | `Activer le Wi-Fi` |
| action_wifi_settings | `Paramètres Wi-Fi` |

---

## 7. Icon index (Material Symbols Rounded, wght 400 assumed)

Each icon was identified by rendering the inline paths (viewBox `0 -960 960 960`) and re-checked byte for byte against `@material-symbols/svg-400` 0.50.0 (Rounded). "—" in the Fill column means the FILL 0 and FILL 1 paths are identical (fill-agnostic). "Path start" lets you verify against the source.

| Material Symbol | Fill | Size(s) dp | Where | Path start |
|---|---|---|---|---|
| `search` | — | 24 | Home header button | `M378-329q-108.16 0-183.08-75…` |
| `settings` | 0 (outline gear, solid centre dot) | 24 | Home header button | `M421-80q-14 0-25-9t-13-23l-15-94…` |
| `tv` | 1 | 28 (shape), 24 (search tile) | Google Cast TV (TV du salon) | `M140-200q-24 0-42-18t-18-42v-520…` (157 chars) |
| `star` | 1 | 16 | "Recommandé" badge | `M480-269 294-157q-8 5-17 4.5…` |
| `airplay` | 1 | 28 | AirPlay shape | `M328-119q-10.73 0-16.87-7…` |
| `cast` | 1 | 28 (shape), 18 (express button), 32 (board shapes) | Chromecast tile, "Dupliquer l’écran", board | `M881-220q0 24.75-17.62 42.37…` |
| `live_tv` | 1 | 28, 24 | DLNA shape, search tile | `m429-379 181-116q14-9 14-25…` (byte-identical to `live_tv-fill` in `@material-symbols/svg-400` 0.50.0, which ships no separate `ondemand_video` file; earlier drafts called it `ondemand_video`) |
| `connected_tv` | 1 | 28 | Miracast shape | `M140-200q-24 0-42-18t-18-42v-520…` (719 chars) |
| `language` | — | 26 (Main), 28 (board) | Navigateur web orbit | `M323-111.5Q250-143 196-197…` |
| `chevron_right` | — | 24 | Browser row trailing | `M530-481 353-658q-9-9-8.5-21…` |
| `close` | — | 24 (dock, search), 22 (tip) | Désélectionner, Effacer, Masquer ce conseil | `M480-438 270-228q-9 9-21 9…` |
| `screen_share` | 1 (selected) / 0 (unselected) | 24 | Dock "Écran" tab | `M449-533h81v52q0 5.25…` |
| `photo_library` | 0 (unselected) / 1 (selected) | 24 | Dock "Médias" tab | `m506-413-56-72q-5-6-12-5.5…` (FILL 0) / `M345-377h391L609-548…` (FILL 1) |
| `grid_view` | 0 | 24 | Dock leading "Tous les appareils" (Ecran/Medias/Miracast) | `M180-510q-24.75 0-42.37-17.63…` |
| `arrow_back` | — | 24 | Search bar "Retour" | `m274-450 227 227q9 9 9 21…` |
| `check` | — | 18 | Selected filter chip | `m378-332 363-363q9-9 21.5-9…` |
| `wifi_find` | 0 | 52 | No device found | `M460-141 46-554q-9-9-13.5-21…` |
| `refresh` | — | 22 | "Relancer la recherche" | `M480-160q-133 0-226.5-93.5…` |
| `lightbulb` | 0 | 22 | "Astuce" tip | `M422.5-103.5Q399-127 399-161h162…` |
| `wifi_off` | — | 52 | Wi-Fi disabled | `M784-91 411-463q-42 10-78 29.5…` |
| `power_settings_new` | — | 22 | "Activer le Wi-Fi" | `M480-80q-82 0-155-31.5t-127.5-86…` |

---

## 8. Components (one composable each)

| Component | Spec |
|---|---|
| **AllcastTheme** | Rose `ColorScheme` light/dark (1.2), plus a `ProtocolColors` CompositionLocal with accent/onAccent/container/onContainer per protocol and theme (1.3). Typography tokens from 1.4. |
| **ProtocolShape(protocol, size, glyph, animated)** | The shape layer (Cookie 9 / Clover 4 / Cookie 7 / Cookie 12 / Orbit, or a rounded square with pulse) filled with accent. It rotates per 1.6 while the glyph stays upright. Glyph = on-accent, size 28 in 56 / 32 in 72 / 26 for the orbit in the browser card. Sizes used: 56, 72, 120 (empty state, neutral colours). |
| **CookieShape(n, mid, amp)** | `Shape` from `r(θ)=mid+amp·cos(n(θ+90°))`. Presets: C9 (0.912, 0.087), C12 (0.926, 0.074), C7 (0.881, 0.118), with radius normalised to 1 = half the size. |
| **Clover4Shape** | Union of 4 circles r = 0.3·size at (0.3, 0.3), (0.7, 0.3), (0.3, 0.7), (0.7, 0.7). |
| **OrbitBadge** | Disc 0.786·size accent + dashed ring (r = 27/56·size, stroke 2/56·size, dash 5/4 in 56 units), ring `spin 8s`. |
| **PulseRing** | Circle with a 2 dp border in the given colour. Scale .6→2.2 and alpha .7→0 over 1.8s (status dot) or 2.4s (device), easing (0.2, 0, 0, 1), infinite. |
| **HomeHeader** | 32 status-bar inset. Row padding 12/12/0/24, gap 8: title block (Allcast 32/40 GSF 500, −0.3 ls; greeting 14/20 onSurfaceVariant, mt 4) + 2 × **TonalIconButton** (48 circle, surfaceContainerHigh, 24 icon onSurfaceVariant). |
| **DiscoveryStatusRow(state, ssid, count?)** | h32, padding 0×4, gap 10. Dot 10: live = primary + PulseRing 1.8s; done = outline, static. Label 13/18 500 onSurfaceVariant; optional count 12/16 600. |
| **DeviceHeroCard(device, recommended, selected, dimmed)** | min-h 156, radius 28, padding 16, container colours. Top row: shape 56 + RecommendedBadge. Spacer ≥12. Title 18/24 600. Subtitle 13/18 α.85 mt4. When selected: ExpressButton (mt 14), scale 1.03, 3 dp accent outline at 3 dp offset, shadow. When dimmed: α.5, scale .96, disabled. |
| **RecommendedBadge** | h28, padding 0×10, radius 14, accent bg, on-accent; filled star 16 + gap 4 + 12/16 700 ls .3. |
| **ExpressButton** | full width, h40, radius 20, accent bg, on-accent; cast 18 + gap 8 + 14/20 600. |
| **DeviceTile(device)** | min-h 164, radius 28, padding 16, container colours; shape 56, spacer ≥12, title 17/22 600 (up to 2 lines), subtitle 13/18 α.85 mt4. Equal heights per grid row; 2 columns with gap 12. |
| **BrowserEntryCard** | min-h 80, radius 28, padding 12/12/12/16, gap 14, Navigateur container colours; OrbitBadge 56 + language 26; title 17/22 600 + subtitle 13/18 α.85 mt2; chevron_right 24. |
| **FloatingDock** | Section 1.9: h64, padding 8, gap 6, radius 32, protocol container bg, shadow; leading 48 circle (close or grid_view); tabs Écran/Médias with a selected accent pill (min-w 128, h48, r24, 24 filled icon + 14/20 600 label, padding 0×20, gap 6), unselected 48 icon-only outline, disabled α.38. Bottom 44 dp. Paired with **BottomFadeScrim** (150 dp, surface gradient 0 → .92 → 1). |
| **SearchBar** | 56 high, radius 28, surfaceContainerHigh, margins 8/12/8/8, no inner padding; 48 back button (arrow_back onSurface), text field 16/24 with primary caret, 48 clear button (close onSurfaceVariant). |
| **FilterChip(selected)** | h32, radius 8, 13/18 600. Selected: primaryContainer bg, onPrimaryContainer fg, check 18, padding 0 14 0 8, gap 4. Unselected: 1 dp outlineVariant inset border, onSurfaceVariant text, padding 0×14. Touch target 44 (6 dp invisible vertical padding). Row gap 8, padding 0×16. |
| **SectionHeader** | 14/20 600 primary, padding 8 4 0. |
| **SegmentedResultRow(position)** | padding 12×14, gap 14, surfaceContainerLow, h68. Radii: first 24/24/8/8, middle 8, last 8/8/24/24, single ≈ 24 (not shown). Rows in a group are 4 apart. Leading 44 r14 tile/thumbnail; title 16/22 600 ellipsis; subtitle 13/18 onSurfaceVariant ellipsis; trailing Tag. |
| **Tag(style)** | pill, padding 4×10, 11/14 600. Protocol style: container/on-container. Neutral style: surfaceContainerHighest/onSurfaceVariant. |
| **EmptyState(icon, title, body, primaryAction, secondaryAction)** | 120 Cookie 9 surfaceContainerHighest spin 40s + 52 icon onSurfaceVariant. Title 26/32 GSF 500 (mt 28). Body 15/22 onSurfaceVariant max-w 300 (mt 10). PrimaryPillButton (mt 28). TextButton (mt 8). Centred column with padding 0×16. |
| **PrimaryPillButton** | h56, radius 28, padding 0×28, gap 8, primary/onPrimary, icon 22, 16/20 600. |
| **TextButton (small)** | h44, radius 22, padding 0×12, gap 2 (for an optional icon), primary text 13/18 600, transparent. Same component as 02 `AccentTextButton` (accent colour instead of primary). |
| **TipCard** | radius 24, primary @12 % bg, padding 12/4/12/16, gap 12, top-aligned. Icon 22 primary (pt 2). Title 14/20 600 + body 13/18 onSurfaceVariant (gap 2). 44 close button with a 22 icon (margin −4 vertical). |

---

## 9. Open questions

1. **Cookie geometry**: should the app reproduce the mockup's exact sinusoidal cookies (formula in 1.5) or use the M3 Expressive `MaterialShapes.Cookie9Sided/12Sided/7Sided` and `Clover4Leaf`? The library shapes use rounded-polygon geometry, so bump depth and roundness differ slightly. Clover 4 here is 4 overlapping circles with lobes on the diagonals.
2. **Google Cast has two shapes**: the board maps Google Cast to Cookie 9, but on Main "Chromecast Bureau" uses the **Carré arrondi + pulse ring** and the "TV du salon" uses Cookie 9. Is the rounded square meant for Cast dongles, for "currently active/streaming" devices, or for "just discovered" devices (the pulse suggests a live state)? The board's Formes row also lists Carré arrondi without a protocol.
3. **Icon per device type**: the Google Cast TV uses `tv`, the Chromecast uses `cast`. Is there a full device-type → icon mapping (TV, dongle, set-top box, …)? Freebox (DLNA) uses `live_tv`, Samsung (Miracast) uses `connected_tv`.
4. **Recommended logic**: the hero card is shown for the TV "utilisée hier soir" with the badge "Recommandé". What are the rules: last used, same room, signal strength? What happens with no history? (Presumably all devices are then shown as tiles.)
5. **Non-interactive tiles**: "Chromecast Bureau" and "Freebox Player" are not links in the mockup. In the app, tapping any card should presumably select it (like TV du salon → Accueil-selection) and open its protocol flow. Should tapping a grid tile select it in place (hero treatment) or go straight to its flow, as Apple TV → Connexion-PIN and TV Cuisine → Miracast do in the mockup?
6. **Selection transition**: no motion is specified for select/deselect (scale 1.03/.96, opacity .5, outline, dock entrance). Should we use M3 Expressive spring motion (≈)? And should dimmed shapes keep rotating?
7. **Scrolling**: Main fits in 844 dp, but Accueil-selection overflows (content to y 860) and is clipped under the scrim and dock. The list is presumably a `LazyColumn` with bottom content padding ≥ 64 + 44 to clear the dock. Is the header sticky or does it scroll with the list?
8. **Dock bottom offset**: is 44 dp meant to include the gesture navigation bar? Should it be `navigationBars inset + ≈20 dp`?
9. **Discovery count** "5 appareils" counts the 5 devices (not the browser card). Is there a singular `1 appareil` / zero form? While searching, is the count live?
10. **Etat-wifi actions** have no targets: confirm "Activer le Wi-Fi" = Wi-Fi settings panel (apps cannot toggle Wi-Fi on Android 10+) and "Paramètres Wi-Fi" = full Wi-Fi settings.
11. **Etat-aucun-appareil**: "Relancer la recherche" links to Main (scan restart). Should a scanning sub-state exist in between (Main with a pulsing dot and no cards yet)? Does the tip dismissal persist?
12. **Recherche**: no empty-result or no-query state, no keyboard, no placeholder text, and the filter behaviour is only implied by `aria-pressed`. Is the search local over discovered devices plus MediaStore? Is `Salon · prête` a status ("ready") that has other values (e.g. `occupée`, `hors ligne`)?
13. **Dynamic colour**: the board says "palette Rose (ou couleurs dynamiques)". When dynamic colour is on, do the protocol accents stay fixed (assumed yes) and do only the Rose roles switch?
14. ~~**`settings` glyph**~~ *Resolved*: the path is byte-identical to Material Symbols Rounded `settings` FILL 0 (wght 400, `@material-symbols/svg-400` 0.50.0), and the tip icon is `lightbulb` FILL 0 (not `lightbulb_2`).
15. **Board label overflow**: `Conteneur primaire · sombre` wraps inside a 44 dp swatch. This is a board artefact only, with no app impact.
16. Surface roles not observed (`surfaceContainerLowest`, `surfaceContainer`, `surfaceDim/Bright`, secondary/tertiary). Should they be generated from the Rose seed with Material Theme Builder?
