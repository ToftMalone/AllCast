package com.allcast.util

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Numbers the way the phone's language writes them, with a true minus sign: "1 234,5" in French (narrow no-break
 * space, decimal comma), "1,234.5" in English.
 */
fun fmt(value: Number, decimals: Int = 0): String {
    val v = value.toDouble()
    if (v.isNaN()) return "—"
    val a = abs(v)
    val fixed = if (decimals == 0) a.roundToLong().toString() else String.format(java.util.Locale.ROOT, "%.${decimals}f", a)
    val french = java.util.Locale.getDefault().language == "fr"
    val symbols = java.text.DecimalFormatSymbols.getInstance()
    val group = if (french) " " else symbols.groupingSeparator.toString()
    val decimal = if (french) "," else symbols.decimalSeparator.toString()
    val parts = fixed.split('.')
    val int = parts[0].reversed().chunked(3).joinToString(group).reversed()
    val out = if (parts.size > 1) "$int$decimal${parts[1]}" else int
    val isZero = out.none { it in '1'..'9' }
    return if (v < 0 && !isZero) "−$out" else out
}

/** "12:47", "1:02:03": a session's duration. */
fun clock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
}

/** "2:14", "1:02:03": a position in a video. */
fun mediaTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}
