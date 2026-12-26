package com.allcast

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.ScreenSource
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** The photo on the TV, zoomed in, pointed at and drawn on from its page: the real screens and core, over a fake capture. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = MediaCastApp::class)
class PhotoBehaviourTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<MediaCastApp>()
    private val remote get() = app.host.capture!!.remote!!
    private val items = MockupData.gallery.map { it.first }
    private val scene get() = remote.scenes.last()

    /** A cast with the photo [index] on the TV, on the gallery's page. */
    private fun start(index: Int = 4): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true); app.settings.markAsked("media") }
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.seedGallery(FakeGallery(MockupData.gallery))
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        advance(1500)
        vm.openDevice("tv-salon")
        advance(1000)
        click("Photos et vidéos")
        click("Choisir des photos et vidéos")
        onTv(index)
        return vm
    }

    /** The capture shows the item [index]. */
    private fun onTv(index: Int) {
        val item: MediaItem = items[index]
        remote.state.value = remote.state.value.copy(item = item, loading = null)
        remote.photo.value = if (item.type == MediaType.Photo) mockupPhoto(index) else null
        advance(600)
    }

    private fun advance(ms: Long) {
        var t = 0L
        while (t < ms) {
            compose.mainClock.advanceTimeBy(100)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            t += 100
        }
    }

    private fun click(text: String) {
        runCatching { compose.onNodeWithText(text).scrollIntoSight(compose) }
        compose.onNodeWithText(text).performClick()
        advance(1000)
    }

    private fun press(description: String) {
        compose.onNodeWithContentDescription(description).performClick()
        advance(1000)
    }

    private fun tool(name: String) {
        compose.onNode(hasContentDescription(name, substring = true) and hasContentDescription("Ce que fait votre doigt", substring = true)).performClick()
        advance(500)
    }

    private fun back() {
        compose.activity.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        advance(1000)
    }

    /** The photo itself: the only thing on the page whose state is its zoom. */
    private val board get() = compose.onNode(SemanticsMatcher("the photo") {
        it.config.getOrNull(SemanticsProperties.StateDescription)?.let { s -> s == "Photo entière" || s.startsWith("Zoom") } == true
    })

    @Test fun theBarsButtonOpensThePageAndLeavingItGivesTheWholePhotoBack() {
        val vm = start()
        assertTrue("nothing is asked from the gallery", remote.scenes.all { it == null })
        click("Zoomer, pointer, dessiner")
        assertEquals(Page.Photo, vm.nav.value.page)
        press("Agrandir")
        assertEquals(1.5f, scene!!.view.zoom, 0.01f)
        assertEquals(items[4], scene!!.item)
        press("Revoir la photo entière")
        assertTrue(scene!!.view.whole)
        compose.onNodeWithContentDescription("Réduire").assertIsNotEnabled()
        press("Agrandir")
        back()
        assertEquals(Page.Gallery, vm.nav.value.page)
        assertNull(scene)
    }

    @Test fun aVideoHasNoSuchPage() {
        val vm = start(index = 2)
        compose.onNodeWithText("Zoomer, pointer, dessiner").assertDoesNotExist()
        onTv(4)
        click("Zoomer, pointer, dessiner")
        // A video takes the TV (from the notification, or from another way in).
        onTv(2)
        advance(1000)
        assertEquals(Page.Gallery, vm.nav.value.page)
    }

    @Test fun fingersZoomPointAndDraw() {
        start()
        click("Zoomer, pointer, dessiner")
        board.performTouchInput {
            down(0, percentOffset(0.4f, 0.5f)); down(1, percentOffset(0.6f, 0.5f))
            for (i in 1..10) { updatePointerTo(0, percentOffset(0.4f - i * 0.01f, 0.5f)); updatePointerTo(1, percentOffset(0.6f + i * 0.01f, 0.5f)); move() }
            up(0); up(1)
        }
        advance(300)
        assertEquals(2f, scene!!.view.zoom, 0.1f)
        // Twice: back to the whole photo.
        board.performTouchInput { repeat(2) { down(center); advanceEventTime(40); up(); advanceEventTime(80) } }
        advance(800)
        assertTrue(scene!!.view.whole)

        tool("Pointeur")
        board.performTouchInput { down(percentOffset(0.3f, 0.6f)) }
        advance(100)
        assertEquals(0.3f, scene!!.pointer!!.x, 0.01f)
        board.performTouchInput { up() }
        advance(600)
        assertNull(scene!!.pointer)

        tool("Dessin")
        press("Vert")
        board.performTouchInput { down(percentOffset(0.3f, 0.3f)); moveTo(percentOffset(0.5f, 0.5f)); moveTo(percentOffset(0.7f, 0.3f)); up() }
        advance(100)
        assertEquals(3, scene!!.strokes.single().size)
        press("Annuler le dernier trait")
        assertTrue(scene!!.strokes.isEmpty())
        compose.onNodeWithContentDescription("Effacer tout le dessin").assertIsNotEnabled()
    }

    @Test fun nextIsTheNextPhotoWholeAndPlain() {
        val vm = start(index = 1)
        click("Zoomer, pointer, dessiner")
        press("Agrandir")
        press("Suivant")
        // The video in between is not for this page.
        assertEquals(items[3].id, vm.mediaWanted.value?.id ?: remote.state.value.item?.id)
        onTv(3)
        assertEquals(Page.Photo, vm.nav.value.page)
        assertEquals(items[3], scene!!.item)
        assertTrue(scene!!.view.whole)
    }

    @Test fun whilePausedNothingIsDrawnOnAndTheZoomIsKept() {
        val vm = start()
        click("Zoomer, pointer, dessiner")
        press("Agrandir")
        vm.togglePause()
        advance(500)
        assertEquals(Page.Photo, vm.nav.value.page)
        compose.onNodeWithContentDescription("Agrandir").assertIsNotEnabled()
        vm.togglePause()
        advance(500)
        compose.onNodeWithContentDescription("Agrandir").assertIsEnabled()
        assertEquals(1.5f, scene!!.view.zoom, 0.01f)
    }

    @Test fun talkBackMovesAZoomedPhoto() {
        start()
        click("Zoomer, pointer, dessiner")
        assertNull(board.fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions))
        press("Agrandir")
        val x = scene!!.view.x
        val actions = board.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Voir plus à gauche", "Voir plus à droite", "Voir plus haut", "Voir plus bas"), actions.map { it.label })
        compose.runOnUiThread { actions[1].action() }
        advance(100)
        assertTrue(scene!!.view.x > x)
        assertNotNull(scene)
    }

    @Test fun talkBackHasNothingToTapWithoutAName() {
        start()
        val unnamed = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes().filter {
            it.config.getOrNull(SemanticsProperties.ContentDescription).isNullOrEmpty() && it.config.getOrNull(SemanticsProperties.Text).isNullOrEmpty()
        }
        assertEquals(emptyList<Any>(), unnamed.map { it.boundsInRoot })
    }

    @Test fun aZoomUnderWayIsNotForTheNextPhoto() {
        start(index = 1)
        click("Zoomer, pointer, dessiner")
        compose.onNodeWithContentDescription("Agrandir").performClick()
        compose.mainClock.advanceTimeBy(100)
        onTv(3)
        assertEquals(items[3], scene!!.item)
        assertTrue(scene!!.view.whole)
    }

    @Test fun aPhoneThatCannotDrawItShowsTheWholePhotoAsTheTvDoes() {
        val vm = start()
        click("Zoomer, pointer, dessiner")
        press("Agrandir")
        remote.photo.value = mockupPhoto(refused = true)
        advance(500)
        assertTrue(vm.photoBoard.state.value.view.whole)
        compose.onNodeWithText("Zoom impossible sur ce téléphone").assertExists()
    }

    @Test fun allcastClosedWhileTheCastGoesOnGivesTheWholePhotoBack() {
        val vm = start()
        click("Zoomer, pointer, dessiner")
        press("Agrandir")
        assertNotNull(scene)
        val store = ViewModelStore()
        ViewModelProvider.create(store, viewModelFactory { initializer { vm } })[MainViewModel::class]
        store.clear()
        assertNull(scene)
    }

    @Test fun aCastThatStartsOverGoesThroughItsConnectionPage() {
        val vm = start()
        click("Zoomer, pointer, dessiner")
        // The session went, and its connection starts again in the same turn.
        val gate = CompletableDeferred<Unit>()
        app.gate = gate
        compose.runOnUiThread { assertTrue(app.cast.startMirroring(vm.device("tv-salon")!!, ScreenSource.Media, null)) }
        advance(1000)
        assertEquals(Page.Connecting("tv-salon"), vm.nav.value.page)
        gate.complete(Unit)
        advance(1500)
        assertEquals(Page.Gallery, vm.nav.value.page)
    }

    @Test fun stoppingTheCastClosesThePage() {
        val vm = start()
        click("Zoomer, pointer, dessiner")
        vm.stopSession()
        advance(1500)
        assertEquals(Page.Home, vm.nav.value.page)
        assertNull(vm.photoOnTv.value)
    }
}
