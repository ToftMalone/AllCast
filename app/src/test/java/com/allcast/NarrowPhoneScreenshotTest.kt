package com.allcast

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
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
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadows.ShadowLooper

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

    /** « Wi-Fi désactivé » and « Pas connecté » with their line on the phone's hotspot, and the row that names it. */
    private fun home(name: String, discovery: DiscoveryState, vararg whole: Int) {
        compose.shot(name) { it.seedDevices(emptyList(), discovery) }
        whole.forEach(::assertWhole)
        // The page fits: nothing to scroll.
        compose.onNode(hasScrollAction()).assert(SemanticsMatcher("does not scroll") { n ->
            n.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() == 0f
        })
    }

    private val off = DiscoveryState(live = false, wifiOn = false, wifiConnected = false)

    @Test fun wifiOff() = home("Etat-wifi-360", off, R.string.home_wifi_off_body, R.string.home_action_enable_wifi)
    @Test @Config(fontScale = 1.3f)
    fun wifiOffLargeText() = home("Etat-wifi-360-grand-texte", off, R.string.home_wifi_off_body, R.string.home_action_enable_wifi)
    @Test fun notConnected() = home("Etat-wifi-non-connecte-360", off.copy(wifiOn = true), R.string.home_wifi_disconnected_body)
    @Test fun hotspot() = home("Etat-aucun-appareil-partage-360", off.copy(hotspot = true), R.string.home_discovery_done_hotspot)

    private fun miracast(name: String) {
        compose.shot(name, nav = NavState(selected = MockupData.fireTv.id, page = Page.Device(MockupData.fireTv.id))) { vm ->
            vm.seedDevices(listOf(MockupData.fireTv), MockupData.discovery)
            vm.seedPhoneMiracast(PhoneMiracast.System)
        }
        assertWhole(R.string.other_miracast_open_cast)
    }

    /** Every message of the snackbar holds in three lines, the longest shown for review. */
    @Test fun snackbar() {
        lateinit var vm: MainViewModel
        compose.shot("Message-360", nav = NavState(selected = "tv-salon", page = Page.Device("tv-salon"))) {
            vm = it
            it.seedNotice(R.string.cast_error_local_network)
        }
        val messages = listOf(
            R.string.cast_error_local_network, R.string.cast_error_unreachable, R.string.cast_error_refused, R.string.cast_error_unanswered,
            R.string.cast_error_busy, R.string.cast_error_pairing, R.string.cast_error_wrong_codes, R.string.cast_error_too_many_tries,
            R.string.cast_error_not_supported, R.string.cast_error_stream, R.string.cast_error_lost, R.string.cast_error_no_wifi,
            R.string.cast_error_capture, R.string.cast_error_media, R.string.cast_error_failed, R.string.cast_error_receiver_changed,
            R.string.cast_error_not_authentic, R.string.cast_error_not_on_lan, R.string.cast_ended_by_tv, R.string.cast_capture_stopped,
            R.string.cast_media_stopped, R.string.cast_stopped_locked, R.string.cast_sound_needs_permission,
            R.string.media_failed_gone, R.string.media_failed_unreadable, R.string.media_failed_unsupported,
            R.string.share_nothing, R.string.mirror_device_gone, R.string.mirror_not_receivable, R.string.pin_not_awaited, R.string.other_miracast_open_failed,
            R.string.busy_unanswered,
        )
        val tooLong = messages.mapNotNull { id ->
            vm.seedNotice(id)
            repeat(5) {
                compose.mainClock.advanceTimeBy(100)
                ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            }
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(text(id)), useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            "${layouts.single().lineCount} lines: ${text(id)}".takeIf { layouts.single().lineCount > 3 }
        }
        assertEquals(emptyList<String>(), tooLong)
    }

    @Test fun miracast() = miracast("Miracast-360")
    @Test @Config(fontScale = 1.3f)
    fun miracastLargeText() = miracast("Miracast-360-grand-texte")
}
