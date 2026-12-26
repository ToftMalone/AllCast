package com.allcast

import android.graphics.Bitmap
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.capture.TvCardArt
import com.allcast.data.AppSettings
import com.allcast.data.Quality
import com.allcast.model.PauseReason
import com.allcast.model.AutoLevel
import com.allcast.model.QualityReach
import com.allcast.model.ReachLimit
import com.allcast.model.PrivateGuard
import com.allcast.model.SessionStats
import com.allcast.model.SessionStatus
import com.allcast.model.TvCard
import com.allcast.model.WifiLink
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Session active, Session · infos techniques, Connexion perdue and Contenu protégé (design/spec/02-cast-flow.md §5–8). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class SessionScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    /**
     * Opens the session page on the living-room TV in [status], started so that its chip reads [shown] (« 12:47 »)
     * when the shot is taken: the system clock runs [ADVANCE] ms plus [FIRST_FRAME] ms while the first frame settles,
     * and the session is set half a second into that second, so either way there is margin. [ADVANCE] also lands the
     * blinking live dot on full opacity, as drawn in the mockups.
     */
    private fun session(
        name: String,
        dark: Boolean,
        status: SessionStatus = SessionStatus.Live,
        shown: Long = 767_000,
        expanded: Boolean = false,
        reason: PauseReason? = null,
        tvCard: Boolean? = null,
        guard: PrivateGuard = PrivateGuard.Off,
        app: String? = null,
        preview: (() -> Bitmap)? = null,
        quality: Quality = AppSettings().quality,
        reach: QualityReach? = null,
        stats: SessionStats = MockupData.stats,
        auto: AutoLevel? = null,
        retry: Int = 2,
        awaitsWifi: Boolean = false,
    ) =
        compose.shot(name, dark = dark, advanceMs = ADVANCE) { vm ->
            // The store outlives a test in the same JVM: the quality is set every time.
            runBlocking { ApplicationProvider.getApplicationContext<FakeApp>().settings.setQuality(quality) }
            vm.sessionInfoExpanded.value = expanded
            vm.seedMockupSession(
                "tv-salon", elapsedMs = shown - ADVANCE - FIRST_FRAME + 500, status = status,
                pauseReason = reason, tvCard = tvCard, privateGuard = guard, privateApp = app,
                preview = preview?.invoke() ?: MockupData.screenPicture, reach = reach, stats = stats, auto = auto,
                retry = retry, awaitsWifi = awaitsWifi,
            )
        }

    /** The card as the capture publishes it for the page (480 × 270). */
    private fun card(card: TvCard): Bitmap {
        val full = TvCardArt.render(ApplicationProvider.getApplicationContext(), card, 1920, 1080)
        return Bitmap.createScaledBitmap(full, 480, 270, true)
    }

    @Test fun session() = session("Session", dark = false)

    /** « Max » (not in the mockup, the owner's request): what it got with this TV, and that the TV bounds it. */
    @Test
    @Config(qualifiers = "fr-w390dp-h1200dp-xhdpi")
    fun sessionMax() = session("Session-max", dark = false, quality = Quality.Max, reach = QualityReach(1080, 60, ReachLimit.Tv))

    @Test
    @Config(qualifiers = "en-w390dp-h1200dp-xhdpi")
    fun sessionMaxEnglish() = session("Session-max-en", dark = false, quality = Quality.Max, reach = QualityReach(1080, 60, ReachLimit.Phone))

    @Test
    @Config(qualifiers = "fr-w390dp-h1200dp-night-xhdpi")
    fun sessionMaxDark() = session("Session-max-sombre", dark = true, quality = Quality.Max, reach = QualityReach(2160, 60, ReachLimit.Top))
    @Test fun sessionDark() = session("Session-sombre", dark = true)

    /** Adaptive « Auto » (the owner's request, not in the mockup): where it stands now and how far it may climb. */
    @Test
    @Config(qualifiers = "fr-w390dp-h1200dp-xhdpi")
    fun sessionAuto() = session("Session-auto", dark = false, auto = AutoLevel(1080, 30, 1080, 60))

    @Test
    @Config(qualifiers = "fr-w390dp-h1200dp-night-xhdpi")
    fun sessionAutoDark() = session("Session-auto-sombre", dark = true, auto = AutoLevel(720, 30, 2160, 60))

    @Test
    @Config(qualifiers = "en-w390dp-h1200dp-xhdpi")
    fun sessionAutoEnglish() = session("Session-auto-en", dark = false, auto = AutoLevel(1080, 60, 1080, 60))

    /** « Auto » on a path that does not adapt (AirPlay's delayed stream): its fixed figure, no adaptation claimed. */
    @Test
    @Config(qualifiers = "fr-w390dp-h1200dp-xhdpi")
    fun sessionAutoFixed() = session("Session-auto-fixe", dark = false, auto = AutoLevel(1080, 30, 1080, 30, adaptive = false))

    /** A cast of photos and videos to a 4K TV: what a video gets, and how far a photo goes beyond it. */
    @Test
    @Config(qualifiers = "fr-w390dp-h1200dp-xhdpi")
    fun sessionAutoPhotos() {
        session("Session-auto-photos", dark = false, auto = AutoLevel(1080, 30, 1080, 30, adaptive = false, photoLines = 2160))
        compose.onNodeWithText("Vidéos jusqu’à 1080p à 30\u00a0i\u2060/\u2060s, photos jusqu’à 2160p").assertExists()
    }

    @Test
    @Config(qualifiers = "en-w390dp-h1200dp-xhdpi")
    fun sessionMaxPhotosEnglish() {
        session("Session-max-photos-en", dark = false, quality = Quality.Max, reach = QualityReach(1080, 60, ReachLimit.Tv, photoLines = 2160))
        compose.onNodeWithText(". Photos: up to 2160p", substring = true).assertExists()
    }

    @Test @Config(qualifiers = "+h1216dp")
    fun sessionInfos() = session("Session-infos", dark = false, expanded = true)
    @Test @Config(qualifiers = "+h1216dp")
    fun sessionInfosDark() = session("Session-infos-sombre", dark = true, expanded = true)

    // No mockup: « Max » sent as HEVC (the phone's hardware encoder, the TV took it): the « Connexion » card says so.
    @Test @Config(qualifiers = "+h1280dp")
    fun sessionInfosHevc() = session(
        "Session-infos-hevc", dark = false, expanded = true, quality = Quality.Max,
        reach = QualityReach(2160, 60, ReachLimit.Top), stats = MockupData.statsHevc,
    )
    @Test @Config(qualifiers = "+h1280dp")
    fun sessionInfosHevcDark() = session(
        "Session-infos-hevc-sombre", dark = true, expanded = true, quality = Quality.Max,
        reach = QualityReach(2160, 60, ReachLimit.Top), stats = MockupData.statsHevc,
    )
    @Test @Config(qualifiers = "en-w390dp-h1280dp-xhdpi")
    fun sessionInfosHevcEnglish() = session(
        "Session-infos-hevc-en", dark = false, expanded = true, quality = Quality.Max,
        reach = QualityReach(2160, 60, ReachLimit.Top), stats = MockupData.statsHevc,
    )

    // No mockup: the phone's Wi-Fi link in « Infos techniques », weak on 2.4 GHz (with its tip), then good on 5 GHz.
    @Test @Config(qualifiers = "+h1760dp")
    fun sessionInfosWifi() = wifi("Session-infos-wifi", false, WifiLink(-71, 2437, 72, 4))
    @Test @Config(qualifiers = "+h1760dp")
    fun sessionInfosWifiDark() = wifi("Session-infos-wifi-sombre", true, WifiLink(-71, 2437, 72, 4))
    @Test @Config(qualifiers = "+h1760dp")
    fun sessionInfosWifiGood() = wifi("Session-infos-wifi-bon", false, WifiLink(-52, 5500, 866, 6))

    private fun wifi(name: String, dark: Boolean, link: WifiLink) =
        compose.shot(name, dark = dark, advanceMs = ADVANCE) { vm ->
            vm.sessionInfoExpanded.value = true
            vm.seedWifiLink(link)
            vm.seedMockupSession("tv-salon", elapsedMs = 767_000 - ADVANCE - FIRST_FRAME + 500, preview = MockupData.screenPicture)
        }

    @Test fun lost() = session("Etat-connexion-perdue", dark = false, status = SessionStatus.Lost)
    @Test fun lostDark() = session("Etat-connexion-perdue-sombre", dark = true, status = SessionStatus.Lost)

    // Not in the mockups: the phone itself lost the Wi-Fi, the cast resumes by itself once it is back.
    @Test fun lostWifi() = session("Session-perdue-wifi", dark = false, status = SessionStatus.Lost, retry = 0, awaitsWifi = true)
    @Test fun lostWifiDark() = session("Session-perdue-wifi-sombre", dark = true, status = SessionStatus.Lost, retry = 0, awaitsWifi = true)
    @Test @Config(qualifiers = "en-w390dp-h844dp-xhdpi")
    fun lostWifiEnglish() = session("Session-perdue-wifi-en", dark = false, status = SessionStatus.Lost, retry = 0, awaitsWifi = true)

    @Test fun protectedContent() = session("Etat-contenu-protege", dark = false, status = SessionStatus.Protected, shown = 192_000)
    @Test fun protectedContentDark() = session("Etat-contenu-protege-sombre", dark = true, status = SessionStatus.Protected, shown = 192_000)

    // Not in the mockups (features 5 and 10): the TV card while paused, a private app hidden, a phone that cannot
    // draw the card, and private apps without usage access.
    @Test fun pausedCard() = session("Session-pause-carte", false, SessionStatus.Paused, reason = PauseReason.User, tvCard = true, preview = { card(TvCard.Paused) })
    @Test fun pausedCardDark() = session("Session-pause-carte-sombre", true, SessionStatus.Paused, reason = PauseReason.User, tvCard = true, preview = { card(TvCard.Paused) })

    @Test fun privateApp() = session(
        "Session-appli-privee", false, SessionStatus.Paused, reason = PauseReason.Private, tvCard = true,
        guard = PrivateGuard.Watching, app = "Messages", preview = { card(TvCard.Private) },
    )
    @Test fun privateAppDark() = session(
        "Session-appli-privee-sombre", true, SessionStatus.Paused, reason = PauseReason.Private, tvCard = true,
        guard = PrivateGuard.Watching, app = "Messages", preview = { card(TvCard.Private) },
    )

    // A private app on a phone without the card: the page says the TV stops on the last picture (never « hidden »).
    @Test fun privateAppFrozen() = session(
        "Session-appli-privee-figee", false, SessionStatus.Paused, reason = PauseReason.Private, tvCard = false,
        guard = PrivateGuard.NoCard, app = "Messages",
    )
    @Test fun privateAppFrozenDark() = session(
        "Session-appli-privee-figee-sombre", true, SessionStatus.Paused, reason = PauseReason.Private, tvCard = false,
        guard = PrivateGuard.NoCard, app = "Messages",
    )

    @Test fun pausedFrozen() = session("Session-pause-figee", false, SessionStatus.Paused, reason = PauseReason.User, tvCard = false)
    @Test fun pausedFrozenDark() = session("Session-pause-figee-sombre", true, SessionStatus.Paused, reason = PauseReason.User, tvCard = false)

    @Test fun privateNoAccess() = session("Session-prive-sans-acces", false, tvCard = true, guard = PrivateGuard.NoAccess)
    @Test fun privateNoAccessDark() = session("Session-prive-sans-acces-sombre", true, tvCard = true, guard = PrivateGuard.NoAccess)

    private companion object {
        const val ADVANCE = 4300L
        const val FIRST_FRAME = 660L
    }
}
