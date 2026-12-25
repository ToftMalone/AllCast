package com.allcast.ui.miracast

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import com.allcast.ui.components.Hairline
import com.allcast.ui.components.SectionCard
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs

/**
 * The style laid out as the mockups' CSS does: the extra leading of a line split evenly above and below it, and kept on
 * the first and last lines. Compose's default (proportional, first and last lines trimmed) makes a text block shorter
 * than its lines, which pulls everything below it up by a few dp.
 */
val TextStyle.css: TextStyle
    get() = merge(TextStyle(lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)))

/** 28 dp circle in the accent container with its number in on-container, RF 13/16 700. */
@Composable
fun NumberBadge(number: Int, modifier: Modifier = Modifier) {
    val accent = AllcastTheme.accent
    Box(modifier.size(28.dp).clip(CircleShape).background(accent.container), contentAlignment = Alignment.Center) {
        Text(number.toString(), style = Txt.numberBadge.css, color = accent.onContainer)
    }
}

/**
 * Card of numbered steps (Miracast « En 3 étapes »): r24 on `surfaceContainerLow`, padding 6/16/8, header min-h 36 RF
 * 14/20 600 in the accent, rows min-h 48 (10 above and below a label of several lines) with a 28 dp [NumberBadge] and the
 * label RF 15/20, a hairline above each row after the first.
 */
@Composable
fun NumberedStepsCard(header: String, steps: List<String>, modifier: Modifier = Modifier) {
    SectionCard(modifier, padding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 8.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = 36.dp).semantics { heading() }, contentAlignment = Alignment.CenterStart) {
            Text(header, style = Txt.sectionHeader.css, color = AllcastTheme.accent.accent)
        }
        steps.forEachIndexed { i, step ->
            if (i > 0) Hairline()
            StepRow(i + 1, step)
        }
    }
}

@Composable
private fun StepRow(number: Int, text: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        NumberBadge(number)
        Text(text, Modifier.weight(1f), style = Txt.stepLabel.css, color = cs.onSurface)
    }
}

/**
 * Card of separate options (not steps to do in order): [NumberedStepsCard]'s look, each row with its own symbol in the
 * 28 dp accent circle instead of a number.
 */
@Composable
fun OptionsCard(header: String, options: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    val accent = AllcastTheme.accent
    SectionCard(modifier, padding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 8.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = 36.dp).semantics { heading() }, contentAlignment = Alignment.CenterStart) {
            Text(header, style = Txt.sectionHeader.css, color = accent.accent)
        }
        options.forEachIndexed { i, (icon, text) ->
            if (i > 0) Hairline()
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(Modifier.size(28.dp).clip(CircleShape).background(accent.container), contentAlignment = Alignment.Center) {
                    Symbol(icon, size = 18.dp, tint = accent.onContainer, description = null)
                }
                Text(text, Modifier.weight(1f), style = Txt.stepLabel.css, color = cs.onSurface)
            }
        }
    }
}
