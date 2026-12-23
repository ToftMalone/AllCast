plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

/**
 * The plain-JVM tests of these packages (no Robolectric in them) run in their own task and JVM, testDebugJvmTest, and
 * testDebugUnitTest leaves them out. A Robolectric test installs Conscrypt as the JVM's first security provider, which
 * keeps CastTlsTest from speaking CASTV2 over the JDK's real TLS, and the threads its tests leave behind jostle the
 * timing of the loopback tests (HTTP server, Google Cast and AirPlay against their simulated receivers).
 * A test in these packages must not use Robolectric: CastTlsTest fails in testDebugJvmTest if Conscrypt is there.
 */
val plainJvmTests = listOf(
    "com/allcast/cast/**",
    "com/allcast/discovery/**",
    "com/allcast/protocol/**",
    "com/allcast/session/**",
    "com/allcast/stream/**",
)

/*
 * Robolectric's Androids (android-all-instrumented, SDK 35 and 33) come through Gradle, which retries and caches it, into
 * build/robolectric-jars; testDebugUnitTest runs Robolectric offline from there. Left to itself, Robolectric fetches them
 * at test time with one plain HTTP request, and a dropped connection failed whole test classes on CI.
 */
// One configuration per SDK: in one, Gradle would keep only the newest version of the module.
val robolectricSdk35: Configuration = configurations.create("robolectricSdk35") { isTransitive = false }
val robolectricSdk33: Configuration = configurations.create("robolectricSdk33") { isTransitive = false }
val robolectricJars = tasks.register<Sync>("robolectricJars") {
    from(robolectricSdk35, robolectricSdk33)
    into(layout.buildDirectory.dir("robolectric-jars"))
}

android {
    namespace = "com.allcast"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.allcast"
        minSdk = 31
        targetSdk = 37
        versionCode = 11
        versionName = "0.11"
    }

    buildTypes {
        // Installs next to the published app: its own package and name ("Allcast Debug", src/debug/res).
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
                if (it.name == "testDebugUnitTest") {
                    it.exclude(plainJvmTests)
                    // With the configuration cache Gradle runs a project's tasks in parallel: the Robolectric tests
                    // wait for the plain-JVM ones, so the loopback tests' timing never shares the CPU with them.
                    it.mustRunAfter("testDebugJvmTest")
                    it.dependsOn(robolectricJars)
                    it.systemProperty("robolectric.offline", "true")
                    it.systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-jars").get().asFile.path)
                }
                it.systemProperty("screenshots.dir", layout.buildDirectory.dir("screenshots").get().asFile.path)
                // Plain JVM tests read the French texts (Robolectric ones get them from their locale qualifier).
                it.systemProperty("allcast.strings", file("src/main/res/values-fr").path)
                it.jvmArgs("-Duser.language=fr", "-Duser.country=FR")
            }
        }
    }
    androidResources {
        // Lists the app's languages for Android 13+'s per-app language setting.
        generateLocaleConfig = true
        // Only the app's languages: the libraries' texts in some 85 others (about 260 KB) stay out of the APK, and
        // TalkBack never mixes a library's Spanish with Allcast's English on a Spanish phone.
        localeFilters += listOf("en", "fr")
    }
    lint {
        // Lint errors fail the build (CI runs :app:lintDebug). The baseline holds only the "newer version available"
        // warnings of the dependencies, which change with every library release; anything else is fixed or suppressed
        // where it is, with the reason.
        abortOnError = true
        baseline = file("lint-baseline.xml")
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

// The plain-JVM tests (see plainJvmTests): same classes and classpath as testDebugUnitTest, in a JVM of their own.
val testDebugJvmTest = tasks.register<Test>("testDebugJvmTest") {
    description = "Runs the plain-JVM unit tests (casting core, discovery, protocols, session, streams) without Robolectric."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    val unitTest = tasks.named<Test>("testDebugUnitTest").get()
    testClassesDirs = unitTest.testClassesDirs
    classpath = unitTest.classpath
    javaLauncher.set(unitTest.javaLauncher)
    include(plainJvmTests)
    // Plain JVM tests read the French texts, as in testDebugUnitTest.
    systemProperty("allcast.strings", file("src/main/res/values-fr").path)
    systemProperty("allcast.jvmTests", "true")
    // A few tests here still run on Robolectric (CastNotificationsTest): offline too, from build/robolectric-jars.
    dependsOn(robolectricJars)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-jars").get().asFile.path)
    jvmArgs("-Duser.language=fr", "-Duser.country=FR")
}
// `test` and `check` run both (AGP creates `test` with the variants, hence the lazy lookup by name).
tasks.named { it == "test" || it == "check" }.configureEach { dependsOn(testDebugJvmTest) }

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
    // Installs the app's baseline profile (src/main/baseline-prof.txt, plus the libraries' own) on first launch, also
    // for an APK installed from GitHub or the in-app updater, where no store does it: ART then compiles those paths
    // ahead of time at the next idle maintenance. Local only: it writes to the phone's profile folder, sends nothing.
    implementation(libs.androidx.profileinstaller)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    robolectricSdk35(libs.robolectric.android.all.sdk35)
    robolectricSdk33(libs.robolectric.android.all.sdk33)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
}
