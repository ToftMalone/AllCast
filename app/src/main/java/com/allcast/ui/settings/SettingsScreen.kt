package com.allcast.ui.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.allcast.BuildConfig
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.capture.VideoEncoder
import com.allcast.capture.focus.UsageAccess
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.data.ThemeMode
import com.allcast.ui.components.AllcastSwitch
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.components.Segment
import com.allcast.ui.components.SegmentedControl
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.groupShape
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S
import com.allcast.data.InstalledApps
import kotlinx.coroutines.launch

/** Dialogs opened from Réglages. */
private enum class SettingsDialog { Changelog, About }

/**
 * Réglages (design/spec/04 §4): one long page under a pinned top bar, in three sections (Apparence, Diffusion,
 * Application, with « Journal technique » added after « À propos ») and a footer. The mockup's « Protocoles » (a
 * priority order) and « Mes appareils » (saved devices, favourites) are not there: Allcast picks the protocol by a
 * fixed ranking (model/Device.kt) and keeps no list of devices.
 */
@Composable
fun SettingsScreen(vm: MainViewModel) {
    val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
    val scroll = rememberScrollState()
    var dialog by rememberSaveable { mutableStateOf<SettingsDialog?>(null) }
    val version = S(R.string.settings_version, BuildConfig.VERSION_NAME)

    Column(Modifier.fillMaxSize()) {
        // Pinned top bar, on `surfaceContainer` once the page scrolls under it (M3 small top app bar).
        // Read through derivedStateOf: the page recomposes when it starts or stops being scrolled, not on every frame.
        val scrolled by remember { derivedStateOf { scroll.value > 0 } }
        val barColor by animateColorAsState(
            if (scrolled) cs.surfaceContainer else cs.surface,
            tween(250, easing = Motion.Emphasized), label = "settingsBar",
        )
        Column(Modifier.background(barColor)) {
            StatusBarSpace()
            DeviceTopBar(
                title = S(R.string.settings_title),
                subtitle = version,
                onBack = { vm.back() },
                trailingIcon = Sym.Help,
                onTrailing = { vm.openHelp() },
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
            // Apparence.
            SettingsSectionHeader(S(R.string.settings_section_appearance))
            SettingsGroup {
                SettingsRow(
                    0, 2, Sym.Contrast, S(R.string.settings_theme), S(R.string.settings_theme_sub),
                    bottom = {
                        SegmentedControl(
                            options = listOf(
                                Segment(ThemeMode.System, S(R.string.settings_theme_system), Sym.BrightnessAuto),
                                Segment(ThemeMode.Light, S(R.string.settings_theme_light), Sym.LightMode),
                                Segment(ThemeMode.Dark, S(R.string.settings_theme_dark), Sym.DarkMode),
                            ),
                            selected = settings.theme,
                            onSelect = { v -> vm.updateSettings { setTheme(v) } },
                            modifier = Modifier.fillMaxWidth(),
                            label = S(R.string.settings_theme),
                        )
                    },
                )
                SwitchRow(1, 2, Sym.Palette, S(R.string.settings_dynamic), S(R.string.settings_dynamic_sub), settings.dynamicColor) { v ->
                    vm.updateSettings { setDynamicColor(v) }
                }
            }

            // Diffusion.
            SettingsSectionHeader(S(R.string.settings_section_cast))
            SettingsGroup {
                // 4K only where this phone can make it (its encoder, its screen's lines); else a stored 4K reads 1080p.
                val context = LocalContext.current
                val can4k = remember { VideoEncoder.canMake4k(context) }
                // « Auto » and « Haute qualité » send a photo in 4K past the 1080p of the setting.
                val photos4k = remember { VideoEncoder.makes4kPhotos } && (settings.quality == Quality.Auto || settings.quality == Quality.High)
                SettingsRow(
                    0, 6, Sym.HighQuality, S(R.string.settings_quality),
                    S(
                        when (settings.quality) {
                            Quality.Auto -> R.string.settings_quality_sub
                            Quality.Smooth -> R.string.settings_quality_sub_smooth
                            Quality.High -> R.string.settings_quality_sub_high
                            Quality.Max -> if (can4k) R.string.settings_quality_sub_max else R.string.settings_quality_sub_max_hd
                        },
                    ),
                    bottom = {
                        SegmentedControl(
                            options = listOf(
                                Segment(Quality.Auto, S(R.string.settings_quality_auto)),
                                Segment(Quality.Smooth, S(R.string.settings_quality_smooth)),
                                Segment(Quality.High, S(R.string.settings_quality_high)),
                                Segment(Quality.Max, S(R.string.settings_quality_max)),
                            ),
                            selected = settings.quality,
                            // Saved and given to a running cast, as on the session page.
                            onSelect = { v -> vm.setQuality(v) },
                            modifier = Modifier.fillMaxWidth(),
                            equalWidths = false,
                            label = S(R.string.settings_quality),
                        )
                    },
                )
                SettingsRow(
                    1, 6, Sym.AspectRatio, S(R.string.settings_resolution),
                    S(
                        when {
                            // « Max » sends the most the phone and the TV allow, whatever this says.
                            settings.quality == Quality.Max -> R.string.settings_resolution_sub_max
                            can4k -> if (photos4k) R.string.settings_resolution_sub_4k_photos else R.string.settings_resolution_sub_4k
                            else -> if (photos4k) R.string.settings_resolution_sub_photos else R.string.settings_resolution_sub
                        },
                    ),
                    bottom = {
                        SegmentedControl(
                            options = listOfNotNull(
                                Segment(MaxResolution.P720, S(R.string.settings_resolution_720)),
                                Segment(MaxResolution.P1080, S(R.string.settings_resolution_1080)),
                                if (can4k) Segment(MaxResolution.P2160, S(R.string.settings_resolution_4k)) else null,
                            ),
                            selected = if (!can4k && settings.maxResolution == MaxResolution.P2160) MaxResolution.P1080 else settings.maxResolution,
                            onSelect = { v -> vm.updateSettings { setMaxResolution(v) } },
                            modifier = Modifier.fillMaxWidth(),
                            label = S(R.string.settings_resolution),
                        )
                    },
                )
                SwitchRow(2, 6, Sym.VolumeUp, S(R.string.settings_sound), S(R.string.settings_sound_sub), settings.soundOnTv) { v ->
                    vm.setSoundSetting(v)
                }
                GalleryRow(3, 6, settings.galleryFullscreen) { v -> vm.updateSettings { setGalleryFullscreen(v) } }
                PrivateAppsRow(4, 6, settings.privateApps) { vm.open(Page.PrivateApps) }
                SwitchRow(5, 6, Sym.ScreenLock, S(R.string.settings_awake), S(R.string.settings_awake_sub), settings.keepScreenOn) { v ->
                    vm.updateSettings { setKeepScreenOn(v) }
                }
            }

            // Application.
            SettingsSectionHeader(S(R.string.settings_section_app))
            SettingsGroup {
                SwitchRow(0, 4, Sym.Vibration, S(R.string.settings_haptics), S(R.string.settings_haptics_sub), settings.haptics) { v ->
                    vm.updateSettings { setHaptics(v) }
                }
                LinkRow(1, 4, Sym.NewReleases, S(R.string.settings_changelog)) { dialog = SettingsDialog.Changelog }
                LinkRow(2, 4, Sym.Info, S(R.string.settings_about)) { dialog = SettingsDialog.About }
                // Not in the mockup: the casting core's steps, for the owner of a device that does not cast.
                LinkRow(3, 4, Sym.BugReport, S(R.string.settings_journal), S(R.string.settings_journal_sub)) { vm.open(Page.Journal) }
            }

            Text(
                S(R.string.settings_footer, BuildConfig.VERSION_NAME),
                Modifier.fillMaxWidth().padding(start = 24.dp, top = 20.dp, end = 24.dp),
                style = Txt.footnote,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }

    when (dialog) {
        SettingsDialog.Changelog -> ChangelogDialog(vm.updater, onDismiss = { dialog = null })
        SettingsDialog.About -> AboutDialog(
            vm.updater,
            // In the view model's scope, so closing the dialog does not cut the check short.
            onCheck = { vm.viewModelScope.launch { vm.updater.check() } },
            // Its failed check goes with it: nothing else shows it.
            onDismiss = { vm.updater.forgetFailedCheck(); dialog = null },
        )
        null -> Unit
    }
}

/** Section header of Réglages: RF 14/20 600 `primary`, padding 16 4 4 (40 dp tall), a heading for TalkBack (SectionHeader). */
@Composable
internal fun SettingsSectionHeader(text: String) =
    SectionHeader(
        text,
        padding = PaddingValues(start = 4.dp, top = 16.dp, end = 4.dp, bottom = 4.dp),
    )

/** A group of rows separated by 2 dp of surface (the segmented list look). */
@Composable
internal fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)

/** Shape of row [index] of [count] in a settings group: 24 at the group's ends, 6 between rows. */
internal fun settingsShape(index: Int, count: Int): Shape = groupShape(index, count, 24.dp, 6.dp)

/**
 * Standard settings row (spec 04 §4.3): `surfaceContainerLow`, padding 12 16. Header line min-h 44, gap 16: 24 dp
 * icon in `onSurfaceVariant`, title RF 16/22 500 over an optional RF 13/18 subtitle, then [trailing]. [bottom] (a
 * segmented control) sits under it, indented 40 dp to the text column. [interaction] makes the whole row a target.
 */
@Composable
internal fun SettingsRow(
    index: Int,
    count: Int,
    icon: String,
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    iconFilled: Boolean = false,
    interaction: Modifier = Modifier,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    bottom: (@Composable () -> Unit)? = null,
    /** Drawn instead of [icon] (an app's own icon, 40 dp). */
    leading: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(settingsShape(index, count))
            .background(cs.surfaceContainerLow)
            .then(interaction)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (leading != null) leading()
            else Symbol(icon, size = 24.dp, filled = iconFilled, tint = cs.onSurfaceVariant, description = null)
            Column(Modifier.weight(1f)) {
                Text(title, style = Txt.settingsTitle, color = cs.onSurface)
                if (subtitle != null) Text(subtitle, style = Txt.supporting, color = cs.onSurfaceVariant)
            }
            trailing?.invoke(this)
        }
        if (bottom != null) Box(Modifier.padding(start = 40.dp, top = 12.dp)) { bottom() }
    }
}

/** Settings row with a trailing switch; the whole row toggles it. */
@Composable
internal fun SwitchRow(
    index: Int,
    count: Int,
    icon: String,
    title: String,
    subtitle: String?,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    // No haptic on a switch row, as in All Radio Tools' settings.
    SettingsRow(
        index, count, icon, title, subtitle,
        interaction = Modifier.toggleable(checked, role = Role.Switch) { v -> onChange(v) },
        trailing = { AllcastSwitch(checked, onCheckedChange = null) },
    )
}

/**
 * « Photos en plein écran sur la TV » (not in the mockup): a switch row. On without usage access (granted in Android's
 * settings, never by a dialog), its subtitle says why it is needed and a text button opens those settings; turning it
 * on without the access opens them at once. The access is read again each time the page comes back.
 */
@Composable
private fun GalleryRow(index: Int, count: Int, checked: Boolean, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(UsageAccess.granted(context)) }
    LifecycleResumeEffect(Unit) {
        granted = UsageAccess.granted(context)
        onPauseOrDispose { }
    }
    val missing = checked && !granted
    SettingsRow(
        index, count, Sym.PhotoLibrary, S(R.string.settings_gallery),
        S(if (missing) R.string.settings_gallery_access_sub else R.string.settings_gallery_sub),
        interaction = Modifier.toggleable(checked, role = Role.Switch) { v ->
            onChange(v)
            if (v && !granted) UsageAccess.openSettings(context)
        },
        trailing = { AllcastSwitch(checked, onCheckedChange = null) },
        bottom = if (!missing) null else {
            {
                // The button's own 12 dp padding sits left of the text column.
                SmallTextButton(
                    S(R.string.settings_gallery_access),
                    onClick = { UsageAccess.openSettings(context) },
                    modifier = Modifier.offset(x = (-12).dp),
                    icon = Sym.OpenInNew,
                )
            }
        },
    )
}

/**
 * « Private apps » (not in the mockup): opens their page. Its subtitle says how many are hidden (of those still
 * installed), none, or that usage access is needed (read again each time the page comes back).
 */
@Composable
private fun PrivateAppsRow(index: Int, count: Int, chosen: Set<String>, onClick: () -> Unit) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(UsageAccess.granted(context)) }
    LifecycleResumeEffect(Unit) {
        granted = UsageAccess.granted(context)
        onPauseOrDispose { }
    }
    val n = remember(chosen) { InstalledApps.installedCount(context, chosen) }
    val sub = when {
        n == 0 -> S(R.string.settings_private_sub_none)
        !granted -> S(R.string.settings_private_sub_access)
        else -> P(R.plurals.settings_private_sub_count, n, n)
    }
    LinkRow(index, count, Sym.VisibilityOff, S(R.string.settings_private), sub, onClick)
}

/** Settings row that opens something: the whole row is the target, with a trailing `chevron_right` 22. */
@Composable
internal fun LinkRow(
    index: Int,
    count: Int,
    icon: String,
    title: String,
    subtitle: String? = null,
    onClick: () -> Unit,
) {
    SettingsRow(
        index, count, icon, title, subtitle,
        interaction = Modifier.clickable(role = Role.Button, onClick = onClick),
        trailing = { Symbol(Sym.ChevronRight, size = 22.dp, tint = cs.onSurfaceVariant, description = null) },
    )
}
