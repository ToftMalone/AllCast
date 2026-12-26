package com.allcast.ui.media

import com.allcast.cast.PhotoOnTv
import com.allcast.model.FrameArea
import com.allcast.model.MediaItem
import com.allcast.model.PhotoColor
import com.allcast.model.PhotoPoint
import com.allcast.model.PhotoScene
import com.allcast.model.PhotoStroke
import com.allcast.model.PhotoView
import com.allcast.model.TV_ASPECT
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What one finger does on the photo. Two always zoom. */
enum class PhotoTool { Zoom, Pointer, Draw }

/** The page of the photo as it is drawn: each change is a new one, the points added to the last of [strokes] included ([change]). */
data class PhotoBoardState(
    val tool: PhotoTool = PhotoTool.Zoom,
    val color: PhotoColor = PhotoColor.Red,
    val view: PhotoView = PhotoView(),
    val strokes: List<PhotoStroke> = emptyList(),
    val pointer: PhotoPoint? = null,
    /** No more points can be drawn on this photo. */
    val full: Boolean = false,
    val change: Int = 0,
)

/**
 * What the user does with the photo on the TV: the part in sight, the pointer, the drawing. Each change goes to the TV
 * ([send]) for that photo only. In memory only: another photo starts whole and plain, and so does the TV once the page is
 * left ([follow] null). Places given by the finger are on the page's picture: 0 to 1 of its width and height. Main thread.
 */
class PhotoBoard(private val scope: CoroutineScope, private val send: (PhotoScene?) -> Unit) {
    private val _state = MutableStateFlow(PhotoBoardState())
    val state: StateFlow<PhotoBoardState> = _state.asStateFlow()

    /** The photo it is for, null once the page is left. */
    var item: MediaItem? = null
        private set
    private var place = FrameArea.FULL
    private var points = 0
    private var stroke: PhotoStroke? = null
    private var gone: Job? = null

    /** The page shows [photo]; null: it is left. The tool and the colour stay from one photo to the next. */
    fun follow(photo: PhotoOnTv?) {
        if (photo == null) {
            if (item == null) return
            clear()
            item = null
            _state.value = PhotoBoardState()
            send(null)
            return
        }
        place = photo.place
        // The TV keeps the plain photo: so does the page.
        if (photo.refused && photo.item.sameFile(item)) {
            clear()
            return change { PhotoBoardState(tool = it.tool, color = it.color) }
        }
        // The same photo, maybe in a new capture that knows nothing of it.
        if (photo.item.sameFile(item)) return send(_state.value.let { PhotoScene(photo.item, it.view, it.strokes, it.pointer) })
        clear()
        item = photo.item
        change { PhotoBoardState(tool = it.tool, color = it.color) }
    }

    private fun clear() {
        gone?.cancel()
        stroke = null
        points = 0
    }

    private fun change(block: (PhotoBoardState) -> PhotoBoardState) {
        val on = item ?: return
        val s = block(_state.value).copy(change = _state.value.change + 1)
        _state.value = s
        send(PhotoScene(on, s.view, s.strokes, s.pointer))
    }

    fun use(tool: PhotoTool) {
        stopPointing(now = true)
        change { it.copy(tool = tool) }
    }

    fun use(color: PhotoColor) = change { it.copy(color = color) }

    // Zoom.

    fun move(fromX: Float, fromY: Float, toX: Float, toY: Float, factor: Float = 1f) =
        see(_state.value.view.moved(place, fromX, fromY, toX, toY, factor))

    /** Zoomed to [zoom] from the view [from], what is at ([x], [y]) staying there. */
    fun zoom(from: PhotoView, zoom: Float, x: Float = 0.5f, y: Float = 0.5f) = see(from.zoomedTo(place, zoom, x, y))

    /** A hair more than the whole photo is the whole photo. */
    fun settle() { if (_state.value.view.zoom < 1.05f) see(PhotoView().zoomedTo(place, 1f)) }

    private fun see(view: PhotoView) { if (view != _state.value.view) change { it.copy(view = view) } }

    // Pointer.

    fun point(x: Float, y: Float) {
        gone?.cancel()
        change { it.copy(pointer = it.view.at(x, y)) }
    }

    /** The finger left: the dot goes shortly after, or [now]. */
    fun stopPointing(now: Boolean = false) {
        gone?.cancel()
        if (_state.value.pointer == null) return
        if (now) return change { it.copy(pointer = null) }
        gone = scope.launch {
            delay(POINTER_STAYS_MS)
            change { it.copy(pointer = null) }
        }
    }

    // Drawing.

    fun startStroke(x: Float, y: Float) {
        endStroke()
        if (points >= MOST_POINTS || item == null) return
        val s = _state.value
        val at = s.view.at(x, y)
        // As thick under the finger whatever the zoom; then it follows the photo.
        val new = PhotoStroke(s.color, STROKE_RADIUS / s.view.zoom).also { it.add(at.x, at.y) }
        stroke = new
        points++
        change { it.copy(strokes = it.strokes + new, full = points >= MOST_POINTS) }
    }

    fun extendStroke(x: Float, y: Float) {
        val s = stroke ?: return
        val at = _state.value.view.at(x, y)
        if (s.gapTo(at.x, at.y) < STROKE_STEP / _state.value.view.zoom) return
        if (points >= MOST_POINTS) return endStroke()
        s.add(at.x, at.y)
        points++
        change { it.copy(full = points >= MOST_POINTS) }
    }

    fun endStroke() { stroke = null }

    /** The stroke under way was no stroke (the first finger of two). */
    fun dropStroke() { if (stroke != null) undo() }

    fun undo() {
        val last = _state.value.strokes.lastOrNull() ?: return
        stroke = null
        points -= last.size
        change { it.copy(strokes = it.strokes.dropLast(1), full = false) }
    }

    fun eraseAll() {
        if (_state.value.strokes.isEmpty()) return
        stroke = null
        points = 0
        change { it.copy(strokes = emptyList(), full = false) }
    }

    companion object {
        /** How long the pointer stays once the finger left. */
        const val POINTER_STAYS_MS = 300L
        /** Half a stroke's width on the screen, for one 1 high: 17 pixels in all on a 1080p TV. */
        const val STROKE_RADIUS = 0.008f
        /** The least between two points of a stroke. */
        private const val STROKE_STEP = 0.004f
        /** What a phone draws for each picture without a thought. */
        const val MOST_POINTS = 8_000
    }
}

/** The fingers on the photo, told apart: what each one does goes to [board]. Without Android. */
class PhotoTouch(private val board: PhotoBoard, private val onDoubleTap: (x: Float, y: Float) -> Unit) {
    class Finger(val id: Long, val x: Float, val y: Float)

    private var last: List<Finger> = emptyList()
    private var downAt = 0L
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    /** Two fingers were down since the first one came: what is left of the gesture is not a stroke, nor a tap. */
    private var several = false
    private var tapAt = -1_000L
    private var tapX = 0f
    private var tapY = 0f

    private val tool get() = board.state.value.tool

    /** The [fingers] down now, at [timeMs]. */
    fun update(fingers: List<Finger>, timeMs: Long) {
        val before = last
        last = fingers
        if (fingers.isEmpty()) {
            if (before.isNotEmpty()) end(timeMs)
            return
        }
        if (before.isEmpty()) {
            begin(fingers[0], timeMs)
            if (fingers.size == 1) return
        }
        if (fingers.size > 1 && !several) {
            several = true
            board.stopPointing(now = true)
            // A finger that comes right after the first: the first one was not drawing.
            if (timeMs - downAt < SECOND_FINGER_MS) board.dropStroke() else board.endStroke()
        }
        // One more or one less finger: what they do starts from where they are.
        val same = before.size == fingers.size && before.indices.all { before[it].id == fingers[it].id }
        if (several) {
            if (same && (fingers.size > 1 || tool == PhotoTool.Zoom)) follow(before, fingers)
            return
        }
        val f = fingers[0]
        if (!moved && gap(f.x - downX, f.y - downY) > SLOP) moved = true
        when (tool) {
            PhotoTool.Zoom -> if (moved && same) board.move(before[0].x, before[0].y, f.x, f.y)
            PhotoTool.Pointer -> board.point(f.x, f.y)
            PhotoTool.Draw -> board.extendStroke(f.x, f.y)
        }
    }

    /** The fingers no longer count (the page is left, the cast paused). */
    fun cancel() {
        last = emptyList()
        board.endStroke()
        board.stopPointing()
    }

    private fun begin(f: Finger, timeMs: Long) {
        downAt = timeMs
        downX = f.x
        downY = f.y
        moved = false
        several = false
        when (tool) {
            PhotoTool.Zoom -> Unit
            PhotoTool.Pointer -> board.point(f.x, f.y)
            PhotoTool.Draw -> board.startStroke(f.x, f.y)
        }
    }

    private fun end(timeMs: Long) {
        board.endStroke()
        board.stopPointing()
        board.settle()
        if (tool != PhotoTool.Zoom || several || moved || timeMs - downAt > TAP_MS) return
        if (downAt - tapAt < DOUBLE_TAP_MS && gap(downX - tapX, downY - tapY) < TAPS_APART) {
            tapAt = -1_000L
            onDoubleTap(downX, downY)
        } else {
            tapAt = timeMs
            tapX = downX
            tapY = downY
        }
    }

    private fun follow(a: List<Finger>, b: List<Finger>) {
        val ax = middle(a) { it.x }; val ay = middle(a) { it.y }
        val bx = middle(b) { it.x }; val by = middle(b) { it.y }
        val from = spread(a, ax, ay)
        val to = spread(b, bx, by)
        board.move(ax, ay, bx, by, if (from > LEAST_SPREAD && to > LEAST_SPREAD) to / from else 1f)
    }

    private inline fun middle(f: List<Finger>, of: (Finger) -> Float) = f.sumOf { of(it).toDouble() }.toFloat() / f.size
    private fun spread(f: List<Finger>, x: Float, y: Float) = f.sumOf { gap(it.x - x, it.y - y).toDouble() }.toFloat() / f.size

    /** A length on the page's picture, for one 1 high. */
    private fun gap(dx: Float, dy: Float) = hypot(dx * TV_ASPECT, dy)

    companion object {
        private const val SLOP = 0.035f
        private const val LEAST_SPREAD = 0.02f
        private const val SECOND_FINGER_MS = 250L
        private const val TAP_MS = 250L
        private const val DOUBLE_TAP_MS = 300L
        private const val TAPS_APART = 0.2f
    }
}
