package com.allcast

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.PauseReason
import com.allcast.model.SessionStatus
import com.allcast.ui.miracast.PhoneMiracast
import com.allcast.update.AppUpdater
import com.allcast.update.UpdateInfo
import com.allcast.update.UpdateState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The application whose update is downloaded and waits for Android's permission to install it. */
class WaitingUpdateApp : FakeApp() {
    override val updater by lazy {
        object : AppUpdater(this@WaitingUpdateApp, BuildConfig.VERSION_NAME) {
            override val state = MutableStateFlow<UpdateState>(UpdateState.NeedsPermission(UpdateInfo("9.9", "v9.9", "", "", 0, null)))
            override suspend fun check() = Unit
            override suspend fun findNewer(): UpdateInfo? = null
            override suspend fun install() = Unit
        }
    }
}

/**
 * The pages whose buttons are short of room, on a 360 dp phone, at the normal text size and at Android's 1.3: no label
 * is cut. No mockup, references for review.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w360dp-h800dp-xhdpi", application = FakeApp::class)
class NarrowPhoneScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private fun text(id: Int) = ApplicationProvider.getApplicationContext<FakeApp>().getString(id)

    /** The button's label shows whole: no line of it ends with an ellipsis. */
    private fun assertWhole(id: Int) {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNode(hasText(text(id)), useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        assertFalse(text(id), (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
    }

    private fun session(name: String) {
        compose.shot(name) { vm ->
            vm.seedMockupSession("tv-salon", elapsedMs = 60_000, status = SessionStatus.Paused, pauseReason = PauseReason.User, tvCard = true)
        }
        assertWhole(R.string.session_resume)
        assertWhole(R.string.session_stop)
    }

    @Test fun session() = session("Session-pause-360")
    @Test @Config(fontScale = 1.3f)
    fun sessionLargeText() = session("Session-pause-360-grand-texte")

    private fun update(name: String) {
        compose.shot(name)
        assertWhole(R.string.update_open_setting)
        assertWhole(R.string.update_later)
        // Side by side, one height, whichever takes two lines.
        val heights = listOf(R.string.update_open_setting, R.string.update_later).map {
            compose.onNode(hasText(text(it)) and hasClickAction()).fetchSemanticsNode().size.height
        }
        assertEquals(heights[0], heights[1])
        assertTrue("$heights", heights[0] / compose.density.density >= 48f)
    }

    @Test @Config(application = WaitingUpdateApp::class)
    fun update() = update("Maj-autorisation-360")
    @Test @Config(application = WaitingUpdateApp::class, fontScale = 1.3f)
    fun updateLargeText() = update("Maj-autorisation-360-grand-texte")

    private fun miracast(name: String) {
        compose.shot(name, nav = NavState(selected = MockupData.fireTv.id, page = Page.Device(MockupData.fireTv.id))) { vm ->
            vm.seedDevices(listOf(MockupData.fireTv), MockupData.discovery)
            vm.seedPhoneMiracast(PhoneMiracast.System)
        }
        assertWhole(R.string.other_miracast_open_cast)
    }

    @Test fun miracast() = miracast("Miracast-360")
    @Test @Config(fontScale = 1.3f)
    fun miracastLargeText() = miracast("Miracast-360-grand-texte")
}
