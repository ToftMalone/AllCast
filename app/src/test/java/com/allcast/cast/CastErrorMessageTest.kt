package com.allcast.cast

import com.allcast.R
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * What a failed cast says (plain JVM, reading the resource files): every error has its message in both languages, which
 * says what happened, then the next thing to do; what the device said of it changes the words only.
 */
class CastErrorMessageTest {
    private val res: File = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }
    private val names = R.string::class.java.fields.associate { it.getInt(null) to it.name }

    /** The errors' messages, and those of a TV already in use (CastError.NotReplaced). */
    private fun strings(folder: String): Map<String, String> = strings(folder, "strings_cast.xml") + strings(folder, "strings_busy.xml")

    private fun strings(folder: String, file: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(res, "$folder/$file"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { (nodes.item(it) as Element).let { e -> e.getAttribute("name") to e.textContent } }
    }

    private val plain = listOf(
        CastError.Unreachable(), CastError.Refused(), CastError.PairingCancelled, CastError.PairingFailed(), CastError.NotSupported(),
        CastError.StreamNotSupported(), CastError.Timeout(), CastError.LinkLost(), CastError.LocalNetworkDenied, CastError.NoWifi,
        CastError.CaptureFailed(), CastError.ReceiverChanged(), CastError.NotAuthentic(), CastError.NotOnLan(), CastError.Failed(),
        CastError.NotReplaced(unanswered = true),
    )
    private val told = CastError.Why.entries.flatMap {
        listOf(CastError.Refused(why = it), CastError.PairingFailed(why = it), CastError.NotSupported(why = it), CastError.Timeout(why = it))
    }

    private fun name(e: CastError) = names.getValue(e.message)

    @Test fun everyErrorIsHere() {
        val classes = CastError::class.java.declaredClasses.filter { it.superclass == CastError::class.java }.toSet()
        assertEquals(classes, plain.map { it.javaClass }.toSet())
    }

    @Test fun everyErrorSaysWhatHappenedAndWhatToDo() {
        listOf("values", "values-fr").forEach { folder ->
            val texts = strings(folder)
            (plain + told).map(::name).toSet().plus("cast_error_media").forEach { name ->
                val text = texts.getValue(name)
                val sentences = text.split(Regex("(?<=[.])\\s+"))
                assertEquals("$folder/$name: what happened, then what to do: $text", 2, sentences.size)
                assertTrue("$folder/$name ends as a sentence: $text", text.endsWith('.'))
            }
        }
    }

    /** The protocols' own words (LAUNCH, 453, pairing…) stay in the technical log. */
    @Test fun noJargon() {
        val jargon = listOf("protocol", "appairage", "pairing", "flux", "stream", "socket", "LAUNCH", "TLS")
        listOf("values", "values-fr").forEach { folder ->
            strings(folder).filterKeys { it.startsWith("cast_error_") }.forEach { (name, text) ->
                jargon.forEach { assertFalse("$folder/$name: $text", text.contains(it, ignoreCase = true)) }
            }
        }
    }

    /** One message per reason, whichever error carries it, and none of them the error's own. */
    @Test fun whatTheDeviceSaidComesFirst() {
        val own = plain.map { it.message }.toSet()
        CastError.Why.entries.forEach { why ->
            val messages = told.filter { it.why == why }.map { it.message }.toSet()
            assertEquals("$why", 1, messages.size)
            assertFalse("$why", messages.single() in own)
        }
        assertEquals(CastError.Why.entries.size, told.map { it.message }.toSet().size)
    }

    /** The controller falls back, retries and journals as before: only the words change. */
    @Test fun whatTheDeviceSaidChangesTheWordsOnly() {
        CastError.Why.entries.forEach { why ->
            listOf(
                CastError.Refused("d") to CastError.Refused("d", why),
                CastError.PairingFailed("d") to CastError.PairingFailed("d", why),
                CastError.NotSupported("d") to CastError.NotSupported("d", why),
                CastError.Timeout("d") to CastError.Timeout("d", why),
            ).forEach { (before, after) ->
                assertEquals(before.retryable, after.retryable)
                assertEquals(before.detail, after.detail)
                assertEquals(before.fallsBack, after.fallsBack)
                assertNotEquals(before.message, after.message)
            }
        }
    }

    @Test fun frenchTypography() {
        val nbsp = '\u00a0'
        strings("values-fr").forEach { (name, text) ->
            assertFalse("$name: straight apostrophe", '\'' in text)
            text.forEachIndexed { i, c ->
                when (c) {
                    '«' -> assertEquals("$name: « without its no-break space", nbsp, text.getOrNull(i + 1))
                    '»', '?', '!', ':', ';' -> assertEquals("$name: « $c » without its no-break space", nbsp, text.getOrNull(i - 1))
                }
            }
        }
    }
}
