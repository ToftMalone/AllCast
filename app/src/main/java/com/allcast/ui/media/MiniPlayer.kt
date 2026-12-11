package com.allcast.ui.media

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.model.MediaType
import com.allcast.model.PlayerState
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.floatingShadow
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.util.S
import com.allcast.util.mediaTime
import kotlinx.coroutines.delay

/**
 * Floating mini-player above the dock while something plays on a TV (design/spec/03-media-other.md §2 MiniPlayer):
 * h64 r20 card in the device's protocol container, 48 r12 thumbnail, title and « Sur <TV> · 2:14 / 8:31 », a 44 dp
 * accent play/pause and a 44 dp close, and a 3 dp progress line along the bottom edge. It springs in and out.
 */
@Composable
fun MiniPlayer(vm: MainViewModel, modifier: Modifier = Modifier) {
    val state by vm.player.collectAsStateWithLifecycle()
    // Keeps the last state on screen while the card leaves.
    var last by remember { mutableStateOf(state) }
    state?.let { last = it }
    AnimatedVisibility(
        visible = state != null,
        modifier = modifier,
        enter = fadeIn(tween(200)) +
            slideInVertically(spring(0.7f, 420f)) { it / 2 } +
            scaleIn(spring(0.7f, 420f), initialScale = 0.92f),
        exit = fadeOut(tween(180)) +
            slideOutVertically(tween(250, easing = Motion.EmphasizedAccelerate)) { it / 2 } +
            scaleOut(tween(250, easing = Motion.EmphasizedAccelerate), targetScale = 0.92f),
        label = "miniPlayer",
    ) {
        val s = last ?: return@AnimatedVisibility
        val device = vm.device(s.deviceId)
        if (device != null) ProvideAccent(vm.primaryProtocol(device)) { MiniPlayerCard(vm, s) } else MiniPlayerCard(vm, s)
    }
}

@Composable
private fun MiniPlayerCard(vm: MainViewModel, s: PlayerState) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val now by rememberClock(s.playing)
    val position = s.position(now)
    val timed = s.item.type != MediaType.Photo && s.item.durationMs > 0
    val where = vm.device(s.deviceId)?.shortName().orEmpty()
    val subtitle = if (timed) S(R.string.media_mini_subtitle, where, mediaTime(position), mediaTime(s.item.durationMs))
    else S(R.string.media_mini_subtitle_still, where)
    val shape = RoundedCornerShape(20.dp)
    val paneLabel = S(R.string.media_mini_semantics)
    Box(
        Modifier
            .fillMaxWidth()
            .height(64.dp)
            .semantics { paneTitle = paneLabel; isTraversalGroup = true }
            .floatingShadow(shape, 6.dp, 18.dp)
            .clip(shape)
            .background(accent.container),
    ) {
        Row(
            Modifier.fillMaxSize().padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClickLabel = S(R.string.media_open_player), role = Role.Button) { haptics.tick(); vm.open(Page.Player) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))) { MediaThumb(s.item, glyphSize = 22.dp) }
                Column(Modifier.weight(1f)) {
                    Text(s.item.displayTitle(), style = Txt.sectionHeader.box, color = accent.onContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, style = Txt.caption.box, color = accent.onContainer.copy(alpha = 0.85f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (timed) {
                IconCircleButton(
                    if (s.playing) Sym.Pause else Sym.PlayArrow,
                    { haptics.tick(); vm.togglePlay() },
                    bg = accent.accent, tint = accent.onAccent, size = 44.dp, iconSize = 22.dp, filled = true,
                    label = S(if (s.playing) R.string.media_pause else R.string.media_play),
                )
            }
            IconCircleButton(
                Sym.Close, { haptics.confirm(); vm.stopPlayback() },
                tint = accent.onContainer, size = 44.dp, label = S(R.string.media_stop_playback),
            )
        }
        if (timed) {
            val fraction = (position.toFloat() / s.item.durationMs).coerceIn(0f, 1f)
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(horizontal = 20.dp)
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accent.onContainer.copy(alpha = 0.18f)),
            ) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(accent.accent))
            }
        }
    }
}

/** `elapsedRealtime`, ticking 4 times a second while [running], so a playing position moves on screen. */
@Composable
internal fun rememberClock(running: Boolean): State<Long> = produceState(SystemClock.elapsedRealtime(), running) {
    value = SystemClock.elapsedRealtime()
    while (running) {
        delay(250)
        value = SystemClock.elapsedRealtime()
    }
}
