# All Radio Tools → Allcast: build, release, CI, tests, manifest, strings, docs (implementation notes)

> **Note (December 2026):** DLNA/UPnP and the browser mode were removed from the app on the owner's decision; what these notes say of them is kept for the record.

Source: `/home/user/toftmalone/all-radio-tools` (ART, package `com.allnetworktools`, read-only, one commit `e6faa62`).
Paths are relative to that root unless stated otherwise. Target: `/home/user/AllCast` (it holds only `design/` so far).

Files read in full:

- `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, `gradle/wrapper/gradle-wrapper.properties` (and `gradle-wrapper.jar`, binary)
- `app/build.gradle.kts`, `app/proguard-rules.pro` (0 bytes), `app/lint.xml`
- `app/src/main/AndroidManifest.xml`, `app/src/debug/res/values/strings.xml`, `app/src/main/res/xml/{file_paths,usb_devices}.xml`, `app/src/main/res/resources.properties`
- `.github/workflows/{release,release-notes}.yml`, `.github/release-version`, `.github/release-notes/{v1.22.1,v1.23,v1.24,v0.1}.md`
- `CLAUDE.md`, `README.md`, `README.fr.md`, `LICENSE` (type only), `ADDITIONAL-TERMS.md`, `.gitignore`
- Tests: `ScreenshotTest.kt` (1430 lines), `FakeApp.kt` (376), `ScreenshotEnglishTest.kt`, `DiscoveryLogicTest.kt`, `UpdaterTest.kt`, `CsvTest.kt`, `SplashScreenTest.kt`
- `values/strings.xml` and `values-fr/strings.xml` (first 80 lines each, plus counts and conventions across both files)

For context I also read `util/Strings.kt` (`Res`), `update/AppUpdater.kt` (top part), `AntApplication.kt`,
`MainViewModel.kt` (`Page`, `NavState`), `res/values{,-night}/{themes,colors}.xml`, `scripts/fetch_fonts.py`, and
the mDNS/SSDP part of `LanDiscoveryTest.kt`. Theme, fonts and components are covered in `theme.md` next to this file.

---

## 0. TL;DR port checklist

1. Copy the Gradle skeleton as it is: the wrapper (Gradle 9.8.0), `gradle.properties`, the version catalog, the root
   `build.gradle.kts`, and the `settings.gradle.kts` without the JitPack repo. AGP 9.4.1 uses **built-in Kotlin**, so do
   not add `org.jetbrains.kotlin.android` (§1.6).
2. In `app/build.gradle.kts`:
   - Rename `namespace`/`applicationId` and reset `versionCode = 1`, `versionName = "0.1"` (or `1.0`).
   - Keep the three build types (`debug` with `.debug`, `release` shrunk, `preview`), `testOptions`, `generateLocaleConfig`, the `optIn`s and `buildConfig = true`.
   - Drop `osmdroid`, `usb-serial`, `arcore` and `jsch`.
3. Release CI: copy both workflows.
   - Rename `AllRadioTools-<tag>.apk` → `Allcast-<tag>.apk` and the release name `All Radio Tools <tag>` → `Allcast <tag>`.
   - The secret names stay the same: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`. Create a **new keystore** for Allcast.
   - Start `.github/release-version` and `.github/release-notes/` from the first Allcast version.
4. Copy `CLAUDE.md` (release-notes rules) and change its title and example.
5. Tests:
   - Port the `FakeApp` + `Scenario` + Robolectric screenshot pattern.
   - Use qualifiers `fr-w390dp-h844dp-xxhdpi` to match the 390×844 mockups, and name each PNG after its mockup (`Main.png`, `Main-sombre.png`…).
   - Port `UpdaterTest` almost unchanged. Drop the radio tests.
6. Strings:
   - `values/strings.xml` holds English, the default (`resources.properties`: `unqualifiedResLocale=en-US`).
   - `values-fr/strings.xml` holds French, taken verbatim from the Allcast spec (NBSP ` `, `’`).
   - French plurals carry `one`/`many`/`other`.
7. Manifest:
   - Keep the conventions: every `uses-feature` with `required="false"`, a comment on each permission, `allowBackup="false"`, predictive back, `singleTop`, the FileProvider `${applicationId}.files`, and the updater receiver.
   - Replace every radio permission and service with the casting ones (§8.3).
8. Lint: copy `lint.xml` (3 ignores). ProGuard: the ART file is empty. Allcast needs rules only for what it adds (§7).
9. `.gitignore`: copy it and add `*.jks` / `*.keystore` (§10).
10. README / README.fr: same skeleton and emoji headings (§12). License: GPL-3.0 like ART. **Drop `ADDITIONAL-TERMS.md`**, which covers OnAir SDR code only.

---

## 1. Gradle setup

### 1.1 `settings.gradle.kts` (verbatim)

```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // USB-serial drivers for radio programming cables (CH340, CP210x, FTDI, PL2303).
        maven("https://jitpack.io") { content { includeGroup("com.github.mik3y") } }
    }
}
rootProject.name = "AllNetworkTools"
include(":app")
```

Allcast changes:

- `rootProject.name = "Allcast"`.
- **Drop the `jitpack.io` block**. It exists only for `usb-serial-for-android`, which is radio-specific.
- Keep `FAIL_ON_PROJECT_REPOS`.

### 1.2 Root `build.gradle.kts` (verbatim, copy as is)

```kotlin
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
```

### 1.3 `gradle.properties` (verbatim, copy as is)

```
org.gradle.jvmargs=-Xmx4g -Dfile.encoding=UTF-8
org.gradle.caching=true
org.gradle.configuration-cache=true
android.useAndroidX=true
android.nonTransitiveRClass=true
```

Because of `nonTransitiveRClass`, each module sees only its own `R`. Configuration cache is on, so a custom Gradle task
must be configuration-cache-safe.

### 1.4 `gradle/wrapper/gradle-wrapper.properties` (verbatim)

```
distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionUrl=https\://services.gradle.org/distributions/gradle-9.8.0-bin.zip
networkTimeout=10000
validateDistributionUrl=true
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
```

Copy `gradlew`, `gradlew.bat` (from the repo root; `gradlew` is executable) and `gradle/wrapper/gradle-wrapper.jar`
(43 764 bytes) as they are. Commit them: `.gitignore` does not exclude them.

### 1.5 `gradle/libs.versions.toml` (verbatim, with keep/drop)

```toml
[versions]
agp = "9.4.1"
kotlin = "2.4.20"
composeBom = "2026.09.00"
material3 = "1.5.0-alpha29"
activityCompose = "1.13.0"
lifecycle = "2.11.0"
coreKtx = "1.19.1"
datastore = "1.2.1"
coroutines = "1.11.0"
mdc = "1.14.0"
robolectric = "4.16.1"
osmdroid = "6.1.20"
usbSerial = "3.10.0"
junit = "4.13.2"
arcore = "1.56.0"
jsch = "2.28.8"

[libraries]
androidx-core-ktx = { module = "androidx.core:core-ktx", version.ref = "coreKtx" }
androidx-activity-compose = { module = "androidx.activity:activity-compose", version.ref = "activityCompose" }
androidx-lifecycle-runtime-compose = { module = "androidx.lifecycle:lifecycle-runtime-compose", version.ref = "lifecycle" }
androidx-lifecycle-viewmodel-compose = { module = "androidx.lifecycle:lifecycle-viewmodel-compose", version.ref = "lifecycle" }
androidx-datastore-preferences = { module = "androidx.datastore:datastore-preferences", version.ref = "datastore" }
compose-bom = { module = "androidx.compose:compose-bom", version.ref = "composeBom" }
compose-ui = { module = "androidx.compose.ui:ui" }
compose-ui-graphics = { module = "androidx.compose.ui:ui-graphics" }
compose-ui-tooling = { module = "androidx.compose.ui:ui-tooling" }
compose-ui-tooling-preview = { module = "androidx.compose.ui:ui-tooling-preview" }
compose-foundation = { module = "androidx.compose.foundation:foundation" }
compose-material3 = { module = "androidx.compose.material3:material3", version.ref = "material3" }
kotlinx-coroutines-android = { module = "org.jetbrains.kotlinx:kotlinx-coroutines-android", version.ref = "coroutines" }
material-components = { module = "com.google.android.material:material", version.ref = "mdc" }
compose-ui-test-junit4 = { module = "androidx.compose.ui:ui-test-junit4" }
compose-ui-test-manifest = { module = "androidx.compose.ui:ui-test-manifest" }
osmdroid = { module = "org.osmdroid:osmdroid-android", version.ref = "osmdroid" }
usb-serial = { module = "com.github.mik3y:usb-serial-for-android", version.ref = "usbSerial" }
robolectric = { module = "org.robolectric:robolectric", version.ref = "robolectric" }
junit = { module = "junit:junit", version.ref = "junit" }
arcore = { module = "com.google.ar:core", version.ref = "arcore" }
jsch = { module = "com.github.mwiede:jsch", version.ref = "jsch" }

[plugins]
android-application = { id = "com.android.application", version.ref = "agp" }
kotlin-compose = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
```

| Entry | What ART uses it for | Allcast |
|---|---|---|
| `material3` `1.5.0-alpha29` (pinned **outside** the BOM through `version.ref`) | Expressive APIs (`MaterialExpressiveTheme`, `MotionScheme`, `MaterialShapes`) | **Keep**. The BOM's stable material3 lacks them. |
| `composeBom` 2026.09.00 (ui, graphics, foundation, tooling, test) | Compose | Keep |
| `coreKtx`, `activityCompose`, `lifecycle`, `datastore`, `coroutines` | Base stack, settings in DataStore Preferences | Keep |
| `mdc` 1.14.0 (`com.google.android.material:material`) | `MaterialColors.harmonize` etc. (see `theme.md`), no XML themes | Keep if `Color.kt` is ported as it is |
| `robolectric` 4.16.1, `junit` 4.13.2, `compose-ui-test-junit4`, `compose-ui-test-manifest` | Tests and screenshots | Keep |
| `osmdroid` | Maps (drive test, ADS-B, wardriving…) | **Drop** |
| `usbSerial` | USB cables for radios | **Drop** (and JitPack) |
| `arcore` | AR coverage map | **Drop** (and the manifest `com.google.ar.core` meta-data) |
| `jsch` | SSH checks in the devices audit | **Drop** |

Possible Allcast additions (not in ART; choose deliberately):

- `androidx.media3:media3-session` / `media3-common`, for `MediaSession` and the `MediaStyle` notification (spec 04, open question 19).
- A QR encoder for the browser mode (spec 03: "Generate the QR at runtime (25 × 25 = QR version 2)"). One small hand-written encoder keeps the dependency list as lean as ART's.
- An HTTP server for DLNA, Cast media and the browser mode. ART has no server, only clients.
- The Google Cast sender SDK. This is a licensing issue, see §14.

### 1.6 `app/build.gradle.kts` (verbatim, annotated)

```kotlin
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.allnetworktools"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.allnetworktools"
        minSdk = 31
        targetSdk = 37
        versionCode = 81
        versionName = "1.24"
    }

    buildTypes {
        // Installs next to the published app: its own package and name ("All Radio Tools Debug", src/debug/res).
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Same as debug for the package and name, but shrunk like the release: small enough to share.
        create("preview") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
    sourceSets["preview"].res.directories += "src/debug/res"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("screenshots.dir", layout.buildDirectory.dir("screenshots").get().asFile.path)
                // Plain JVM tests read the French texts (Robolectric ones get them from their locale qualifier).
                it.systemProperty("ant.strings", file("src/main/res/values-fr").path)
                it.jvmArgs("-Duser.language=fr", "-Duser.country=FR")
            }
        }
    }
    androidResources {
        // Lists the app's languages for Android 13+'s per-app language setting.
        generateLocaleConfig = true
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.addAll(
            "androidx.compose.material3.ExperimentalMaterial3ExpressiveApi",
            "androidx.compose.material3.ExperimentalMaterial3Api",
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.material.components)
    implementation(libs.osmdroid)
    implementation(libs.usb.serial)
    implementation(libs.arcore)
    implementation(libs.jsch)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
}
```

Non-obvious details:

- **AGP 9 built-in Kotlin.** Only `com.android.application` and `org.jetbrains.kotlin.plugin.compose` are applied, and
  the top-level `kotlin { compilerOptions { … } }` block works without `kotlin-android`. Adding
  `org.jetbrains.kotlin.android` conflicts with AGP 9's built-in Kotlin, which ART does not turn off (there is no
  `android.builtInKotlin` property).
- **`compileSdk { version = release(37) { minorApiLevel = 2 } }`** is the AGP 9 DSL for API 37.2. CI installs
  `platforms;android-37.2` to match.
- `minSdk = 31` (Android 12). `targetSdk = 37` (Android 17). Java/JVM target 17. CI builds with JDK 21.
- **Build types:**
  - `debug` gets `applicationIdSuffix = ".debug"` and the name from `src/debug/res/values/strings.xml`, so it installs next to the release.
  - `release` is R8 minified with resources shrunk.
  - `preview` is release-like (minified) but signed with the debug key, uses the debug id and name, and has `matchingFallbacks += "release"` for library variants.
  - `sourceSets["preview"].res.directories += "src/debug/res"` reuses the debug `app_name`. `res.directories` is AGP 9 syntax; older AGP used `res.srcDir`.
- `release` has **no `signingConfig`**. Signing comes only from the `-Pandroid.injected.signing.*` properties passed by CI
  (§3.1). Locally, `assembleRelease` produces an unsigned `app-release-unsigned.apk`. Use `assemblePreview` to get a
  shrunk build you can install.
- `testOptions.unitTests`:
  - `isIncludeAndroidResources = true` (needed by Robolectric).
  - System property `screenshots.dir` = `app/build/screenshots`.
  - System property `ant.strings` = `app/src/main/res/values-fr`, used by `Res` in plain JVM tests (§5.6).
  - The test JVM default locale is **fr_FR**, so plain tests format dates and numbers in French. For example, `DiscoveryLogicTest` expects `"14/09/2028"`.
- `generateLocaleConfig = true` needs `res/resources.properties` (`unqualifiedResLocale=en-US`). AGP generates the
  locale config XML and adds `android:localeConfig` to the merged manifest. The source manifest has no `localeConfig` attribute.
- `buildConfig = true` is required. `BuildConfig.VERSION_NAME` / `VERSION_CODE` appear in Settings, the changelog, the
  update banner and the updater (`AppUpdater(this, BuildConfig.VERSION_NAME)`).
- `debugImplementation(libs.compose.ui.test.manifest)` provides the `ComponentActivity` that `createComposeRule()` needs
  under Robolectric. Run unit tests on the **debug** variant (`testDebugUnitTest`). The release and preview unit-test
  variants lack that manifest.

**Allcast version of the file:**

- `namespace = applicationId = "com.<studio>.allcast"`. Pick it now: it is permanent on the device. ART has no
  `com.<studio>` prefix (`com.allnetworktools`), so `com.allcast` is the analogue.
- `versionCode = 1`, `versionName = "0.1"`. Keep everything else.
- Remove the `osmdroid`, `usb.serial`, `arcore` and `jsch` dependencies.
- Rename the `ant.strings` system property to e.g. `allcast.strings`, here and in the ported `Res` (`util/Strings.kt`).

### 1.7 How `versionCode` / `versionName` are managed

- Both are bumped **by hand** in `app/build.gradle.kts` before a release (README "Publishing a release", step 1). No
  Gradle logic derives them from git or from `.github/release-version`.
- `versionName` = the tag without `v`: tag `v1.24` ↔ `versionName = "1.24"`, patch releases `v1.22.1` ↔ `"1.22.1"`.
  `versionCode` goes up by 1 per release: 81 for v1.24, with 79 notes files from v0.1 on.
- **Keep the two in sync. The in-app updater depends on it.**
  - `isNewerVersion(remote, local)` compares the GitHub tag with `BuildConfig.VERSION_NAME` numerically. It strips a leading `v` and any `-suffix`, and treats missing parts as 0, so `v0.1.0` == `0.1`.
  - The changelog marks the installed release with `!isNewerVersion(tag, VERSION_NAME) && !isNewerVersion(VERSION_NAME, tag)`.
  - If `versionName` is out of sync, the app offers itself as an update, or never sees one.

---

## 2. Exact build and test commands

From the repo root. These are the commands in README "🛠️ Build" plus the screenshot filter in the `ScreenshotTest` KDoc.
I did not run them, because the ART checkout is read-only and Gradle writes `build/` into it.

```bash
./gradlew :app:assembleDebug                                     # debug APK → app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest                                 # all JVM + Robolectric tests, screenshots included
./gradlew :app:testDebugUnitTest --tests '*ScreenshotTest*'      # screenshots only (PNG → app/build/screenshots/)
./gradlew :app:testDebugUnitTest --tests '*ScreenshotEnglishTest*'  # English shots → app/build/screenshots/en/
./gradlew :app:lintDebug                                         # lint (uses app/lint.xml)
./gradlew :app:assemblePreview                                   # shrunk, debug-signed, installable next to the release
./gradlew :app:assembleRelease                                   # unsigned locally; CI injects signing (§3.1)
python3 scripts/fetch_fonts.py            # fonts + icon subset (needs: pip install fonttools brotli)
python3 scripts/fetch_fonts.py --icons    # only the Material Symbols subset, after adding an icon to Symbols.kt
```

Requirements: a recent JDK (CI uses Temurin 21) and the Android SDK with platform **android-37.2** and build-tools
**37.0.0**. Robolectric runs tests at `sdk = 35`, and downloads its android-all jar on first run, which needs network
access to Maven Central.

No workflow runs tests or lint on push or PR. Only the release workflows exist.

---

## 3. Release pipeline end to end

### 3.1 `.github/workflows/release.yml` (verbatim)

```yaml
name: Release

# Construit l'APK signé et publie une release GitHub avec l'APK en pièce jointe, quand :
#  - un tag « vX.Y » est poussé, ou
#  - le fichier .github/release-version change (son contenu est le tag à créer, ex. « v0.1 »).
#
# Secrets requis (Settings > Secrets and variables > Actions) :
#  KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD
on:
  push:
    tags: ['v*']
    branches: ['**']
    paths: ['.github/release-version']
  workflow_dispatch:

permissions:
  contents: write

jobs:
  release:
    runs-on: ubuntu-latest
    env:
      KEYSTORE_BASE64: ${{ secrets.KEYSTORE_BASE64 }}
      KEYSTORE_PASSWORD: ${{ secrets.KEYSTORE_PASSWORD }}
      KEY_ALIAS: ${{ secrets.KEY_ALIAS }}
      KEY_PASSWORD: ${{ secrets.KEY_PASSWORD }}
    steps:
      - uses: actions/checkout@v4

      - name: Vérifier les secrets de signature
        run: |
          for v in KEYSTORE_BASE64 KEYSTORE_PASSWORD KEY_ALIAS KEY_PASSWORD; do
            if [ -z "${!v}" ]; then echo "::error::Le secret $v est absent. Ajoutez-le dans Settings > Secrets and variables > Actions."; exit 1; fi
          done

      - name: Déterminer le tag
        id: tag
        run: |
          if [ "${{ github.ref_type }}" = "tag" ]; then t="${{ github.ref_name }}"; else t="$(tr -d ' \n\r' < .github/release-version)"; fi
          test -f ".github/release-notes/$t.md" || { echo "::error::Notes manquantes : .github/release-notes/$t.md"; exit 1; }
          echo "name=$t" >> "$GITHUB_OUTPUT"

      - uses: actions/setup-java@v4
        with:
          distribution: temurin
          java-version: '21'

      - name: Préparer le SDK Android (déjà présent sur le runner)
        run: |
          SDKM="$(ls -d "$ANDROID_HOME"/cmdline-tools/*/bin/sdkmanager | tail -1)"
          yes | "$SDKM" --licenses > /dev/null || true
          "$SDKM" "platforms;android-37.2" "build-tools;37.0.0"

      - uses: gradle/actions/setup-gradle@v4

      - name: Construire l'APK signé
        run: |
          echo "$KEYSTORE_BASE64" | base64 -d > "$RUNNER_TEMP/release.jks"
          ./gradlew :app:assembleRelease --no-daemon \
            -Pandroid.injected.signing.store.file="$RUNNER_TEMP/release.jks" \
            -Pandroid.injected.signing.store.password="$KEYSTORE_PASSWORD" \
            -Pandroid.injected.signing.key.alias="$KEY_ALIAS" \
            -Pandroid.injected.signing.key.password="$KEY_PASSWORD"
          cp app/build/outputs/apk/release/app-release.apk "AllRadioTools-${{ steps.tag.outputs.name }}.apk"
          rm -f "$RUNNER_TEMP/release.jks"

      - name: Publier la release
        uses: softprops/action-gh-release@v2
        with:
          tag_name: ${{ steps.tag.outputs.name }}
          target_commitish: ${{ github.sha }}
          name: All Radio Tools ${{ steps.tag.outputs.name }}
          body_path: .github/release-notes/${{ steps.tag.outputs.name }}.md
          files: AllRadioTools-${{ steps.tag.outputs.name }}.apk
          make_latest: true
```

How it runs:

1. **Triggers** (any one of these):
   - (a) Pushing a tag matching `v*`. The `paths` filter does not apply to tag pushes.
   - (b) A push on **any branch** (`'**'`, not only `main`) that changes `.github/release-version`.
   - (c) Running it by hand (Actions → Release → Run workflow). The tag is then read from `.github/release-version` on the chosen branch.
2. **Permissions:** `contents: write`, enough to create the tag and release with the default `GITHUB_TOKEN`.
3. **Signing secrets:**
   - `KEYSTORE_BASE64`: the `.jks` file, base64-encoded.
   - `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
   - The first step fails with an `::error::` if any of them is empty.
4. **Tag:**
   - For a tag push, `github.ref_name`.
   - Otherwise, the content of `.github/release-version` with spaces, `\n` and `\r` stripped. Its current content is `v1.24`.
   - The job fails if `.github/release-notes/<tag>.md` does not exist.
5. **Toolchain:**
   - Temurin JDK 21.
   - The runner's existing SDK. The step finds the newest `cmdline-tools/*/bin/sdkmanager`, accepts the licenses and installs `platforms;android-37.2` and `build-tools;37.0.0`.
   - `gradle/actions/setup-gradle@v4` for caching.
6. **Build:**
   - The keystore is decoded to `$RUNNER_TEMP/release.jks`.
   - `assembleRelease --no-daemon` runs with the four `-Pandroid.injected.signing.*` properties.
   - The APK `app/build/outputs/apk/release/app-release.apk` is copied to **`AllRadioTools-<tag>.apk`**.
   - The keystore file is deleted.
7. **Publish** with `softprops/action-gh-release@v2`:
   - `tag_name` = the tag. `target_commitish` = the commit that triggered the run; the tag is created there if it does not exist.
   - Release title `All Radio Tools <tag>`, body = the whole notes file (`body_path`), the APK attached, `make_latest: true`.
   - A tag that already exists keeps pointing at its old commit. README: "delete the tag first when you publish again".
8. Nothing here bumps `versionCode`/`versionName`. That is a manual step (§1.7).

The in-app updater (`AppUpdater`, repo constant `"ToftMalone/All-Radio-Tools"`):

- It reads `https://api.github.com/repos/<repo>/releases/latest` and `…/releases?per_page=50`.
- It accepts the **first asset whose name ends in `.apk`**, if its `browser_download_url` starts with `https://github.com/<repo>/releases/download/`.
- It skips drafts and prereleases.
- It saves the download locally as `AllRadioTools-<tag>.apk` and installs it through `PackageInstaller` (`InstallResultReceiver`).
- The asset's file name does not matter to the updater, beyond `.apk`.

**Allcast:**

- Change the copy target and `files:` to `Allcast-${{ steps.tag.outputs.name }}.apk` and the title to `Allcast ${{ steps.tag.outputs.name }}`.
- Change the updater's repo constant, the local download name and the `User-Agent` string `AllRadioTools/<version>`.
- The CI comments are in French. Keep them, or translate them; the studio writes French comments in YAML and English comments in Kotlin.
- Generate a new upload keystore, for example: `keytool -genkeypair -v -keystore allcast.jks -alias allcast -keyalg RSA -keysize 4096 -validity 10000`.
- Store `base64 -w0 allcast.jks` as `KEYSTORE_BASE64`.
- **Never commit the `.jks`.**

### 3.2 `.github/release-version`

One line: `v1.24`. It holds the tag that the next push of this file publishes. CLAUDE.md: "Never change
`.github/release-version` or publish a release unless explicitly asked." Changing this file on **any** branch publishes a release.

### 3.3 Release notes: `.github/release-notes/vX.Y.md`

There is one file per tag. The name must equal the tag: `v1.22.1.md`, `v1.23.md`, `v1.24.md`. The format comes from `CLAUDE.md`:

- English first. Then the French in an HTML comment: `<!-- fr` on its own line, the French notes, then `-->`. GitHub
  hides the comment, so the release page shows English.
- Three sections, always in this order. Leave out an empty one.
  - EN: `### ✨ New`, `### 🐛 Bug fixes`, `### 🧰 Other`
  - FR: `### ✨ Nouveautés`, `### 🐛 Résolutions de bugs`, `### 🧰 Autres`
- One emoji at the start of every point, nested points included. A nested point starts with two spaces: `  - `.
- List only what is in the released APK. A change pushed after the release goes in the next version's notes.
- The older `v0.1.md` predates the convention. It is the single French line `Première version beta`, with no sections.
  The parser copes with that (one untitled section).

Shape of the recent notes (v1.24):

```markdown
### ✨ New
- 🕵️ Unknown Wi-Fi networks audit, in Wi-Fi security: …
  - 💯 A score out of 100 per network: …
- 🚗 The Wi-Fi + Bluetooth pair has its own dashboard
  - 📊 …

<!-- fr
### ✨ Nouveautés
- 🕵️ Audit des réseaux Wi-Fi inconnus, dans la sécurité Wi-Fi : …
  - 💯 …
-->
```

(v1.23 has all three sections; v1.22.1 has New and Bug fixes.) The French notes use a plain space before `:`, not an NBSP.

How the app uses them:

- `localizedNotes(body, language)`.
  - Regex: `<!--\s*([A-Za-z]{2,3}(?:-[A-Za-z0-9]+)?)[ \t]*\r?\n(.*?)-->` with `DOT_MATCHES_ALL`.
  - It returns the block whose code (before `-`) matches the phone language. Otherwise it returns the body with every comment block removed, which is the English.
  - More languages can be added as more `<!-- xx` blocks.
- `ui.changelogSections(notes)` (`ui/UpdateBanner.kt`) turns the notes into `internal data class ChangelogSection(val title: String?, val items: List<ChangelogItem>)`, with `ChangelogItem(val text: String, val sub: Boolean = false)`:
  - `### ` headings become titles.
  - `- ` becomes an item. `  - ` becomes an item with `sub = true`.
  - A continuation line is joined to the previous item.
  - `**bold**` and backticks are stripped.
  - Text without headings gives one section with `title = null`. An empty text gives an empty list.
- The update banner and the Changelog page (`Page.Changelog`) show them. The changelog is read live from the GitHub
  releases API, so the notes in the repo reach users only through the published release bodies.

### 3.4 `.github/workflows/release-notes.yml` (verbatim)

```yaml
name: Release notes

# Recopie les notes de .github/release-notes/vX.md dans la release GitHub vX déjà publiée, quand elles changent.
on:
  push:
    branches: ['main']
    paths: ['.github/release-notes/**']
  workflow_dispatch:

permissions:
  contents: write

jobs:
  sync:
    runs-on: ubuntu-latest
    env:
      GH_TOKEN: ${{ github.token }}
    steps:
      - uses: actions/checkout@v4

      - name: Mettre à jour les releases
        run: |
          for f in .github/release-notes/v*.md; do
            t="$(basename "$f" .md)"
            if gh release view "$t" > /dev/null 2>&1; then
              gh release edit "$t" --notes-file "$f" > /dev/null && echo "$t mise à jour"
            fi
          done
```

It runs on a push to `main` that touches any notes file, or by hand. For **every** `v*.md` whose release already
exists, it overwrites that release's body with the file. A notes file without a release is skipped, so writing the
next version's notes early is harmless. Editing notes after a release therefore updates GitHub and the in-app changelog.
Copy it unchanged for Allcast.

---

## 4. `CLAUDE.md` (port)

The whole ART `CLAUDE.md` is the "Release notes" section above, under `# All Radio Tools`, plus an example. For Allcast,
copy it with `# Allcast` and Allcast examples. Keep the rule "Never change `.github/release-version` or publish a release
unless explicitly asked". The ART example bullets are radio-specific ("🔌 PlutoSDR not recognised…"). Use, for example:

```markdown
### ✨ New
- 📺 Cast to DLNA TVs

### 🐛 Bug fixes
- 🔌 AirPlay: the PIN screen no longer closes by itself

### 🧰 Other
- 🎬 Smoother Cast button

<!-- fr
### ✨ Nouveautés
- 📺 Diffusion vers les TV DLNA

### 🐛 Résolutions de bugs
- 🔌 AirPlay : l’écran du code PIN ne se ferme plus tout seul

### 🧰 Autres
- 🎬 Bouton Diffuser plus fluide
-->
```

---

## 5. Tests

### 5.1 Layout and wiring

- Everything is under `app/src/test/java/com/allnetworktools/` (about 160 files). There is **no `androidTest`**.
- Test fixtures are in `app/src/test/resources/` (`gnss.tle`, `anfr_*.json`, recordings). Tests load them with `FakeApp::class.java.classLoader!!.getResource("gnss.tle")`.
- Gradle passes `screenshots.dir`, `ant.strings` and `-Duser.language=fr -Duser.country=FR` (§1.6).
- Robolectric is configured **per class** through `@Config`. There is no `robolectric.properties`.

### 5.2 `FakeApp.kt`: fake application and scenario switches

How production code is wired so that tests can override it. `AntApplication` is `open`, and each repository is an
`open val … by lazy`:

```kotlin
open class AntApplication : Application() {
    override fun onCreate() { super.onCreate(); com.allnetworktools.util.Res.context = this; … }
    open val settings by lazy { SettingsRepository(this) }
    open val permissions by lazy { PermissionsRepository(this) }
    open val radios by lazy { RadiosRepository(this) }
    open val wifi by lazy { WifiRepository(this) }
    …
    open val updater by lazy { com.allnetworktools.update.AppUpdater(this, BuildConfig.VERSION_NAME) }
}
```

Repositories are `open class`es with `open` flows and functions. `MainViewModel(app)` reads them all from
`getApplication<AntApplication>()`. There is no DI framework.

`FakeApp : AntApplication()` overrides `permissions`, `radios`, `wifi`, `bluetooth`, `cell`, `nfc`, `gnss`, `tles`,
`towers`, `updater`, `sdr` and `wifiDirect`. Each is an anonymous subclass that returns `flowOf(…)` of fixed French
sample data: networks `Freebox-7A2C`, a Chromecast `"Chromecast Salon"` with `_googlecast._tcp`, an
`lgwebostv.lan` with `_airplay._tcp`…. `settings` is **not** faked; the real DataStore runs under Robolectric.

Key pieces:

- **`object Scenario`**: switches that the fakes read. Tests set them **before** creating the ViewModel:
  - `var airplane`, `gnssDenied`, `throttled`, `bleEmpty`, `bleExtras`, `bleLeaks`, `evilTwin`, `wifiTips`, `dualRadio`, `onWifi = true`, `updateChecks`
  - `val sdrDevice = MutableStateFlow<SdrDevice?>(SdrDevice("HackRF One", null))`
  - **Started flags** `wifiStarted`, `bleStarted`, `cellStarted`, `gnssStarted`. Fake flows set them with
    `.onStart { Scenario.wifiStarted = true }`, so a test can assert that a screen does **not** start a measurement
    (`homeStartsNoMeasurement`).
- Fake permissions: `PermissionSnapshot(PermGroup.entries.toSet() - (if (Scenario.gnssDenied) setOf(PermGroup.Location) else emptySet()))`, and `refresh() = Unit`.
- Fake updater:
  - `object : AppUpdater(this@FakeApp, "0.1")` with `check()` counting `Scenario.updateChecks++`.
  - `releases()` returns three fixed `ReleaseNote`s, used by the changelog screenshot.
  - So no test touches the network.
- `object FakeData` holds shared samples: `lan` (`LanDevice` list), `hops`, `ports`.
- The update dialog is driven by `vm.updater.offerForTest(UpdateInfo(...))` (see `ScreenshotTest.updateDialog`).

**Allcast port** (`app/src/test/java/<pkg>/FakeApp.kt`):

- Make `AllcastApplication` `open`, with `open val settings, permissions, network (Wi-Fi state + local IP + SSID),
  discovery (per-protocol device flows), sessions (cast session state), media (gallery), updater`.
- In `FakeApp`, return French sample TVs that match the mockups (names from the spec, e.g. Salon / Chambre TVs per protocol).
- `Scenario`:
  - `wifiOff` (→ `Etat-wifi`), `noDevices` (→ `Etat-aucun-appareil`), `connectionLost` (→ `Etat-connexion-perdue`), `protectedContent` (→ `Etat-contenu-protege`), `pinRequired` (→ `Connexion-PIN`).
  - Started flags `discoveryStarted` and `castStarted`, to assert that Home and Onboarding never start a cast.
  - Reset all of them in `@After`.
- Keep the fake updater exactly as it is.
- Drop every SDR, GNSS, cell, NFC, TLE, tower and BLE fake.
- Reuse ART's `Mdns`/`Ssdp` parsers for discovery (`data/net/LanProtocols.kt`, `Ssdp.kt`). `LanDiscoveryTest` already
  tests a `_googlecast._tcp` answer (`fn=` name, SRV port 8009) and SSDP `urn:dial-multiscreen-org:service:dial:1`
  → `_upnp-media`. Port those tests with the parsers.

### 5.3 `ScreenshotTest.kt`: Robolectric + Compose screenshots (French)

Class header (verbatim):

```kotlin
/**
 * Renders the main screens with fake data into build/screenshots for visual review.
 * Run with: ./gradlew :app:testDebugUnitTest --tests '*ScreenshotTest*'
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w412dp-h915dp-xxhdpi", application = FakeApp::class)
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
```

- `GraphicsMode.NATIVE` is what makes Robolectric draw real pixels.
- `sdk = [35]`: ART pins tests to API 35 while compiling against 37.2. Keep it until a Robolectric release supports newer SDKs.
- Qualifiers `fr-w412dp-h915dp-xxhdpi`: French resources, a 412×915 dp screen at 3×, so PNGs are **1236×2745 px**.
- There is no golden comparison. The PNGs are for **visual review only**. Some tests add real assertions (below).

**The `shot` helper** (verbatim, the core of the approach):

```kotlin
private fun shot(name: String, dark: Boolean = false, onboarding: Boolean = false, nav: NavState = NavState(), scrollTo: Int = 0, setup: (MainViewModel) -> Unit = {}) {
    runBlocking {
        app.settings.setTheme(if (dark) ThemeMode.Dark else ThemeMode.Light)
        app.settings.setOnboardingDone(!onboarding)
    }
    val vm = MainViewModel(app)
    vm.navigate { nav }
    setup(vm)
    compose.mainClock.autoAdvance = false
    compose.setContent { AntApp(vm) }
    repeat(30) {
        compose.mainClock.advanceTimeBy(100)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    if (scrollTo > 0) {
        compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange)).onFirst()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { it(0f, scrollTo.toFloat()) }
        repeat(10) {
            compose.mainClock.advanceTimeBy(100)
            org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }
    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
    val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
    File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}
```

Details that matter:

- **The theme is set through the real settings repository** (`setTheme(ThemeMode.Light/Dark)`), never the system dark
  mode. Light is the default for shots. Onboarding is shown only when `onboarding = true` (`setOnboardingDone(!onboarding)`).
- Navigation runs through the ViewModel: `vm.navigate { NavState(network, page) }`.
  - `NavState(network: Network? = null, page: Page = Page.Home)`.
  - `Page` = `Home | Dashboard | Tools | ToolPage(tool, arg: String? = null) | Settings | Changelog`.
- State is injected **directly into controllers** in `setup`, before `setContent`: `vm.tools.<tool>.setForTest(...)` or
  public mutable fields such as `phase = Phase.Results`. Production controllers expose `setForTest` functions for this.
- **The clock is driven by hand.** `autoAdvance = false`, then 30 × (advance 100 ms + idle the main looper 100 ms), so
  3 s of animations settle. Infinite animations would otherwise block idling.
- **Scrolling:** find the first node with `VerticalScrollAxisRange`, send the `ScrollBy` semantics action
  (`scrollTo` px), then 10 more frames.
- **Capture:** `compose.onRoot().captureToImage().asAndroidBitmap()`, saved as PNG at quality 100 to
  `$screenshots.dir/<name>.png` (= `app/build/screenshots/`).
- **Dialogs and full-screen windows are not captured** ("the test capture does not draw full-screen dialog windows").
  Tests compose the dialog's content directly inside the theme instead:
  ```kotlin
  compose.setContent {
      com.allnetworktools.ui.theme.AntTheme(com.allnetworktools.data.AppSettings()) {
          com.allnetworktools.ui.theme.ProvideAccent(Network.WifiBt) {
              Box(Modifier.background(com.allnetworktools.ui.theme.cs.surface)) { HiddenCamScreen(...) }
          }
      }
  }
  ```
  This applies to `hiddenCam`, `lanTargetForm`, `toolSearchScreen` (`ToolSearchContent(..., initialQuery = "sdr av")`) and `trackerArtGallery`.
  It is also the way to shoot **single components** (a gallery of every `TrackerBadge` on light, red and dark tiles).
- **Interaction tests reuse the same rig.**
  - `homePairing` clicks `onNodeWithText("Wi-Fi")`, then `onNodeWithTag("pair_plus")`, and asserts `vm.nav.value.network`.
  - `toolSearch` clicks `onNodeWithContentDescription("Chercher un outil")` and types `"ping"`.
  - `skyMapZoomed` double-taps `hasTestTag("globe")`.
  - Mid-test PNGs are written with the same three-line capture code.
- **Logic asserted in screenshot tests:**
  - `homeStartsNoMeasurement`, `bluetoothDashboardStartsOnlyBluetooth` and `toolsPageStartsOnlyItsNetwork` assert the `Scenario.*Started` flags.
  - `lanTargetForm` asserts French texts with `onNodeWithText("510 adresses à analyser").assertExists()`.
  - `censorResultsArriveWhileShown` is a crash regression test. It mutates a list with `compose.runOnUiThread { … }` between frames.
- **`@After fun reset()`** puts every `Scenario` switch back. Robolectric reuses the sandbox, and `object` state survives
  between tests in it.
- Global singletons that tests set (`SdrSettings.kind`, `TxSettings`, `RxTxMemory`, `GlassesGuard`, `CellWatchHub`)
  are restored in `try/finally`.
- **Non-Compose renders:** `pdfReports` and `bleAuditPdf` draw PDF pages as bitmaps
  (`AuditReport.pages(blocks)`) to `java.io.File("build/screenshots")`. That path is relative to the test working
  directory, which is the module dir, so it also lands in `app/build/screenshots`.
- **Naming:** short sortable prefixes: `01_onboarding`, `02_home`, `03_home_wifi_selected`, `10_wifi_dashboard`,
  `20_bt_dashboard`, `30_cell…`, `40_gnss…`, `50_settings`, `51_settings_dark`, `52_changelog`, `Z9_update_dialog`…
  Dark variants are separate tests (`dark = true`).
- Fake data is French and realistic (Freebox, Livebox, "iPhone de Marie"), so layouts are checked against the longer French texts.

### 5.4 `ScreenshotEnglishTest.kt`

The same rig with `@Config(sdk = [35], qualifiers = "en-w412dp-h915dp-xxhdpi", application = FakeApp::class)`.
Its `shot(name, nav, setup)` always sets onboarding done and never touches the theme. It writes to
`File(System.getProperty("screenshots.dir") ?: "build/screenshots", "en")` → `app/build/screenshots/en/`. KDoc: "A few
screens in English (the default language of the resources), to check the translation fits." It covers 14 screens
(home, dashboards, tools pages, settings, speed results…).

### 5.5 `SplashScreenTest.kt` (`qualifiers = "w412dp-h915dp-xxhdpi"`, NATIVE graphics)

1. `iconStartsBareAndEndsOnTheLauncherIcon`:
   - Renders `R.drawable.splash_icon` (an `AnimatedVectorDrawable`) into 630×630 bitmaps.
   - Frame by frame: `ShadowChoreographer.setPaused(true)`, `setFrameDelay(16 ms)`, and `idle()` in 16 ms steps.
   - Checks, inside the visible circle (`radius = SIZE/3 − 3`, per-channel tolerance 4):
     - The first frame equals the bare `R.color.ic_launcher_bg` (plum `#8C4A5A`).
     - At 500 ms the drawing has changed but is not finished (>1000 px differ from bare, >200 px differ from the icon).
     - At 1200 ms it matches the launcher foreground (<20 px differ).
2. `exitWaitsForTheIconThenFadesItWithTheScreen`:
   - Builds a `SplashScreenView` by reflection, with a `SurfaceView` icon and fields `mIconView`, `mSurfaceView`,
     `mBrandingImageView`, `mIconAnimationStart` (now − 400 ms) and `mIconAnimationDuration` (1000 ms).
   - Calls the app's `internal fun leaveSplashScreen(splash: SplashScreenView, host: View)` (`MainActivity.kt`), with `SPLASH_ICON_GROWTH = 0.15f`.
   - Asserts:
     - Nothing moves for the 600 ms left of the icon animation.
     - Then `icon.alpha == splash.alpha` on every frame, and the icon scale is > 1 while alpha is in 0.2..0.8.
     - The fade takes at least 10 frames.
     - The view ends `GONE` with `icon.scaleX == 1 + SPLASH_ICON_GROWTH`.

Allcast: port it unchanged once `splash_icon.xml` (cast glyph assembling) and `leaveSplashScreen` are ported. See `theme.md` §7.4.

### 5.6 Plain JVM tests and the string fallback

`DiscoveryLogicTest` and `CsvTest` are plain JUnit 4 tests, with no runner annotation.

- `DiscoveryLogicTest` parses Whois answers. It asserts `shortDate(r.expires!!) == "14/09/2028"`, which relies on the fr_FR JVM locale.
- `CsvTest` checks `Csv.guard()`, which neutralises formulas (`=`, `+`, `-`, `@`, tab → prefixed with `'`) and leaves numbers alone.

When the code under test calls `S(R.string.x)`, `Res` has no Android context in these tests. It then loads texts from
the XML files in the folder named by the `ant.strings` property (`values-fr`):

```kotlin
object Res {
    @Volatile var context: Context? = null   // set in Application.onCreate
    fun string(@StringRes id: Int, args: Array<out Any?>): String  // context → getString, else fallback map
    fun plural(@PluralsRes id: Int, count: Int, args: Array<out Any?>): String
    // fallback: R.string/R.plurals field names (reflection) ↔ <string>/<plurals> in $ant.strings/*.xml, Android escapes undone
    // plural rule in the fallback: French "one" for count <= 1, English for count == 1, else "other"
}
```

Allcast:

- Keep this, so logic tests read real French sentences.
- Port `CsvTest` only if Allcast exports CSV. It does not appear to.
- `DiscoveryLogicTest` (Whois) is radio/network-tool specific. **Drop** it, and write Allcast logic tests in the same style (SSDP/mDNS parsing, protocol priority ordering, DLNA DIDL-Lite building).

### 5.7 `UpdaterTest.kt` (port almost verbatim)

`@RunWith(RobolectricTestRunner::class) @Config(sdk = [35], qualifiers = "fr")`, with
`AppUpdater(ApplicationProvider.getApplicationContext(), "0.1")`.

- `isNewerVersion`: `v0.2 > 0.1`, `v0.10 > 0.9`, `1.0 > 0.9.9`; not `v0.1 vs 0.1`, not `v0.1 vs 0.2`, not `v0.1.0 vs 0.1`.
- `parseReleases(json)`:
  - Drops drafts and sorts newest first (`v0.10.0, v0.9.3, v0.9.2`).
  - `ui.settings.releaseDate("2026-10-04T11:43:26Z") == "4 octobre 2026"`.
- `parse(release("v0.2"))`:
  - `version "0.2"`, `sha256 "abc123"` (taken from the asset `digest` `"sha256:abc123"`), `sizeBytes 4096`.
  - Returns null for an older tag, a prerelease, a foreign download URL, or a non-APK asset.
- `localizedNotes`: `fr` → the French block. `en`/`de` → the English. A body without a block → the body.
- `changelogSections` (see §3.3).

Allcast:

- Change the asset helper default `"AllNetworkTools-$tag.apk"` → `"Allcast-$tag.apk"` (the ART test still uses the old name; only `.apk` matters).
- Change the URL to `https://github.com/<owner>/<allcast-repo>/releases/download/$tag/$asset`.

### 5.8 Allcast screenshot suite (recommended mapping)

- Use `@Config(sdk = [35], qualifiers = "fr-w390dp-h844dp-xxhdpi", application = FakeApp::class)`. 390×844 is the
  mockup root size in the spec. **Name each PNG after its mockup**, so pairs can be compared:
  - `Onboarding-1`, `-2`, `-3`, `Main`, `Accueil-selection`, `Recherche`, `Connexion`, `Connexion-PIN`, `Ajout-IP`
  - `Session`, `Session-infos`, `Lecteur`, `Medias`, `Ecran`, `Miracast`, `Navigateur`, `Notification`, `Reglages`
  - `Etat-wifi`, `Etat-aucun-appareil`, `Etat-connexion-perdue`, `Etat-contenu-protege`
  - Each one with a `-sombre` twin (`dark = true`). `Fondations` is a token board; render it as a component gallery like `trackerArtGallery`.
- `Notification` is not a Compose screen. Shoot its layout as a component, or skip it.
- Dialog and sheet screens (`Ajout-IP`, the PIN entry if it is a dialog) must be composed directly (§5.3).
- Add an `en` twin class for a handful of screens, as ART does.

---

## 6. Strings and languages

- **Default = English.** `app/src/main/res/values/strings.xml` is English.
  - `res/resources.properties` says `unqualifiedResLocale=en-US`.
  - README: "English is the default language (`app/src/main/res/values/strings.xml`); each translation lives in its own folder, such as `values-fr/`. Every text the app shows goes through these files, including plurals."
- **French = `values-fr/strings.xml`.**
- ART also ships `ar cs de es hi in it ja ko nl pl pt ro ru sv th tr uk vi zh-rCN` (21 translations, "22 languages").
  For Allcast: **`values/` (English) + `values-fr/` only**. With `generateLocaleConfig`, Android 13+ then lists
  English and French in the per-app language setting.
- There is no in-app language picker. The app follows the system or per-app locale. The process start locale is kept
  in `AntApplication.startLocale`, and a language change recreates the activity (hence the lint ignores, §6.1).
- Size: 4057 `<string>` + 211 `<plurals>` in `values/`. `values-fr/` has 4035 strings, because the 22 `translatable="false"` ones are not repeated, and the same 211 plurals. There is no `<string-array>`.
- **File header** (both files): `<?xml version="1.0" encoding="utf-8"?>` then `<resources xmlns:tools="http://schemas.android.com/tools">`. One flat file per language, with no per-feature split.
- **Value style:** every translatable value is wrapped in **double quotes**: `<string name="identifier">"Identifier"</string>`.
  - Inside quotes, leading and trailing spaces survive and `'` needs no escape. The French file mixes `d'appareil` and `d\'échantillons`; both work.
  - `&amp;` is used for `&`. Newlines are `\n`.
  - `app_name` is unquoted and non-translatable: `<string name="app_name" translatable="false">All Radio Tools</string>`.
- **Names:** snake_case of the English text (`static_random_fixed_until_the_device`, `resolvable_private_changes_every_15_min`).
  - A `_2` suffix marks a duplicate English text with a different meaning or French (`tv_media` / `tv_media_2`, French "TV & média" / "TV & médias").
  - `n_` prefixes names that would start with a digit (`n_16_bit_uuids`). `p_` prefixes plurals (`p_permissions`, `p_networks`, `p_devices`).
  - Newer features use a feature prefix (`da_…` devices audit, `prop_…` propagation, `sig_name_…`).
  - Allcast: use **screen prefixes** (`onb_`, `main_`, `conn_`, `session_`, `player_`, `media_`, `browser_`, `settings_`, `state_`, `notif_`) rather than English-derived names. Strings will be written from the spec, not extracted from code.
- **Placeholders:** positional `%1$s`, `%2$d`. 28 strings carry `formatted="false"` because they use non-positional hex formats such as `"Manufacturer 0x%04X"`. Keep the same attribute in both languages.
- `translatable="false"`: `app_name` and proper names or acronyms (`"DAB+"`, `"ACARS"`, `"Zigbee / 802.15.4"`). Allcast:
  `app_name` ("Allcast"), and maybe `"Google Cast"`, `"AirPlay"`, `"Miracast"`, `"DLNA"`.
- **Plurals:**
  - English: `one` / `other`.
  - French: **`one` / `other` / `many`**. `many` is CLDR's French form for large round numbers (1 000 000 de…); give it the same text as `other`.
  - French `one` also covers 0 ("0 appareil"), on purpose. That is why lint `ImpliedQuantity` is ignored.
  ```xml
  <plurals name="p_networks">            <!-- values-fr -->
      <item quantity="one">"réseau"</item>
      <item quantity="other">"réseaux"</item>
      <item quantity="many">"réseaux"</item>
  </plurals>
  ```
- **Access from code:** `S(R.string.x, args…)` / plural helpers in `util/Strings.kt` go through `Res.context`, so data-layer labels translate too. The JVM-test fallback is described in §5.6.
- **French typography (difference for Allcast):**
  - ART's French uses **plain spaces** before `:`/`?` and inside `« »`, and ASCII `'`. There are 0 U+00A0 and 0 U+2019 in `values-fr`.
  - The Allcast spec says French strings are verbatim, with **U+00A0 before `! ? : »` and after `«`**, **U+2019 `’`**, `–` U+2013, `·` U+00B7 and `…` U+2026, and no U+202F.
  - In XML write ` ` (or the literal character) inside the quotes. Do **not** copy ART's ASCII habits into Allcast's `values-fr`.
- **Debug name:** `app/src/debug/res/values/strings.xml` (verbatim):
  ```xml
  <?xml version="1.0" encoding="utf-8"?>
  <resources>
      <string name="app_name">All Radio Tools Debug</string>
  </resources>
  ```
  Allcast: `Allcast Debug`. The `preview` build type reuses it.

### 6.1 Lint: `app/lint.xml` (verbatim, copy as is)

```xml
<?xml version="1.0" encoding="UTF-8"?>
<lint>
    <!-- A language change recreates the activity, so reading the locale once per composition is enough. -->
    <issue id="NonObservableLocale" severity="ignore" />
    <issue id="ConstantLocale" severity="ignore" />
    <!-- French "one" covers 0 and 1 on purpose: "0 appareil", "1 appareil". -->
    <issue id="ImpliedQuantity" severity="ignore" />
</lint>
```

AGP picks up `app/lint.xml` automatically. There is no `lint { }` block in Gradle. Run it with `./gradlew :app:lintDebug`.
It is not part of CI.

---

## 7. ProGuard / R8

- `app/proguard-rules.pro` is **empty** (0 bytes). Release and preview use
  `getDefaultProguardFile("proguard-android-optimize.txt")` with `isMinifyEnabled = true` and `isShrinkResources = true`
  (R8 full mode, the AGP 9 default).
- No rule is needed in ART because:
  - JSON is parsed by hand with `org.json`, so no reflection serializers.
  - Libraries bring their own consumer rules.
  - The reflection in `Res.loadFallback` (`R.string::class.java.fields`) runs only in unit tests.
- So there are **no ART rules worth keeping**. Start Allcast with an empty file too, and add rules only for what Allcast adds:
  - The Google Cast framework instantiates the class named in the manifest meta-data
    `com.google.android.gms.cast.framework.OPTIONS_PROVIDER_CLASS_NAME` by reflection. If R8 strips or renames it, add
    `-keep class * implements com.google.android.gms.cast.framework.OptionsProvider { <init>(); }`, and check a release
    build casts.
  - JNI codecs or native libraries: keep their `native` methods.
  - kotlinx.serialization, if used: its standard rules.
  - Resources looked up by name (`getIdentifier`), e.g. raw HTML/JS for the browser mode, are stripped by
    `isShrinkResources`. Keep them with `res/raw/keep.xml` (`tools:keep="@raw/…"`), or reference them through `R.raw.*`.
- Always try `./gradlew :app:assemblePreview` on a device before tagging. That is the use of the `preview` build type.

---

## 8. Manifest

### 8.1 ART `app/src/main/AndroidManifest.xml` (verbatim)

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-feature android:name="android.hardware.wifi" android:required="false" />
    <uses-feature android:name="android.hardware.bluetooth_le" android:required="false" />
    <uses-feature android:name="android.hardware.telephony" android:required="false" />
    <uses-feature android:name="android.hardware.location.gps" android:required="false" />
    <uses-feature android:name="android.hardware.sensor.compass" android:required="false" />
    <uses-feature android:name="android.hardware.usb.host" android:required="false" />

    <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <!-- The mobile network audit brings mobile data up to test the carrier while Wi-Fi stays on. -->
    <uses-permission android:name="android.permission.CHANGE_NETWORK_STATE" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
    <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
        android:usesPermissionFlags="neverForLocation"
        tools:targetApi="33" />
    <!-- Android 17: direct access to devices on the local network (LAN scan, UPnP, Bonjour, ping…). -->
    <uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
    <uses-permission android:name="android.permission.BLUETOOTH_SCAN" />
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
    <uses-permission android:name="android.permission.READ_PHONE_STATE" />
    <!-- Push-to-talk over the SDR's transmitter (amateur radio licence holders). -->
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
    <uses-permission android:name="android.permission.VIBRATE" />
    <uses-permission android:name="android.permission.NFC" />
    <uses-feature android:name="android.hardware.nfc" android:required="false" />
    <!-- Handover journal: keeps watching the serving cell while the app is closed, until stopped. -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <!-- Tracker guard: keeps listening for tracker tags while the app is closed, until stopped. -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-feature android:name="android.hardware.microphone" android:required="false" />
    <!-- Coverage map: AR tracking is optional, the step counter works without it. -->
    <uses-permission android:name="android.permission.CAMERA" />
    <uses-feature android:name="android.hardware.camera" android:required="false" />
    <uses-feature android:name="android.hardware.camera.ar" android:required="false" />

    <!-- Plain HTTP is allowed: the audits read routers, cameras and home automation panels on the local network over
         HTTP (UPnP, open panels), and the mobile network audit sends one plain HTTP request to see what the carrier adds. -->
    <application
        android:name=".AntApplication"
        android:allowBackup="false"
        android:usesCleartextTraffic="true"
        android:enableOnBackInvokedCallback="true"
        tools:targetApi="33"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:roundIcon="@mipmap/ic_launcher"
        android:supportsRtl="true"
        android:theme="@style/Theme.AllNetworkTools">
        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:launchMode="singleTop"
            android:windowSoftInputMode="adjustResize">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
            <intent-filter>
                <action android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED" />
            </intent-filter>
            <meta-data
                android:name="android.hardware.usb.action.USB_DEVICE_ATTACHED"
                android:resource="@xml/usb_devices" />
        </activity>

        <service android:name=".data.HandoverService"            android:exported="false" android:foregroundServiceType="location" />
        <service android:name=".data.GlassesGuardService"        android:exported="false" android:foregroundServiceType="connectedDevice" />
        <service android:name=".data.DriveTestService"           android:exported="false" android:foregroundServiceType="location" />
        <service android:name=".data.CellWatchService"           android:exported="false" android:foregroundServiceType="location" />

        <!-- Shares the debug journal as a file (a copy kept in the cache folder). -->
        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="${applicationId}.files"
            android:exported="false"
            android:grantUriPermissions="true">
            <meta-data
                android:name="android.support.FILE_PROVIDER_PATHS"
                android:resource="@xml/file_paths" />
        </provider>
        <service android:name=".data.remoteid.RemoteIdService"   android:exported="false" android:foregroundServiceType="connectedDevice" />
        <service android:name=".data.sdr.SdrSessionService"      android:exported="false" android:foregroundServiceType="connectedDevice" />
        <service android:name=".data.WardriveService"            android:exported="false" android:foregroundServiceType="location" />

        <receiver
            android:name=".update.InstallResultReceiver"
            android:exported="false" />
        <meta-data android:name="com.google.ar.core" android:value="optional" />
    </application>
</manifest>
```

The services are compacted onto one line each here. In the file each `<service>` spans 4 lines, and there are stray
blank lines where a service was removed.

### 8.2 Conventions to keep

- **Every hardware `uses-feature` has `required="false"`.** The app installs anywhere, and a missing radio greys out its card at runtime.
- **Every non-obvious permission has an XML comment** saying which feature needs it and why, in English.
- `NEARBY_WIFI_DEVICES` carries `android:usesPermissionFlags="neverForLocation"` and `tools:targetApi="33"`.
- `ACCESS_LOCAL_NETWORK` (Android 17) is declared for LAN, UPnP and Bonjour. Allcast needs it (the "Réseau local" row of Onboarding-2).
- `<application>` attributes:
  - `allowBackup="false"`, `usesCleartextTraffic="true"` (with a comment explaining why), `enableOnBackInvokedCallback="true"` (predictive back) with `tools:targetApi="33"`, `supportsRtl="true"`.
  - `icon` and `roundIcon` both `@mipmap/ic_launcher`, an adaptive icon with a `monochrome` layer.
  - `theme` is a platform `Theme.Material(.Light).NoActionBar` style. It carries the window background, the splash attributes and transparent bars (see `theme.md`).
- A single activity, `exported="true"`, `launchMode="singleTop"`, `windowSoftInputMode="adjustResize"`. Compose draws everything.
- **Foreground services:**
  - One `<service>` per long-running job, `exported="false"`, each with an explicit `android:foregroundServiceType`.
  - Each type has its matching `FOREGROUND_SERVICE_<TYPE>` permission, plus `FOREGROUND_SERVICE`, `POST_NOTIFICATIONS` and `WAKE_LOCK`.
  - ART uses `location` (handover, drive test, cell watch, wardrive) and `connectedDevice` (glasses guard, Remote ID, SDR session).
- **FileProvider:** authority `${applicationId}.files`, so it works with the `.debug` suffix. Code side: `FileProvider.getUriForFile(context, context.packageName + ".files", file)`.
  `res/xml/file_paths.xml` (verbatim):
  ```xml
  <?xml version="1.0" encoding="utf-8"?>
  <paths>
      <cache-path name="share" path="share/" />
  </paths>
  ```
  It is used to share the debug log, a copy in `cacheDir/share/`.
- **In-app updater:** `REQUEST_INSTALL_PACKAGES` plus `<receiver android:name=".update.InstallResultReceiver" android:exported="false"/>`, which receives the `PackageInstaller` status.
- **Locale config:** there is no `android:localeConfig` in the source manifest. AGP generates and injects it (`generateLocaleConfig = true` + `resources.properties`).

### 8.3 Radio-specific manifest parts to drop

- Features: `bluetooth_le`, `telephony`, `location.gps`, `sensor.compass`, `usb.host`, `nfc`, `camera`, `camera.ar`, `microphone`.
- Permissions: `CHANGE_NETWORK_STATE`, `ACCESS_COARSE_LOCATION`, `BLUETOOTH_SCAN`/`CONNECT`, `READ_PHONE_STATE`, `NFC`, `CAMERA`, `FOREGROUND_SERVICE_LOCATION`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` (unless Miracast needs it), and RECORD_AUDIO's radio comment.
- The `USB_DEVICE_ATTACHED` intent filter and meta-data, with `res/xml/usb_devices.xml` (HackRF `0x1d50`/7504 with products 24713, 24651, 52245; PlutoSDR 1110/46707).
- All 7 services.
- `com.google.ar.core` meta-data.

### 8.4 Allcast manifest draft

The pieces below are not in ART; they follow ART's conventions. Decide the open points flagged ⚠.

```xml
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">

    <uses-feature android:name="android.hardware.wifi" android:required="false" />
    <uses-feature android:name="android.hardware.wifi.direct" android:required="false" />

    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <!-- Bonjour (Google Cast, AirPlay) and SSDP (DLNA) discovery listen to multicast on the Wi-Fi. -->
    <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE" />
    <!-- Miracast: Wi-Fi Direct to the TV. -->
    <uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
    <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
        android:usesPermissionFlags="neverForLocation"
        tools:targetApi="33" />
    <!-- Android 17: direct access to the TVs on the local network (discovery, casting). -->
    <uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
    <!-- ⚠ Android 12 needs location for Wi-Fi Direct discovery; any version needs it to read the Wi-Fi name. -->
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" android:maxSdkVersion="32" />
    <!-- Mirroring the screen keeps running with the app closed, until stopped from the notification. -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
    <!-- Casting photos, videos and music: the phone serves the files to the TV while the app is closed. -->
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <!-- "Sound on the TV": the phone's sound is captured with the screen (AudioPlaybackCapture needs it). -->
    <uses-permission android:name="android.permission.RECORD_AUDIO" />
    <!-- ⚠ Media gallery: or the Photo Picker and no permission at all. -->
    <uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
    <uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />
    <uses-permission android:name="android.permission.READ_MEDIA_AUDIO" />
    <uses-permission android:name="android.permission.READ_MEDIA_VISUAL_USER_SELECTED" />
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
    <uses-permission android:name="android.permission.VIBRATE" />

    <!-- Plain HTTP is allowed: DLNA/UPnP TVs are described and driven over HTTP (SOAP), and AirPlay talks HTTP/RTSP. -->
    <application
        android:name=".AllcastApplication"
        android:allowBackup="false"
        android:usesCleartextTraffic="true"
        android:enableOnBackInvokedCallback="true"
        tools:targetApi="33"
        android:icon="@mipmap/ic_launcher"
        android:label="@string/app_name"
        android:roundIcon="@mipmap/ic_launcher"
        android:supportsRtl="true"
        android:theme="@style/Theme.Allcast">
        <activity
            android:name=".MainActivity"
            android:exported="true"
            android:launchMode="singleTop"
            android:windowSoftInputMode="adjustResize">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
            <!-- Optional: "Share → Allcast" from the gallery or a music app. -->
            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <action android:name="android.intent.action.SEND_MULTIPLE" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="image/*" />
                <data android:mimeType="video/*" />
                <data android:mimeType="audio/*" />
            </intent-filter>
        </activity>

        <service android:name=".cast.MirrorService" android:exported="false"
            android:foregroundServiceType="mediaProjection" />
        <service android:name=".cast.MediaCastService" android:exported="false"
            android:foregroundServiceType="mediaPlayback" />

        <!-- Shares the debug journal as a file (a copy kept in the cache folder). -->
        <provider
            android:name="androidx.core.content.FileProvider"
            android:authorities="${applicationId}.files"
            android:exported="false"
            android:grantUriPermissions="true">
            <meta-data
                android:name="android.support.FILE_PROVIDER_PATHS"
                android:resource="@xml/file_paths" />
        </provider>

        <receiver android:name=".update.InstallResultReceiver" android:exported="false" />
    </application>
</manifest>
```

Notes:

- A `mediaProjection` FGS must call `startForeground` **after** the user accepts the capture prompt and before `getMediaProjection`. On Android 14+ the consent token is single-use ("À chaque fois" in Onboarding-2).
- If the Google Cast SDK is used, add its `OPTIONS_PROVIDER_CLASS_NAME` meta-data.
- Copy `res/xml/file_paths.xml` as it is. Drop `usb_devices.xml`.

---

## 9. `res/resources.properties` (verbatim, copy as is)

```
unqualifiedResLocale=en-US
```

`generateLocaleConfig` requires it to know what `values/` is.

---

## 10. `.gitignore` (verbatim)

```
.gradle/
build/
local.properties
.idea/
*.iml
.DS_Store
.kotlin/
captures/
```

Screenshots under `app/build/screenshots` are therefore never committed. Allcast: copy it and add
`*.jks`, `*.keystore` and `/keystore.properties`, since signing happens only in CI. The wrapper jar stays committed.

---

## 11. LICENSE and ADDITIONAL-TERMS

- `LICENSE` is the full **GNU General Public License v3.0** text (674 lines, "Version 3, 29 June 2007").
- README: "free software released under the GNU GPL v3.0… derived versions stay under the same license and publish their source code".
- `ADDITIONAL-TERMS.md` holds the GPL §7(b) attribution terms of **OnAir SDR** (Kristijonas Adomaitis), for the SDR
  decoders ported from OnAir. They require keeping the notices and showing "Based on OnAir by Kristijonas Adomaitis -
  https://on-air.dev" plus a contributors link in the About screen. **This file is radio-only. Do not carry it into
  Allcast**, unless Allcast copies OnAir-derived code, which it should not.
- Allcast reuses ART code, so ship it under GPL-3.0 as well, unless the copyright holder relicenses their own code. See §14 for the Cast SDK caveat.

---

## 12. README.md / README.fr.md structure (port)

Skeleton of the English README (the French one mirrors it, with `README.fr.md` linked both ways):

```
# 📡 All Radio Tools
**Everything that transmits around you, in one Android app.**
<one-paragraph pitch>
> 🌍 Available in 22 languages (it follows the phone's language). Written in Kotlin with Jetpack Compose and Material 3.
>
> 🇫🇷 [Version française](README.fr.md)          (FR file: > 🇬🇧 [English version](README.md))
---
## 📲 Install          1. Download the latest `AllRadioTools-vX.Y.apk` from Releases  2. Allow installs from this source
                       3. Later updates are offered inside the app (compares its version with the latest GitHub release)
                       **Requirements:** Android 12 or later (API 31). The app targets Android 17.
---
## 🧰 Tools            "The home screen offers six networks. Each one has its dashboard, its main tool in the floating
                       dock and a "Tools" page." then ### per network (📶 Wi-Fi, 🔵 Bluetooth, 📱 Mobile network, 🛰️ GNSS,
                       📲 NFC, 📻 SDR, 🚗 Wi-Fi + Bluetooth, 📤 Exports), each with a | Tool | What it does | table
---
## 🔐 Permissions      | Permission | Why | table + a privacy paragraph ("No account, no ads, no trackers. Internet is used for …")
---
## ⚖️ Responsible use  bullet list
---
## 🛠️ Build            the 3 gradlew commands (§2), "You need a recent JDK and the Android SDK (API 37). The `scripts/` folder fetches the fonts…"
### 🌍 Translations    values/ = English default, one folder per translation (values-fr/), plurals included
### 🚀 Publishing a release   3 numbered steps (bump versionCode/versionName; write release-version + notes; run "Release")
                       + secrets list + "Editing a notes file later updates the published release automatically."
---
## 📜 License          GPL v3 (+ OnAir additional terms)
---
## 🙏 Thanks           credits list, ending with "Roboto Flex, Google Sans Flex and Material Symbols for the interface."
---
## ⭐ Star History     star-history.com <picture> block (light/dark sources)
```

Allcast version:

- Title `# 📺 Allcast` (or `📡`).
- A tagline, e.g. "Your phone on the TV, whatever the TV speaks."
- `## 🧰 Protocols` instead of Tools, with one `###` per protocol in accent order: Google Cast, AirPlay, Miracast, DLNA, Web browser. Each gets a `| Feature | What it does |` table.
- Permissions table: local network, notifications, screen capture, sound, media, install apps.
- Responsible use: copyrighted or protected content (`Etat-contenu-protege`), casting on networks you don't own.
- Keep Build, Translations, Publishing a release (with `Allcast-vX.Y.apk`), License and Thanks (fonts line).
- Star History only once the repo is public.
- The language line becomes: "Available in English and French".

ART's FR README has drifted from the EN one. It lacks the `### 🌍 Traductions` section and the sentence on editing notes, and its SDR texts still say "receive only". Update both files in the same commit.

---

## 13. Radio/SDR-specific items to drop (consolidated)

- **Gradle:** the JitPack repo; the `osmdroid`, `usbSerial`, `arcore` and `jsch` versions and libraries.
- **Manifest:** see §8.3. Also `res/xml/usb_devices.xml`.
- **Scripts:**
  - `scripts/build_world.py` (Natural Earth world map → `assets/world/countries.txt`).
  - `scripts/fetch_oui.py` (IEEE OUI → `assets/oui.tsv.gz`). Keep it only if Allcast shows TV makers from MAC prefixes.
  - **Keep `scripts/fetch_fonts.py`**, pointed at Allcast's `Symbols.kt` path.
- **Tests:** every radio, SDR, GNSS, cell, BLE and NFC test (`*Test.kt` other than those named in §5), test resources (`gnss.tle`, `anfr_*.json`, recordings), `SpeedFake`, `GnssFake`, and the `Scenario` fields for them.
- **Docs:**
  - `ADDITIONAL-TERMS.md`, the OnAir and radio credits in Thanks, the transmit and responsible-use texts about radio.
  - CLAUDE.md's PlutoSDR example.
  - The 21 extra translations (Allcast is EN + FR).
- **App code tied to the above:** `TxSettings.init` and `deleteNotificationChannel(...)` cleanup in `AntApplication.onCreate`, and the WiGLE token sealing.

---

## 14. Gotchas

1. **AGP 9 built-in Kotlin.** Do not apply `kotlin-android`. Keep `kotlin { compilerOptions { optIn… } }` at top level.
2. **Material3 alpha pin.** Without `material3 = "1.5.0-alpha29"` outside the BOM, the expressive APIs and the global
   `optIn`s fail to compile.
3. **`versionName` must equal the tag minus `v`**, or the in-app updater misbehaves (§1.7).
4. **Release trigger:** changing `.github/release-version` on **any branch** publishes. Re-releasing an existing tag needs the tag deleted first.
5. **The notes file must exist** as `.github/release-notes/<tag>.md`, or the release job fails. The release-notes workflow overwrites every existing release body with its file on each push to `main` that touches the notes.
6. **The keystore is CI-only.** Locally, `assembleRelease` is unsigned. Use `assemblePreview` for a shrunk build that installs. Losing the Allcast keystore means users cannot update in place.
7. **Robolectric runs `sdk = 35`**, not 37. Use `GraphicsMode.NATIVE`. Use `testDebugUnitTest`, which provides the `ui-test-manifest` `ComponentActivity`.
8. **Screenshots need a manual clock**: `autoAdvance = false` plus the 30 × 100 ms loop with `ShadowLooper.idleMainLooper`. Infinite animations (a spinning dashed ring, the cookie rotation in the spec) never go idle otherwise. Dialogs and popups do not appear in `onRoot().captureToImage()`; compose their content directly.
9. **Reset `Scenario` in `@After`.** Kotlin `object` state leaks between tests in the same Robolectric sandbox.
10. **The JVM tests' default locale is fr_FR** (`-Duser.language=fr -Duser.country=FR`). Expected date and number strings in plain tests are French, and Robolectric tests get French from `qualifiers = "fr"`.
11. **French typography:** ART's `values-fr` uses ASCII spaces and apostrophes, but the Allcast spec requires U+00A0 and U+2019. Don't copy ART's style there.
12. **French plurals need `many`**, set to the same text as `other`. Keep the `ImpliedQuantity` lint ignore, because `one` covers 0 in French.
13. **Cleartext:** DLNA/UPnP control and description fetches are plain HTTP, so keep `usesCleartextTraffic="true"` with its comment, or use a network security config that allows cleartext only on the LAN.
14. **Wi-Fi name ("Maison" in the spec) needs location permission** on every Android version, plus location on. The spec lists only 3 accesses (local network, notifications, screen capture). Either drop the SSID or add a location row.
15. **Miracast:** Android does not let normal apps use the system Wi-Fi Display source (`CONFIGURE_WIFI_DISPLAY` is a system permission). Allcast must implement a WFD source over Wi-Fi Direct + RTSP itself, or hand off to `Settings.ACTION_CAST_SETTINGS`. Decide this before writing the manifest.
16. **Google Cast SDK licence:** `play-services-cast-framework` is proprietary. Linking it into a GPL-3.0 app needs a linking exception from the copyright holder, or a self-implemented CASTV2 (TLS on 8009, protobuf) sender. ART's own Cast support is discovery only (`_googlecast._tcp` mDNS, port 8009 in `LanDiscoveryTest`).
17. **APK naming** is cosmetic for the updater (any `*.apk` asset from the repo's own `releases/download/` URL is accepted). The repo constant in `AppUpdater` is what must change, or Allcast would update itself from the All Radio Tools releases.
