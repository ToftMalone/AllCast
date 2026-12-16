package com.allcast

import androidx.test.core.app.ApplicationProvider
import com.allcast.update.AppUpdater
import com.allcast.update.UpdateInfo
import com.allcast.update.UpdateState
import com.allcast.util.S
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An update's download against a server on the loopback (no GitHub): « Annuler » stops it at any time and leaves
 * nothing, a refusal is said in a few words with the detail in the technical log only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "fr", application = FakeApp::class)
class UpdateDownloadTest {
    private val app get() = ApplicationProvider.getApplicationContext<FakeApp>()
    private val logs = ArrayList<String>()
    private val updater by lazy { AppUpdater(app, "0.1", log = { synchronized(logs) { logs += it } }) }
    private val updates get() = File(app.cacheDir, "updates")

    private fun info(url: String, sha256: String? = null) =
        UpdateInfo("0.2", "v0.2", "", url, sizeBytes = 0, sha256 = sha256)

    /** A one-route HTTP server: reads each request, then [answer]s on the socket (closed after). */
    private class Server(private val answer: (Socket) -> Unit) : AutoCloseable {
        private val socket = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val accepted = CountDownLatch(1)
        val url = "http://127.0.0.1:${socket.localPort}/Allcast.apk"

        init {
            Thread {
                while (!socket.isClosed) {
                    val s = runCatching { socket.accept() }.getOrNull() ?: break
                    Thread {
                        s.use {
                            val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            accepted.countDown()
                            runCatching { answer(it) }
                        }
                    }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

        override fun close() = socket.close()
    }

    private fun Socket.write(text: String) = getOutputStream().apply { write(text.toByteArray(Charsets.ISO_8859_1)); flush() }

    private fun waitUntil(what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "Timed out: $what (${updater.state.value})" }
            Thread.sleep(5)
        }
    }

    @Test fun aDownloadIsCancelledAndLeavesNothing() = runBlocking {
        // 20 MB, slowly: the download is still running when « Annuler » is pressed.
        Server { s ->
            val out = s.write("HTTP/1.1 200 OK\r\nContent-Length: 20000000\r\nConnection: close\r\n\r\n")
            val chunk = ByteArray(16 * 1024)
            repeat(1_220) { out.write(chunk); out.flush(); Thread.sleep(20) }
        }.use { server ->
            val job = launch(Dispatchers.IO) { updater.downloadAndInstall(info(server.url)) }
            waitUntil("bytes received") { ((updater.state.value as? UpdateState.Downloading)?.progress ?: 0f) > 0f }
            assertTrue(updates.listFiles().orEmpty().isNotEmpty())
            updater.cancelDownload()
            assertEquals(UpdateState.Idle, updater.state.value)
            job.join()
            assertTrue(job.isCancelled)
            assertEquals(UpdateState.Idle, updater.state.value)
            assertFalse(updates.exists())
            assertTrue(logs.isEmpty())
        }
    }

    @Test fun cancelledWhileGitHubAnswersShowsNoFailure() = runBlocking {
        val release = CountDownLatch(1)
        // GitHub has not answered yet; once released, the connection drops (as a cancelled one may fail).
        Server { release.await(10, TimeUnit.SECONDS) }.use { server ->
            val job = launch(Dispatchers.IO) { updater.downloadAndInstall(info(server.url)) }
            assertTrue(server.accepted.await(10, TimeUnit.SECONDS))
            // The banner, with its « Annuler », shows from the start.
            assertEquals(UpdateState.Downloading(info(server.url), 0f), updater.state.value)
            updater.cancelDownload()
            release.countDown()
            job.join()
            assertEquals(UpdateState.Idle, updater.state.value)
            assertTrue(logs.isEmpty())
        }
    }

    @Test fun aRefusalIsSaidInAFewWords() = runBlocking {
        Server { it.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n") }.use { server ->
            updater.downloadAndInstall(info(server.url))
            val failed = updater.state.value as UpdateState.Failed
            assertEquals(S(R.string.update_download_failed, S(R.string.update_error_limit)), failed.message)
            assertFalse(failed.message.contains("403"))
            // The detail is in the technical log.
            assertTrue(logs.single(), logs.single().contains("403"))
        }
    }

    @Test fun aWrongFingerprintIsOneSentence() = runBlocking {
        Server { it.write("HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc") }.use { server ->
            updater.downloadAndInstall(info(server.url, sha256 = "00"))
            // « Empreinte SHA-256 incorrecte : … », not after « Téléchargement impossible : ».
            assertEquals(S(R.string.update_wrong_sha256), (updater.state.value as UpdateState.Failed).message)
        }
    }

    /** The right fingerprint, but not an APK of this app: refused before the installer, the reason in the log. */
    @Test fun aFileThatIsNotThisAppIsNotInstalled() = runBlocking {
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest("abc".toByteArray()).joinToString("") { "%02x".format(it) }
        Server { it.write("HTTP/1.1 200 OK\r\nContent-Length: 3\r\nConnection: close\r\n\r\nabc") }.use { server ->
            updater.downloadAndInstall(info(server.url, sha256 = sha))
            assertEquals(S(R.string.update_not_this_app), (updater.state.value as UpdateState.Failed).message)
            assertTrue(logs.joinToString(), logs.any { "APK refused" in it })
            assertTrue(updates.listFiles().orEmpty().isEmpty())
        }
    }

    /** UPD-4: GitHub's answer for a release [tag] with one APK whose digest is [digest] (null: none). */
    private fun release(tag: String, digest: String?) = """
        {"tag_name": "$tag", "body": "", "assets": [{"name": "Allcast.apk", "size": 3,
         "browser_download_url": "https://github.com/ToftMalone/AllCast/releases/download/$tag/Allcast.apk"
         ${digest?.let { ", \"digest\": \"$it\"" }.orEmpty()}}]}
    """.trimIndent()

    /** UPD-4: a tag that is no version number, or an APK GitHub gives no SHA-256 for, is never offered. */
    @Test fun onlyAVersionTagWithItsDigestIsOffered() {
        val sha = "sha256:" + "ab".repeat(32)
        assertEquals("ab".repeat(32), updater.parse(release("v0.2", sha))?.sha256)
        assertEquals(null, updater.parse(release("v0.2/../../x", sha)))
        assertEquals(null, updater.parse(release("v0.2", null)))
        assertEquals(null, updater.parse(release("v0.2", "md5:00")))
        assertEquals(null, updater.parse(release("v0.2", "sha256:00")))
    }

    /** UPD-4: more bytes than GitHub announced stop the download, with a reason of its own (not a wrong fingerprint). */
    @Test fun aFileLargerThanAnnouncedIsStopped() = runBlocking {
        Server { it.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nabcdef") }.use { server ->
            updater.downloadAndInstall(info(server.url).copy(sizeBytes = 3))
            assertEquals(S(R.string.update_too_big), (updater.state.value as UpdateState.Failed).message)
            assertTrue(logs.joinToString(), logs.any { "larger than announced" in it })
        }
    }
}
