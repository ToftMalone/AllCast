package com.allcast.ui.media

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.scale
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allcast.MainViewModel
import com.allcast.Page
import com.allcast.R
import com.allcast.cast.PhotoDetail
import com.allcast.cast.PhotoOnTv
import com.allcast.model.FrameArea
import com.allcast.model.MediaType
import com.allcast.model.PhotoColor
import com.allcast.model.PhotoScene
import com.allcast.model.PhotoStroke
import com.allcast.model.PhotoView
import com.allcast.model.ScreenSession
import com.allcast.model.SessionStatus
import com.allcast.model.TV_ASPECT
import com.allcast.share.mediaNeighbour
import com.allcast.ui.components.DeviceTopBar
import com.allcast.ui.components.IconCircleButton
import com.allcast.ui.components.Segment
import com.allcast.ui.components.SegmentedControl
import com.allcast.ui.components.StatusBarSpace
import com.allcast.ui.components.Symbol
import com.allcast.ui.components.TintedBanner
import com.allcast.ui.theme.AllcastTheme
import com.allcast.ui.theme.Motion
import com.allcast.ui.theme.ProvideAccent
import com.allcast.ui.theme.Sym
import com.allcast.ui.theme.Txt
import com.allcast.ui.theme.cs
import com.allcast.util.S
import java.util.IdentityHashMap
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The photo on the TV, large and in the shape of the TV's picture (Page.Photo, from the gallery's bar): zoom in it, point
 * at it, draw on it, and the TV follows ([PhotoBoard]). Leaving the page brings the plain photo back on the TV: nothing
 * elsewhere in the app would say that it is zoomed in, nor undo it.
 */
@Composable
fun PhotoScreen(vm: MainViewModel) {
    val current by vm.session.collectAsStateWithLifecycle()
    // The last state stays drawn while the page closes with the cast.
    var last by remember { mutableStateOf(current) }
    current?.let { last = it }
    val connecting by vm.connect.collectAsStateWithLifecycle()
    // Not while the cast starts over (« Se reconnecter »): its connection page is on its way.
    val over = current == null && connecting == null
    LaunchedEffect(over) { if (over && vm.nav.value.page == Page.Photo) vm.home() }
    val session = last ?: return
    BackHandler(enabled = current != null) { vm.leaveCastPage() }
    ProvideAccent(session.protocol) {
        CompositionLocalProvider(LocalThumbnails provides vm.thumbnails) { PhotoPage(vm, session) }
    }
}

@Composable
private fun PhotoPage(vm: MainViewModel, session: ScreenSession) {
    val haptics = AllcastTheme.haptics
    val gallery by vm.gallery.collectAsStateWithLifecycle()
    val media by vm.mediaOnTv.collectAsStateWithLifecycle()
    val wanted by vm.mediaWanted.collectAsStateWithLifecycle()
    val underWay by vm.mediaUnderWay.collectAsStateWithLifecycle()
    val photo by vm.photoOnTv.collectAsStateWithLifecycle()
    // Only photos here: a video has its own controls, in the gallery.
    val photos = remember(gallery.items) { gallery.items.filter { it.type == MediaType.Photo } }
    val share by vm.share.collectAsStateWithLifecycle()
    val shared = remember(share) { share?.items.orEmpty().filter { it.type == MediaType.Photo } }
    val asked = wanted ?: media?.asked
    val refused = photo?.refused == true
    val live = session.status == SessionStatus.Live && !refused
    val scope = rememberCoroutineScope()
    val glide = remember(vm.photoBoard) { Glide(vm.photoBoard, scope) }

    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))) {
        StatusBarSpace()
        DeviceTopBar(
            title = S(R.string.photo_view_title),
            subtitle = vm.device(session.deviceId)?.name.orEmpty(),
            onBack = { vm.leaveCastPage() },
            trailingIcon = null,
        )
        PhotoBoardView(vm.photoBoard, glide, photo, live, Modifier.padding(horizontal = 8.dp))
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (refused) TintedBanner(Sym.Info, S(R.string.photo_view_refused_title), S(R.string.photo_view_refused), cs.primary)
            else {
                Tools(vm.photoBoard, glide, session.delayed, live)
            }
        }
        MediaBar(
            session, media, underWay,
            hasPrevious = mediaNeighbour(shared, photos, asked, older = false) != null,
            hasNext = mediaNeighbour(shared, photos, asked, older = true) != null,
            onPrevious = { haptics.tick(); vm.previousMedia(photosOnly = true) },
            onNext = { haptics.tick(); vm.nextMedia(photosOnly = true) },
            onTogglePlay = {},
            onSeek = {},
            onResume = { haptics.tick(); vm.togglePause() },
            onReconnect = { vm.reconnect() },
        )
    }
}

/** The TV's picture, and the fingers on it. */
@Composable
private fun PhotoBoardView(board: PhotoBoard, glide: Glide, photo: PhotoOnTv?, enabled: Boolean, modifier: Modifier) {
    val haptics = AllcastTheme.haptics
    val words = rememberMediaWords()
    val state by board.state.collectAsStateWithLifecycle()
    val picture = phonePicture(photo?.picture)
    val detail = phoneDetail(photo?.detail)
    val paths = remember(photo?.item) { StrokePaths() }
    val touch = remember(board, glide) {
        PhotoTouch(board) { x, y ->
            haptics.tick()
            glide.to(if (board.state.value.view.whole) DOUBLE_TAP_ZOOM else 1f, x, y)
        }
    }
    val label = photo?.let { words.spoken(it.item) } ?: S(R.string.media_loading)
    val zoomed = zoomWords(state.view)
    val pans = listOf(
        S(R.string.photo_view_left) to Offset(1f, 0f), S(R.string.photo_view_right) to Offset(-1f, 0f),
        S(R.string.photo_view_up) to Offset(0f, 1f), S(R.string.photo_view_down) to Offset(0f, -1f),
    )
    Box(
        modifier
            .fillMaxWidth()
            .aspectRatio(TV_ASPECT)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.Black)
            // A stroke that starts at the side is not Android's way back.
            .systemGestureExclusion()
            .semantics {
                contentDescription = label
                stateDescription = zoomed
                if (enabled && !state.view.whole) customActions = pans.map { (name, by) ->
                    CustomAccessibilityAction(name) { board.move(0.5f, 0.5f, 0.5f + by.x * PAN, 0.5f + by.y * PAN); true }
                }
            }
            .pointerInput(touch, enabled) {
                if (!enabled) return@pointerInput
                try {
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = false)
                        first.consume()
                        glide.stop()
                        fun finger(id: Long, at: Offset) = PhotoTouch.Finger(id, at.x / size.width, at.y / size.height)
                        touch.update(listOf(finger(first.id.value, first.position)), first.uptimeMillis)
                        do {
                            // Once for each picture of the phone's screen, however fast the fingers are read.
                            val event = awaitPointerEvent()
                            val time = event.changes.first().uptimeMillis
                            touch.update(event.changes.filter { it.pressed }.map { finger(it.id.value, it.position) }, time)
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                    }
                } finally {
                    touch.cancel()
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val v = state.view
            withTransform({
                translate(-v.left * v.zoom * size.width, -v.top * v.zoom * size.height)
                scale(v.zoom, v.zoom, Offset.Zero)
            }) {
                picture?.let { frame(it, FrameArea.FULL) }
                if (detail != null && !v.whole) frame(detail.image, detail.area)
                paths.draw(this, state.strokes)
            }
            state.pointer?.let { p ->
                val at = Offset((p.x - v.left) * v.zoom * size.width, (p.y - v.top) * v.zoom * size.height)
                drawCircle(Color(PhotoColor.EDGE), PhotoScene.POINTER_EDGE * size.height, at)
                drawCircle(Color.White, PhotoScene.POINTER_RING * size.height, at)
                drawCircle(Color(PhotoColor.Red.argb), PhotoScene.POINTER_RADIUS * size.height, at)
            }
        }
    }
}

/** The page's zooms in a short move (a double tap, the buttons): one at a time, stopped by a finger or another photo. */
private class Glide(private val board: PhotoBoard, private val scope: CoroutineScope) {
    private var move: Job? = null

    /** Where the move under way ends: two quick taps on a button count as two. */
    var target by mutableStateOf<Float?>(null)
        private set

    /** Zooms to [zoom], what is at ([x], [y]) staying there. */
    fun to(zoom: Float, x: Float = 0.5f, y: Float = 0.5f) {
        stop()
        target = zoom
        val photo = board.item
        val from = board.state.value.view
        move = scope.launch {
            // By ratios, so that it goes as fast from 1 to 2 as from 4 to 8.
            animate(0f, 1f, animationSpec = tween(250, easing = Motion.Emphasized)) { t, _ ->
                if (board.item == photo) board.zoom(from, from.zoom * Math.pow((zoom / from.zoom).toDouble(), t.toDouble()).toFloat(), x, y)
            }
            board.settle()
            target = null
        }
    }

    fun stop() {
        move?.cancel()
        target = null
    }
}

private fun DrawScope.frame(image: ImageBitmap, area: FrameArea) {
    withTransform({
        translate(area.left * size.width, area.top * size.height)
        scale(area.width * size.width / image.width, area.height * size.height / image.height, Offset.Zero)
    }) { drawImage(image) }
}

/** The strokes as paths of the page, the points added one by one as they come. */
private class StrokePaths {
    private class Known(val path: Path, var points: Int)

    private val known = IdentityHashMap<PhotoStroke, Known>()

    fun draw(scope: DrawScope, strokes: List<PhotoStroke>) = with(scope) {
        for (s in strokes) {
            val n = s.size
            if (n == 0) continue
            // For the size this page's picture has: it does not change while it shows.
            val k = known.getOrPut(s) { Known(Path().apply { moveTo(s.x(0) * size.width, s.y(0) * size.height) }, 1) }
            while (k.points < n) { k.path.lineTo(s.x(k.points) * size.width, s.y(k.points) * size.height); k.points++ }
            line(s, k, Color(PhotoColor.EDGE), s.radius * (1 + PhotoStroke.EDGE_SHARE))
            line(s, k, Color(s.color.argb), s.radius)
        }
    }

    private fun DrawScope.line(s: PhotoStroke, k: Known, color: Color, radius: Float) {
        val r = radius * size.height
        if (k.points == 1) drawCircle(color, r, Offset(s.x(0) * size.width, s.y(0) * size.height))
        else drawPath(k.path, color, style = Stroke(2 * r, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** [picture] for the phone's screen: a 4K frame would only shimmer there, and weigh four times as much. */
@Composable
private fun phonePicture(picture: Bitmap?): ImageBitmap? =
    if (picture == null) null
    else if (picture.width <= PHONE_WIDTH) remember(picture) { picture.asImageBitmap() }
    else produceState<ImageBitmap?>(null, picture) {
        value = withContext(Dispatchers.Default) {
            runCatching { forPhone(picture) }.getOrNull()
        }
    }.value

private class PhoneDetail(val image: ImageBitmap, val area: FrameArea)

/** The same for the part read in detail: the one before stays, at its own place, until the new one is ready. */
@Composable
private fun phoneDetail(detail: PhotoDetail?): PhoneDetail? {
    if (detail == null) return null
    // As it is when it is small enough: from the first picture on.
    if (detail.picture.width <= PHONE_WIDTH) return remember(detail) { PhoneDetail(detail.picture.asImageBitmap(), detail.area) }
    return produceState<PhoneDetail?>(null, detail) {
        val image = withContext(Dispatchers.Default) { runCatching { forPhone(detail.picture) }.getOrNull() }
        value = image?.let { PhoneDetail(it, detail.area) }
    }.value
}

private fun forPhone(picture: Bitmap): ImageBitmap =
    picture.scale(PHONE_WIDTH, maxOf(1, picture.height * PHONE_WIDTH / picture.width)).asImageBitmap()

/** What a finger does, and what goes with it. */
@Composable
private fun Tools(board: PhotoBoard, glide: Glide, delayed: Boolean, enabled: Boolean) {
    val accent = AllcastTheme.accent
    val haptics = AllcastTheme.haptics
    val state by board.state.collectAsStateWithLifecycle()
    SegmentedControl(
        options = listOfNotNull(
            Segment(PhotoTool.Zoom, S(R.string.photo_view_tool_zoom), Sym.ZoomIn),
            // On a delayed stream it would point 15 seconds late.
            if (delayed) null else Segment(PhotoTool.Pointer, S(R.string.photo_view_tool_pointer), Sym.LaserPointer),
            Segment(PhotoTool.Draw, S(R.string.photo_view_tool_draw), Sym.Draw),
        ),
        selected = state.tool,
        onSelect = board::use,
        equalWidths = false,
        selectedColor = accent.accent,
        onSelectedColor = accent.onAccent,
        label = S(R.string.photo_view_tools),
    )
    when (state.tool) {
        PhotoTool.Zoom -> ZoomButtons(glide, state.view, enabled)
        PhotoTool.Pointer -> Unit
        PhotoTool.Draw -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(5f).selectableGroup()) {
                PhotoColor.entries.forEach { c -> ColorDot(c, c == state.color, Modifier.weight(1f)) { haptics.tick(); board.use(c) } }
            }
            val drawn = state.strokes.isNotEmpty()
            IconCircleButton(
                Sym.Undo, { haptics.tick(); board.undo() }, tint = cs.onSurface, enabled = enabled && drawn,
                label = S(R.string.photo_view_undo),
            )
            IconCircleButton(
                Sym.Delete, { haptics.confirm(); board.eraseAll() }, tint = cs.onSurface, enabled = enabled && drawn,
                label = S(R.string.photo_view_erase),
            )
        }
    }
    if (delayed) TintedBanner(Sym.Timer, S(R.string.photo_view_delay_title), S(R.string.photo_view_delay), accent.accent)
    val hint = S(
        when {
            state.full && state.tool == PhotoTool.Draw -> R.string.photo_view_full
            state.tool == PhotoTool.Zoom -> R.string.photo_view_hint_zoom
            state.tool == PhotoTool.Pointer -> R.string.photo_view_hint_pointer
            else -> R.string.photo_view_hint_draw
        },
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(hint, Modifier.fillMaxWidth(), style = Txt.body, color = cs.onSurface, textAlign = TextAlign.Center)
        Text(S(R.string.photo_view_leaving), Modifier.fillMaxWidth(), style = Txt.supporting, color = cs.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** The zoom without a gesture. */
@Composable
private fun ZoomButtons(glide: Glide, view: PhotoView, enabled: Boolean) {
    val haptics = AllcastTheme.haptics
    fun go(zoom: Float) {
        haptics.tick()
        glide.to(zoom.coerceIn(1f, PhotoView.MAX_ZOOM))
    }
    val at = glide.target ?: view.zoom
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        IconCircleButton(
            Sym.ZoomOut, { go(at / ZOOM_STEP) }, bg = cs.surfaceContainerHigh, tint = cs.onSurface, enabled = enabled && at > 1f,
            label = S(R.string.photo_view_zoom_out),
        )
        Text(
            zoomWords(view), Modifier.heightIn(min = 20.dp).padding(horizontal = 4.dp),
            style = Txt.sectionHeader, color = cs.onSurface, textAlign = TextAlign.Center,
        )
        IconCircleButton(
            Sym.ZoomIn, { go(at * ZOOM_STEP) }, bg = cs.surfaceContainerHigh, tint = cs.onSurface,
            enabled = enabled && at < PhotoView.MAX_ZOOM - 0.01f, label = S(R.string.photo_view_zoom_in),
        )
        IconCircleButton(
            Sym.FitScreen, { go(1f) }, bg = cs.surfaceContainerHigh, tint = cs.onSurface, enabled = enabled && at > 1f,
            label = S(R.string.photo_view_whole),
        )
    }
}

/** « Photo entière », « Zoom × 2,5 ». */
private fun zoomWords(view: PhotoView): String =
    if (view.zoom < 1.05f) S(R.string.photo_view_is_whole)
    else S(R.string.photo_view_level, String.format(Locale.getDefault(), "%.1f", view.zoom))

@Composable
private fun ColorDot(color: PhotoColor, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val name = S(
        when (color) {
            PhotoColor.Red -> R.string.photo_view_red
            PhotoColor.Yellow -> R.string.photo_view_yellow
            PhotoColor.Green -> R.string.photo_view_green
            PhotoColor.Blue -> R.string.photo_view_blue
            PhotoColor.White -> R.string.photo_view_white
        },
    )
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = name },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(if (selected) 36.dp else 28.dp).clip(CircleShape).background(Color(color.argb))
                .border(if (selected) 3.dp else 1.dp, if (selected) cs.onSurface else cs.outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) { if (selected) Symbol(Sym.Check, size = 20.dp, tint = Color(PhotoColor.EDGE), description = null) }
    }
}

private const val DOUBLE_TAP_ZOOM = 2.5f
private const val ZOOM_STEP = 1.5f
/** How far one of TalkBack's moves goes, against the picture. */
private const val PAN = 0.4f
private const val PHONE_WIDTH = 1920
