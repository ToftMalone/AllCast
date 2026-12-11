package com.allcast.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.allcast.R

private val Weights = listOf(300, 400, 500, 600, 700, 800)

@OptIn(ExperimentalTextApi::class)
private fun variableFamily(res: Int) = FontFamily(
    Weights.map { w ->
        Font(res, weight = FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
    },
)

/** Google Sans Flex: titles, headlines and live metrics. */
val GoogleSansFlex = variableFamily(R.font.google_sans_flex)

/** Roboto Flex: card titles, body and labels. */
val RobotoFlex = variableFamily(R.font.roboto_flex)

@OptIn(ExperimentalTextApi::class)
val SymbolsOutlined = FontFamily(
    Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 0f))),
)

@OptIn(ExperimentalTextApi::class)
val SymbolsFilled = FontFamily(
    Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 1f))),
)

private fun lsPx(px: Float, size: Float): TextUnit = (px / size).em

/**
 * CSS line boxes: the leading is split evenly above and below every line, the first and last included (Compose's
 * default trims it at both ends, which makes each text a few dp shorter than in the mockups).
 */
private val CssLineHeight = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

/** Google Sans Flex text style, sizes in sp matching the dp values of the mockups; [tracking] in px as in the mockups. */
fun gs(size: Int, line: Int = size, weight: Int = 500, tracking: Float = 0f, tnum: Boolean = false) = TextStyle(
    fontFamily = GoogleSansFlex,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = FontWeight(weight),
    letterSpacing = lsPx(tracking, size.toFloat()),
    fontFeatureSettings = if (tnum) "tnum" else null,
    lineHeightStyle = CssLineHeight,
)

/** Roboto Flex text style. Its digits are tabular by default (the bundled subset has no tnum feature). */
fun rf(size: Number, line: Number = size.toFloat() * 1.4f, weight: Int = 400, tracking: Float = 0f) = TextStyle(
    fontFamily = RobotoFlex,
    fontSize = size.toFloat().sp,
    lineHeight = line.toFloat().sp,
    fontWeight = FontWeight(weight),
    letterSpacing = lsPx(tracking, size.toFloat()),
    lineHeightStyle = CssLineHeight,
)

/**
 * The text styles of the mockups by name (design/spec/00-index.md §2.2). Use these rather than raw [gs]/[rf] calls,
 * so a style changes in one place.
 */
object Txt {
    val onboardingTitle = gs(36, 44, 500, -0.5f)
    val brandTitle = gs(32, 40, 500, -0.3f)
    val pageTitle = gs(32, 40, 500)
    val pinDigit = gs(32, 40, 500, tnum = true)
    val addressDisplay = gs(30, 36, 500, tnum = true)
    val metric = gs(28, 32, 500, tnum = true)
    val stateTitle = gs(26, 32, 500).copy(lineBreak = LineBreak.Heading)
    val keypadDigit = gs(26, 32, 500, tnum = true)
    val tvCode = gs(26, 30, 500, 6f, tnum = true)
    val mediaTitle = gs(24, 32, 500)
    val heroTitleSmall = gs(24, 30, 500)
    val topBarTitle = gs(22, 28, 500)
    val cardTitleLarge = rf(18, 24, 600)
    val cardTitle = rf(17, 22, 600)
    val listTitle = rf(16, 22, 600)
    val settingsTitle = rf(16, 22, 500)
    val input = rf(16, 24, 400)
    val buttonLarge = rf(16, 20, 600)
    val stateBody = rf(15, 22, 400)
    val buttonMedium = rf(15, 20, 600)
    val rowTitle = rf(15, 20, 500)
    val stepLabel = rf(15, 20, 400)
    val sectionHeader = rf(14, 20, 600)
    val labelMedium = rf(14, 20, 500)
    val body = rf(14, 20, 400)
    val rankNumber = rf(14, 20, 700)
    val segmentLabel = rf(14, 18, 600)
    val chipLabel = rf(13, 18, 600)
    val statusLabel = rf(13, 18, 500)
    val pillLabel = rf(13, 18, 700)
    val supporting = rf(13, 18, 400)
    val numberBadge = rf(13, 16, 700)
    val permissionSubtitle = rf(12, 17, 400)
    val footnote = rf(12, 18, 400)
    val badge = rf(12, 16, 700, 0.3f)
    val countLabel = rf(12, 16, 600)
    val labelSmall = rf(12, 16, 500)
    val caption = rf(12, 16, 400)
    val tag = rf(11, 14, 600)
    val micro = rf(11, 14, 500)
    /** Technical text (the journal's lines): the platform's monospace, 12/16. Not in the mockups. */
    val mono = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        lineHeightStyle = CssLineHeight,
    )
}

/**
 * The mockups' CSS line box: the extra space of the line height split evenly above and below the text, nothing
 * trimmed. Compose trims it from the first and last lines by default, so a 15/20 text is 17.5 dp tall instead of 20
 * and stacked texts come out a few dp shorter than in the mockups.
 */
fun TextStyle.cssLineBox(): TextStyle =
    copy(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None))

val AllcastTypography = Typography(
    displayLarge = gs(57, 64, 400),
    displayMedium = gs(45, 52, 400),
    displaySmall = gs(36, 44, 400),
    headlineLarge = gs(32, 40, 500),
    headlineMedium = gs(28, 36, 500),
    headlineSmall = gs(24, 32, 500),
    titleLarge = gs(22, 28, 500),
    titleMedium = rf(16, 24, 600),
    titleSmall = rf(14, 20, 600),
    bodyLarge = rf(16, 24, 400),
    bodyMedium = rf(14, 20, 400),
    bodySmall = rf(12, 16, 400),
    labelLarge = rf(14, 20, 600),
    labelMedium = rf(12, 16, 600),
    labelSmall = rf(11, 16, 500),
)
