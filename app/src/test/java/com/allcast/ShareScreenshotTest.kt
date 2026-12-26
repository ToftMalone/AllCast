package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.MediaOnTv
import com.allcast.ui.miracast.PhoneMiracast
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** « Partager » to Allcast: the card that waits for a TV, wherever it shows, and the page of its cast. No mockup, references for review. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = ShareApp::class)
class ShareScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<ShareApp>()
    private val three = listOf("photo1", "photo2", "photo3")
    private val many = List(8) { if (it == 3) "video$it-134" else "photo$it" } + "text"

    private fun shot(name: String, names: List<String> = three, dark: Boolean = false, tooMany: Int = 0, then: (MainViewModel) -> Unit = {}) =
        compose.shot(name, dark = dark) { vm ->
            app.share.receive(names.map { "content://com.other/$it" }, 0, tooMany)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            then(vm)
        }

    @Test fun home() = shot("Partage-accueil")
    @Test fun homeDark() = shot("Partage-accueil-sombre", dark = true)
    @Test fun homeMany() = shot("Partage-accueil-beaucoup", many, tooMany = 12)
    @Test @Config(qualifiers = "en-w390dp-h844dp-xhdpi")
    fun homeEnglish() = shot("Partage-accueil-en", many)
    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi")
    fun homeNarrow() = shot("Partage-accueil-360", many, tooMany = 12)
    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun homeNarrowLargeText() = shot("Partage-accueil-360-grand-texte")
    @Test fun noDevice() = shot("Partage-aucun-appareil") { it.seedDevices(emptyList(), DiscoveryState(ssid = "Maison", live = false)) }
    @Test fun wifiOff() = shot("Partage-wifi") { it.seedDevices(emptyList(), DiscoveryState(live = false, wifiOn = false, wifiConnected = false)) }
    @Test fun reading() = compose.shot("Partage-lecture") {
        app.reading = CompletableDeferred()
        app.share.receive(listOf("content://com.other/photo1"), 0, 0)
    }

    @Test fun duringTheScreensCast() = shot("Partage-session") { it.seedMockupSession("tv-salon", elapsedMs = 60_000) }
    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi")
    fun duringTheScreensCastNarrow() = shot("Partage-session-360") { it.seedMockupSession("tv-salon", elapsedMs = 60_000) }

    @Test fun miracast() = shot("Partage-miracast") { vm -> vm.seedPhoneMiracast(PhoneMiracast.System); vm.pickDevice("tv-cuisine") }
    @Test fun device() = shot("Partage-page-tv") { vm -> vm.setSource(com.allcast.model.ScreenSource.Media); vm.openDevice("tv-salon") }

    private fun gallery(name: String, dark: Boolean = false) = shot(name, many, dark, tooMany = 12) { vm ->
        vm.seedMockupMedia(MediaOnTv(item = vm.share.value!!.items[1]))
    }
    @Test fun gallery() = gallery("Partage-galerie")
    @Test fun galleryDark() = gallery("Partage-galerie-sombre", true)
    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun galleryNarrow() = gallery("Partage-galerie-360-grand-texte")
    @Test fun wholeGallery() = shot("Partage-toute-la-galerie") { vm ->
        vm.seedMockupMedia(MediaOnTv(item = vm.share.value!!.items[1]))
        ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
        vm.showWholeGallery(true)
    }
}
