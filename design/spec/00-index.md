# 00 · Index of the Allcast design spec

This file indexes the four implementation specs written from the mockup in `design/maquette/` (22 screens × light/dark = 44 artboards, plus the `Fondations` board) and records the completeness review that was run on them.

> **Not in the app.** The owner removed DLNA, the web-browser receiver (Navigateur) and the media casting of the
> mockup (Médias, Lecteur: files played by the TV itself) after this spec was written; Allcast keeps no typed-IP device either (Ajout-IP), and its search results do not name
> a protocol. Réglages has neither « Protocoles » (a priority order set by the user) nor « Mes appareils » (saved
> devices, favourites, rename, « Ajouter par adresse IP »): Allcast ranks the protocols by fixed logic, the user may
> pick another one for the selected device only, and it keeps no device (04 §4). Those screens and sections stay in
> the mockup and in this spec as history. The code has none of the components, text styles and icons that nothing
> shows any more: `Tag`, `FilterChip`, `HistoryChip`/`SuggestionChip`, `MiniPlayer`, `ProtocolPriorityRow`,
> `SavedDeviceRow`, the text styles `addressDisplay`, `mediaTitle` and `rankNumber`, most of the media and player glyphs.
>
> **« Photos et vidéos » came back since, in another form** (`ui/media/`): no dock tab, no remote player, no mini-player,
> no music. It is a third choice on Écran, a full-width `SelectableOptionCard` under the two others. Its gallery page
> takes from Médias (03 §2) the day headers with their count and the 3-column grid (gap 4, r12 tiles, the video's
> length at the bottom right), photos and videos together: its « Tout, Photos, Vidéos » control was removed at the
> owner's request. The tile on the TV has a 4 dp accent
> border and a « Sur la TV » pill. The page has no dock: a bar of the same family holds what is on the TV, previous
> and next, and for a video play/pause and the seek bar. Its states without a grid (no access, loading, nothing on the
> phone) are centred above that bar, under the line that says what Allcast may not see when there is one.

> **Accueil's status row** also has a 48 dp « Relancer la recherche » button after the count (it turns during the quick
> search), its label may take two lines, and it never says the search is over: it goes on while the app is open.

- `01-foundations-home.md`: tokens (Fondations board), Accueil, Accueil-selection, Recherche, Aucun appareil trouvé, Wi-Fi désactivé.
- `02-cast-flow.md`: Écran, Connexion, Connexion-PIN, Session, Session-infos, Connexion perdue, Contenu protégé.
- `03-media-other.md`: Médias, Lecteur, Navigateur, Miracast, Ajout-IP.
- `04-onboarding-settings-system.md`: Onboarding 1–3, Réglages, Notification et tuile.

Every light/dark pair was diffed again during this review: in all 22 pairs the dark file is structurally identical to the light file (only colours, `href` targets and `<title>` differ), so one spec section covers both artboards.

---

## 1. Screen index (one line per screen; light and dark artboards together)

Canvas band = the `title1` annotation above the artboard row. Frame is 390 × 844 unless noted.

| # | Screen | Light / dark artboards (`canvas.json` title) | Canvas band | Spec |
|---|---|---|---|---|
| 1 | Accueil | `Main.dc.html` / `Main-sombre.dc.html` (« Accueil · clair/sombre ») | t-0 Parcours principal | `01-foundations-home.md` §2 |
| 2 | Accueil · TV sélectionnée | `Accueil-selection(-sombre).dc.html` | t-0 Parcours principal | `01-foundations-home.md` §3 (dock: §1.9) |
| 3 | Écran de l’appareil | `Ecran(-sombre).dc.html` | t-0 Parcours principal | `02-cast-flow.md` §2 |
| 4 | Connexion en cours | `Connexion(-sombre).dc.html` | t-0 Parcours principal | `02-cast-flow.md` §3 |
| 5 | Connexion · code AirPlay | `Connexion-PIN(-sombre).dc.html` | t-0 Parcours principal | `02-cast-flow.md` §4 |
| 6 | Session active | `Session(-sombre).dc.html` | t-0 Parcours principal | `02-cast-flow.md` §5 |
| 7 | Session · infos techniques (390 × 1216) | `Session-infos(-sombre).dc.html` | t-0 Parcours principal | `02-cast-flow.md` §6 |
| 8 | Onboarding · bienvenue | `Onboarding-1(-sombre).dc.html` | t-1 Onboarding | `04-onboarding-settings-system.md` §1 |
| 9 | Onboarding · autorisations | `Onboarding-2(-sombre).dc.html` | t-1 Onboarding | `04-onboarding-settings-system.md` §2 |
| 10 | Onboarding · c’est prêt | `Onboarding-3(-sombre).dc.html` | t-1 Onboarding | `04-onboarding-settings-system.md` §3 |
| 11 | Médias · galerie et mini-lecteur | `Medias(-sombre).dc.html` | t-2 Médias et recherche | `03-media-other.md` §2 (the app's gallery: `ui/media/`, see the note above) |
| 12 | Lecteur à distance | `Lecteur(-sombre).dc.html` | t-2 Médias et recherche | `03-media-other.md` §3 (not in the app) |
| 13 | Recherche | `Recherche(-sombre).dc.html` | t-2 Médias et recherche | `01-foundations-home.md` §4 |
| 14 | Appareil Miracast | `Miracast(-sombre).dc.html` | t-3 Autres façons de diffuser | `03-media-other.md` §5 |
| 15 | Mode navigateur | `Navigateur(-sombre).dc.html` | t-3 Autres façons de diffuser | `03-media-other.md` §4 |
| 16 | Ajout par adresse IP | `Ajout-IP(-sombre).dc.html` | t-3 Autres façons de diffuser | `03-media-other.md` §6 |
| 17 | Aucun appareil trouvé | `Etat-aucun-appareil(-sombre).dc.html` | t-4 États vides et erreurs | `01-foundations-home.md` §5 |
| 18 | Wi-Fi désactivé | `Etat-wifi(-sombre).dc.html` | t-4 États vides et erreurs | `01-foundations-home.md` §6 |
| 19 | Connexion perdue | `Etat-connexion-perdue(-sombre).dc.html` | t-4 États vides et erreurs | `02-cast-flow.md` §7 |
| 20 | Contenu protégé | `Etat-contenu-protege(-sombre).dc.html` | t-4 États vides et erreurs | `02-cast-flow.md` §8 |
| 21 | Notification et tuile (static, not interactive) | `Notification(-sombre).dc.html` | t-5 Système et réglages | `04-onboarding-settings-system.md` §5 |
| 22 | Réglages (390 × 1980) | `Reglages(-sombre).dc.html` | t-5 Système et réglages | `04-onboarding-settings-system.md` §4 |
| 23 | Fondations · couleurs, type, formes (1200 × 1240, light only) | `Fondations.dc.html` | t-fondations Fondations | `01-foundations-home.md` §1 (board layout §1.8) |

Coverage check: all 45 artboards in `canvas.json` are covered (44 phone artboards + Fondations). No artboard is unspecified.

Navigation graph (all `href`s in the light files; dark files link to the `-sombre` twins):
Main → Accueil-selection, Connexion-PIN, Miracast, Navigateur, Recherche, Reglages · Accueil-selection → Ecran (×2), Connexion, Main, Medias, Recherche, Reglages · Ecran → Accueil-selection, Connexion, Main, Medias · Connexion → Ecran (×2), Session · Connexion-PIN → Main · Session → Ecran, Main, Session-infos · Session-infos → Ecran, Main, Session · Etat-connexion-perdue → Connexion, Main (×2) · Etat-contenu-protege → Ecran, Main · Etat-aucun-appareil → Ajout-IP, Main, Recherche, Reglages · Etat-wifi → Recherche, Reglages · Recherche → Ecran, Main · Medias → Accueil-selection, Ecran, Lecteur, Main, Recherche · Lecteur → Medias (×2) · Navigateur → Main · Miracast → Main (×2) · Ajout-IP → Main, Reglages · Reglages → Ajout-IP, Main · Onboarding-1 → Main, Onboarding-2 · Onboarding-2 → Main, Onboarding-3 · Onboarding-3 → Main · Notification → (none). No screen links to Etat-connexion-perdue, Etat-contenu-protege, Etat-aucun-appareil, Etat-wifi or the onboarding (they are entered by app state).

---

## 2. Shared components and their canonical spec

When two specs describe the same component, the **canonical** column says which description wins. All numbers below were re-checked against the HTML; the specs now agree on them.

| Component (canonical name; aliases) | Canonical spec | Key metrics (all specs agree) | Used on |
|---|---|---|---|
| Status-bar inset | 01 §0 | Empty 32 dp block in the mock; use `WindowInsets.statusBars` | every phone screen (Notification: inside the shade layer) |
| `HomeHeader` + `TonalIconButton` | 01 §8 | Row padding 12/12/0/24, gap 8; title GSF 32/40 500 ls −0.3; greeting RF 14/20; 48 circle buttons on `surfaceContainerHigh`, 24 icon `onSurfaceVariant` | Main, Accueil-selection, Etat-aucun-appareil, Etat-wifi |
| `DeviceTopBar` (= 04 `SettingsTopAppBar`) | 02 §1.2 / §10 #1 (variants: 03 §1.2) | h64, padding start 4 / end 8, gap 4; 48 circle buttons, 24 icons; title GSF 22/28 500 `onSurface`, subtitle RF 12/16 400 `onSurfaceVariant`, both ellipsis; trailing = `more_vert` / `search` / `help` / 48 spacer; leading = `arrow_back` or `keyboard_arrow_down` (Lecteur) | Ecran, Session, Session-infos, Etat-connexion-perdue, Etat-contenu-protege, Medias, Lecteur, Navigateur, Miracast, Ajout-IP, Reglages |
| `CloseBar` | 02 §1.3 | padding 4/4/0, 48 circle, `close` 24 `onSurface`, « Annuler » | Connexion, Connexion-PIN |
| `FloatingDock` (= 02/03 `DeviceFloatingToolbar`) + `BottomFadeScrim` | 01 §1.9 (protocol colour table: 03 §1.4) | bottom 44, h64, padding 8, gap 6, radius 32, protocol container bg, shadow 0 8 22 `rgba(70,20,35,.28)` / `rgba(0,0,0,.6)`; leading 48 circle (`close` « Désélectionner » or `grid_view` « Tous les appareils »); selected pill min-w 128 h48 r24 accent, FILL 1 icon 24 + RF 14/20 600, padding 0×20, gap 6; others 48 icon-only FILL 0; disabled α .38. Scrim 150 dp, `surface` 0 → .92 → 1 | Accueil-selection, Ecran, Medias, Miracast |
| `ProtocolShape` (= 02/03 `ExpressiveShapeIcon`), `CookieShape`, `Clover4Shape`, `OrbitBadge`, rounded square + pulse | 01 §1.5, §1.6, §8 | Cookies `r(θ)=mid+amp·cos(N(θ+90°))`: C9 mid 45.62 amp 4.34, C12 46.29/3.71, C7 44.07/5.89 (of 50). Glyph upright, shape layer rotates | 56 (cards, board, Miracast hero), 72 (board), 88 (Lecteur play, static), 120 (empty states, `surfaceContainerHighest`), 137 (Onboarding-1), 160 (Connexion, Onboarding-3) |
| `PulseRing` / `PulseRings` / `PulseDot` | 01 §1.6 (multi-ring: 02 #13) | keyframes scale .6→2.2, α .7→0, `cubic-bezier(.2,0,0,1)`; 1.8 s (status/waiting dot), 2.4 s (device/Connexion, 3 rings staggered 0.8 s); 2 dp border | Main, Accueil-selection, Connexion, Navigateur, Fondations |
| Large pill button: `PrimaryPillButton` = `AccentButton(Large56)` = `CtaPill` | 01 §8 `PrimaryPillButton` (colour variants 02 #8 / 03 #21; trailing-icon variant 04 `CtaPill`) | h56, r28, padding 0×28, gap 8, RF 16/20 600 nowrap, icon 22. Colours = `primary`/`onPrimary` (app screens) or protocol accent/onAccent (device screens). In the app a long label may take two lines, the button growing from its height (Écran, Miracast, the update banner), and a one-word label in a shared row gets a side padding of 16 (Session) | Etat-aucun-appareil, Etat-wifi, Ecran, Session, Contenu protégé, Connexion perdue, Miracast, Ajout-IP, Onboarding 1–3 |
| `ExpressButton` (40) | 01 §8 | full width, h40, r20, padding 0×16, gap 8, `cast` 18 + RF 14/20 600 | Accueil-selection |
| `AccentOutlinedButton` (56 / 48) | 02 #9 | 56: r28, padding 0×28, RF 16/20 600, icon 22. 48: r24, padding 0×18, RF 15/20 600, icon 20. 1 dp inset stroke `outline`, content accent. Variant `OnContainerOutlinedButton` (03 #15): stroke/content = container's onContainer. In the app, two lines and a side padding of 16 as the filled pill | Session, Contenu protégé, Connexion, Lecteur, Navigateur |
| `TextButton` (small) = `AccentTextButton` | 01 §8 / 02 #10 | h44, r22, padding 0×12, gap 2, RF 13/18 600, transparent; colour `primary` or accent | Etat-aucun-appareil, Etat-wifi, Etat-connexion-perdue |
| `TintedBanner` (= 01 `TipCard`, 04 `InfoNote`) | 02 #7 | r24, tint @12 % bg, padding 12/4/12/16 with the `close` button, 12/16/12/16 without (the mockup keeps 4 there too, which puts the text against the edge), Row(Top) gap 12, icon 22 in tint (padding-top 2), title RF 14/20 600 `onSurface`, body RF 13/18 400 `onSurfaceVariant`, gap 2, optional 44 `close` 22 (margin −4 vertical). Tints: primary (Astuce), warning `#8A5A00/#F8BD49` (DND, Contenu protégé), Miracast accent (Pourquoi), DLNA accent (privacy note) | Etat-aucun-appareil, Ecran, Etat-contenu-protege, Miracast, Onboarding-2 |
| `StatusChip` | 02 #4 | h28, padding 0×10, r14, bg `surface`, gap 6, dot 8, RF 12/16 500 `onSurface`; dot static or `blink 1.2s ease-in-out` | Ecran (« Prête »), Session / Contenu protégé (« En direct · mm:ss »), Lecteur (« Sur la TV ») |
| `InfoChip` | 02 #5 | h32, padding 0×12, r10, bg `surface`, gap 6, icon 18 accent, RF 13/18 500 | Ecran, Session, Contenu protégé |
| `Badge` (« Recommandé », « À chaque fois ») | 01 §8 `RecommendedBadge` | h28, padding 0×10, r14, RF 12/16 700 ls 0.3, nowrap; optional 16 icon, gap 4 | Main, Accueil-selection, Onboarding-2 |
| `Tag` | 01 §8 | pill r999, padding 4×10, RF 11/14 600; protocol or neutral (`surfaceContainerHighest`/`onSurfaceVariant`) | Recherche |
| `SegmentedControl` (= 02 `SegmentedRow`, 03 `MediaTypeTabs`) | 04 §4.5 | track h48, padding 4, gap 4, r24, `surfaceContainerHigh`; pill 40 (44 touch, margin −2/padding 2), r16, padding 0×8, gap 4, RF 14/18 600, optional 18 icon (FILL 1 when selected); widths equal (`flex 1 1 0`) or content-proportional (`flex 1 1 auto`); selected = `primary` (app) or protocol accent (device) | Session, Session-infos, Medias, Reglages |
| `Switch` (`AllcastSwitch`) | 04 §4.5 (accent variant 02 §5) | 52 × 32 track r16, thumb 24 at x 24 / y 4, `check` 16; 44 touch (margin −6/padding 6); checked colours primary/onPrimary/primary or accent/onAccent/accent | Session, Session-infos, Reglages |
| `SegmentedListItem` (grouped rows) | 04 §7 | `surfaceContainerLow`, outer radius 24; inner radius / gap: Reglages 6 / 2, Onboarding-2 8 / 6, Recherche 8 / 4 | Recherche, Onboarding-2, Reglages |
| `SectionHeader` | 01 §8 (variants 04 §4.3, 03 #3 / #26) | RF 14/20 600 in `primary` (app) or accent (device). Padding: 8 4 0 (Recherche), 16 4 4 (Reglages), 0 4 0 (Ajout-IP « Pièce »), Row with count (Médias) | Recherche, Reglages, Ajout-IP, Medias |
| `FilterChip` (= 03 `RoomFilterChip`) | 01 §8 | h32 (44 touch), r8, RF 13/18 600; unselected 1 dp inset `outlineVariant`, `onSurfaceVariant`, padding 0×14; selected `primaryContainer`/`onPrimaryContainer`, `check` 18, padding 0 14 0 8, gap 4 | Recherche, Ajout-IP |
| `ProtocolIconTile` (= 03 `DeviceIconTile`, 04 `DeviceChip`) | 04 §7 | protocol container bg, on-container glyph. Presets: 36/r12/20, 40/r14/22, 44/r14/24, 48/r14/26, 48/r16/22 | Recherche, Ajout-IP, Onboarding-2, Onboarding-3, Reglages, Notification |
| Device cards (`DeviceHeroCard`, `DeviceTile`, `BrowserEntryCard`) | 01 §8 | r28, padding 16 (browser 12/12/12/16), min-h 156 / 164 / 80; selected: scale 1.03 + 3 dp accent outline offset 3 + shadow; dimmed α .5 scale .96 | Main, Accueil-selection |
| `HeroCard` | 02 #3 | r32, padding 20/20/16 (Navigateur 20), protocol container / onContainer | Ecran, Session, Contenu protégé, Navigateur, Miracast |
| `SelectableOptionCard` | 02 #6 | r28, padding 16, gap 8, drawing 34 × 58 (52 × 88 in the mockup, before the third choice: the button stays above the dock); selected = container + 3 dp accent outline offset 3 + `check_circle`; unselected `surfaceContainerLow` + `radio_button_unchecked` in `outline` | Ecran |
| Content cards on `surfaceContainerLow`, r24 (`StepChecklist`, `SettingsCard`, `InfoListCard`/`InfoRow`, `NumberedStepsCard`, `StatusCard`, `VolumeCard`, `FoundDeviceCard`) | 02 #15, #20, #25; 03 #11, #17, #19, #25 | r24, `surfaceContainerLow`; row dividers 1 dp `outlineVariant` top border | Connexion, Session(-infos), Miracast, Navigateur, Lecteur, Ajout-IP |
| `EmptyState` (= 02 `StateMessage`) | 01 §8 (status-line variant 02 #26) | 120 Cookie 9 `surfaceContainerHighest` spin 40 s + 52 icon `onSurfaceVariant`; title GSF 26/32 mt 28; body RF 15/22 max-w 300 mt 10; [status RF 13/18 500 mt 16]; primary pill mt 28; text button mt 8; bottom padding 0 / 72 / 96 | Etat-aucun-appareil, Etat-wifi, Etat-connexion-perdue |
| `CircularSpinner` | 02 #14 | 24 or 20; r 9/24, stroke 3/24, dash 18 60, track accent @20 %, spin 1 s linear | Connexion, Etat-connexion-perdue |
| `SearchBar` | 01 §8 | h56, r28, `surfaceContainerHigh`, margin 8/12/8/8, no inner padding | Recherche |
| `AllcastFilledTextField` | 03 #22 | r 16/16/4/4, `surfaceContainerHigh`, padding 8/4/6/16, 2 dp inset bottom indicator `primary` | Ajout-IP |
| `DiscoveryStatusRow` | 01 §8 | h32, padding 0×4, gap 10, dot 10 (+ pulse 1.8 s when live), RF 13/18 500 | Main, Accueil-selection, Etat-aucun-appareil |
| `MiniPlayer` | 03 #5 | h64, inset 16, bottom 120, r20, protocol container, shadow 0 6 18, 3 dp progress inset 20 | Medias |
| Onboarding scaffold (`OnboardingScaffold`, `SkipLink`, `PageIndicator`) | 04 §7 | padding 16/24/40; skip RF 15/20 600 primary; dots 28×8 / 8×8 r4 | Onboarding 1–3 |
| Settings rows (`SettingsRow`, `SettingsFooter`) | 04 §4.3–4.5 (§4.6 `ProtocolPriorityRow` and §4.7 `SavedDeviceRow`: history, not in the app) | see spec | Reglages |
| System surfaces (`AllcastTileService`, `CastNotification`) | 04 §5, §7 | see spec | Notification |
| Live preview, metrics, PIN, keypad, seek bar, transport, QR | 02 #16–19, #24; 03 #9, #10, #14 | see spec | Session(-infos), Contenu protégé, Connexion-PIN, Lecteur, Navigateur |

### 2.1 Colour tokens (canonical: 01 §1.2 and §1.3)

- Rose roles (light / dark): `primary #8C4A5A / #FFB1C1`, `onPrimary #FFFFFF / #551D2D`, `primaryContainer #FFD9E0 / #713343`, `onPrimaryContainer #3A0718 / #FFD9E0`, `surface #FFF8F7 / #191113`, `onSurface #22191B / #EFDFE1`, `surfaceContainerLow #FCF0F1 / #22191B`, `surfaceContainerHigh #F1E4E5 / #312829`, `error #BA1A1A / #FFB4AB` (`onError #FFFFFF / #690005`). All on the Fondations board.
- Roles used by the screens but not on the board: `onSurfaceVariant #524345 / #D7C1C4`, `outline #847375 / #9F8C8F`, `outlineVariant #D7C1C4 / #524345`, `surfaceContainerHighest #EBDEE0 / #3C3234`, QS shade `#F6EAEB / #140C0E` (system only), notification card `#FFFFFF / #312829` (system only).
- Semantic extras: `success` = DLNA accent `#2F6A3E / #97D5A0`; `warning #8A5A00 / #F8BD49` (light differs from the Navigateur accent `#7F5700`); tints at 12 % alpha of primary, warning, Miracast accent, DLNA accent.
- Protocols (accent / onAccent / container / onContainer, light then dark): Cast `#3A5BA9 #FFFFFF #DAE2FF #001946` · `#B1C5FF #002C71 #23438F #DAE2FF`; AirPlay `#5E4DB2 #FFFFFF #E6DEFF #1A0063` · `#CBBEFF #2F1A83 #46339A #E6DEFF`; Miracast `#006A6A #FFFFFF #9CF1F0 #002020` · `#80D5D4 #003737 #004F4F #9CF1F0`; DLNA `#2F6A3E #FFFFFF #B2F1BA #00210C` · `#97D5A0 #003919 #155129 #B2F1BA`; Navigateur web `#7F5700 #FFFFFF #FFDEA6 #281800` · `#F8BD49 #432C00 #604100 #FFDEA6`.
- Shadows: floating `rgba(70,20,35,0.28)` light / `rgba(0,0,0,0.6)` dark (dock 0 8 22, selected card 0 10 24, mini-player 0 6 18).

### 2.2 Typography tokens (canonical names)

GSF = Google Sans Flex (bundled variable TTF), RF = Roboto Flex. Letter-spacing is 0 unless stated. One family/size/line-height/weight combination = one token; aliases used in the specs are listed so they map to the same `TextStyle`. "this index" = the spec describes the style without a token name, and the name is proposed here.

| Canonical token | Family | Size/LH | Weight | Extras | Aliases in specs | Defined in |
|---|---|---|---|---|---|---|
| `boardTitle` | GSF | 48/56 | 500 | ls −0.5 | (board only) | 01 |
| `onboardingTitle` | GSF | 36/44 | 500 | ls −0.5 | | 04 |
| `brandTitle` | GSF | 32/40 | 500 | ls −0.3 | | 01 |
| `pageTitle` | GSF | 32/40 | 500 | | `pinDigit` (+ tnum, 02) | 04 |
| `addressDisplay` | GSF | 30/36 | 500 | tnum | Navigateur address (03 §9, unnamed) | this index |
| `metric` | GSF | 28/32 | 500 | tnum | `metricValue` (02, renamed) | 01 |
| `stateTitle` | GSF | 26/32 | 500 | balance when centred | `displayState` (02, renamed), `keypadDigit` (02) | 01 |
| `tvCode` | GSF | 26/30 | 500 | ls 6, tnum | | 02 |
| `mediaTitle` | GSF | 24/32 | 500 | | Lecteur media title (03 §9, unnamed) | this index |
| `heroTitleSmall` | GSF | 24/30 | 500 | | Miracast hero title (03 §9, unnamed) | this index |
| `topBarTitle` | GSF | 22/28 | 500 | ellipsis | `pageTitle (top bar)` (02, renamed) | 04 |
| `cardTitleLarge` | RF | 18/24 | 600 | | | 01 |
| `cardTitle` | RF | 17/22 | 600 | | | 01 |
| `listTitle` | RF | 16/22 | 600 | | option-card title (02, was `cardTitle`), found-device name (03) | 01 |
| `settingsTitle` | RF | 16/22 | 500 | | | 04 |
| `input` | RF | 16/24 | 400 | | `onboardingBody` (04), `boardLead` (01), text-field value (03) | 01 |
| `buttonLarge` | RF | 16/20 | 600 | | | 01 |
| `stateBody` | RF | 15/22 | 400 | | `bodyLarge` (02, renamed) | 01 |
| `buttonMedium` | RF | 15/20 | 600 | | `skipLink`, `permissionTitle`, `notifTitle` (04), waiting title (03), active step (02) | 02 |
| `rowTitle` | RF | 15/20 | 500 | | Session settings rows, done step (02) | 02 |
| `stepLabel` | RF | 15/20 | 400 | | pending step (02), Miracast steps (03) | 02 |
| `sectionHeader` / `button` / `tipTitle` | RF | 14/20 | 600 | | `notifAction` (04), banner title, dock label, mini-player title | 01 |
| `labelMedium` | RF | 14/20 | 500 | | `qsDate` (04), InfoRow value (+ tnum, 02) | this index |
| `body` | RF | 14/20 | 400 | | | 01 |
| `rankNumber` | RF | 14/20 | 700 | tnum | | 04 |
| `segmentLabel` | RF | 14/18 | 600 | | `qsTileLabel` (04) | 04 |
| `chipLabel` / `textButton` | RF | 13/18 | 600 | | | 01 |
| `statusLabel` | RF | 13/18 | 500 | | InfoChip, history chip, retry status | 01 |
| `pillLabel` | RF | 13/18 | 700 | | | 04 |
| `supporting` | RF | 13/18 | 400 | | | 01 |
| `numberBadge` | RF | 13/16 | 700 | | Miracast step number badge (03 §9, unnamed) | this index |
| `permissionSubtitle` | RF | 12/17 | 400 | | | 04 |
| `footnote` | RF | 12/18 | 400 | | | 04 |
| `badge` | RF | 12/16 | 700 | ls +0.3 | | 01 |
| `countLabel` | RF | 12/16 | 600 | | « Appareil trouvé » overline (03), board « Clair/Sombre » (01 `caption` 600) | 01 |
| `labelSmall` | RF | 12/16 | 500 | | StatusChip, volume label, field label, times (tnum), `notifHeader` (04), board shape labels (01 `caption` 500) | this index |
| `caption` | RF | 12/16 | 400 | | `topBarSubtitle`, `qsTileSubtitle` (04), metric label/unit, counts | 01 |
| `tag` | RF | 11/14 | 600 | | `swatch` name (01 board) | 01 |
| `micro` | RF | 11/14 | 500 | | TV mock caption (02) | 02 |

---

## 3. Material Symbols used (consolidated)

All 84 glyph/fill combinations below were identified by matching every inline `<path d>` (viewBox `0 -960 960 960`) **byte for byte** against `@material-symbols/svg-400` 0.50.0, **Rounded** style (wght 400, GRAD 0, opsz 48 paths). No unknown glyph remains. Fill: `1` = only the `-fill` variant matches, `0` = only the plain variant matches, `—` = both variants share the same path (fill-agnostic). Sizes in dp. Screens are the light files (dark files use the same glyphs).

| Symbol | Fill | Sizes | Screens (sizes) |
|---|---|---|---|
| `add` | — | 18, 22, 24 | Ajout-IP (18/22), Reglages (24) |
| `airplay` | 1 | 20, 22, 28, 52 | Accueil-selection (28), Connexion-PIN (20), Fondations (28), Main (28), Onboarding-1 (52), Onboarding-3 (22), Reglages (20/22) |
| `arrow_back` | — | 24 | Ajout-IP (24), Ecran (24), Etat-connexion-perdue (24), Etat-contenu-protege (24), Medias (24), Miracast (24), Navigateur (24), Recherche (24), Reglages (24), Session-infos (24), Session (24) |
| `arrow_forward` | — | 22 | Onboarding-1 (22), Onboarding-2 (22), Onboarding-3 (22) |
| `aspect_ratio` | 0 | 16, 24 | Reglages (24), Session-infos (16) |
| `backspace` | 0 | 24 | Connexion-PIN (24) |
| `bluetooth` | — | 24 | Notification (24) |
| `brightness_auto` | 1 | 18 | Reglages (18) |
| `cancel` | 0 | 22 | Ajout-IP (22) |
| `cast` | 1 | 14, 18, 20, 22, 28, 32, 52, 72 | Accueil-selection (18/28), Connexion (72), Ecran (18/22), Fondations (28/32), Main (28), Notification (14), Onboarding-1 (52), Onboarding-3 (22), Reglages (20/22) |
| `cast_connected` | 1 | 24 | Notification (24) |
| `check` | — | 16, 18, 72 | Ajout-IP (18), Onboarding-2 (18), Onboarding-3 (72), Recherche (18), Reglages (16), Session-infos (16), Session (16) |
| `check_circle` | 1 | 24 | Ajout-IP (24), Connexion (24), Ecran (24) |
| `chevron_right` | — | 22, 24 | Accueil-selection (24), Main (24), Reglages (22) |
| `close` | — | 22, 24 | Accueil-selection (24), Connexion-PIN (24), Connexion (24), Ecran (22), Etat-aucun-appareil (22), Medias (24), Recherche (24) |
| `connected_tv` | 1 | 20, 22, 28, 52 | Accueil-selection (28), Fondations (28), Main (28), Miracast (28), Onboarding-1 (52), Onboarding-3 (22), Reglages (20) |
| `content_copy` | 1 | 20 | Navigateur (20) |
| `contrast` | — | 24 | Reglages (24) |
| `dark_mode` | 0 | 18 | Reglages (18) |
| `do_not_disturb_on` | 0 | 24 | Notification (24) |
| `drag_indicator` | 0 | 24 | Reglages (24) |
| `edit` | 0 | 20, 24 | Ajout-IP (24), Notification (20), Reglages (24) |
| `flashlight_on` | 0 | 24 | Notification (24) |
| `forward_10` | — | 24 | Lecteur (24) |
| `grid_view` | 0 | 24 | Ecran (24), Medias (24), Miracast (24) |
| `hd` | 1 | 18 | Ecran (18) |
| `help` | 0 | 22, 24 | Miracast (22/24), Navigateur (24), Reglages (24) |
| `hide_image` | 0 | 36 | Etat-contenu-protege (36) |
| `high_quality` | 0 | 24 | Reglages (24) |
| `history` | — | 18 | Ajout-IP (18) |
| `image` | 1 | 18 | Medias (18) |
| `info` | 0 | 24 | Reglages (24) |
| `keyboard_arrow_down` | — | 24 | Etat-contenu-protege (24), Lecteur (24), Session (24) |
| `keyboard_arrow_up` | — | 20, 24 | Notification (20), Session-infos (24) |
| `lan` | 1 | 24 | Onboarding-2 (24) |
| `language` | — | 20, 26, 28, 52 | Accueil-selection (26), Fondations (28), Main (26), Onboarding-1 (52), Reglages (20) |
| `light_mode` | 0 | 18 | Reglages (18) |
| `light_mode` | 1 | 22 | Notification (22) |
| `lightbulb` | 0 | 22 | Etat-aucun-appareil (22) |
| `link_off` | — | 52 | Etat-connexion-perdue (52) |
| `live_tv` | 1 | 20, 22, 24, 28 | Accueil-selection (28), Fondations (28), Main (28), Onboarding-3 (22), Recherche (24), Reglages (20/22) |
| `mobile_lock_portrait` | 0 | 24 | Reglages (24) |
| `mobile_rotate` | 0 | 24 | Notification (24) |
| `mobile_vibrate` | 0 | 24 | Reglages (24) |
| `more_vert` | — | 24 | Ecran (24), Etat-contenu-protege (24), Lecteur (24), Session-infos (24), Session (24) |
| `movie` | 0 | 16, 18 | Medias (18), Session-infos (16) |
| `music_note` | — | 18 | Medias (18) |
| `notifications` | 1 | 24 | Onboarding-2 (24) |
| `notifications_off` | 0 | 22 | Ecran (22) |
| `open_in_new` | — | 22 | Miracast (22) |
| `palette` | 0 | 24 | Reglages (24) |
| `pause` | 0 | 22 | Etat-contenu-protege (22), Session-infos (22), Session (22) |
| `pause` | 1 | 18, 22, 40 | Lecteur (40), Medias (22), Notification (18) |
| `photo_library` | 0 | 24 | Accueil-selection (24), Ecran (24), Miracast (24) |
| `photo_library` | 1 | 24 | Medias (24) |
| `power_settings_new` | — | 22 | Etat-wifi (22) |
| `radio_button_unchecked` | — | 24 | Connexion (24), Ecran (24) |
| `refresh` | — | 22 | Etat-aucun-appareil (22), Etat-connexion-perdue (22) |
| `release_alert` | 0 | 24 | Reglages (24) |
| `replay_10` | — | 24 | Lecteur (24) |
| `router` | 0 | 24 | Ajout-IP (24) |
| `screen_share` | 0 | 24 | Medias (24) |
| `screen_share` | 1 | 18, 24 | Accueil-selection (24), Ecran (24), Etat-contenu-protege (18), Miracast (24), Onboarding-2 (24), Session-infos (18), Session (18) |
| `search` | — | 24 | Accueil-selection (24), Etat-aucun-appareil (24), Etat-wifi (24), Main (24), Medias (24) |
| `settings` | 0 | 20, 24 | Accueil-selection (24), Etat-aucun-appareil (24), Etat-wifi (24), Main (24), Notification (20) |
| `share` | 1 | 20 | Navigateur (20) |
| `shield_lock` | 0 | 22 | Etat-contenu-protege (22) |
| `skip_next` | 1 | 32 | Lecteur (32) |
| `skip_previous` | 1 | 32 | Lecteur (32) |
| `speed` | 0 | 16 | Session-infos (16) |
| `star` | 0 | 24 | Reglages (24) |
| `star` | 1 | 16, 24 | Accueil-selection (16), Main (16), Reglages (24) |
| `stop` | 0 | 20 | Lecteur (20) |
| `stop` | 1 | 18, 22 | Etat-contenu-protege (22), Notification (18), Session-infos (22), Session (22) |
| `swap_vert` | — | 24 | Reglages (24) |
| `timer` | 0 | 16 | Session-infos (16) |
| `tv` | 1 | 22, 24, 26, 28 | Accueil-selection (28), Ajout-IP (24), Main (28), Notification (26), Onboarding-3 (22), Recherche (24), Reglages (22) |
| `verified_user` | 0 | 22 | Onboarding-2 (22) |
| `volume_down` | 0 | 24 | Lecteur (24) |
| `volume_up` | 0 | 24 | Lecteur (24), Reglages (24) |
| `volume_up` | 1 | 18 | Etat-contenu-protege (18), Session-infos (18), Session (18) |
| `wifi` | — | 24 | Notification (24) |
| `wifi_find` | 0 | 52 | Etat-aucun-appareil (52) |
| `wifi_off` | — | 52 | Etat-wifi (52) |

Notes on the icon set:
- Protocol glyphs (01 §1.3): Google Cast `cast` (device cards; Cast TV devices may use `tv`, see 01 note), AirPlay `airplay`, Miracast `connected_tv`, DLNA `live_tv`, Navigateur web `language`. All are FILL 1 except `language`, which is fill-agnostic. There is no `ondemand_video` file in the package; the earlier DLNA name was wrong.
- Seven glyphs appear in both fill states: `light_mode`, `pause`, `photo_library`, `screen_share`, `star`, `stop`, `volume_up`. For `photo_library` / `screen_share` (dock tabs, Médias segment) FILL 1 = selected. For the others the choice depends on the place; the per-screen tables give it.
- Compose: the `androidx.compose.material.icons` set is Material Icons, not Material Symbols, and its paths differ. Import the SVGs from `@material-symbols/svg-400/rounded/<name>.svg` or `<name>-fill.svg` as vector drawables. Per-screen icon tables: 01 §7, 02 §9, 03 §7, 04 §6.

---

## 4. Designer annotations (verbatim from `design/maquette/canvas.json`)

Quoted exactly, including the typographic apostrophes, guillemets with ordinary spaces (none of the annotations contains U+00A0) and the line breaks of `s-0`.

**`t-0`**: section title (`title1`) above the first artboard row, y 0, max-w 3210. Captured in: 01 §0, 02 preamble.

> Parcours principal : Accueil → TV → Écran → Dupliquer → Session

**`s-0`**: sticky note, teal, x 3290 y 260, w 300 (right of the light main-flow row, which ends at x 3210). Captured in: 01 §0, 02 preamble.

> Parcours express en 2 taps : touchez la TV recommandée, puis « Dupliquer l’écran » dans sa carte.
> 
> Parcours complet : carte → onglet Écran → Dupliquer → connexion → session.
> 
> Les écrans sont reliés : lancez Play depuis Accueil (clair ou sombre).

**`t-1`**: section title, y 3072. Captured in: 04 §0.

> Onboarding

**`t-2`**: section title, y 5400. Captured in: 01 §0, 03 preamble.

> Médias et recherche

**`t-3`**: section title, y 7728. Captured in: 03 preamble.

> Autres façons de diffuser

**`t-4`**: section title, y 10056, max-w 1800. Captured in: 01 §0, 02 preamble.

> États vides et erreurs

**`t-5`**: section title, y 12384. Captured in: 04 §0.

> Système et réglages

**`s-5`**: sticky note, orange, x 940 y 12644, w 300 (right of « Notification et tuile · clair » and « Réglages · clair »). Captured in: 04 §0.

> Tuile Allcast : un appui reprend la diffusion sur la dernière TV, un appui long ouvre Allcast. Pendant une diffusion, elle affiche la TV et la notification reste jusqu’à « Arrêter ».

**`t-fondations`**: section title, y 16984. Captured in: 01 §0.

> Fondations

---

## 5. Corrections made during this review

All edits were made in place. Section numbering and file structure are unchanged.

**`01-foundations-home.md`**
1. DLNA glyph: `ondemand_video` → **`live_tv`** (FILL 1) in §1.3, the §2.2 tile table, the §4.2 search row, the §7 icon index and Q3. The path is byte-identical to `live_tv-fill.svg`, and the package has no `ondemand_video` file.
2. §7 Fill column: `search` and `language` changed from 0 to "—" (fill-agnostic: both variants share the path), and the "—" legend was added to the §7 intro.
3. `TextButton (small)`: added "gap 2" (for an optional icon), in the §5.2 tree and the §8 row. Noted that it is the same component as 02 `AccentTextButton`.
4. §1.9 floating dock: noted that it is the same component as `DeviceFloatingToolbar` in 02/03, and that §1.9 is canonical.
5. Annotations (§0): the t-4 line now says the band also holds Connexion perdue and Contenu protégé. Added the t-2 line, which records that Recherche sits in the « Médias et recherche » band.
6. Q14 marked resolved: `settings` FILL 0 and `lightbulb` FILL 0 were confirmed against the package.

**`02-cast-flow.md`**
7. Two Etat-contenu-protege strings were written with an ordinary space before « : ». They now contain the real U+00A0, as in the HTML, and are in backticks: `Choisi seul par Allcast : c’est…` and `Cette appli interdit la copie de son écran : …`.
8. Annotations: s-0 is now quoted as its three paragraphs, and a t-4 band line was added (Connexion perdue and Contenu protégé are in « États vides et erreurs », not in the main-path band).
9. §0 on-colours: the note said several onAccent/onContainer values were missing. It now lists every protocol's values from the Fondations board, and Q1 was reworded so they are no longer an open point.
10. §1.2 is marked as the canonical top-bar definition, also used by the spec 03 screens and by Reglages (`SettingsTopAppBar`). The §2 `DeviceFloatingToolbar` note now points to 01 §1.9 `FloatingDock`.
11. Typography token names aligned with 01/04:
   - "pageTitle (top bar)" → `topBarTitle`, because spec 04 `pageTitle` is GSF 32/40.
   - `displayState` → `stateTitle`.
   - `metricValue` → `metric`.
   - `bodyLarge` → `stateBody`.
   - `cardTitle` (option card, 16/22) → `listTitle`, because 01 `cardTitle` is 17/22.
   - `buttonLarge` is marked "= spec 01".
12. §9 Fill column: `arrow_back`, `more_vert`, `close`, `radio_button_unchecked`, `check`, `keyboard_arrow_down`, `keyboard_arrow_up`, `link_off` and `refresh` changed from 0 to "—", and the legend was added.

**`03-media-other.md`**
13. §0: removed the claim that dark onPrimary `#551D2D` is "not in Fondations". It is the text colour of the « Primaire · sombre » swatch.
14. §0.2 protocol table: filled in the missing onAccent values (AirPlay, DLNA, Navigateur) and onContainer values (AirPlay, DLNA) from the Fondations board. Q16 (on-colours) marked resolved.
15. §1.4: the dock alias now points to 01 §1.9.
16. Medias incoming links: Accueil-selection reaches Medias through the dock's « Médias » tab. The spec had said "a button in the selected card".
17. §7 intro: the inline paths are byte-identical to `@material-symbols/svg-400` 0.50.0 (Rounded). The spec had said they came from an older release and needed visual comparison.
18. §7 Fill column:
   - `arrow_back`, `keyboard_arrow_down` (noted "not `expand_more`"), `search`, `more_vert`, `close`, `replay_10`, `forward_10`, `open_in_new`, `history`, `check` and `add` changed to "—".
   - `music_note` changed to "— (solid in both variants)".
   - `share` changed to **1**.
   - The "two exceptions" sentence now includes `share`.

**`04-onboarding-settings-system.md`**
19. Onboarding-1 cookie parameters aligned with spec 01, which matches a least-squares fit of the HTML paths within 0.02:
   - C9 mid 45.62, amp 4.34.
   - C12 mid 46.29, amp 3.71.
   - C7 mid 44.07, amp 5.89.
20. Onboarding-1 vs Main rotation speeds: the §1.2 note and Q1 now give an explicit per-protocol comparison.
21. Section-header reference:
   - « spec 01's home section header » corrected to the **Recherche** section header (padding 8 4 0), in §4.3 and in the §7 `SettingsSectionHeader` row.
   - Ajout-IP « Pièce » (0 4 0) added there.
   - Q16 now says "on Recherche (Main has no section header)" instead of "on Main".
22. `drag_indicator` Fill: "—" → **0** (only the FILL 0 file matches).
23. §0.2 DLNA note: `live_tv` is the canonical name and spec 01 now uses it. Q2 marked resolved.
24. `SettingsTopAppBar` is marked as the same component as 02 §1.2 `DeviceTopBar` (canonical). `InfoNote` is marked as the same component as 01 `TipCard` and 02 `TintedBanner`.

---

## 6. Verification log (what was checked, and how)

- **Artboard coverage:** all 45 `canvas.json` artboards map to a spec section (table §1).
- **Light/dark pairs:** for all 22 pairs, the tags, attributes and text match. Only colours, `href`s and `<title>` differ. Every dark hex claimed in the specs was checked against a per-screen light→dark colour map.
- **Strings:** a script found every visible text node, `aria-label` and `value` attribute of all 44 HTML files in the specs. Counts of U+00A0 per screen match the specs, for example Main 5, Etat-aucun-appareil 8, Ecran 5, Miracast 6, Navigateur 4, Onboarding-3 2. Reglages, Notification and Onboarding-1/2 contain 0.
- **Icons:** every inline SVG path matched a file of `@material-symbols/svg-400` 0.50.0 (Rounded) byte for byte. That gives 84 glyph/fill combinations, with 0 unknowns, consolidated in §3.
- **Geometry:** each phone screen was rendered in headless Chrome, and element boxes were measured with a script. Every screen was checked against 3–4 numbers from its spec tree.
  - Main: hero 16,192 358×156, tiles 173×166, browser card 16,716 358×84.
  - Accueil-selection: selected card 368.7×206, dock 69,736 252×64.
  - Recherche: bar 8,40 370×56, rows 358×68.
  - Ecran: hero 16,100 358×138, option cards 173×192, CTA y 548.
  - Connexion: steps card 16,507 358×148.
  - Connexion-PIN: keys 114×56.
  - Session: buttons 175×56, settings card 16,483 358×193.
  - Session-infos: metric grid 16,756 358×172.
  - Etat-contenu-protege: banner 16,415 358×100.
  - Etat-connexion-perdue: block 0,219 390×406.
  - Etat-aucun-appareil: tip 16,712 358×100.
  - Etat-wifi: centred block at y 265.
  - Medias: segments 114×40.
  - Lecteur: art 358×201.4.
  - Navigateur: hero 358×416, QR 216.
  - Miracast: hero 358×200.
  - Ajout-IP: fields 58/54, CTA y 576.
  - Onboarding-1: title 24,548 342×88.
  - Onboarding-2: permission rows 78 tall (from the PNG).
  - Onboarding-3: cookie 115,230.
  - Reglages: all row y from 100 to 1862.
  - Notification: QS tiles 175×72, card 16,429 358×170.

  Text-dependent heights (line wraps) were checked against the designer's PNGs in `design/maquette-png/`, because the local Roboto Flex build wraps slightly differently from Google Fonts.
- **Shapes:** a least-squares fit of the cookie paths gives C9 45.616/4.357, C12 46.276/3.710, C7 44.084/5.892, all within 0.02 of 01 §1.5. The Onboarding-1 shape mapping and spin durations (24/30/36/42 s, alternating direction) were confirmed.
- **Shadows:** the box-shadow inventory matches the specs. Spec 04 screens have none.
- **Navigation:** every `href` matches the specs' interaction maps (graph in §1).
- **Shared components:** each component in §2 has the same metrics in every spec that describes it. Remaining differences are only names (aliases are listed in §2) and the documented colour variants (primary vs protocol accent).
