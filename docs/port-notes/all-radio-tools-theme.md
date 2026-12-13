# All Radio Tools → Allcast: theme, fonts, icons, resources and `ui/components` (implementation notes)

> **Note (December 2026):** DLNA/UPnP and the browser mode were removed from the app on the owner's decision; what these notes say of them is kept for the record.

Source: `/home/user/toftmalone/all-radio-tools` (package `com.allnetworktools`, read-only). All paths below are relative to that root
unless stated. Every file listed in the task was read in full.

Files covered:

- `app/src/main/java/com/allnetworktools/ui/theme/{Color,Type,Theme,Symbols}.kt`
- `app/src/main/java/com/allnetworktools/ui/components/{Basics,Motion,StatePanel,AdviceCard,LiveRows,RollingText,Charts,Fullscreen,MarkerGlide}.kt`
- `app/src/main/res/font/{google_sans_flex,roboto_flex,material_symbols_rounded}.ttf`
- `app/src/main/res/values/{themes,colors}.xml`, `values-night/{themes,colors}.xml`, `mipmap-anydpi-v26/ic_launcher.xml`
- `app/src/main/res/drawable/{ic_launcher_foreground,ic_notification,splash_icon}.xml`
- `scripts/fetch_fonts.py`, the only font tooling. It subsets the text fonts and the icon font. There is no Gradle task for it, and `CLAUDE.md` says nothing about fonts. README line 262 only says "The `scripts/` folder fetches the fonts".
- For context I also read `MainActivity.kt` (splash exit), `model/Network.kt`, `data/SettingsRepository.kt` (`AppSettings`, `ThemeMode`), `util/Strings.kt` (`S()`), `util/Format.kt` (`fmt()`), and the call sites of the components (Home `CardIcon`, Onboarding `Welcome`, `PageColumn`, `AntApp`).

I also checked the Allcast spec (`/home/user/AllCast/design/spec/01..03-*.md`). Where an ART component matches an Allcast spec component, this file says so.

---

## 0. TL;DR port checklist

1. **Build prerequisites** (from ART `app/build.gradle.kts` and `gradle/libs.versions.toml`):
   - Compose BOM `2026.09.00`.
   - `androidx.compose.material3:material3:1.5.0-alpha29`, pinned outside the BOM. It provides `MaterialExpressiveTheme`, `MotionScheme.expressive()`, `MaterialShapes` and `toShape()`.
   - `com.google.android.material:material:1.14.0`. MDC is used only for `MaterialColors.harmonize`/`getColorRoles`, not for XML themes.
   - Kotlin compiler `optIn` set globally: `androidx.compose.material3.ExperimentalMaterial3ExpressiveApi` and `androidx.compose.material3.ExperimentalMaterial3Api`.
   - `minSdk 31`, `compileSdk 37.2`, `targetSdk 37`, JVM 17.
   - Copy these settings into Allcast or the expressive APIs will not compile.
2. Copy `ui/theme/*` and rename: `AntTheme` → `AllcastTheme`, `AntTypography`/`AntShapes` → `AllcastTypography`/`AllcastShapes`, `NetworkColors` → `ProtocolColors`, `Network` → `Protocol`, `LocalNetworkColors` → `LocalProtocolColors`.
3. Replace the 7-network accent set with the 5 protocols. Same hex values (table in §2.3): Cast = `wifi`, AirPlay = `bt`, Miracast = `sdr`, DLNA = `cell`, Browser = `gnss`. Drop `nfc`, `wifiBt`, the GNSS constellation colours and `constellationColor()`.
4. Palette selection must differ from ART. In ART the static fallback is **Neutral** and Rose is never shown at runtime (§2.1). The Allcast mockups are Rose. Make Rose the static fallback, keep dynamic colour, and offer Neutral as an option (§2.6).
5. Copy `res/font/google_sans_flex.ttf` and `roboto_flex.ttf` as they are. They cover only Latin and Latin Extended-A; extend the charset if Allcast ships more scripts (§4.4).
6. Regenerate `material_symbols_rounded.ttf` with `scripts/fetch_fonts.py --icons`. Point the script at Allcast's `Symbols.kt` first, and fill that file with the Allcast icon list (§4.5).
7. Copy the `ui/components` files except `MarkerGlide.kt` (osmdroid, maps only). Drop `SignalGauge` (dBm-specific) unless a Wi-Fi strength meter is wanted. Keep everything else (§5).
8. Resources:
   - Copy `themes.xml` and `colors.xml` (light and night), renaming the style.
   - Keep the plum adaptive icon background and the pink 9-lobe "biscuit" (cookie).
   - Replace the Wi-Fi-like waves with a cast glyph in the launcher foreground and the animated splash.
   - Replace the notification `cell_tower` with `cast`/`cast_connected`.
   - Copy `leaveSplashScreen()` from `MainActivity.kt`.

---

## 1. How the pieces connect (ART)

```
MainActivity.setContent { AntApp(vm) }
  AntApp → AntTheme(settings) {                      // ui/theme/Theme.kt
     MaterialExpressiveTheme(colorScheme = scheme.animated(), typography = AntTypography,
                             shapes = AntShapes, motionScheme = MotionScheme.expressive()) {
       CompositionLocalProvider(
         LocalContentColor  provides colorScheme.onSurface,
         LocalNetworkColors provides netColors,       // per-network AccentRoles (harmonized if dynamic)
         LocalHaptics       provides Haptics(view, settings.haptics),
         LocalAppSettings   provides settings,
         LocalAccent        provides netColors.wifi)  // default "current accent"
     }
  }
  On each network page / dock:  ProvideAccent(network) { … }  // animates LocalAccent to that network's 4 roles
  Components read: cs (= MaterialTheme.colorScheme), AntTheme.accent, AntTheme.net[network], AntTheme.haptics,
                   gs()/rf() text styles, Sym.* names rendered by Symbol(), Motion.* specs.
  PageColumn provides LocalCardEntrance = true → every SectionCard inside fades up (fadeUp) when it enters.
```

- `AntTheme` is both an `object` (accessors) and a `@Composable fun` (the provider). Kotlin allows the shared name. Keep the pattern: `object AllcastTheme { val protocols; val accent; val haptics; val settings }` plus `@Composable fun AllcastTheme(settings, content)`.
- `cs` is a top-level composable property, `val cs @Composable get() = MaterialTheme.colorScheme`. It is used everywhere as `cs.surfaceContainerLow` and similar. Keep it, because ported code relies on it.

---

## 2. `ui/theme/Color.kt`

### 2.1 Base schemes (exact hex)

**`RoseLight`** = `lightColorScheme(...)`. The KDoc reads: "Seed #8C4A5A, used when the platform cannot provide wallpaper colors."

| role | light | role | light |
|---|---|---|---|
| primary | `#8C4A5A` | onPrimary | `#FFFFFF` |
| primaryContainer | `#FFD9E0` | onPrimaryContainer | `#3A0718` |
| secondary | `#75565C` | onSecondary | `#FFFFFF` |
| secondaryContainer | `#FFD9E0` | onSecondaryContainer | `#2B151A` |
| tertiary | `#7B5733` | onTertiary | `#FFFFFF` |
| tertiaryContainer | `#FFDCBE` | onTertiaryContainer | `#2C1600` |
| error | `#BA1A1A` | onError | `#FFFFFF` |
| errorContainer | `#FFDAD6` | onErrorContainer | `#410002` |
| background / surface | `#FFF8F7` | onBackground / onSurface | `#22191B` |
| surfaceVariant | `#F3DDE0` | onSurfaceVariant | `#524345` |
| surfaceContainerLowest | `#FFFFFF` | surfaceContainerLow | `#FCF0F1` |
| surfaceContainer | `#F6EAEB` | surfaceContainerHigh | `#F1E4E5` |
| surfaceContainerHighest | `#EBDEE0` | | |
| outline | `#847375` | outlineVariant | `#D7C1C4` |
| inverseSurface | `#382E30` | inverseOnSurface | `#FEEDEF` |
| inversePrimary | `#FFB1C1` | | |

**`RoseDark`** = `darkColorScheme(...)`:

| role | dark | role | dark |
|---|---|---|---|
| primary | `#FFB1C1` | onPrimary | `#551D2D` |
| primaryContainer | `#713343` | onPrimaryContainer | `#FFD9E0` |
| secondary | `#E4BDC3` | onSecondary | `#43292E` |
| secondaryContainer | `#5C3F44` | onSecondaryContainer | `#FFD9E0` |
| tertiary | `#EDBD91` | onTertiary | `#462A09` |
| tertiaryContainer | `#60401E` | onTertiaryContainer | `#FFDCBE` |
| error | `#FFB4AB` | onError | `#690005` |
| errorContainer | `#93000A` | onErrorContainer | `#FFDAD6` |
| background / surface | `#191113` | onBackground / onSurface | `#EFDFE1` |
| surfaceVariant | `#524345` | onSurfaceVariant | `#D7C1C4` |
| surfaceContainerLowest | `#140C0E` | surfaceContainerLow | `#22191B` |
| surfaceContainer | `#261D1F` | surfaceContainerHigh | `#312829` |
| surfaceContainerHighest | `#3C3234` | | |
| outline | `#9F8C8F` | outlineVariant | `#524345` |
| inverseSurface | `#EFDFE1` | inverseOnSurface | `#382E30` |
| inversePrimary | `#8C4A5A` | | |

These match the Allcast spec "Palette de base · Rose" (spec 01 §1.2) exactly.

**`NeutralLight`** = `RoseLight.copy(...)`. KDoc: "Neutral base palette shown when Dynamic Color is turned off." Overrides:

| role | value | role | value |
|---|---|---|---|
| primary | `#455E83` | onPrimary | `#FFFFFF` |
| primaryContainer | `#D6E3FF` | onPrimaryContainer | `#001B3D` |
| secondary | `#565F71` | secondaryContainer | `#DAE2F9` |
| onSecondaryContainer | `#131C2B` | | |
| background / surface | `#F8F9FB` | onBackground / onSurface | `#191C20` |
| surfaceVariant | `#E0E2EC` | onSurfaceVariant | `#43474E` |
| surfaceContainerLowest | `#FFFFFF` | surfaceContainerLow | `#F2F3F7` |
| surfaceContainer | `#ECEEF2` | surfaceContainerHigh | `#E6E8EC` |
| surfaceContainerHighest | `#E0E2E6` | | |
| outline | `#73777F` | outlineVariant | `#C3C6CF` |
| inverseSurface | `#2E3035` | inverseOnSurface | `#F0F0F7` |
| inversePrimary | `#ADC6EE` | | |

**`NeutralDark`** = `RoseDark.copy(...)`:

| role | value | role | value |
|---|---|---|---|
| primary | `#ADC6EE` | onPrimary | `#133053` |
| primaryContainer | `#2D476A` | onPrimaryContainer | `#D6E3FF` |
| secondary | `#BEC6DC` | secondaryContainer | `#3E4759` |
| onSecondaryContainer | `#DAE2F9` | | |
| background / surface | `#111318` | onBackground / onSurface | `#E2E2E9` |
| surfaceVariant | `#43474E` | onSurfaceVariant | `#C3C6CF` |
| surfaceContainerLowest | `#0C0E13` | surfaceContainerLow | `#191C20` |
| surfaceContainer | `#1D2024` | surfaceContainerHigh | `#282A2F` |
| surfaceContainerHighest | `#33353A` | | |
| outline | `#8D9199` | outlineVariant | `#43474E` |
| inverseSurface | `#E2E2E9` | inverseOnSurface | `#2E3035` |
| inversePrimary | `#455E83` | | |

Non-obvious details of Neutral:

- Because it is a `.copy()` of Rose, Neutral **keeps Rose's** tertiary family (`#7B5733`…), error family, `onSecondary` and **`surfaceTint`**.
- `lightColorScheme(surfaceTint = primary)` defaults surfaceTint to the primary passed in, so Neutral's surfaceTint is still the Rose `#8C4A5A` / `#FFB1C1`.
- `surfaceBright`, `surfaceDim`, `scrim` and the `*Fixed` roles are never passed. They are the M3 baseline defaults (purple baseline) in both Rose and Neutral.
- ART does not use M3 components that tint by `surfaceTint` much, so this goes unnoticed there. In Allcast, set `surfaceTint` (and `surfaceBright`/`surfaceDim` if they are used) explicitly in both palettes.

**Where Rose is actually used in ART.** `fun staticColorScheme(dark) = if (dark) NeutralDark else NeutralLight`, and `AppSettings.dynamicColor` defaults to `true`. It is not even persisted (KDoc: "Always on: colours follow the wallpaper (Material You)"). minSdk is 31, so `dynamicLight/DarkColorScheme` always works. The result is that **the Rose Compose schemes are never shown at runtime.** Rose survives only:

- as the base of Neutral's `.copy()`;
- in XML: `window_bg` `#FFF8F7`/`#191113`, the splash background and `ic_launcher_bg` `#8C4A5A`;
- in the launcher and splash art (`#8C4A5A` / `#FFD9E0`).

### 2.2 Accent model

```kotlin
@Immutable data class AccentRoles(val accent: Color, val onAccent: Color, val container: Color, val onContainer: Color)

@Immutable data class NetworkColors(
    val wifi: AccentRoles, val bt: AccentRoles, val cell: AccentRoles, val gnss: AccentRoles,
    val good: Color, val fair: Color, val poor: Color,
    val gps: Color, val galileo: Color, val glonass: Color, val beidou: Color, val qzss: Color,
    val shadow: Color,
    val sdr: AccentRoles, val nfc: AccentRoles, val wifiBt: AccentRoles,
) { operator fun get(network: Network): AccentRoles = when (network) { Wifi -> wifi; Bluetooth -> bt; Cellular -> cell; Gnss -> gnss; Sdr -> sdr; Nfc -> nfc; WifiBt -> wifiBt } }
```

`private val BaseAccents` holds the seed per network, which equals the light accent: Wifi `#3A5BA9`, Bluetooth `#5E4DB2`, Cellular `#2F6A3E`, Gnss `#7F5700`, Sdr `#006A6A`, Nfc `#A0412D`, WifiBt `#9A4521`.

**`NetworkColorsLight`** (AccentRoles order: accent, onAccent, container, onContainer):

| key | accent | onAccent | container | onContainer |
|---|---|---|---|---|
| wifi | `#3A5BA9` | `#FFFFFF` | `#DAE2FF` | `#001946` |
| bt | `#5E4DB2` | `#FFFFFF` | `#E6DEFF` | `#1A0063` |
| cell | `#2F6A3E` | `#FFFFFF` | `#B2F1BA` | `#00210C` |
| gnss | `#7F5700` | `#FFFFFF` | `#FFDEA6` | `#281800` |
| sdr | `#006A6A` | `#FFFFFF` | `#9CF1F0` | `#002020` |
| nfc | `#A0412D` | `#FFFFFF` | `#FFDAD3` | `#3E0500` |
| wifiBt | `#9A4521` | `#FFFFFF` | `#FFDBCE` | `#370E00` |

The other light colours:

- good `#2F6A3E`, fair `#8A5A00`, poor `#BA1A1A`.
- gps `#3A5BA9`, galileo `#5E4DB2`, glonass `#B3261E`, beidou `#2F6A3E`, qzss `#8A5A00`.
- **shadow `0x47461423`**: `#461423` at alpha 0x47 = 71/255 ≈ 28 %, a rose-tinted shadow.

**`NetworkColorsDark`**:

| key | accent | onAccent | container | onContainer |
|---|---|---|---|---|
| wifi | `#B1C5FF` | `#002C71` | `#23438F` | `#DAE2FF` |
| bt | `#CBBEFF` | `#2F1A83` | `#46339A` | `#E6DEFF` |
| cell | `#97D5A0` | `#003919` | `#155129` | `#B2F1BA` |
| gnss | `#F8BD49` | `#432C00` | `#604100` | `#FFDEA6` |
| sdr | `#80D5D4` | `#003737` | `#004F4F` | `#9CF1F0` |
| nfc | `#FFB4A5` | `#611205` | `#802A18` | `#FFDAD3` |
| wifiBt | `#FFB599` | `#5A1C00` | `#7B2E0B` | `#FFDBCE` |

The other dark colours:

- good `#97D5A0`, fair `#F8BD49`, poor `#FFB4AB`.
- gps `#B1C5FF`, galileo `#CBBEFF`, glonass `#FFB4AB`, beidou `#97D5A0`, qzss `#F8BD49`.
- **shadow `0x99000000`** (black 60 %).

**Harmonization with dynamic colour:**

```kotlin
fun harmonizedNetworkColors(primary: Color, dark: Boolean): NetworkColors {
    val base = if (dark) NetworkColorsDark else NetworkColorsLight
    fun roles(network: Network): AccentRoles {
        val harmonized = MaterialColors.harmonize(BaseAccents.getValue(network).toArgb(), primary.toArgb())
        val r = MaterialColors.getColorRoles(harmonized, !dark)   // isLightTheme = !dark
        return AccentRoles(Color(r.accent), Color(r.onAccent), Color(r.accentContainer), Color(r.onAccentContainer))
    }
    return base.copy(wifi = roles(Wifi), bt = roles(Bluetooth), cell = roles(Cellular), gnss = roles(Gnss),
                     sdr = roles(Sdr), nfc = roles(Nfc), wifiBt = roles(WifiBt))
}
```

- `MaterialColors.harmonize` (MDC) rotates the seed hue toward the wallpaper primary, by at most 15°.
- `getColorRoles` then derives the 4 roles from HCT tones: light 40/100/90/10, dark 80/20/30/90.
- `good`/`fair`/`poor`, the constellation colours and `shadow` are **not** harmonized; they keep the base table.
- With dynamic colour off, the fixed tables are used unchanged.

### 2.3 Allcast port of Color.kt

```kotlin
enum class Protocol(private val labelOf: () -> String, val icon: String) {
    GoogleCast({ "Google Cast" }, Sym.Cast), AirPlay({ "AirPlay" }, Sym.Airplay), Miracast({ "Miracast" }, Sym.ConnectedTv),
    Dlna({ "DLNA" }, Sym.OndemandVideo), Browser({ S(R.string.web_browser) }, Sym.Language);
    val label get() = labelOf()
}
@Immutable data class ProtocolColors(
    val cast: AccentRoles, val airplay: AccentRoles, val miracast: AccentRoles, val dlna: AccentRoles, val browser: AccentRoles,
    val good: Color, val fair: Color, val poor: Color, val shadow: Color,
) { operator fun get(p: Protocol) = when (p) { GoogleCast -> cast; AirPlay -> airplay; Miracast -> miracast; Dlna -> dlna; Browser -> browser } }
```

Keep `Network`'s lazy-label pattern (`labelOf: () -> String`). Labels are read each time, so a language change applies without recreating the enum.

| Allcast protocol | ART source | Light A / onA / C / onC | Dark A / onA / C / onC | Seed for harmonize |
|---|---|---|---|---|
| Google Cast (blue) | `wifi` | `#3A5BA9` / `#FFFFFF` / `#DAE2FF` / `#001946` | `#B1C5FF` / `#002C71` / `#23438F` / `#DAE2FF` | `#3A5BA9` |
| AirPlay (violet) | `bt` | `#5E4DB2` / `#FFFFFF` / `#E6DEFF` / `#1A0063` | `#CBBEFF` / `#2F1A83` / `#46339A` / `#E6DEFF` | `#5E4DB2` |
| Miracast (teal) | `sdr` | `#006A6A` / `#FFFFFF` / `#9CF1F0` / `#002020` | `#80D5D4` / `#003737` / `#004F4F` / `#9CF1F0` | `#006A6A` |
| DLNA (green) | `cell` | `#2F6A3E` / `#FFFFFF` / `#B2F1BA` / `#00210C` | `#97D5A0` / `#003919` / `#155129` / `#B2F1BA` | `#2F6A3E` |
| Web browser (amber) | `gnss` | `#7F5700` / `#FFFFFF` / `#FFDEA6` / `#281800` | `#F8BD49` / `#432C00` / `#604100` / `#FFDEA6` | `#7F5700` |

- Keep `good`/`fair`/`poor` (connection quality, "Prête" dot, etc.) and `shadow` with the same values. The Allcast spec's selected-card and dock shadows are `rgba(70,20,35,.28)` / `rgba(0,0,0,.6)`, which equal ART's `0x47461423` / `0x99000000`.
- **Drop**: `gps`, `galileo`, `glonass`, `beidou`, `qzss`, `nfc`, `wifiBt`, and their BaseAccents entries.
- Spec 01 §1.3 says "protocol accents are fixed brand colours and do not follow dynamic colour (≈, inferred)". ART does harmonize when dynamic is on. **Decision needed.** The ART-faithful choice is to harmonize only when dynamic colour is on and use the fixed tables otherwise; this keeps the mockups pixel-exact under Rose.

### 2.4 `staticColorScheme` port

Replace it with a palette switch (see §2.6).

---

## 3. `ui/theme/Type.kt`

```kotlin
private val Weights = listOf(300, 400, 500, 600, 700, 800)

@OptIn(ExperimentalTextApi::class)
private fun variableFamily(res: Int) = FontFamily(
    Weights.map { w -> Font(res, weight = FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w))) },
)
val GoogleSansFlex = variableFamily(R.font.google_sans_flex)   // display, headline and live metrics
val RobotoFlex     = variableFamily(R.font.roboto_flex)        // titles, body and labels

@OptIn(ExperimentalTextApi::class)
val SymbolsOutlined = FontFamily(Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 0f))))
@OptIn(ExperimentalTextApi::class)
val SymbolsFilled   = FontFamily(Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 1f))))
```

How the variable fonts work here:

- One TTF backs six `Font` entries, one per weight, each with a `wght` variation equal to its weight.
- A `TextStyle.fontWeight` picks the matching entry. Weights not in the list, such as 450, resolve to the nearest entry by Compose font matching, not to an interpolated value.
- Only the `wght` axis is used. The Symbols font varies only `FILL`; its other axes are frozen at subset time (`opsz` 24, `wght` 400, `GRAD` 0).

Style builders. Sizes are in sp and match the mockups' px; tracking is in px and converted to em:

```kotlin
private fun lsPx(px: Float, size: Float): TextUnit = (px / size).em

fun gs(size: Int, line: Int = size, weight: Int = 500, tracking: Float = 0f, tnum: Boolean = false) = TextStyle(
    fontFamily = GoogleSansFlex, fontSize = size.sp, lineHeight = line.sp, fontWeight = FontWeight(weight),
    letterSpacing = lsPx(tracking, size.toFloat()), fontFeatureSettings = if (tnum) "tnum" else null)

fun rf(size: Number, line: Number = size.toFloat() * 1.4f, weight: Int = 400, tracking: Float = 0f, tnum: Boolean = false) = TextStyle(
    fontFamily = RobotoFlex, fontSize = size.toFloat().sp, lineHeight = line.toFloat().sp, fontWeight = FontWeight(weight),
    letterSpacing = lsPx(tracking, size.toFloat()), fontFeatureSettings = if (tnum) "tnum" else null)
```

Differences between the two builders:

- `gs` takes `Int` sizes; its default line height is the size and its default weight is 500.
- `rf` takes `Number` sizes; its default line height is 1.4 × size and its default weight is 400.
- Example: `gs(52, 56, 500, -1.5f, tnum = true)` gives letterSpacing −1.5/52 em, which is −1.5 px at 52 sp.

`AntTypography = Typography(...)`:

| slot | style | slot | style |
|---|---|---|---|
| displayLarge | gs(57, 64, 400) | titleMedium | rf(16, 24, 600) |
| displayMedium | gs(45, 52, 400) | titleSmall | rf(14, 20, 600) |
| displaySmall | gs(36, 44, 400) | bodyLarge | rf(16, 24, 400) |
| headlineLarge | gs(32, 40, 500) | bodyMedium | rf(14, 20, 400) |
| headlineMedium | gs(28, 36, 500) | bodySmall | rf(12, 16, 400) |
| headlineSmall | gs(24, 32, 500) | labelLarge | rf(14, 20, 600) |
| titleLarge | gs(22, 28, 500) | labelMedium | rf(12, 16, 600) |
| | | labelSmall | rf(11, 16, 500) |

Most ART UI code calls `gs(...)`/`rf(...)` inline and seldom uses typography slots. Allcast can either define the spec's named tokens on top of these, for example `val BrandTitle = gs(32, 40, 500, -0.3f)`, `StateTitle = gs(26, 32)`, `Metric = gs(28, 32, tnum = true)`, `CardTitleLarge = rf(18, 24, 600)`, `Badge = rf(12, 16, 700, 0.3f)`, `Tag = rf(11, 14, 600)`, or keep calling `gs`/`rf` inline the ART way.

Font facts (inspected with fontTools):

| file | size | internal name | axes in file | OT features |
|---|---|---|---|---|
| `google_sans_flex.ttf` | 171 532 B | "Google Sans Flex 18pt" v4.005 | `wght` 1–1000 (default 400) | calt, dnom, frac, liga, lnum, locl, numr, pnum, ss01, ss02, **tnum**, zero |
| `roboto_flex.ttf` | 86 864 B | "Roboto Flex" v3.200 | `wght` 100–1000 (default 400). The other Roboto Flex axes were dropped | liga, locl, pnum, rvrn, **no `tnum`** |
| `material_symbols_rounded.ttf` | 99 216 B | "Material Symbols Rounded 24pt" v2.985 | `FILL` 0–1 only | rclt, **rlig** (the icon ligatures are *required* ligatures) |

What follows from these facts:

- `rf(..., tnum = true)` has no effect, because the Roboto Flex subset has no `tnum` feature. It is harmless: Roboto Flex digits are tabular by default (it ships `pnum`, not `tnum`). `gs(..., tnum = true)` really switches Google Sans Flex to tabular figures, so keep `tnum = true` on every GSF metric, timer or counter.
- The script asks Google Fonts for `wght@300..800`, but the files carry the full weight range.
- Ligatures live in `rlig`, so icons still form with letterSpacing ≠ 0. Optional `liga` would be switched off by tracking.

---

## 4. `ui/theme/Symbols.kt` and the icon-font pipeline

### 4.1 What Symbols.kt is

```kotlin
/**
 * Material Symbols Rounded ligatures bundled in res/font/material_symbols_rounded.ttf.
 * The font is subset to this list: run scripts/fetch_fonts.py --icons after adding one.
 */
object Sym {
    const val AccountTree = "account_tree"
    const val Add = "add"
    ...
    const val Eyeglasses = "eyeglasses"
}
```

How the names map to glyphs:

- It is **not** a codepoint table. Each constant is the icon's **ligature name**, such as `"arrow_back"` or `"chevron_right"`.
- `Symbol()` (Basics.kt) renders that string as `Text` in the Material Symbols font. The font's GSUB `rlig` lookup replaces the letter sequence with the icon glyph.
- The subset font's cmap contains only the 34 characters the names need (space, `0-9`, `_`, `a-z`) plus about 350 PUA codepoints (U+E000–U+F8C7, for example `wifi` U+E63E, `bluetooth` U+E1A7, `cast` U+E307, `connected_tv` U+E998). Code never uses the codepoints.

The list itself:

- 244 constants with 242 unique names. Two names are duplicated: `Services` and `Apps` are both `"apps"`; `Antenna` and `SettingsInputAntenna` are both `"settings_input_antenna"`.
- One digit-only name: `ThreeSixty = "360"`.
- The font holds 344 ligatures. Google adds alias names automatically, such as `clear`, `email`, `error_outline` and `drive_eta`.
- **`Sym.BlockFlipped = "block_flipped"` has no ligature in the bundled font.** Either the font was not regenerated after it was added, or the name is not valid. It is unused in code. A missing ligature renders as the raw lowercase letters in the symbol font, ellipsized.

### 4.2 How names are rendered and announced (Basics.kt)

```kotlin
@Composable
fun Symbol(name: String, modifier: Modifier = Modifier, size: Dp = 24.dp, filled: Boolean = false,
           tint: Color = LocalContentColor.current, description: String? = symbolLabel(name)) {
    val sp = with(LocalDensity.current) { size.toSp() }   // dp→sp so the icon ignores the user's font scale
    Text(text = name,
         modifier = modifier.clearAndSetSemantics { if (description != null) contentDescription = description },
         style = TextStyle(fontFamily = if (filled) SymbolsFilled else SymbolsOutlined, fontSize = sp, lineHeight = sp,
                           color = tint, textAlign = TextAlign.Center),
         maxLines = 1, overflow = TextOverflow.Ellipsis, softWrap = false)
}
```

- `size` is converted with `toSp()`, so the glyph is exactly `size` dp at any font scale. Material Symbols glyphs are 1 em wide and the line height equals the size, so the box is size × size.
- `filled` switches between two `FontFamily`s on the same file (FILL 0 or 1). There is no fill animation.
- `clearAndSetSemantics` stops TalkBack from reading the ligature names. `symbolLabel(name)` maps action icons to strings; every other icon is silent.

| Sym | string key | EN text |
|---|---|---|
| ArrowBack | a11y_back | Back |
| Close, Cancel | a11y_close | Close |
| Refresh, RestartAlt | a11y_refresh | Refresh |
| IosShare, Share | a11y_share | Share |
| Settings | a11y_settings | Settings |
| Search | a11y_search | Search |
| Add | a11y_add | Add |
| Remove | a11y_remove | Remove |
| ChevronLeft | a11y_previous | Previous |
| ChevronRight | a11y_next | Next |
| Delete | a11y_delete | Delete |
| Download | a11y_download | Download |
| MoreVert | a11y_more | More options |
| Headphones | a11y_listen | Listen |
| GpsFixed | a11y_center | Centre here |
| Help | a11y_help | Help |
| Fullscreen | a11y_fullscreen | Full screen |
| FullscreenExit | a11y_fullscreen_exit | Exit full screen |
| ContentCopy | a11y_copy | Copy |
| Edit | a11y_edit | Edit |
| Tune, FilterAlt | a11y_filters | Filters |
| MyLocation | a11y_my_location | My location |
| History | a11y_history | History |

`a11y_clear` "Clear" also exists in strings.xml but is not mapped. The French strings are in `values-fr`, for example a11y_back "Retour", a11y_close "Fermer" and advice_dismiss "Masquer ce conseil". For Allcast, drop Headphones/Listen, GpsFixed/Centre and MyLocation. Add Backspace → "Effacer"/"Delete"; the spec also uses Close → "Annuler" on Connexion, so pass `description` explicitly there.

`S()` is `util/Strings.kt`'s `Res.string(id)`. It reads a global `Res.context` set by the Application, and falls back to parsing `values-fr/*.xml` in plain JVM tests (system property `ant.strings`). Either port `Res`/`S` too, or switch the components to `stringResource`; `symbolLabel` is called as a default parameter, so it is in composition either way.

### 4.3 `scripts/fetch_fonts.py` (complete behaviour)

- It requires `pip install fonttools brotli` and network access to `fonts.googleapis.com` and `fonts.gstatic.com`.
- `UA` is a desktop Chrome 130 user agent, so the css2 API answers with woff2 variable fonts. `save_as_ttf` loads the font, sets `font.flavor = None` to decompress the woff2 (this is why brotli is needed), saves it to `app/src/main/res/font/<name>`, and prints the size and axes.
- `css_font_url(query)` fetches `https://fonts.googleapis.com/css2?<query>`, regex-extracts `url(https://…)`, and exits unless there is exactly one URL.
- Text fonts: `text_font(family, axes, name)` queries `family=<family>:<axes>&text=<urlencoded CHARSET>`. Google returns a font subset to exactly those characters. The calls are:
  - `text_font("Roboto+Flex", "wght@300..800", "roboto_flex.ttf")`
  - `text_font("Google+Sans+Flex", "wght@300..800", "google_sans_flex.ttf")`
- `CHARSET`:
  - U+0020–007E (ASCII).
  - U+00A0–017F (Latin-1 Supplement and Latin Extended-A).
  - U+2009 thin space, U+200A hair space, U+202F narrow NBSP, U+2010, U+2011, U+2013, U+2014, U+2018, U+2019, U+201C, U+201D, U+201E, U+2022, U+2026, U+2030, U+2039, U+203A.
  - ← ↑ → ↓ ↔ ↕ ⇄ − ± × ≈ ≠ ≤ ≥ ∞ Ω € ™ ★ (U+2190–2195, U+21C4, U+2212, U+00B1, U+00D7, U+2248, U+2260, U+2264, U+2265, U+221E, U+2126, U+20AC, U+2122, U+2605).
  - Roboto Flex upstream has no U+202F, so it is missing from that file. GSF has it.
- Icon font:
  ```python
  names = sorted(set(re.findall(r'=\s*"([a-z0-9_]+)"', SYMBOLS.read_text())))
  query = ("family=Material+Symbols+Rounded:opsz,wght,FILL,GRAD@24,400,0..1,0"
           f"&icon_names={','.join(names)}")
  save_as_ttf(fetch(css_font_url(query)), "material_symbols_rounded.ttf")
  ```
  - Every `= "lowercase_name"` literal in Symbols.kt is collected. Keep that file to `const val X = "name"` lines only, or other string literals would be requested too.
  - Names are **sorted and deduplicated**; the css2 `icon_names` parameter needs them in alphabetical order.
  - The axes are pinned: opsz 24, wght 400, GRAD 0. Only FILL 0..1 stays variable.
  - An unknown name makes Google return an error or no URL, and the script stops with "Expected exactly one font file…".
- CLI: `python3 scripts/fetch_fonts.py` fetches all three fonts; `python3 scripts/fetch_fonts.py --icons` fetches the icon font only.
- Paths are hard-coded: `ROOT = script/..`, `FONT_DIR = ROOT/app/src/main/res/font`, `SYMBOLS = ROOT/app/src/main/java/com/allnetworktools/ui/theme/Symbols.kt`. **For Allcast, change `SYMBOLS`** to the Allcast package path.

### 4.4 Port notes for fonts

- Copy the two text TTFs as they are, or re-run the script. If Allcast ships languages beyond Latin-1 and Latin Extended-A, Android falls back per glyph to the system font, giving mixed typefaces. Examples: Romanian ș/ț (U+0218–021B), Vietnamese (U+1EA0–1EF9), Cyrillic. Extend `CHARSET` (for example `range(0x180, 0x250)` and `range(0x1E00, 0x1F00)`) or accept the fallback. ART ships ar/hi/ja/ko/ru/th/uk/zh/vi translations and accepts the fallback.
- The Allcast spec says the strings use U+00A0, U+2019, U+2013, U+00B7 and U+2026. All are in CHARSET and present in both files. U+202F is not used.
- The mockup's bundled GSF (`design/maquette/assets/fc002b7f…ttf`, "Google Sans Flex 18pt", wght 1–1000) is the same family as ART's file.

### 4.5 Allcast `Sym` list (icons used by the spec and the ported components)

Names taken from Allcast spec 01 §7, 02 §9 and 03 §7, plus what the copied components need:

```
add airplay arrow_back aspect_ratio backspace cancel cast cast_connected check check_circle chevron_left
chevron_right close connected_tv content_copy edit forward_10 fullscreen fullscreen_exit grid_view hd help
hide_image history image keyboard_arrow_down keyboard_arrow_up language lightbulb link_off more_vert movie
music_note notifications_off ondemand_video open_in_new pause photo_library play_arrow power_settings_new
radio_button_unchecked refresh replay_10 router screen_share search settings share shield_lock skip_next
skip_previous speed star stop timer tv volume_down volume_up warning wifi wifi_find wifi_off
```

- `chevron_left`, `fullscreen`, `fullscreen_exit` and `content_copy` are used by Basics/Fullscreen.
- `cast_connected`, `play_arrow`, `warning` and `wifi` are likely needed by notifications, advice and state panels.
- The spec leaves `lightbulb` vs `lightbulb_2` open.
- After writing `Symbols.kt`, run `python3 scripts/fetch_fonts.py --icons`.
- To check the result, list the GSUB ligatures with fontTools and confirm each Sym value is present. The `BlockFlipped` case shows the script does not verify this itself; add the check to the script for Allcast.

---

## 5. `ui/theme/Theme.kt`

### 5.1 Motion tokens

```kotlin
object Motion {
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)              // = CSS cubic-bezier(.2,0,0,1) of the mockups
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)
    /** The workhorse spring of the mockups: spring(0.8, 380). */
    fun <T> standard(): SpringSpec<T> = spring(dampingRatio = 0.8f, stiffness = 380f)
    /** Slight overshoot, used for entrances (dock, recommended card). */
    fun <T> bouncy(): SpringSpec<T> = spring(dampingRatio = 0.6f, stiffness = 500f)
    fun <T> emphasized(ms: Int, delay: Int = 0): FiniteAnimationSpec<T> = tween(ms, delay, Emphasized)
}
```

Other specs used in the code (inline literals; centralise them in Allcast):

| use | spec |
|---|---|
| Accent colour change (`ProvideAccent`) | `tween(350, easing = Emphasized)` |
| Whole colour scheme change (`animated()`) | `tween(400, easing = Emphasized)` |
| Segmented pill slide | `spring(0.78f, 520f)` |
| Segmented label colour | `tween(250, Emphasized)` |
| Filter chip background | `tween(200, Emphasized)` |
| `pop` | `spring(0.55f, 420f)` |
| `rise` | Y: `standard()`, alpha: `tween(300, Emphasized)` |
| `fadeUp` | `tween(400, delayMs, Emphasized)` |
| Dock in | `spring(0.6f, 500f)`, which equals `bouncy()`; `bouncy()` itself is never called |
| Dock out | `tween(350, EmphasizedAccelerate)` |
| Page close | `tween(380, EmphasizedAccelerate)` |
| `RollingText` | `tween(320, Emphasized)` slides, fadeIn `tween(220)`, fadeOut `tween(160)` |
| `fresh` mark | `tween(700, Emphasized)` |
| Chart morph | `tween(1000, LinearEasing)` |
| LevelBar, QualityRing, SignalGauge | `standard()` |

`MaterialExpressiveTheme(motionScheme = MotionScheme.expressive())` drives the M3 components' own motion.

### 5.2 Shapes

```kotlin
val AntShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp), small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(20.dp), largeIncreased = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp), extraLargeIncreased = RoundedCornerShape(32.dp))
```

`largeIncreased` and `extraLargeIncreased` are expressive-only slots. Expressive `MaterialShapes` (Cookie, Clover) are used from `components/StatePanel.kt` (§6.3).

### 5.3 Haptics

```kotlin
class Haptics(private val view: View, private val enabled: Boolean) {
    private fun perform(constant: Int) { if (enabled) view.performHapticFeedback(constant) }
    fun tick() = perform(HapticFeedbackConstants.CLOCK_TICK)
    fun segment() = perform(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK)
    fun confirm() = perform(HapticFeedbackConstants.CONFIRM)
    fun longPress() = perform(HapticFeedbackConstants.LONG_PRESS)
    fun threshold() = perform(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.CLOCK_TICK)
}
```

- It is created in `AntTheme` with `remember(view, settings.haptics) { Haptics(LocalView.current, settings.haptics) }`. It goes through `View.performHapticFeedback`, so the system touch-feedback setting is respected too.
- How ART uses it:
  - `segment()` on segmented controls, pause/resume, stop and switching to another network.
  - `tick()` on filter chips and on selecting a network card.
  - `confirm()` on primary actions such as opening a network's dashboard, about 29 call sites.
  - `longPress()` on destructive or error moments: "forget this device" and a GATT error.
  - `threshold()` once: predictive back passing 30 % progress (`PredictiveBackHandler` in `AntApp`).
- `CONFIRM` needs API 30. If Allcast's minSdk is below 30, guard it.
- Allcast mapping:
  - `confirm()` on "Dupliquer l'écran", a successful connection and Stop.
  - `segment()` on the floating toolbar tabs (Écran/Médias) and segmented rows.
  - `tick()` on chips and PIN keypad keys.
  - `threshold()` on predictive back (as ART) and on volume slider detents.

### 5.4 CompositionLocals and the theme composable

```kotlin
val LocalNetworkColors = staticCompositionLocalOf { NetworkColorsLight }
val LocalHaptics = staticCompositionLocalOf<Haptics> { error("Haptics not provided") }
val LocalAppSettings = staticCompositionLocalOf { AppSettings() }
/** Accent roles of the network currently in focus (the prototype's --acc variables). */
val LocalAccent = staticCompositionLocalOf { NetworkColorsLight.wifi }

object AntTheme {
    val net: NetworkColors @Composable get() = LocalNetworkColors.current
    val accent: AccentRoles @Composable get() = LocalAccent.current
    val haptics: Haptics @Composable get() = LocalHaptics.current
    val settings: AppSettings @Composable get() = LocalAppSettings.current
}

@Composable fun isDarkTheme(settings: AppSettings): Boolean = when (settings.theme) {
    ThemeMode.System -> isSystemInDarkTheme(); ThemeMode.Light -> false; ThemeMode.Dark -> true }

@Composable
fun AntTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val dark = isDarkTheme(settings)
    val context = LocalContext.current
    val scheme = when {
        !settings.dynamicColor -> staticColorScheme(dark)
        dark -> dynamicDarkColorScheme(context)
        else -> dynamicLightColorScheme(context)
    }
    val netColors = remember(scheme.primary, dark, settings.dynamicColor) {
        if (settings.dynamicColor) harmonizedNetworkColors(scheme.primary, dark)
        else if (dark) NetworkColorsDark else NetworkColorsLight
    }
    val view = LocalView.current
    val haptics = remember(view, settings.haptics) { Haptics(view, settings.haptics) }
    MaterialExpressiveTheme(colorScheme = scheme.animated(), typography = AntTypography, shapes = AntShapes,
                            motionScheme = MotionScheme.expressive()) {
        // Text without an explicit color falls back to LocalContentColor, which is black by default.
        CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onSurface,
            LocalNetworkColors provides netColors, LocalHaptics provides haptics, LocalAppSettings provides settings,
            LocalAccent provides netColors.wifi, content = content)
    }
}
```

- `AppSettings` (data/SettingsRepository.kt) holds `theme: ThemeMode = System`, `dynamicColor: Boolean = true` (not persisted), `haptics: Boolean = true`, plus radio-specific fields (units, signal display, refresh, keepAwake, soundCues, onboardingDone, askedPermissions). `enum class ThemeMode { System, Light, Dark }`.
- `ColorScheme.animated()` is private. It wraps 17 roles in `animateColorAsState(tween(400, Emphasized))`: primary, onPrimary, primaryContainer, onPrimaryContainer, background, onBackground, surface, onSurface, onSurfaceVariant, surfaceContainerLow, surfaceContainer, surfaceContainerHigh, surfaceContainerHighest, outline, outlineVariant, inverseSurface, inverseOnSurface. Secondary, tertiary, error, surfaceVariant, surfaceContainerLowest, inversePrimary and surfaceTint **jump** on a theme switch. Extend the list in Allcast if those roles are used.
- `netColors` is keyed on the un-animated `scheme.primary`, so protocol accents jump at once. Inside `ProvideAccent`, the current accent cross-fades over 350 ms.

### 5.5 `ProvideAccent`

```kotlin
@Composable
fun ProvideAccent(network: Network, content: @Composable () -> Unit) {
    val roles = LocalNetworkColors.current[network]
    val accent by animateColorAsState(roles.accent, tween(350, easing = Motion.Emphasized), label = "acc")
    val onAccent by animateColorAsState(roles.onAccent, tween(350, easing = Motion.Emphasized), label = "onAcc")
    val container by animateColorAsState(roles.container, tween(350, easing = Motion.Emphasized), label = "accC")
    val onContainer by animateColorAsState(roles.onContainer, tween(350, easing = Motion.Emphasized), label = "onAccC")
    CompositionLocalProvider(LocalAccent provides AccentRoles(accent, onAccent, container, onContainer), content = content)
}
```

- ART calls it around the opened network page (`AntApp`) and the dock (`DockLayer`). In tests it is wrapped around a screen.
- `LocalAccent` is a `staticCompositionLocalOf`. During the 350 ms cross-fade, the whole subtree recomposes on every frame. In Allcast, consider `compositionLocalOf`, or providing `State<Color>`, if device screens are heavy.
- **Allcast port**:
  - `ProvideAccent(protocol: Protocol)` for device, connection, session and player screens, using the selected device's protocol.
  - The **root default** should not be the Cast blue. On Home, the spec colours section headers and the live dot with **primary** (`#8C4A5A`). Provide `AccentRoles(cs.primary, cs.onPrimary, cs.primaryContainer, cs.onPrimaryContainer)` at the root, and let `SectionTitle` and others default to it.
- `constellationColor(Constellation)` maps GNSS constellations to colours. **Drop it.**

### 5.6 Allcast palette selection (recommended)

```kotlin
enum class Palette { Dynamic, Rose, Neutral }        // settings; default Dynamic (ART behaviour) or Rose (mockups)
val scheme = when {
    palette == Palette.Dynamic && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
    palette == Palette.Neutral -> if (dark) NeutralDark else NeutralLight
    else -> if (dark) RoseDark else RoseLight            // Rose = fallback when dynamic is unavailable/off
}
val protocolColors = if (palette == Palette.Dynamic) harmonizedProtocolColors(scheme.primary, dark) else fixed(dark)
```

- Persist `palette`. ART does not persist `dynamicColor`.
- Fix the `surfaceTint` caveat from §2.1.
- Screenshot tests are easier with Rose, because a dynamic scheme under Robolectric is not the wallpaper scheme.

---

## 6. `ui/components`

All sizes below are dp, and text is `gs`/`rf` (family, size, line, weight). "accent" means `AntTheme.accent.*`; `cs` means the colour scheme.

### 6.1 `Basics.kt`

**`fun symbolLabel(name: String): String?`** and **`@Composable fun Symbol(...)`**: see §4.2.

**`fun groupShape(index: Int, count: Int, outer: Dp = 24.dp, inner: Dp = 8.dp): Shape`** gives grouped-list corners:

- one item → `RoundedCornerShape(outer)`;
- first → `(outer, outer, inner, inner)`;
- last → `(inner, inner, outer, outer)`;
- otherwise `RoundedCornerShape(inner)`.

ART calls it 33 times. Use it for Allcast device lists and settings groups.

**`val LocalCardEntrance = staticCompositionLocalOf { false }`**. When it is true (provided by `PageColumn`), every `SectionCard` applies `Modifier.fadeUp()` as it enters composition.

**`SectionCard`**

```kotlin
@Composable fun SectionCard(modifier: Modifier = Modifier, shape: Shape = RoundedCornerShape(24.dp),
    color: Color = cs.surfaceContainerLow, padding: PaddingValues = PaddingValues(16.dp),
    onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit)
```

- Modifier chain: `[fadeUp if LocalCardEntrance] → fillMaxWidth → clip(shape) → background(color) → [clickable] → padding`.
- The card is flat: no border, no shadow. ART calls it 378 times; it is the base of almost every card.
- Allcast: hero cards use r32 + protocol container (`HeroCard` in spec 02), option cards r28, tip and steps cards r24.

**`SectionTitle(text: String, color: Color = AntTheme.accent.accent, modifier: Modifier = Modifier)`**

- Style: rf(14, 20, 600), padding start 4, top 8.
- It matches spec `sectionHeader`; on Home the colour must be primary.
- The parameter order is non-standard (`color` before `modifier`).

**`CardHeader(title: String, trailing: @Composable RowScope.() -> Unit = {})`**: a full-width row; the title is rf(16, 22, 600) with weight 1, then the trailing slot.

**`MetricTile(label: String, value: String, unit: String = "", icon: String? = null, modifier: Modifier = Modifier)`**

- Container: clip r20, `surfaceContainerLow`, padding h16 v14.
- Row 1: icon 16 in `onSurfaceVariant` (optional) and label rf(12, 16) in `onSurfaceVariant`, gap 6.
- Row 2 (padding top 6, bottom-aligned, gap 4): value **gs(28, 32, 500, tnum)** with maxLines 1 and ellipsis, then unit rf(12, 16) in `onSurfaceVariant` with bottom padding 3.
- **Exact match** for Allcast Session "Infos techniques" metrics: icons aspect_ratio, movie, speed and timer at 16, and spec `metric` GSF 28/32 tnum.

**`ValueTile(label: String, value: String, modifier: Modifier = Modifier)`**: r20, `surfaceContainerLow`, padding h16 v12; label rf(12, 16) in `onSurfaceVariant`, value gs(20, 28, 500, tnum).

**`fun <T> TileGrid(items: List<T>, gap: Dp = 8.dp, tile: @Composable (T, Modifier) -> Unit)`**

- Two tiles per row, using `items.chunked(2)`.
- Each row is `Row(Modifier.height(IntrinsicSize.Min))`, and each tile gets `Modifier.weight(1f).fillMaxHeight()` so both tiles in a row share a height.
- An odd last item gets a `Spacer(weight 1)`.

**`InfoRow(label: String, value: String, onCopy: (() -> Unit)? = null)`**

- A 1-dp `HorizontalDivider` in `outlineVariant` sits **above** each row.
- Row: min height 48, clickable if `onCopy`, gap 12.
- Label rf(14, 20) in `onSurfaceVariant`; Spacer(weight 1); value rf(14, 20, 500, tnum), end-aligned, vertical padding 8; optional `content_copy` icon 16 in `onSurfaceVariant`.
- Allcast: "Session · infos" (IP, codec, resolution) and device details.

**`InfoList(title: String, titleColor: Color = AntTheme.accent.accent, trailing: @Composable RowScope.() -> Unit = {}, rows: @Composable ColumnScope.() -> Unit)`**

- `SectionCard(padding = PaddingValues(start = 16, end = 16, top = 6, bottom = 6))`.
- Header row: min height 36, padding top 6 and bottom 4; title rf(14, 20, 600) in `titleColor`, then trailing.
- Then the rows, usually `InfoRow`s.

**`StatusChip(text: String, dot: Color, modifier: Modifier = Modifier, blink: Boolean = false)`**

- Height 28, r14, background `cs.surface`, padding h10, gap 6.
- Dot 8: `BlinkDot(dot, 8.dp)` if `blink`, otherwise a static circle.
- Text rf(12, 16, 500) in `onSurface`, one line with ellipsis.
- **Exact match** for spec 02 `StatusChip`: "Prête" with a good-colour dot, and "En direct · mm:ss" with an error dot. The spec blink period is **1.2 s**, but `BlinkDot` defaults to 1600 ms and `StatusChip` does not expose it. Add `blinkPeriodMs: Int = 1600`.

**`TechChip(text: String, bg: Color, fg: Color, modifier: Modifier = Modifier)`**: height 28, r14, background `bg`, padding h10; text **rf(12, 16, 700, tracking 0.3)** in `fg`. For the Allcast "Recommandé" badge (h28, padding 0×10, r14, accent background, on-accent text, star 16 FILL 1, gap 4, RF 12/16 700 +0.3), add an optional `icon` parameter (16, filled) with gap 4.

**`OutlineChip(text: String, modifier: Modifier = Modifier)`**: height 28, r8, 1-dp border in `outlineVariant`, padding h10, text rf(12, 16, 500).

**`IconChip(icon: String, text: String, iconTint: Color)`**

- Height 32, r10, background `cs.surface`, padding h12, gap 6.
- Icon 18 **filled** in `iconTint`; text rf(13, 18, 500) in `onSurface`.
- **Exact match** for spec 02 `InfoChip` (hd, screen_share and volume_up chips, icon tinted with the accent). It has no modifier parameter; add one.

**`SegmentedRow`**

```kotlin
@Composable fun <T> SegmentedRow(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit,
    modifier: Modifier = Modifier, selectedColor: Color = AntTheme.accent.accent, onSelectedColor: Color = AntTheme.accent.onAccent,
    height: Dp = 40.dp, icons: Map<T, String> = emptyMap(), container: Color = cs.surfaceContainerHigh)
```

- Outer: `BoxWithConstraints`, clip `RoundedCornerShape(height/2 + 4.dp)`, background `container`, padding 4.
- Options split the width equally, with a 4-dp gap: `w = (maxWidth - gap*(n-1))/n`.
- The selection is **one pill** that slides: `animateDpAsState((w+gap)*idx, spring(0.78f, 520f))`, width `w`, height `height`, `RoundedCornerShape(height/2 - 4.dp)`, filled with `selectedColor`. The inner radius is deliberately smaller than the outer one so the corners look concentric.
- Each option: weight 1, height `height`, clip with the same radius, `clickable { if (!active) { haptics.segment(); onSelect(value) } }`, padding h6, centred.
  - Optional icon 18 (padding end 4), filled when active.
  - Label rf(13 if height < 40 else 14, 18, 600), one line.
  - The content colour animates between `onSelectedColor` and `onSurfaceVariant` with `tween(250, Emphasized)`.
- Allcast: the Médias tabs (Photos/Vidéos/Musique, 18-dp icons) and quality and aspect choices.

**`AntFilterChip`**

```kotlin
@Composable fun AntFilterChip(text: String, selected: Boolean, onClick: () -> Unit,
    color: Color = AntTheme.accent.container, onColor: Color = AntTheme.accent.onContainer,
    leadingDot: Color? = null, trailing: String? = null)
```

- Height 32, r8.
- Background animates to `color` when selected and to transparent otherwise, with `tween(200, Emphasized)`.
- Border 1 in `outlineVariant` when unselected, transparent when selected.
- `clickable { haptics.tick(); onClick() }`.
- Padding start 8 if selected or there is a dot, else 14; padding end 14; gap 4.
- Leading content: a `check` icon 18 in `onColor` when selected and there is no dot; or a dot 8 (padding h2) in `leadingDot` when selected and `outline` otherwise.
- Text rf(13, 18, 600) in `onColor` or `onSurfaceVariant`. The optional trailing count is rf(12, 16, 700, tnum).
- It has no modifier parameter. **Matches** the spec filter chips: check 18, 1-dp outlineVariant border, RF 13/18 600. Rename to `FilterPill` or `AcFilterChip`.

**`PillButton`**

```kotlin
@Composable fun PillButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, icon: String? = null,
    bg: Color = AntTheme.accent.accent, fg: Color = AntTheme.accent.onAccent, height: Dp = 56.dp,
    outlined: Boolean = false, enabled: Boolean = true)
```

- Shape `RoundedCornerShape(height/2)`.
- Filled: background `bg`. Disabled: background `onSurface` at 12 %. Outlined: 1-dp border in `cs.outline` and a transparent background.
- Padding h28 if height ≥ 56, otherwise h20. Gap 8, content centred.
- Content colour: disabled → `onSurface` 38 %; outlined → `bg` (the accent); otherwise `fg`.
- Icon **20**, filled unless outlined. Text rf(16 if height ≥ 56 else 14, 20, 600).
- Spec differences:
  - `AccentButton` Large uses icon 22. Make icon size a parameter.
  - `AccentOutlinedButton` at 48 uses padding h18 and RF 15/20.
  - Content colour on transparent buttons follows the spec rule (outline glyph); filled glyphs go on accent backgrounds, which matches `filled = !outlined`.

**`TextAction(text: String, onClick: () -> Unit, color: Color = AntTheme.accent.accent, trailingIcon: String? = Sym.ChevronRight)`**: height 40, r20, clickable, padding h10; text rf(13, 18, 600) and icon 18 in `color`. Spec `AccentTextButton` is h44, r22, padding h12, gap 2, so adjust.

**`IconCircleButton`**

```kotlin
@Composable fun IconCircleButton(icon: String, onClick: () -> Unit, modifier: Modifier = Modifier, bg: Color = Color.Transparent,
    tint: Color = LocalContentColor.current, size: Dp = 48.dp, filled: Boolean = false, label: String? = symbolLabel(icon))
```

- `Box(size).clip(CircleShape).background(bg).clickable(role = Role.Button)`.
- The icon is **always 24** whatever `size`. AdviceCard's close button needs 22, so add `iconSize`.
- Allcast's header buttons (search, settings) are 48 circles with `surfaceContainerHigh` background and `onSurfaceVariant` tint: `IconCircleButton(Sym.Search, …, bg = cs.surfaceContainerHigh, tint = cs.onSurfaceVariant)`.

**`LeadingIcon(icon: String, bg: Color, fg: Color, size: Dp = 44.dp, shape: Shape = RoundedCornerShape(16.dp), iconSize: Dp = 24.dp)`**: a rounded square with the icon filled. Allcast: device row leading tiles such as the search result `tv`/`ondemand_video` tiles.

**`LevelBar(fraction: Float, color: Color, modifier: Modifier = Modifier, height: Dp = 8.dp, track: Color = cs.surfaceContainerHighest)`**: `fillMaxWidth`; the track is r = h/2 and the fill is `fillMaxWidth(f)`. `f` is animated with `Motion.standard()` and clamped to 0..1. Allcast: volume and buffer bars, or signal quality.

**`Legend(items: List<Pair<String, Color>>)`**: row gap 12; each item is a dot 8 plus rf(13, 18) in `onSurfaceVariant`, gap 4.

**`Hairline(modifier: Modifier = Modifier)`**: `HorizontalDivider(thickness 1, outlineVariant)`.

### 6.2 `Motion.kt` (animation primitives; copy all)

```kotlin
@Composable fun rememberSpin(periodMs: Int, reverse: Boolean = false): State<Float>
// rememberInfiniteTransition; animateFloat(0f, ±360f, infiniteRepeatable(tween(periodMs, easing = LinearEasing)))
fun Modifier.spinning(angle: State<Float>) = graphicsLayer { rotationZ = angle.value }   // reads State in the layer: no recomposition
```

**`PulseRing(color: Color, size: Dp, periodMs: Int = 1600, filled: Boolean = false, modifier: Modifier = Modifier)`**

```kotlin
val p by t.animateFloat(0f, 1f, infiniteRepeatable(tween(periodMs, easing = Motion.Emphasized)), label = "pulse")
Box(modifier.size(size)
    .graphicsLayer { val s = 0.6f + 1.6f * p; scaleX = s; scaleY = s; alpha = 0.7f * (1f - p) }
    .clip(CircleShape)
    .then(if (filled) Modifier.background(color) else Modifier.border(2.dp, color, CircleShape)))
```

- Scale goes 0.6 → 2.2 and alpha 0.7 → 0, the same as the mockups' CSS `pulse` keyframe. The 2-dp border scales with the layer, as a CSS transform would.
- Place it in a `Box` behind or around the badge (`contentAlignment = Center`). Allcast spec periods: device badges 2400 ms, live status dot 1800 ms.
- Spec 02's `PulseRings(count = 3, baseSize = 160, period = 2.4 s, stagger = 0.8 s)` needs a **phase offset**. Add `delayMs: Int = 0` and use `infiniteRepeatable(tween(...), initialStartOffset = StartOffset(delayMs))`, then stack 3 rings with 0, 800 and 1600 ms.

**`BlinkDot(color: Color, size: Dp, periodMs: Int = 1600)`**

```kotlin
val a by t.animateFloat(1f, 0.25f, infiniteRepeatable(tween(periodMs / 2, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "blink")
Box(Modifier.size(size).graphicsLayer { alpha = a }.clip(CircleShape).background(color))
```

It matches CSS `blink` (1 → .25 → 1). It has no modifier parameter. For the spec's 1.2 s live chip, pass `periodMs = 1200`.

**`Modifier.rise(index: Int = 0, stepMs: Int = 45, distance: Dp = 18.dp): Modifier`** (`@Composable` modifier extension)

```kotlin
val y = remember { Animatable(1f) }; val a = remember { Animatable(0f) }
LaunchedEffect(Unit) {
    delay((index.coerceIn(0, MAX_STAGGER) * stepMs).toLong())        // MAX_STAGGER = 8
    launch { y.animateTo(0f, Motion.standard()) }
    a.animateTo(1f, tween(300, easing = Motion.Emphasized))
}
return graphicsLayer { translationY = y.value * distance.toPx(); alpha = a.value }
```

- Only the first 9 rows are staggered (index 0..8). The comment explains why: "row 40 of a scan used to stay blank for two seconds".
- Allcast: discovered-device list rows and media grid items.

**`Modifier.pop(delayMs: Int = 0, key: Any? = Unit): Modifier`**: `Animatable(0f)` remembered by `key`, animated to 1 with `spring(0.55f, 420f)` after `delayMs`. The layer applies scale `0.4 + 0.6v`, `rotationZ = -40f * (1 - v)` and alpha `v.coerceIn(0, 1)`. Changing `key` replays it. ART uses it for the onboarding shapes (`pop(i * 90)`), the success check badge and permission ticks (`pop(key = true)`).

**`Modifier.fadeUp(delayMs: Int = 0): Modifier`**: `tween(400, delayMs, Motion.Emphasized)`; `translationY = (1 - p) * 12.dp`, alpha `p`. ART uses it for page content and state panels, and for SectionCards through `LocalCardEntrance`.

These modifiers are `@Composable` extension functions, not `Modifier.Node`. They can only be called in composition, and their state is keyed to the call site, so do not call them conditionally in a way that changes their order.

### 6.3 `StatePanel.kt` (expressive shapes, ShapeBadge, full-page states)

```kotlin
@Composable fun cookieShape(): Shape = MaterialShapes.Cookie9Sided.toShape()
@Composable fun cloverShape(): Shape = MaterialShapes.Clover4Leaf.toShape()
```

- `MaterialShapes.*` are M3 Expressive `RoundedPolygon`s. `RoundedPolygon.toShape(startAngle: Int = 0)` is `@Composable` in this M3 version (it remembers), hence the `@Composable` wrappers.
- The onboarding also uses `MaterialShapes.Cookie12Sided` and `MaterialShapes.Cookie7Sided`.
- Allcast mapping (spec 01 §1.5):

| Allcast | shape |
|---|---|
| Google Cast | Cookie9 |
| AirPlay | Clover4 |
| DLNA | Cookie12 |
| Miracast | Cookie7 |
| Browser | Orbit (custom, see §6.10) |
| Chromecast tile | rounded square with PulseRing |

- The spec gives exact sinusoidal cookies, `r(θ) = mid + amp·cos(N(θ+90°))`: C9 0.912/0.087, C12 0.926/0.074, C7 0.881/0.118. It says MaterialShapes are "close, not identical". The spec also says its clover is M3 `Clover4Leaf` rotated 45° (≈). Check `MaterialShapes.Clover4Leaf`'s orientation visually; `toShape(startAngle = 45)` rotates it if needed.
- To match the mockups exactly, add `fun cookieShape(n: Int, mid: Float, amp: Float): Shape` (a `GenericShape` over 270 samples). ART's own launcher biscuit is such a sinusoid (§7.3).

**`ShapeBadge`**: an icon centred on an expressive shape; only the shape rotates.

```kotlin
@Composable fun ShapeBadge(icon: String, shape: Shape, size: Dp, color: Color, iconColor: Color, iconSize: Dp,
    modifier: Modifier = Modifier, spinMs: Int = 0, reverse: Boolean = false, filled: Boolean = true) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        val shapeMod = if (spinMs > 0) Modifier.spinning(rememberSpin(spinMs, reverse)) else Modifier
        Box(Modifier.matchParentSize().then(shapeMod).clip(shape).background(color))   // rotation BEFORE clip → shape turns
        Symbol(icon, size = iconSize, filled = filled, tint = iconColor)                 // sibling → glyph stays upright
    }
}
```

The ART call sites give the size, icon size and spin conventions:

| use | call |
|---|---|
| Network card | `ShapeBadge(icon, cookieShape(), 56.dp, roles.accent, roles.onAccent, 28.dp, spinMs = 30_000)` |
| Cellular clover | `cloverShape(), 56, 28, spinMs = 40_000, reverse = true` |
| Featured tool | `72.dp`, icon `34.dp`, `spinMs = 30_000` |
| Neutral empty state | `cookieShape(), 120.dp, cs.surfaceContainerHighest, cs.onSurfaceVariant, 52.dp, spinMs = 40_000` |
| Inline empty | `56.dp`, icon `26.dp`, static |
| Onboarding success | `ShapeBadge(Sym.Check, cookieShape(), 160.dp, cs.primary, cs.onPrimary, 72.dp, Modifier.pop(), spinMs = 30_000)` |
| Onboarding welcome | `ShapeBadge(nets[i].icon, shapes[i].toShape(), 137.dp, roles.accent, roles.onAccent, 52.dp, Modifier.pop(i * 90), spinMs = 24_000 + i * 6_000, reverse = i % 2 == 1)` with shapes Cookie9, Clover4Leaf, Cookie12, Cookie7 |

Allcast spec spins and sizes:

| Allcast shape | spin | glyph size |
|---|---|---|
| Cast Cookie9 | 30 s, clockwise | 28 in 56 |
| AirPlay Clover | 40 s, reverse | 28 in 56 |
| DLNA Cookie12 | 36 s | 28 in 56 |
| Miracast Cookie7 | 24 s, reverse | 28 in 56 |
| Empty-state Cookie9 | 40 s (120 dp) | 52 |
| Connexion Cookie9 | 12 s (160 dp) | |
| Connexion perdue | 40 s (120 dp) | |
| Lecteur Cookie9 | static (88 dp) | |

Glyph sizes are also 32 in a 72 shape. Glyph colour is on-accent, which is the *dark* on-accent in dark mode, for example `#002C71` on `#B1C5FF`.

**`data class PanelAction(val label: String, val icon: String? = null, val onClick: () -> Unit)`**

**`StatePanel(icon: String, title: String, message: String, primary: PanelAction?, secondary: PanelAction? = null, modifier: Modifier = Modifier)`**

- `Column(fillMaxWidth, heightIn(min = 600), padding h16, fadeUp())`, centred both ways.
- Badge: `ShapeBadge(icon, cookieShape(), 120, surfaceContainerHighest, onSurfaceVariant, 52, spinMs = 40_000)`.
- Title gs(26, 32, 500), centred, padding top 28.
- Message rf(15, 22) in `onSurfaceVariant`, centred, padding top 10, `widthIn(max = 300)`.
- Primary `PillButton(...)` at padding top 28 with its icon.
- Secondary `TextAction(..., trailingIcon = null)` at padding top 8.
- **Exact match** for Allcast empty states: "Aucun appareil trouvé" (wifi_find / refresh), "Wi-Fi désactivé" (wifi_off / power_settings_new) and "Connexion perdue" (link_off / refresh). The spec uses `text-wrap: balance`; use `LineBreak.Heading`/`Paragraph` or `TextStyle(lineBreak = LineBreak.Heading)` for balance-like wrapping.

**`EmptyStateCard(icon: String, title: String, message: String, action: PanelAction? = null)`**

- `SectionCard(padding = PaddingValues(horizontal = 20, vertical = 24))`; centred column, gap 6.
- `ShapeBadge(icon, cookieShape(), 56, surfaceContainerHighest, onSurfaceVariant, 26)`, static.
- Title gs(20, 26, 500); message rf(14, 20) in `onSurfaceVariant`.
- Optional `PillButton(height = 40, bg = accent.container, fg = accent.onContainer)` at padding top 10.

**`ErrorBanner(icon: String, title: String, message: String, footer: String? = null, action: PanelAction? = null)`**

- Row, r20, `errorContainer`, padding h16 v14, gap 12.
- Icon 24 filled in `onErrorContainer`.
- Text column: title rf(15, 20, 600); message rf(13, 18) with padding top 2; footer rf(13, 18, 600, tnum) with padding top 8.
- Action `PillButton(height = 32, bg = cs.error, fg = cs.onError)`.

### 6.4 `AdviceCard.kt`

```kotlin
data class Advice(val key: String, val icon: String, val title: String, val body: String, val tint: Color)
object AdviceDismissed { private val keys = mutableStateMapOf<String, Boolean>(); fun has(key: String); fun add(key: String); internal fun clearForTest() }
@Composable fun AdviceCard(advice: Advice?, modifier: Modifier = Modifier)
@Composable fun AppearSection(visible: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit)
```

**`AdviceCard`**

- An advice is shown only when something is wrong. It can be dismissed for the session, because `AdviceDismissed` lives in memory only and comes back at the next launch.
- `last[0]` keeps the last non-null advice so the exit animation still has content.
- It uses `MutableTransitionState(false)`; `if (!current && !target) return`, so nothing is laid out while hidden and page spacing does not change.
- Animation: `AnimatedVisibility(enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut())` with default specs.
- Content: `SectionCard(color = tint.copy(alpha = 0.12f), padding = (start 16, end 4, top 12, bottom 12))`. Row, top-aligned, gap 12:
  - icon 22 in `tint` with padding top 2;
  - column (weight 1, gap 2): title rf(14, 20, 600) in `onSurface`, body rf(13, 18) in `onSurfaceVariant`;
  - `IconCircleButton(Sym.Close, size = 36, label = "Hide this advice")`.
- **Matches** spec 02 `TintedBanner`: the DND advice "notifications_off", warning tint, dismissable. The spec's dismiss button is **44 dp with a 22 icon** and the card radius is 24, which is SectionCard's default. For "Contenu protégé" (shield_lock, no dismiss), add `dismissable: Boolean = true`.

**`AppearSection`**: the same transition-state trick for a whole section, with children in `Column(spacedBy(12))`. The KDoc warns that content is still composed during the fold-away, so it must cope with the data that made it disappear.

### 6.5 `LiveRows.kt`

```kotlin
object FreshItems { @Synchronized fun isSeen(list: String, id: Any): Boolean; @Synchronized fun see(list: String, id: Any)
                    const val SEEN_MS = 2_500L; private const val KEEP = 4_000; internal fun clearForTest() }
@Composable fun <T> LiveRows(list: String, items: List<T>, id: (T) -> Any, tapToSee: Boolean = false, row: @Composable (Int, T) -> Unit)
@Composable fun Modifier.fresh(list: String, id: Any, tapToSee: Boolean): Modifier
```

**`LiveRows`**: `items.forEachIndexed { i, item -> key(id(item)) { Column(Modifier.rise(i).fresh(list, k, tapToSee)) { row(i, item) } } }`. Rows keep their identity, rise in when first shown, and are marked "new".

**The `fresh` mark**

- It applies only if the id has not been seen yet in that list. The seen set holds up to 4000 ids per list and evicts the oldest first.
- A row stops being new in one of two ways:
  - With `tapToSee`, a tap without movement beyond the touch slop. It is caught at `PointerEventPass.Initial`, before the row's own click.
  - Otherwise, after being at least half visible (`onGloballyPositioned`, `boundsInWindow().height >= size.height/2`) for `SEEN_MS` = 2.5 s.
- Drawing (`drawBehind`, alpha `a` with `tween(700, Emphasized)`):
  - a round rect r12 in `accent.container` at 55 % × a, extended 6 dp on each side: offset x −6, width + 12;
  - an accent "edge" bar 3 dp wide at x −6 dp, inset 6 dp top and bottom, r2.
- Allcast: discovered TVs appearing during discovery (`LiveRows("devices", devices, { it.id })`). Rename the KDoc's "what a radio tool hears". It is optional; `rise` alone may be enough.

### 6.6 `RollingText.kt`

```kotlin
@Composable fun RollingText(text: String, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current, color: Color = Color.Unspecified)
```

- An odometer: each character is in its own `AnimatedContent`, keyed `key(n - i)`, so characters are matched **from the right** and units stay put.
- Direction comes from `number(text)` (digits, `,` `.` `-` `−`, with `,` read as `.`). It rolls up when the value grows and down when it falls.
- Transition: `slideInVertically(tween(320, Emphasized)) { h -> d*h } + fadeIn(tween(220)) togetherWith slideOutVertically(tween(320, Emphasized)) { h -> -d*h } + fadeOut(tween(160)) using SizeTransform(clip = true)`.
- Semantics are cleared and set to the full text.
- Allcast: the session timer "En direct · 12:47" and metrics such as "8,4 Mb/s". Use a GSF style with `tnum = true` so widths do not jitter.

### 6.7 `Charts.kt`

- **`fun smoothPath(points: List<Offset>, path: Path = Path()): Path`** builds a Catmull-Rom spline as cubic Béziers, with control points `p1 + (p2 - p0)/6` and `p2 - (p3 - p1)/6`.
- **`@Composable fun animatedSamples(samples: List<Float>, durationMs: Int): List<Float>`** morphs each sample from its current interpolated value to the new one, `tween(durationMs, LinearEasing)`. A size change snaps.
- **`data class ChartBand(val from: Float, val to: Float, val color: Color)`**

**`LiveChart`**

```kotlin
@Composable fun LiveChart(samples: List<Float>, min: Float, max: Float, gridStep: Float, color: Color, modifier: Modifier = Modifier,
    capacity: Int = samples.size, dotBorder: Color = cs.surfaceContainerLow, bands: List<ChartBand> = emptyList(),
    area: Boolean = true, morphMs: Int = 1000, height: Dp = 148.dp)
```

- Layout: left gutter 32, top 8, plot height = `height − 28`.
- Bands are filled with `color` at 8 %.
- Grid lines are dashed (3 on, 4 off), 1 dp, in `outlineVariant`, at `max, max−step, …≥ min`.
- Samples are right-aligned across `capacity` slots.
- Line 3 dp with round caps; area in `color` at 14 %.
- End dot: an outer circle r6.5 in `dotBorder`, an inner circle r4.25 in `color`.
- Y labels: `fmt(g)` in rf(10, 14) `onSurfaceVariant`, at `y = 8 + (height − 28)·frac − 7`.
- Allcast: a throughput or latency graph in "Session · infos".

**`Sparkline(samples: List<Float>, min: Float, max: Float, color: Color, modifier: Modifier = Modifier, areaAlpha: Float = 0.16f, morphMs: Int = 1000)`**: padding 2, stroke 2.5 with round caps, area filled to the bottom.

**`SignalGauge(value: Float?, color: Color, track: Color, label: String, display: String, range: ClosedFloatingPointRange<Float> = -100f..-30f, modifier: Modifier = Modifier)`**

- A 180° arc on a 300 × 184 grid: `widthIn(max = 300)`, aspect 300/184, arc radius 124 u centred at (150, 150).
- Stroke **16 dp** with round caps. The KDoc says 18; the code says 16.
- The value fraction animates with `standard()`.
- Centre: `RollingText(display, gs(52, 56, 500, -1.5f, tnum))` at padding top 70 u, then the label rf(13, 18, 500).
- End labels: rf(11, 14) at 75 % alpha, positioned at (0, 164) and (248, 164), width 52 u.
- It is dBm-oriented. **Drop**, or keep only if Allcast shows a Wi-Fi signal meter.

**`QualityRing(fraction: Float, color: Color, modifier: Modifier = Modifier, size: Dp = 56.dp, track: Color = cs.surfaceContainerHighest, stroke: Dp = 7.dp)`**

- Ring radius = minDim·22/56; stroke scaled by size/56; starts at −90°.
- The fraction is clamped to ≥ 0.05 and animated with `standard()`; the colour uses `tween(300)`.
- Allcast: connection quality.

Charts depend on `util/Format.kt` `fmt(value, decimals)`, which writes a locale number with U+2212 minus and, in French, a U+202F group separator and a decimal comma. Port `fmt` too.

### 6.8 `Fullscreen.kt`

**`@Composable fun FullscreenDialog(onClose: () -> Unit, content: @Composable BoxScope.() -> Unit)`**

- `Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false))`, containing `Box(fillMaxSize, background cs.surface)`.
- A close button sits top-start: `IconCircleButton(Sym.FullscreenExit, bg = surface 92 %, tint = onSurface, size = 44)` with `windowInsetsPadding(safeDrawing)` and padding 12.
- ART uses it for maps and plots. Allcast: an optional full-screen photo or video preview. Keep it; it is small.

### 6.9 `MarkerGlide.kt`: DROP

`class MarkerGlide<K : Any>` eases osmdroid `GeoPoint` markers between fixes (900 ms cubic ease-out, snapping beyond 0.5°). Its API is `begin()`, `at(key, lat, lon, nowNs): GeoPoint`, `end()` and `moving`. It is tied to `org.osmdroid` and to map markers (aircraft, ships, balloons) and has no use in Allcast. `MotionHelpersTest` covers it and `FreshItems`; port only the `FreshItems` test.

### 6.10 Protocol card icons (from ART Home `CardIcon`, for Allcast `ProtocolShape`)

These ART per-network badges, 56-dp container, become the Allcast protocol shapes:

| ART network | ART badge | Allcast use |
|---|---|---|
| Wifi | `ShapeBadge(cookieShape(), 56, accent, onAccent, 28, spinMs = 30_000)`; the icon cycles wifi_1_bar → wifi_2_bar → wifi every 1 s (`rememberBarsPhase`) | **Google Cast** Cookie9 30 s with a static `tv`/`cast` glyph |
| Bluetooth | `Box(56)`: square 48 r18, `spinning(rememberSpin(30_000))`, accent; `PulseRing(accent, 40, periodMs = 2400)`; bluetooth 28 filled | the spec's **Chromecast tile** "Carré arrondi": 48 r17 in 56, spin 30 s, pulse ring 40 at 2.4 s. Note the ART pulse is drawn *above* the square, while the spec puts it *behind* |
| Cellular | `ShapeBadge(cloverShape(), 56, 28, spinMs = 40_000, reverse = true)` | **AirPlay** Clover 40 s reverse |
| Gnss | disc 44 in accent; `Canvas(56).spinning(rememberSpin(8_000))` drawing `drawCircle(accent, size.minDimension/2 - 1.dp, Stroke(2.dp, dashPathEffect(floatArrayOf(10f, 8f))))`; satellite_alt 26 | **Browser** Orbit: disc 44 in 56, dashed ring r 27/56, stroke 2/56·size, spin 8 s. ART's dash is **10/8 px**, not dp; the spec says 5/4 in 56 units, so use `(5f/56f)*size.toPx()` |
| Sdr | PulseRing 40 at 1800 ms; square 48 r16 with `spinning(24_000, reverse)`; antenna 26 | Miracast uses **Cookie7** 24 s reverse in the spec, not this |
| Nfc, WifiBt | clover with pulse; static cookie | drop |

For DLNA, use `MaterialShapes.Cookie12Sided` or a custom C12, spinning 36 s.

---

## 7. Resources

### 7.1 `values/themes.xml` and `values-night/themes.xml`

```xml
<style name="Theme.AllNetworkTools" parent="android:Theme.Material.Light.NoActionBar">   <!-- night: android:Theme.Material.NoActionBar -->
    <item name="android:windowBackground">@color/window_bg</item>
    <item name="android:windowSplashScreenBackground">@color/window_bg</item>
    <item name="android:windowSplashScreenAnimatedIcon">@drawable/splash_icon</item>
    <item name="android:windowSplashScreenAnimationDuration">1000</item>
    <item name="android:windowSplashScreenIconBackgroundColor">@color/ic_launcher_bg</item>
    <item name="android:statusBarColor">@android:color/transparent</item>
    <item name="android:navigationBarColor">@android:color/transparent</item>
    <item name="android:windowLightStatusBar">true</item>                                   <!-- night: false -->
</style>
```

- It uses the platform `Theme.Material`, with no AppCompat or MDC XML theme. The Compose theme does everything else.
- The splash uses the Android 12+ attributes directly, without `core-splashscreen`. Allcast's minSdk must be at least 31 to keep this as is; otherwise use `androidx.core:core-splashscreen`.
- The manifest has `android:theme="@style/Theme.AllNetworkTools"` and `android:icon` = `android:roundIcon` = `@mipmap/ic_launcher`.
- Port: rename to `Theme.Allcast`.

### 7.2 `colors.xml`

| file | colours |
|---|---|
| `values/colors.xml` | `window_bg` `#FFF8F7` (Rose surface), `ic_launcher_bg` `#8C4A5A` (Rose primary) |
| `values-night/colors.xml` | `window_bg` `#191113` (Rose dark surface). `ic_launcher_bg` is not overridden; the icon circle stays plum in dark mode |

Keep them identical in Allcast. They are already the Allcast Rose surface colours.

### 7.3 Launcher icon

`mipmap-anydpi-v26/ic_launcher.xml`:

```xml
<adaptive-icon>
  <background android:drawable="@color/ic_launcher_bg"/>          <!-- #8C4A5A -->
  <foreground android:drawable="@drawable/ic_launcher_foreground"/>
  <monochrome android:drawable="@drawable/ic_launcher_foreground"/> <!-- themed icon reuses the foreground -->
</adaptive-icon>
```

There are no bitmap mipmaps, because minSdk 31 makes `anydpi-v26` enough.

`drawable/ic_launcher_foreground.xml` (108 × 108 dp vector, viewport 108):

- **Biscuit**: one `path` filled `#FFD9E0` (Rose primaryContainer), a 96-vertex polygon centred at (54, 54).
  - Its radius is a **pure 9-lobe sinusoid**: r(θ) = 18 + 1.73·cos(9θ). Outer r is 19.73 and inner r is 16.27, so inner/outer = **0.825**, the same as the Allcast spec's Cookie 9 (0.826).
  - One lobe points **right** (0°); the spec's cookies have a lobe pointing **up**.
  - The splash XML comment calls it a "twelve-scallop biscuit". That is wrong: the data has 9 lobes, peaks every 40°.
- **Waves**: a Wi-Fi-like emitter in `#8C4A5A`, in `<group pivotX=54 pivotY=54 scaleX=0.9 scaleY=0.9 translateY=2.025>`. The glyph is drawn from y 41 to 62.5 (centre 51.75); the transform re-centres it on 54 and shrinks it to 90 % so the wide ends clear the scallops.
  ```
  dot:   M54,62.5 l-3.2,-3.2 a4.5,4.5 0 0 1 6.4,0 z
  wave1: M44.4,52.9 l2.8,2.8 a9.6,9.6 0 0 1 13.6,0 l2.8,-2.8 a13.6,13.6 0 0 0 -19.2,0 z
  wave2: M38.8,47.3 l2.8,2.8 a17.5,17.5 0 0 1 24.8,0 l2.8,-2.8 a21.5,21.5 0 0 0 -30.4,0 z
  ```
- **Allcast**: keep the plum background and the pink 9-lobe biscuit, which is also the Cast shape. Replace the waves with a cast glyph in `#8C4A5A`: Material `cast` (a screen outline with 3 arcs from the bottom-left corner), scaled to fit about 22 units across, inside radius ~16 of the biscuit. The adaptive-icon visible circle is radius 36 around (54, 54).

### 7.4 `drawable/splash_icon.xml` (animated vector, 1000 ms)

- Canvas: `<vector 240dp × 240dp, viewport 108>`. Android shows a 160-dp circle of it, which is radius 36 units around (54, 54).
- Layers, bottom to top:

| layer | content | start state |
|---|---|---|
| background | `M0,0h108v108h-108z` in `#8C4A5A` | |
| group `ring` (pivot 54, 54) | `ring_circle`: circle r20, stroke `#FFD9E0`, strokeWidth 1.6, strokeAlpha 0.8, no fill | scale 0 |
| group `biscuit` (pivot 54, 54) | the biscuit path in `#FFD9E0` | rotation −90, scale 0 |
| waves group | same transform as the launcher (scale 0.9, translateY 2.025), containing the three groups below | |
| group `dot` (pivot 54, 60.5) | dot path | scale 0 |
| group `wave1` (pivot 54, 62.5) | `wave1_path`, fillAlpha 0 | scale 0.4 |
| group `wave2` (pivot 54, 62.5) | `wave2_path`, fillAlpha 0 | scale 0.4 |

- Timeline:

| ms | target | animation |
|---|---|---|
| 0–450 | biscuit scaleX/Y 0 → 1 | `@android:anim/overshoot_interpolator` |
| 0–600 | biscuit rotation −90 → 0 | `@android:interpolator/fast_out_slow_in` |
| 330–570 | dot scale 0 → 1 | overshoot (240 ms) |
| 450–710 | wave1 scale 0.4 → 1 | `decelerate_cubic` (260 ms) |
| 450–650 | wave1_path fillAlpha 0 → 1 | linear (200 ms) |
| 570–830 | wave2 scale 0.4 → 1 | decelerate_cubic |
| 570–770 | wave2_path fillAlpha 0 → 1 | linear |
| 680–1000 | ring scale 0 → 1.75 | decelerate_cubic (320 ms) |
| 680–1000 | ring_circle strokeAlpha 0.8 → 0 | decelerate_cubic |

- The documented rule: Android applies every animator's start value at once, delays included, so anything that appears late must start invisible (scale 0 or alpha 0) in the static drawable. The last frame equals the launcher icon.
- **Allcast**: the same structure. The biscuit spins in, the cast glyph's screen frame pops (as the dot does), and the 3 cast arcs grow from their bottom-left corner pivot one after another (the inner arc at ~330 ms, then 450 and 570 ms, each 260 ms `decelerate_cubic` with a 200-ms alpha fade-in). The pink ring finishes it at 680–1000 ms. Keep the total at 1000 ms.

**Splash exit** (`MainActivity.kt`; copy as is):

```kotlin
runCatching { splashScreen.setOnExitAnimationListener { leaveSplashScreen(it, window.decorView) } }   // before enableEdgeToEdge()/setContent
internal fun leaveSplashScreen(splash: android.window.SplashScreenView, host: android.view.View)
private const val SPLASH_MAX_WAIT_MS = 1_200L; internal const val SPLASH_EXIT_MS = 280L; internal const val SPLASH_ICON_GROWTH = 0.15f
```

- It waits for the rest of the icon animation, computed as `iconAnimationStart + iconAnimationDuration − now` and capped at 1200 ms.
- Then a 280 ms `ValueAnimator` with `AccelerateDecelerateInterpolator` fades `splash.alpha` to 0 and scales the icon up to 1.15.
- If the icon is a `SurfaceView`, its alpha is set explicitly, because Android 14 multiplies it.
- `splash.remove()` is called in `onAnimationEnd`, so it also runs after a cancel. Errors are caught and logged through `DebugLog`.

### 7.5 `drawable/ic_notification.xml`

- A 24-dp vector, white `#FFFFFFFF` fill, with the comment "Small notification icon: a cell tower (Material "cell_tower")".
- Used by the foreground services (handover journal, tracker guard).
- **Allcast**: replace it with the Material `cast_connected` path (or `cast`), white, 24 × 24 viewport, for the casting or screen-mirroring foreground-service notification.

### 7.6 `debug` build

- `applicationIdSuffix = ".debug"` and `src/debug/res/values/strings.xml` `app_name` = "All Radio Tools Debug", so the debug build installs next to the release.
- A `preview` build type is a shrunk release signed with the debug key and reuses `src/debug/res`.
- The release has `isMinifyEnabled` and `isShrinkResources`.
- The same pattern ("Allcast Debug") is recommended.

---

## 8. Radio/SDR-specific things to drop or rename

| item | action |
|---|---|
| `Network` enum (Wifi, Bluetooth, Cellular, Gnss, Nfc, Sdr, WifiBt) | becomes `Protocol` (GoogleCast, AirPlay, Miracast, Dlna, Browser) |
| `NetworkColors.nfc`, `.wifiBt`, BaseAccents entries for Nfc/WifiBt | drop |
| `gps`, `galileo`, `glonass`, `beidou`, `qzss`, `constellationColor()` | drop |
| `MarkerGlide.kt` | drop (osmdroid) |
| `SignalGauge` | drop, unless wanted for Wi-Fi strength |
| `LiveChart` `bands`, dBm defaults | keep generic |
| `AppSettings.units`, `.signal`, `refreshSeconds`, `soundCues`, `askedPermissions` | drop; keep `theme`, a persisted palette/dynamic setting, `haptics`, `keepAwake` (useful while casting), `onboardingDone` |
| `symbolLabel` entries Headphones→Listen, GpsFixed→Centre, MyLocation | drop |
| ~180 radio-specific `Sym` names (CellBars*, SatelliteAlt, Antenna, Radar, Orbit, Drone, Sailing…) | do not carry over. Build the Allcast `Sym` from §4.5 so the font stays small |
| `PageColumn`'s SDR advice banner (`LocalPageTool`/`SdrAdviceBanner`) | drop; keep the `LocalCardEntrance` pattern |
| `FreshItems` KDoc ("what a radio tool hears") | rename to discovery wording |
| `ic_notification` cell tower, launcher and splash waves | replace with cast glyphs |
| `settings.gradle.kts` jitpack (usb-serial); deps `osmdroid`, `usb.serial`, `arcore`, `jsch` | not needed for this layer |

---

## 9. Gotchas

- **Rose is not ART's runtime fallback.** Neutral is, and dynamic colour is forced on. Allcast's mockups are Rose, so implement the palette switch in §5.6 deliberately.
- **Neutral inherits Rose's `surfaceTint`, tertiary and error.** `surfaceBright`, `surfaceDim` and the `*Fixed` roles are M3 baseline defaults in both palettes. Set them if any M3 component uses them.
- **`scheme.animated()` animates only 17 roles.** The others jump on a theme switch.
- **`LocalAccent` is static and is re-provided every frame during the 350 ms `ProvideAccent` cross-fade.** The whole subtree recomposes each frame.
- **Accent harmonization vs the spec.** ART harmonizes with dynamic colour on; the spec infers that accents are fixed. Decide, and document the decision.
- **`rf(tnum = true)` is a no-op**: the Roboto Flex subset has no `tnum`, though its digits are tabular by default. GSF needs `tnum = true` for timers.
- **Symbols are ligatures, not codepoints.** A Sym name missing from the font renders as letters; `block_flipped` already does in ART. Regenerate the font after every icon addition and verify the ligatures (§4.5).
- **`fetch_fonts.py` has hard-coded paths** (the Symbols.kt package path) and needs `fonttools` + `brotli` + network access. `icon_names` must be sorted; the script sorts them. Any `= "lowercase"` literal in Symbols.kt is treated as an icon.
- **Charset is Latin-only.** Non-Latin or Latin Extended-B/Additional text falls back to the system font per glyph.
- **`Symbol` size ignores font scale** (`dp.toSp()`). That is intended; keep it.
- **`IconCircleButton` hard-codes a 24-dp icon.** `PillButton` icons are 20 where the spec uses 22. `StatusChip` blink is fixed at 1600 ms where the spec uses 1200. `PulseRing` has no phase offset for the staggered `PulseRings`. `AdviceCard` close is 36 where the spec uses 44. Make these parameters during the port.
- **ART's GNSS orbit dashes are in px** (`floatArrayOf(10f, 8f)`); the spec gives units of 56. Convert with density.
- **Several components lack a `modifier` parameter**: `AntFilterChip`, `IconChip`, `TextAction`, `LeadingIcon`, `Legend`, `BlinkDot`, `CardHeader`, `InfoRow`. Add one when porting.
- **`rise`, `pop`, `fadeUp` and `fresh` are `@Composable` modifier functions.** They are fine at call sites but cannot be used from non-composable modifier chains.
- **Splash attributes are platform API 31+.** If Allcast's minSdk is below 31, use `core-splashscreen`. Dynamic colour also needs 31+, hence the Rose fallback.
- **License.** All Radio Tools is **GPL-3.0** (`LICENSE`). Copying these files makes Allcast a derivative unless the copyright holder (the same studio) licenses it otherwise. Confirm before publishing. `ADDITIONAL-TERMS.md` (OnAir attribution) covers only the ported decoders, not this UI code.

## 8. Allcast today: dock, icons and motion aligned on All Radio Tools

The owner asked for the floating dock, the icons and the animations to be exactly All Radio Tools'. Where Allcast's
mockup differed, ART won. What that changed in Allcast:

- **Icon font**: `fetch_fonts.py` asks for `opsz 24` again (it had moved to `opsz 48` to match the mockup's thinner SVG
  paths), so every glyph has ART's stroke. `Symbol` no longer forces a size × size box: it is ART's plain `Text`.
  Glyphs taken from ART: `update` and `shield` in the update window, `new_releases` for the release notes, and the
  names `vibration` / `screen_lock_portrait`.
- **Dock** (`components/Bars.kt` `FloatingDock`, `AllcastApp.kt` `DockLayer`): ART's `Dock.kt` ported line for line.
  It has a 14 dp elevation shadow and squashes when it appears and when the device changes. Its leading glyph pops
  when it switches. The tab's width springs (`standard()`), and the outlined icon fades into the filled one while the
  label, clipped by the pill, slides with it. Its colours follow the cross-fading `LocalAccent`. A tab press fires no
  haptic. The dock sits 28 dp above the navigation bar, hidden at 180 dp, and enters with `Motion.bouncy()`. The
  device is kept, so the dock still animates out when its device drops off the list. The scrim fades to `background`.
  The snackbar sits at 108 dp above the dock, 24 dp without it. Pages keep 128 dp clear under their content.
  Allcast keeps its single « Écran » tab, never selected on Home.
- **Motion**: `Motion.bouncy()` / `emphasized()`, `rise` and `fadeUp` are ART's. The cards of every page rise
  (`LocalCardEntrance`, `HeroCard`, `EmptyState`). List rows rise: the technical log, search results (once), the
  onboarding permissions and the release notes. Inside an open page, pages fade through, sliding up by 1/60. Settings,
  the log and search slide in 25 % from the right. Opening a page fires `confirm`. Home cards use ART's
  `standard()` scale, 250 ms alpha, 200 ms ring and 0 → 10 dp elevation shadow. A dimmed card takes the selection
  (`segment`). The onboarding shapes and badge pop, and the access pill fades its fill, with its check popping in.
  The page dots use `spring(0.7, 450)`. The spinner is ART's (90° arc, 800 ms). `BlinkDot` and `PulseRing` default to
  1 600 ms. Switch rows and `PillButton` fire no haptic of their own; the start actions fire `confirm`.
  A card's shadow fades with the card as it dims, as in ART. The dismissable banners unfold and fold away on the
  default springs, with no haptic on dismiss (ART's `AdviceCard`). The onboarding « Autoriser » fires `confirm` on the
  press only, not again when Android answers.
- **Launcher and splash**: the cookie is drawn at ART's biscuit size, and the splash follows ART's timings, ring
  included.
- Left as they were: the classic-icon notification glyphs (Allcast keeps Rounded Symbols there, like everywhere in the
  app); ART's update row in Settings (a feature, not a style: Allcast checks from « À propos »); the 6 extra roles
  Allcast's scheme cross-fade animates.
