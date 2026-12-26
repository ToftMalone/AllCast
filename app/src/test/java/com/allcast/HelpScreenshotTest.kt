package com.allcast

import androidx.compose.ui.test.junit4.createComposeRule
import com.allcast.discovery.WifiDirectAccess
import com.allcast.model.HelpTopic
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Aide (feature 4; no mockup, references for review): the page with every topic closed, opened on one topic (open and
 * at the top), with a large font and on Android 13; and the entry points that have no shot elsewhere (the empty home
 * screen with its two links, the device page's delayed chip). The other entry points show in their own shots
 * (Etat-aucun-appareil(-wifi-ok), Etat-contenu-protege, Etat-connexion-perdue, Accueil-veille-sans-reponse…).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = MOCKUP_FRAME, application = FakeApp::class)
class HelpScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private fun help(topic: HelpTopic? = null) = NavState(page = Page.Help(topic))

    @Test @Config(qualifiers = "+h1640dp")
    fun aide() = compose.shot("Aide", nav = help())
    @Test @Config(qualifiers = "+h1640dp")
    fun aideSombre() = compose.shot("Aide-sombre", dark = true, nav = help())

    @Test fun aideSujet() = compose.shot("Aide-sujet", nav = help(HelpTopic.NoTv))
    @Test fun aideSujetSombre() = compose.shot("Aide-sujet-sombre", dark = true, nav = help(HelpTopic.NoTv))

    // The topic of photos and videos, the longest of its section: on the mockups' phone, and on a 360 dp one.
    @Test @Config(qualifiers = "+h1240dp")
    fun aidePhotos() = compose.shot("Aide-photos", nav = help(HelpTopic.Media))
    @Test @Config(qualifiers = "+h1240dp")
    fun aidePhotosSombre() = compose.shot("Aide-photos-sombre", dark = true, nav = help(HelpTopic.Media))
    @Test @Config(qualifiers = "fr-w360dp-h1240dp-xhdpi")
    fun aidePhotosEtroit() = compose.shot("Aide-photos-360", nav = help(HelpTopic.Media))
    @Test @Config(qualifiers = "fr-w360dp-h1240dp-xhdpi")
    fun aidePerdueEtroit() = compose.shot("Aide-perdue-360", nav = help(HelpTopic.Lost))

    @Test fun aideNoir() = compose.shot("Aide-noir", nav = help(HelpTopic.Black))
    @Test fun aideNoirSombre() = compose.shot("Aide-noir-sombre", dark = true, nav = help(HelpTopic.Black))

    @Test @Config(fontScale = 2.0f)
    fun aideGrandePolice() = compose.shot("Aide-grande-police", nav = help(HelpTopic.Protocol))

    // Android 13: no single-app cast, said in its topic.
    @Test @Config(sdk = [33])
    fun aideAndroid13() = compose.shot("Aide-android-13", nav = help(HelpTopic.SingleApp))

    // The empty home screen when Miracast TVs need the nearby devices permission: its button, then Help's link.
    private val nothingNearby = DiscoveryState(ssid = MockupData.SSID, live = false, wifiDirect = WifiDirectAccess.NeedsNearbyPermission)
    @Test fun accueilVide() = compose.shot("Accueil-vide-aide") { it.seedDevices(emptyList(), nothingNearby) }
    @Test fun accueilVideSombre() = compose.shot("Accueil-vide-aide-sombre", dark = true) { it.seedDevices(emptyList(), nothingNearby) }

    // A TV that takes only AirPlay's delayed stream: its « 15 to 20 s behind » chip opens Help.
    private val delayedTab: (MainViewModel) -> Unit = { vm ->
        vm.seedDevices(MockupData.devices() + MockupData.delayedTv, MockupData.discovery)
        vm.openDevice(MockupData.delayedTv.id)
    }
    @Test fun ecranDiffere() = compose.shot("Ecran-differe", setup = delayedTab)
    @Test fun ecranDiffereSombre() = compose.shot("Ecran-differe-sombre", dark = true, setup = delayedTab)
}
