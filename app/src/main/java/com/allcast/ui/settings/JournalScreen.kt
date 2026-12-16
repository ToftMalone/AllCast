package com.allcast.ui.settings

import com.allcast.ui.components.rise
import androidx.compose.runtime.key
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.cast.CastJournal
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.EmptyState
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.SegmentedListItem
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S
import com.allcast.ui.components.DeviceTopBar

/**
 * Réglages › Journal technique (docs/cast-core.md §7): the casting core's last steps, newest first, each with the
 * protocol's error and its detail, and « Copier » to paste them to the developer. Not in the mockups: it reuses
 * Réglages' top bar, rows and section look. The journal is in memory only (CastJournal).
 */
@Composable
fun JournalScreen(vm: MainViewModel) {
    val entries by vm.journal.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val haptics = AllcastTheme.haptics
    val copied = S(R.string.settings_journal_copied)

    Column(Modifier.fillMaxSize()) {
        // Read through derivedStateOf: the page recomposes when it starts or stops being scrolled, not on every frame.
        val scrolled by remember { derivedStateOf { scroll.value > 0 } }
        val barColor by animateColorAsState(
            if (scrolled) cs.surfaceContainer else cs.surface,
            tween(250, easing = Motion.Emphasized), label = "journalBar",
        )
        Column(Modifier.background(barColor)) {
            StatusBarSpace()
            DeviceTopBar(
                title = S(R.string.settings_journal),
                subtitle = P(R.plurals.settings_journal_count, entries.size, entries.size),
                onBack = { vm.back() },
                trailingIcon = null,
            )
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 40.dp),
        ) {
            Text(
                S(R.string.settings_journal_intro),
                Modifier.padding(horizontal = 4.dp),
                style = Txt.body,
                color = cs.onSurfaceVariant,
            )
            PillButton(
                S(R.string.settings_journal_copy),
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(journalClip(S(R.string.settings_journal), vm.journalText()))
                        haptics.confirm()
                        toaster.show(copied)
                    }
                },
                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                icon = Sym.ContentCopy,
                size = PillSize.Medium,
                enabled = entries.isNotEmpty(),
            )
            if (entries.isEmpty()) {
                EmptyState(
                    Sym.BugReport,
                    S(R.string.settings_journal_empty_title),
                    S(R.string.settings_journal_empty_body),
                    Modifier.padding(top = 48.dp),
                    iconFilled = true,
                )
            } else {
                SettingsGroup {
                    entries.forEachIndexed { i, e -> key(e) { JournalRow(i, entries.size, e, Modifier.rise(i)) } }
                }
            }
        }
    }
}

/**
 * One line of the journal: time and device, then protocol · step · outcome, then the error and its detail in
 * monospace (in `error` when the step failed). Technical words, untranslated: they are for the developer.
 */
@Composable
private fun JournalRow(index: Int, count: Int, e: CastJournal.Entry, modifier: Modifier = Modifier) {
    SegmentedListItem(index, count, modifier, inner = 6.dp) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("${CastJournal.time(e.at)}  ${e.device}", style = Txt.rowTitle, color = cs.onSurface)
            Text(
                listOfNotNull(e.protocol?.name, e.step.name, e.outcome.name).joinToString(" · "),
                style = Txt.supporting,
                color = cs.onSurfaceVariant,
            )
            val tech = listOfNotNull(e.error, e.detail).joinToString(": ")
            if (tech.isNotEmpty()) {
                Text(
                    tech,
                    style = Txt.mono,
                    color = if (e.outcome == CastJournal.Outcome.Failed) cs.error else cs.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * The journal as a clip marked sensitive (TV names, local addresses): Android 13+ then hides it from the clipboard's
 * preview (which a whole-screen cast would show on the TV) and keyboards keep it out of their clipboard history.
 */
internal fun journalClip(label: String, text: String): ClipData = ClipData.newPlainText(label, text).apply {
    // ClipDescription.EXTRA_IS_SENSITIVE (API 33), spelled out for the older Androids that ignore it harmlessly.
    description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
}
