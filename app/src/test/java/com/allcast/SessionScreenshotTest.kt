package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import com.allcast.model.SessionStatus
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
    private fun session(name: String, dark: Boolean, status: SessionStatus = SessionStatus.Live, shown: Long = 767_000, expanded: Boolean = false) =
        compose.shot(name, dark = dark, advanceMs = ADVANCE) { vm ->
            vm.sessionInfoExpanded.value = expanded
            vm.seedMockupSession("tv-salon", elapsedMs = shown - ADVANCE - FIRST_FRAME + 500, status = status)
        }

    @Test fun session() = session("Session", dark = false)
    @Test fun sessionDark() = session("Session-sombre", dark = true)

    @Test @Config(qualifiers = "+h1216dp")
    fun sessionInfos() = session("Session-infos", dark = false, expanded = true)
    @Test @Config(qualifiers = "+h1216dp")
    fun sessionInfosDark() = session("Session-infos-sombre", dark = true, expanded = true)

    @Test fun lost() = session("Etat-connexion-perdue", dark = false, status = SessionStatus.Lost)
    @Test fun lostDark() = session("Etat-connexion-perdue-sombre", dark = true, status = SessionStatus.Lost)

    @Test fun protectedContent() = session("Etat-contenu-protege", dark = false, status = SessionStatus.Protected, shown = 192_000)
    @Test fun protectedContentDark() = session("Etat-contenu-protege-sombre", dark = true, status = SessionStatus.Protected, shown = 192_000)

    private companion object {
        const val ADVANCE = 4300L
        const val FIRST_FRAME = 660L
    }
}
