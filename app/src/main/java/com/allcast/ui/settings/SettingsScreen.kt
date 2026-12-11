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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.allcast.BuildConfig
import com.allcast.DiscoveryState
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.data.MaxResolution
import com.allcast.data.Quality
import com.allcast.data.ThemeMode
import com.allcast.ui.components.AllcastSwitch
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.components.Segment
import com.allcast.ui.components.SegmentedControl
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.groupShape
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import kotlinx.coroutines.launch

/** Dialogs opened from Réglages. */
private enum class SettingsDialog { Help, Changelog, About }

/**
 * Réglages (design/spec/04 §4): one long page under a pinned top bar, in five sections (Apparence, Diffusion,
 * Protocoles, Mes appareils, Application) and a footer. [showDemo] adds a « Démo » section to show the home screen's
 * empty and error states (debug builds).
 */
@Composable
fun SettingsScreen(vm: MainViewModel, showDemo: Boolean = vm.settingsDemoTools) {
    val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
    val devices by vm.devices.collectAsStateWithLifecycle()
    val haptics = AllcastTheme.haptics
    val scroll = rememberScrollState()
    var dialog by rememberSaveable { mutableStateOf<SettingsDialog?>(null) }
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    val version = S(R.string.settings_version, BuildConfig.VERSION_NAME)

    Column(Modifier.fillMaxSize()) {
        // Pinned top bar, on `surfaceContainer` once the page scrolls under it (M3 small top app bar).
        val barColor by animateColorAsState(
            if (scroll.value > 0) cs.surfaceContainer else cs.surface,
            tween(250, easing = Motion.Emphasized), label = "settingsBar",
        )
        Column(Modifier.background(barColor)) {
            StatusBarSpace()
            DeviceTopBar(
                title = S(R.string.settings_title),
                subtitle = version,
                onBack = { vm.back() },
                trailingIcon = Sym.Help,
                onTrailing = { dialog = SettingsDialog.Help },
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
                SettingsRow(
                    0, 4, Sym.HighQuality, S(R.string.settings_quality), S(R.string.settings_quality_sub),
                    bottom = {
                        SegmentedControl(
                            options = listOf(
                                Segment(Quality.Auto, S(R.string.settings_quality_auto)),
                                Segment(Quality.Smooth, S(R.string.settings_quality_smooth)),
                                Segment(Quality.High, S(R.string.settings_quality_high)),
                            ),
                            selected = settings.quality,
                            onSelect = { v -> vm.updateSettings { setQuality(v) } },
                            modifier = Modifier.fillMaxWidth(),
                            equalWidths = false,
                        )
                    },
                )
                SettingsRow(
                    1, 4, Sym.AspectRatio, S(R.string.settings_resolution), S(R.string.settings_resolution_sub),
                    bottom = {
                        SegmentedControl(
                            options = listOf(
                                Segment(MaxResolution.P720, S(R.string.settings_resolution_720)),
                                Segment(MaxResolution.P1080, S(R.string.settings_resolution_1080)),
                                Segment(MaxResolution.P2160, S(R.string.settings_resolution_4k)),
                            ),
                            selected = settings.maxResolution,
                            onSelect = { v -> vm.updateSettings { setMaxResolution(v) } },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                )
                SwitchRow(2, 4, Sym.VolumeUp, S(R.string.settings_sound), S(R.string.settings_sound_sub), settings.soundOnTv) { v ->
                    vm.updateSettings { setSoundOnTv(v) }
                }
                SwitchRow(3, 4, Sym.MobileLockPortrait, S(R.string.settings_awake), S(R.string.settings_awake_sub), settings.keepScreenOn) { v ->
                    vm.updateSettings { setKeepScreenOn(v) }
                }
            }

            // Protocoles.
            SettingsSectionHeader(S(R.string.settings_section_protocols))
            ProtocolPriorityGroup(settings.protocolOrder) { order -> vm.updateSettings { setProtocolOrder(order) } }

            // Mes appareils: the screens Allcast reaches itself (a Miracast-only one goes through the system's panel).
            SettingsSectionHeader(S(R.string.settings_section_devices))
            val saved = devices.filter { !it.miracastOnly }
            SettingsGroup {
                saved.forEachIndexed { i, d ->
                    SavedDeviceRow(
                        device = d,
                        protocol = vm.primaryProtocol(d),
                        index = i,
                        count = saved.size + 1,
                        onToggleFavorite = { haptics.tick(); vm.toggleFavorite(d.id) },
                        onRename = { renaming = d.id },
                    )
                }
                LinkRow(saved.size, saved.size + 1, Sym.Add, S(R.string.settings_add_ip)) { vm.open(Page.AddIp) }
            }

            // Application.
            SettingsSectionHeader(S(R.string.settings_section_app))
            SettingsGroup {
                SwitchRow(0, 3, Sym.MobileVibrate, S(R.string.settings_haptics), S(R.string.settings_haptics_sub), settings.haptics) { v ->
                    vm.updateSettings { setHaptics(v) }
                }
                LinkRow(1, 3, Sym.ReleaseAlert, S(R.string.settings_changelog)) { dialog = SettingsDialog.Changelog }
                LinkRow(2, 3, Sym.Info, S(R.string.settings_about)) { dialog = SettingsDialog.About }
            }

            if (showDemo) DemoSection(vm)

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
        SettingsDialog.Help -> HelpDialog(
            onReplayIntro = {
                dialog = null
                vm.home()
                vm.updateSettings { setOnboardingDone(false) }
            },
            onDismiss = { dialog = null },
        )
        SettingsDialog.Changelog -> ChangelogDialog(vm.updater, onDismiss = { dialog = null })
        SettingsDialog.About -> AboutDialog(
            vm.updater,
            // In the view model's scope, so closing the dialog does not cut the check short.
            onCheck = { vm.viewModelScope.launch { vm.updater.check(autoInstall = false, force = true) } },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
    renaming?.let(vm::device)?.let { d ->
        RenameDialog(
            name = d.name,
            onConfirm = { name -> vm.renameDevice(d.id, name); renaming = null },
            onDismiss = { renaming = null },
        )
    }
}

/**
 * « Démo » (debug builds, not in the mockup): puts the demo discovery in the home screen's empty or error state, or
 * back to the mockup's devices, then shows the home screen.
 */
@Composable
private fun DemoSection(vm: MainViewModel) {
    SettingsSectionHeader(S(R.string.settings_demo))
    SettingsGroup {
        LinkRow(0, 3, Sym.WifiFind, S(R.string.settings_demo_no_device), S(R.string.settings_demo_no_device_sub)) {
            vm.demoDiscovery(DiscoveryState(live = false), empty = true)
            vm.home()
        }
        LinkRow(1, 3, Sym.WifiOff, S(R.string.settings_demo_wifi_off), S(R.string.settings_demo_wifi_off_sub)) {
            vm.demoDiscovery(DiscoveryState(wifiOn = false, live = false), empty = false)
            vm.home()
        }
        LinkRow(2, 3, Sym.Refresh, S(R.string.settings_demo_normal), S(R.string.settings_demo_normal_sub)) {
            vm.demoDiscovery(DiscoveryState(), empty = false)
            vm.home()
        }
    }
}

/** Section header of Réglages: RF 14/20 600 `primary`, padding 16 4 4 (40 dp tall), a heading for TalkBack. */
@Composable
internal fun SettingsSectionHeader(text: String) =
    SectionHeader(
        text,
        Modifier.semantics { heading() },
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
            Symbol(icon, size = 24.dp, filled = iconFilled, tint = cs.onSurfaceVariant, description = null)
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
    val haptics = AllcastTheme.haptics
    SettingsRow(
        index, count, icon, title, subtitle,
        interaction = Modifier.toggleable(checked, role = Role.Switch) { v -> haptics.tick(); onChange(v) },
        trailing = { AllcastSwitch(checked, onCheckedChange = null) },
    )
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
