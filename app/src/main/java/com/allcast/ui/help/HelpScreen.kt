package com.allcast.ui.help

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.model.HelpTopic
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.rise
import com.allcast.ui.settings.LinkRow
import com.allcast.ui.settings.SettingsGroup
import com.allcast.ui.settings.SettingsSectionHeader
import com.allcast.ui.settings.settingsShape
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import kotlin.math.roundToInt

/** What a topic's text button does. */
enum class HelpAction(@StringRes val label: Int) {
    /** Back to the home screen, searching again (the network check runs with every search). */
    CheckNetwork(R.string.help_action_check_network),

    /** Settings › Private apps. */
    PrivateApps(R.string.help_action_private_apps),
}

/** One topic: its icon, its title (a question or a subject) and its short paragraphs, then its actions. */
data class HelpEntry(
    val topic: HelpTopic,
    val icon: String,
    @StringRes val title: Int,
    val paragraphs: List<Int>,
    val actions: List<HelpAction> = emptyList(),
)

/** A section of the page: its header and its topics. */
data class HelpSection(@StringRes val title: Int, val entries: List<HelpEntry>)

/**
 * The topics of the Help page, in sections, as this phone reads them: [sdk] picks the lock screen's and the single
 * app's wording, [smartView] the tool Miracast goes through (Smart View on a Samsung, as on the Miracast page). Pure
 * data, so every topic can be checked to appear once with its texts.
 */
fun helpSections(sdk: Int, smartView: Boolean): List<HelpSection> = listOf(
    HelpSection(
        R.string.help_section_find,
        listOf(
            HelpEntry(
                HelpTopic.NoTv, Sym.WifiFind, R.string.help_no_tv_title,
                listOf(R.string.help_no_tv_1, R.string.help_no_tv_2, R.string.help_no_tv_3, R.string.help_no_tv_hotspot, R.string.help_no_tv_4, R.string.help_no_tv_5),
                listOf(HelpAction.CheckNetwork),
            ),
            HelpEntry(
                HelpTopic.Protocol, Sym.Cast, R.string.help_protocol_title,
                listOf(R.string.help_protocol_1, R.string.help_protocol_2, R.string.help_protocol_3),
            ),
            HelpEntry(
                HelpTopic.Miracast, Sym.ScreenShare, R.string.help_miracast_title,
                listOfNotNull(
                    R.string.help_miracast_1, R.string.help_miracast_2, R.string.help_miracast_brands,
                    if (smartView) R.string.help_miracast_3_smart_view else R.string.help_miracast_3_cast,
                    // Not on a Samsung: Smart View is there.
                    if (smartView) null else R.string.help_miracast_no_phone,
                ),
            ),
        ),
    ),
    HelpSection(
        R.string.help_section_casting,
        listOf(
            HelpEntry(
                HelpTopic.Media, Sym.PhotoLibrary, R.string.help_media_title,
                listOf(R.string.help_media_1, R.string.help_media_2, R.string.help_media_3, R.string.help_media_4, R.string.help_media_5),
            ),
            HelpEntry(HelpTopic.Black, Sym.HideImage, R.string.help_black_title, listOf(R.string.help_black_1, R.string.help_black_2)),
            HelpEntry(
                HelpTopic.NoSound, Sym.VolumeOff, R.string.help_no_sound_title,
                // help_no_sound_4 stays until AirPlay's live sound is heard on a second receiver brand (heard on the Philips,
                // README step 5).
                listOf(R.string.help_no_sound_1, R.string.help_no_sound_2, R.string.help_no_sound_3, R.string.help_no_sound_4),
            ),
            HelpEntry(
                HelpTopic.AirPlayCode, Sym.Airplay, R.string.help_airplay_code_title,
                listOf(R.string.help_airplay_code_1, R.string.help_airplay_code_2),
            ),
            HelpEntry(HelpTopic.Delay, Sym.Timer, R.string.help_delay_title, listOf(R.string.help_delay_1, R.string.help_delay_2)),
            HelpEntry(
                HelpTopic.Locked, Sym.ScreenLock, R.string.help_locked_title,
                // Android 15 (and 15 QPR1, same SDK level) may end the capture at the lock screen: « may ».
                listOf(R.string.help_locked_1, if (sdk >= 35) R.string.help_locked_2_new else R.string.help_locked_2_old),
            ),
            HelpEntry(HelpTopic.Paused, Sym.Pause, R.string.help_paused_title, listOf(R.string.help_paused_1, R.string.help_paused_2)),
            HelpEntry(
                HelpTopic.Lost, Sym.LinkOff, R.string.help_lost_title,
                listOf(R.string.help_lost_1, R.string.help_lost_wifi, R.string.help_lost_2),
            ),
            HelpEntry(
                HelpTopic.Slow, Sym.Speed, R.string.help_slow_title,
                listOf(R.string.help_slow_1, R.string.help_slow_2, R.string.help_slow_3),
            ),
        ),
    ),
    HelpSection(
        R.string.help_section_privacy,
        listOf(
            HelpEntry(
                HelpTopic.SingleApp, Sym.ScreenShare, R.string.help_single_app_title,
                // A single app's cast needs Android 14.
                listOfNotNull(
                    R.string.help_single_app_1, R.string.help_single_app_2,
                    if (sdk < 34) R.string.help_single_app_3_old else null,
                ),
            ),
            HelpEntry(
                HelpTopic.PrivateApps, Sym.VisibilityOff, R.string.help_private_apps_title,
                listOf(R.string.help_private_apps_1, R.string.help_private_apps_2, R.string.help_private_apps_3),
                listOf(HelpAction.PrivateApps),
            ),
            HelpEntry(HelpTopic.Keeps, Sym.VerifiedUser, R.string.help_keeps_title, listOf(R.string.help_keeps_1, R.string.help_keeps_2)),
        ),
    ),
)

/** Samsung phones mirror to Miracast screens with Smart View (as MiracastScreen decides). */
private fun smartViewPhone(): Boolean = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

/**
 * « Aide »: short topics in sections, each opening in place (several may be open), then « Replay the introduction »
 * and « Technical log ». Opened on [topic] (from where a problem shows), that topic is open and at the top. Nothing of
 * it is kept: which topics are open lives only as long as the page; no link leaves the phone.
 */
@Composable
fun HelpScreen(vm: MainViewModel, topic: HelpTopic? = null) {
    val scroll = rememberScrollState()
    val sections = remember { helpSections(Build.VERSION.SDK_INT, smartViewPhone()) }
    val open: MutableState<Set<HelpTopic>> = rememberSaveable(
        saver = listSaver(
            save = { s -> s.value.map { it.name } },
            restore = { names -> mutableStateOf(names.map { HelpTopic.valueOf(it) }.toSet()) },
        ),
    ) { mutableStateOf(setOfNotNull(topic)) }
    // Where each topic sits in the scrolled content, to bring the one asked for to the top.
    val tops = remember { mutableStateMapOf<HelpTopic, Float>() }
    val content = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val density = LocalDensity.current

    // Once: back on this page (from a page opened from it), it is where the user left it.
    var broughtUp by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(topic) {
        if (topic == null || broughtUp == topic.name) return@LaunchedEffect
        // Once laid out (positions are measured before rise()'s offset).
        withFrameNanos { }
        val y = tops[topic] ?: return@LaunchedEffect
        val target = (y - with(density) { 8.dp.toPx() }).roundToInt().coerceAtLeast(0)
        scroll.scrollTo(target)
        broughtUp = topic.name
    }

    Column(Modifier.fillMaxSize()) {
        // Pinned top bar, on `surfaceContainer` once the page scrolls under it (as Settings).
        val scrolled by remember { derivedStateOf { scroll.value > 0 } }
        val barColor by animateColorAsState(
            if (scrolled) cs.surfaceContainer else cs.surface,
            tween(250, easing = Motion.Emphasized), label = "helpBar",
        )
        Column(Modifier.background(barColor)) {
            StatusBarSpace()
            DeviceTopBar(
                title = S(R.string.help_title),
                subtitle = S(R.string.help_subtitle),
                onBack = { vm.back() },
                trailingIcon = null,
            )
        }
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .onGloballyPositioned { content[0] = it }
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 40.dp),
        ) {
            Text(
                S(R.string.help_intro),
                Modifier.padding(horizontal = 4.dp),
                style = Txt.body,
                color = cs.onSurfaceVariant,
            )
            var row = 0
            sections.forEach { section ->
                SettingsSectionHeader(S(section.title))
                SettingsGroup {
                    section.entries.forEachIndexed { i, entry ->
                        val expanded = entry.topic in open.value
                        HelpTopicRow(
                            i, section.entries.size,
                            entry,
                            expanded = expanded,
                            onToggle = { open.value = if (expanded) open.value - entry.topic else open.value + entry.topic },
                            onAction = { action ->
                                when (action) {
                                    HelpAction.CheckNetwork -> { vm.home(); vm.refreshDiscovery() }
                                    HelpAction.PrivateApps -> vm.open(Page.PrivateApps)
                                }
                            },
                            modifier = Modifier
                                .onGloballyPositioned { c ->
                                    content[0]?.takeIf { it.isAttached }?.let { tops[entry.topic] = it.localPositionOf(c, Offset.Zero).y }
                                }
                                .rise(row++),
                        )
                    }
                }
            }
            SettingsSectionHeader(S(R.string.help_section_more))
            SettingsGroup {
                LinkRow(0, 2, Sym.History, S(R.string.help_replay)) {
                    vm.home()
                    vm.updateSettings { setOnboardingDone(false) }
                }
                LinkRow(1, 2, Sym.BugReport, S(R.string.settings_journal), S(R.string.settings_journal_sub)) { vm.open(Page.Journal) }
            }
        }
    }
}

/**
 * One topic, on `surfaceContainerLow` in its group's shape: a header (24 dp icon, its title, a chevron that turns)
 * that opens and closes it, a button for TalkBack saying « Ouvert » or « Fermé »; under it, its paragraphs and
 * actions, unfolding as « Infos techniques » does. A topic open when the page opens shows at once.
 */
@Composable
private fun HelpTopicRow(
    index: Int,
    count: Int,
    entry: HelpEntry,
    expanded: Boolean,
    onToggle: () -> Unit,
    onAction: (HelpAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = AllcastTheme.haptics
    val state = S(if (expanded) R.string.help_expanded else R.string.help_collapsed)
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, tween(300, easing = Motion.Emphasized), label = "helpChevron")
    // Open from the start (the topic asked for, or one open before the page was recreated): shown without unfolding.
    val visible = remember { MutableTransitionState(expanded) }
    visible.targetState = expanded
    Column(
        modifier
            .fillMaxWidth()
            .clip(settingsShape(index, count))
            .background(cs.surfaceContainerLow),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .semantics { stateDescription = state }
                .clickable(role = Role.Button) { haptics.tick(); onToggle() }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Symbol(entry.icon, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
            Text(
                S(entry.title),
                Modifier.weight(1f).semantics { heading() },
                style = Txt.settingsTitle,
                color = cs.onSurface,
            )
            Symbol(Sym.KeyboardArrowDown, Modifier.rotate(chevron), size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        }
        AnimatedVisibility(
            visibleState = visible,
            enter = fadeIn(tween(250, 60)) + expandVertically(tween(350, easing = Motion.Emphasized), Alignment.Top),
            exit = fadeOut(tween(150)) + shrinkVertically(tween(300, easing = Motion.Emphasized), Alignment.Top),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                entry.paragraphs.forEach { p -> Text(S(p), style = Txt.body, color = cs.onSurfaceVariant) }
                entry.actions.forEach { a ->
                    // The button's own 12 dp padding sits left of the text column.
                    SmallTextButton(S(a.label), { onAction(a) }, Modifier.offset(x = (-12).dp), color = cs.primary)
                }
            }
        }
    }
}

/**
 * « Why is it black? »…: a small text button with the `help` icon that opens the Help page on [topic], where a problem
 * shows. Callers pass `vm::openHelp`.
 */
@Composable
fun HelpLink(
    text: String,
    topic: HelpTopic,
    onOpen: (HelpTopic) -> Unit,
    modifier: Modifier = Modifier,
    color: Color = cs.primary,
) = SmallTextButton(text, { onOpen(topic) }, modifier, color, icon = Sym.Help)
