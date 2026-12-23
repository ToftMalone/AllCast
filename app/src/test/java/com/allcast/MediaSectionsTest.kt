package com.allcast

import com.allcast.data.SectionLabels
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The date sections of the gallery, in both languages: today, yesterday, a day for a month, then a month. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = FakeApp::class)
class MediaSectionsTest {
    private val today = LocalDate.of(2026, 12, 11)

    private fun sections(locale: Locale): List<String> {
        val labels = SectionLabels(locale, ZoneOffset.UTC)
        fun at(d: LocalDate) = labels.section(d.atTime(14, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), today)
        return listOf(at(today), at(today.minusDays(1)), at(LocalDate.of(2026, 12, 5)), at(LocalDate.of(2026, 7, 14)), at(today.plusDays(2)))
    }

    @Test @Config(qualifiers = "fr")
    fun french() = assertEquals(
        listOf("Aujourd’hui", "Hier", "Samedi 5 décembre", "Juillet 2026", "Aujourd’hui"),
        sections(Locale.FRENCH),
    )

    @Test @Config(qualifiers = "en")
    fun english() = assertEquals(
        listOf("Today", "Yesterday", "Saturday, December 5", "July 2026", "Today"),
        sections(Locale.ENGLISH),
    )
}
