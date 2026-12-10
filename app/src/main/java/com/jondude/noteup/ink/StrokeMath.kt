package com.jondude.noteup.ink

import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure stroke math (no Android types, so it is unit tested on the JVM).
 *
 * Points are packed x, y, pressure triples in page units, exactly as stored in [com.jondude.noteup.data.Stroke.pts].
 */
object StrokeMath {
    /** Pressure used when the input has none (fingers, mouse) or pressure is switched off. */
    const val FLAT_PRESSURE = 0.5f

    /**
     * Line width for a pressure. Matches the look of earlier NoteUp builds (0.45x to 1.35x of the pen size),
     * so old notes keep their shape. With [pressureOn] false every point is drawn at the same width.
     */
    fun widthFor(base: Float, pressure: Float, pressureOn: Boolean = true): Float {
        val p = if (pressureOn) pressure.coerceIn(0f, 1f) else FLAT_PRESSURE
        return base * (0.45f + 0.9f * p)
    }

    /**
     * Cleans raw pen pressure. Samsung's S Pen reports 0..1; some digitizers report 0 on the first sample or
     * values above 1. Fingers report a contact-area guess, which is not pressure at all.
     */
    fun normalizePressure(raw: Float, isPen: Boolean): Float = when {
        !isPen -> FLAT_PRESSURE
        raw.isNaN() || raw <= 0f -> 0.05f
        else -> min(raw, 1f)
    }

    /**
     * Turns raw samples into the points that are actually drawn:
     *  - pressure is smoothed so the line doesn't bead where the digitizer jitters
     *  - the path is smoothed with a Catmull-Rom spline, subdivided so no drawn segment is longer than [maxSeg]
     *    page units (no visible corners on fast curves)
     */
    fun renderPoints(pts: FloatArray, maxSeg: Float = 2.5f, pressureAlpha: Float = 0.45f): FloatArray {
        val n = pts.size / 3
        if (n <= 2) return pts.copyOf()
        // 1) smooth pressure (exponential moving average, both directions so it doesn't lag)
        val p = FloatArray(n) { pts[it * 3 + 2] }
        for (i in 1 until n) p[i] = p[i - 1] + pressureAlpha * (p[i] - p[i - 1])
        for (i in n - 2 downTo 0) p[i] = p[i + 1] + pressureAlpha * (p[i] - p[i + 1])

        // 2) Catmull-Rom through the samples
        val out = FloatArrayList(n * 3 * 2)
        out.add(pts[0], pts[1], p[0])
        for (i in 0 until n - 1) {
            val i0 = max(0, i - 1)
            val i3 = min(n - 1, i + 2)
            val x0 = pts[i0 * 3]; val y0 = pts[i0 * 3 + 1]
            val x1 = pts[i * 3]; val y1 = pts[i * 3 + 1]
            val x2 = pts[(i + 1) * 3]; val y2 = pts[(i + 1) * 3 + 1]
            val x3 = pts[i3 * 3]; val y3 = pts[i3 * 3 + 1]
            val len = hypot(x2 - x1, y2 - y1)
            val steps = ceil(len / maxSeg).toInt().coerceIn(1, 12)
            for (s in 1..steps) {
                val t = s.toFloat() / steps
                val t2 = t * t
                val t3 = t2 * t
                val x = 0.5f * ((2 * x1) + (-x0 + x2) * t + (2 * x0 - 5 * x1 + 4 * x2 - x3) * t2 + (-x0 + 3 * x1 - 3 * x2 + x3) * t3)
                val y = 0.5f * ((2 * y1) + (-y0 + y2) * t + (2 * y0 - 5 * y1 + 4 * y2 - y3) * t2 + (-y0 + 3 * y1 - 3 * y2 + y3) * t3)
                out.add(x, y, p[i] + (p[i + 1] - p[i]) * t)
            }
        }
        return out.toArray()
    }

    /**
     * Groups consecutive segments of [render] into runs that share one (quantized) width, so a stroke is drawn
     * with a handful of drawLines calls instead of one call per segment. Returns pairs of (width, packed x0,y0,x1,y1...).
     */
    fun segmentRuns(render: FloatArray, base: Float, pressureOn: Boolean, quantum: Float = 0.2f): List<Pair<Float, FloatArray>> {
        val n = render.size / 3
        if (n < 2) return emptyList()
        val runs = ArrayList<Pair<Float, FloatArray>>()
        var curW = Float.NaN
        var cur = FloatArrayList(64)
        for (i in 1 until n) {
            val pr = (render[(i - 1) * 3 + 2] + render[i * 3 + 2]) / 2f
            val w = max(0.6f, Math.round(widthFor(base, pr, pressureOn) / quantum) * quantum)
            if (w != curW && cur.size > 0) { runs += curW to cur.toArray(); cur = FloatArrayList(64) }
            curW = w
            cur.add(render[(i - 1) * 3], render[(i - 1) * 3 + 1]); cur.add(render[i * 3], render[i * 3 + 1])
        }
        if (cur.size > 0) runs += curW to cur.toArray()
        return runs
    }

    /** Smallest distance from (px, py) to any sample of the stroke. */
    fun distanceTo(pts: FloatArray, px: Float, py: Float): Float {
        var best = Float.MAX_VALUE
        var i = 0
        while (i < pts.size) { best = min(best, hypot(pts[i] - px, pts[i + 1] - py)); i += 3 }
        return best
    }

    /** True when the segment chain of [pts] passes within [r] of (px, py), also between samples (fast eraser swipes). */
    fun touches(pts: FloatArray, px: Float, py: Float, r: Float): Boolean {
        val n = pts.size / 3
        if (n == 0) return false
        if (n == 1) return hypot(pts[0] - px, pts[1] - py) <= r
        for (i in 1 until n) {
            if (segDist(pts[(i - 1) * 3], pts[(i - 1) * 3 + 1], pts[i * 3], pts[i * 3 + 1], px, py) <= r) return true
        }
        return false
    }

    /** Distance from point P to segment AB. */
    fun segDist(ax: Float, ay: Float, bx: Float, by: Float, px: Float, py: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val l2 = dx * dx + dy * dy
        if (l2 == 0f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    /** Moves every sample by (dx, dy), keeping pressure. */
    fun translate(pts: FloatArray, dx: Float, dy: Float): FloatArray {
        val out = pts.copyOf()
        var i = 0
        while (i < out.size) { out[i] += dx; out[i + 1] += dy; i += 3 }
        return out
    }
}

/** Growable float array without boxing (the live stroke gets hundreds of samples per second). */
class FloatArrayList(capacity: Int = 256) {
    private var data = FloatArray(max(4, capacity))
    var size = 0
        private set

    fun add(v: Float) {
        if (size == data.size) data = data.copyOf(data.size * 2)
        data[size++] = v
    }

    fun add(a: Float, b: Float) { add(a); add(b) }
    fun add(a: Float, b: Float, c: Float) { add(a); add(b); add(c) }
    operator fun get(i: Int) = data[i]
    fun clear() { size = 0 }
    fun toArray(): FloatArray = data.copyOf(size)
    fun setAll(src: FloatArray) { clear(); src.forEach { add(it) } }
}
