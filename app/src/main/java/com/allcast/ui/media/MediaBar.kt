package com.allcast.ui.media

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.allcast.R
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.PauseReason
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
import com.allcast.model.VideoPlayback
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.IconTile
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cssLineBox
import com.allcast.util.S
import com.allcast.util.mediaTime
import kotlinx.coroutines.delay

/**
 * What is on the TV, under the gallery (design/spec/03-media-other.md §2's mini-player): the picture chosen and its
 * date, how it stands, « Précédent » and « Suivant »; for a video, play and pause and its position. Nothing chosen: what
 * to do. The cast paused: « Reprendre » when the user may; the TV lost: « Se reconnecter ».
 */
@Composable
fun MediaBar(
    session: ScreenSession,
    media: MediaOnTv?,
    /** A delayed stream still has the last choice under way. */
    delayed: Boolean,
    hasPrevious: Boolean,
    hasNext: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onResume: () -> Unit,
    onReconnect: () -> Unit,
    /** Opens the page of the photo on the TV; null where there is none (that page itself). */
    onOpenPhoto: (() -> Unit)? = null,
) {
    val accent = AllcastTheme.accent
    val toaster = LocalToaster.current
    val density = LocalDensity.current
    val owner = remember { Any() }
    DisposableEffect(Unit) { onDispose { toaster.bar(owner, null) } }
    val lost = session.status == SessionStatus.Lost
    val paused = session.status == SessionStatus.Paused
    // The one on its way first: « Précédent » and « Suivant » start from it.
    val subject = media?.loading ?: media?.item
    val words = rememberMediaWords()
    // A photo that is on the TV, and nothing else on its way or over it.
    val openPhoto = onOpenPhoto.takeIf { session.status == SessionStatus.Live && media?.loading == null && media?.item?.type == MediaType.Photo }
    Column(
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .onSizeChanged { toaster.bar(owner, with(density) { it.height.toDp() }) }
            .padding(start = 12.dp, top = 8.dp, end = 12.dp, bottom = 12.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(accent.container)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (subject != null) {
                Box(
                    Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))
                        // TalkBack has the button below for it (cleared before: after, the tap would stay, with no name).
                        .then(if (openPhoto != null) Modifier.clearAndSetSemantics { }.clickable(onClick = openPhoto) else Modifier),
                ) { MediaThumb(subject) }
            } else {
                IconTile(
                    if (lost) Sym.LinkOff else Sym.PhotoLibrary, accent.accent, accent.onAccent,
                    size = 48.dp, radius = 12.dp, glyphSize = 24.dp,
                )
            }
            val status = barStatus(session, media, delayed)
            val title = if (subject != null) words.date(subject) else S(if (lost) R.string.session_lost_title else R.string.media_bar_empty)
            val spoken = if (subject != null) words.spoken(subject, status) else S(R.string.media_a11y_with_state, title, status.replaceFirstChar { it.lowercase() })
            Column(
                // TalkBack says it when it changes: the next photo, a video paused, the TV lost.
                Modifier.weight(1f).padding(horizontal = 12.dp).clearAndSetSemantics {
                    contentDescription = spoken
                    liveRegion = LiveRegionMode.Polite
                },
            ) {
                Text(title, style = Txt.sectionHeader.cssLineBox(), color = accent.onContainer)
                Text(status, style = Txt.caption.cssLineBox(), color = accent.onContainer.copy(alpha = 0.85f))
            }
            if (subject != null && !lost) {
                IconCircleButton(
                    Sym.SkipPrevious, onPrevious, tint = accent.onContainer, iconSize = 28.dp, filled = true,
                    enabled = hasPrevious,
                )
                IconCircleButton(
                    Sym.SkipNext, onNext, tint = accent.onContainer, iconSize = 28.dp, filled = true,
                    enabled = hasNext,
                )
            }
        }
        val playback = media?.playback
        when {
            lost -> PillButton(
                S(R.string.session_reconnect), onReconnect, Modifier.fillMaxWidth(),
                icon = Sym.Refresh, bg = accent.accent, fg = accent.onAccent, size = PillSize.Medium,
            )
            paused -> if (session.canTogglePause) PillButton(
                S(R.string.session_resume), onResume, Modifier.fillMaxWidth(),
                icon = Sym.PlayArrow, bg = accent.accent, fg = accent.onAccent, size = PillSize.Medium,
            )
            playback != null -> VideoControls(playback, enabled = media.loading == null, onTogglePlay, onSeek)
            openPhoto != null -> PillButton(
                S(if (session.delayed) R.string.photo_view_open_delayed else R.string.photo_view_open), openPhoto, Modifier.fillMaxWidth(),
                icon = Sym.ZoomIn, bg = accent.accent, fg = accent.onAccent, size = PillSize.Medium,
            )
        }
        if (playback?.hdrNotConverted == true && !lost) {
            Text(S(R.string.media_hdr_note), style = Txt.caption, color = accent.onContainer.copy(alpha = 0.85f))
        }
    }
}

/** How the TV stands with what was chosen, in a few words. */
private fun barStatus(session: ScreenSession, media: MediaOnTv?, delayed: Boolean): String {
    val playback = media?.playback
    return S(
        when {
            session.status == SessionStatus.Lost ->
                // Once the attempts are over nothing happens by itself: « Se reconnecter » is the way, unless the cast
                // waits for the phone's Wi-Fi.
                when {
                    session.retry > 0 -> R.string.session_lost_retrying
                    session.awaitsWifi -> R.string.media_bar_lost_wifi
                    else -> R.string.media_bar_lost_over
                }
            session.pauseReason == PauseReason.Heat -> R.string.session_paused_heat_title
            session.pauseReason == PauseReason.Call -> R.string.media_bar_call
            session.status == SessionStatus.Paused -> R.string.castflow_casting_title_paused
            media?.loading != null -> R.string.media_loading
            media?.item == null -> R.string.media_bar_empty_sub
            media.waiting && media.inCall -> R.string.media_bar_call
            delayed -> R.string.media_sent_delayed
            playback == null -> R.string.media_on_tv
            playback.ended -> R.string.media_ended
            playback.playing -> R.string.media_playing
            else -> R.string.media_video_paused
        },
    )
}

/** Play or pause, and the position on its bar. */
@Composable
private fun VideoControls(playback: VideoPlayback, enabled: Boolean, onTogglePlay: () -> Unit, onSeek: (Long) -> Unit) {
    val accent = AllcastTheme.accent
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(playback) {
        now = SystemClock.elapsedRealtime()
        while (playback.playing && !playback.seeking) {
            delay(250)
            now = SystemClock.elapsedRealtime()
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        IconCircleButton(
            if (playback.playing) Sym.Pause else Sym.PlayArrow, onTogglePlay,
            bg = accent.accent, tint = accent.onAccent, filled = true, enabled = enabled,
            label = S(if (playback.playing) R.string.media_pause else R.string.media_play),
        )
        SeekBar(playback.position(maxOf(now, playback.at)), playback.durationMs, enabled, onSeek, Modifier.weight(1f))
    }
}

/**
 * The video's position (design/spec/03-media-other.md §3): track h8 r4, the accent's fill, a 4 × 24 handle, the time
 * played and the time left. The TV gets the new position once the finger lifts. A file that does not say its length
 * shows the time played alone, on a bar that does not move.
 */
@Composable
private fun SeekBar(positionMs: Long, durationMs: Long, enabled: Boolean, onSeek: (Long) -> Unit, modifier: Modifier) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val seek by rememberUpdatedState(onSeek)
    val known = durationMs > 0
    val active = known && enabled
    // Keyed as the gestures below: one cut short (the bar goes inactive under the finger) leaves no place behind it.
    var drag by remember(durationMs, active) { mutableStateOf<Float?>(null) }
    val fraction = drag ?: if (known) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val at = drag?.let { (it * durationMs).toLong() } ?: positionMs
    val handleH by animateFloatAsState(if (drag != null) 28f else 24f, spring(0.6f, 600f), label = "handle")
    val label = S(R.string.media_seek)
    val state = if (known) "${mediaTime(at)} / ${mediaTime(durationMs)}" else mediaTime(at)
    Column(
        modifier
            .clearAndSetSemantics {
                contentDescription = label
                stateDescription = state
                if (known) progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                if (active) setProgress { v -> seek((v.coerceIn(0f, 1f) * durationMs).toLong()); true } else disabled()
            }
            .alpha(if (active) 1f else 0.6f)
            .pointerInput(durationMs, active) {
                if (active) detectTapGestures { o ->
                    haptics.tick()
                    seek(((o.x / size.width).coerceIn(0f, 1f) * durationMs).toLong())
                }
            }
            .pointerInput(durationMs, active) {
                if (active) detectHorizontalDragGestures(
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
        Canvas(Modifier.fillMaxWidth().height(32.dp)) {
            val h = 8.dp.toPx()
            val y = (size.height - h) / 2f
            val r = CornerRadius(h / 2f)
            val hw = 4.dp.toPx()
            val x = fraction * (size.width - hw) + hw / 2f
            drawRoundRect(accent.onContainer.copy(alpha = 0.2f), Offset(0f, y), Size(size.width, h), r)
            if (known) {
                drawRoundRect(accent.accent, Offset(0f, y), Size(x, h), r)
                val hh = handleH.dp.toPx()
                drawRoundRect(accent.accent, Offset(x - hw / 2f, (size.height - hh) / 2f), Size(hw, hh), CornerRadius(2.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Text(mediaTime(at), style = Txt.labelSmall, color = accent.onContainer)
            Spacer(Modifier.weight(1f))
            // Whole seconds on both sides, so played + left = the length.
            if (known) Text(S(R.string.media_remaining, mediaTime((durationMs / 1000 - at / 1000) * 1000)), style = Txt.labelSmall, color = accent.onContainer)
        }
    }
}
