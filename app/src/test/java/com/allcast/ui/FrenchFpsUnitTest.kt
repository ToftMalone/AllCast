package com.allcast.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * French « i/s » never breaks across lines: word joiners (U+2060) hold « i⁠/⁠s » together, and a no-break space ties it
 * to its number (« 60 i⁠/⁠s »), so a line never ends with « 60 i/ » or « 60 ».
 */
class FrenchFpsUnitTest {
    private val res: File = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    @Test fun unitHeldTogetherAndToItsNumber() {
        val unit = "i⁠/⁠s"
        var seen = 0
        res.resolve("values-fr").listFiles { f -> f.name.startsWith("strings") }!!.forEach { f ->
            val text = f.readText()
            assertFalse("${f.name}: « i/s » without word joiners", "i/s" in text)
            var i = text.indexOf(unit)
            while (i >= 0) {
                seen++
                val before = text.substring(maxOf(0, i - 2), i)
                // After a number or a %d placeholder, a no-break space; else the unit stands alone (a metric tile's unit).
                if (before.last() != '>') assertEquals("${f.name}: « ${before}i/s »", ' ', before.last())
                i = text.indexOf(unit, i + 1)
            }
        }
        assertEquals(true, seen > 0)
    }
}
