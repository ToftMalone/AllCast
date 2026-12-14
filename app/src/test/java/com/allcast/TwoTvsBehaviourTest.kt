package com.allcast

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.allcast.model.PauseReason
import com.allcast.model.SessionStatus
import com.allcast.model.TvLinkState
import com.allcast.ui.AllcastApp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Feature 23 on the page: ⋮ › « Ajouter une TV » and its list (not the session's own TV, not a Miracast-only screen),
 * the button waiting for a pick, the refusals said in a snackbar, the page leaving with the session, and what TalkBack
 * is given on « Sur les TV » (one node per TV, a named ×, the state said politely), also with large fonts.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h1980dp-xhdpi", application = FakeApp::class)
class TwoTvsBehaviourTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()

    private fun start(fontScale: Float = 1f, setup: (MainViewModel) -> Unit): MainViewModel {
        runBlocking { app.settings.setOnboardingDone(true) }
        val vm = MainViewModel(app)
        vm.seedMockup()
        setup(vm)
        compose.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale)) {
                AllcastApp(vm, rose = true, systemBars = PaddingValues(top = 32.dp, bottom = 20.dp))
            }
        }
        compose.waitForIdle()
        return vm
    }

    private fun oneTv(vm: MainViewModel, status: SessionStatus = SessionStatus.Live, reason: PauseReason? = null, tvCard: Boolean? = null) =
        vm.seedMockupSession("tv-salon", elapsedMs = 60_000, status = status, pauseReason = reason, tvCard = tvCard)

    @Test fun theMenuOpensTheAddPageWhichListsOnlyOtherTvs() {
        val vm = start { oneTv(it) }
        compose.onNodeWithContentDescription("Plus d’options").performClick()
        compose.onNodeWithText("Ajouter une TV").performClick()
        compose.waitForIdle()
        assertEquals(Page.AddTv, vm.nav.value.page)
        compose.onNodeWithText("En plus de la TV du salon").assertIsDisplayed()
        compose.onNodeWithText("Chromecast Bureau").assertIsDisplayed()
        compose.onNodeWithText("Freebox Player").assertIsDisplayed()
        // The session's own TV and the Miracast-only screen are not offered.
        compose.onNodeWithText("TV du salon – Philips").assertDoesNotExist()
        compose.onNodeWithText("TV Cuisine – Samsung").assertDoesNotExist()
        val add = compose.onNode(hasText("Ajouter à la diffusion") and hasClickAction())
        add.assertIsNotEnabled()
        compose.onNodeWithText("Chromecast Bureau").performClick()
        compose.waitForIdle()
        add.assertIsEnabled()
    }

    @Test fun aPauseWithoutTheCardRefusesAndSaysWhy() {
        val vm = start { oneTv(it, SessionStatus.Paused, PauseReason.User, tvCard = false) }
        vm.openAddTv()
        compose.waitForIdle()
        compose.onNodeWithText("Reprenez d’abord la diffusion, puis ajoutez la TV").assertIsDisplayed()
        assertEquals(Page.Session, vm.nav.value.page)
    }

    @Test fun aPauseWithTheCardStillAdds() {
        val vm = start { oneTv(it, SessionStatus.Paused, PauseReason.User, tvCard = true) }
        vm.openAddTv()
        compose.waitForIdle()
        assertEquals(Page.AddTv, vm.nav.value.page)
    }

    @Test fun aHotPhoneRefusesAndSaysWhy() {
        val vm = start { oneTv(it, SessionStatus.Paused, PauseReason.Heat, tvCard = true) }
        vm.openAddTv()
        compose.waitForIdle()
        compose.onNodeWithText("Attendez que le téléphone refroidisse, puis ajoutez la TV").assertIsDisplayed()
        assertEquals(Page.Session, vm.nav.value.page)
    }

    @Test fun twoTvsAreTheMostAndTheMenuNoLongerOffersOne() {
        val vm = start { it.seedMockupTwoTvs(60_000) }
        compose.onNodeWithContentDescription("Plus d’options").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Arrêter la diffusion").assertIsDisplayed()
        compose.onNodeWithText("Ajouter une TV").assertDoesNotExist()
        vm.openAddTv()
        compose.waitForIdle()
        compose.onNodeWithText("Deux TV au maximum").assertIsDisplayed()
        assertEquals(Page.Session, vm.nav.value.page)
    }

    @Test fun theAddPageLeavesWhenTheSessionEnds() {
        val vm = start { oneTv(it); it.openAddTv(); it.addSelect("chromecast-bureau") }
        assertEquals(Page.AddTv, vm.nav.value.page)
        vm.seedSession(null)
        compose.waitForIdle()
        assertEquals(Page.Home, vm.nav.value.page)
        // Nothing of the pick is kept.
        assertEquals(null, vm.addSelected.value)
    }

    @Test fun eachTvIsOneNodeWithANamedRemoveAndAPoliteState() = talkBack(1f)

    @Test fun theTvsCardHoldsAtFontScale13() = talkBack(1.3f)

    @Test fun theTvsCardHoldsAtFontScale2() = talkBack(2f)

    private fun talkBack(scale: Float) {
        start(scale) { it.seedMockupTwoTvs(60_000, secondLink = TvLinkState.Lost) }
        // The TV's tile, name and state are read as one.
        compose.onNode(hasText("Chromecast Bureau") and hasText("Connexion perdue"), useUnmergedTree = false)
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Retirer Chromecast Bureau de la diffusion")
            .assertIsDisplayed().assertHeightIsAtLeast(40.dp)
        compose.onNodeWithContentDescription("Retirer la TV du salon de la diffusion").assertExists()
        compose.onNode(hasText("Se reconnecter") and hasClickAction()).assertIsDisplayed()
        val polite = compose.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite), useUnmergedTree = true,
        ).fetchSemanticsNodes()
        assertTrue("each TV's state is said when it changes", polite.size >= 2)
        // Its name is never cut to nothing at a large font: the full name is still there for TalkBack.
        assertTrue(compose.onAllNodesWithText("Chromecast Bureau").fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun theAddPageHoldsAtFontScale2() {
        start(2f) { oneTv(it); it.openAddTv() }
        compose.onNodeWithText("Chromecast Bureau").performScrollTo().assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNode(hasText("Ajouter à la diffusion") and hasClickAction()).performScrollTo().assertIsDisplayed().assertIsEnabled()
    }
}
