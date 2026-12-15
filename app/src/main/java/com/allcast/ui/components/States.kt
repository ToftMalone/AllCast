package com.allcast.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs

/** [count] rings of [size] pulsing every [periodMs], staggered by [staggerMs] (Connexion). */
@Composable
fun PulseRings(color: Color, size: Dp, modifier: Modifier = Modifier, count: Int = 3, periodMs: Int = 2400, staggerMs: Int = 800) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        repeat(count) { PulseRing(color, size, periodMs, delayMs = it * staggerMs) }
    }
}

/**
 * Empty or error state (`EmptyState` / `StateMessage`): a 120 dp Cookie 9 in `surfaceContainerHighest` spinning in
 * 40 s with a 52 dp icon (outlined, as the spec's `wifi_find`; [iconFilled] for a FILL 1 glyph), title GSF 26/32
 * (mt 28), body RF 15/22 max 300 wide in balanced lines (mt 10), optional [status] (mt 16), then the [primary] button
 * (mt 28) and the [secondary] one (mt 8). It rises into place
 * (All Radio Tools' StatePanel).
 */
@Composable
fun EmptyState(
    icon: String,
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    status: (@Composable () -> Unit)? = null,
    primary: (@Composable () -> Unit)? = null,
    secondary: (@Composable () -> Unit)? = null,
    iconFilled: Boolean = false,
    shape: @Composable () -> Unit = {
        ExpressiveShape(ShapeKind.Cookie9, 120.dp, cs.surfaceContainerHighest, periodMs = 40_000, reverse = false) {
            Symbol(icon, size = 52.dp, filled = iconFilled, tint = cs.onSurfaceVariant, description = null)
        }
    },
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp),
) {
    Column(
        modifier.fillMaxWidth().padding(contentPadding).fadeUp(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        shape()
        Spacer(Modifier.height(28.dp))
        Text(title, Modifier.semantics { heading() }, style = Txt.stateTitle, color = cs.onSurface, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(
            body, Modifier.widthIn(max = 300.dp),
            style = Txt.stateBody.copy(lineBreak = LineBreak.Heading), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        if (status != null) { Spacer(Modifier.height(16.dp)); status() }
        if (primary != null) { Spacer(Modifier.height(28.dp)); primary() }
        if (secondary != null) { Spacer(Modifier.height(8.dp)); secondary() }
    }
}
