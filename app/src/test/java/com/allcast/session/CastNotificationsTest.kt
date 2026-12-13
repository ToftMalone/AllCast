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
        assertEquals("Reconnexion…" to "Connexion à TV du salon perdue", shown(live.copy(status = SessionStatus.Lost, retry = 2)))
        // The attempts are over: « Se reconnecter » is up to the user.
        assertEquals("Diffusion interrompue" to "Connexion à TV du salon perdue", shown(live.copy(status = SessionStatus.Lost, retry = 0)))
    }
}
