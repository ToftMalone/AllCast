package com.allcast.ui.share

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.R
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.model.Protocol
import com.allcast.share.Share
import com.allcast.share.ShareIntake
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.PillSize
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.media.LocalThumbnails
import com.allcast.ui.media.MediaThumb
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.ui.theme.cssLineBox
import com.allcast.util.P
import com.allcast.util.S

/** « 3 photos », « 1 vidéo », « 5 photos et vidéos ». */
fun shareWhat(items: List<MediaItem>): String {
    val n = items.size
    return when (items.count { it.type == MediaType.Video }) {
        0 -> P(R.plurals.share_photos, n, n)
        n -> P(R.plurals.share_videos, n, n)
        else -> P(R.plurals.share_both, n, n)
    }
}

/** What was left out of the share and why; null when nothing was. */
fun shareLeftOut(share: Share): String? = listOfNotNull(
    if (share.refused > 0) P(R.plurals.share_left_refused, share.refused, share.refused) else null,
    if (share.tooMany > 0) P(R.plurals.share_left_too_many, share.tooMany, share.tooMany, ShareIntake.MAX) else null,
).joinToString("\n").ifEmpty { null }

/**
 * What another app shared, waiting for a TV: on the home screen, whatever it shows, and on the page of a cast of the
 * screen, where it asks before it takes the screen's place. Draws nothing without such a share.
 */
@Composable
fun ShareCard(vm: MainViewModel, modifier: Modifier = Modifier) {
    val share by vm.share.collectAsStateWithLifecycle()
    val reading by vm.shareReading.collectAsStateWithLifecycle()
    val session by vm.session.collectAsStateWithLifecycle()
    val haptics = AllcastTheme.haptics
    if (reading) return Panel(modifier) {
        Row(Modifier.padding(end = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularSpinner(24.dp, cs.primary)
            Text(S(R.string.share_reading), style = Txt.sectionHeader.cssLineBox(), color = cs.onPrimaryContainer)
        }
    }
    val s = share?.takeIf { !it.used && session?.isMedia != true } ?: return
    // The screen is on a TV: that TV is offered, on a tap of its own.
    val screenOn = session?.let { vm.device(it.deviceId)?.name.orEmpty() }
    Panel(modifier) {
        Row(verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).padding(top = 6.dp).semantics(mergeDescendants = true) { heading() }, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(S(if (screenOn == null) R.string.share_title_choose else R.string.share_title, shareWhat(s.items)), style = Txt.listTitle, color = cs.onPrimaryContainer)
                Text(
                    if (screenOn == null) S(R.string.share_body_choose) else S(R.string.share_body_screen, screenOn),
                    style = Txt.supporting.cssLineBox(), color = cs.onPrimaryContainer.copy(alpha = 0.85f),
                )
            }
            IconCircleButton(Sym.Close, { haptics.tick(); vm.dropShare() }, tint = cs.onPrimaryContainer, label = S(R.string.share_drop))
        }
        Thumbs(vm, s.items)
        shareLeftOut(s)?.let {
            Text(it, Modifier.padding(end = 16.dp), style = Txt.supporting.cssLineBox(), color = cs.onPrimaryContainer.copy(alpha = 0.85f))
        }
        if (screenOn != null) PillButton(
            S(R.string.share_replace_screen), { haptics.confirm(); vm.switchToMedia() },
            Modifier.fillMaxWidth().padding(end = 16.dp), icon = Sym.PhotoLibrary, size = PillSize.Medium, maxLines = 2,
        )
    }
}

@Composable
private fun Panel(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(cs.primaryContainer)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(start = 16.dp, top = 12.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

/** The first ones, and how many more. The title says it all to TalkBack. */
@Composable
private fun Thumbs(vm: MainViewModel, items: List<MediaItem>) {
    val shown = if (items.size <= THUMBS) items else items.take(THUMBS - 1)
    CompositionLocalProvider(LocalThumbnails provides vm.thumbnails) {
        Row(Modifier.fillMaxWidth().padding(end = 16.dp).clearAndSetSemantics { }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val tile = Modifier.weight(1f, fill = false).widthIn(max = 72.dp).aspectRatio(1f).clip(RoundedCornerShape(12.dp))
            shown.forEach { Box(tile) { MediaThumb(it) } }
            if (shown.size < items.size) Box(tile.background(cs.onPrimaryContainer.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Text("+${items.size - shown.size}", style = Txt.sectionHeader, color = cs.onPrimaryContainer, maxLines = 1)
            }
        }
    }
}

private const val THUMBS = 5

/** On the page of a device that only takes Miracast: it cannot get what waits. */
@Composable
fun ShareNotHere(vm: MainViewModel) {
    val share by vm.share.collectAsStateWithLifecycle()
    if (share?.used != false) return
    TintedBanner(
        Sym.Info, S(R.string.share_miracast_title), S(R.string.share_miracast_body, Protocol.Miracast.label), AllcastTheme.protocols.warning,
        action = { SmallTextButton(S(R.string.share_other_tv), { vm.home() }, color = AllcastTheme.protocols.warning) },
    )
}

/** Above the gallery during the cast of a share: how much was shared, what was left out, and the way to the phone's whole gallery ([whole]) and back. */
@Composable
fun ShareLine(share: Share, whole: Boolean, onWhole: (Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(S(R.string.share_line, shareWhat(share.items)), Modifier.weight(1f).padding(start = 4.dp), style = Txt.sectionHeader, color = AllcastTheme.accent.accent)
            SmallTextButton(
                S(if (whole) R.string.share_back else R.string.share_whole_gallery), { onWhole(!whole) },
                color = AllcastTheme.accent.accent, icon = if (whole) Sym.Share else Sym.PhotoLibrary,
            )
        }
        if (!whole) shareLeftOut(share)?.let {
            Text(it, Modifier.padding(start = 4.dp, bottom = 4.dp), style = Txt.supporting, color = cs.onSurfaceVariant)
        }
    }
}
