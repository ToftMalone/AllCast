package com.allcast

import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.allcast.data.AppSettings
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.update.UpdateBanner
import com.allcast.update.ApkVerdict
import com.allcast.update.AppUpdater
import com.allcast.update.UpdateInfo
import com.allcast.update.UpdateState
import com.allcast.util.S
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A downloaded update handed to Android's installer (Robolectric's): its confirmation can be opened again or given up,
 * late answers are ignored, and nothing of the APK stays.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "fr-w390dp-h844dp-xhdpi", application = FakeApp::class)
class UpdateInstallTest {
    @get:Rule
    val compose = createComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private val updater by lazy {
        object : AppUpdater(app, "0.1") {
            override fun verify(apk: File) = ApkVerdict.Ok
        }
    }
    private val updates get() = File(app.cacheDir, "updates")
    private val sessions get() = app.packageManager.packageInstaller.mySessions.map { it.sessionId }
    private val confirm = Intent("android.content.pm.action.CONFIRM_INSTALL")

    /** The APK's server, on the loopback. */
    private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).also { socket ->
        Thread {
            while (!socket.isClosed) runCatching {
                socket.accept().use { s ->
                    val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (reader.readLine()?.isNotEmpty() == true) { }
                    s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc".toByteArray())
                }
            }
        }.apply { isDaemon = true }.start()
    }
    private val info = UpdateInfo("0.2", "v0.2", "", "http://127.0.0.1:${server.localPort}/Allcast.apk", sizeBytes = 3, sha256 = null)

    @After fun end() = server.close()

    /** Downloads and hands over the update: the installer's session. */
    private fun install(): Int = runBlocking {
        shadowOf(app.packageManager).setCanRequestPackageInstalls(true)
        updater.downloadAndInstall(info)
        assertEquals(UpdateState.Installing(info), updater.state.value)
        sessions.single()
    }

    @Test fun theApkIsDeletedOnceTheInstallerHasItsCopy() {
        install()
        assertTrue(updates.listFiles().orEmpty().isEmpty())
    }

    @Test fun laterAtThePermissionStepLeavesNothing() = runBlocking {
        shadowOf(app.packageManager).setCanRequestPackageInstalls(false)
        updater.downloadAndInstall(info)
        assertEquals(UpdateState.NeedsPermission(info), updater.state.value)
        assertEquals(1, updates.listFiles().orEmpty().size)
        updater.dismiss()
        assertEquals(UpdateState.Idle, updater.state.value)
        assertFalse(updates.exists())
        // Nor can the install start again from it.
        updater.install()
        assertEquals(UpdateState.Idle, updater.state.value)
    }

    @Test fun onlyTheCurrentSessionIsHeard() {
        val id = install()
        updater.onInstallStatus(id + 1, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        updater.onConfirmationNeeded(id + 1, confirm)
        assertEquals(UpdateState.Installing(info), updater.state.value)
        assertNull(shadowOf(app).nextStartedActivity)
        updater.onInstallStatus(id, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        assertEquals(UpdateState.Failed(S(R.string.update_install_cancelled), info), updater.state.value)
    }

    /** Android's window did not show (Allcast was in the background): the banner opens it again, or gives up. */
    @Test fun theBannerOpensTheConfirmationAgainOrGivesUp() {
        val scope = MainScope()
        compose.setContent { AllcastTheme(AppSettings(), rose = true) { UpdateBanner(updater, scope) } }
        val id = install()
        compose.waitForIdle()
        compose.onNodeWithText("Installation de la version 0.2").assertExists()
        // Nothing to confirm yet.
        compose.onAllNodesWithText("Ouvrir la fenêtre").assertCountEquals(0)

        updater.onConfirmationNeeded(id, confirm)
        assertEquals(confirm.action, shadowOf(app).nextStartedActivity.action)
        compose.onNodeWithText("Ouvrir la fenêtre").performClick()
        val again = shadowOf(app).nextStartedActivity
        assertNotNull(again)
        assertEquals(confirm.action, again.action)

        compose.onNodeWithText("Plus tard").performClick()
        assertEquals(UpdateState.Idle, updater.state.value)
        assertTrue(sessions.isEmpty())
        // The session abandoned answers late: no « Installation annulée » after « Plus tard ».
        updater.onInstallStatus(id, PackageInstaller.STATUS_FAILURE_ABORTED, null)
        assertEquals(UpdateState.Idle, updater.state.value)
        compose.waitForIdle()
        compose.onNodeWithText("Installation de la version 0.2").assertDoesNotExist()
    }
}
