package com.allcast.ui.components

import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.SymbolsFilled
import com.allcast.ui.theme.SymbolsOutlined
import com.allcast.util.S

/**
 * What a screen reader says for an action icon ("Retour", "Fermer"…), or null for one that only decorates. The glyphs
 * are ligatures: left alone, TalkBack would read their font names ("arrow_back").
 */
fun symbolLabel(name: String): String? = when (name) {
    Sym.ArrowBack -> S(R.string.a11y_back)
    Sym.Close, Sym.Cancel -> S(R.string.a11y_close)
    Sym.Refresh -> S(R.string.a11y_refresh)
    Sym.Share -> S(R.string.a11y_share)
    Sym.Settings -> S(R.string.a11y_settings)
    Sym.Search -> S(R.string.a11y_search)
    Sym.Add -> S(R.string.a11y_add)
    Sym.ChevronLeft -> S(R.string.a11y_previous)
    Sym.ChevronRight -> S(R.string.a11y_next)
    Sym.Delete -> S(R.string.a11y_delete)
    Sym.MoreVert -> S(R.string.a11y_more)
    Sym.Help -> S(R.string.a11y_help)
    Sym.ContentCopy -> S(R.string.a11y_copy)
    Sym.Edit -> S(R.string.a11y_edit)
    Sym.History -> S(R.string.a11y_history)
    Sym.Backspace -> S(R.string.a11y_backspace)
    else -> null
}

/**
 * A Material Symbols Rounded glyph rendered from the bundled variable font (FILL axis 0 or 1). A screen reader hears
 * [description] (by default the action the icon stands for), or nothing for a decorative one.
 */
@Composable
fun Symbol(
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    filled: Boolean = false,
    tint: Color = LocalContentColor.current,
    description: String? = symbolLabel(name),
) {
    val sp = with(LocalDensity.current) { size.toSp() }
    Text(
        text = name,
        modifier = modifier
            // The font's ascent and descent make its line 1.2 × the size, and a line can't be set shorter: keep the
            // box at size × size, the glyph centred, as the mockups' SVG icons.
            .layout { measurable, constraints ->
                val p = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                val h = size.roundToPx().coerceIn(constraints.minHeight, constraints.maxHeight)
                layout(p.width, h) { p.place(0, (h - p.height) / 2) }
            }
            .clearAndSetSemantics { if (description != null) contentDescription = description },
        style = TextStyle(
            fontFamily = if (filled) SymbolsFilled else SymbolsOutlined,
            fontSize = sp,
            lineHeight = sp,
            color = tint,
            textAlign = TextAlign.Center,
        ),
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        softWrap = false,
    )
}
