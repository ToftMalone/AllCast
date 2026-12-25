# 02 · Cast flow: Écran → Connexion (→ PIN) → Session → errors

Source files (all in `/home/user/AllCast/design/maquette/`, PNGs in `../maquette-png/`):

| Screen (artboard title in `canvas.json`) | Light | Dark | Frame |
|---|---|---|---|
| Écran de l’appareil | `Ecran.dc.html` | `Ecran-sombre.dc.html` | 390 × 844 |
| Connexion en cours | `Connexion.dc.html` | `Connexion-sombre.dc.html` | 390 × 844 |
| Connexion · code AirPlay | `Connexion-PIN.dc.html` | `Connexion-PIN-sombre.dc.html` | 390 × 844 |
| Session active | `Session.dc.html` | `Session-sombre.dc.html` | 390 × 844 |
| Session · infos techniques | `Session-infos.dc.html` | `Session-infos-sombre.dc.html` | 390 × **1216** |
| Connexion perdue | `Etat-connexion-perdue.dc.html` | `…-sombre.dc.html` | 390 × 844 |
| Contenu protégé | `Etat-contenu-protege.dc.html` | `…-sombre.dc.html` | 390 × 844 |

Conventions: 1 CSS px = 1 dp, font-size px = sp. "RF" = Roboto Flex, "GSF" = Google Sans Flex (bundled variable TTF, weights 1–1000). Type is written `size/line-height weight`. Colors are written `light / dark`. Positions marked "(measured)" were taken by laying out the HTML in headless Chrome, as `x,y w×h` from the top-left of the 390-wide frame. Text widths depend on the font, but the vertical positions follow from the CSS. "≈" marks values estimated from the PNG.

Designer annotations that apply here (`canvas.json`):
- Title band: « Parcours principal : Accueil → TV → Écran → Dupliquer → Session »
- Sticky note s-0 (teal), three paragraphs: « Parcours express en 2 taps : touchez la TV recommandée, puis « Dupliquer l’écran » dans sa carte. » / « Parcours complet : carte → onglet Écran → Dupliquer → connexion → session. » / « Les écrans sont reliés : lancez Play depuis Accueil (clair ou sombre). » (verbatim with line breaks in `00-index.md`)
- Title band t-4: « États vides et erreurs ». On the canvas, **Connexion perdue** and **Contenu protégé** sit in this band (with Aucun appareil trouvé and Wi-Fi désactivé from spec 01), not in the main-path band.

The light and dark files differ only in colors (I diffed them token by token; there are no layout or text differences). Each dark file links to the `-sombre` version of its targets.

---

## 0. Color roles used in this flow (light / dark)

On these screens the device's **protocol accent replaces the app's Rose primary**. Here the device is Google Cast, so every "primary" element is Cast blue. Rose primary `#8C4A5A` does not appear in any of these 7 screens.

| Role (proposed token name) | Light | Dark | Used for |
|---|---|---|---|
| `surface` | `#FFF8F7` | `#191113` | screen background, chips on container cards, phone illustration screen |
| `onSurface` | `#22191B` | `#EFDFE1` | default text, back/close icons, banner title, keypad digits |
| `onSurfaceVariant` | `#524345` | `#D7C1C4` | subtitles, secondary text, overflow icon, backspace, metric labels/units, InfoRow labels |
| `outline` | `#847375` | `#9F8C8F` | outlined-button 1 dp stroke, pending-step ring, unselected radio |
| `outlineVariant` | `#D7C1C4` | `#524345` | 1 dp dividers inside settings/InfoRow cards, hatch strokes in the illustration |
| `surfaceContainerLow` | `#FCF0F1` | `#22191B` | unselected option card, steps card, settings card, Infos row, metric tiles, keypad keys |
| `surfaceContainerHigh` | `#F1E4E5` | `#312829` | segmented-control track, PIN boxes |
| `surfaceContainerHighest` (inferred name) | `#EBDEE0` | `#3C3234` | cookie behind the « Connexion perdue » icon |
| `error` | `#BA1A1A` | `#FFB4AB` | blinking "live" dot |
| **Cast accent** (`protocolAccent`) | `#3A5BA9` | `#B1C5FF` | filled buttons, selected segment, switch track, icons in chips, section headers, spinner arc, rings and cookie in Connexion, selected-card outline |
| **Cast onAccent** | `#FFFFFF` | `#002C71` | content on accent (button label/icon, switch thumb, selected segment label, cast glyph on cookie) |
| **Cast container** | `#DAE2FF` | `#23438F` | hero card, selected option card, floating toolbar |
| **Cast onContainer** | `#001946` | `#DAE2FF` | content on container |
| Cast accent @ 20 % (spinner track) | `rgba(58,91,169,0.2)` | `rgba(177,197,255,0.2)` | circular-progress track |
| onContainer @ 22 % (illustration) | `rgba(0,25,70,0.22)` | `rgba(218,226,255,0.22)` | inactive bits in the « Écran entier » phone drawing |
| AirPlay accent | `#5E4DB2` | `#CBBEFF` | focused PIN box ring and caret (Connexion-PIN) |
| success (= DLNA accent) | `#2F6A3E` | `#97D5A0` | « Prête » dot, completed-step check |
| warning | `#8A5A00` | `#F8BD49` | warning-banner icon |
| warning container | `rgba(138,90,0,0.12)` | `rgba(248,189,73,0.12)` | warning/advice banner background (warning color at 12 % alpha) |
| floating shadow | `rgba(70,20,35,0.28)` | `rgba(0,0,0,0.6)` | floating toolbar shadow |
| theme-independent | `#0E0B0C`, `#000000`, `#120E1C`, `#2A2338`, `rgba(255,255,255,.7/.75/.55)`, illustration colors | same | live preview, TV mock-ups |

Protocol color mapping (from `Fondations.dc.html`, « Accents par protocole »). Accent / Container per theme:

| Protocol | Inherits accent of | Light accent | Light container | Dark accent | Dark container |
|---|---|---|---|---|---|
| Google Cast | Wi-Fi | `#3A5BA9` | `#DAE2FF` | `#B1C5FF` | `#23438F` |
| AirPlay | Bluetooth | `#5E4DB2` | `#E6DEFF` | `#CBBEFF` | `#46339A` |
| Miracast | SDR | `#006A6A` | `#9CF1F0` | `#80D5D4` | `#004F4F` |
| DLNA | Réseau mobile | `#2F6A3E` | `#B2F1BA` | `#97D5A0` | `#155129` |
| Navigateur web | GNSS | `#7F5700` | `#FFDEA6` | `#F8BD49` | `#604100` |

Only the Cast onContainer/onAccent values (`#001946`/`#DAE2FF`, `#FFFFFF`/`#002C71`) are used by this group's screens. The on-colors of every protocol are given on the Fondations board as the text color of each swatch (see `01-foundations-home.md` §1.3): onAccent light is `#FFFFFF` for all five; onAccent dark is AirPlay `#2F1A83`, Miracast `#003737`, DLNA `#003919`, Navigateur `#432C00`; onContainer light/dark is AirPlay `#1A0063`/`#E6DEFF`, Miracast `#002020`/`#9CF1F0`, DLNA `#00210C`/`#B2F1BA`, Navigateur `#281800`/`#FFDEA6`. Note that the warning color `#8A5A00` (light) is **not** the Navigateur accent `#7F5700`, although the dark value `#F8BD49` is the same for both.

---

## 1. Shared chrome

### 1.1 Status-bar spacer
Every screen starts with an empty block 32 dp tall (`height:32px`). No status-bar icons are drawn. In Compose, use `WindowInsets.statusBars` padding (the 32 dp only stands in for it).

### 1.2 Top app bar ("DeviceTopBar"), used on Écran, Session, Session-infos, Connexion perdue, Contenu protégé
This section is the canonical definition. The same bar (same metrics) is used by Médias, Lecteur, Navigateur, Miracast and Ajout-IP (spec 03 §1.2, with leading/trailing variants) and by Réglages (spec 04 `SettingsTopAppBar`).
- Container: height **64**, `Row(verticalAlignment = Center)`, horizontal gap **4**, padding **start 4 / end 8**, transparent (sits on `surface`). No elevation, divider or scroll tint.
- Leading: icon button **48 × 48**, circular, transparent. Icon **`arrow_back`** (Rounded, FILL 0) **24 dp**, `onSurface` `#22191B / #EFDFE1`. aria-label « Retour ». Measured: button at 4,40; icon at 16,52.
- Title column (`weight(1)`, minWidth 0), measured 56,42 274×44:
  - Title: **GSF 22/28 500**, `onSurface`, single line, ellipsis. Text: « TV du salon – Philips » (en dash U+2013 surrounded by normal spaces).
  - Subtitle: **RF 12/16 400**, `onSurfaceVariant` `#524345 / #D7C1C4`, single line, ellipsis. Text per screen:
    - Écran: « Écran · Google Cast » (pattern « <onglet> · <protocole> », middle dot U+00B7)
    - Session, Session-infos, Contenu protégé: « Duplication en cours »
    - Connexion perdue: « Duplication interrompue »
- Trailing: icon button **48 × 48**, circular, transparent. Icon **`more_vert`** **24 dp**, `onSurfaceVariant`. aria-label « Plus d’options ». In the mock it has no target and no menu. On **Connexion perdue** there is no overflow button: an empty 48-dp-wide spacer keeps the title position.
- There is **no help icon** in this group.

### 1.3 Close-only bar ("CloseBar"), used on Connexion and Connexion-PIN
- Container `padding: 4 4 0` (height 52 with the button). Icon button 48 × 48 circular transparent at 4,36. Icon **`close`** 24 dp `onSurface`. aria-label « Annuler ».
- No title.

### 1.4 Content column ("main")
Écran, Session, Session-infos and Contenu protégé use the same content column: `Column`, padding **top 4, horizontal 16, bottom 24**, **vertical gap 12**. Content width = 358.

---

## 2. Écran (`Ecran.dc.html`), device page, « Écran » tab

**Purpose.** Second step of the main path (Accueil → TV → **Écran** → Dupliquer → Session). The user picks what to mirror (whole screen or a single app), sees a privacy tip about notifications, and starts mirroring.

**Interaction map**
| Element | Target / behavior |
|---|---|
| Back « Retour » | `Accueil-selection.dc.html` (Home with this TV selected) |
| « Plus d’options » | no target (overflow menu, TBD) |
| Option card « Écran entier » | `button aria-pressed="true"`, toggles selection (single-select with the other card) |
| Option card « Une seule appli » | `button aria-pressed="false"` |
| « Masquer ce conseil » (close on tip) | dismisses the DND banner (no target in mock) |
| CTA « Dupliquer l’écran » | `Connexion.dc.html` |
| Toolbar « Tous les appareils » | `Main.dc.html` |
| Toolbar « Écran » (selected) | current tab (button, no target) |
| Toolbar « Médias » | `Medias.dc.html` |

Incoming links: Accueil-selection (card body and its « Écran » button), Connexion (Annuler ×2), Session/Session-infos/Contenu protégé (Retour), Medias (toolbar), Recherche (device result).

**Layout tree (top → bottom)**
```
Screen  bg surface #FFF8F7 / #191113, text onSurface
├─ StatusSpacer 32
├─ DeviceTopBar (title « TV du salon – Philips », subtitle « Écran · Google Cast », more_vert)
├─ main (padding 4/16/24, gap 12)                                   measured 0,96 390×556
│  ├─ HeroCard (section)                                            16,100 358×138
│  │   radius 32, bg Cast container #DAE2FF / #23438F, content color onContainer #001946 / #DAE2FF
│  │   padding top 20, horizontal 20, bottom 16
│  │  ├─ Chip row: FlowRow, gap 8 (h and v), children top-aligned
│  │  │  ├─ StatusChip « Prête » (success dot)                     36,120 62×28
│  │  │  ├─ InfoChip [cast FILL1 18] « Google Cast »               106,120 120×32
│  │  │  └─ InfoChip [hd FILL1 18] « Full HD »                     234,120 90×32
│  │  ├─ Title  margin-top 14  GSF 26/32 500  « Que montrer sur la TV ? »   36,166
│  │  └─ Body   margin-top 4   RF 14/20 400, alpha .85  « Choisissez, puis touchez « Dupliquer l’écran ». »
│  ├─ Option grid: 2 equal columns, gap 12                           16,250 358×192
│  │  ├─ SelectableOptionCard « Écran entier »  (selected)          16,250 173×192
│  │  └─ SelectableOptionCard « Une seule appli » (unselected)      201,250 173×192
│  ├─ AdviceBanner (DND tip, dismissible)                            16,454 358×82
│  ├─ PrimaryButton (full width) [cast FILL1 22] « Dupliquer l’écran »  16,548 358×56 → Connexion
│  └─ Footnote  margin-top −4 (= 8 below the button)  RF 12/16 400 onSurfaceVariant, centered
│        « Android vous demandera de confirmer le partage. »         16,612 358×16
├─ Bottom scrim (absolute, left/right 0, bottom 0, height 150, pointer-events none)
│     vertical gradient surface@0 → surface@0.92 → surface@1
│     light rgba(255,248,247,0) → rgba(255,248,247,0.92) → #FFF8F7
│     dark  rgba(25,17,19,0)   → rgba(25,17,19,0.92)   → #191113
└─ DeviceFloatingToolbar (absolute, centered, bottom 44)            69,736 252×64
```

**Hero card details**
- StatusChip « Prête »: height **28**, padding h **10**, radius **14** (full pill), bg `surface` (`#FFF8F7 / #191113`), gap 6. Dot **8 × 8** circle, success `#2F6A3E / #97D5A0` (static, no animation). Label **RF 12/16 500** `onSurface`.
- InfoChip: height **32**, padding h **12**, radius **10**, bg `surface`, gap 6. Icon **18 dp** in Cast accent `#3A5BA9 / #B1C5FF`. Label **RF 13/18 500** `onSurface`. Icons: **`cast`** (FILL 1, solid screen with waves) for « Google Cast », **`hd`** (FILL 1) for « Full HD ».
- The 28-dp status chip and the 32-dp info chips are **top-aligned**, not centered: the row uses default stretch and the chips have fixed heights. This is visible in the PNG.
- Title text: `Que montrer sur la TV ?` (NBSP before « ? »).
- Body text: `Choisissez, puis touchez « Dupliquer l’écran ».` (NBSP inside the guillemets, typographic apostrophe U+2019).

**SelectableOptionCard** (a `button`, whole card is the hit target)
- Radius **28**, padding **16**, `Column` gap **12**, text-align start. Height comes from content (192 here; both cards stretch to the row height).
- Row 1: `Row(SpaceBetween, Top)` holding the illustration (**52 × 88**) and the selection indicator (**24 dp**).
- Row 2: title **RF 16/22 600**, then description with margin-top **2**, **RF 13/18 400**.
- States:

| | Selected (« Écran entier ») | Unselected (« Une seule appli ») |
|---|---|---|
| bg | Cast container `#DAE2FF / #23438F` | `surfaceContainerLow` `#FCF0F1 / #22191B` |
| content color | onContainer `#001946 / #DAE2FF` | `onSurface` `#22191B / #EFDFE1` |
| outline | **3 dp solid Cast accent** `#3A5BA9 / #B1C5FF`, **offset 3 dp** outside the card (a gap ring that follows the 28 radius, so the outer ring radius is ≈ 34) | none |
| indicator | **`check_circle`** FILL 1, 24, accent | **`radio_button_unchecked`** (plain ring), 24, `outline` `#847375 / #9F8C8F` |
| description color | onContainer at alpha **.85** | `onSurfaceVariant` `#524345 / #D7C1C4`, alpha 1 |
| elevation | none | none |

- Texts:
  - « Écran entier » / « Tout ce qui s’affiche, notifications comprises »
  - « Une seule appli » / « Seule l’appli choisie, le reste reste privé »
- Illustration « Écran entier » (vector, viewBox 0 0 64 108 drawn at 52 × 88):
  - phone body `rect(2,2,60,104, rx12)` fill onContainer (`#001946 / #DAE2FF`)
  - screen `rect(6,6,52,96, rx9)` fill `surface`
  - status bits `rect(12,12,16,3, rx1.5)` and `rect(40,12,12,3, rx1.5)` fill onContainer@22 %
  - top bar `rect(12,19,40,5, rx2.5)` fill accent at opacity .55
  - 3×3 app grid of `9×9 rx3` squares at x ∈ {13,26,39}, y ∈ {28,42,56}. The diagonal (13,28), (26,42), (39,56) is filled with accent; the others with onContainer@22 %
  - dock `rect(12,80,40,14, rx5)` onContainer@22 %
- Illustration « Une seule appli » (same viewBox and size):
  - body `rect(2,2,60,104, rx12)` fill `onSurfaceVariant` (`#524345 / #D7C1C4`)
  - screen `rect(6,6,52,96, rx9)` fill `surface`
  - privacy hatching in the upper area: path `M10 20l8-8M10 32l20-20M10 44l32-32M14 52l38-38M26 52l26-26M38 52l14-14`, stroke `outlineVariant` (`#D7C1C4 / #524345`), width 2, round caps
  - shared-app window `rect(10,40,44,58, rx7)` fill `outline` (`#847375 / #9F8C8F`), containing `rect(16,48,20,4, rx2)`, `rect(16,58,32,20, rx4)` at opacity .85, and `rect(16,84,24,4, rx2)`, all filled with `surface`
- Make the illustrations ImageVectors parameterized by the 4 role colors so they theme correctly.

**AdviceBanner (DND tip)**
- Radius **24**, bg warning container `rgba(138,90,0,0.12) / rgba(248,189,73,0.12)`, padding **top 12, end 4, bottom 12, start 16**, `Row(Top)` gap **12**.
- Leading icon **`notifications_off`** (outlined bell with slash) **22 dp**, warning `#8A5A00 / #F8BD49`, with 2 dp top padding.
- Text column (`weight 1`, gap 2):
  - title **RF 14/20 600** `onSurface`: « Vos notifications seront visibles »
  - body **RF 13/18 400** `onSurfaceVariant`: `Activez « Ne pas déranger » pour les garder pour vous.`
- Trailing dismiss: icon button **44 × 44** circular transparent, margins −4 top and bottom (it overhangs the padding), icon **`close`** **22 dp** `onSurface`. aria-label « Masquer ce conseil ». Measured 326,462.
- No shadow.

**PrimaryButton (large, 56)**
- Width fill (here), height **56**, radius **28**, bg accent `#3A5BA9 / #B1C5FF`, content onAccent `#FFFFFF / #002C71`, padding h **28**, gap **8**. Label **RF 16/20 600**, single line. Leading icon **22 dp**: **`cast`** FILL 1. Label « Dupliquer l’écran ».

**DeviceFloatingToolbar** (« Appareil sélectionné », `nav`). Same component as spec 01 §1.9 `FloatingDock` (canonical definition, including the `close` / « Désélectionner » leading variant used on Accueil-selection).
- Absolute; horizontally centered; **bottom 44**; height **64**; padding **8**; gap **6**; radius **32**; bg Cast container `#DAE2FF / #23438F`; shadow **0 8 22** `rgba(70,20,35,0.28)` (light) / `rgba(0,0,0,0.6)` (dark), roughly Material elevation 3–4 with a tinted shadow. Width wraps content (252).
- Items:
  1. Link « Tous les appareils » → Main: 48 × 48 circle, transparent, icon **`grid_view`** (outlined) 24 dp onContainer `#001946 / #DAE2FF`.
  2. **Selected tab** « Écran » (button): min-width **128**, height **48**, radius **24**, bg accent, content onAccent, padding h **20**, gap **6**, icon **`screen_share`** FILL 1 24 dp + label **RF 14/20 600** « Écran ».
  3. Link « Médias » → Medias: 48 × 48, radius 24, transparent, icon **`photo_library`** (outlined) 24 onContainer.
- Pattern, compared with `Medias.dc.html`: the active destination expands into the labeled accent pill with a filled icon, and the others are icon-only, outlined, 48 × 48. Order: grid_view · Écran · Médias.

**Animations:** none on this screen. The « Prête » dot is static.

---

## 3. Connexion (`Connexion.dc.html`), connecting

**Purpose.** Transitional screen shown after « Dupliquer l’écran ». It shows a progress checklist (found → secure connection → sending image).

**Interaction map**
| Element | Target |
|---|---|
| Close « Annuler » (top-left) | `Ecran.dc.html` |
| Hero illustration (whole 240 × 220 area, aria « Continuer vers la session ») | `Session.dc.html`. This is a **prototype shortcut** that stands in for "connection succeeded"; it should not be a tap target in the app |
| Outlined button « Annuler » | `Ecran.dc.html` |

Incoming: Ecran CTA, Accueil-selection (« Dupliquer l’écran » in the selected card, the express path), Connexion perdue (« Se reconnecter »).

**Layout tree**
```
Screen bg surface, Column(fillMaxSize)
├─ StatusSpacer 32
├─ CloseBar (close 24, « Annuler»)                                 button 4,36
├─ Spacer weight(1)                                                  (≈101)
├─ ConnectingHero  240×220, centered (margin 0 auto), content centered    75,185
│   ├─ PulseRing ×3: circle 160×160 centered, border 2 dp Cast accent #3A5BA9 / #B1C5FF,
│   │      animation pulse 2.4 s cubic-bezier(.2,0,0,1) infinite, delays 0 s / 0.8 s / 1.6 s
│   └─ ExpressiveShape 160×160: Cookie 9, fill Cast accent, spin 12 s linear infinite (clockwise)
│        └─ icon cast FILL 1, 72 dp, onAccent #FFFFFF / #002C71 (not rotating)
├─ Text block  margin-top 16, padding h 24, centered, text-wrap balance      24,421 342×62
│   ├─ Title GSF 26/32 500 onSurface  « Connexion à la TV du salon… »  (… = U+2026)
│   └─ Subtitle margin-top 8, RF 15/22 400 onSurfaceVariant  « Google Cast · quelques secondes »
├─ Steps wrapper padding top 24, h 16
│   └─ StepChecklist (section aria « Étapes»)                       16,507 358×148
│        radius 24, bg surfaceContainerLow #FCF0F1 / #22191B, padding v 8 h 16
│        rows: Row(CenterVertically), gap 14, min-height 44 (three rows = 132 + 16 padding)
├─ Spacer weight(1)                                                  (≈101)
└─ Bottom: padding h 16, bottom 40
    └─ OutlinedButton (48) full width « Annuler » → Ecran            16,756 358×48
```

**StepChecklist rows (3 states)**
| State | Indicator (24 dp) | Label style | Text |
|---|---|---|---|
| done | **`check_circle`** FILL 1, success `#2F6A3E / #97D5A0` | RF 15/20 **500** `onSurface` | « TV trouvée sur le Wi-Fi » |
| in progress | **CircularSpinner 24**: SVG 24 × 24, circle r = 9, stroke 3. Track: accent at 20 % (`rgba(58,91,169,0.2) / rgba(177,197,255,0.2)`). Arc: accent, round cap, dasharray **18 60** (≈ 32 % of the 56.5 circumference). Rotates (`spin`) **1 s linear infinite** | RF 15/20 **600** `onSurface` | « Connexion sécurisée… » |
| pending | **`radio_button_unchecked`** (ring), `outline` `#847375 / #9F8C8F` | RF 15/20 **400** `onSurfaceVariant` | « Envoi de l’image » |

**OutlinedButton (48)**: height **48**, radius **24**, transparent, **1 dp inset stroke** `outline` `#847375 / #9F8C8F`, label color accent `#3A5BA9 / #B1C5FF`, padding h **18**, gap 8, **RF 15/20 600**, no icon. Label « Annuler ».

**Expressive shape, Cookie 9**: a 9-lobe "cookie" (M3 Expressive `Cookie9Sided`). One lobe points straight up (−90°) and lobes repeat every 40°. Inner radius ≈ 41.3 % and outer radius 50 % of the box, so the scallop depth is ≈ 8.7 % of the box size. The source is a 270-point polygon in viewBox 0 0 100 100. Use `MaterialShapes.Cookie9Sided` (graphics-shapes) if it matches; otherwise build a `RoundedPolygon.star(9, innerRadius ≈ 0.826, rounding …)`.

**Animations**
- `spin`: `rotate(0 → 360°)`, **12 s linear, infinite**, clockwise (shape only).
- `pulse` (per ring): keyframes `0%: scale .6, opacity .7` → `100%: scale 2.2, opacity 0`. Duration **2.4 s**, easing **cubic-bezier(0.2, 0, 0, 1)** (M3 standard), infinite, three rings staggered by **0.8 s**. Ring base 160 dp, so it grows from 96 dp to 352 dp diameter and overflows the 240 × 220 box (overflow visible). The 2-dp border scales with the ring (1.2 → 4.4 dp).
- Spinner: 1 s linear infinite rotation.

---

## 4. Connexion-PIN (`Connexion-PIN.dc.html`), AirPlay code entry

**Purpose.** For AirPlay receivers that need pairing, the user types the 4-digit code shown on the Apple TV. The design system uses the AirPlay accent (purple) here.

**Interaction map**
| Element | Target |
|---|---|
| Close « Annuler » | `Main.dc.html` |
| Keys 1–9, 0 | enter a digit (buttons, no target) |
| « Effacer » key | delete last digit |
Incoming: `Main.dc.html`, AirPlay device card (« Apple TV Chambre », container `#E6DEFF`). There is no explicit link to Connexion/Session after the 4th digit (see Open questions).

**Layout tree**
```
Screen bg surface, Column
├─ StatusSpacer 32
├─ CloseBar (« Annuler ») → Main
├─ TvCodeIllustration  margin-top 4, aria-hidden, Column(center), gap 0        top at y=88
│   ├─ TV screen  200 wide, aspect 16:9 (≈112.5 tall), radius 14, bg #120E1C,
│   │   bezel = inset ring 4 dp #2A2338, Column(center, center) gap 2
│   │   ├─ icon airplay FILL 1, 20 dp, #CBBEFF
│   │   ├─ « Code AirPlay »  RF 11/14 500, rgba(255,255,255,.7)
│   │   └─ « 4827 »  GSF 26/30 500, letter-spacing 6, tabular-nums, #FFFFFF, padding-start 6 (offsets trailing tracking)
│   └─ TV stand  44×6, radius 0 0 4 4 (bottom corners), #2A2338
│   (the illustration is the SAME in light and dark)
├─ Text block  margin-top 20, padding h 24, centered, balance                24,227 342×116
│   ├─ Title GSF 26/32 500 onSurface  « Saisissez le code affiché sur la TV »  (2 lines)
│   └─ Body margin-top 8, RF 15/22 400 onSurfaceVariant
│        « Il apparaît sur l’Apple TV Chambre. Il ne sera plus demandé ensuite. »  (2 lines)
├─ PinBoxes  margin-top 24, role group aria « Code à 4 chiffres», Row(center) gap 12     y=367
│   4 boxes 56×64, radius 16, bg surfaceContainerHigh #F1E4E5 / #312829,
│   digit GSF 32/40 500 tabular-nums onSurface, centered
│   [« 4 »] [« 8 »] [focused: empty + caret] [empty]
├─ Spacer weight(1)
├─ Keypad grid 3 columns, gap 8 (h & v), padding h 16                         y=560..808
│   rows: 1 2 3 / 4 5 6 / 7 8 9 / (empty) 0 ⌫
└─ Bottom spacer 36
```

**PinBox states**
- filled: bg `surfaceContainerHigh`, digit `onSurface`.
- focused (3rd): same bg plus an **inset 2 dp ring in AirPlay accent** `#5E4DB2 / #CBBEFF`, and a centered caret **2 × 28** in the same color. The caret is **static** in the mock (no blink).
- empty: bg only.

**Keypad keys**
- Digit key: height **56**, radius **28** (pill), bg `surfaceContainerLow` `#FCF0F1 / #22191B`, label **GSF 26/32 500** `onSurface` `#22191B / #EFDFE1`, centered. Width = (358 − 2×8)/3 = **114**.
- Backspace key « Effacer »: same size, **transparent** bg, icon **`backspace`** (outlined) **24 dp** `onSurfaceVariant` `#524345 / #D7C1C4`.
- Bottom-left cell is empty.
- No pressed or ripple states are drawn.

**Animations:** none.

---

## 5. Session (`Session.dc.html`), active session

**Purpose.** Mirroring is live. The screen shows a live preview of what the TV shows, Pause/Stop, quality and audio settings, and a collapsed « Infos techniques » row.

**Interaction map**
| Element | Target |
|---|---|
| Back « Retour » | `Ecran.dc.html` |
| « Plus d’options » | no target |
| « Pause » | button, no target (toggle pause) |
| « Arrêter » | `Main.dc.html` (stop session → home) |
| Segments Auto / Fluide / Haute qualité | `aria-pressed` single-select |
| Switch « Son sur la TV » | `role=switch aria-checked=true` |
| Row « Infos techniques » | `Session-infos.dc.html` (expands) |
Incoming: Connexion (hero shortcut), Session-infos (collapse).

**Layout tree**
```
Screen bg surface
├─ StatusSpacer 32
├─ DeviceTopBar (« TV du salon – Philips » / « Duplication en cours », more_vert)
└─ main (padding 4/16/24, gap 12)
   ├─ LivePreviewCard (section)                                    16,100 358×303
   │   radius 32, bg Cast container #DAE2FF / #23438F, color onContainer #001946 / #DAE2FF,
   │   padding top 20, h 20, bottom 16
   │   ├─ Header Row(SpaceBetween, CenterVertically, gap 8)          36,120 318×28
   │   │   ├─ LiveChip: h 28, padding h 10, radius 14, bg surface, gap 6, RF 12/16 500 onSurface
   │   │   │     dot 8×8 error #BA1A1A / #FFB4AB, animation blink 1.2 s ease-in-out infinite
   │   │   │     text « En direct · 12:47 »   (12:47 = elapsed session time)
   │   │   └─ Label « Ce que voit la TV »  RF 12/16 500, onContainer at alpha .85
   │   ├─ Preview  margin-top 14                                     36,162 318×179
   │   │   box: fill width, aspect 16:9, radius 16, bg #0E0B0C (both themes), clip
   │   │   └─ Phone frame: absolute, top 8, bottom 8, centered horizontally, aspect 9:19.5,
   │   │        radius 6, clip (75×163 measured) → live screen capture.
   │   │        Mock content = SVG (role img, aria « Aperçu : ce que montre la TV»),
   │   │        viewBox 0 0 100 100, preserveAspectRatio xMidYMid slice: mountain lake
   │   │        (sky #CFE3F5, back range #8EA7C9, snow #FFFFFF, front range #5B6F9A,
   │   │        water #7FB0D9 from y 76, ripples stroke #B5D4EE 2). Same colors in dark.
   │   └─ Chip row  margin-top 14, FlowRow gap 8                      36,355
   │        ├─ InfoChip [screen_share FILL1 18 accent] « Écran entier »
   │        └─ InfoChip [volume_up FILL1 18 accent] « Son sur la TV »
   ├─ Action row: Row gap 8, two equal buttons (weight 1)               16,415 358×56
   │   ├─ OutlinedButton (56) [pause 22] « Pause »                    175×56
   │   └─ PrimaryButton (56) [stop FILL1 22] « Arrêter » → Main        175×56
   ├─ SettingsCard (section aria « Réglages de la diffusion»)         16,483 358×193
   │   radius 24, bg surfaceContainerLow #FCF0F1 / #22191B, padding v 4 h 16
   │   ├─ Quality block  padding top 12, bottom 14
   │   │   ├─ « Qualité »  RF 15/20 500 onSurface
   │   │   ├─ « Auto s’adapte à votre Wi-Fi »  RF 12/16 400 onSurfaceVariant
   │   │   └─ SegmentedRow margin-top 10 (Auto selected)               32,545 326×48
   │   └─ SwitchRow  border-top 1 dp outlineVariant #D7C1C4 / #524345, min-height 64, gap 12
   │       ├─ text column weight 1: « Son sur la TV » RF 15/20 500 / « Le téléphone reste silencieux » RF 12/16 400 onSurfaceVariant
   │       └─ Switch (on)
   └─ ExpandableInfoRow (collapsed) → Session-infos                   16,688 358×56
```

**Buttons (56)**
- OutlinedButton (56) « Pause »: height **56**, radius **28**, transparent, inset stroke **1 dp** `outline` `#847375 / #9F8C8F`, content accent `#3A5BA9 / #B1C5FF`, padding h **28**, gap **8**, **RF 16/20 600**, icon **`pause`** (Rounded, FILL 0: two hollow bars) **22 dp** accent.
- PrimaryButton (56) « Arrêter »: same metrics, bg accent, content onAccent `#FFFFFF / #002C71`, icon **`stop`** FILL 1 (solid square) **22 dp**.
- In the app both have a side padding of **16** instead of 28: « Reprendre » (the paused session) then shows whole on a 360 dp phone and at Android's 1.3 text size. The content is centred, so nothing moves at the normal size.
- Both are `weight(1)` with an 8 gap, so each is 175 wide.

**SegmentedRow (quality)**
- Track: `Row`, padding **4**, gap **4**, radius **24**, bg `surfaceContainerHigh` `#F1E4E5 / #312829`, height **48**.
- Each segment: a button with `flex: 1 1 auto` (**width proportional to content**: measured Auto 81, Fluide 91, Haute qualité 138). A vertical margin of −2 with padding 2 gives a 44-dp hit target. The visual pill is **40 dp** high, radius **16**, padding h 8, label **RF 14/18 600**, centered, single line.
  - selected: bg accent `#3A5BA9 / #B1C5FF`, label onAccent `#FFFFFF / #002C71`
  - unselected: transparent, label `onSurfaceVariant` `#524345 / #D7C1C4`
- No icons, no checkmark. Labels: « Auto » (selected), « Fluide », « Haute qualité ».
- If you want equal widths, use `weight(1)`. The mock is content-proportional (see Open questions).

**Switch (M3 style, with icon)**
- Hit area: margin −6 vertical, padding 6 (44 tall).
- Track **52 × 32**, radius 16, checked bg accent `#3A5BA9 / #B1C5FF`. No border in the checked state.
- Thumb **24 × 24** circle at x = 24, y = 4 (4 dp inset from the end), bg onAccent `#FFFFFF / #002C71`, containing **`check`** icon **16 dp** in accent `#3A5BA9 / #B1C5FF`.
- These metrics match M3 `Switch` checked with `thumbContent` icon. Use `SwitchDefaults.colors(checkedTrackColor = accent, checkedThumbColor = onAccent, checkedIconColor = accent)`. The unchecked state is not drawn.

**ExpandableInfoRow, collapsed** (`<a>` here, `<button>` on Contenu protégé)
- `Row(CenterVertically)`, gap **8**, min-height **56**, padding **start 16 / end 12**, radius **24**, bg `surfaceContainerLow`.
- Title « Infos techniques » **RF 14/20 600** accent `#3A5BA9 / #B1C5FF`. Then a weight(1) spacer, the summary « Google Cast · 1080p · 60 i/s » **RF 12/16 400** `onSurfaceVariant`, and the chevron **`keyboard_arrow_down`** **24 dp** `onSurfaceVariant`.

**Animations:** `blink` on the live dot: opacity `1 → .25 → 1` (keyframes 0 % / 50 % / 100 %), **1.2 s ease-in-out infinite**.

---

## 6. Session-infos (`Session-infos.dc.html`, 390 × 1216), technical info expanded

**Purpose.** Same as Session, with « Infos techniques » expanded. The artboard is 1216 tall to show the scrolled content, so the real screen scrolls vertically.

**Interaction map:** same as Session, except the « Infos techniques » header links to `Session.dc.html` (collapse). Back goes to `Ecran.dc.html` and « Arrêter » to `Main.dc.html`.

**Layout tree:** identical to Session (section 5) from y = 0 to 744. In the expanded state:
```
   ├─ ExpandableInfoRow (expanded)                                    16,688 358×56
   │    title « Infos techniques » + spacer + keyboard_arrow_up 24 onSurfaceVariant
   │    (no summary text in the expanded state)
   ├─ MetricGrid: 2 equal columns, gap 8 (h & v)                       16,756 358×172
   │    MetricTile ×4 (each 175×82)
   │    1 [aspect_ratio 16] « Résolution »          value « 1080 » unit « p »
   │    2 [movie 16]        « Images par seconde »  value « 60 »   unit « i/s »
   │    3 [speed 16]        « Débit »               value « 8,4 »  unit « Mb/s »
   │    4 [timer 16]        « Latence »             value « 120 »  unit « ms »
   └─ InfoListCard (section)                                           16,940 358×225
        radius 24, bg surfaceContainerLow, padding v 6 h 16
        ├─ Header « Connexion »  min-height 36, RF 14/20 600 accent, CenterVertically
        ├─ InfoRow « Protocole » … « Google Cast »
        ├─ InfoRow « Aussi compatible » … « DLNA »
        ├─ InfoRow « Adresse de la TV » … « 192.168.1.31 »
        └─ Footnote p: padding top 4 bottom 10, RF 12/16 400 onSurfaceVariant
             `Choisi seul par Allcast : c’est le plus fluide pour cette TV.`  (real NBSP before « : »)
```
The main content ends at y = 1165, followed by 24 bottom padding.

**MetricTile**
- Radius **20**, bg `surfaceContainerLow` `#FCF0F1 / #22191B`, padding **v 14 / h 16**, min-width 0.
- Label row: `Row(CenterVertically)` gap **6**, icon **16 dp** `onSurfaceVariant` + label **RF 12/16 400** `onSurfaceVariant`.
- Value row: margin-top **6**, `Row(Bottom)` gap **4**:
  - value **GSF 28/32 500, tabular-nums** (`fontFeatureSettings = "tnum"`), color `onSurface`
  - unit **RF 12/16 400** `onSurfaceVariant`, padding-bottom **3** (≈ baseline-aligned with the value, so use `alignByBaseline()`)
- Icons: `aspect_ratio` (outlined), `movie` (outlined clapperboard), `speed` (outlined gauge), `timer` (outlined stopwatch). All Rounded, FILL 0.
- The decimal separator is a French comma: « 8,4 ».

**InfoRow**
- Top border **1 dp** `outlineVariant` `#D7C1C4 / #524345` (every row, including the first, which separates it from the header). min-height **48** (49 with the border). `Row(CenterVertically)` gap **12**.
- Label **RF 14/20 400** `onSurfaceVariant`, then a weight(1) spacer, then the value **RF 14/20 500**, tabular-nums, right-aligned, padding v 8, color `onSurface`.
- The footnote paragraph after the last row has **no** divider.

**Animations:** blink dot (same as Session). The mock does not show an expand/collapse transition (see Open questions).

---

## 7. Connexion perdue (`Etat-connexion-perdue.dc.html`), connection lost

**Purpose.** Error state when the TV stops responding during mirroring. It shows an auto-retry countdown, a manual reconnect, and a way to stop.

**Interaction map**
| Element | Target |
|---|---|
| Back « Retour » | `Main.dc.html` |
| PrimaryButton « Se reconnecter » | `Connexion.dc.html` |
| TextButton « Arrêter la diffusion » | `Main.dc.html` |
Incoming: none in the mock. It is a state reached from Session.

**Layout tree**
```
Screen bg surface
├─ StatusSpacer 32
├─ DeviceTopBar  title « TV du salon – Philips », subtitle « Duplication interrompue »,
│                trailing = empty 48 spacer (no overflow)
└─ Body: weight(1), Column(verticalArrangement = Center), padding-bottom 96
    └─ Column(center horizontally), padding h 16, text centered      block 0,219 390×406
        ├─ ShapeIcon 120×120                                         135,219
        │    Cookie 9, fill surfaceContainerHighest #EBDEE0 / #3C3234, spin 40 s linear infinite (clockwise)
        │    └─ icon link_off (outlined) 52 dp onSurfaceVariant #524345 / #D7C1C4 (static)
        ├─ Title margin-top 28, GSF 26/32 500 onSurface, balance  « Connexion perdue »
        ├─ Body margin-top 10, max-width 300, RF 15/22 400 onSurfaceVariant, balance
        │    « La TV du salon ne répond plus. Elle s’est peut-être mise en veille ou a quitté le Wi-Fi. »
        ├─ RetryStatus margin-top 16, Row(Center) gap 8, RF 13/18 500 onSurfaceVariant
        │    CircularSpinner 20 dp (same drawing as the 24 dp one: r 9/24 viewBox, stroke 3/24 of the size, dash 18 60, 1 s spin)
        │    « Nouvel essai dans 4 s… »  (countdown; normal space between 4 and s)
        ├─ PrimaryButton (56), wraps content, margin-top 28  [refresh 22] « Se reconnecter »   97,517 197×56
        └─ TextButton margin-top 8                                    128,581 134×44
             height 44, radius 22, padding h 12, gap 2, transparent, label RF 13/18 600 accent
             « Arrêter la diffusion »
```
- PrimaryButton here: same tokens as section 2 (h 56, radius 28, padding h 28, gap 8, RF 16/20 600), but **hug width**. Icon **`refresh`** 22 dp onAccent.

**Animations:** Cookie spin 40 s linear (slow, ambient). Spinner 1 s linear.

---

## 8. Contenu protégé (`Etat-contenu-protege.dc.html`), protected content

**Purpose.** Variant of the active Session shown when the mirrored app blocks capture (FLAG_SECURE/DRM). The TV receives a black image. A warning explains why and suggests casting from the app itself.

**Interaction map**
| Element | Target |
|---|---|
| Back « Retour » | `Ecran.dc.html` |
| « Plus d’options » | none |
| « Pause » | button, none |
| « Arrêter » | `Main.dc.html` |
| « Infos techniques » row | **`<button>`, no target** (unlike Session, where it is a link) |

**Layout tree**
```
Screen bg surface
├─ StatusSpacer 32
├─ DeviceTopBar (« TV du salon – Philips » / « Duplication en cours », more_vert)
└─ main (padding 4/16/24, gap 12)
   ├─ LivePreviewCard                                                16,100 358×303
   │   header: LiveChip « En direct · 03:12 » (blink dot) + « Ce que voit la TV » (.85)
   │   preview (margin-top 14): 16:9, radius 16, bg #000000 (both themes),
   │     Column(center, center) gap 8:
   │       icon hide_image (outlined) 36 dp, rgba(255,255,255,.55)
   │       « La TV reçoit une image noire »  RF 12/16 500 rgba(255,255,255,.75)
   │   chips: [screen_share] « Écran entier », [volume_up] « Son sur la TV »
   ├─ WarningBanner (non-dismissible)                                16,415 358×100
   │   same container as AdviceBanner: radius 24, bg warning container rgba(138,90,0,0.12) / rgba(248,189,73,0.12),
   │   padding 12/4/12/16 (end padding stays 4 although there is no close button), gap 12, Row(Top)
   │   ├─ icon shield_lock (outlined shield, solid lock) 22 dp warning #8A5A00 / #F8BD49, padding-top 2
   │   └─ text column gap 2:
   │        title RF 14/20 600 onSurface « Contenu protégé »
   │        body  RF 13/18 400 onSurfaceVariant
   │        `Cette appli interdit la copie de son écran : la TV reçoit une image noire. Lancez plutôt la vidéo depuis l’appli de la TV, ou avec le bouton Cast de l’appli.`
   │        (real NBSP before « : »)
   ├─ Action row (Pause / Arrêter), same as Session                  16,527 358×56
   └─ ExpandableInfoRow (collapsed) « Infos techniques » · « Google Cast · 1080p · 60 i/s » · keyboard_arrow_down   16,595 358×56
```
- The **SettingsCard** (Qualité / Son sur la TV) is **absent** in this state.
- Timer reads « 03:12 » here and « 12:47 » in Session.

**Animations:** blink live dot (1.2 s ease-in-out infinite).

---

## 9. Icons used in this group (Material Symbols Rounded, `viewBox 0 -960 960 960`)

Identified by rendering every path and reading its aria context, then re-checked byte for byte against `@material-symbols/svg-400` 0.50.0 (Rounded). "—" = FILL 0 and FILL 1 paths are identical (fill-agnostic):

| Icon | FILL | Size(s) | Where |
|---|---|---|---|
| `arrow_back` | — | 24 | top bar back |
| `more_vert` | — | 24 | top bar overflow |
| `close` | — | 24 / 22 | Connexion and PIN close, DND tip dismiss (22) |
| `cast` | **1** (solid screen) | 18 / 22 / 72 | protocol chip, Dupliquer CTA, Connexion cookie |
| `hd` | **1** | 18 | « Full HD » chip |
| `check_circle` | **1** | 24 | selected option card, done step |
| `radio_button_unchecked` (ring; same glyph as `circle` FILL 0) | — | 24 | unselected option card, pending step |
| `notifications_off` | 0 | 22 | DND advice banner |
| `grid_view` | 0 | 24 | toolbar « Tous les appareils » |
| `screen_share` | **1** | 24 / 18 | toolbar selected « Écran », « Écran entier » chip |
| `photo_library` | 0 | 24 | toolbar « Médias » |
| `airplay` | **1** | 20 | TV mock in PIN screen |
| `backspace` | 0 | 24 | keypad « Effacer » |
| `volume_up` | **1** | 18 | « Son sur la TV » chip |
| `pause` | 0 (hollow bars) | 22 | Pause button |
| `stop` | **1** | 22 | Arrêter button |
| `check` | — | 16 | switch thumb |
| `keyboard_arrow_down` / `keyboard_arrow_up` | — | 24 | Infos techniques collapsed / expanded |
| `aspect_ratio` | 0 | 16 | metric Résolution |
| `movie` | 0 | 16 | metric Images par seconde |
| `speed` | 0 | 16 | metric Débit |
| `timer` | 0 | 16 | metric Latence |
| `link_off` | — | 52 | Connexion perdue |
| `refresh` | — | 22 | Se reconnecter |
| `hide_image` | 0 | 36 | black preview (protected content) |
| `shield_lock` | 0 (lock drawn solid as part of glyph) | 22 | Contenu protégé banner |

---

## 10. Components (one composable each)

1. **`DeviceTopBar(title, subtitle, onBack, showOverflow = true)`**: height 64, padding start 4 / end 8, gap 4. 48-dp circular back button with `arrow_back` 24 `onSurface`. Title GSF 22/28 500 (ellipsis) over subtitle RF 12/16 400 `onSurfaceVariant` (ellipsis). Trailing 48-dp `more_vert` 24 `onSurfaceVariant`, or a 48-dp empty spacer when `showOverflow = false`.
2. **`CloseBar(onClose)`**: padding 4/4/0, 48-dp circular button, `close` 24 `onSurface`, contentDescription « Annuler ».
3. **`HeroCard(container, onContainer){ … }`**: radius 32, padding 20/20/16, bg protocol container, content color onContainer. Used for « Que montrer sur la TV ? » and for the live preview.
4. **`StatusChip(dotColor, label, blinking = false)`**: h 28, padding h 10, radius 14, bg `surface`, gap 6, dot 8 dp, label RF 12/16 500 `onSurface`. Variants: « Prête » (success dot, static) and « En direct · mm:ss » (error dot, `blink` 1.2 s).
5. **`InfoChip(icon, label)`**: h 32, padding h 12, radius 10, bg `surface`, gap 6, icon 18 accent, label RF 13/18 500 `onSurface`.
6. **`SelectableOptionCard(selected, illustration, title, description, onClick)`**: radius 28, padding 16, gap 12. Selected: container bg + 3-dp accent outline with 3-dp gap + `check_circle` FILL 1. Unselected: `surfaceContainerLow` + `outline`-colored radio ring. Title RF 16/22 600, desc RF 13/18 400 (alpha .85 on container, or `onSurfaceVariant`). Illustration 52 × 88.
7. **`TintedBanner(icon, title, body, tint, onDismiss: (() -> Unit)?)`**: radius 24, bg tint @12 %, padding 12/4/12/16 (in the app 12/16/12/16 without `onDismiss`), gap 12, icon 22 tint (2-dp top offset), title RF 14/20 600 `onSurface`, body RF 13/18 400 `onSurfaceVariant`, optional 44-dp `close` 22 dismiss. Used for the DND advice (warning) and Contenu protégé (warning, no dismiss).
8. **`AccentButton(size = Large56 | …, icon?, label, fillWidth)`**: Large: h 56, radius 28, padding h 28, gap 8, RF 16/20 600, icon 22, bg accent / content onAccent.
9. **`AccentOutlinedButton(height 56 | 48, icon?, label)`**: 56: radius 28, padding h 28, RF 16/20 600, icon 22. 48: radius 24, padding h 18, RF 15/20 600. Both have a 1 dp `outline` inset stroke, transparent bg, accent content.
10. **`AccentTextButton(label)`**: h 44, radius 22, padding h 12, gap 2, RF 13/18 600 accent, transparent.
11. **`DeviceFloatingToolbar(selected = Ecran | Medias, …)`**: h 64, padding 8, gap 6, radius 32, protocol container bg, shadow 0/8/22 tinted, bottom 44 centered. Plus a 150-dp bottom gradient scrim from `surface` 0 → .92 → 1. Selected item: pill min-w 128 h 48 r 24, accent bg, filled icon 24 + RF 14/20 600 label. Others: 48 × 48 icon buttons (outlined icon 24, onContainer).
12. **`ExpressiveShapeIcon(shape = Cookie9, size, fill, rotationPeriod, icon, iconSize, iconTint)`**: Cookie 9 rotating clockwise and linear (12 s on Connexion at 160 dp, 40 s on Connexion perdue at 120 dp). The icon stays upright.
13. **`PulseRings(count = 3, baseSize = 160, stroke = 2, color = accent, period = 2.4 s, stagger = 0.8 s, easing = CubicBezier(0.2,0,0,1))`**: scale .6 → 2.2 and alpha .7 → 0.
14. **`CircularSpinner(size 24 | 20)`**: stroke 3/24 of size, radius 9/24 of size, track accent@20 %, arc accent with round cap, arc ≈ 32 % of the circumference (dash 18 of 56.5), rotation 1 s linear infinite. M3 `CircularProgressIndicator(strokeWidth = 3.dp, trackColor = accent.copy(.2f))` is close, but this one is a fixed-length arc with no length animation.
15. **`StepChecklist(steps: List<Step(label, state = Done|InProgress|Pending)>)`**: card radius 24, `surfaceContainerLow`, padding v 8 h 16. Rows min-h 44, gap 14, 24-dp indicator, label RF 15/20 with weight 500/600/400 and color `onSurface`/`onSurface`/`onSurfaceVariant`.
16. **`TvCodeIllustration(code)`**: 200 × 112.5 TV, radius 14, `#120E1C`, bezel 4 `#2A2338`, `airplay` 20 `#CBBEFF`, caption RF 11/14 500 white@70 %, code GSF 26/30 500 tracking 6 tabular white. Stand 44 × 6 with bottom radius 4. Theme-independent.
17. **`PinBoxes(length = 4, value, focusedIndex)`**: 56 × 64, radius 16, gap 12, `surfaceContainerHigh`, GSF 32/40 500 tabular. Focus = inset 2 dp AirPlay accent ring + 2 × 28 caret.
18. **`NumericKeypad(onDigit, onBackspace)`**: 3 columns, gap 8, padding h 16. Keys h 56, radius 28, `surfaceContainerLow`, GSF 26/32 500 `onSurface`. Backspace key transparent with `backspace` 24 `onSurfaceVariant`. Bottom-left cell empty.
19. **`LivePreview(content)`**: 16:9, radius 16, bg `#0E0B0C`, centered phone frame inset 8 top and bottom, aspect 9:19.5, radius 6. Protected variant: bg `#000000`, `hide_image` 36 white@55 % + caption RF 12/16 500 white@75 %, gap 8.
20. **`SettingsCard`**: radius 24, `surfaceContainerLow`, padding v 4 h 16. Rows separated by a 1 dp `outlineVariant` top border.
21. **`SegmentedRow(options, selected)`**: track padding 4, gap 4, radius 24, `surfaceContainerHigh`, h 48. Pills h 40, r 16, RF 14/18 600. Selected accent/onAccent; unselected transparent/`onSurfaceVariant`. 44-dp touch targets.
22. **`SwitchRow(title, subtitle, checked)`**: min-h 64, gap 12, title RF 15/20 500, subtitle RF 12/16 400 `onSurfaceVariant`. M3 Switch 52 × 32 with a 24-dp thumb and a 16-dp `check` icon when on.
23. **`ExpandableInfoHeader(title, summary?, expanded)`**: min-h 56, radius 24, padding start 16 / end 12, gap 8, `surfaceContainerLow`. Title RF 14/20 600 accent, summary RF 12/16 400 `onSurfaceVariant` (collapsed only), chevron down/up 24 `onSurfaceVariant`.
24. **`MetricTile(icon, label, value, unit)`**: radius 20, `surfaceContainerLow`, padding 14/16. Label row icon 16 + RF 12/16 400 `onSurfaceVariant` gap 6. Value GSF 28/32 500 tnum with unit RF 12/16 400 `onSurfaceVariant`, baseline-aligned, gap 4, margin-top 6. Grid of 2 columns, gap 8.
25. **`InfoListCard(header, rows, footnote)`** / **`InfoRow(label, value)`**: card radius 24, padding v 6 h 16, header min-h 36 RF 14/20 600 accent. Row: 1 dp `outlineVariant` top border, min-h 48, label RF 14/20 400 `onSurfaceVariant`, value RF 14/20 500 tnum end-aligned. Footnote RF 12/16 `onSurfaceVariant`, padding 4/0/10.
26. **`StateMessage(shapeIcon, title, body, extra, primary, secondary)`**: centered column (Connexion perdue). Spacing: shape → 28 → title GSF 26/32 500 → 10 → body RF 15/22 (max-w 300) → 16 → status → 28 → primary → 8 → text button. Vertically centered with 96 bottom padding.

### Typography summary (styles to define)
| Style | Family | Size/LH | Weight | Notes |
|---|---|---|---|---|
| `topBarTitle` (top bar; was "pageTitle" in an earlier draft, renamed to avoid a clash with spec 04 `pageTitle` = GSF 32/40) | GSF | 22/28 | 500 | ellipsis |
| `stateTitle` (hero/state/connexion/PIN titles; = spec 01 `stateTitle`) | GSF | 26/32 | 500 | text-wrap balance when centered |
| `metric` (= spec 01 `metric`) | GSF | 28/32 | 500 | tabular nums |
| pinDigit | GSF | 32/40 | 500 | tabular nums |
| keypadDigit | GSF | 26/32 | 500 | |
| tvCode | GSF | 26/30 | 500 | letter-spacing 6, tabular |
| `listTitle` (option card title; = spec 01 `listTitle`. Was "cardTitle" in an earlier draft, renamed because spec 01 `cardTitle` is 17/22) | RF | 16/22 | 600 | |
| `buttonLarge` (= spec 01) | RF | 16/20 | 600 | |
| buttonMedium / stepLabel | RF | 15/20 | 600 (button, active step) / 500 / 400 | |
| `stateBody` (= spec 01 `stateBody`) | RF | 15/22 | 400 | |
| rowTitle | RF | 15/20 | 500 | settings rows |
| body / bannerTitle / sectionHeader / info row | RF | 14/20 | 400 / 600 / 600 / 400–500 | |
| segment / toolbar label | RF | 14/18 (segment), 14/20 (toolbar) | 600 | |
| bodySmall / chip | RF | 13/18 | 400 (body), 500 (chip, retry status), 600 (text button) | |
| caption / statusChip / subtitle | RF | 12/16 | 400 or 500 | |
| micro (TV mock caption) | RF | 11/14 | 500 | |

No letter-spacing is set anywhere except `tvCode`, so use 0 sp for all other styles. Do not use M3 defaults.

---

## 11. Open questions

1. **Protocol theming:** every device-scoped screen here uses the Cast blue accent and container in place of Rose primary. Confirm that for an AirPlay, Miracast, DLNA or browser device the same screens re-tint with that protocol's accent and container. (The on-colors for the other protocols are not an open point: they are on the Fondations board, see spec 01 §1.3. Miracast.dc.html already shows the re-tint for the dock and hero, spec 03 §5.)
2. **« Une seule appli » selected:** what changes? The CTA label/icon (still « Dupliquer l’écran »?), the hiding of the DND tip (only relevant for whole-screen), and the app picker (system MediaProjection app chooser on Android 14+?).
3. **Connexion-PIN completion:** after the 4th digit, does it auto-submit to Connexion/Session? Error state for a wrong code? Should the caret blink? Close goes to `Main` here but to `Ecran` on Connexion. Is that intentional?
4. **Connexion hero link** (« Continuer vers la session »): treated as a prototype-only shortcut. Please confirm there is no tap action in the product.
5. **Pause state:** the visual for a paused session is not designed (label « Reprendre »? icon `play_arrow`? live chip text and dot?).
6. **Expand/collapse animation** for « Infos techniques » is not specified. Proposed: `AnimatedVisibility(expandVertically + fadeIn)` with the M3 standard easing used elsewhere (0.2, 0, 0, 1). Should the expanded header also carry the summary? It is hidden in the mock. On Contenu protégé the row is a non-linked `<button>`. Should it expand in place there too?
7. **Segmented widths:** content-proportional (`flex 1 1 auto`: 81/91/138) or equal thirds? Is a checkmark wanted in the selected segment (M3 SegmentedButton default)? The mock has none.
8. **Unchecked switch** and **disabled** states are not drawn. Assume M3 defaults with the role colors?
9. **Connexion perdue:** countdown behavior (« Nouvel essai dans 4 s… » ticks every second?), max retries, and copy once the retries are exhausted. Use an NBSP between « 4 » and « s » (currently a normal space)? Back goes to `Main` and not to Écran. Is that intended?
10. **Contenu protégé:** the settings card is removed in this state. Is that intentional or a mock simplification? Should « Pause » remain enabled?
11. The live-preview aria-label « Aperçu : ce que montre la TV » uses a normal space before « : », while visible strings use NBSP. Normalize to NBSP?
12. The warning color `#8A5A00` differs from the Navigateur accent `#7F5700` in light but matches it in dark (`#F8BD49`). Is a dedicated `warning` role intended?
13. The « Plus d’options » menu content is not designed for any screen in this group.
14. Status-bar spacer: confirm that edge-to-edge with real insets is wanted (the mock reserves a fixed 32 dp).
15. The `surfaceContainerHighest` role name for `#EBDEE0 / #3C3234` is my inference from M3 naming; Fondations does not name it.
