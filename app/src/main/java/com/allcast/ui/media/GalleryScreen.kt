package com.allcast.ui.media

import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.data.MediaRepository
import com.allcast.model.HelpTopic
import com.allcast.model.MediaItem
import com.allcast.model.MediaOnTv
import com.allcast.model.MediaType
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
import com.allcast.share.mediaNeighbour
import com.allcast.ui.components.CircularSpinner
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.EmptyState
import com.allcast.ui.components.PillButton
import com.allcast.ui.components.SectionHeader
import com.allcast.ui.components.SmallTextButton
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.help.HelpLink
import com.allcast.ui.onboarding.openAppSettings
import com.allcast.ui.share.ShareLine
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.P
import com.allcast.util.S
import com.allcast.util.mediaTime
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * « Photos et vidéos » during a cast of them (ScreenSource.Media): the phone's gallery by day; a tap puts a photo or
 * video on the TV, which keeps the last one while the user looks for another; the bar at the bottom ([MediaBar]) says
 * what is on the TV and moves through the gallery. The top bar's button opens the cast's page (stop, volume, quality).
 * Access to the photos is asked here, when the page first opens, never before.
 */
@Composable
fun GalleryScreen(vm: MainViewModel) {
    val current by vm.session.collectAsStateWithLifecycle()
    val connecting by vm.connect.collectAsStateWithLifecycle()
    // The last state stays drawn while the page closes after « Arrêter ».
    var last by remember { mutableStateOf(current) }
    current?.let { last = it }
    val over = current == null && connecting == null
    LaunchedEffect(over) { if (over && vm.nav.value.page == Page.Gallery) vm.home() }
    val session = last ?: return
    vm.devices.collectAsStateWithLifecycle().value
    BackHandler(enabled = current != null) { vm.leaveCastPage() }
    // The accent is the cast's own protocol's, whatever the device's first one is.
    ProvideAccent(session.protocol) {
        CompositionLocalProvider(LocalThumbnails provides vm.thumbnails) { GalleryPage(vm, session, over) }
    }
}

@Composable
private fun GalleryPage(vm: MainViewModel, session: ScreenSession, over: Boolean) {
    val haptics = AllcastTheme.haptics
    val gallery by vm.gallery.collectAsStateWithLifecycle()
    val media by vm.mediaOnTv.collectAsStateWithLifecycle()
    val delayed by vm.mediaUnderWay.collectAsStateWithLifecycle()
    val lost = session.status == SessionStatus.Lost
    // What another app shared: Allcast was given the right to read it, the gallery's permission has nothing to do with it.
    val shareNow by vm.share.collectAsStateWithLifecycle()
    // It goes with its cast: the page that closes keeps it, rather than ask for the gallery's permission as it leaves.
    var share by remember { mutableStateOf(shareNow) }
    if (!over) share = shareNow
    val whole by vm.wholeGallery.collectAsStateWithLifecycle()
    val shared = share?.takeIf { !whole }?.items
    // Still being read: it needs no permission either.
    val reading by vm.shareReading.collectAsStateWithLifecycle()
    val waiting = reading && share == null && !over
    val access = if (shared == null && !waiting) rememberGalleryAccess(vm, gallery) else null

    // The access and the gallery are read again each time the page comes to the front (Android's settings may have
    // changed), and as long as it is there, when the phone's photos and videos change.
    LifecycleResumeEffect(Unit) {
        vm.watchGallery(true)
        onPauseOrDispose { vm.watchGallery(false) }
    }

    // The last one asked for, before the capture says so.
    val wanted by vm.mediaWanted.collectAsStateWithLifecycle()
    val asked = if (media == null) null else wanted ?: media?.asked
    // Where « Précédent » or « Suivant » went: the grid then follows, never after a tap in it.
    var follow by remember { mutableStateOf<Follow?>(null) }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))) {
        StatusBarSpace()
        DeviceTopBar(
            title = vm.device(session.deviceId)?.name.orEmpty(),
            subtitle = S(
                when (session.status) {
                    SessionStatus.Paused -> R.string.castflow_casting_title_paused
                    SessionStatus.Lost -> R.string.session_lost_title
                    else -> R.string.castflow_casting_title
                },
            ),
            onBack = { vm.leaveCastPage() },
            trailingIcon = Sym.Cast,
            trailingLabel = S(R.string.castflow_view_cast),
            onTrailing = { haptics.tick(); vm.open(Page.Session) },
            subtitleLive = true,
        )
        share?.let { ShareLine(it, whole) { on -> haptics.tick(); vm.showWholeGallery(on) } }
        Box(Modifier.fillMaxWidth().weight(1f)) {
            if (waiting) StateBox { CircularSpinner(32.dp, AllcastTheme.accent.accent) }
            else if (access == null) key(shared?.firstOrNull()?.id) { MediaGrid(
                shared.orEmpty(), null, media, asked, delayed, lost, session.status == SessionStatus.Paused, follow,
                onAccess = {},
                onShow = { haptics.confirm(); vm.showMedia(it) },
                onHelp = vm::openHelp,
                shared = true,
            ) } else when (accessStep(gallery, access.pending, access.refusedForGood)) {
                AccessStep.Pending -> Unit
                AccessStep.Ask -> StateBox { AccessState(false, access.ask) }
                AccessStep.Refused -> StateBox { AccessState(true, access.ask) }
                AccessStep.Open -> when {
                    !gallery.loaded -> StateBox { CircularSpinner(32.dp, AllcastTheme.accent.accent) }
                    gallery.items.isEmpty() -> NothingToShow(accessLimit(gallery), access.ask, vm::openHelp)
                    else -> MediaGrid(
                        gallery.items, accessLimit(gallery), media, asked, delayed, lost, session.status == SessionStatus.Paused, follow,
                        // Android's settings when it no longer asks; else its dialog, which offers to pick more.
                        onAccess = access.ask,
                        onShow = { haptics.confirm(); vm.showMedia(it) },
                        onHelp = vm::openHelp,
                    )
                }
            }
        }
        MediaBar(
            session, media, delayed,
            hasPrevious = mediaNeighbour(share?.items.orEmpty(), gallery.items, asked, older = false) != null,
            hasNext = mediaNeighbour(share?.items.orEmpty(), gallery.items, asked, older = true) != null,
            onPrevious = { haptics.tick(); vm.previousMedia()?.let { follow = Follow(it) } },
            onNext = { haptics.tick(); vm.nextMedia()?.let { follow = Follow(it) } },
            onTogglePlay = { haptics.tick(); vm.toggleMediaPlay() },
            onSeek = vm::seekMedia,
            onResume = { haptics.tick(); vm.togglePause() },
            onReconnect = { vm.reconnect() },
            onOpenPhoto = { haptics.tick(); vm.open(Page.Photo) },
        )
    }
}

/** Android's permission to see the photos and videos, as the page asks for it. */
private class GalleryAccess(val pending: Boolean, val refusedForGood: Boolean, val ask: () -> Unit)

@Composable
private fun rememberGalleryAccess(vm: MainViewModel, gallery: GalleryState): GalleryAccess {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val asked = AllcastTheme.settings.askedPermissions
    fun rationale() = activity != null && MediaRepository.permissions().any { activity.shouldShowRequestPermissionRationale(it) }
    // Kept across a recreated activity (rotation, dark mode) while Android's dialog is up: no second one over it, and
    // nothing says « refused » behind it.
    var pending by rememberSaveable { mutableStateOf(false) }
    var requested by rememberSaveable { mutableStateOf(false) }
    var rationaleBefore by rememberSaveable { mutableStateOf(false) }
    var requestedAt by rememberSaveable { mutableLongStateOf(0L) }
    var forGood by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        pending = false
        // Empty: Android dropped the request without an answer (the activity went away); it does not count as asked.
        if (result.isNotEmpty()) {
            val rationaleAfter = rationale()
            forGood = result.values.none { it } &&
                refusedForGood(REFUSED_MEDIA in asked, rationaleBefore, rationaleAfter, SystemClock.elapsedRealtime() - requestedAt)
            vm.updateSettings {
                markAsked(ASKED_MEDIA)
                if (rationaleAfter) markAsked(REFUSED_MEDIA)
            }
        }
        vm.refreshGallery()
    }
    fun request() {
        rationaleBefore = rationale()
        requestedAt = SystemClock.elapsedRealtime()
        pending = true
        requested = true
        runCatching { launcher.launch(MediaRepository.permissions()) }.onFailure { pending = false }
    }
    LaunchedEffect(Unit) {
        vm.refreshGallery()
        if (!requested && asksAtOnce(ASKED_MEDIA in asked, vm.gallery.value)) request()
    }
    // About to ask: neither the button nor « refused » flashes before Android's dialog.
    val soon = !requested && asksAtOnce(ASKED_MEDIA in asked, gallery)
    return GalleryAccess(pending || soon, forGood) { if (forGood) context.openAppSettings() else request() }
}

/** A state of the page (no access, nothing to show, loading), centred above the bar and scrolling on small screens. */
@Composable
private fun StateBox(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val min = maxHeight
        Box(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = min).padding(vertical = 16.dp),
            contentAlignment = Alignment.Center,
        ) { content() }
    }
}

@Composable
private fun AccessState(refused: Boolean, onAsk: () -> Unit) {
    val accent = AllcastTheme.accent
    EmptyState(
        icon = Sym.PhotoLibrary,
        title = S(R.string.media_access_title),
        body = S(
            when {
                !refused -> R.string.media_access_body
                // Before Android 13 the one permission is « Fichiers et contenus multimédias ».
                Build.VERSION.SDK_INT < 33 -> R.string.media_access_denied_body_storage
                else -> R.string.media_access_denied_body
            },
        ),
        primary = {
            PillButton(
                S(if (refused) R.string.media_access_open_settings else R.string.media_access_allow),
                onAsk,
                icon = if (refused) Sym.Settings else Sym.PhotoLibrary,
                bg = accent.accent, fg = accent.onAccent,
            )
        },
    )
}

/** Nothing to choose from: the centred state, under what Allcast may not see when Android limits it. */
@Composable
private fun NothingToShow(limit: AccessLimit?, onAccess: () -> Unit, onHelp: (HelpTopic) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        // Where the grid has it.
        if (limit != null) Box(Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp)) { AccessLine(limit, onAccess) }
        Box(Modifier.weight(1f)) {
            StateBox {
                EmptyState(
                    Sym.PhotoLibrary, S(R.string.media_empty_title), S(R.string.media_only_phone),
                    secondary = { MediaHelpLink(onHelp) },
                )
            }
        }
    }
}

/** A move of « Précédent » or « Suivant » to [item]: each one is new, even to the same item. */
private class Follow(val item: MediaItem)

/** The gallery: a header per section, then three square tiles a row, and at the end which photos it can show, with Help's link. */
@Composable
private fun MediaGrid(
    items: List<MediaItem>,
    limit: AccessLimit?,
    media: MediaOnTv?,
    asked: MediaItem?,
    delayed: Boolean,
    lost: Boolean,
    paused: Boolean,
    follow: Follow?,
    onAccess: () -> Unit,
    onShow: (MediaItem) -> Unit,
    onHelp: (HelpTopic) -> Unit,
    /** Another app's share: its own order, no days, nothing said of the phone's gallery. */
    shared: Boolean = false,
) {
    val words = rememberMediaWords()
    val entries = remember(items, limit) { if (shared) items.map(GalleryEntry::Tile) else galleryEntries(items, limit) }
    // It opens on what the TV shows, the row above it in sight.
    val state = rememberLazyGridState(remember { (entries.indexOf(asked) - COLUMNS).coerceAtLeast(0) })
    // « Précédent » or « Suivant » went out of sight: the grid goes after it, unless the user is scrolling.
    // A move made before this grid was there is where it opened.
    val before = remember { follow }
    LaunchedEffect(follow) {
        if (follow == null || follow === before) return@LaunchedEffect
        val i = entries.indexOf(follow.item)
        val visible = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == i }?.let {
            it.offset.y >= state.layoutInfo.viewportStartOffset && it.offset.y + it.size.height <= state.layoutInfo.viewportEndOffset
        } ?: false
        if (i >= 0 && !visible && !state.isScrollInProgress) state.animateScrollToItem((i - COLUMNS).coerceAtLeast(0))
    }
    Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(COLUMNS),
            state = state,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            itemsIndexed(
                entries,
                // The first keeps one key, whatever it is: the grid holds its place by the key of the first one in
                // sight, so at its top it stays there, and a new day's section shows instead of coming in above it.
                key = { i, e -> if (i == 0) "top" else e.key },
                span = { _, e -> GridItemSpan(if (e is GalleryEntry.Tile) 1 else maxLineSpan) },
                contentType = { _, e -> e::class },
            ) { _, e ->
                when (e) {
                    is GalleryEntry.Access -> AccessLine(e.limit, onAccess)
                    is GalleryEntry.Header -> SectionHeader(
                        e.title,
                        Modifier.padding(top = 6.dp, bottom = 6.dp),
                        color = AllcastTheme.accent.accent,
                        padding = PaddingValues(horizontal = 4.dp),
                        trailing = { Text(P(R.plurals.media_count_items, e.count, e.count), style = Txt.caption, color = cs.onSurfaceVariant, maxLines = 1) },
                    )
                    is GalleryEntry.Tile -> MediaTile(e.item, words, media.stateOf(e.item, delayed, lost, paused), enabled = !lost) { onShow(e.item) }
                    GalleryEntry.OnlyPhone -> Column(
                        Modifier.fillMaxWidth().padding(start = 16.dp, top = 16.dp, end = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(S(R.string.media_only_phone), style = Txt.supporting, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
                        MediaHelpLink(onHelp)
                    }
                }
            }
        }
        if (items.size > SCROLLER_FROM) DateScroller(state, entries)
    }
}

private const val COLUMNS = 3

/** The scroll handle comes with galleries of several screens. */
private const val SCROLLER_FROM = 60

private val GalleryEntry.key: String
    get() = when (this) {
        is GalleryEntry.Access -> "access"
        is GalleryEntry.Header -> "h:$title"
        is GalleryEntry.Tile -> "${item.type}:${item.id}"
        GalleryEntry.OnlyPhone -> "end"
    }

/** « Comment ça marche »: Help's topic on photos and videos. */
@Composable
private fun MediaHelpLink(onHelp: (HelpTopic) -> Unit) =
    HelpLink(S(R.string.help_link_media), HelpTopic.Media, onHelp, color = AllcastTheme.accent.accent)

/** What Allcast may not see here, and the way to show it more. */
@Composable
private fun AccessLine(limit: AccessLimit, onChange: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            S(
                when (limit) {
                    AccessLimit.Partial -> R.string.media_access_partial
                    AccessLimit.NoPhotos -> R.string.media_access_no_photos
                    AccessLimit.NoVideos -> R.string.media_access_no_videos
                },
            ),
            Modifier.weight(1f).padding(start = 4.dp),
            style = Txt.supporting, color = cs.onSurfaceVariant,
        )
        SmallTextButton(
            S(if (limit == AccessLimit.Partial) R.string.media_access_partial_change else R.string.media_access_allow),
            onChange, color = AllcastTheme.accent.accent,
        )
    }
}

/**
 * Square r12 tile, the picture cropped to fill; a video carries its length. On the TV, it is ringed in the protocol's
 * accent and says so; chosen and not there yet, it turns.
 */
@Composable
private fun MediaTile(item: MediaItem, words: MediaWords, where: ItemState, enabled: Boolean, onClick: () -> Unit) {
    val accent = AllcastTheme.accent
    val shape = RoundedCornerShape(12.dp)
    val onTv = where != ItemState.None && where != ItemState.Loading
    val label = words.spoken(
        item,
        when (where) {
            ItemState.None -> null
            ItemState.Loading -> S(R.string.media_loading)
            ItemState.Sent -> S(R.string.media_sent_delayed)
            ItemState.OnTv -> S(R.string.media_on_tv)
            ItemState.Paused -> S(R.string.tvcard_paused_title)
        },
    )
    val action = S(R.string.media_show_action)
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .alpha(if (enabled) 1f else 0.38f)
            .clip(shape)
            .background(cs.surfaceContainerHigh)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                onClick(action, null)
            }
            .selectable(onTv, enabled = enabled, role = Role.Button, onClick = onClick)
            .then(if (onTv) Modifier.border(4.dp, accent.accent, shape) else Modifier),
    ) {
        // Behind the ring.
        Box(Modifier.matchParentSize().then(if (onTv) Modifier.padding(4.dp).clip(RoundedCornerShape(8.dp)) else Modifier)) {
            MediaThumb(item, glyphSize = 32.dp)
        }
        if (onTv) Badge(
            S(
                when (where) {
                    ItemState.Sent -> R.string.media_sent
                    ItemState.Paused -> R.string.tvcard_paused_title
                    else -> R.string.media_on_tv
                },
            ),
            if (where == ItemState.Paused) Sym.Pause else Sym.Tv,
            accent.accent, accent.onAccent, Modifier.align(Alignment.TopStart),
        )
        if (item.type == MediaType.Video) Badge(
            if (item.durationMs > 0 || !item.shared) mediaTime(item.durationMs) else S(R.string.share_video_badge), Sym.PlayArrow, cs.surface.copy(alpha = 0.9f), cs.onSurface, Modifier.align(Alignment.BottomEnd),
        )
        if (where == ItemState.Loading) Box(
            Modifier.align(Alignment.Center).size(48.dp).clip(CircleShape).background(cs.surface.copy(alpha = 0.9f)),
            contentAlignment = Alignment.Center,
        ) { CircularSpinner(28.dp, accent.accent) }
    }
}

/** The tiles' small pill: a glyph and a word on [bg]. */
@Composable
private fun Badge(text: String, icon: String, bg: androidx.compose.ui.graphics.Color, fg: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    Row(
        modifier.padding(8.dp).heightIn(min = 20.dp).clip(RoundedCornerShape(10.dp)).background(bg).padding(start = 4.dp, end = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Symbol(icon, size = 14.dp, filled = icon != Sym.Tv, tint = fg, description = null)
        Text(text, style = Txt.tag, color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The handle at the end of a long gallery: dragged, it runs through the dates and shows the one it is at. Drawn only:
 * TalkBack moves by headings and pages in the grid itself.
 */
@Composable
private fun BoxScope.DateScroller(state: LazyGridState, entries: List<GalleryEntry>) {
    val accent = AllcastTheme.accent
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.align(Alignment.CenterEnd).fillMaxSize().clearAndSetSemantics { }) {
        val run = with(density) { (maxHeight - HANDLE).toPx() }.coerceAtLeast(1f)
        var dragged by remember { mutableStateOf<Float?>(null) }
        var from by remember { mutableFloatStateOf(0f) }
        val scrolled by remember(state, entries) {
            derivedStateOf {
                val visible = state.layoutInfo.visibleItemsInfo.size
                if (!state.canScrollForward) 1f
                else (state.firstVisibleItemIndex.toFloat() / (entries.size - visible).coerceAtLeast(1)).coerceIn(0f, 1f)
            }
        }
        val y = ((dragged ?: scrolled) * run).roundToInt()
        val shown by animateFloatAsState(if (dragged != null || state.isScrollInProgress) 1f else 0.6f, label = "handle")
        val drag = rememberDraggableState { dy ->
            from = (from + dy / run).coerceIn(0f, 1f)
            dragged = from
            scope.launch { state.scrollToItem((from * entries.lastIndex).roundToInt()) }
        }
        if (dragged != null) entries.sectionAt((from * entries.lastIndex).roundToInt())?.let { section ->
            Text(
                section,
                Modifier
                    .align(Alignment.TopEnd)
                    .offset { IntOffset(0, y) }
                    .padding(top = 6.dp, end = 40.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(accent.container)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                style = Txt.sectionHeader, color = accent.onContainer, maxLines = 1,
            )
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(0, y) }
                .size(32.dp, HANDLE)
                .draggable(
                    drag, Orientation.Vertical,
                    onDragStarted = { from = scrolled; dragged = from },
                    onDragStopped = { dragged = null },
                ),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Box(Modifier.padding(end = 4.dp).size(6.dp, HANDLE - 8.dp).alpha(shown).clip(CircleShape).background(accent.accent))
        }
    }
}

private val HANDLE = 56.dp

/** Permission group recorded in AppSettings.askedPermissions once Android's dialog was answered. */
private const val ASKED_MEDIA = "media"

/** Recorded there once it was refused in that dialog, and not merely closed ([refusedForGood]). */
private const val REFUSED_MEDIA = "media-refused"
