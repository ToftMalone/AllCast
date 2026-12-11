package com.allcast.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import com.allcast.R
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.cs
import com.allcast.util.S

/**
 * Whether the app still runs on the mockup's demo content (MainViewModel.demoContent): its devices and media, and
 * connections, pairing, sessions and playback that only move the interface. Screens that would look like they work say
 * so with a [DemoNote] while it is true.
 */
val LocalDemo = staticCompositionLocalOf { false }

/** « Aperçu de démonstration »: [body] says what is not real on this screen. Shows only while [LocalDemo] is true. */
@Composable
fun DemoNote(body: String, modifier: Modifier = Modifier) {
    if (!LocalDemo.current) return
    TintedBanner(Sym.Info, S(R.string.demo_title), body, cs.tertiary, modifier)
}
