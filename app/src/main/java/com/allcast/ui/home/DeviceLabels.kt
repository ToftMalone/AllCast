package com.allcast.ui.home

import com.allcast.R
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Protocol
import com.allcast.ui.components.ShapeKind
import com.allcast.ui.components.glyph
import com.allcast.ui.components.shape
import com.allcast.ui.theme.Sym
import com.allcast.util.S
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Glyph of a device on its card: it depends on what the device is, not only on its protocol (spec 01 §2.2): a Cast
 * TV shows `tv`, a Chromecast `cast`, the others their protocol's glyph.
 */
fun deviceGlyph(device: Device, protocol: Protocol): String = when {
    device.kind == DeviceKind.Tv && (protocol == Protocol.GoogleCast || protocol == Protocol.AirPlay) -> Sym.Tv
    device.kind == DeviceKind.Speaker -> Sym.Speaker
    else -> protocol.glyph
}

/** Shape of a device's card: a Cast dongle is the rounded square with its pulse ring, the others their protocol's. */
fun deviceShape(device: Device, protocol: Protocol): ShapeKind =
    if (device.kind == DeviceKind.Dongle && protocol == Protocol.GoogleCast) ShapeKind.RoundedSquare else protocol.shape

/** In French, the device is « la TV », « la box », « l’enceinte » (feminine) or « le Chromecast », « l’ordinateur ». */
private val Device.feminine: Boolean
    get() = kind == DeviceKind.Tv || kind == DeviceKind.SetTopBox || kind == DeviceKind.Speaker

private val separator: String get() = S(R.string.home_separator)

/** « Salon · Google Cast », then « · utilisée hier soir » when [withLastUse] and the device was used. */
fun deviceSubtitle(device: Device, protocol: Protocol, withLastUse: Boolean, now: Long, locale: Locale): String {
    val parts = listOfNotNull(
        device.room?.takeIf { it.isNotBlank() },
        protocol.label,
        device.lastUsedAt?.takeIf { withLastUse }?.let { lastUse(device, it, now, locale) },
    )
    return parts.joinToString(separator)
}

/** « Salon · prête »: the room and the state of a device in the search results. */
fun deviceReadyLine(device: Device): String {
    val ready = S(if (device.feminine) R.string.home_ready_f else R.string.home_ready_m)
    val room = device.room?.takeIf { it.isNotBlank() } ?: return ready.replaceFirstChar { it.titlecase() }
    return room + separator + ready
}

/** « utilisée hier soir ». */
private fun lastUse(device: Device, at: Long, now: Long, locale: Locale): String =
    S(if (device.feminine) R.string.home_used_f else R.string.home_used_m, usedWhen(at, now, locale))

/**
 * When something happened, relative to [now]: « à l’instant », « ce matin », « hier soir », « lundi », « le 5 déc. ».
 * Mornings run from 5 to 12 h, afternoons to 18 h, evenings to midnight; earlier is the night.
 */
fun usedWhen(at: Long, now: Long, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): String {
    if (now - at < 15 * 60_000L) return S(R.string.home_when_just_now)
    val t = Instant.ofEpochMilli(at).atZone(zone)
    val days = ChronoUnit.DAYS.between(t.toLocalDate(), Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
    val part = when (t.hour) {
        in 5..11 -> 0
        in 12..17 -> 1
        in 18..23 -> 2
        else -> 3
    }
    return when {
        days <= 0L -> S(
            when (part) {
                0 -> R.string.home_when_this_morning
                1 -> R.string.home_when_this_afternoon
                2 -> R.string.home_when_this_evening
                else -> R.string.home_when_tonight
            },
        )
        days == 1L -> S(
            when (part) {
                0 -> R.string.home_when_yesterday_morning
                1 -> R.string.home_when_yesterday_afternoon
                2 -> R.string.home_when_yesterday_evening
                else -> R.string.home_when_yesterday
            },
        )
        days < 7L -> S(R.string.home_when_weekday, t.dayOfWeek.getDisplayName(TextStyle.FULL, locale))
        else -> {
            val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "dMMM")
            S(R.string.home_when_date, DateTimeFormatter.ofPattern(pattern, locale).format(t))
        }
    }
}
