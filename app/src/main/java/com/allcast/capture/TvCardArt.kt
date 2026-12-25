package com.allcast.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.text.LineBreakConfig
import android.graphics.text.LineBreaker
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import com.allcast.R
import com.allcast.model.TvCard
import com.allcast.ui.components.CookieShape
import com.allcast.ui.theme.NeutralDark
import com.allcast.ui.theme.Sym
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The card the TV shows instead of the phone's screen ([TvCard]), drawn with Android's Canvas (no Compose window: it
 * is made on the capture's thread, for the GL relay). EmptyState's look scaled for the TV's distance: a Cookie 9 with
 * the glyph, a title, a body and « Allcast » (app_title: the debug build’s app_name says « Debug ») at the bottom, always in the Neutral dark scheme (neutral, it does not
 * light up a living room). Laid out on a 1920 × 1080 grid (`u` = 1 there); the footer stays inside a 5 % overscan.
 *
 * It moves ([scene]): the cookie turns and breathes behind its glyph, large shapes barely lighter than the background
 * drift behind it all (plain colours: a gradient would show bands on a TV), and under the user's own pause a light
 * line changes every [LINE_MS]. The other cards have none: a call or a private app is no time for a joke.
 */
object TvCardArt {
    /** The widest picture made: a 4K frame gets a half-size card, which the GL relay scales up (LINEAR). */
    const val MAX_WIDTH = 1920

    /** How long each of the light lines stays. */
    const val LINE_MS = 20_000L

    /** [card] at [ms] for a [width] × [height] frame (at most [MAX_WIDTH] wide, same aspect): opaque ARGB_8888. */
    fun render(context: Context, card: TvCard, width: Int, height: Int, ms: Long = CardMoves.FADE_MS): Bitmap =
        scene(context, card, width, height).compose(ms)

    /** The light lines under [card], one at a time. */
    fun lines(card: TvCard): List<Int> =
        if (card != TvCard.Paused) emptyList()
        else listOf(
            R.string.tvcard_line_snack, R.string.tvcard_line_remote, R.string.tvcard_line_promise,
            R.string.tvcard_line_sofa, R.string.tvcard_line_pizza, R.string.tvcard_line_water,
            R.string.tvcard_line_stretch, R.string.tvcard_line_rest, R.string.tvcard_line_drinks,
        )

    /** [card] in its parts, for a [width] × [height] frame (at most [MAX_WIDTH] wide, same aspect). */
    internal fun scene(context: Context, card: TvCard, width: Int, height: Int): CardScene {
        val fit = min(1f, MAX_WIDTH.toFloat() / width)
        val w = maxOf(16, (width * fit).roundToInt())
        val h = maxOf(16, (height * fit).roundToInt())
        val cs = NeutralDark
        val u = min(w / 1920f, h / 1080f)

        val (titleRes, bodyRes) = texts(card)
        val title = context.getString(titleRes)
        val body = context.getString(bodyRes)
        val titlePaint = text(context, R.font.google_sans_flex, 500, 72 * u, cs.onSurface.toArgb())
        val bodyPaint = text(context, R.font.roboto_flex, 400, 40 * u, cs.onSurfaceVariant.toArgb())
        val titleLayout = layout(title, titlePaint, (1400 * u).roundToInt())
        val bodyLayout = layout(body, bodyPaint, (1200 * u).roundToInt())
        val titleLine = 88 * u
        val bodyLine = 56 * u
        val cookie = 240 * u
        val texts = titleLayout.lineCount * titleLine + 20 * u + bodyLayout.lineCount * bodyLine
        val group = cookie + 56 * u + texts
        val top = (h - group) / 2f
        val cx = w / 2f
        val cookieY = top + cookie / 2f
        val textsTop = top + cookie + 56 * u

        val sprites = ArrayList<CardSprite>()
        // The background: three shapes, each on its own slow round, never leaving a corner of the TV empty for long.
        val far = shape(CookieShape.C9, 1000 * u, cs.surfaceContainerLow.toArgb())
        val near = shape(CookieShape.C7, 720 * u, cs.surfaceContainer.toArgb())
        sprites += CardSprite(far) { t ->
            CardPose(w * (0.16f + 0.10f * CardMoves.wave(t, 53_000)), h * (0.24f + 0.16f * CardMoves.wave(t, 41_000, 0.25f)), degrees = CardMoves.turn(t, 180_000))
        }
        sprites += CardSprite(far) { t ->
            CardPose(w * (0.86f + 0.09f * CardMoves.wave(t, 61_000, 0.4f)), h * (0.80f + 0.16f * CardMoves.wave(t, 47_000)), 1.1f, -CardMoves.turn(t, 210_000))
        }
        sprites += CardSprite(near) { t ->
            CardPose(w * (0.78f + 0.14f * CardMoves.wave(t, 67_000, 0.1f)), h * (0.20f + 0.18f * CardMoves.wave(t, 43_000, 0.6f)), degrees = CardMoves.turn(t, 150_000))
        }

        // The cookie turns and breathes; the glyph at its centre stays upright.
        sprites += CardSprite(shape(CookieShape.C9, cookie, cs.surfaceContainerHighest.toArgb())) { t ->
            CardPose(cx, cookieY, 1f + 0.05f * CardMoves.wave(t, 6_000), CardMoves.turn(t, 45_000))
        }
        val em = 104 * u
        sprites += still(cx, cookieY, 1.5f * em, 1.5f * em) { bw, bh ->
            val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = context.resources.getFont(R.font.material_symbols_rounded)
                fontVariationSettings = "'FILL' 1"
                textSize = em
                textAlign = Paint.Align.CENTER
                color = cs.onSurfaceVariant.toArgb()
            }
            // A Material Symbols glyph fills the em square above the baseline: the baseline goes half an em below the centre.
            drawText(glyph(card), bw / 2f, bh / 2f + em / 2f, glyph)
        }
        sprites += still(cx, textsTop + texts / 2f, 1440 * u, texts) { bw, _ ->
            val y = drawLines(this, titleLayout, title, titlePaint, bw / 2f, 0f, titleLine) + 20 * u
            drawLines(this, bodyLayout, body, bodyPaint, bw / 2f, y, bodyLine)
        }

        // The light lines, under the group (which stays centred without them).
        val lines = lines(card)
        val linePaint = text(context, R.font.roboto_flex, 400, 32 * u, cs.outline.toArgb())
        lines.forEachIndexed { i, res ->
            val line = context.getString(res)
            val lineLayout = layout(line, linePaint, (1200 * u).roundToInt())
            val tall = lineLayout.lineCount * 44 * u
            val at = still(cx, textsTop + texts + 44 * u + tall / 2f, 1240 * u, tall) { bw, _ -> drawLines(this, lineLayout, line, linePaint, bw / 2f, 0f, 44 * u) }
            val place = at.pose(0)
            sprites += CardSprite(at.bitmap) { t -> place.copy(alpha = CardMoves.lineAlpha(t, i, lines.size, LINE_MS)) }
        }

        // « Allcast », its baseline 64 above the bottom (inside a 5 % overscan).
        val footer = text(context, R.font.roboto_flex, 500, 28 * u, cs.outline.toArgb()).apply { textAlign = Paint.Align.CENTER }
        sprites += still(cx, h - 74 * u, 400 * u, 60 * u) { bw, bh -> drawText(context.getString(R.string.app_title), bw / 2f, bh / 2f + 10 * u, footer) }
        return CardScene(w, h, cs.surface.toArgb(), sprites)
    }

    private fun text(context: Context, fontRes: Int, weight: Int, size: Float, argb: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = font(context, fontRes)
        fontVariationSettings = "'wght' $weight"
        textSize = size
        color = argb
    }

    /** [cookie] filled with [argb], with an empty border: its edge stays smooth while it turns. */
    private fun shape(cookie: CookieShape, size: Float, argb: Int): Bitmap {
        val side = ceil(size).toInt() + 2 * BORDER
        val path = (cookie.createOutline(Size(size, size), LayoutDirection.Ltr, Density(1f)) as Outline.Generic).path.asAndroidPath()
        return createBitmap(side, side).also {
            Canvas(it).withTranslation((side - size) / 2f, (side - size) / 2f) { drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = argb }) }
        }
    }

    /**
     * What [draw] makes on a picture at least [width] × [height], centred at ([x], [y]) and never moving. Its corner falls on a
     * whole pixel: text stays as sharp as drawn there.
     */
    private fun still(x: Float, y: Float, width: Float, height: Float, draw: Canvas.(Int, Int) -> Unit): CardSprite {
        val bw = maxOf(2, ceil(width).toInt())
        val bh = maxOf(2, ceil(height).toInt())
        val bitmap = createBitmap(bw, bh).also { Canvas(it).draw(bw, bh) }
        val pose = CardPose((x - bw / 2f).roundToInt() + bw / 2f, (y - bh / 2f).roundToInt() + bh / 2f)
        return CardSprite(bitmap) { pose }
    }

    /** The transparent pixels around a shape. */
    private const val BORDER = 2

    /** The card's title and body. */
    fun texts(card: TvCard): Pair<Int, Int> = when (card) {
        TvCard.Paused -> R.string.tvcard_paused_title to R.string.tvcard_paused_body
        TvCard.Call -> R.string.tvcard_paused_title to R.string.tvcard_auto_body
        TvCard.Locked -> R.string.tvcard_paused_title to R.string.tvcard_locked_body
        TvCard.Hidden -> R.string.tvcard_paused_title to R.string.tvcard_hidden_body
        TvCard.Heat -> R.string.tvcard_paused_title to R.string.tvcard_heat_body
        TvCard.Private -> R.string.cast_private_hidden to R.string.tvcard_private_body
        TvCard.Choosing -> R.string.tvcard_choosing_title to R.string.tvcard_choosing_body
    }

    /** The glyph on the card's cookie (Material Symbols). */
    fun glyph(card: TvCard): String = when (card) {
        TvCard.Private -> Sym.VisibilityOff
        TvCard.Choosing -> Sym.PhotoLibrary
        else -> Sym.Pause
    }

    private fun font(context: Context, id: Int): Typeface =
        runCatching { context.resources.getFont(id) }.getOrDefault(Typeface.DEFAULT)

    /** Where the lines break: balanced, centred, at most [width] wide. */
    private fun layout(text: String, paint: TextPaint, width: Int): StaticLayout {
        val b = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxOf(1, width))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setBreakStrategy(LineBreaker.BREAK_STRATEGY_BALANCED)
            .setIncludePad(false)
        if (Build.VERSION.SDK_INT >= 33) {
            b.setLineBreakConfig(LineBreakConfig.Builder().setLineBreakWordStyle(LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE).build())
        }
        return b.build()
    }

    /** Draws [layout]'s lines centred on [cx] from [top], each [lineHeight] tall; returns the bottom. */
    private fun drawLines(canvas: Canvas, layout: StaticLayout, text: String, paint: TextPaint, cx: Float, top: Float, lineHeight: Float): Float {
        val p = TextPaint(paint).apply { textAlign = Paint.Align.CENTER }
        val fm = p.fontMetrics
        // The line's glyphs centred in its height.
        val lead = (lineHeight - (fm.descent - fm.ascent)) / 2f - fm.ascent
        var y = top
        for (i in 0 until layout.lineCount) {
            canvas.drawText(text, layout.getLineStart(i), layout.getLineVisibleEnd(i), cx, y + lead, p)
            y += lineHeight
        }
        return y
    }
}

/** The TV cards of one capture, ready for its frame (kept: a private app's card must show at once). The capture's thread. */
internal class TvCards(private val context: Context) {
    /** [still], the card's picture now, and [motion], how it goes on from it (null: it does not move). */
    class Shown(val still: Bitmap, val motion: CardMotion?)

    private val scenes = HashMap<Triple<TvCard, Int, Int>, CardScene>()
    private val stills = HashMap<Triple<TvCard, Int, Int>, Bitmap>()
    /** Which light line comes first: another one at each pause. */
    private var turn = (0..99).random()

    /** [card] for a [width] × [height] frame, null when it cannot be drawn. */
    fun get(card: TvCard, width: Int, height: Int): Shown? = runCatching {
        val key = Triple(card, width, height)
        val scene = scenes.getOrPut(key) { TvCardArt.scene(context, card, width, height) }
        val lines = TvCardArt.lines(card).size
        val from = CardMoves.FADE_MS + if (lines > 0) (turn++ % lines) * TvCardArt.LINE_MS else 0L
        val still = if (lines > 0) scene.compose(from) else stills.getOrPut(key) { scene.compose(from) }
        Shown(still, if (card.moveMs > 0) CardMotion(scene, from, card.moveMs) else null)
    }.onFailure { Log.w("AllcastCapture", "TV card", it) }.getOrNull()

    /** Forgets the cards made for another frame size. */
    fun keep(width: Int, height: Int) {
        scenes.keys.removeAll { it.second != width || it.third != height }
        stills.keys.removeAll { it.second != width || it.third != height }
    }

    fun clear() {
        scenes.clear()
        stills.clear()
    }
}
