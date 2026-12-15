package com.allcast.ui.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.model.HelpTopic
import com.allcast.ui.help.HelpLink
import com.allcast.R
import com.allcast.capture.focus.UsageAccess
import com.allcast.data.AppEntry
import com.allcast.ui.components.AllcastSwitch
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.SearchBar
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S
import java.text.Collator
import java.util.Locale

/**
 * Réglages › Applis privées (not in the mockups; built like the Journal page): the phone's apps, each with a switch;
 * those switched on are hidden on the TV during a whole-screen cast (capture/ScreenCapture.kt). The chosen ones first,
 * then the suggested ones (messages, the dialer, galleries, social and photo apps), then the others; a search field
 * filters them by name. Without usage access a row says why it is needed and opens Android's settings. A switch
 * writes the list at once (a running cast takes it at once). Only the list of package names is kept, on this phone.
 */
@Composable
fun PrivateAppsScreen(vm: MainViewModel) {
    val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
    val apps by vm.installedApps.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.loadInstalledApps() }
    val context = LocalContext.current
    var granted by remember { mutableStateOf(UsageAccess.granted(context)) }
    LifecycleResumeEffect(Unit) {
        granted = UsageAccess.granted(context)
        onPauseOrDispose { }
    }
    var query by rememberSaveable { mutableStateOf("") }
    val chosen = settings.privateApps
    val list = rememberLazyListState()

    val all = apps
    val shownCount = all?.count { it.pkg in chosen } ?: chosen.size
    Column(Modifier.fillMaxSize()) {
        val scrolled by remember { derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 0 } }
        val barColor by animateColorAsState(
            if (scrolled) cs.surfaceContainer else cs.surface,
            tween(250, easing = Motion.Emphasized), label = "privateBar",
        )
        Column(Modifier.background(barColor)) {
            StatusBarSpace()
            DeviceTopBar(
                title = S(R.string.settings_private),
                subtitle = if (shownCount == 0) S(R.string.settings_private_sub_none)
                else P(R.plurals.settings_private_sub_count, shownCount, shownCount),
                onBack = { vm.back() },
                trailingIcon = null,
            )
        }
        val nav = WindowInsets.navigationBars.asPaddingValues()
        val dir = LocalLayoutDirection.current
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = list,
            contentPadding = PaddingValues(
                start = 16.dp + nav.calculateStartPadding(dir),
                top = 4.dp,
                end = 16.dp + nav.calculateEndPadding(dir),
                bottom = 40.dp + nav.calculateBottomPadding(),
            ),
        ) {
            item(key = "intro") {
                TintedBanner(
                    Sym.VisibilityOff, S(R.string.settings_private_intro_title), S(R.string.settings_private_intro_body), cs.primary,
                    // Help's topic: what reaches the TV anyway, and why a single app needs none of this.
                    action = {
                        HelpLink(
                            S(R.string.help_link_private_apps), HelpTopic.PrivateApps, vm::openHelp,
                            Modifier.offset(x = (-12).dp),
                        )
                    },
                )
            }
            // Without usage access nothing is hidden: an amber warning, with its own glyph (the intro above has
            // `visibility_off`).
            if (!granted) item(key = "access") {
                val warning = AllcastTheme.protocols.warning
                TintedBanner(
                    Sym.Error, S(R.string.settings_private_access_title), S(R.string.settings_private_access_body), warning,
                    Modifier.padding(top = 12.dp),
                    action = {
                        // The button's own 12 dp padding sits left of the text column.
                        SmallTextButton(
                            S(R.string.settings_gallery_access),
                            onClick = { UsageAccess.openSettings(context) },
                            modifier = Modifier.offset(x = (-12).dp),
                            color = warning,
                            icon = Sym.OpenInNew,
                        )
                    },
                )
            }
            item(key = "search") {
                SearchBar(
                    query,
                    { query = it },
                    onBack = null,
                    modifier = Modifier.padding(top = 16.dp),
                    placeholder = S(R.string.settings_private_search),
                )
            }
            if (all == null) {
                item(key = "loading") {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 32.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularSpinner(24.dp, cs.primary)
                        Text(S(R.string.settings_private_loading), style = Txt.supporting, color = cs.onSurfaceVariant)
                    }
                }
            } else {
                // Read-modify-write in the store: a second switch before the first one's write came back keeps both.
                val toggle = { pkg: String, on: Boolean -> vm.updateSettings { setPrivateApp(pkg, on) } }
                val matching = filter(all, query)
                val picked = matching.filter { it.pkg in chosen }
                val suggested = matching.filter { it.pkg !in chosen && it.suggested }
                val others = matching.filter { it.pkg !in chosen && !it.suggested }
                if (query.isNotEmpty() && matching.isEmpty()) {
                    item(key = "nomatch") {
                        Text(
                            S(R.string.settings_private_no_match, query),
                            Modifier.fillMaxWidth().padding(top = 24.dp, start = 4.dp, end = 4.dp),
                            style = Txt.supporting,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                } else {
                    item(key = "h-chosen") { SettingsSectionHeader(S(R.string.settings_private_section_chosen)) }
                    if (picked.isEmpty()) item(key = "none-yet") {
                        Text(
                            S(R.string.settings_private_none_yet),
                            Modifier.padding(4.dp),
                            style = Txt.supporting,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    appRows(picked, chosen, toggle)
                    if (suggested.isNotEmpty()) {
                        item(key = "h-suggested") { SettingsSectionHeader(S(R.string.settings_private_section_suggested)) }
                        appRows(suggested, chosen, toggle)
                    }
                    if (others.isNotEmpty()) {
                        item(key = "h-all") { SettingsSectionHeader(S(R.string.settings_private_section_all)) }
                        appRows(others, chosen, toggle)
                    }
                }
            }
            item(key = "single-app") {
                Text(
                    S(R.string.settings_private_single_app),
                    Modifier.fillMaxWidth().padding(start = 24.dp, top = 20.dp, end = 24.dp),
                    style = Txt.footnote,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** The apps whose name contains [query], accents and case left aside. */
private fun filter(apps: List<AppEntry>, query: String): List<AppEntry> {
    val q = query.trim()
    if (q.isEmpty()) return apps
    val collator = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.PRIMARY }
    return apps.filter { app -> containsLoosely(app.label, q, collator) }
}

private fun containsLoosely(text: String, part: String, collator: Collator): Boolean {
    if (part.length > text.length) return false
    for (i in 0..text.length - part.length) {
        if (collator.compare(text.substring(i, i + part.length), part) == 0) return true
    }
    return false
}

/** One row per app of a section: its icon, its name and a switch; the whole row toggles it (TalkBack: a switch). */
private fun LazyListScope.appRows(entries: List<AppEntry>, chosen: Set<String>, onToggle: (String, Boolean) -> Unit) {
    entries.forEachIndexed { i, e ->
        item(key = e.pkg) {
            val checked = e.pkg in chosen
            Column(Modifier.animateItem().padding(top = if (i == 0) 0.dp else 2.dp)) {
                SettingsRow(
                    i, entries.size, "", e.label,
                    interaction = Modifier.toggleable(checked, role = Role.Switch) { v -> onToggle(e.pkg, v) },
                    trailing = { AllcastSwitch(checked, onCheckedChange = null) },
                    leading = { Image(e.icon, contentDescription = null, Modifier.size(40.dp)) },
                )
            }
        }
    }
}
