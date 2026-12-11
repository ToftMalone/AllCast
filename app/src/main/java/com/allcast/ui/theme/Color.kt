package com.allcast.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.allcast.model.Protocol
import com.google.android.material.color.MaterialColors

/** Seed #8C4A5A: the palette of the mockups, used when the platform cannot provide wallpaper colors. */
val RoseLight = lightColorScheme(
    primary = Color(0xFF8C4A5A), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD9E0), onPrimaryContainer = Color(0xFF3A0718),
    secondary = Color(0xFF75565C), onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFD9E0), onSecondaryContainer = Color(0xFF2B151A),
    tertiary = Color(0xFF7B5733), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDCBE), onTertiaryContainer = Color(0xFF2C1600),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFFF8F7), onBackground = Color(0xFF22191B),
    surface = Color(0xFFFFF8F7), onSurface = Color(0xFF22191B),
    surfaceVariant = Color(0xFFF3DDE0), onSurfaceVariant = Color(0xFF524345),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFCF0F1),
    surfaceContainer = Color(0xFFF6EAEB), surfaceContainerHigh = Color(0xFFF1E4E5),
    surfaceContainerHighest = Color(0xFFEBDEE0),
    outline = Color(0xFF847375), outlineVariant = Color(0xFFD7C1C4),
    inverseSurface = Color(0xFF382E30), inverseOnSurface = Color(0xFFFEEDEF),
    inversePrimary = Color(0xFFFFB1C1),
)

val RoseDark = darkColorScheme(
    primary = Color(0xFFFFB1C1), onPrimary = Color(0xFF551D2D),
    primaryContainer = Color(0xFF713343), onPrimaryContainer = Color(0xFFFFD9E0),
    secondary = Color(0xFFE4BDC3), onSecondary = Color(0xFF43292E),
    secondaryContainer = Color(0xFF5C3F44), onSecondaryContainer = Color(0xFFFFD9E0),
    tertiary = Color(0xFFEDBD91), onTertiary = Color(0xFF462A09),
    tertiaryContainer = Color(0xFF60401E), onTertiaryContainer = Color(0xFFFFDCBE),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF191113), onBackground = Color(0xFFEFDFE1),
    surface = Color(0xFF191113), onSurface = Color(0xFFEFDFE1),
    surfaceVariant = Color(0xFF524345), onSurfaceVariant = Color(0xFFD7C1C4),
    surfaceContainerLowest = Color(0xFF140C0E), surfaceContainerLow = Color(0xFF22191B),
    surfaceContainer = Color(0xFF261D1F), surfaceContainerHigh = Color(0xFF312829),
    surfaceContainerHighest = Color(0xFF3C3234),
    outline = Color(0xFF9F8C8F), outlineVariant = Color(0xFF524345),
    inverseSurface = Color(0xFFEFDFE1), inverseOnSurface = Color(0xFF382E30),
    inversePrimary = Color(0xFF8C4A5A),
)

/** Neutral base palette shown when Dynamic Color is turned off. */
val NeutralLight = RoseLight.copy(
    primary = Color(0xFF455E83), onPrimary = Color.White,
    primaryContainer = Color(0xFFD6E3FF), onPrimaryContainer = Color(0xFF001B3D),
    secondary = Color(0xFF565F71), secondaryContainer = Color(0xFFDAE2F9), onSecondaryContainer = Color(0xFF131C2B),
    background = Color(0xFFF8F9FB), onBackground = Color(0xFF191C20),
    surface = Color(0xFFF8F9FB), onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFE0E2EC), onSurfaceVariant = Color(0xFF43474E),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF2F3F7),
    surfaceContainer = Color(0xFFECEEF2), surfaceContainerHigh = Color(0xFFE6E8EC),
    surfaceContainerHighest = Color(0xFFE0E2E6),
    outline = Color(0xFF73777F), outlineVariant = Color(0xFFC3C6CF),
    inverseSurface = Color(0xFF2E3035), inverseOnSurface = Color(0xFFF0F0F7),
    inversePrimary = Color(0xFFADC6EE), surfaceTint = Color(0xFF455E83),
)

val NeutralDark = RoseDark.copy(
    primary = Color(0xFFADC6EE), onPrimary = Color(0xFF133053),
    primaryContainer = Color(0xFF2D476A), onPrimaryContainer = Color(0xFFD6E3FF),
    secondary = Color(0xFFBEC6DC), secondaryContainer = Color(0xFF3E4759), onSecondaryContainer = Color(0xFFDAE2F9),
    background = Color(0xFF111318), onBackground = Color(0xFFE2E2E9),
    surface = Color(0xFF111318), onSurface = Color(0xFFE2E2E9),
    surfaceVariant = Color(0xFF43474E), onSurfaceVariant = Color(0xFFC3C6CF),
    surfaceContainerLowest = Color(0xFF0C0E13), surfaceContainerLow = Color(0xFF191C20),
    surfaceContainer = Color(0xFF1D2024), surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF33353A),
    outline = Color(0xFF8D9199), outlineVariant = Color(0xFF43474E),
    inverseSurface = Color(0xFFE2E2E9), inverseOnSurface = Color(0xFF2E3035),
    inversePrimary = Color(0xFF455E83), surfaceTint = Color(0xFFADC6EE),
)

@Immutable
data class AccentRoles(
    val accent: Color,
    val onAccent: Color,
    val container: Color,
    val onContainer: Color,
)

/**
 * The accent of each protocol (Fondations board): Google Cast takes All Radio Tools' Wi-Fi blue, AirPlay the Bluetooth
 * violet, Miracast the SDR teal, DLNA the mobile-network green and the web browser the GNSS amber.
 */
@Immutable
data class ProtocolColors(
    val cast: AccentRoles,
    val airplay: AccentRoles,
    val miracast: AccentRoles,
    val dlna: AccentRoles,
    val browser: AccentRoles,
    /** Done, granted, found (the DLNA green). */
    val success: Color,
    /** Advice and warnings (Ne pas déranger, contenu protégé). */
    val warning: Color,
    /** Floating surfaces: dock, selected card, mini-player. */
    val shadow: Color,
    /** "En direct" dot. */
    val live: Color,
) {
    operator fun get(p: Protocol): AccentRoles = when (p) {
        Protocol.GoogleCast -> cast
        Protocol.AirPlay -> airplay
        Protocol.Miracast -> miracast
        Protocol.Dlna -> dlna
        Protocol.Browser -> browser
    }
}

private val BaseAccents = mapOf(
    Protocol.GoogleCast to Color(0xFF3A5BA9),
    Protocol.AirPlay to Color(0xFF5E4DB2),
    Protocol.Miracast to Color(0xFF006A6A),
    Protocol.Dlna to Color(0xFF2F6A3E),
    Protocol.Browser to Color(0xFF7F5700),
)

val ProtocolColorsLight = ProtocolColors(
    cast = AccentRoles(Color(0xFF3A5BA9), Color.White, Color(0xFFDAE2FF), Color(0xFF001946)),
    airplay = AccentRoles(Color(0xFF5E4DB2), Color.White, Color(0xFFE6DEFF), Color(0xFF1A0063)),
    miracast = AccentRoles(Color(0xFF006A6A), Color.White, Color(0xFF9CF1F0), Color(0xFF002020)),
    dlna = AccentRoles(Color(0xFF2F6A3E), Color.White, Color(0xFFB2F1BA), Color(0xFF00210C)),
    browser = AccentRoles(Color(0xFF7F5700), Color.White, Color(0xFFFFDEA6), Color(0xFF281800)),
    success = Color(0xFF2F6A3E),
    warning = Color(0xFF8A5A00),
    shadow = Color(0x47461423),
    live = Color(0xFFBA1A1A),
)

val ProtocolColorsDark = ProtocolColors(
    cast = AccentRoles(Color(0xFFB1C5FF), Color(0xFF002C71), Color(0xFF23438F), Color(0xFFDAE2FF)),
    airplay = AccentRoles(Color(0xFFCBBEFF), Color(0xFF2F1A83), Color(0xFF46339A), Color(0xFFE6DEFF)),
    miracast = AccentRoles(Color(0xFF80D5D4), Color(0xFF003737), Color(0xFF004F4F), Color(0xFF9CF1F0)),
    dlna = AccentRoles(Color(0xFF97D5A0), Color(0xFF003919), Color(0xFF155129), Color(0xFFB2F1BA)),
    browser = AccentRoles(Color(0xFFF8BD49), Color(0xFF432C00), Color(0xFF604100), Color(0xFFFFDEA6)),
    success = Color(0xFF97D5A0),
    warning = Color(0xFFF8BD49),
    shadow = Color(0x99000000),
    live = Color(0xFFFFB4AB),
)

/** Protocol accents shifted toward the dynamic primary, each expanded into its 4 Compose roles. */
fun harmonizedProtocolColors(primary: Color, dark: Boolean): ProtocolColors {
    val base = if (dark) ProtocolColorsDark else ProtocolColorsLight
    fun roles(p: Protocol): AccentRoles {
        val harmonized = MaterialColors.harmonize(BaseAccents.getValue(p).toArgb(), primary.toArgb())
        val r = MaterialColors.getColorRoles(harmonized, !dark)
        return AccentRoles(Color(r.accent), Color(r.onAccent), Color(r.accentContainer), Color(r.onAccentContainer))
    }
    return base.copy(
        cast = roles(Protocol.GoogleCast),
        airplay = roles(Protocol.AirPlay),
        miracast = roles(Protocol.Miracast),
        dlna = roles(Protocol.Dlna),
        browser = roles(Protocol.Browser),
    )
}

fun staticColorScheme(dark: Boolean): ColorScheme = if (dark) NeutralDark else NeutralLight
fun roseColorScheme(dark: Boolean): ColorScheme = if (dark) RoseDark else RoseLight
