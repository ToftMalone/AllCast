package com.allcast.capture.media

/** Which rows (or columns) of the result each one of the source falls in: [first], for [a] of it, and the next one, for [b]. */
private class Cover(n: Int, m: Int) {
    val first = IntArray(n); val a = FloatArray(n); val b = FloatArray(n)
    init {
        for (s in 0 until n) {
            val x0 = s.toDouble() * m / n; val x1 = (s + 1.0) * m / n
            val d = minOf(x0.toInt(), m - 1)
            first[s] = d
            a[s] = (minOf(x1, d + 1.0) - x0).toFloat()
            b[s] = if (d + 1 < m) maxOf(0.0, x1 - (d + 1)).toFloat() else 0f
        }
    }
}

/**
 * A [w] × [h] picture ([row] fills one of its rows, ARGB) made [tw] × [th], each pixel the mean of all it covers, on
 * black. Never larger. One row is read at a time.
 */
internal fun areaShrink(w: Int, h: Int, tw: Int, th: Int, row: (y: Int, into: IntArray) -> Unit): IntArray {
    require(tw in 1..w && th in 1..h)
    val cx = Cover(w, tw); val cy = Cover(h, th)
    val px = IntArray(w); val line = FloatArray(tw * 3 + 3)
    var cur = FloatArray(tw * 3); var next = FloatArray(tw * 3)
    val out = IntArray(tw * th); var at = 0
    fun emit() {
        var i = 0
        for (o in at * tw until (at + 1) * tw) {
            val r = (cur[i] + .5f).toInt().coerceAtMost(255); val g = (cur[i + 1] + .5f).toInt().coerceAtMost(255)
            val b = (cur[i + 2] + .5f).toInt().coerceAtMost(255)
            out[o] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            i += 3
        }
    }
    for (y in 0 until h) {
        while (cy.first[y] > at) { emit(); val t = cur; cur = next; next = t; next.fill(0f); at++ }
        row(y, px)
        line.fill(0f)
        for (x in 0 until w) {
            val c = px[x]; val i = cx.first[x] * 3
            var p = cx.a[x]; var q = cx.b[x]
            val alpha = c ushr 24
            if (alpha != 255) { p *= alpha / 255f; q *= alpha / 255f }
            val r = (c shr 16 and 255).toFloat(); val g = (c shr 8 and 255).toFloat(); val b = (c and 255).toFloat()
            line[i] += r * p; line[i + 1] += g * p; line[i + 2] += b * p
            line[i + 3] += r * q; line[i + 4] += g * q; line[i + 5] += b * q
        }
        val p = cy.a[y]; val q = cy.b[y]
        for (i in cur.indices) { cur[i] += line[i] * p; next[i] += line[i] * q }
    }
    emit()
    return out
}
