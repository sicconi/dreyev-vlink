package com.dreyev.vlink.obd

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Turns a lane-line mask (the lane model's per-pixel "this is a lane marking" answer) into the
 * two lines of our lane:
 *  1. Near the bottom, the marking columns closest to the car's center on each side are found
 *     (or the last frame's lines are followed).
 *  2. Each line is followed up the image with sliding windows, so curves are kept.
 *  3. A curve x = c0 + c1·y + c2·y² is fitted to each side, smoothed over frames, and a missing
 *     side is guessed from the last lane width.
 * Lane position assumes the camera is near the car's center line and the lane is [LaneFinder.LANE_M] wide.
 */
class LaneMaskFitter {
    private var left: FloatArray? = null
    private var right: FloatArray? = null
    private var leftAge = 99
    private var rightAge = 99
    private var lastWidthFrac: Float? = null
    private var horizon = 0.45f

    fun reset() { left = null; right = null; leftAge = 99; rightAge = 99; lastWidthFrac = null; horizon = 0.45f }

    /** Both lines were seen (not kept or guessed) in the last update. */
    val bothSeen get() = leftAge == 0 && rightAge == 0
    /** Horizon row as a share of the mask height (smoothed). */
    val horizonFrac get() = horizon

    /**
     * The picture moved [dy] mask rows down the scene (the crop window moved up by that much):
     * keep the remembered lines and horizon where they are in the scene.
     */
    fun shift(dy: Float, h: Int) {
        fun mv(c: FloatArray?) = c?.let { floatArrayOf(it[0] + it[1] * -dy + it[2] * dy * dy, it[1] - 2 * it[2] * dy, it[2]) }
        // x(y) with the old rows: y_old = y_new − dy.
        left = mv(left); right = mv(right)
        horizon = (horizon + dy / h).coerceIn(0.2f, 0.7f)
    }

    /**
     * [mask]: w×h, row by row, true where the model sees a lane marking. [road] (same size,
     * optional): drivable road; a pair of lines with little road between them is dropped.
     */
    fun update(mask: BooleanArray, w: Int, h: Int, road: BooleanArray? = null): LaneResult {
        val yBottom = h * 0.97f
        val cx = w / 2f
        val fitL = follow(mask, w, h, yBottom, start(mask, w, h, left, yBottom, cx, leftSide = true))
        val fitR = follow(mask, w, h, yBottom, start(mask, w, h, right, yBottom, cx, leftSide = false))
        var l = fitL?.takeIf { x(it.coef, yBottom) < cx }
        var r = fitR?.takeIf { x(it.coef, yBottom) > cx }
        // Lines that cross below the top of the fit are nonsense: drop the weaker guess (both).
        if (l != null && r != null && (x(r.coef, r.top) - x(l.coef, r.top) < 0 || x(r.coef, yBottom) - x(l.coef, yBottom) < w * 0.15f)) { l = null; r = null }
        // Our lane is road: lines with mostly non-road between them (a curb, a wall) are wrong.
        if (l != null && r != null && road != null && roadShare(road, w, h, l.coef, r.coef, yBottom) < MIN_ROAD) { l = null; r = null }
        // A lane doesn't change width suddenly: if it did, keep the side that moved least.
        val wf0 = lastWidthFrac
        if (l != null && r != null && wf0 != null && bothSeen) {
            val wf = (x(r.coef, yBottom) - x(l.coef, yBottom)) / w
            if (abs(wf - wf0) > wf0 * MAX_WIDTH_JUMP) {
                val pl = left; val pr = right
                val ml = if (pl != null) abs(x(l.coef, yBottom) - x(pl, yBottom)) else 0f
                val mr = if (pr != null) abs(x(r.coef, yBottom) - x(pr, yBottom)) else 0f
                if (ml > mr) l = null else r = null
            }
        }
        left = smooth(left, l?.coef, leftAge).also { leftAge = if (l != null) 0 else leftAge + 1 }
        right = smooth(right, r?.coef, rightAge).also { rightAge = if (r != null) 0 else rightAge + 1 }
        if (leftAge > KEEP) left = null
        if (rightAge > KEEP) right = null

        var lc = left; var rc = right
        var lInf = false; var rInf = false
        if (lc != null && rc != null && leftAge == 0 && rightAge == 0) {
            lastWidthFrac = (x(rc, yBottom) - x(lc, yBottom)) / w
            // Horizon: where the two lines (as straight lines through their lower half) meet.
            val y1 = yBottom; val y0 = h * 0.6f
            val dl = (x(lc, y1) - x(lc, y0)) / (y1 - y0); val dr = (x(rc, y1) - x(rc, y0)) / (y1 - y0)
            if (dr - dl > 1e-3f) {
                val yv = y1 - (x(rc, y1) - x(lc, y1)) / (dr - dl)
                horizon += ((yv / h).coerceIn(0.2f, 0.7f) - horizon) * 0.1f
            }
        }
        val wf = lastWidthFrac
        if (wf != null) {
            // Lane width shrinks linearly toward the horizon: width(y) = wb·(y − hz)/(yb − hz).
            val hz = horizon * h
            val k = wf * w / (yBottom - hz)
            if (lc != null && rc == null) { rc = floatArrayOf(lc[0] - k * hz, lc[1] + k, lc[2]); rInf = true }
            else if (rc != null && lc == null) { lc = floatArrayOf(rc[0] + k * hz, rc[1] - k, rc[2]); lInf = true }
        }
        val top = max(fitL?.top ?: h * 0.55f, fitR?.top ?: h * 0.55f).coerceIn(horizon * h + 4f, yBottom - 10f)
        val lineL = lc?.let { LaneLine(x(it, top), x(it, yBottom), lInf, it) }
        val lineR = rc?.let { LaneLine(x(it, top), x(it, yBottom), rInf, it) }
        val offset = if (lineL != null && lineR != null) {
            val width = lineR.xBottom - lineL.xBottom
            if (width > 0) (cx - (lineL.xBottom + lineR.xBottom) / 2) / width * LaneFinder.LANE_M else null
        } else null
        return LaneResult(top, yBottom, lineL, lineR, horizon * h, offset, if (lineL != null && lineR != null) lineR.xBottom - lineL.xBottom else null)
    }

    private class Fit(val coef: FloatArray, val top: Float)

    /** Share of road pixels between the two lines, on a few rows near the bottom. */
    private fun roadShare(road: BooleanArray, w: Int, h: Int, l: FloatArray, r: FloatArray, yBottom: Float): Float {
        var n = 0; var yes = 0
        for (f in floatArrayOf(0.0f, 0.06f, 0.12f, 0.18f)) {
            val y = (yBottom - f * h).toInt().coerceIn(0, h - 1)
            val a = x(l, y.toFloat()).toInt().coerceIn(0, w - 1); val b = x(r, y.toFloat()).toInt().coerceIn(0, w - 1)
            // The middle 80 %: the markings themselves aren't road.
            val m = (b - a) / 10
            var xx = a + m
            while (xx <= b - m) { n++; if (road[y * w + xx]) yes++; xx += 4 }
        }
        return if (n == 0) 1f else yes.toFloat() / n
    }

    private fun x(c: FloatArray, y: Float) = c[0] + c[1] * y + c[2] * y * y

    /** Bottom x to start following from: near last frame's line, else the marking nearest the center. */
    private fun start(mask: BooleanArray, w: Int, h: Int, prev: FloatArray?, yBottom: Float, cx: Float, leftSide: Boolean): Float? {
        val y0 = (h * 0.82f).toInt(); val y1 = yBottom.toInt()
        val hist = IntArray(w)
        for (y in y0 until y1) { val b = y * w; for (xx in 0 until w) if (mask[b + xx]) hist[xx]++ }
        val sm = IntArray(w)
        for (xx in 0 until w) { var s = 0; for (k in max(0, xx - 4)..min(w - 1, xx + 4)) s += hist[k]; sm[xx] = s }
        val need = max(5, (y1 - y0) / 8)
        if (prev != null) {
            val px = x(prev, yBottom); val m = (w * 0.08f).toInt()
            var best = -1; var bv = need - 1
            for (xx in max(0, (px - m).toInt())..min(w - 1, (px + m).toInt())) if (sm[xx] > bv) { bv = sm[xx]; best = xx }
            if (best >= 0) return best.toFloat()
        }
        // Nearest strong peak on our side.
        val range = if (leftSide) (cx.toInt() - 1 downTo 0) else (cx.toInt() + 1 until w)
        for (xx in range) {
            if (sm[xx] < need) continue
            // Walk to the local top of this peak.
            var p = xx
            while (true) {
                val n = if (leftSide) p - 1 else p + 1
                if (n !in 0 until w || sm[n] < sm[p]) break
                p = n
            }
            return p.toFloat()
        }
        return null
    }

    /** Sliding windows up the image from [startX]; least-squares curve through the found centers. */
    private fun follow(mask: BooleanArray, w: Int, h: Int, yBottom: Float, startX: Float?): Fit? {
        var xc = startX ?: return null
        val yStop = h * 0.40f
        val bands = 14
        val bh = (yBottom - yStop) / bands
        val half = w * 0.05f
        val pts = ArrayList<FloatArray>()
        var dx = 0f
        var misses = 0
        for (i in 0 until bands) {
            val yb = yBottom - i * bh; val yt = yb - bh
            // Wide until the line is first found (the start is a guess from a band of rows).
            val win = if (pts.isEmpty()) half * 2.5f else half * (1f - 0.5f * i / bands)
            var n = 0; var sx = 0f
            val xp = xc + if (pts.size >= 2) dx else 0f   // where the line should be in this band
            for (y in yt.toInt() until yb.toInt()) {
                if (y < 0) continue
                val b = y * w
                for (xx in max(0, (xp - win).toInt())..min(w - 1, (xp + win).toInt())) if (mask[b + xx]) { n++; sx += xx }
            }
            if (n >= 3) {
                val nx = sx / n
                if (pts.isNotEmpty()) dx = dx * 0.5f + (nx - xc) * 0.5f
                xc = nx; misses = 0
                pts += floatArrayOf(nx, (yt + yb) / 2, n.toFloat())
            } else {
                xc += dx
                if (++misses >= 4 || xc < 0 || xc >= w) break
            }
        }
        if (pts.size < 3) return null
        val span = pts.first()[1] - pts.last()[1]
        if (span < h * 0.12f) return null
        val coef = fit(pts, quadratic = pts.size >= 6 && span >= h * 0.25f) ?: return null
        return Fit(coef, pts.last()[1])
    }

    /** Weighted least squares x = c0 + c1·y (+ c2·y²), y centered for a stable solve. */
    private fun fit(pts: List<FloatArray>, quadratic: Boolean): FloatArray? {
        val ym = pts.map { it[1] }.average()
        val n = if (quadratic) 3 else 2
        val a = Array(n) { DoubleArray(n) }; val b = DoubleArray(n)
        for (p in pts) {
            val u = p[1] - ym; val wgt = p[2].toDouble()
            val f = if (quadratic) doubleArrayOf(1.0, u, u * u) else doubleArrayOf(1.0, u)
            for (i in 0 until n) { b[i] += wgt * f[i] * p[0]; for (j in 0 until n) a[i][j] += wgt * f[i] * f[j] }
        }
        val s = solve(a, b) ?: return null
        // Back from centered u = y − ym to y.
        val c0 = s[0]; val c1 = s[1]; val c2 = if (quadratic) s[2] else 0.0
        return floatArrayOf((c0 - c1 * ym + c2 * ym * ym).toFloat(), (c1 - 2 * c2 * ym).toFloat(), c2.toFloat())
    }

    private fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        for (c in 0 until n) {
            var p = c
            for (r in c + 1 until n) if (abs(a[r][c]) > abs(a[p][c])) p = r
            if (abs(a[p][c]) < 1e-9) return null
            val t = a[c]; a[c] = a[p]; a[p] = t; val tb = b[c]; b[c] = b[p]; b[p] = tb
            for (r in 0 until n) if (r != c) {
                val f = a[r][c] / a[c][c]
                for (k in c until n) a[r][k] -= f * a[c][k]
                b[r] -= f * b[c]
            }
        }
        return DoubleArray(n) { b[it] / a[it][it] }
    }

    private fun smooth(old: FloatArray?, new: FloatArray?, age: Int): FloatArray? {
        if (new == null) return old
        if (old == null || age > KEEP) return new
        return FloatArray(3) { old[it] + (new[it] - old[it]) * ALPHA }
    }

    companion object {
        /** Lane updates (about 6 a second) a line is kept without being seen. */
        const val KEEP = 4
        const val ALPHA = 0.5f
        /** Least share of road between our two lines. */
        const val MIN_ROAD = 0.4f
        /** Largest width change (share of the last width) between two updates with both lines seen. */
        const val MAX_WIDTH_JUMP = 0.4f
    }
}
