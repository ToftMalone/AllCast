package com.allcast.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.BuildConfig
import com.allcast.R
import com.allcast.ui.components.AllcastTextField
import com.allcast.ui.components.Badge
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.ui.update.ChangelogList
import com.allcast.ui.update.changelogSections
import com.allcast.update.AppUpdater
import com.allcast.update.ReleaseNote
import com.allcast.update.UpdateState
import com.allcast.update.isNewerVersion
import com.allcast.util.S
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.CancellationException

/** Renames a device of « Mes appareils » (not designed in the mockup: an M3 dialog with the app's text field). */
@Composable
internal fun RenameDialog(name: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf(name) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val haptics = AllcastTheme.haptics
    val valid = text.isNotBlank()
    val confirm = { if (valid) { haptics.confirm(); onConfirm(text.trim()) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Symbol(Sym.Edit, size = 24.dp, tint = cs.primary, description = null) },
        title = { Text(S(R.string.settings_rename_title)) },
        text = {
            AllcastTextField(
                text, { text = it },
                label = S(R.string.settings_rename_label),
                onDone = confirm,
                focusRequester = focus,
            )
        },
        confirmButton = { TextButton(confirm, enabled = valid) { Text(S(R.string.settings_rename_confirm)) } },
        dismissButton = { TextButton(onDismiss) { Text(S(R.string.a11y_cancel)) } },
    )
}

/** « Aide »: what the settings change, and a way to see the introduction again. */
@Composable
internal fun HelpDialog(onReplayIntro: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Symbol(Sym.Help, size = 24.dp, tint = cs.primary, description = null) },
        title = { Text(S(R.string.settings_help_title)) },
        text = { Text(S(R.string.settings_help_body), style = Txt.body, color = cs.onSurfaceVariant) },
        confirmButton = { TextButton(onDismiss) { Text(S(R.string.settings_ok)) } },
        dismissButton = { TextButton(onReplayIntro) { Text(S(R.string.settings_help_replay)) } },
    )
}

private sealed interface Notes {
    data object Loading : Notes
    data class Loaded(val releases: List<ReleaseNote>) : Notes
    data class Failed(val message: String) : Notes
}

/** « Journal des nouveautés »: the notes of every published version, read from the GitHub releases. */
@Composable
internal fun ChangelogDialog(updater: AppUpdater, onDismiss: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var notes by remember { mutableStateOf<Notes>(Notes.Loading) }
    LaunchedEffect(attempt) {
        notes = Notes.Loading
        notes = try {
            Notes.Loaded(updater.releases())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Notes.Failed(e.message ?: S(R.string.update_network_unavailable))
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Symbol(Sym.ReleaseAlert, size = 24.dp, tint = cs.primary, description = null) },
        title = { Text(S(R.string.settings_changelog)) },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                when (val n = notes) {
                    Notes.Loading -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularSpinner(20.dp, cs.primary)
                        Text(S(R.string.settings_changelog_loading), style = Txt.body, color = cs.onSurfaceVariant)
                    }
                    is Notes.Failed -> Text(S(R.string.settings_changelog_failed, n.message), style = Txt.body, color = cs.onSurfaceVariant)
                    is Notes.Loaded -> {
                        if (n.releases.isEmpty()) Text(S(R.string.settings_changelog_empty), style = Txt.body, color = cs.onSurfaceVariant)
                        n.releases.forEach { ReleaseBlock(it) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(S(R.string.settings_ok)) } },
        dismissButton = if (notes is Notes.Failed) {
            { TextButton({ attempt++ }) { Text(S(R.string.settings_retry)) } }
        } else null,
    )
}

@Composable
private fun ReleaseBlock(r: ReleaseNote) {
    val installed = !isNewerVersion(r.tag, BuildConfig.VERSION_NAME) && !isNewerVersion(BuildConfig.VERSION_NAME, r.tag)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(S(R.string.settings_changelog_version, r.tag.removePrefix("v").removePrefix("V")), style = Txt.listTitle, color = cs.onSurface)
                releaseDate(r.publishedAt)?.let { Text(it, style = Txt.caption, color = cs.onSurfaceVariant) }
            }
            if (installed) Badge(S(R.string.settings_changelog_installed), cs.primaryContainer, cs.onPrimaryContainer)
        }
        if (changelogSections(r.notes).isEmpty()) Text(S(R.string.update_no_notes), style = Txt.supporting, color = cs.onSurfaceVariant)
        else ChangelogList(r.notes, 13)
    }
}

/** "1 décembre 2026" from GitHub's ISO instant, or null when it does not parse. */
private fun releaseDate(iso: String): String? = runCatching {
    val day = Instant.parse(iso).atZone(ZoneId.systemDefault()).toLocalDate()
    DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(Locale.getDefault()).format(day)
}.getOrNull()

/** « À propos »: what Allcast is, its version and licence, and a manual check for updates. */
@Composable
internal fun AboutDialog(updater: AppUpdater, onCheck: () -> Unit, onDismiss: () -> Unit) {
    val state by updater.state.collectAsStateWithLifecycle()
    var asked by rememberSaveable { mutableStateOf(false) }
    // A newer version found: the app's update dialog takes over.
    LaunchedEffect(state, asked) { if (asked && state is UpdateState.Available) onDismiss() }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Symbol(Sym.Info, size = 24.dp, tint = cs.primary, description = null) },
        title = { Text(S(R.string.settings_version, BuildConfig.VERSION_NAME)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(S(R.string.settings_about_body), style = Txt.body, color = cs.onSurfaceVariant)
                Text(S(R.string.settings_about_privacy), style = Txt.body, color = cs.onSurfaceVariant)
                Text(S(R.string.settings_about_license), style = Txt.body, color = cs.onSurfaceVariant)
                if (asked) {
                    when (val s = state) {
                        UpdateState.Checking -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularSpinner(20.dp, cs.primary)
                            Text(S(R.string.settings_about_checking), style = Txt.sectionHeader, color = cs.onSurface)
                        }
                        is UpdateState.UpToDate -> Text(S(R.string.settings_about_up_to_date), style = Txt.sectionHeader, color = cs.primary)
                        is UpdateState.Available -> Text(S(R.string.settings_about_available, s.info.version), style = Txt.sectionHeader, color = cs.primary)
                        is UpdateState.Failed -> Text(s.message, style = Txt.supporting, color = cs.error)
                        else -> Unit
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(S(R.string.settings_ok)) } },
        dismissButton = {
            TextButton(
                {
                    asked = true
                    onCheck()
                },
                enabled = state !is UpdateState.Checking,
            ) { Text(S(R.string.settings_about_check)) }
        },
    )
}
