package com.allcast

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.ProjectionGrant
import com.allcast.cast.RunningApp
import com.allcast.cast.TvAnswer
import com.allcast.data.MediaAccess
import com.allcast.model.DeviceState
import com.allcast.model.MediaFailure
import com.allcast.model.MediaOnTv
import com.allcast.model.Protocol
import com.allcast.model.ScreenSource
import com.allcast.ui.AllcastApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper

/** « Partager » to Allcast through the real screens and the real core, short of the other app and the TV. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = ShareApp::class)
class ShareBehaviourTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<ShareApp>()
    private val nb = '\u00a0'
    private val card = "3 photos à diffuser$nb: choisissez une${nb}TV"

    /** No right to see the gallery, never asked: a share needs none. */
    private fun start(onboarded: Boolean = true, gallery: FakeGallery = FakeGallery(MockupData.gallery, MediaAccess.None, MediaAccess.None)): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(onboarded) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.seedGallery(gallery)
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        advance(1500)
        return vm
    }

    private fun advance(ms: Long) {
        var t = 0L
        while (t < ms) {
            compose.mainClock.advanceTimeBy(100)
            ShadowLooper.idleMainLooper(100, TimeUnit.MILLISECONDS)
            t += 100
        }
    }

    private fun share(vararg names: String, tooMany: Int = 0) {
        app.share.receive(names.map { "content://com.other/$it" }, 0, tooMany)
        advance(1500)
    }

    private fun three() = share("photo1", "photo2", "photo3")

    private fun click(text: String) {
        runCatching { compose.onNodeWithText(text).scrollIntoSight(compose) }
        compose.onNode(hasText(text) and hasClickAction()).performClick()
        advance(1500)
    }

    private fun press(description: String) {
        compose.onNodeWithContentDescription(description).performClick()
        advance(1000)
    }

    private fun castScreen(vm: MainViewModel) {
        vm.openDevice("tv-salon")
        vm.startMirroring("tv-salon")
        advance(300)
        app.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advance(1000)
        assertEquals(false, vm.session.value?.isMedia)
    }

    /** Taps the TV's card on the home screen. */
    private fun chooseTv() = click("TV du salon – Philips")

    @Test fun aShareWaitsForTheTvThenItsFirstItemShows() {
        val vm = start()
        vm.open(Page.Settings)
        advance(500)
        three()
        assertEquals(Page.Home, vm.nav.value.page)
        compose.onNodeWithText(card).assertIsDisplayed()
        assertNull(vm.connect.value)
        assertNull(app.host.capture)

        app.gate = CompletableDeferred()
        chooseTv()
        assertEquals(Page.Connecting("tv-salon"), vm.nav.value.page)
        assertNull("no consent", app.cast.requests.value)
        app.gate!!.complete(Unit)
        advance(1500)
        assertEquals(Page.Gallery, vm.nav.value.page)
        val items = vm.share.value!!.items
        assertEquals(listOf("show ${items[0].id}"), app.shown())
        // The gallery's permission is not asked, nor missed.
        assertNull(Shadows.shadowOf(compose.activity).lastRequestedPermission)
        compose.onNodeWithText("Autorisez l’accès à vos photos et vidéos").assertDoesNotExist()
        compose.onNodeWithText("Partage$nb: 3 photos").assertIsDisplayed()
        // The two others are its neighbours, read in advance.
        assertEquals(listOf(items[1]), app.host.capture!!.remote!!.prepared)
        press("Suivant")
        press("Suivant")
        compose.onNodeWithContentDescription("Suivant").assertIsNotEnabled()
        press("Précédent")
        press("Photo partagée, 1 sur 3")
        assertEquals(listOf(0, 1, 2, 1, 0).map { "show ${items[it].id}" }, app.shown())
    }

    @Test fun theShareGoesWithItsCast() {
        val vm = start()
        three()
        chooseTv()
        vm.stopSession()
        advance(2000)
        assertNull(vm.share.value)
        compose.onNodeWithText(card).assertDoesNotExist()
        assertEquals(ScreenSource.WholeScreen, vm.source.value)
        // A TV tapped again only opens its page.
        chooseTv()
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        assertNull(vm.connect.value)
    }

    @Test fun droppedItIsGoneAndStartsNothing() {
        val vm = start()
        three()
        press("Abandonner ce partage")
        compose.onNodeWithText(card).assertDoesNotExist()
        chooseTv()
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        assertNull(vm.session.value)
    }

    @Test fun aCancelledConnectionKeepsItAndTheTvsPageOffersIt() {
        val vm = start()
        three()
        app.gate = CompletableDeferred()
        chooseTv()
        click("Annuler")
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        app.gate = null
        click("Diffuser 3 photos")
        assertEquals(Page.Gallery, vm.nav.value.page)
        assertEquals(1, app.shown().size)
    }

    @Test fun duringACastOfPhotosItShowsAtOnce() {
        val vm = start(gallery = FakeGallery(MockupData.gallery))
        runBlocking { app.settings.markAsked("media") }
        vm.setSource(ScreenSource.Media)
        vm.startMirroring("tv-salon")
        advance(1500)
        vm.showMedia(MockupData.gallery[4].first)
        vm.home()
        advance(1000)
        share("photo1", "video2-12", "text")
        assertEquals(Page.Gallery, vm.nav.value.page)
        val items = vm.share.value!!.items
        assertEquals("show ${items[0].id}", app.shown().last())
        compose.onNodeWithText("Partage$nb: 2 photos et vidéos").assertIsDisplayed()
        compose.onNodeWithText("1 fichier laissé de côté$nb: Allcast ne peut pas l’afficher.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Vidéo partagée, 2 sur 2, durée 0:12").assertExists()

        // The phone's whole gallery, a photo of it, and back.
        click("Toute la galerie")
        press("Photo du 5 décembre 2025, 17:12")
        press("Suivant")
        assertEquals("show ${MockupData.gallery[5].first.id}", app.shown().last())
        click("Revenir au partage")
        press("Photo partagée, 1 sur 2")
        press("Suivant")
        assertEquals("show ${items[1].id}", app.shown().last())
        // Another share takes its place, and shows.
        click("Toute la galerie")
        share("photo9")
        assertEquals("show ${vm.share.value!!.items.single().id}", app.shown().last())
        compose.onNodeWithText("Partage$nb: 1 photo").assertIsDisplayed()
        compose.onNodeWithText("Toute la galerie").assertIsDisplayed()
    }

    @Test fun duringACastOfTheScreenItAsksFirst() {
        val vm = start()
        castScreen(vm)
        vm.home()
        three()
        assertEquals(Page.Session, vm.nav.value.page)
        assertEquals(false, vm.session.value?.isMedia)
        assertTrue(app.shown().isEmpty())
        compose.onNodeWithText("Votre écran est diffusé sur «${nb}TV du salon – Philips$nb». Ce partage prendrait sa place.").assertIsDisplayed()
        // Another TV tapped takes nothing by itself while the screen is on this one.
        vm.pickDevice("chromecast-bureau")
        advance(1000)
        assertEquals("tv-salon", vm.session.value?.deviceId)
        assertNull(vm.connect.value)
        vm.openSession()
        advance(1000)
        click("Remplacer l’écran")
        assertEquals(true, vm.session.value?.isMedia)
        assertEquals(Page.Gallery, vm.nav.value.page)
        assertEquals("show ${vm.share.value!!.items[0].id}", app.shown().last())
    }

    @Test fun theScreensCastEndedTheShareStillWaits() {
        val vm = start()
        castScreen(vm)
        three()
        vm.stopSession()
        advance(2000)
        compose.onNodeWithText(card).assertIsDisplayed()
    }

    @Test fun aMiracastDeviceSaysItCannot() {
        val vm = start()
        three()
        vm.pickDevice("tv-cuisine")
        advance(1500)
        assertEquals(Page.Device("tv-cuisine"), vm.nav.value.page)
        assertNull(vm.connect.value)
        compose.onNodeWithText("Votre partage ne peut pas aller ici").assertIsDisplayed()
        click("Choisir une autre TV")
        assertEquals(Page.Home, vm.nav.value.page)
        compose.onNodeWithText(card).assertIsDisplayed()
    }

    @Test fun nothingToShowIsSaid() {
        val vm = start()
        share("text")
        compose.onNodeWithText("Rien à afficher dans ce partage", substring = true).assertIsDisplayed()
        assertNull(vm.share.value)
    }

    @Test fun whileItIsReadTheHomeScreenSaysSoAndATvTappedOnlyOpens() {
        val vm = start()
        app.reading = CompletableDeferred()
        three()
        compose.onNodeWithText("Lecture de votre partage…").assertIsDisplayed()
        chooseTv()
        assertNull(vm.connect.value)
        // Read meanwhile, its page offers it, not the screen.
        app.reading!!.complete(Unit)
        advance(500)
        compose.onNodeWithText("Diffuser 3 photos").assertIsDisplayed()
        app.reading = CompletableDeferred()
        three()
        app.reading!!.complete(Unit)
        advance(1500)
        compose.onNodeWithText(card).assertIsDisplayed()
    }

    @Test fun nothingInTheShareLeavesTheTvsPageAsItWas() {
        val vm = start()
        app.reading = CompletableDeferred()
        share("text")
        chooseTv()
        app.reading!!.complete(Unit)
        advance(500)
        assertEquals(ScreenSource.WholeScreen, vm.source.value)
    }

    /** The TV ended the cast while the phone was locked: the page that closes asks for nothing. */
    @Test fun theCastOverTheGallerysPermissionIsNotAsked() {
        start()
        three()
        chooseTv()
        app.cast.stopSession()
        ShadowLooper.idleMainLooper(1000, TimeUnit.MILLISECONDS)
        advance(1500)
        assertNull(app.share.share.value)
        assertNull(Shadows.shadowOf(compose.activity).lastRequestedPermission)
        compose.onNodeWithText("Recommandé").assertIsDisplayed()
    }

    @Test fun itWaitsForTheIntroduction() {
        val vm = start(onboarded = false)
        three()
        compose.onNodeWithText(card).assertDoesNotExist()
        assertNotNull(vm.share.value)
        vm.updateSettings { setOnboardingDone(true) }
        repeat(20) { Thread.sleep(20); advance(100) }
        advance(1500)
        compose.onNodeWithText(card).assertIsDisplayed()
    }

    @Test fun aNewPageFindsTheShareOfTheCastThatRuns() {
        val vm = start()
        three()
        chooseTv()
        vm.home()
        advance(500)
        // Allcast swiped away, the cast going on, then opened again.
        app.share.leave()
        val again = MainViewModel(app)
        advance(500)
        assertEquals("no share played again", Page.Home, again.nav.value.page)
        assertEquals(1, app.shown().size)
        val items = again.share.value!!.items
        again.nextMedia()
        assertEquals("show ${items[1].id}", app.shown().last())
    }

    @Test fun aFileThatIsGoneIsSaidAndPassedOver() {
        val vm = start()
        three()
        chooseTv()
        val items = vm.share.value!!.items
        val remote = app.host.capture!!.remote!!
        remote.state.value = MediaOnTv(item = items[0], failure = MediaOnTv.Failed(items[1], MediaFailure.Gone, 1))
        advance(500)
        compose.onNodeWithText("Allcast ne trouve plus cet élément sur le téléphone. Choisissez-en un autre.").assertIsDisplayed()
        press("Suivant")
        assertEquals("show ${items[2].id}", app.shown().last())
        assertFalse(app.cast.journal.text("").contains("com.other"))
    }

    /** The living-room TV announces that YouTube runs on it, and answers [answer] once asked. */
    private fun busyTv(vm: MainViewModel, answer: suspend () -> TvAnswer = { TvAnswer.Runs(RunningApp("YouTube")) }) {
        app.protocol.inUse = answer
        vm.seedDevices(
            MockupData.devices().map { d ->
                if (d.id != "tv-salon") d else d.copy(state = DeviceState.Busy, activity = "YouTube", endpoints = d.endpoints.map { it.copy(busy = it.protocol == Protocol.GoogleCast) })
            },
            DiscoveryState(ssid = MockupData.SSID, live = false),
        )
        advance(500)
    }

    @Test fun aTvInUseIsAskedAboutAndKeepingItKeepsTheShare() {
        val vm = start()
        busyTv(vm)
        three()
        chooseTv()
        assertNotNull(vm.busyQuestion.value)
        assertNull(app.host.capture)
        click("Annuler")
        assertNull(vm.busyQuestion.value)
        assertFalse(app.cast.casting)
        assertEquals(Page.Device("tv-salon"), vm.nav.value.page)
        click("Diffuser 3 photos")
        click("Remplacer")
        assertEquals(Page.Gallery, vm.nav.value.page)
        assertEquals("show ${vm.share.value!!.items[0].id}", app.shown().last())
    }

    @Test fun droppedWhileTheTvIsAskedNothingStarts() {
        val vm = start()
        val answer = CompletableDeferred<TvAnswer>()
        busyTv(vm) { answer.await() }
        three()
        chooseTv()
        assertTrue(app.cast.casting)
        vm.back()
        advance(500)
        press("Abandonner ce partage")
        answer.complete(TvAnswer.Free)
        advance(1500)
        assertFalse(app.cast.casting)
        assertNull(app.host.capture)
        assertEquals(Page.Home, vm.nav.value.page)
    }

    @Test fun aShareTakesAwayTheQuestionOfAnEarlierCast() {
        val vm = start()
        busyTv(vm)
        vm.openDevice("tv-salon")
        vm.startMirroring("tv-salon")
        advance(500)
        assertNotNull(vm.busyQuestion.value)
        three()
        assertNull(vm.busyQuestion.value)
        assertFalse(app.cast.casting)
        assertEquals(Page.Home, vm.nav.value.page)
        compose.onNodeWithText(card).assertIsDisplayed()
    }

    @Test fun aShareStopsTheTestOfTheTv() {
        val vm = start()
        vm.openDevice("tv-salon")
        vm.openTvTest("tv-salon")
        advance(500)
        assertTrue(vm.startTvTest("tv-salon"))
        advance(2000)
        assertTrue(app.cast.casting)
        three()
        assertFalse(app.cast.casting)
        assertNull(vm.tvTest.value)
        assertEquals(Page.Home, vm.nav.value.page)
        compose.onNodeWithText(card).assertIsDisplayed()
    }

    /** The cast is on before the share is read: its page waits for it, and Android's permission is not asked. */
    @Test fun aShareStillReadAsksForNoPermission() {
        val vm = start()
        app.reading = CompletableDeferred()
        three()
        chooseTv()
        assertTrue(vm.startMirroring("tv-salon"))
        advance(1500)
        assertEquals(Page.Gallery, vm.nav.value.page)
        assertNull(Shadows.shadowOf(compose.activity).lastRequestedPermission)
        app.reading!!.complete(Unit)
        advance(1500)
        assertNull(Shadows.shadowOf(compose.activity).lastRequestedPermission)
        compose.onNodeWithText("Partage$nb: 3 photos").assertIsDisplayed()
        assertEquals("show ${vm.share.value!!.items[0].id}", app.shown().last())
    }

    /** « Précédent » and « Suivant » on the photo's page: the share's own photos, its videos passed over. */
    @Test fun thePhotosPageStaysInTheShare() {
        val vm = start()
        share("photo1", "video2", "photo3")
        chooseTv()
        val items = vm.share.value!!.items
        assertEquals(items[2], vm.nextMedia(photosOnly = true))
        advance(500)
        assertNull(vm.nextMedia(photosOnly = true))
        assertEquals(items[0], vm.previousMedia(photosOnly = true))
    }
}
