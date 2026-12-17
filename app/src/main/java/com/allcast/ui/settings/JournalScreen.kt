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
import com.allcast.cast.CrashLog
import com.allcast.ui.components.SmallTextButton
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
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
 * Réglages' top bar, rows and section look. The journal is in memory only (CastJournal); above it, the cause of the
 * last crash, kept on this phone until cleared (CrashLog), when Allcast crashed. Nothing is sent: only « Copier ».
 */
@Composable
fun JournalScreen(vm: MainViewModel) {
    val entries by vm.journal.collectAsStateWithLifecycle()
    val crash by vm.lastCrash.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val haptics = AllcastTheme.haptics
    val copied = S(R.string.settings_journal_copied)
    val cleared = S(R.string.settings_journal_crash_cleared)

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
                enabled = entries.isNotEmpty() || crash != null,
            )
            crash?.let { c ->
                CrashSection(c, onClear = {
                    vm.clearCrash()
                    haptics.confirm()
                    toaster.show(cleared)
                })
                SettingsSectionHeader(S(R.string.settings_journal_steps))
            }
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
 * « Dernier plantage »: when Allcast stopped and on what, the exception in `error`, then the stack trace in monospace
 * (its first lines, the whole of it on demand) with « Effacer ». Kept on this phone until cleared (CrashLog).
 */
@Composable
private fun CrashSection(c: CrashLog.Crash, onClear: () -> Unit) {
    var whole by rememberSaveable(c.at) { mutableStateOf(false) }
    val heading = listOfNotNull(c.exception, c.message).joinToString(": ")
    // The trace opens with the exception and its message, already shown in red above it: not twice in a row.
    val trace = remember(c.trace, heading) {
        if (c.trace.startsWith("$heading\n")) c.trace.removePrefix("$heading\n") else c.trace
    }
    val lines = remember(trace) { trace.lines() }
    SettingsSectionHeader(S(R.string.settings_journal_crash_header))
    SettingsGroup {
        SegmentedListItem(0, 2, inner = 6.dp) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(S(R.string.settings_journal_crash_title, CrashLog.stamp(c.at)), style = Txt.rowTitle, color = cs.onSurface)
                Text(
                    S(R.string.settings_journal_crash_meta, c.version, c.thread),
                    style = Txt.supporting,
                    color = cs.onSurfaceVariant,
                )
                Text(
                    heading,
                    style = Txt.mono,
                    color = cs.error,
                )
                Text(
                    S(R.string.settings_journal_crash_body),
                    Modifier.padding(top = 4.dp),
                    style = Txt.supporting,
                    color = cs.onSurfaceVariant,
                )
            }
        }
        SegmentedListItem(1, 2, inner = 6.dp) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (whole || lines.size <= CRASH_LINES) trace else lines.take(CRASH_LINES).joinToString("\n") + "\n…",
                    style = Txt.mono,
                    color = cs.onSurfaceVariant,
                )
                Row(Modifier.padding(top = 4.dp)) {
                    if (lines.size > CRASH_LINES) {
                        SmallTextButton(
                            S(if (whole) R.string.settings_journal_crash_less else R.string.settings_journal_crash_more),
                            onClick = { whole = !whole },
                            icon = if (whole) Sym.ExpandLess else Sym.ExpandMore,
                        )
                    }
                    SmallTextButton(S(R.string.settings_journal_crash_clear), onClick = onClear, icon = Sym.Delete)
                }
            }
        }
    }
}

/** Lines of the trace shown before « Trace complète ». */
private const val CRASH_LINES = 8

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
