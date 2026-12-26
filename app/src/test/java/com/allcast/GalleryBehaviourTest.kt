package com.allcast

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.allcast.cast.CastController
import com.allcast.cast.CastControllerTest
import com.allcast.cast.CastRegistry
import com.allcast.cast.CastResult
import com.allcast.cast.ProjectionGrant
import com.allcast.data.MediaAccess
import com.allcast.data.MediaSource
import com.allcast.data.ThemeMode
import com.allcast.model.MediaFailure
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.PauseReason
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStatus
import com.allcast.model.VideoPlayback
import com.allcast.ui.AllcastApp
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/** The application whose casting core is the real one, over the core tests' fake phone and TV. */
class MediaCastApp : FakeApp() {
    /** While set, the TV does not answer a connection. */
    var gate: CompletableDeferred<Unit>? = null
    internal val host = CastControllerTest.FakeHost(SystemClock::elapsedRealtime)
    override val cast by lazy {
        val protocol = CastControllerTest.FakeProtocol(behaviour = {
            gate?.await()
            CastResult.Ok(CastControllerTest.FakeConnection())
        })
        CastController(host, CastRegistry(listOf(protocol)), CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))
    }

    /** What the capture was asked about the photos and videos. */
    fun shown() = host.capture!!.trace.filter { it.startsWith("show") }
}

/**
 * « Photos et vidéos » from end to end short of the TV: the real core over fakes, the pages it opens and leaves, the
 * gallery's tiles and bar, what TalkBack is given, and Android's permission.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = MediaCastApp::class)
class GalleryBehaviourTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<MediaCastApp>()
    private val tv = Page.Device("tv-salon")
    private val gallery = FakeGallery(MockupData.gallery)
    private val items = MockupData.gallery.map { it.first }

    private fun start(asked: Boolean = true, setup: (MainViewModel) -> Unit = {}): MainViewModel {
        runBlocking {
            app.settings.setOnboardingDone(true)
            if (asked) app.settings.markAsked("media") else forgetSettings()
        }
        val vm = MainViewModel(app)
        vm.seedMockup()
        vm.seedGallery(gallery)
        setup(vm)
        compose.mainClock.autoAdvance = false
        compose.setContent { AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp)) }
        advance(1500)
        return vm
    }

    /** The settings' store outlives a test in the same JVM: back to a phone where Allcast asked nothing yet. */
    @Suppress("UNCHECKED_CAST")
    private suspend fun forgetSettings() {
        val get = Class.forName("com.allcast.data.SettingsRepositoryKt").declaredMethods.first { it.returnType == DataStore::class.java }
        get.isAccessible = true
        (get.invoke(null, app) as DataStore<Preferences>).edit { it.remove(stringSetPreferencesKey("asked_permissions")) }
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
        runCatching { compose.onNodeWithText(text).performScrollTo() }
        compose.onNodeWithText(text).performClick()
        advance(1000)
    }

    private fun press(description: String) {
        compose.onNodeWithContentDescription(description).performClick()
        advance(1000)
    }

    private fun back() {
        compose.activity.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        advance(1000)
    }

    /** From the TV's page, by the third choice. */
    private fun castMedia(vm: MainViewModel) {
        vm.openDevice("tv-salon")
        advance(1000)
        click("Photos et vidéos")
        click("Choisir des photos et vidéos")
    }

    private fun castScreen(vm: MainViewModel) {
        vm.openDevice("tv-salon")
        vm.startMirroring("tv-salon")
        advance(300)
        app.cast.onConsent(ProjectionGrant(-1, null), audioGranted = true)
        advance(1000)
        assertEquals(Page.Session, vm.nav.value.page)
    }

    // Navigation.

    @Test fun theThirdChoiceOpensTheGalleryWithoutAnyConsent() {
        val vm = start()
        castMedia(vm)
        assertNull(app.cast.requests.value)
        assertEquals(Page.Gallery, vm.nav.value.page)
        assertEquals(ScreenSource.Media, vm.session.value?.source)
        assertEquals(listOf(Page.Home, tv), vm.backTrail())
        compose.onNodeWithContentDescription("Choisissez une photo ou une vidéo, en attendant, la TV indique que vous choisissez").assertIsDisplayed()
    }

    @Test fun theCastsPageOpensFromTheGalleryAndReturnsToIt() {
        val vm = start()
        castMedia(vm)
        press("Voir la diffusion")
        assertEquals(Page.Session, vm.nav.value.page)
        back()
        assertEquals(Page.Gallery, vm.nav.value.page)
        press("Voir la diffusion")
        // The page's own way back to the gallery.
        compose.onNode(hasText("Photos et vidéos") and hasClickAction()).performClick()
        advance(1000)
        assertEquals(Page.Gallery, vm.nav.value.page)
        press("Retour")
        assertEquals(tv, vm.nav.value.page)
        // The cast goes on: its page leads back to the gallery.
        assertTrue(vm.session.value!!.isMedia)
        click("Choisir des photos et vidéos")
        assertEquals(Page.Gallery, vm.nav.value.page)
        back()
        back()
        assertEquals(NavState(), vm.nav.value)
    }

    @Test fun fromTheNotificationBackNeverGoesRoundInACircle() {
        val vm = start()
        castMedia(vm)
        vm.home()
        advance(1000)
        vm.openSession()
        advance(1000)
        assertEquals(Page.Gallery, vm.nav.value.page)
        back()
        assertEquals(tv, vm.nav.value.page)
        back()
        assertEquals(Page.Home, vm.nav.value.page)
        assertFalse(vm.back())
    }

    @Test fun theSameForACastOfTheScreen() {
        val vm = start()
        castScreen(vm)
        vm.home()
        advance(1000)
        vm.openSession()
        advance(1000)
        assertEquals(Page.Session, vm.nav.value.page)
        press("Retour")
        assertEquals(tv, vm.nav.value.page)
        back()
        assertEquals(Page.Home, vm.nav.value.page)
    }

    @Test fun switchingFromTheScreenNeverPassesByTheHomeScreen() {
        val vm = start()
        castScreen(vm)
        app.gate = CompletableDeferred()
        val pages = ArrayList<Page>()
        val job = CoroutineScope(Dispatchers.Main.immediate).launch { vm.nav.collect { pages += it.page } }
        click("Photos et vidéos")
        assertEquals(Page.Connecting("tv-salon"), vm.nav.value.page)
        app.gate!!.complete(Unit)
        advance(1500)
        assertEquals(Page.Gallery, vm.nav.value.page)
        assertFalse("$pages", Page.Home in pages)
        assertEquals(listOf(Page.Home, tv), vm.backTrail())
        job.cancel()
    }

    @Test fun aCancelledSwitchComesBackToTheTvsPage() {
        val vm = start()
        castScreen(vm)
        // Its page opened from the home screen: the TV's page is not on the way back yet.
        vm.home()
        vm.openSession()
        advance(1000)
        app.gate = CompletableDeferred()
        click("Photos et vidéos")
        click("Annuler")
        assertNull(vm.session.value)
        assertEquals(tv, vm.nav.value.page)
        back()
        assertEquals(Page.Home, vm.nav.value.page)
    }

    @Test fun theEndOfTheCastClosesItsPages() {
        val vm = start()
        castMedia(vm)
        app.cast.stopSession()
        advance(1500)
        assertEquals(Page.Home, vm.nav.value.page)
        castMedia(vm)
        press("Voir la diffusion")
        app.cast.stopSession()
        advance(1500)
        assertEquals(Page.Home, vm.nav.value.page)
    }

    // The gallery and its bar.

    @Test fun aTapShowsAPhotoAndTheBarMovesThroughTheGallery() {
        val vm = start()
        castMedia(vm)
        press("Photo du 5 décembre 2025, 17:12")
        assertEquals(items[4], vm.mediaOnTv.value?.item)
        compose.onNode(sel("Photo du 5 décembre 2025, 17:12, sur la TV")).assertIsSelected()
        press("Suivant")
        press("Suivant")
        press("Précédent")
        assertEquals(listOf(4, 5, 6, 5).map { "show ${items[it].id}" }, app.shown())
    }

    @Test fun thePhotosOnEitherSideAreReadInAdvanceTheNextOneFirst() {
        val vm = start()
        castMedia(vm)
        val remote = app.host.capture!!.remote!!
        assertNull("nothing on the TV yet", remote.prepared)
        press("Photo du 5 décembre 2025, 17:12")
        assertEquals(listOf(items[5], items[3]), remote.prepared)
        press("Suivant")
        assertEquals(listOf(items[6], items[4]), remote.prepared)
        // The other way: the one before comes first.
        press("Précédent")
        assertEquals(listOf(items[3], items[5]), remote.prepared)
        // A video is not read in advance, nor is anything beyond the gallery's ends.
        press("Précédent")
        assertEquals(listOf(items[4]), remote.prepared)
        vm.showMedia(items[0])
        advance(500)
        assertEquals(listOf(items[1]), remote.prepared)
        // From a video, a tap on a tile: towards the older ones again.
        vm.showMedia(items[2])
        advance(500)
        assertEquals(listOf(items[3], items[1]), remote.prepared)
    }

    @Test fun nothingIsReadInAdvanceWhileAChoiceIsOnItsWay() {
        val vm = start()
        castMedia(vm)
        val remote = app.host.capture!!.remote!!
        remote.state.value = MediaOnTv(item = items[4], loading = items[5])
        advance(500)
        assertNull(remote.prepared)
        // It cannot be read: « Suivant » passes over it, so does what is read in advance.
        remote.state.value = MediaOnTv(item = items[4], failure = MediaOnTv.Failed(items[5], MediaFailure.Unreadable, 1))
        advance(500)
        assertEquals(listOf(items[6]), remote.prepared)
    }

    @Test fun nextTwiceBeforeTheCaptureAnswersGoesTwoFurther() {
        val long = FakeGallery(MockupData.longGallery(1_000))
        val vm = start { it.seedGallery(long) }
        castMedia(vm)
        val remote = app.host.capture!!.remote!!
        vm.showMedia(long.items[2].first)
        advance(500)
        val late = ArrayList<com.allcast.model.MediaItem>()
        remote.late = late
        repeat(30) { compose.onNodeWithContentDescription("Suivant").performClick() }
        assertEquals((3..32).map { long.items[it].first.id }, late.map { it.id })
        // The grid is there already, before the capture says anything.
        advance(3000)
        compose.onNodeWithText("Jour 4").assertIsDisplayed()
        assertEquals(long.items[2].first, vm.mediaOnTv.value?.item)
        // It catches up: what it says counts again.
        remote.state.value = MediaOnTv(item = late.last())
        advance(500)
        assertNull(vm.mediaWanted.value)
        compose.onNodeWithContentDescription("Précédent").performClick()
        assertEquals(long.items[31].first.id, late.last().id)
    }

    @Test fun aLostTvSaysWhetherItIsStillTried() {
        val vm = start { it.seedMockupMedia(status = SessionStatus.Lost, gallery = gallery) }
        compose.onNodeWithContentDescription("Connexion perdue, reconnexion…").assertIsDisplayed()
        // The phone itself off the Wi-Fi: what the cast waits for, « Se reconnecter » still there.
        vm.seedMockupMedia(status = SessionStatus.Lost, gallery = gallery, retry = 0, awaitsWifi = true)
        advance(500)
        compose.onNodeWithContentDescription("Connexion perdue, reprise automatique au retour du Wi-Fi").assertIsDisplayed()
        compose.onNodeWithText("Se reconnecter").assertIsDisplayed()
        vm.seedMockupMedia(status = SessionStatus.Lost, gallery = gallery, retry = 0)
        advance(500)
        compose.onNodeWithContentDescription("Connexion perdue, la TV ne répond plus. Vérifiez qu’elle est allumée et sur le même réseau.").assertIsDisplayed()
    }

    /** The tile (a button that can be selected), not the bar's text. */
    private fun sel(description: String) = SemanticsMatcher("tile $description") {
        it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(description) && SemanticsProperties.Selected in it.config
    }

    @Test fun aPhotoChosenDuringAPauseResumesTheCast() {
        val vm = start()
        castMedia(vm)
        press("Photo du 5 décembre 2025, 17:12")
        vm.togglePause()
        advance(500)
        compose.onNodeWithText("Reprendre").assertIsDisplayed()
        compose.onNode(sel("Photo du 5 décembre 2025, 17:12, en pause")).assertExists()
        press("Suivant")
        assertEquals(SessionStatus.Live, vm.session.value?.status)
        assertEquals(items[5], vm.mediaOnTv.value?.item)
    }

    @Test fun theHeatOffersNoResume() {
        start { it.seedMockupMedia(MediaOnTv(item = items[4]), status = SessionStatus.Paused, pauseReason = PauseReason.Heat, gallery = gallery) }
        compose.onNodeWithContentDescription("Photo du 5 décembre 2025, 17:12, en pause\u00a0: le téléphone est trop chaud").assertIsDisplayed()
        compose.onNodeWithText("Reprendre").assertDoesNotExist()
    }

    @Test fun aLostTvHasNothingOnItAndTakesNothing() {
        start { it.seedMockupMedia(MediaOnTv(item = items[4]), status = SessionStatus.Lost, gallery = gallery) }
        compose.onNodeWithText("Se reconnecter").assertIsDisplayed()
        compose.onNodeWithText("Sur la TV").assertDoesNotExist()
        compose.onNode(sel("Photo du 5 décembre 2025, 17:12")).assertIsNotEnabled()
    }

    @Test fun anUnreadablePhotoIsSaidAndPassedOver() {
        val vm = start()
        castMedia(vm)
        press("Photo du 5 décembre 2025, 17:12")
        val remote = app.host.capture!!.remote!!
        val reads = gallery.reads
        remote.state.value = MediaOnTv(item = items[4], failure = MediaOnTv.Failed(items[5], MediaFailure.Unreadable, 1))
        advance(500)
        compose.onNodeWithText("Ce fichier est abîmé ou d’un format inconnu. Choisissez-en un autre.").assertIsDisplayed()
        assertEquals(reads, gallery.reads)
        press("Suivant")
        assertEquals("show ${items[6].id}", app.shown().last())
        // Gone: the gallery is read again as well.
        remote.state.value = MediaOnTv(item = items[4], failure = MediaOnTv.Failed(items[5], MediaFailure.Gone, 2))
        advance(500)
        compose.onNodeWithText("Allcast ne trouve plus cet élément sur le téléphone. Choisissez-en un autre.").assertIsDisplayed()
        assertTrue(gallery.reads > reads)
    }

    @Test fun theVideoPlaysPausesAndMoves() {
        val vm = start()
        castMedia(vm)
        val video = items[2]
        val remote = app.host.capture!!.remote!!
        remote.state.value = MediaOnTv(
            item = video,
            playback = VideoPlayback(false, positionMs = 30_000, at = SystemClock.elapsedRealtime(), durationMs = video.durationMs, hasSound = true),
        )
        advance(500)
        press("Lire")
        assertEquals("toggle", app.host.capture!!.trace.last())
        val bar = compose.onNodeWithContentDescription("Position de lecture")
        bar.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "0:30 / 2:14"))
        bar.performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        assertEquals("seek 67000", app.host.capture!!.trace.last())
        // A file that does not say its length cannot be moved in.
        remote.state.value = remote.state.value.copy(playback = remote.state.value.playback!!.copy(durationMs = 0))
        advance(500)
        bar.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
        assertEquals(video, vm.mediaOnTv.value?.item)
    }

    @Test fun aDragCutShortLeavesTheVideosBarOnItsPosition() {
        castMedia(start())
        val video = items[2]
        val remote = app.host.capture!!.remote!!
        remote.state.value = MediaOnTv(
            item = video,
            playback = VideoPlayback(false, positionMs = 30_000, at = SystemClock.elapsedRealtime(), durationMs = video.durationMs, hasSound = true),
        )
        advance(500)
        val bar = compose.onNodeWithContentDescription("Position de lecture")
        fun assertAt(time: String) = bar.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$time / 2:14"))
        bar.performTouchInput {
            down(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.75f, centerY))
        }
        // The frame that shows it may be the one after.
        advance(300)
        assertAt("1:40")
        // Another item was asked for with a second finger, and failed: the bar went inactive meanwhile.
        remote.state.value = remote.state.value.copy(loading = items[1])
        advance(200)
        remote.state.value = remote.state.value.copy(loading = null)
        advance(200)
        bar.performTouchInput { up() }
        advance(200)
        assertAt("0:30")
        assertTrue(app.host.capture!!.trace.none { it.startsWith("seek") })
    }

    @Test fun aDelayedTvSaysThePhotoIsOnItsWay() {
        val vm = start { vm ->
            vm.seedDevices(MockupData.devices() + MockupData.delayedTv, MockupData.discovery)
            vm.seedMockupMedia(MediaOnTv(item = items[4]), id = MockupData.delayedTv.id, gallery = gallery)
        }
        val sent = "Envoyée\u00a0: sur la TV dans 15 à 20\u00a0s"
        compose.onNode(sel("Photo du 5 décembre 2025, 17:12, ${sent.replaceFirstChar { it.lowercase() }}")).assertExists()
        assertTrue(vm.mediaUnderWay.value)
        advance(20_000)
        compose.onNode(sel("Photo du 5 décembre 2025, 17:12, sur la TV")).assertExists()
    }

    /** The tile of what the TV shows. */
    private fun tileOnTv() = compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true) and SemanticsMatcher("photo") { n ->
        n.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.endsWith("sur la TV") == true
    })

    @Test fun aLongGalleryOpensOnWhatTheTvShowsAndFollowsNext() {
        val long = FakeGallery(MockupData.longGallery(1_000))
        val at = long.items[500].first
        val vm = start { it.seedMockupMedia(MediaOnTv(item = at), gallery = long) }
        tileOnTv().assertIsDisplayed()
        // The first photos are far out of sight, and never composed.
        compose.onNodeWithText("Jour 1").assertDoesNotExist()
        // « Suivant » lands further down: the grid goes after it.
        vm.seedMediaOnTv(MediaOnTv(item = long.items[900].first))
        advance(500)
        compose.onNodeWithText("Jour 91").assertDoesNotExist()
        press("Suivant")
        advance(3000)
        compose.onNodeWithText("Jour 91").assertIsDisplayed()
    }

    // TalkBack.

    @Test fun twoPhotosOfADayAreToldApartAndTheBarSaysTheNextOne() {
        val vm = start()
        castMedia(vm)
        compose.onNodeWithContentDescription("Photo du 5 décembre 2025, 14:32").assertExists()
        compose.onNodeWithContentDescription("Photo du 5 décembre 2025, 14:31").assertExists()
        fun bar() = compose.onNode(
            SemanticsMatcher("bar") {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.startsWith("Photo du") == true &&
                    SemanticsProperties.LiveRegion in it.config
            },
        ).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        press("Photo du 5 décembre 2025, 14:32")
        val first = bar()
        assertEquals("Photo du 5 décembre 2025, 14:32, sur la TV", first)
        press("Suivant")
        assertNotEquals(first, bar())
        assertEquals("Photo du 5 décembre 2025, 14:31, sur la TV", bar())
        assertEquals(items[6], vm.mediaOnTv.value?.item)
    }

    @Test fun theBarsButtonsAreBigEnough() {
        start { it.seedMockupMedia(MediaOnTv(item = items[4]), gallery = gallery) }
        val density = compose.density.density
        listOf("Précédent", "Suivant", "Voir la diffusion").forEach {
            val size = compose.onNodeWithContentDescription(it).fetchSemanticsNode().size
            assertTrue(it, size.width / density >= 48f && size.height / density >= 48f)
        }
    }

    // What the other pages say of it.

    @Test fun theHomeCardSaysPhotosAndVideos() {
        val vm = start()
        castMedia(vm)
        vm.home()
        advance(1500)
        compose.onNodeWithText("photos et vidéos en cours").assertIsDisplayed()
        vm.togglePause()
        advance(500)
        compose.onNodeWithText("photos et vidéos en pause").assertIsDisplayed()
    }

    // Android's permission.

    private fun asked() = runBlocking { app.settings.settings.first().askedPermissions }
    private fun requests() = Shadows.shadowOf(compose.activity).lastRequestedPermission

    private fun answer(granted: Boolean) {
        val r = requests()
        val value = if (granted) android.content.pm.PackageManager.PERMISSION_GRANTED else android.content.pm.PackageManager.PERMISSION_DENIED
        compose.activity.runOnUiThread {
            // As Android does before it hands the answer over: the next request may start.
            org.robolectric.util.ReflectionHelpers.setField(android.app.Activity::class.java, compose.activity, "mHasCurrentPermissionsRequest", false)
            @Suppress("DEPRECATION")
            compose.activity.onRequestPermissionsResult(r.requestCode, r.requestedPermissions, IntArray(r.requestedPermissions.size) { value })
        }
        advance(500)
    }

    @Test fun theGalleryAsksOnceThenOnlyItsButtonDoes() = refusedForGood("Medias-acces-refuse-definitif", ThemeMode.Light)

    @Test fun refusedForGoodDark() = refusedForGood("Medias-acces-refuse-definitif-sombre", ThemeMode.Dark)

    private fun refusedForGood(shot: String, theme: ThemeMode) {
        runBlocking { app.settings.setTheme(theme) }
        gallery.photos = MediaAccess.None
        gallery.videos = MediaAccess.None
        // The TV's page asks nothing: only the gallery does.
        val vm = start(asked = false)
        vm.openDevice("tv-salon")
        advance(500)
        assertNull(requests())
        castMedia(vm)
        val first = requests()
        assertTrue(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED in first.requestedPermissions)
        // Behind Android's dialog, nothing says it was refused, and nothing is recorded yet.
        compose.onNodeWithText("Autoriser l’accès").assertDoesNotExist()
        assertFalse("media" in asked())
        rationale(true)
        answer(false)
        // Written by the store on its own thread.
        var tries = 0
        while ("media" !in asked() && tries++ < 50) { Thread.sleep(20); advance(100) }
        assertTrue("media" in asked())
        advance(300)
        compose.onNodeWithText("Autoriser l’accès").assertIsDisplayed()
        // Refused again, with no rationale any more: Android's settings are the way.
        click("Autoriser l’accès")
        rationale(false)
        answer(false)
        compose.onNodeWithText("Ouvrir les réglages").assertIsDisplayed()
        saveBitmap(shot, compose.onRoot().captureToImage().asAndroidBitmap())
        // Not with runBlocking: the app may still be writing that answer, a write that needs this very thread.
        val light = CoroutineScope(Dispatchers.IO).launch { app.settings.setTheme(ThemeMode.Light) }
        tries = 0
        while (!light.isCompleted && tries++ < 250) { Thread.sleep(20); advance(100) }
        assertTrue(light.isCompleted)
    }

    private fun rationale(show: Boolean) = com.allcast.data.MediaRepository.permissions().forEach {
        Shadows.shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(it, show)
    }

    @Test fun theDialogClosedTwiceIsNotARefusal() {
        gallery.photos = MediaAccess.None
        gallery.videos = MediaAccess.None
        castMedia(start(asked = false))
        advance(500)
        answer(false)
        repeat(2) {
            click("Autoriser l’accès")
            answer(false)
        }
        compose.onNodeWithText("Ouvrir les réglages").assertDoesNotExist()
        compose.onNodeWithText("Autoriser l’accès").assertIsDisplayed()
    }

    @Test fun grantedTheGalleryShows() {
        gallery.photos = MediaAccess.None
        gallery.videos = MediaAccess.None
        val vm = start(asked = false)
        castMedia(vm)
        gallery.photos = MediaAccess.Partial
        gallery.videos = MediaAccess.Partial
        answer(true)
        compose.onNodeWithText("En choisir d’autres").assertIsDisplayed()
        compose.onNodeWithContentDescription("Photo du 5 décembre 2025, 14:32").assertExists()
    }

    /**
     * The gallery is read before the permission too, and finds nothing: once granted, it is not said to be empty while
     * the photos are read, and it opens on the newest ones.
     */
    @Test fun grantedTheGalleryIsNotSaidToBeEmptyWhileItIsRead() {
        val phone = FakeGallery(MockupData.longGallery(60), MediaAccess.None, MediaAccess.None)
        val read = CompletableDeferred<Unit>()
        val slow = object : MediaSource by phone {
            override suspend fun load(locale: Locale): List<MediaItem> {
                if (phone.photos != MediaAccess.None) read.await()
                return phone.load(locale)
            }
        }
        val vm = start(asked = false) { it.seedGallery(slow) }
        castMedia(vm)
        phone.photos = MediaAccess.Full
        phone.videos = MediaAccess.Full
        answer(true)
        assertFalse(vm.gallery.value.loaded)
        compose.onNodeWithText("Aucune photo ni vidéo").assertDoesNotExist()
        read.complete(Unit)
        advance(500)
        assertEquals(60, vm.gallery.value.items.size)
        compose.onNodeWithText("Jour 1").assertIsDisplayed()
    }

    @Test fun aPhotoTakenMeanwhileShows() {
        val vm = start()
        castMedia(vm)
        val reads = gallery.reads
        gallery.changes.tryEmit(Unit)
        advance(300)
        assertEquals(reads + 1, gallery.reads)
        assertEquals(12, vm.gallery.value.items.size)
    }

    @Test fun theFirstPhotoOfANewDayShowsAtTheTop() {
        val all = MockupData.longGallery(1_000)
        val long = FakeGallery(all.drop(10))
        castMedia(start { it.seedGallery(long) })
        compose.onNodeWithText("Jour 2").assertIsDisplayed()
        // Taken meanwhile: its section comes first, and the page was at its top.
        long.items = all
        long.changes.tryEmit(Unit)
        advance(300)
        compose.onNodeWithText("Jour 1").assertIsDisplayed()
    }

    @Test fun aNewDayLeavesAGalleryFurtherDownInItsPlace() {
        val all = MockupData.longGallery(1_000)
        val long = FakeGallery(all.drop(10))
        start { it.seedMockupMedia(MediaOnTv(item = all[500].first), gallery = long) }
        tileOnTv().assertIsDisplayed()
        long.items = all
        long.changes.tryEmit(Unit)
        advance(300)
        tileOnTv().assertIsDisplayed()
        compose.onNodeWithText("Jour 1").assertDoesNotExist()
    }

    @Test fun anEmptyGalleryIsSaidInTheMiddleUnderWhatAllcastMayNotSee() {
        start { it.seedMockupMedia(gallery = FakeGallery(photos = MediaAccess.Partial, videos = MediaAccess.Partial)) }
        compose.onNodeWithText("En choisir d’autres").assertIsDisplayed()
        val title = compose.onNodeWithText("Aucune photo ni vidéo").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("${title.top}", title.top / compose.density.density > 844 * 0.45f)
    }
}
