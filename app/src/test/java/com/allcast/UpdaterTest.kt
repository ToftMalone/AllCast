package com.allcast

import com.allcast.update.ApkVerdict
import com.allcast.update.GitHubAnswer
import com.allcast.update.apkMayUpdate
import com.allcast.update.RejectedApk
import com.allcast.update.isNewerVersion
import com.allcast.update.localizedNotes
import com.allcast.update.readTextCapped
import com.allcast.update.updateFailureReason
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun versions() {
        assertTrue(isNewerVersion("v0.10", "0.9"))
        assertTrue(isNewerVersion("v1.0", "0.12.3"))
        assertTrue(isNewerVersion("0.1.1", "0.1"))
        assertFalse(isNewerVersion("v0.1", "0.1"))
        assertFalse(isNewerVersion("v0.1", "0.1-debug"))
        assertFalse(isNewerVersion("0.9", "0.10"))
    }

    @Test fun notesInThePhonesLanguage() {
        val body = "### ✨ New\n- 📺 Cast\n\n<!-- fr\n### ✨ Nouveautés\n- 📺 Diffusion\n-->\n"
        assertEquals("### ✨ Nouveautés\n- 📺 Diffusion", localizedNotes(body, "fr"))
        assertEquals("### ✨ New\n- 📺 Cast", localizedNotes(body, "en"))
        assertEquals("### ✨ New\n- 📺 Cast", localizedNotes(body, "de"))
    }

    /** An update's failure and what to do about it, in the phone's language (French here), never the exception's English. */
    @Test fun failuresInAFewWords() {
        assertEquals("pas d’accès à Internet. Vérifiez la connexion du téléphone.", updateFailureReason(UnknownHostException("Unable to resolve host \"api.github.com\"")))
        assertEquals("pas d’accès à Internet. Vérifiez la connexion du téléphone.", updateFailureReason(ConnectException("Connection refused")))
        assertEquals("GitHub ne répond pas. Patientez quelques minutes.", updateFailureReason(SocketTimeoutException("Read timed out")))
        assertEquals("GitHub a reçu trop de demandes. Patientez une heure.", updateFailureReason(GitHubAnswer(403)))
        assertEquals("GitHub a reçu trop de demandes. Patientez une heure.", updateFailureReason(GitHubAnswer(429)))
        assertEquals("erreur inattendue. Si elle revient, copiez le journal technique pour le développeur.", updateFailureReason(GitHubAnswer(500)))
        assertEquals("erreur inattendue. Si elle revient, copiez le journal technique pour le développeur.", updateFailureReason(IOException("unexpected end of stream")))
        assertEquals("Empreinte", updateFailureReason(RejectedApk("Empreinte")))
    }

    /** Unclosed openers are not rescanned to the end: a long hostile body stays linear, and closed blocks still work. */
    @Test fun notesParsingIsLinear() {
        val hostile = "<!-- fr\n".repeat(20_000) + "x".repeat(100_000)
        val t0 = System.nanoTime()
        assertEquals(hostile.trim(), localizedNotes(hostile, "de"))
        assertEquals(hostile.trim(), localizedNotes(hostile, "fr"))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000)
        // A block, then an unclosed opener: the block is found, the rest kept as written.
        assertEquals("Bonjour", localizedNotes("Hello\n<!-- fr\nBonjour\n-->\n<!-- de\nHallo", "fr"))
        assertEquals("Hello\n\n<!-- de\nHallo", localizedNotes("Hello\n<!-- fr\nBonjour\n-->\n<!-- de\nHallo", "en"))
        // Several translations: each removed from the English.
        assertEquals("A\n\nB", localizedNotes("A\n<!-- fr\nUn\n-->\nB<!-- de-DE\nEin\n-->", "en"))
        assertEquals("Ein", localizedNotes("A\n<!-- fr\nUn\n-->\nB<!-- de-DE\nEin\n-->", "de"))
    }

    @Test fun answersAreReadWithACap() {
        assertEquals("é".repeat(10), ByteArrayInputStream("é".repeat(10).toByteArray()).readTextCapped(20))
        assertThrows(IOException::class.java) { ByteArrayInputStream(ByteArray(21)).readTextCapped(20) }
    }

    /** A downloaded APK must be this app, newer, and signed by the installed app's certificate. */
    @Test fun apkMustBeOursNewerAndSameSigner() {
        val ours = setOf("aa")
        fun verdict(pkg: String? = "com.allcast", code: Long = 5, signers: Set<String>? = ours, history: Set<String>? = signers) =
            apkMayUpdate(pkg, code, signers, history, "com.allcast", 4, ours)
        assertEquals(ApkVerdict.Ok, verdict())
        assertEquals(ApkVerdict.OtherApp, verdict(pkg = "com.evil"))
        assertEquals(ApkVerdict.OtherApp, verdict(pkg = null))
        assertEquals(ApkVerdict.NotNewer, verdict(code = 4))
        assertEquals(ApkVerdict.NotNewer, verdict(code = 3))
        assertEquals(ApkVerdict.OtherSigner, verdict(signers = setOf("bb")))
        assertEquals(ApkVerdict.OtherSigner, verdict(signers = setOf("aa", "bb")))
        // A rotated key whose history holds ours.
        assertEquals(ApkVerdict.Ok, verdict(signers = setOf("bb"), history = setOf("aa", "bb")))
        // No certificates read: the installer, which refuses another signer, decides.
        assertEquals(ApkVerdict.Ok, verdict(signers = null))
        assertEquals(ApkVerdict.OtherSigner, apkMayUpdate("com.allcast", 5, ours, ours, "com.allcast", 4, emptySet()))
    }
}
