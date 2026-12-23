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
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The card the TV shows instead of the phone's screen ([TvCard]), drawn with Android's Canvas (no Compose window: it
 * is made on the capture's thread, for the GL relay). EmptyState's look scaled for the TV's distance: a Cookie 9 with
 * the glyph, a title, a body and « Allcast » (app_title: the debug build’s app_name says « Debug ») at the bottom, always in the Neutral dark scheme (neutral, it does not
 * light up a living room). Laid out on a 1920 × 1080 grid ([u] = 1 there); the footer stays inside a 5 % overscan.
 */
object TvCardArt {
    /** The widest bitmap made: a 4K frame gets a half-size card, which the GL relay scales up (LINEAR). */
    const val MAX_WIDTH = 1920

    /** [card] for a [width] × [height] frame (at most [MAX_WIDTH] wide, same aspect): opaque ARGB_8888. */
    fun render(context: Context, card: TvCard, width: Int, height: Int): Bitmap {
        val scale = min(1f, MAX_WIDTH.toFloat() / width)
        val w = maxOf(16, (width * scale).roundToInt())
        val h = maxOf(16, (height * scale).roundToInt())
        val bitmap = createBitmap(w, h)
        val canvas = Canvas(bitmap)
        val cs = NeutralDark
        canvas.drawColor(cs.surface.toArgb())
        val u = min(w / 1920f, h / 1080f)
        val res = context.resources

        val (titleRes, bodyRes) = texts(card)
        val title = context.getString(titleRes)
        val body = context.getString(bodyRes)

        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = font(context, R.font.google_sans_flex)
            fontVariationSettings = "'wght' 500"
            textSize = 72 * u
            color = cs.onSurface.toArgb()
        }
        val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = font(context, R.font.roboto_flex)
            fontVariationSettings = "'wght' 400"
            textSize = 40 * u
            color = cs.onSurfaceVariant.toArgb()
        }
        val titleLayout = layout(title, titlePaint, (1400 * u).roundToInt())
        val bodyLayout = layout(body, bodyPaint, (1200 * u).roundToInt())
        val titleLine = 88 * u
        val bodyLine = 56 * u
        val cookie = 240 * u
        val group = cookie + 56 * u + titleLayout.lineCount * titleLine + 20 * u + bodyLayout.lineCount * bodyLine
        var y = (h - group) / 2f
        val cx = w / 2f

        // The cookie, and the glyph at its centre.
        val outline = CookieShape.C9.createOutline(Size(cookie, cookie), LayoutDirection.Ltr, Density(1f)) as Outline.Generic
        val path = outline.path.asAndroidPath()
        canvas.withTranslation(cx - cookie / 2f, y) {
            drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = cs.surfaceContainerHighest.toArgb() })
        }
        val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = res.getFont(R.font.material_symbols_rounded)
            fontVariationSettings = "'FILL' 1"
            textSize = 104 * u
            textAlign = Paint.Align.CENTER
            color = cs.onSurfaceVariant.toArgb()
        }
        // A Material Symbols glyph fills the em square above the baseline: the baseline goes half an em below the centre.
        canvas.drawText(glyph(card), cx, y + cookie / 2f + glyph.textSize / 2f, glyph)
        y += cookie + 56 * u

        y = drawLines(canvas, titleLayout, title, titlePaint, cx, y, titleLine)
        y += 20 * u
        drawLines(canvas, bodyLayout, body, bodyPaint, cx, y, bodyLine)

        // « Allcast », its baseline 64 above the bottom (inside a 5 % overscan).
        val footer = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = font(context, R.font.roboto_flex)
            fontVariationSettings = "'wght' 500"
            textSize = 28 * u
            textAlign = Paint.Align.CENTER
            color = cs.outline.toArgb()
        }
        canvas.drawText(context.getString(R.string.app_title), cx, h - 64 * u, footer)
        return bitmap
    }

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
