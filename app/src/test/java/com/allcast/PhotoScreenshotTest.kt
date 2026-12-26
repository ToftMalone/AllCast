package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.PauseReason
import com.allcast.model.PhotoColor
import com.allcast.model.PhotoView
import com.allcast.model.SessionStatus
import com.allcast.ui.media.PhotoBoard
import com.allcast.ui.media.PhotoTool
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** The page of the photo on the TV: zoom, pointer, drawing, and what it says when something cannot be done. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class PhotoScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private fun page(name: String, dark: Boolean = false, seed: (MainViewModel) -> Unit = { it.seedMockupPhoto() }, board: PhotoBoard.() -> Unit = {}) =
        compose.shot(name, dark = dark) { vm ->
            runBlocking { ApplicationProvider.getApplicationContext<FakeApp>().settings.markAsked("media") }
            seed(vm)
            // The board is given the photo by the view model's own flow.
            ShadowLooper.idleMainLooper()
            vm.photoBoard.board()
        }

    private fun PhotoBoard.draw() {
        use(PhotoTool.Draw)
        startStroke(0.35f, 0.4f)
        for (i in 1..60) extendStroke(0.35f + i * 0.004f, 0.4f + 0.1f * sin(i / 8f))
        endStroke()
        use(PhotoColor.Yellow)
        startStroke(0.6f, 0.75f); extendStroke(0.72f, 0.6f); endStroke()
        use(PhotoColor.White)
        startStroke(0.3f, 0.8f); endStroke()
    }

    @Test fun whole() = page("Photo-entiere")
    @Test fun zoomed() = page("Photo-zoom") { zoom(PhotoView(), 2.5f, 0.4f, 0.6f) }
    @Test fun zoomedDark() = page("Photo-zoom-sombre", true) { zoom(PhotoView(), 2.5f, 0.4f, 0.6f) }
    @Test fun pointer() = page("Photo-pointeur") { use(PhotoTool.Pointer); point(0.6f, 0.35f) }
    @Test fun drawing() = page("Photo-dessin") { draw() }
    @Test fun drawingZoomed() = page("Photo-dessin-zoom") { draw(); zoom(PhotoView(), 2f, 0.5f, 0.4f) }

    @Test @Config(qualifiers = "en-w390dp-h844dp-xhdpi")
    fun drawingEnglish() = page("Photo-dessin-en") { draw() }

    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun narrow() = page("Photo-etroit") { zoom(PhotoView(), 8f) }

    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun narrowDrawing() = page("Photo-etroit-dessin") { draw() }

    private fun delayed(vm: MainViewModel) {
        vm.seedDevices(MockupData.devices() + MockupData.delayedTv, MockupData.discovery)
        vm.seedMockupPhoto(id = MockupData.delayedTv.id)
    }
    @Test fun delayed() = page("Photo-differe", seed = ::delayed)

    @Test @Config(qualifiers = "fr-w360dp-h800dp-xhdpi", fontScale = 1.3f)
    fun delayedNarrow() = page("Photo-differe-etroit", seed = ::delayed)

    @Test fun refused() = page("Photo-refusee", seed = { it.seedMockupPhoto(mockupPhoto(refused = true)) })
    @Test fun upright() = page("Photo-verticale", seed = { it.seedMockupPhoto(mockupPhoto(width = 3000, height = 4000)) }) { zoom(PhotoView(), 2f) }
    @Test fun paused() = page("Photo-pause", seed = { it.seedMockupPhoto(status = SessionStatus.Paused, pauseReason = PauseReason.User) })
    @Test fun lost() = page("Photo-perdue", seed = { it.seedMockupPhoto(status = SessionStatus.Lost) })
}
