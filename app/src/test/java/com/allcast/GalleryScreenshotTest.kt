package com.allcast

import android.os.SystemClock
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.capture.TvCardArt
import com.allcast.data.MediaAccess
import com.allcast.model.MediaOnTv
import com.allcast.model.PauseReason
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStatus
import com.allcast.model.TvCard
import com.allcast.model.VideoPlayback
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** « Photos et vidéos »: the choice on the device's page, the gallery and its bar, and the cast's page for them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class GalleryScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val photo = MockupData.gallery[4].first
    private val video = MockupData.gallery[2].first

    private fun playing(positionMs: Long, playing: Boolean = true, hdr: Boolean = false) = MediaOnTv(
        item = video,
        playback = VideoPlayback(playing, positionMs = positionMs, at = SystemClock.elapsedRealtime(), durationMs = video.durationMs, hasSound = true, hdrNotConverted = hdr),
    )

    private fun gallery(name: String, dark: Boolean = false, setup: (MainViewModel) -> Unit) = compose.shot(name, dark = dark) { vm ->
        // Android's dialog was answered already: none comes up by itself.
        runBlocking { ApplicationProvider.getApplicationContext<FakeApp>().settings.markAsked("media") }
        setup(vm)
    }

    private fun choice(name: String, dark: Boolean) = compose.shot(name, dark = dark) { vm ->
        vm.setSource(ScreenSource.Media)
        vm.openDevice("tv-salon")
    }

    @Test fun choice() = choice("Medias-choix", false)
    @Test fun choiceDark() = choice("Medias-choix-sombre", true)

    @Test @Config(qualifiers = "en-w390dp-h844dp-xhdpi")
    fun choiceEnglish() = choice("Medias-choix-en", false)

    @Test @Config(fontScale = 1.6f, qualifiers = "fr-w390dp-h1200dp-xhdpi")
    fun choiceLargeFont() = choice("Medias-choix-grand-texte", false)

    @Test fun nothingChosen() = gallery("Medias-vide") { it.seedMockupMedia() }
    @Test fun nothingChosenDark() = gallery("Medias-vide-sombre", true) { it.seedMockupMedia() }

    @Test fun onTv() = gallery("Medias-photo") { it.seedMockupMedia(MediaOnTv(item = photo)) }
    @Test fun onTvDark() = gallery("Medias-photo-sombre", true) { it.seedMockupMedia(MediaOnTv(item = photo)) }

    @Test fun loading() = gallery("Medias-chargement") { it.seedMockupMedia(MediaOnTv(item = photo, loading = MockupData.gallery[7].first)) }
    @Test fun loadingDark() = gallery("Medias-chargement-sombre", true) { it.seedMockupMedia(MediaOnTv(item = photo, loading = MockupData.gallery[7].first)) }

    @Test fun videoPlaying() = gallery("Medias-video") { it.seedMockupMedia(playing(42_000)) }
    @Test fun videoPlayingDark() = gallery("Medias-video-sombre", true) { it.seedMockupMedia(playing(42_000)) }

    @Test fun videoPaused() = gallery("Medias-video-pause") { it.seedMockupMedia(playing(75_000, playing = false, hdr = true)) }
    @Test fun videoPausedDark() = gallery("Medias-video-pause-sombre", true) { it.seedMockupMedia(playing(75_000, playing = false, hdr = true)) }

    @Test @Config(fontScale = 1.6f)
    fun videoLargeFont() = gallery("Medias-video-grand-texte") { it.seedMockupMedia(playing(42_000)) }

    @Test @Config(qualifiers = "en-w390dp-h844dp-xhdpi")
    fun videoEnglish() = gallery("Medias-video-en") { it.seedMockupMedia(playing(42_000)) }

    @Test fun videoWaitsForTheCall() = gallery("Medias-video-appel") {
        it.seedMockupMedia(playing(42_000, playing = false).copy(waiting = true, inCall = true))
    }

    @Test fun delayed() = gallery("Medias-differe") { vm ->
        vm.seedDevices(MockupData.devices() + MockupData.delayedTv, MockupData.discovery)
        vm.seedMockupMedia(MediaOnTv(item = photo), id = MockupData.delayedTv.id)
    }

    @Test fun castPaused() = gallery("Medias-pause") { it.seedMockupMedia(MediaOnTv(item = photo), status = SessionStatus.Paused, pauseReason = PauseReason.User) }
    @Test fun castPausedDark() = gallery("Medias-pause-sombre", true) { it.seedMockupMedia(MediaOnTv(item = photo), status = SessionStatus.Paused, pauseReason = PauseReason.User) }

    @Test fun heat() = gallery("Medias-chaleur") { it.seedMockupMedia(playing(42_000, playing = false), status = SessionStatus.Paused, pauseReason = PauseReason.Heat) }
    @Test fun heatDark() = gallery("Medias-chaleur-sombre", true) { it.seedMockupMedia(playing(42_000, playing = false), status = SessionStatus.Paused, pauseReason = PauseReason.Heat) }

    @Test fun lost() = gallery("Medias-perdue") { it.seedMockupMedia(MediaOnTv(item = photo), status = SessionStatus.Lost) }
    @Test fun lostDark() = gallery("Medias-perdue-sombre", true) { it.seedMockupMedia(MediaOnTv(item = photo), status = SessionStatus.Lost) }

    // The attempts are over: « Se reconnecter » is the only way.
    @Test fun lostForGood() = gallery("Medias-perdue-fin") { it.seedMockupMedia(MediaOnTv(item = photo), status = SessionStatus.Lost, retry = 0) }
    // The phone itself lost the Wi-Fi: the cast resumes by itself once it is back.
    @Test fun lostWifi() = gallery("Medias-perdue-wifi") { it.seedMockupMedia(MediaOnTv(item = photo), status = SessionStatus.Lost, retry = 0, awaitsWifi = true) }
    @Test fun lostForGoodNothingChosen() = gallery("Medias-perdue-fin-vide") { it.seedMockupMedia(status = SessionStatus.Lost, retry = 0) }

    private fun access(photos: MediaAccess, videos: MediaAccess = photos) = FakeGallery(MockupData.gallery, photos, videos)

    @Test fun partial() = gallery("Medias-acces-partiel") { it.seedMockupMedia(gallery = access(MediaAccess.Partial)) }
    @Test fun partialDark() = gallery("Medias-acces-partiel-sombre", true) { it.seedMockupMedia(gallery = access(MediaAccess.Partial)) }

    @Test fun refused() = gallery("Medias-acces-refuse") { it.seedMockupMedia(gallery = access(MediaAccess.None)) }
    @Test fun refusedDark() = gallery("Medias-acces-refuse-sombre", true) { it.seedMockupMedia(gallery = access(MediaAccess.None)) }

    @Test fun empty() = gallery("Medias-aucune") { it.seedMockupMedia(gallery = FakeGallery()) }
    @Test fun emptyDark() = gallery("Medias-aucune-sombre", true) { it.seedMockupMedia(gallery = FakeGallery()) }

    @Test fun emptyPartial() = gallery("Medias-aucune-acces-partiel") {
        it.seedMockupMedia(gallery = FakeGallery(photos = MediaAccess.Partial, videos = MediaAccess.Partial))
    }

    @Test fun long() = gallery("Medias-longue") {
        val g = FakeGallery(MockupData.longGallery(1_000))
        it.seedMockupMedia(MediaOnTv(item = g.items[500].first), gallery = g)
    }

    private fun session(name: String, dark: Boolean, media: MediaOnTv, sound: Boolean = true) = compose.shot(name, dark = dark) { vm ->
        val shown = if (media.item != null) MediaArt.Sunset.toBitmap()
        else TvCardArt.render(ApplicationProvider.getApplicationContext(), TvCard.Choosing, 1920, 1080)
        vm.seedMockupMedia(media, preview = shown, soundOnTv = sound, page = Page.Session)
    }

    @Test fun sessionPhoto() = session("Session-medias", false, MediaOnTv(item = photo))
    @Test fun sessionPhotoDark() = session("Session-medias-sombre", true, MediaOnTv(item = photo))
    @Test fun sessionMuted() = session("Session-medias-muet", false, playing(42_000), sound = false)
    @Test fun sessionChoosing() = session("Session-medias-choix", false, MediaOnTv())

    // The wait for the TV and its return, on the TV's own page while photos and videos are cast to it.
    @Test fun devicePage() = compose.shot("Medias-page-tv") { vm ->
        vm.seedMockupMedia(MediaOnTv(item = photo), page = Page.Device("tv-salon"))
    }
}
