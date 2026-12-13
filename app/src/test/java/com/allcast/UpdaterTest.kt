package com.allcast

import com.allcast.update.GitHubAnswer
import com.allcast.update.RejectedApk
import com.allcast.update.isNewerVersion
import com.allcast.update.localizedNotes
import com.allcast.update.updateFailureReason
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    /** An update's failure in a few words of the phone's language (French here), never the exception's English. */
    @Test fun failuresInAFewWords() {
        assertEquals("pas de connexion réseau", updateFailureReason(UnknownHostException("Unable to resolve host \"api.github.com\"")))
        assertEquals("pas de connexion réseau", updateFailureReason(ConnectException("Connection refused")))
        assertEquals("GitHub ne répond pas", updateFailureReason(SocketTimeoutException("Read timed out")))
        assertEquals("la limite de GitHub est atteinte, réessayez plus tard", updateFailureReason(GitHubAnswer(403)))
        assertEquals("la limite de GitHub est atteinte, réessayez plus tard", updateFailureReason(GitHubAnswer(429)))
        assertEquals("erreur inattendue", updateFailureReason(GitHubAnswer(500)))
        assertEquals("erreur inattendue", updateFailureReason(IOException("unexpected end of stream")))
        assertEquals("Empreinte", updateFailureReason(RejectedApk("Empreinte")))
    }
}
