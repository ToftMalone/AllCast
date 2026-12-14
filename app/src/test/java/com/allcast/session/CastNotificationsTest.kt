package com.allcast.session

import android.app.Notification
import androidx.test.core.app.ApplicationProvider
import com.allcast.FakeApp
import com.allcast.model.PauseReason
import com.allcast.model.Protocol
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The mirroring notification's title follows the state, and the user's own pause says « En pause après … ». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr", application = FakeApp::class)
class CastNotificationsTest {
    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private val live = ScreenSession("tv", Protocol.GoogleCast, ScreenSource.WholeScreen, startedAt = 1_000)

    private fun shown(session: ScreenSession): Pair<String?, String?> {
        val n = CastNotifications.mirroring(app, com.allcast.capture.MirrorService::class.java, MirrorNotice.of(session, "TV du salon"), 2_000, 0)
        return n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() to n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    }

    @Test fun titleAndTextFollowTheState() {
        assertEquals("Diffusion de l’écran en cours" to "Sur TV du salon", shown(live))
        // The user's pause: the time cast so far (12:47), frozen.
        val paused = live.copy(status = SessionStatus.Paused, pauseReason = PauseReason.User, pausedSince = 768_000)
        assertEquals("Diffusion en pause" to "Sur TV du salon · En pause après 12:47", shown(paused))
        assertEquals(
            "Diffusion en pause" to "Sur TV du salon · En pause pendant l’appel",
            shown(paused.copy(pauseReason = PauseReason.Call)),
        )
        assertEquals("Reconnexion…" to "Connexion à TV du salon perdue", shown(live.copy(status = SessionStatus.Lost).updateTv("tv") { it.copy(link = com.allcast.model.TvLinkState.Lost, retry = 2) }))
        // The attempts are over: « Se reconnecter » is up to the user.
        assertEquals("Diffusion interrompue" to "Connexion à TV du salon perdue", shown(live.copy(status = SessionStatus.Lost).updateTv("tv") { it.copy(link = com.allcast.model.TvLinkState.Lost, retry = 0) }))
    }

    @Test fun aPrivateAppIsNamedOnThePhoneButNotOnTheLockScreen() {
        val private = live.copy(status = SessionStatus.Paused, pauseReason = PauseReason.Private, pausedSince = 768_000, privateApp = "Ma Banque")
        assertEquals("Appli privée masquée" to "Sur TV du salon · Appli privée masquée sur la TV : Ma Banque", shown(private))
        val n = CastNotifications.mirroring(app, com.allcast.capture.MirrorService::class.java, MirrorNotice.of(private, "TV du salon"), 2_000, 0)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        val public = n.publicVersion!!
        assertEquals("Sur TV du salon · Appli privée masquée sur la TV", public.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        // No Pause / Reprendre: only Arrêter.
        assertEquals(1, n.actions.size)
        // Its name not known: the unnamed text.
        assertEquals(
            "Appli privée masquée" to "Sur TV du salon · Appli privée masquée sur la TV",
            shown(private.copy(privateApp = null)),
        )
    }

    @Test fun theTileNeverNamesThePrivateApp() {
        assertEquals("Appli privée masquée", tileSubtitle(app, TileMode.Casting, "TV du salon", paused = true, privateApp = true))
        assertEquals("En pause · TV du salon", tileSubtitle(app, TileMode.Casting, "TV du salon", paused = true, privateApp = false))
        assertEquals("TV du salon", tileSubtitle(app, TileMode.Casting, "TV du salon", paused = false, privateApp = false))
    }

    private val two = ScreenSession(
        listOf(com.allcast.model.SessionTv("tv", Protocol.GoogleCast), com.allcast.model.SessionTv("kitchen", Protocol.AirPlay)),
        ScreenSource.WholeScreen, 1_000,
    )

    private fun shownTwo(session: ScreenSession): Pair<String?, String?> {
        val n = CastNotifications.mirroring(app, com.allcast.capture.MirrorService::class.java, MirrorNotice.of(session, listOf("TV du salon – Philips", "Cuisine")), 2_000, 0)
        return n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() to n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
    }

    @Test fun twoTvsAreJoinedInTheNotification() {
        assertEquals("Diffusion de l’écran en cours" to "Sur TV du salon + Cuisine", shownTwo(two))
        val paused = two.copy(status = SessionStatus.Paused, pauseReason = PauseReason.User, pausedSince = 768_000)
        assertEquals("Diffusion en pause" to "Sur TV du salon + Cuisine · En pause après 12:47", shownTwo(paused))
        val private = two.copy(status = SessionStatus.Paused, pauseReason = PauseReason.Private, pausedSince = 768_000, privateApp = "Ma Banque")
        assertEquals("Appli privée masquée" to "Sur TV du salon + Cuisine · Appli privée masquée sur la TV\u00a0: Ma Banque", shownTwo(private))
        val lost = two.updateTv("kitchen") { it.copy(link = com.allcast.model.TvLinkState.Lost, retry = 1) }
        assertEquals("Diffusion de l’écran en cours" to "Sur TV du salon + Cuisine · Cuisine\u00a0: reconnexion…", shownTwo(lost))
        val forGood = lost.updateTv("kitchen") { it.copy(retry = 0) }
        assertEquals("Sur TV du salon + Cuisine · Cuisine\u00a0: connexion perdue", shownTwo(forGood).second)
        val n = CastNotifications.mirroring(app, com.allcast.capture.MirrorService::class.java, MirrorNotice.of(forGood, listOf("TV du salon", "Cuisine")), 2_000, 0)
        // Pause, Se reconnecter (for the lost TV), Arrêter.
        assertEquals(listOf("Pause", "Se reconnecter", "Arrêter"), n.actions.map { it.title.toString() })
        val retrying = CastNotifications.mirroring(app, com.allcast.capture.MirrorService::class.java, MirrorNotice.of(lost, listOf("TV du salon", "Cuisine")), 2_000, 0)
        assertEquals(2, retrying.actions.size)
    }

    @Test fun theTileJoinsTwoTvsAndStillNeverNamesThePrivateApp() {
        val names = tileNames(app, listOf("TV du salon – Philips", "Cuisine"))
        assertEquals("TV du salon + Cuisine", names)
        assertEquals("TV du salon + Cuisine", tileSubtitle(app, TileMode.Casting, names, paused = false, privateApp = false))
        assertEquals("En pause · TV du salon + Cuisine", tileSubtitle(app, TileMode.Casting, names, paused = true, privateApp = false))
        assertEquals("Appli privée masquée", tileSubtitle(app, TileMode.Casting, names, paused = true, privateApp = true))
        assertEquals("TV du salon", tileNames(app, listOf("TV du salon – Philips")))
        assertEquals(null, tileNames(app, emptyList()))
    }
}
