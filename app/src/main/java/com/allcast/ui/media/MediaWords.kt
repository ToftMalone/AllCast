package com.allcast.ui.media

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.allcast.R
import com.allcast.data.SectionLabels
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.util.S
import com.allcast.util.mediaTime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** How a photo or video is named on screen and by TalkBack: its date and time, which tell two of a day apart. */
class MediaWords(locale: Locale, clock24: Boolean, private val today: LocalDate = LocalDate.now(), private val zone: ZoneId = ZoneId.systemDefault()) {
    private val labels = SectionLabels(locale, zone)
    private val time = DateTimeFormatter.ofPattern(if (clock24) "HH:mm" else "h:mm a", locale)

    /** « 5 décembre, 14:32 ». */
    fun date(item: MediaItem): String =
        S(R.string.media_date_time, labels.spokenDate(item.dateMs, today), time.format(Instant.ofEpochMilli(item.dateMs).atZone(zone)))

    /** « Photo du 5 décembre, 14:32 », « Vidéo du 5 décembre, 14:32, durée 2:14 ». */
    fun spoken(item: MediaItem): String = when (item.type) {
        MediaType.Photo -> S(R.string.media_a11y_photo, date(item))
        MediaType.Video -> S(R.string.media_a11y_video, date(item), mediaTime(item.durationMs))
    }

    /** [spoken], then where it is: « Photo du 5 décembre, 14:32, sur la TV ». */
    fun spoken(item: MediaItem, state: String?): String =
        if (state == null) spoken(item) else S(R.string.media_a11y_with_state, spoken(item), state.replaceFirstChar { it.lowercase() })
}

@Composable
fun rememberMediaWords(): MediaWords {
    val locale = LocalConfiguration.current.locales[0]
    val clock24 = DateFormat.is24HourFormat(LocalContext.current)
    return remember(locale, clock24) { MediaWords(locale, clock24) }
}
