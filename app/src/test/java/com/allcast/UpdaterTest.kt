package com.allcast

import com.allcast.update.isNewerVersion
import com.allcast.update.localizedNotes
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
}
