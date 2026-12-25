package com.allcast

import android.graphics.Bitmap
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.data.ThemeMode
import com.allcast.ui.AllcastApp
import com.allcast.ui.home.Greetings
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Renders the whole app on a given page and saves it as `build/screenshots/<name>.png`, in the mockups' Rose palette
 * and frame (390 × 844 dp at 2×, French, a 32 dp status bar and a 20 dp navigation bar), so it can be compared with
 * design/maquette-png/ (scripts/compare.py). The view model holds the mockups' devices (MockupData);
 * [setup] runs on it before the first frame, to put it in the shot's state through its test seam; [dark] picks the
 * dark theme. The clock is advanced 3 s in 100 ms steps, so entrances end and the loops are at a fixed point.
 */
fun ComposeContentTestRule.shot(
    name: String,
    dark: Boolean = false,
    onboardingDone: Boolean = true,
    nav: NavState = NavState(),
    advanceMs: Long = 3000,
    greeting: Int = Greetings.all.first(),
    setup: (MainViewModel) -> Unit = {},
) {
    val app = ApplicationProvider.getApplicationContext<FakeApp>()
    runBlocking {
        app.settings.setOnboardingDone(onboardingDone)
        app.settings.setTheme(if (dark) ThemeMode.Dark else ThemeMode.Light)
    }
    // The same line in every picture, not one drawn at random.
    Greetings.ofThisLaunch = greeting
    val vm = MainViewModel(app)
    vm.seedMockup()
    vm.navigate { nav }
    setup(vm)
    mainClock.autoAdvance = false
    setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
    var t = 0L
    while (t < advanceMs) {
        mainClock.advanceTimeBy(100)
        org.robolectric.shadows.ShadowLooper.idleMainLooper(100, java.util.concurrent.TimeUnit.MILLISECONDS)
        t += 100
    }
    val bitmap = onRoot().captureToImage().asAndroidBitmap()
    val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
    File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}

/** Robolectric qualifiers of the mockups' frame. */
const val MOCKUP_FRAME = "fr-w390dp-h844dp-xhdpi"

/** Saves [bitmap] as `build/screenshots/<name>.png` (a picture made outside Compose: the TV card). */
fun saveBitmap(name: String, bitmap: Bitmap) {
    val dir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
    File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
}
