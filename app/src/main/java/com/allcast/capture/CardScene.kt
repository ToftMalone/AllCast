package com.allcast.capture

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import androidx.core.graphics.createBitmap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Where a [CardSprite] is: its centre (pixels of the scene), its size against its bitmap's, its turn (clockwise) and its opacity. */
internal data class CardPose(val x: Float, val y: Float, val scale: Float = 1f, val degrees: Float = 0f, val alpha: Float = 1f)

/** A picture of the card that moves on its own: [pose] tells where it is at a time (ms). */
internal class CardSprite(val bitmap: Bitmap, val pose: (Long) -> CardPose)

/**
 * A TV card that moves (TvCardArt makes it): [sprites] over a plain [background], from back to front, on a
 * [width] × [height] frame. The GL relay draws it for the TV; [compose] draws the same with a Canvas, for the phone's
 * preview, the first picture and the relay's fallback (the card, still).
 */
internal class CardScene(val width: Int, val height: Int, val background: Int, val sprites: List<CardSprite>) {
    fun compose(ms: Long): Bitmap {
        val out = createBitmap(width, height)
        val canvas = Canvas(out)
        canvas.drawColor(background)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val m = Matrix()
        for (s in sprites) {
            val p = s.pose(ms)
            if (p.alpha <= 0f) continue
            m.setTranslate(-s.bitmap.width / 2f, -s.bitmap.height / 2f)
            m.postScale(p.scale, p.scale)
            m.postRotate(p.degrees)
            m.postTranslate(p.x, p.y)
            paint.alpha = (p.alpha * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(s.bitmap, m, paint)
        }
        return out
    }
}

/** A card on its way to the TV: [still], its picture at [fromMs], and how it goes on from there for [runMs]; null: it stays still. */
internal class CardMotion(val scene: CardScene, val fromMs: Long, val runMs: Long)

/** The movements of the TV cards. Pure: a time (ms) in, a place out. */
internal object CardMoves {
    /** From -1 to 1 and back every [periodMs], [phase] (0 to 1) ahead. */
    fun wave(ms: Long, periodMs: Long, phase: Float = 0f): Float =
        sin(2 * PI * ((ms % periodMs).toDouble() / periodMs + phase)).toFloat()

    /** A full turn every [periodMs]: degrees, clockwise when positive. */
    fun turn(ms: Long, periodMs: Long): Float = (ms % periodMs) * 360f / periodMs

    /** The opacity of the line [index] of [count] shown by turns, [everyMs] each: they fade out, then in, over [FADE_MS]. */
    fun lineAlpha(ms: Long, index: Int, count: Int, everyMs: Long): Float {
        if (count == 1) return 1f
        if ((ms / everyMs % count).toInt() != index) return 0f
        val at = ms % everyMs
        val near = minOf(at, everyMs - at)
        return (near.toFloat() / FADE_MS).coerceIn(0f, 1f)
    }

    /**
     * The corners of a [w] × [h] picture at [pose] in a [width] × [height] frame, as GL wants them (-1 to 1, y up), in the
     * order of a triangle strip: bottom left, bottom right, top left, top right. Into [out] (8 floats).
     */
    fun corners(w: Int, h: Int, pose: CardPose, width: Int, height: Int, out: FloatArray) {
        val a = pose.degrees / 180.0 * PI
        val c = cos(a).toFloat() * pose.scale
        val s = sin(a).toFloat() * pose.scale
        for (i in 0 until 4) {
            val dx = if (i % 2 == 0) -w / 2f else w / 2f
            val dy = if (i < 2) h / 2f else -h / 2f
            out[2 * i] = (pose.x + dx * c - dy * s) * 2f / width - 1f
            out[2 * i + 1] = 1f - (pose.y + dx * s + dy * c) * 2f / height
        }
    }

    const val FADE_MS = 700L
}
