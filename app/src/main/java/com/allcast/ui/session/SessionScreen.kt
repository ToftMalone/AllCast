package com.allcast.ui.session

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.data.Quality
import com.allcast.model.Device
import com.allcast.model.DeviceKind
import com.allcast.model.Endpoint
import com.allcast.model.PauseReason
import com.allcast.model.HelpTopic
import com.allcast.model.MediaOnTv
import com.allcast.model.PrivateGuard
import com.allcast.capture.QualityPolicy
import com.allcast.capture.VideoEncoder
import com.allcast.model.AutoLevel
import com.allcast.model.QualityReach
import com.allcast.model.ReachLimit
import com.allcast.ui.help.HelpLink
import com.allcast.model.TvCard
import com.allcast.capture.TvCardArt
import com.allcast.capture.focus.UsageAccess
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalContext
import com.allcast.model.ScreenSession
import com.allcast.model.ScreenSource
import com.allcast.model.SessionStatus
import com.allcast.model.SyncApply
import com.allcast.cast.SoundSync
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextAlign
import com.allcast.ui.device.CenteredScrollColumn
import com.allcast.ui.device.nameInSentence
import com.allcast.ui.device.shortName
import com.allcast.ui.components.AllcastSwitch
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.EmptyState
import com.allcast.ui.components.Hairline
import com.allcast.ui.components.HeroCard
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.InfoChip
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.SectionCard
import com.allcast.ui.components.Segment
import com.allcast.ui.components.SegmentedControl
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.StatusChip
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.ui.theme.cssLineBox
import com.allcast.util.S
import com.allcast.util.clock
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Session active (design/spec/02-cast-flow.md §5–8): the live preview with Pause / Arrêter, quality and sound settings
 * and « Infos techniques » (open in place: Session-infos); the protected-content variant (black picture, warning, no
 * settings); and « Connexion perdue » with its reconnection, or its wait for the phone's Wi-Fi.
 */
@Composable
fun SessionScreen(vm: MainViewModel) {
    val connecting by vm.connect.collectAsStateWithLifecycle()
    val current by vm.session.collectAsStateWithLifecycle()
    // The last session stays drawn while the page closes after « Arrêter ».
    var last by remember { mutableStateOf(current) }
    current?.let { last = it }
    // Not while another cast starts in its place (« Photos et vidéos » below): its connection page is on its way.
    val over = current == null && connecting == null
    LaunchedEffect(over) {
        if (over && vm.nav.value.page == Page.Session) vm.home()
    }
    val session = last ?: return
    // Follows discovery's list (the device's state), but never waits for it: the cast holds its device, and a device
    // no one holds any more still draws the page (named by nothing) rather than a blank screen.
    vm.devices.collectAsStateWithLifecycle().value
    val device = vm.device(session.deviceId) ?: Device(
        session.deviceId, "", DeviceKind.Unknown,
        listOf(Endpoint(session.protocol, "", capabilities = emptySet())),
    )
    val lost = session.status == SessionStatus.Lost

    // Back returns to the gallery for photos and videos, else to the device's Écran tab (the connection steps are not a
    // page to go back to); once the TV that showed the screen is lost, to the home screen.
    val onBack = { if (lost && !session.isMedia) vm.home() else vm.leaveCastPage() }
    BackHandler(enabled = current != null, onBack = onBack)

    // The cast's own protocol's accent, also when the page opens with no device selected (from the notification).
    ProvideAccent(session.protocol) {
        Column(Modifier.fillMaxSize()) {
            StatusBarSpace()
            SessionTopBar(device, session, onBack, vm)
            AnimatedContent(
                targetState = lost,
                transitionSpec = { fadeIn(tween(300, 90, Motion.Emphasized)).togetherWith(fadeOut(tween(90))) },
                modifier = Modifier.weight(1f),
                label = "sessionState",
            ) { isLost ->
                if (isLost) LostState(vm, session, device) else LiveSession(vm, session, device)
            }
        }
    }
}

@Composable
private fun SessionTopBar(device: Device, session: ScreenSession, onBack: () -> Unit, vm: MainViewModel) {
    var menu by rememberSaveable { mutableStateOf(false) }
    val subtitle = S(
        when (session.status) {
            SessionStatus.Lost -> if (session.isMedia) R.string.session_lost_title else R.string.session_subtitle_lost
            SessionStatus.Paused -> if (session.isMedia) R.string.castflow_casting_title_paused else R.string.session_subtitle_paused
            else -> if (session.isMedia) R.string.castflow_casting_title else R.string.session_subtitle_live
        },
    )
    val lost = session.status == SessionStatus.Lost
    Box(Modifier.fillMaxWidth()) {
        DeviceTopBar(
            title = device.name,
            subtitle = subtitle,
            onBack = onBack,
            trailingIcon = if (lost) null else Sym.MoreVert,
            onTrailing = { menu = true },
            // Paused, resumed, lost: TalkBack says the new state.
            subtitleLive = true,
        )
        Box(Modifier.align(Alignment.BottomEnd).padding(end = 8.dp)) {
            DropdownMenu(menu && !lost, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(S(R.string.help_title), style = Txt.body) },
                    leadingIcon = { Symbol(Sym.Help, size = 24.dp, tint = cs.onSurfaceVariant, description = null) },
                    onClick = { menu = false; vm.openHelp() },
                )
                DropdownMenuItem(
                    text = { Text(S(R.string.session_menu_settings), style = Txt.body) },
                    leadingIcon = { Symbol(Sym.Settings, size = 24.dp, tint = cs.onSurfaceVariant, description = null) },
                    onClick = { menu = false; vm.open(Page.Settings) },
                )
            }
        }
    }
}

/** Live, paused or protected: the preview card, the actions, the settings (not when protected) and the infos. */
@Composable
private fun LiveSession(vm: MainViewModel, session: ScreenSession, device: Device) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val settings = AllcastTheme.settings
    val expanded by vm.sessionInfoExpanded.collectAsStateWithLifecycle()
    val protected = session.status == SessionStatus.Protected
    val paused = session.status == SessionStatus.Paused
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!session.isMedia) com.allcast.ui.share.ShareCard(vm)
        PreviewCard(
            session, session.soundToTv(settings.soundOnTv), vm.sessionPreview.collectAsStateWithLifecycle().value,
            vm.mediaOnTv.collectAsStateWithLifecycle().value, vm::openHelp,
        )
        if (protected) {
            TintedBanner(
                Sym.ShieldLock,
                S(R.string.session_protected_title),
                S(R.string.session_protected_body),
                AllcastTheme.protocols.warning,
                action = {
                    HelpLink(
                        S(R.string.help_link_why_black), HelpTopic.Black, vm::openHelp,
                        Modifier.offset(x = (-12).dp), color = AllcastTheme.protocols.warning,
                    )
                },
            )
        }
        PauseBanner(session, settings.quality, vm::openHelp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Room at the sides for « Reprendre » whole on a narrow phone or with a larger text.
            if (session.canTogglePause) OutlinedPillButton(
                S(if (paused) R.string.session_resume else R.string.session_pause),
                onClick = { haptics.tick(); vm.togglePause() },
                modifier = Modifier.weight(1f),
                icon = if (paused) Sym.PlayArrow else Sym.Pause,
                iconFilled = paused,
                fg = accent.accent,
                padding = 16.dp,
            )
            PillButton(
                S(R.string.session_stop),
                onClick = { haptics.confirm(); vm.stopSession() },
                modifier = Modifier.weight(1f),
                icon = Sym.Stop,
                bg = accent.accent,
                fg = accent.onAccent,
                padding = 16.dp,
            )
        }
        // From the screen to the photos and videos chosen in Allcast, on the same TV; and back to them once there.
        OutlinedPillButton(
            S(R.string.castflow_source_media),
            onClick = {
                haptics.tick()
                if (session.isMedia) vm.leaveCastPage() else vm.switchToMedia()
            },
            modifier = Modifier.fillMaxWidth(),
            icon = Sym.PhotoLibrary,
            fg = accent.accent,
        )
        if (!protected) {
            CastSettingsCard(
                settings.quality,
                (session.soundOnTv ?: (session.isMedia || settings.soundOnTv)) && !session.soundNeedsPermission,
                session.soundNeedsPermission,
                vm::setQuality,
                vm::setSoundOnTv,
                sync = settings.soundSyncMs,
                syncApplied = session.soundSync,
                onSync = vm::setSoundSync,
                reach = session.reach,
                auto = session.auto,
                media = session.isMedia,
            )
        }
        val wifiLink by vm.wifiLink.collectAsStateWithLifecycle()
        SessionTechInfo(
            session, device, expanded,
            onToggle = { vm.sessionInfoExpanded.value = !expanded },
            wifiLink = wifiLink,
            onWatchWifi = vm::watchWifiLink,
            onHelp = vm::openHelp,
        )
    }
}

/**
 * Why the picture is paused when it is not the user's doing (a private app, a call, the heat, the shared app out of
 * sight), that the TV keeps the last picture (no card on this phone), that private apps cannot be hidden now, or that
 * the quality was lowered for the heat; nothing otherwise. TalkBack says it when it shows or changes. Drawn without
 * an exit animation: the private app's name never stays on the (mirrored) page after it left.
 */
@Composable
private fun PauseBanner(session: ScreenSession, quality: Quality, onHelp: (HelpTopic) -> Unit) {
    val warning = AllcastTheme.protocols.warning
    // What the TV shows instead, and why the frozen picture stays: Help's « What the TV shows during a pause ».
    val pausedHelp: @Composable () -> Unit = {
        HelpLink(S(R.string.help_link_paused), HelpTopic.Paused, onHelp, Modifier.offset(x = (-12).dp), color = warning)
    }
    val live = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
    val frozen = session.tvCard == false
    val context = LocalContext.current
    when {
        // No card on this phone: the TV stops on the last picture, and the page says so rather than « hidden ».
        session.pauseReason == PauseReason.Private && frozen ->
            TintedBanner(
                Sym.VisibilityOff, S(R.string.session_private_nocard_title), S(R.string.session_private_nocard_body), warning, live,
                action = pausedHelp,
            )
        // In the banner, so the link leaves with it (and with the app's name) as soon as the private app does.
        session.pauseReason == PauseReason.Private ->
            TintedBanner(
                Sym.VisibilityOff,
                S(R.string.session_paused_private_title),
                session.privateApp?.let { S(R.string.session_paused_private_body, it) } ?: S(R.string.session_paused_private_body_unnamed),
                AllcastTheme.accent.accent,
                live,
                action = {
                    HelpLink(
                        S(R.string.help_link_private_apps), HelpTopic.PrivateApps, onHelp,
                        Modifier.offset(x = (-12).dp), color = AllcastTheme.accent.accent,
                    )
                },
            )
        session.pauseReason == PauseReason.Call ->
            TintedBanner(
                Sym.Pause,
                S(R.string.session_paused_call_title),
                S(if (frozen) R.string.session_paused_call_body_frozen else R.string.session_paused_call_body),
                AllcastTheme.accent.accent,
                live,
                action = if (frozen) pausedHelp else null,
            )
        session.pauseReason == PauseReason.Heat ->
            TintedBanner(Sym.Pause, S(R.string.session_paused_heat_title), S(R.string.session_paused_heat_body), warning, live)
        session.pauseReason == PauseReason.Hidden ->
            TintedBanner(Sym.Pause, S(R.string.session_paused_hidden_title), S(R.string.session_paused_hidden_body), AllcastTheme.accent.accent, live)
        frozen && session.status == SessionStatus.Paused ->
            TintedBanner(
                Sym.Pause, S(R.string.session_paused_frozen_title), S(R.string.session_paused_frozen_body), warning, live,
                action = pausedHelp,
            )
        session.privateGuard == PrivateGuard.NoAccess ->
            TintedBanner(
                // The glyph of the same warning in Settings › « Private apps »: the crossed eye means hidden.
                Sym.Error,
                S(R.string.session_private_noaccess_title),
                S(R.string.session_private_noaccess_body),
                warning,
                live,
                action = {
                    SmallTextButton(
                        S(R.string.settings_gallery_access),
                        onClick = { UsageAccess.openSettings(context) },
                        modifier = Modifier.offset(x = (-12).dp),
                        color = warning,
                        icon = Sym.OpenInNew,
                    )
                },
            )
        session.privateGuard == PrivateGuard.NoCard ->
            TintedBanner(
                Sym.VisibilityOff, S(R.string.session_private_nocard_title), S(R.string.session_private_nocard_body), warning, live,
                action = pausedHelp,
            )
        session.heatStep > 0 ->
            TintedBanner(
                Sym.Speed,
                S(R.string.session_heat_title),
                S(
                    when {
                        session.heatStep >= 2 -> R.string.session_heat_body_lines
                        // « Max » above 1080p at more than 30 fps loses lines first, its rate kept (QualityPolicy).
                        quality == Quality.Max && session.reach?.let { QualityPolicy.heatDropsLines(it.lines, it.fps) } == true ->
                            R.string.session_heat_body_size
                        else -> R.string.session_heat_body_fps
                    },
                ),
                warning,
                live,
            )
    }
}

/** The hero card: live chip and « Ce que voit la TV », the picture, and what is sent (source, sound). */
@Composable
private fun PreviewCard(session: ScreenSession, soundOnTv: Boolean, picture: android.graphics.Bitmap?, media: MediaOnTv?, onHelp: (HelpTopic) -> Unit) {
    val elapsed = rememberElapsed(session)
    val paused = session.status == SessionStatus.Paused
    HeroCard {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusChip(
                S(if (paused) R.string.session_paused_chip else R.string.session_live_chip, clock(elapsed)),
                dot = if (paused) cs.outline else AllcastTheme.protocols.live,
                blink = !paused,
            )
            Text(
                S(R.string.session_preview_label),
                Modifier.padding(start = 8.dp),
                style = Txt.labelSmall,
                color = LocalContentColor.current.copy(alpha = 0.85f),
                maxLines = 1,
            )
        }
        Spacer(Modifier.height(14.dp))
        val card = session.pauseReason?.takeIf { paused && session.tvCard == true }?.let(TvCard::forPause)
        when {
            session.status == SessionStatus.Protected -> ProtectedPreview()
            card != null -> TvCardPreview(
                picture,
                S(TvCardArt.texts(card).first),
                TvCardArt.glyph(card),
            )
            session.isMedia && media?.item == null -> TvCardPreview(picture, S(TvCardArt.texts(TvCard.Choosing).first), TvCardArt.glyph(TvCard.Choosing))
            session.isMedia -> MediaPreview(picture)
            else -> LivePreview { ScreenPicture(picture) }
        }
        Spacer(Modifier.height(14.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (session.source) {
                ScreenSource.WholeScreen -> InfoChip(Sym.ScreenShare, S(R.string.session_source_whole))
                ScreenSource.SingleApp -> InfoChip(Sym.ScreenShare, S(R.string.session_source_app))
                ScreenSource.Media -> InfoChip(Sym.PhotoLibrary, S(R.string.session_source_media))
                // A test is no session: nothing to say of it here.
                ScreenSource.Test -> Unit
            }
            if (session.isMedia) {
                // The videos' own sound: the phone plays nothing, muted or not.
                if (session.soundOnTv != false) InfoChip(Sym.VolumeUp, S(R.string.media_sound_on))
                else InfoChip(Sym.VolumeOff, S(R.string.media_sound_muted))
            } else if (soundOnTv) InfoChip(Sym.VolumeUp, S(R.string.session_sound_tv))
            else InfoChip(Sym.VolumeOff, S(R.string.session_chip_sound_phone))
            if (session.privateGuard == PrivateGuard.Watching) InfoChip(Sym.VisibilityOff, S(R.string.session_chip_private))
            // A delayed stream: why the TV is behind.
            if (session.delayed) {
                InfoChip(
                    Sym.Timer, S(R.string.castflow_chip_delayed),
                    onClick = { onHelp(HelpTopic.Delay) }, onClickLabel = S(R.string.help_open_label),
                )
            }
        }
    }
}

/** The session's running time, ticking every second (frozen while paused). */
@Composable
private fun rememberElapsed(session: ScreenSession): Long {
    val s by rememberUpdatedState(session)
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(session.startedAt, session.pausedSince, session.pausedTotalMs) {
        while (true) {
            now = SystemClock.elapsedRealtime()
            delay(1000 - s.elapsed(now) % 1000)
        }
    }
    return session.elapsed(now)
}

/**
 * « Qualité » (Auto / Fluide / Haute qualité / Max), « Son sur la TV » and, while the sound goes to the TV, « Synchro du
 * son » ([sync] ms, by [SoundSync.STEP_MS]; [syncApplied]: how the running stream took it). Without RECORD_AUDIO
 * ([needsPermission]) the switch shows off and says why; turning it on asks for the permission.
 */
@Composable
private fun CastSettingsCard(
    quality: Quality,
    soundOnTv: Boolean,
    needsPermission: Boolean,
    onQuality: (Quality) -> Unit,
    onSound: (Boolean) -> Unit,
    sync: Int = 0,
    syncApplied: SyncApply? = null,
    onSync: (Int) -> Unit = {},
    reach: QualityReach? = null,
    auto: AutoLevel? = null,
    /** A cast of photos and videos: the switch is their own sound's, never the phone's. */
    media: Boolean = false,
) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    // « Max » says 4K only where this phone can make it (as Settings).
    val context = LocalContext.current
    val can4k = remember { VideoEncoder.canMake4k(context) }
    SectionCard(padding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(top = 12.dp, bottom = 14.dp)) {
            Text(S(R.string.session_quality), style = Txt.rowTitle.cssLineBox(), color = cs.onSurface)
            Text(
                // « Max » says what it got with this TV and phone, and what kept it from more, once the capture knows.
                if (quality == Quality.Max && reach != null) {
                    val most = S(
                        when (reach.by) {
                            ReachLimit.Tv -> R.string.session_quality_reach_tv
                            ReachLimit.Phone -> R.string.session_quality_reach_phone
                            ReachLimit.Both -> R.string.session_quality_reach_both
                            ReachLimit.Offer -> R.string.session_quality_reach_offer
                            ReachLimit.Top -> R.string.session_quality_reach_top
                        },
                        reach.lines, reach.fps,
                    )
                    reach.photoLines?.let { S(R.string.session_quality_reach_photos, most, it) } ?: most
                } else if (quality == Quality.Auto && auto != null) {
                    // Adaptive « Auto » says where it stands now, and how far it may climb; on a path that does not
                    // adapt, its fixed rung.
                    when {
                        !auto.adaptive && auto.photoLines != null -> S(R.string.session_quality_hint_fixed_photos, auto.photoLines)
                        !auto.adaptive -> S(R.string.session_quality_hint_fixed)
                        auto.atTop -> S(R.string.session_quality_auto_top, auto.lines, auto.fps)
                        else -> S(R.string.session_quality_auto_now, auto.lines, auto.fps, auto.topLines, auto.topFps)
                    }
                } else S(
                    when (quality) {
                        Quality.Auto -> R.string.session_quality_hint
                        Quality.Smooth -> R.string.session_quality_hint_smooth
                        Quality.High -> R.string.session_quality_hint_high
                        Quality.Max -> if (can4k) R.string.session_quality_hint_max else R.string.session_quality_hint_max_hd
                    },
                ),
                style = Txt.caption.cssLineBox(), color = cs.onSurfaceVariant)
            SegmentedControl(
                options = listOf(
                    Segment(Quality.Auto, S(R.string.settings_quality_auto)),
                    Segment(Quality.Smooth, S(R.string.settings_quality_smooth)),
                    Segment(Quality.High, S(R.string.settings_quality_high)),
                    Segment(Quality.Max, S(R.string.settings_quality_max)),
                ),
                selected = quality,
                onSelect = onQuality,
                modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                equalWidths = false,
                selectedColor = accent.accent,
                onSelectedColor = accent.onAccent,
                label = S(R.string.session_quality),
            )
        }
        Hairline()
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .toggleable(soundOnTv, role = Role.Switch) { haptics.tick(); onSound(it) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(S(if (media) R.string.media_sound_on else R.string.session_sound_tv), style = Txt.rowTitle.cssLineBox(), color = cs.onSurface)
                Text(
                    S(
                        when {
                            needsPermission -> R.string.session_sound_tv_needs_permission
                            soundOnTv -> R.string.session_sound_tv_on
                            media -> R.string.media_sound_muted
                            else -> R.string.session_sound_tv_off
                        },
                    ),
                    style = Txt.caption.cssLineBox(), color = cs.onSurfaceVariant,
                )
            }
            AllcastSwitch(soundOnTv, onCheckedChange = null, accent = accent.accent, onAccent = accent.onAccent)
        }
        if (soundOnTv) {
            Hairline()
            SoundSyncRow(sync, syncApplied, onSync)
        }
    }
}

/**
 * « Synchro du son »: sooner / the offset / later, and what the running stream does with it. TalkBack reads one
 * adjustable control (« Synchro du son, +120 ms »), moved by 20 ms with its adjust gestures or its two actions.
 */
@Composable
private fun SoundSyncRow(sync: Int, applied: SyncApply?, onSync: (Int) -> Unit) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val unsupported = applied == SyncApply.Unsupported
    val title = S(R.string.session_sync)
    val hint = S(
        when (applied) {
            SyncApply.NextConnection -> R.string.session_sync_next
            SyncApply.Unsupported -> R.string.session_sync_unsupported
            else -> R.string.session_sync_hint
        },
    )
    val value = S(R.string.session_sync_value, signed(sync))
    val earlier = S(R.string.session_sync_earlier)
    val later = S(R.string.session_sync_later)
    fun move(ms: Int): Boolean {
        val next = SoundSync.clamp(ms)
        if (unsupported || next == sync) return false
        haptics.tick()
        onSync(next)
        return true
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clearAndSetSemantics {
                contentDescription = title
                stateDescription = "$value, $hint"
                if (unsupported) {
                    disabled()
                } else {
                    progressBarRangeInfo = ProgressBarRangeInfo(
                        sync.toFloat(),
                        SoundSync.MIN_MS.toFloat()..SoundSync.MAX_MS.toFloat(),
                        steps = (SoundSync.MAX_MS - SoundSync.MIN_MS) / SoundSync.STEP_MS - 1,
                    )
                    setProgress { target -> move(target.roundToInt()) }
                    customActions = listOf(
                        CustomAccessibilityAction(earlier) { move(sync - SoundSync.STEP_MS) },
                        CustomAccessibilityAction(later) { move(sync + SoundSync.STEP_MS) },
                    )
                }
            }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = Txt.rowTitle.cssLineBox(), color = cs.onSurface)
            Text(hint, style = Txt.caption.cssLineBox(), color = cs.onSurfaceVariant)
        }
        // Drawn 40 dp, 48 dp to the touch (IconCircleButton).
        IconCircleButton(
            Sym.ChevronLeft,
            onClick = { haptics.tick(); onSync(sync - SoundSync.STEP_MS) },
            bg = cs.surfaceContainerHigh, tint = accent.accent, size = 40.dp,
            enabled = !unsupported && sync > SoundSync.MIN_MS,
            label = earlier,
        )
        Text(
            value,
            Modifier.widthIn(min = 72.dp),
            style = Txt.rowTitle.cssLineBox(),
            color = if (unsupported) cs.onSurfaceVariant else cs.onSurface,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
        IconCircleButton(
            Sym.ChevronRight,
            onClick = { haptics.tick(); onSync(sync + SoundSync.STEP_MS) },
            bg = cs.surfaceContainerHigh, tint = accent.accent, size = 40.dp,
            enabled = !unsupported && sync < SoundSync.MAX_MS,
            label = later,
        )
    }
}

/** +120, −40 (a true minus), 0. */
private fun signed(ms: Int): String = when {
    ms > 0 -> "+$ms"
    ms < 0 -> "\u2212${-ms}"
    else -> "0"
}

/**
 * « Connexion perdue »: the spinning cookie, the retry in progress (or the wait for the phone's Wi-Fi, after which the
 * cast resumes by itself), « Se reconnecter » and « Arrêter la diffusion ».
 */
@Composable
private fun LostState(vm: MainViewModel, session: ScreenSession, device: Device) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    // The mockup keeps the block 96 dp above the bottom of the frame, navigation bar included. It scrolls when it does
    // not fit (large fonts, landscape), so « Arrêter la diffusion » and the help link stay reachable.
    CenteredScrollColumn(Modifier.fillMaxSize().navigationBarsPadding().padding(bottom = 76.dp)) {
        EmptyState(
            icon = Sym.LinkOff,
            title = S(R.string.session_lost_title),
            // The phone off its Wi-Fi says nothing of the TV.
            body = if (session.awaitsWifi) S(R.string.session_lost_body_wifi) else lostBody(device),
            status = if (session.retry > 0 || session.awaitsWifi) {
                {
                    // TalkBack says it when an attempt or the wait starts.
                    Row(
                        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularSpinner(20.dp, accent.accent)
                        Text(
                            S(if (session.awaitsWifi) R.string.session_lost_waiting_wifi else R.string.session_lost_retrying),
                            style = Txt.statusLabel.cssLineBox(), color = cs.onSurfaceVariant,
                        )
                    }
                }
            } else null,
            primary = {
                PillButton(
                    S(R.string.session_reconnect),
                    onClick = { vm.reconnect() },
                    icon = Sym.Refresh,
                    bg = accent.accent,
                    fg = accent.onAccent,
                )
            },
            secondary = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    SmallTextButton(S(R.string.session_stop_cast), onClick = { haptics.confirm(); vm.stopSession() }, color = accent.accent)
                    HelpLink(S(R.string.help_link_lost), HelpTopic.Lost, vm::openHelp, color = accent.accent)
                }
            },
        )
    }
}

/**
 * « La TV du salon ne répond plus… »: the device's name without its brand suffix (« TV du salon – Philips »), with the
 * article French needs (nameInSentence), capitalised. « Elle » only suits a TV; any other name gets the neutral
 * « L’appareil », as its gender is unknown (« Chromecast Bureau » is masculine).
 */
private fun lostBody(device: Device): String {
    val name = shortName(device.name)
    val phrase = nameInSentence(name).replaceFirstChar { it.titlecase() }
    val lower = name.lowercase()
    val tv = Regex("\\btv\\b").containsMatchIn(lower) || lower.startsWith("télé")
    return S(if (tv) R.string.session_lost_body else R.string.session_lost_body_device, phrase)
}
