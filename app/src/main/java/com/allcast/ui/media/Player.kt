package com.allcast.ui.media

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.model.MediaType
import com.allcast.model.PlayerState
import com.allcast.ui.components.DemoNote
import com.allcast.ui.components.CookieShape
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.DockTab
import com.allcast.ui.components.ExpressiveShape
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.OutlinedPillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.SectionCard
import com.allcast.ui.components.ShapeKind
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.StatusChip
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import com.allcast.util.mediaTime
import kotlin.math.roundToInt

/**
 * Lecteur à distance (design/spec/03-media-other.md §3): remote control of what plays on the TV, opened from the
 * mini-player. Artwork with « Sur la TV », title, seek bar, transport, the TV's volume and « Arrêter la diffusion ».
 */
@Composable
fun PlayerScreen(vm: MainViewModel) {
    val state by vm.player.collectAsStateWithLifecycle()
    var last by remember { mutableStateOf(state) }
    state?.let { last = it }
    // Nothing plays (stopped elsewhere, or the page was restored without a player): back to where it was opened from.
    LaunchedEffect(state == null) {
        if (state == null && vm.nav.value.page == Page.Player) vm.back()
    }
    val s = last ?: return
    val device = vm.device(s.deviceId)
    if (device != null) ProvideAccent(vm.primaryProtocol(device)) { PlayerContent(vm, s, device.name) } else PlayerContent(vm, s, null)
}

@Composable
private fun PlayerContent(vm: MainViewModel, s: PlayerState, deviceName: String?) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val now by rememberClock(s.playing)
    val position = s.position(now)
    val item = s.item
    val timed = item.type != MediaType.Photo && item.durationMs > 0
    val siblings = vm.media.filter { it.type == item.type }
    val index = siblings.indexOfFirst { it.id == item.id }
    val hasNext = index >= 0 && index < siblings.lastIndex
    var menu by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        StatusBarSpace()
        Box {
            DeviceTopBar(
                title = S(R.string.media_player_title),
                subtitle = deviceName,
                onBack = { vm.back() },
                leadingIcon = Sym.KeyboardArrowDown,
                leadingLabel = S(R.string.a11y_back),
                trailingIcon = Sym.MoreVert,
                onTrailing = { menu = true },
            )
            Box(Modifier.align(Alignment.BottomEnd).padding(end = 8.dp)) {
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(S(R.string.media_menu_device), style = Txt.body) },
                        leadingIcon = { Symbol(Sym.Tv, size = 22.dp, filled = true, description = null) },
                        onClick = { menu = false; vm.openDevice(s.deviceId, DockTab.Screen) },
                    )
                }
            }
        }
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Artwork(s)
            Column {
                Text(item.displayTitle(), style = Txt.mediaTitle.box, color = cs.onSurface)
                Text(item.subtitle, style = Txt.body.box, color = cs.onSurfaceVariant)
            }
            if (timed) ExpressiveSeekBar(position, item.durationMs, onSeek = { vm.seekTo(it) })
            TransportControls(
                timed = timed,
                playing = s.playing,
                hasNext = hasNext,
                onReplay = { haptics.tick(); vm.seekBy(-10_000) },
                // Like any player: « Précédent » first goes back to the start, then to the previous item.
                onPrevious = {
                    haptics.tick()
                    if ((timed && position > 3_000) || index <= 0) vm.seekTo(0) else vm.skip(-1)
                },
                onPlayPause = { haptics.confirm(); vm.togglePlay() },
                onNext = { haptics.tick(); vm.skip(1) },
                onForward = { haptics.tick(); vm.seekBy(10_000) },
            )
            VolumeCard(s.volume, onChange = { vm.setVolume(it) })
            OutlinedPillButton(
                S(R.string.media_stop_casting),
                onClick = { haptics.confirm(); vm.stopPlayback(); vm.back() },
                modifier = Modifier.fillMaxWidth(),
                icon = Sym.Stop,
                fg = accent.accent,
                size = PillSize.Medium,
            )
            DemoNote(S(R.string.demo_player))
        }
    }
}

/** 16:9 r24 artwork with the « Sur la TV » chip 12 dp from its top-start corner. */
@Composable
private fun Artwork(s: PlayerState) {
    val title = s.item.displayTitle()
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerHigh)
            .semantics { contentDescription = title; role = Role.Image },
    ) {
        MediaThumb(s.item, glyphSize = 48.dp)
        StatusChip(S(R.string.media_on_tv), dot = AllcastTheme.accent.accent, modifier = Modifier.padding(12.dp))
    }
}

/**
 * Expressive seek bar: 16 dp row, h8 r4 tracks (`surfaceContainerHighest`, accent up to the position) and a 4 × 24 r2
 * accent handle centred on it, then the elapsed and remaining times. Tap or drag to seek; the position follows the
 * finger and is sent on release.
 */
@Composable
private fun ExpressiveSeekBar(positionMs: Long, durationMs: Long, onSeek: (Long) -> Unit) {
    val accent = AllcastTheme.accent.accent
    val track = cs.surfaceContainerHighest
    val haptics = AllcastTheme.haptics
    val seek by rememberUpdatedState(onSeek)
    var drag by remember { mutableStateOf<Float?>(null) }
    val fraction = drag ?: (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
    val shown = drag?.let { (it * durationMs).toLong() } ?: positionMs
    val handleH by animateFloatAsState(if (drag != null) 28f else 24f, spring(0.6f, 600f), label = "handle")
    // Whole seconds on both sides, so elapsed + remaining = duration (« 2:14 » and « -6:17 » of 8:31).
    val elapsedS = shown / 1000
    val remainingS = durationMs / 1000 - elapsedS
    val seekLabel = S(R.string.media_seek)
    val state = "${mediaTime(shown)} / ${mediaTime(durationMs)}"
    Column(
        Modifier
            .fillMaxWidth()
            .clearAndSetSemantics {
                contentDescription = seekLabel
                stateDescription = state
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                setProgress { v -> onSeek((v.coerceIn(0f, 1f) * durationMs).toLong()); true }
            }
            .pointerInput(durationMs) {
                detectTapGestures { o ->
                    haptics.tick()
                    seek(((o.x / size.width).coerceIn(0f, 1f) * durationMs).toLong())
                }
            }
            .pointerInput(durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = { o -> drag = (o.x / size.width).coerceIn(0f, 1f) },
                    onDragEnd = {
                        drag?.let { haptics.tick(); seek((it * durationMs).toLong()) }
                        drag = null
                    },
                    onDragCancel = { drag = null },
                ) { change, _ ->
                    change.consume()
                    drag = (change.position.x / size.width).coerceIn(0f, 1f)
                }
            },
    ) {
        Canvas(Modifier.fillMaxWidth().height(16.dp)) {
            val h = 8.dp.toPx()
            val y = (size.height - h) / 2f
            val r = CornerRadius(h / 2f)
            val x = fraction * size.width
            drawRoundRect(track, Offset(0f, y), Size(size.width, h), r)
            if (x > 0f) drawRoundRect(accent, Offset(0f, y), Size(x, h), r)
            val hw = 4.dp.toPx()
            val hh = handleH.dp.toPx()
            drawRoundRect(accent, Offset(x - hw / 2f, (size.height - hh) / 2f), Size(hw, hh), CornerRadius(2.dp.toPx()))
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            Text(mediaTime(elapsedS * 1000), style = Txt.labelSmall.box, color = cs.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(S(R.string.media_remaining, mediaTime(remainingS * 1000)), style = Txt.labelSmall.box, color = cs.onSurfaceVariant)
        }
    }
}

/**
 * Transport row (h88, padding 0 × 4, spaced between): −10 s, previous, the Cookie 9 play/pause, next, +10 s. A photo
 * only has previous and next.
 */
@Composable
private fun TransportControls(
    timed: Boolean,
    playing: Boolean,
    hasNext: Boolean,
    onReplay: () -> Unit,
    onPrevious: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onForward: () -> Unit,
) {
    val fg = cs.onSurface
    Row(
        Modifier.fillMaxWidth().height(88.dp).padding(horizontal = 4.dp),
        horizontalArrangement = if (timed) Arrangement.SpaceBetween else Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (timed) IconCircleButton(Sym.Replay10, onReplay, tint = fg, label = S(R.string.media_replay_10))
        IconCircleButton(Sym.SkipPrevious, onPrevious, tint = fg, iconSize = 32.dp, filled = true, label = S(R.string.a11y_previous))
        if (timed) CookiePlayButton(playing, onPlayPause)
        IconCircleButton(Sym.SkipNext, onNext, tint = fg, iconSize = 32.dp, filled = true, enabled = hasNext, label = S(R.string.a11y_next))
        if (timed) IconCircleButton(Sym.Forward10, onForward, tint = fg, label = S(R.string.media_forward_10))
    }
}

/** 88 dp Cookie 9 in the accent, still, with a 40 dp FILL 1 pause / play glyph in on-accent; it squeezes when pressed. */
@Composable
private fun CookiePlayButton(playing: Boolean, onClick: () -> Unit) {
    val accent = AllcastTheme.accent
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.9f else 1f, spring(0.5f, 600f), label = "cookie")
    Box(
        Modifier
            .size(88.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(CookieShape.C9)
            .clickable(source, indication = null, role = Role.Button, onClickLabel = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        ExpressiveShape(ShapeKind.Cookie9, 88.dp, accent.accent, animated = false) {
            AnimatedContent(
                playing,
                transitionSpec = {
                    (fadeIn(tween(150)) + scaleIn(spring(0.6f, 500f), initialScale = 0.6f))
                        .togetherWith(fadeOut(tween(100)) + scaleOut(tween(100), targetScale = 0.6f))
                },
                label = "playPause",
            ) { p ->
                Symbol(
                    if (p) Sym.Pause else Sym.PlayArrow,
                    size = 40.dp, filled = true, tint = accent.onAccent,
                    description = S(if (p) R.string.media_pause else R.string.media_play),
                )
            }
        }
    }
}

/**
 * « Volume de la TV »: r24 `surfaceContainerLow` card, padding 12/16/14, `volume_down`, an h8 r4 level in the accent,
 * `volume_up`. The whole card is the control: drag along it to set the level; a tap on either icon steps it by 10 %.
 */
@Composable
private fun VolumeCard(level: Float, onChange: (Float) -> Unit) {
    val accent = AllcastTheme.accent.accent
    val haptics = AllcastTheme.haptics
    val label = S(R.string.media_volume)
    val current by rememberUpdatedState(level)
    val change by rememberUpdatedState(onChange)
    // The track sits between the two 24 dp icons and their 12 dp gaps, inside the 16 dp padding.
    val inset = 16.dp + 24.dp + 12.dp
    SectionCard(
        modifier = Modifier
            .clearAndSetSemantics {
                contentDescription = label
                stateDescription = "${(level * 100).roundToInt()} %"
                progressBarRangeInfo = ProgressBarRangeInfo(level, 0f..1f, steps = 9)
                setProgress { v -> onChange(v); true }
            }
            .pointerInput(Unit) {
                val start = inset.toPx()
                fun at(x: Float) = ((x - start) / (size.width - 2 * start)).coerceIn(0f, 1f)
                detectTapGestures { o ->
                    haptics.tick()
                    when {
                        o.x < start -> change(current - 0.1f)
                        o.x > size.width - start -> change(current + 0.1f)
                        else -> change(at(o.x))
                    }
                }
            }
            .pointerInput(Unit) {
                val start = inset.toPx()
                fun at(x: Float) = ((x - start) / (size.width - 2 * start)).coerceIn(0f, 1f)
                detectHorizontalDragGestures(onDragStart = { o -> change(at(o.x)) }) { event, _ ->
                    event.consume()
                    change(at(event.position.x))
                }
            },
        padding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 14.dp),
    ) {
        Text(label, style = Txt.labelSmall.box, color = cs.onSurfaceVariant)
        Row(
            Modifier.padding(top = 6.dp).fillMaxWidth().height(24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Symbol(Sym.VolumeDown, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
            Box(
                Modifier.weight(1f).height(8.dp).clip(RoundedCornerShape(4.dp)).background(cs.surfaceContainerHighest),
            ) {
                Box(Modifier.fillMaxWidth(level.coerceIn(0f, 1f)).fillMaxHeight().clip(RoundedCornerShape(4.dp)).background(accent))
            }
            Symbol(Sym.VolumeUp, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        }
    }
}
