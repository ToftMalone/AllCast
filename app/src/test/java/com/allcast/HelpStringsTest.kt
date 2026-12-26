package com.allcast

import com.allcast.model.HelpTopic
import com.allcast.ui.help.helpSections
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * The Help page's texts (plain JVM, reading the resource files): the same topics in English and French, French
 * typography (’, « » and ? ! : ; with their no-break spaces, written as the character), no straight quote, every
 * help_* text defined in strings_help.xml only, and every topic listed once with its title.
 */
class HelpStringsTest {
    private val res: File = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    private fun strings(file: File): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val e = nodes.item(i) as Element
            e.getAttribute("name") to e.textContent
        }
    }

    private val en get() = strings(File(res, "values/strings_help.xml"))
    private val fr get() = strings(File(res, "values-fr/strings_help.xml"))

    @Test fun bothLanguagesHaveTheSameTexts() {
        assertEquals(en.keys, fr.keys)
        assertTrue(en.keys.all { it.startsWith("help_") })
        (en + fr.mapKeys { "fr:" + it.key }).forEach { (name, text) -> assertTrue("$name is empty", text.isNotBlank()) }
    }

    @Test fun frenchTypography() {
        val nbsp = ' '
        fr.forEach { (name, text) ->
            assertFalse("$name: straight apostrophe", '\'' in text)
            assertFalse("$name: straight quote", '"' in text)
            text.forEachIndexed { i, c ->
                when (c) {
                    '«' -> assertEquals("$name: « without its no-break space", nbsp, text.getOrNull(i + 1))
                    '»' -> assertEquals("$name: » without its no-break space", nbsp, text.getOrNull(i - 1))
                    '?', '!', ':', ';' -> assertEquals("$name: « $c » without its no-break space", nbsp, text.getOrNull(i - 1))
                }
            }
        }
        // Written as the character itself, never as an entity.
        assertFalse(File(res, "values-fr/strings_help.xml").readText().contains("&#160;"))
    }

    /** Every app label a topic quotes, read from its own resource in both languages, so Help cannot drift from the UI. */
    @Test fun quotedLabelsAreTheAppsOwn() {
        fun all(folder: String) = res.resolve(folder).listFiles { f -> f.name.startsWith("strings") }!!
            .fold(emptyMap<String, String>()) { acc, f -> acc + strings(f) }
        val quotes = mapOf(
            "help_media_title" to listOf("castflow_source_media"),
            "help_media_1" to listOf("castflow_source_media", "castflow_media_start"),
            "help_media_2" to listOf("a11y_previous", "a11y_next", "photo_view_open"),
            "help_media_3" to listOf("settings_quality_smooth", "settings_resolution"),
            "help_media_5" to listOf("media_access_partial_change"),
            "help_locked_1" to listOf("castflow_source_media"),
            "help_single_app_2" to listOf("castflow_source_app", "castflow_source_media", "tvcard_paused_title"),
            "help_locked_2_new" to listOf("settings_awake"),
            "help_slow_1" to listOf("settings_quality_smooth", "settings_quality_high", "settings_quality_max", "settings_quality_auto", "castflow_source_media"),
            "help_no_sound_1" to listOf("settings_sound"),
            "help_lost_1" to listOf("session_reconnect"),
            "help_lost_wifi" to listOf("session_reconnect"),
            "help_private_apps_1" to listOf("cast_private_hidden"),
            "help_locked_2_old" to listOf("tvcard_paused_title"),
            "help_delay_title" to listOf("castflow_chip_delayed"),
        )
        listOf("values" to en, "values-fr" to fr).forEach { (folder, help) ->
            val app = all(folder)
            quotes.forEach { (name, labels) ->
                labels.forEach { label ->
                    val text = app.getValue(label).trimEnd('.')
                    assertTrue("$folder/$name should quote $label (« $text »)", help.getValue(name).contains(text, ignoreCase = true))
                }
            }
        }
    }

    @Test fun englishQuotes() {
        en.forEach { (name, text) ->
            assertFalse("$name: straight apostrophe", '\'' in text)
            assertFalse("$name: straight quote", '"' in text)
        }
    }

    @Test fun helpTextsLiveInStringsHelpOnly() {
        listOf("values", "values-fr").forEach { folder ->
            File(res, folder).listFiles { f -> f.name.startsWith("strings") && f.name != "strings_help.xml" }!!.forEach { f ->
                val names = strings(f).keys
                assertTrue("${f.path} defines ${names.filter { it.startsWith("help_") }}", names.none { it.startsWith("help_") })
                // The old single paragraph and its dialog are gone.
                assertTrue(names.none { it.startsWith("settings_help_") || it.startsWith("other_miracast_help") })
            }
        }
    }

    @Test fun everyTopicOnceWithItsTexts() {
        listOf(33 to false, 35 to true).forEach { (sdk, smartView) ->
            val entries = helpSections(sdk, smartView).flatMap { it.entries }
            assertEquals(HelpTopic.entries.toList(), entries.map { it.topic })
            entries.forEach { e -> assertTrue("${e.topic} has no paragraph", e.paragraphs.isNotEmpty()) }
            assertEquals(entries.size, entries.map { it.title }.toSet().size)
        }
        val ids = R.string::class.java.fields.associate { it.getInt(null) to it.name }
        fun paragraphs(sdk: Int, smartView: Boolean, topic: HelpTopic) =
            helpSections(sdk, smartView).flatMap { it.entries }.first { it.topic == topic }.paragraphs.map { ids[it] }
        assertTrue("help_locked_2_new" in paragraphs(35, false, HelpTopic.Locked))
        assertTrue("help_locked_2_old" in paragraphs(34, false, HelpTopic.Locked))
        assertTrue("help_single_app_3_old" in paragraphs(33, false, HelpTopic.SingleApp))
        assertFalse("help_single_app_3_old" in paragraphs(34, false, HelpTopic.SingleApp))
        assertTrue("help_miracast_3_smart_view" in paragraphs(35, true, HelpTopic.Miracast))
        assertTrue("help_miracast_3_cast" in paragraphs(35, false, HelpTopic.Miracast))
        // Every text a topic uses exists in both languages.
        HelpTopic.entries.forEach { t ->
            listOf(33, 35).forEach { sdk ->
                listOf(true, false).forEach { sv ->
                    val e = helpSections(sdk, sv).flatMap { it.entries }.first { it.topic == t }
                    (e.paragraphs + e.title).map { ids[it] }.forEach { n -> assertTrue("$n", n in en && n in fr) }
                }
            }
        }
    }

    /** Mirroring to two TVs was removed: Help must not describe it. */
    @Test fun noTwoTvsLeft() {
        en.forEach { (name, text) -> assertFalse("$name still speaks of two TVs", "two TVs" in text) }
        fr.forEach { (name, text) -> assertFalse("fr:$name still speaks of two TVs", "deux TV" in text) }
    }

    /** The first topic of « Pendant la diffusion », and short: 3 to 5 paragraphs. */
    @Test fun photosAndVideosComeFirstWhileCasting() {
        val casting = helpSections(35, false).first { it.title == R.string.help_section_casting }
        assertEquals(HelpTopic.Media, casting.entries.first().topic)
        assertTrue(casting.entries.first().paragraphs.size in 3..5)
    }

    /** Google Cast's delay as measured on a Freebox Player Pop (about 100 ms at 1080p60), not a second. */
    @Test fun castDelayIsTheMeasuredOne() {
        assertTrue("a tenth of a second" in en.getValue("help_delay_1"))
        assertTrue("un dixième de seconde" in fr.getValue("help_delay_1"))
    }
}
