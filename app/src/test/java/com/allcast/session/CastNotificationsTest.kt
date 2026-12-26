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

/** The mirroring notification's title follows the state, and the user's own pause says the time cast so far. */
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
        assertEquals("Diffusion en pause" to "Sur TV du salon · 12:47", shown(paused))
        assertEquals(
            "Diffusion en pause" to "Sur TV du salon · Pendant l’appel",
            shown(paused.copy(pauseReason = PauseReason.Call)),
        )
        assertEquals("Reconnexion…" to "Connexion à TV du salon perdue", shown(live.copy(status = SessionStatus.Lost, retry = 2)))
        // The attempts are over: « Se reconnecter » is up to the user.
        assertEquals("Diffusion interrompue" to "Connexion à TV du salon perdue", shown(live.copy(status = SessionStatus.Lost, retry = 0)))
        // The phone itself off the Wi-Fi: the cast resumes by itself.
        assertEquals(
            "Diffusion interrompue" to "Reprise au retour du Wi-Fi · TV du salon",
            shown(live.copy(status = SessionStatus.Lost, awaitsWifi = true)),
        )
    }

    @Test fun photosAndVideosAreSaidWithoutTheirNames() {
        val media = live.copy(source = ScreenSource.Media)
        assertEquals("Diffusion de photos et vidéos" to "Sur TV du salon", shown(media))
        assertEquals("Diffusion en pause" to "Sur TV du salon · 12:47", shown(media.copy(status = SessionStatus.Paused, pauseReason = PauseReason.User, pausedSince = 768_000)))
        val connecting = CastNotifications.connecting(app, com.allcast.capture.MirrorService::class.java, media = true)
        assertEquals("Diffusion de photos et vidéos", connecting.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
    }

    @Test fun theTvTestIsNotACast() {
        val n = CastNotifications.testing(app, com.allcast.capture.MirrorService::class.java)
        assertEquals("Test de la TV", n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals("Une image de test passe sur la TV quelques secondes", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        // Only « Arrêter ».
        assertEquals(1, n.actions.size)
    }

    @Test fun aPrivateAppIsNamedOnThePhoneButNotOnTheLockScreen() {
        val private = live.copy(status = SessionStatus.Paused, pauseReason = PauseReason.Private, pausedSince = 768_000, privateApp = "Ma Banque")
        assertEquals("Appli privée masquée" to "Sur TV du salon · Ma Banque", shown(private))
        val n = CastNotifications.mirroring(app, com.allcast.capture.MirrorService::class.java, MirrorNotice.of(private, "TV du salon"), 2_000, 0)
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        val public = n.publicVersion!!
        assertEquals("Sur TV du salon", public.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        // No Pause / Reprendre: only Arrêter.
        assertEquals(1, n.actions.size)
        // Its name not known: only the TV, the title says the rest.
        assertEquals(
            "Appli privée masquée" to "Sur TV du salon",
            shown(private.copy(privateApp = null)),
        )
    }

    @Test fun theTileNeverNamesThePrivateApp() {
        assertEquals("Appli privée masquée", tileSubtitle(app, TileMode.Casting, "TV du salon", paused = true, privateApp = true))
        assertEquals("En pause · TV du salon", tileSubtitle(app, TileMode.Casting, "TV du salon", paused = true, privateApp = false))
        assertEquals("TV du salon", tileSubtitle(app, TileMode.Casting, "TV du salon", paused = false, privateApp = false))
        assertEquals("Connexion perdue", tileSubtitle(app, TileMode.Lost, "TV du salon", paused = false, privateApp = false))
        assertEquals("En attente du Wi-Fi", tileSubtitle(app, TileMode.Lost, "TV du salon", paused = false, privateApp = false, awaitsWifi = true))
    }

    /** A channel made in another language (the phone's language changed since) takes the current one's name. */
    @Test fun theChannelFollowsTheLanguage() {
        val nm = app.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(
            android.app.NotificationChannel(CastNotifications.CHANNEL, "Cast in progress", android.app.NotificationManager.IMPORTANCE_LOW),
        )
        CastNotifications.ensureChannel(app)
        val channel = nm.getNotificationChannel(CastNotifications.CHANNEL)
        assertEquals("Diffusion en cours", channel.name.toString())
        assertEquals(app.getString(com.allcast.R.string.settings_notif_channel_desc), channel.description)
    }

    /** Only Allcast's own intents choose the page: another app's com.allcast.extra.OPEN, without the token, is ignored. */
    @Test fun onlyOwnIntentsChooseThePage() {
        val own = CastNotifications.withPage(android.content.Intent(), CastNotifications.OPEN_HOME)
        assertEquals(
            CastNotifications.OPEN_HOME,
            CastNotifications.pageToOpen(own.getStringExtra(CastNotifications.EXTRA_OPEN), own.getStringExtra(CastNotifications.EXTRA_OPEN_TOKEN)),
        )
        assertEquals(null, CastNotifications.pageToOpen(CastNotifications.OPEN_HOME, null))
        assertEquals(null, CastNotifications.pageToOpen(CastNotifications.OPEN_SESSION, "0123456789abcdef0123456789abcdef"))
        assertEquals(null, CastNotifications.pageToOpen(null, CastNotifications.openToken))
    }
}
