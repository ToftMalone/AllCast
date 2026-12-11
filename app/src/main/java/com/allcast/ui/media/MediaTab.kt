package com.allcast.ui.media

import android.Manifest
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.data.MediaAccess
import com.allcast.data.MediaRepository
import com.allcast.ui.LocalToaster
import com.allcast.ui.components.EmptyState
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.onboarding.openAppSettings
import com.allcast.model.Device
import com.allcast.model.MediaItem
import com.allcast.model.MediaType
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.components.Segment
import com.allcast.ui.components.SegmentedControl
import com.allcast.ui.components.SegmentedListItem
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S
import com.allcast.util.mediaTime

/**
 * Médias tab of a device (design/spec/03-media-other.md §2): the phone's photos, videos and music grouped by date, to
 * cast one on the device. The dock, its scrim and the mini-player are drawn by the shell over the bottom of the list.
 * Access to the media is asked the first time the tab shows; without it, each kind says how to allow it.
 */
@Composable
fun DeviceMediaTab(vm: MainViewModel, device: Device) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val player by vm.player.collectAsStateWithLifecycle()
    val media by vm.media.collectAsStateWithLifecycle()
    val access by vm.mediaAccess.collectAsStateWithLifecycle()
    var type by rememberSaveable { mutableStateOf(MediaType.Photo) }
    val context = LocalContext.current
    val activity = LocalActivity.current
    val toaster = LocalToaster.current
    val unavailable = S(R.string.unavailable_media)
    val asked = AllcastTheme.settings.askedPermissions

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.refreshMedia() }
    fun request() {
        vm.updateSettings { markAsked(ASKED_MEDIA) }
        launcher.launch(MediaRepository.permissions())
    }
    // After a second refusal Android no longer shows its dialog: from then on the button opens the app's settings.
    fun blocked(t: MediaType) = ASKED_MEDIA in asked && activity != null &&
        !activity.shouldShowRequestPermissionRationale(permissionOf(t))

    // The access and the gallery are read again each time the app comes back (Android's settings may have changed).
    LifecycleResumeEffect(Unit) {
        vm.refreshMedia()
        onPauseOrDispose { }
    }
    // The first time the tab shows, Android's dialog asks for the media. Saved across a recreated activity (rotation,
    // dark mode) so a second dialog is not stacked on the pending one before « asked » is stored.
    var autoRequested by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        vm.refreshMedia()
        if (!autoRequested && ASKED_MEDIA !in asked && vm.mediaAccess.value.values.all { it == MediaAccess.None }) {
            autoRequested = true
            request()
        }
    }
    // Clears the dock (64 + 24 + 16) and, while something plays, the mini-player above it (64 + 12).
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + if (player != null) 200.dp else 124.dp

    Column(Modifier.fillMaxSize()) {
        StatusBarSpace()
        DeviceTopBar(
            title = device.name,
            subtitle = S(R.string.media_subtitle),
            onBack = { vm.back() },
            trailingIcon = Sym.Search,
            onTrailing = { vm.open(Page.Search) },
        )
        SegmentedControl(
            options = listOf(
                Segment(MediaType.Photo, S(R.string.media_tab_photos), Sym.Image),
                Segment(MediaType.Video, S(R.string.media_tab_videos), Sym.Movie),
                Segment(MediaType.Audio, S(R.string.media_tab_music), Sym.MusicNote),
            ),
            selected = type,
            onSelect = { type = it },
            modifier = Modifier.padding(start = 16.dp, top = 4.dp, end = 16.dp).fillMaxWidth(),
            selectedColor = accent.accent,
            onSelectedColor = accent.onAccent,
        )
        AnimatedContent(
            targetState = type,
            modifier = Modifier.weight(1f),
            transitionSpec = {
                (fadeIn(tween(220, 60, Motion.Emphasized)) + slideInVertically(tween(320, easing = Motion.Emphasized)) { it / 24 })
                    .togetherWith(fadeOut(tween(90)))
            },
            label = "mediaType",
        ) { t ->
            val items = media.filter { it.type == t }
            val a = access[t] ?: MediaAccess.None
            when {
                a == MediaAccess.None -> MediaStateBox(bottom) {
                    val isBlocked = blocked(t)
                    EmptyState(
                        icon = Sym.PhotoLibrary,
                        title = S(R.string.media_access_title),
                        body = S(
                            when {
                                !isBlocked -> R.string.media_access_body
                                // Before Android 13 the one permission is « Fichiers et contenus multimédias ».
                                Build.VERSION.SDK_INT < 33 -> R.string.media_access_denied_body_storage
                                else -> R.string.media_access_denied_body
                            },
                        ),
                        primary = {
                            PillButton(
                                S(if (isBlocked) R.string.media_access_open_settings else R.string.media_access_allow),
                                { if (isBlocked) context.openAppSettings() else request() },
                                icon = if (isBlocked) Sym.Settings else Sym.PhotoLibrary,
                            )
                        },
                    )
                }
                items.isEmpty() -> MediaStateBox(bottom) {
                    EmptyState(
                        icon = t.glyph,
                        title = S(
                            when (t) {
                                MediaType.Photo -> R.string.media_empty_title_photos
                                MediaType.Video -> R.string.media_empty_title_videos
                                MediaType.Audio -> R.string.media_empty_title_music
                            },
                        ),
                        body = S(R.string.media_empty_body),
                    )
                }
                else -> MediaList(
                    items = items,
                    type = t,
                    bottom = bottom,
                    partial = a == MediaAccess.Partial,
                    onChangeSelection = { request() },
                    onPlay = {
                        // Casting a file needs the protocols (later versions): say so rather than pretend.
                        if (vm.play(it, device.id)) haptics.confirm() else toaster.show(unavailable)
                    },
                )
            }
        }
    }
}

/** A state of the tab (no access, nothing of this kind), centred above the dock and scrolling on small screens. */
@Composable
private fun MediaStateBox(bottom: Dp, content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val min = maxHeight
        Box(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = min).padding(top = 16.dp, bottom = bottom),
            contentAlignment = Alignment.Center,
        ) { content() }
    }
}

/**
 * One scrolling grid: a header per section, then 3 square tiles per row (photos, videos) or one row per song. With
 * [partial] access (Android 14), a line on top says only the picked items show, with a way to change them.
 */
@Composable
private fun MediaList(
    items: List<MediaItem>,
    type: MediaType,
    bottom: Dp,
    partial: Boolean,
    onChangeSelection: () -> Unit,
    onPlay: (MediaItem) -> Unit,
) {
    val play = onPlay
    val sections = items.groupBy { it.section }
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = bottom),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (partial && type != MediaType.Audio) {
            item(key = "partial:$type", span = { GridItemSpan(maxLineSpan) }, contentType = "partial") {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(S(R.string.media_access_partial), Modifier.weight(1f).padding(start = 4.dp), style = Txt.supporting, color = cs.onSurfaceVariant)
                    SmallTextButton(S(R.string.media_access_partial_change), onChangeSelection, color = AllcastTheme.accent.accent)
                }
            }
        }
        var first = true
        sections.forEach { (title, list) ->
            val top = if (first) 0.dp else 6.dp
            first = false
            item(key = "h:$type:$title", span = { GridItemSpan(maxLineSpan) }, contentType = "header") {
                MediaSectionHeader(title, countLabel(type, list.size), Modifier.padding(top = top, bottom = 6.dp))
            }
            if (type == MediaType.Audio) {
                itemsIndexed(list, key = { _, it -> it.id }, span = { _, _ -> GridItemSpan(maxLineSpan) }, contentType = { _, _ -> "row" }) { i, item ->
                    TrackRow(item, i, list.size) { play(item) }
                }
            } else {
                itemsIndexed(list, key = { _, it -> it.id }, contentType = { _, _ -> "tile" }) { _, item ->
                    MediaTile(item) { play(item) }
                }
            }
        }
    }
}

/** Permission group recorded in AppSettings.askedPermissions once the media were requested. */
private const val ASKED_MEDIA = "media"

/** The permission that backs [type] (one for all before Android 13). */
private fun permissionOf(type: MediaType): String = when {
    Build.VERSION.SDK_INT < 33 -> Manifest.permission.READ_EXTERNAL_STORAGE
    type == MediaType.Photo -> Manifest.permission.READ_MEDIA_IMAGES
    type == MediaType.Video -> Manifest.permission.READ_MEDIA_VIDEO
    else -> Manifest.permission.READ_MEDIA_AUDIO
}

private val MediaType.glyph: String
    get() = when (this) {
        MediaType.Photo -> Sym.Image
        MediaType.Video -> Sym.Movie
        MediaType.Audio -> Sym.MusicNote
    }

private fun countLabel(type: MediaType, n: Int): String = when (type) {
    MediaType.Photo -> P(R.plurals.media_count_photos, n, n)
    MediaType.Video -> P(R.plurals.media_count_videos, n, n)
    MediaType.Audio -> P(R.plurals.media_count_tracks, n, n)
}

/** Section title in the accent (RF 14/20 600) and its count (RF 12/16) at the end, padding 0 × 4. */
@Composable
private fun MediaSectionHeader(title: String, count: String, modifier: Modifier = Modifier) {
    SectionHeader(
        title,
        modifier.height(20.dp),
        color = AllcastTheme.accent.accent,
        padding = PaddingValues(horizontal = 4.dp),
        trailing = { Text(count, style = Txt.caption, color = cs.onSurfaceVariant, maxLines = 1) },
    )
}

/** Square r12 tile, cropped picture; videos carry their duration. */
@Composable
private fun MediaTile(item: MediaItem, onClick: () -> Unit) {
    val label = when (item.type) {
        MediaType.Video -> "${item.title}, ${mediaTime(item.durationMs)}"
        else -> "${item.displayTitle()}, ${item.section}"
    }
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp))
            .background(cs.surfaceContainerHigh)
            .semantics(mergeDescendants = true) { contentDescription = label }
            .clickable(onClickLabel = S(R.string.media_cast_action), role = Role.Button, onClick = onClick),
    ) {
        MediaThumb(item, glyphSize = 32.dp)
        if (item.type == MediaType.Video) {
            Row(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .height(20.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(cs.surface.copy(alpha = 0.9f))
                    .padding(start = 4.dp, end = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Symbol(Sym.PlayArrow, size = 14.dp, filled = true, tint = cs.onSurface, description = null)
                Text(mediaTime(item.durationMs), style = Txt.micro, color = cs.onSurface, maxLines = 1)
            }
        }
    }
}

/** A song: segmented row on `surfaceContainerLow` (r24 / 8), 44 r14 sleeve, title, artist and duration. */
@Composable
private fun TrackRow(item: MediaItem, index: Int, count: Int, onClick: () -> Unit) {
    SegmentedListItem(
        index, count,
        inner = 8.dp,
        padding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        onClick = onClick,
    ) {
        Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp))) { MediaThumb(item, glyphSize = 22.dp) }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(item.title, style = Txt.listTitle.box, color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(item.subtitle, style = Txt.supporting.box, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(mediaTime(item.durationMs), style = Txt.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
    }
}
