package com.allcast.ui.update

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.BuildConfig
import com.allcast.R
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.LevelTrack
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.update.AppUpdater
import com.allcast.update.UpdateState
import com.allcast.util.S
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Asks whether to install a newer version, with what changes in it. The download runs in [scope], which outlives the
 * activity being recreated (the phone switching to dark mode, another font size).
 */
@Composable
fun UpdateDialog(updater: AppUpdater, scope: CoroutineScope) {
    val state by updater.state.collectAsStateWithLifecycle()
    val s = state as? UpdateState.Available ?: return
    AlertDialog(
        onDismissRequest = { updater.postpone() },
        icon = { Symbol(Sym.Update, size = 28.dp, tint = cs.primary, description = null) },
        title = { Text(S(R.string.update_version_available, s.info.version)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val size = if (s.info.sizeBytes > 0) S(R.string.update_size, s.info.sizeBytes / 1e6) else ""
                Text(S(R.string.update_you_have, BuildConfig.VERSION_NAME) + size, style = Txt.body, color = cs.onSurfaceVariant)
                Text(S(R.string.update_whats_new), style = Txt.sectionHeader)
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(RoundedCornerShape(16.dp)).background(cs.surfaceContainerHigh)
                        .verticalScroll(rememberScrollState()).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (changelogSections(s.info.notes).isEmpty()) Text(S(R.string.update_no_notes), style = Txt.supporting, color = cs.onSurfaceVariant)
                    else ChangelogList(s.info.notes, 13)
                }
            }
        },
        confirmButton = { TextButton({ scope.launch { updater.downloadAndInstall(s.info) } }) { Text(S(R.string.update_install)) } },
        dismissButton = { TextButton({ updater.postpone() }) { Text(S(R.string.update_later)) } },
    )
}

/** One point of the notes; [sub] for a point nested under the one before. */
internal data class ChangelogItem(val text: String, val sub: Boolean = false)

/** A part of the notes under its heading ("✨ New", "🐛 Bug fixes"…), or without one. */
internal data class ChangelogSection(val title: String?, val items: List<ChangelogItem>)

/** The release notes cut at their Markdown headings, each part as its bullets (nested ones marked) or paragraphs. */
internal fun changelogSections(notes: String): List<ChangelogSection> {
    val out = ArrayList<ChangelogSection>()
    var title: String? = null
    var items = ArrayList<ChangelogItem>()
    fun close() { if (items.isNotEmpty() || title != null) out += ChangelogSection(title, items); items = ArrayList() }
    val raw = notes.replace("\r", "").lines()
    val anyBullet = raw.any { it.trim().let { t -> t.startsWith("- ") || t.startsWith("* ") || t.startsWith("• ") } }
    for (line in raw) {
        val t = line.trim()
        if (t.isEmpty()) continue
        if (t.startsWith("#")) { close(); title = t.trimStart('#').trim().ifEmpty { null }; continue }
        val bullet = t.startsWith("- ") || t.startsWith("* ") || t.startsWith("• ")
        val text = (if (bullet) t.substring(2) else t).replace("**", "").replace("`", "").trim()
        if (text.isEmpty()) continue
        val indent = line.length - line.trimStart().length
        if (!bullet && anyBullet && items.isNotEmpty()) items[items.size - 1] = items.last().copy(text = items.last().text + " " + text)
        else items += ChangelogItem(text, bullet && indent >= 2)
    }
    close()
    return out.filter { it.items.isNotEmpty() }
}

/** The notes as a list under their section headings. */
@Composable
internal fun ChangelogList(notes: String, size: Int = 14) {
    val sections = changelogSections(notes)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        sections.forEachIndexed { i, sec ->
            sec.title?.let { Text(it, Modifier.padding(top = if (i == 0) 0.dp else 6.dp), style = com.allcast.ui.theme.rf(size + 1, size + 7, 700), color = cs.primary) }
            sec.items.forEach { item ->
                Row(Modifier.padding(start = if (item.sub) 18.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (item.sub) "◦" else "•", style = com.allcast.ui.theme.rf(size, size + 6, 700), color = cs.primary)
                    Text(item.text, Modifier.weight(1f), style = com.allcast.ui.theme.rf(size, size + 6))
                }
            }
        }
    }
}

/**
 * Progress of an app update (All Radio Tools' banner): download (with « Annuler »), permission to install then Android's
 * confirmation (each with « Plus tard »), result. Hidden when nothing is going on; every state the user may be left
 * waiting in can be closed, so it never covers the page for good. Downloads and installs run in [scope] ([UpdateDialog]).
 */
@Composable
fun UpdateBanner(updater: AppUpdater, scope: CoroutineScope, modifier: Modifier = Modifier) {
    val state by updater.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Back from the "install unknown apps" screen: try again.
    DisposableEffect(lifecycle, state) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && state is UpdateState.NeedsPermission && updater.canInstall()) scope.launch { updater.install() }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    // A failed check (no update known: info null) is said by « À propos » alone, which asked for it; a failed
    // download or install is the banner's.
    val visible = when (val s = state) {
        is UpdateState.Downloading, is UpdateState.NeedsPermission, is UpdateState.Installing -> true
        is UpdateState.Failed -> s.info != null
        else -> false
    }
    AnimatedVisibility(visible, modifier, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Column(
            Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = 12.dp, vertical = 8.dp).fillMaxWidth()
                .clip(RoundedCornerShape(24.dp)).background(cs.inverseSurface).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val fg = cs.inverseOnSurface
            when (val s = state) {
                is UpdateState.Downloading -> {
                    Line(Sym.Download, S(R.string.update_updating_to, s.info.version), S(R.string.update_downloading, (s.progress * 100).toInt())) {
                        IconCircleButton(Sym.Close, { updater.cancelDownload() }, size = 36.dp, tint = fg, label = S(R.string.update_cancel_download))
                    }
                    LevelTrack(s.progress, cs.inversePrimary, track = fg.copy(alpha = 0.25f))
                }
                is UpdateState.NeedsPermission -> {
                    Line(Sym.Shield, S(R.string.update_allow_install), S(R.string.update_allow_install_body, s.info.version))
                    // « Ouvrir le réglage » takes two lines on a narrow phone or with a larger text: both keep one height.
                    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton(S(R.string.update_open_setting), { updater.openInstallPermissionSettings() }, Modifier.weight(1f).fillMaxHeight(), bg = cs.inversePrimary, fg = cs.onSurface, size = PillSize.Medium, maxLines = 2)
                        OutlinedPillButton(S(R.string.update_later), { updater.dismiss() }, Modifier.weight(1f).fillMaxHeight(), fg = fg, stroke = fg, size = PillSize.Medium, maxLines = 2)
                    }
                }
                is UpdateState.Installing -> {
                    Line(Sym.Update, S(R.string.update_installing, s.info.version), S(R.string.update_confirm_in_android))
                    // Android's window may never have opened (Allcast was in the background), or be behind another app.
                    if (s.confirm != null) Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillButton(S(R.string.update_open_window), { updater.openConfirmation() }, Modifier.weight(1f).fillMaxHeight(), bg = cs.inversePrimary, fg = cs.onSurface, size = PillSize.Medium, maxLines = 2)
                        OutlinedPillButton(S(R.string.update_later), { updater.dismiss() }, Modifier.weight(1f).fillMaxHeight(), fg = fg, stroke = fg, size = PillSize.Medium, maxLines = 2)
                    }
                }
                is UpdateState.Failed -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Symbol(Sym.Error, size = 24.dp, tint = fg, description = null)
                        Text(s.message, Modifier.weight(1f), style = Txt.supporting, color = fg)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (s.info != null) PillButton(S(R.string.update_retry), { scope.launch { updater.downloadAndInstall(s.info) } }, Modifier.weight(1f), bg = cs.inversePrimary, fg = cs.onSurface, size = PillSize.Medium)
                        OutlinedPillButton(S(R.string.a11y_close), { updater.dismiss() }, Modifier.weight(1f), fg = fg, stroke = fg, size = PillSize.Medium)
                    }
                }
                else -> Unit
            }
        }
    }
}

/** The banner's icon, title and body, then an optional [trailing] action (the download's « Annuler »). */
@Composable
private fun Line(icon: String, title: String, body: String, trailing: (@Composable () -> Unit)? = null) {
    val fg = cs.inverseOnSurface
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Symbol(icon, size = 24.dp, tint = fg, description = null)
        Column(Modifier.weight(1f)) {
            Text(title, style = Txt.buttonMedium, color = fg)
            Text(body, style = Txt.caption, color = fg)
        }
        trailing?.invoke()
    }
}
