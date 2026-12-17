package com.allcast

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The hand-written baseline profile (src/main/baseline-prof.txt): every line is a rule ART reads, the app's rules name
 * packages that still exist (a renamed package would leave its rule matching nothing, silently), and the classes of
 * the startup and casting paths are covered. Whether the profile makes anything faster can only be measured on a phone.
 */
class BaselineProfileTest {
    private val profile = File("src/main/baseline-prof.txt")
    private val rules = profile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }

    // A class rule `L...;` or a method rule `[HSP]+L...;->name(args)return`.
    private val classRule = Regex("""L[A-Za-z0-9_/$*]+;""")
    private val methodRule = Regex("""[HSP]+L[A-Za-z0-9_/$*]+;->[A-Za-z0-9_<>$*]+\([A-Za-z0-9_/$;\[*]*\)[A-Za-z0-9_/$;\[*]+""")

    private fun descriptor(rule: String) = rule.trimStart('H', 'S', 'P').substringBefore("->")

    private fun matches(rule: String, className: String): Boolean {
        val pattern = descriptor(rule).split("**").joinToString(".*") { part ->
            part.split("*").joinToString("[^/]*") { Regex.escape(it) }
        }
        return Regex(pattern).matches("L" + className.replace('.', '/') + ";")
    }

    @Test fun everyLineIsAValidRule() {
        assertTrue("the profile is empty", rules.isNotEmpty())
        rules.forEach { assertTrue("not a profile rule: $it", classRule.matches(it) || methodRule.matches(it)) }
    }

    @Test fun everyMethodRuleHasItsClassRule() {
        val classes = rules.filter { classRule.matches(it) }.toSet()
        rules.filter { methodRule.matches(it) }.forEach { assertTrue("no class rule for $it", descriptor(it) in classes) }
    }

    @Test fun appRulesNameExistingPackages() {
        val sources = File("src/main/java")
        rules.filter { descriptor(it).startsWith("Lcom/allcast/") }.forEach { rule ->
            val dir = File(sources, descriptor(rule).removePrefix("L").substringBefore("*").trimEnd('/'))
            assertTrue("$rule names no source package", dir.isDirectory && dir.walk().any { it.extension == "kt" })
        }
    }

    @Test fun startupAndCastingPathsAreCovered() {
        val startup = listOf(
            "com.allcast.AllcastApplication", "com.allcast.MainActivity", "com.allcast.MainViewModel",
            "com.allcast.ui.AllcastAppKt", "com.allcast.ui.home.HomeScreenKt", "com.allcast.ui.theme.Txt",
            "com.allcast.ui.theme.Sym", "com.allcast.discovery.DeviceDiscovery", "com.allcast.data.SettingsRepository",
        )
        val casting = listOf(
            "com.allcast.cast.CastController", "com.allcast.capture.ScreenCapture", "com.allcast.capture.VideoEncoder",
            "com.allcast.protocol.googlecast.StreamSender", "com.allcast.protocol.airplay.AirPlaySession",
            "com.allcast.capture.MirrorService",
        )
        val methodRules = rules.filter { methodRule.matches(it) }
        fun flags(c: String) = methodRules.filter { matches(it, c) }.map { it.takeWhile { ch -> ch in "HSP" } }
        startup.forEach { assertEquals("startup flags of $it", listOf("HSP"), flags(it)) }
        casting.forEach { assertEquals("casting flags of $it", listOf("HP"), flags(it)) }
        // Rarely opened screens stay interpreted.
        assertEquals(emptyList<String>(), flags("com.allcast.ui.settings.SettingsScreenKt"))
    }
}
