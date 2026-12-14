package com.allcast

import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.capture.TvCardArt
import com.allcast.model.PauseReason
import com.allcast.model.PrivateGuard
import com.allcast.model.SessionStatus
import com.allcast.model.TvCard
import com.allcast.model.TvLinkState
import com.allcast.model.WifiLink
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
    ) =
        compose.shot(name, dark = dark, advanceMs = ADVANCE) { vm ->
            vm.sessionInfoExpanded.value = expanded
            vm.seedMockupSession(
                "tv-salon", elapsedMs = shown - ADVANCE - FIRST_FRAME + 500, status = status,
                pauseReason = reason, tvCard = tvCard, privateGuard = guard, privateApp = app,
                preview = preview?.invoke() ?: MockupData.screenPicture,
            )
        }

    /** The card as the capture publishes it for the page (480 × 270). */
    private fun card(card: TvCard): Bitmap {
        val full = TvCardArt.render(ApplicationProvider.getApplicationContext(), card, 1920, 1080)
        return Bitmap.createScaledBitmap(full, 480, 270, true)
    }

    @Test fun session() = session("Session", dark = false)
    @Test fun sessionDark() = session("Session-sombre", dark = true)

    @Test @Config(qualifiers = "+h1216dp")
    fun sessionInfos() = session("Session-infos", dark = false, expanded = true)
    @Test @Config(qualifiers = "+h1216dp")
    fun sessionInfosDark() = session("Session-infos-sombre", dark = true, expanded = true)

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

    // Not in the mockups (feature 23): two TVs at once, one of them late or lost, their figures, both lost, and the
    // « Ajouter une TV » page with and without a TV to add.
    private fun twoTvs(
        name: String,
        dark: Boolean,
        second: String = "chromecast-bureau",
        link: TvLinkState = TvLinkState.Live,
        retry: Int = 0,
        status: SessionStatus = SessionStatus.Live,
        expanded: Boolean = false,
    ) = compose.shot(name, dark = dark, advanceMs = ADVANCE) { vm ->
        vm.sessionInfoExpanded.value = expanded
        vm.seedMockupTwoTvs(767_000 - ADVANCE - FIRST_FRAME + 500, second, link, retry, status)
    }

    @Test fun twoTvs() = twoTvs("Session-deux-TV", false)
    @Test fun twoTvsDark() = twoTvs("Session-deux-TV-sombre", true)
    @Test fun twoTvsDelayed() = twoTvs("Session-deux-TV-retard", false, "appletv-chambre")
    @Test fun twoTvsDelayedDark() = twoTvs("Session-deux-TV-retard-sombre", true, "appletv-chambre")
    @Test fun twoTvsOneLost() = twoTvs("Session-deux-TV-perdue-une", false, link = TvLinkState.Lost, retry = 1)
    @Test fun twoTvsOneLostDark() = twoTvs("Session-deux-TV-perdue-une-sombre", true, link = TvLinkState.Lost)

    @Test @Config(qualifiers = "+h1900dp")
    fun twoTvsInfos() = twoTvs("Session-deux-TV-infos", false, expanded = true)
    @Test @Config(qualifiers = "+h1900dp")
    fun twoTvsInfosDark() = twoTvs("Session-deux-TV-infos-sombre", true, expanded = true)

    @Test fun twoTvsLost() = twoTvs("Etat-connexion-perdue-deux-TV", false, status = SessionStatus.Lost)
    @Test fun twoTvsLostDark() = twoTvs("Etat-connexion-perdue-deux-TV-sombre", true, status = SessionStatus.Lost)

    private fun addTv(name: String, dark: Boolean, empty: Boolean = false) =
        compose.shot(name, dark = dark, advanceMs = ADVANCE) { vm ->
            if (empty) vm.seedDevices(MockupData.devices().filter { it.id in setOf("tv-salon", "tv-cuisine") }, MockupData.discovery)
            vm.seedMockupSession("tv-salon", elapsedMs = 767_000 - ADVANCE - FIRST_FRAME + 500, preview = MockupData.screenPicture)
            vm.openAddTv()
            if (!empty) vm.addSelect("chromecast-bureau")
        }

    @Test fun addTv() = addTv("Ajout-TV", false)
    @Test fun addTvDark() = addTv("Ajout-TV-sombre", true)
    @Test fun addTvEmpty() = addTv("Ajout-TV-vide", false, empty = true)
    @Test fun addTvEmptyDark() = addTv("Ajout-TV-vide-sombre", true, empty = true)

    private companion object {
        const val ADVANCE = 4300L
        const val FIRST_FRAME = 660L
    }
}
