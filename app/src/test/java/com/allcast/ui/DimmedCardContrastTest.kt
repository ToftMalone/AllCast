package com.allcast.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.allcast.ui.home.CardDim
import com.allcast.ui.theme.AccentRoles
import com.allcast.ui.theme.NeutralDark
import com.allcast.ui.theme.NeutralLight
import com.allcast.ui.theme.ProtocolColors
import com.allcast.ui.theme.ProtocolColorsDark
import com.allcast.ui.theme.ProtocolColorsLight
import com.allcast.ui.theme.RoseDark
import com.allcast.ui.theme.RoseLight
import com.allcast.ui.theme.harmonizedProtocolColors
import com.google.android.material.color.utilities.Hct
import com.google.android.material.color.utilities.MaterialDynamicColors
import com.google.android.material.color.utilities.SchemeTonalSpot
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A dimmed home card (another device selected) keeps its texts readable: composited exactly as drawn (HomeCards.kt,
 * [CardDim]), the title, the subtitle and the « Recommandé » badge reach at least 4.5:1 in light and dark, with the
 * Rose and Neutral palettes and with the protocol colours harmonised to dynamic primaries (six seeds: test data, not
 * the app's colours).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DimmedCardContrastTest {
    /** Alpha blending as Android draws it: per channel, in the sRGB-encoded values. */
    private fun over(back: Color, front: Color, alpha: Float) = Color(
        red = back.red + (front.red - back.red) * alpha,
        green = back.green + (front.green - back.green) * alpha,
        blue = back.blue + (front.blue - back.blue) * alpha,
    )

    private fun luminance(c: Color): Double {
        fun ch(v: Float): Double = if (v <= 0.04045f) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun check(what: String, surface: Color, roles: AccentRoles) {
        val card = over(surface, roles.container, CardDim.CONTAINER)
        val title = over(card, roles.onContainer, CardDim.TEXT)
        val subtitle = over(card, roles.onContainer, CardDim.TEXT * 0.85f)
        // The badge is one layer (its pill and its text) faded to CardDim.TEXT over the card; also checked as if each
        // draw were faded on its own (the stricter way to read it).
        val badgeBg = over(card, roles.accent, CardDim.TEXT)
        val badgeText = over(card, roles.onAccent, CardDim.TEXT)
        val badgeTextPerDraw = over(badgeBg, roles.onAccent, CardDim.TEXT)
        listOf(
            "title" to contrast(title, card),
            "subtitle" to contrast(subtitle, card),
            "badge" to contrast(badgeText, badgeBg),
            "badge per draw" to contrast(badgeTextPerDraw, badgeBg),
        ).forEach { (part, ratio) ->
            assertTrue("$what $part: %.2f:1".format(ratio), ratio >= 4.5)
        }
    }

    private fun checkAll(what: String, scheme: ColorScheme, protocols: ProtocolColors) {
        check("$what Cast", scheme.surface, protocols.cast)
        check("$what AirPlay", scheme.surface, protocols.airplay)
        check("$what Miracast", scheme.surface, protocols.miracast)
    }

    @Test fun roseAndNeutral() {
        checkAll("Rose light", RoseLight, ProtocolColorsLight)
        checkAll("Rose dark", RoseDark, ProtocolColorsDark)
        checkAll("Neutral light", NeutralLight, ProtocolColorsLight)
        checkAll("Neutral dark", NeutralDark, ProtocolColorsDark)
    }

    @Test fun dynamicColours() {
        val seeds = listOf(0xFF8C4A5A, 0xFF455E83, 0xFF6750A4, 0xFF006E1C, 0xFFB3261E, 0xFF7D5700).map { it.toInt() }
        val roles = MaterialDynamicColors()
        for (seed in seeds) for (dark in listOf(false, true)) {
            val scheme = SchemeTonalSpot(Hct.fromInt(seed), dark, 0.0)
            val primary = Color(roles.primary().getArgb(scheme))
            val surface = Color(roles.surface().getArgb(scheme))
            val protocols = harmonizedProtocolColors(primary, dark)
            val what = "seed #%06X %s".format(seed and 0xFFFFFF, if (dark) "dark" else "light")
            check("$what Cast", surface, protocols.cast)
            check("$what AirPlay", surface, protocols.airplay)
            check("$what Miracast", surface, protocols.miracast)
            // The primary itself is the seed's, as on a phone with dynamic colour.
            assertTrue(primary.toArgb() != 0)
        }
    }
}
