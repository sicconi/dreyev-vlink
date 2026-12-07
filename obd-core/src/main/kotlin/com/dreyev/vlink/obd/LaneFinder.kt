package com.dreyev.vlink.obd

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A lane line between rows [LaneResult.yTop] and [LaneResult.yBottom]: straight from [xTop] to
 * [xBottom], or, when [curve] is set, x = c0 + c1·y + c2·y² (same pixels as the result).
 */
data class LaneLine(
    val xTop: Float, val xBottom: Float,
    /** Guessed from the other line and the last lane width. */ val inferred: Boolean = false,
    val curve: FloatArray? = null,
) {
    fun mapped(k: Float, dy: Float): LaneLine {
        val c = curve ?: return LaneLine(xTop * k, xBottom * k, inferred)
        // x' = k·x(y) with y = (y' − dy)/k, expanded back into a polynomial in y'.
        val c0 = k * c[0] - c[1] * dy + c[2] * dy * dy / k
        val c1 = c[1] - 2 * c[2] * dy / k
        val c2 = c[2] / k
        return LaneLine(xTop * k, xBottom * k, inferred, floatArrayOf(c0, c1, c2))
    }
}

/** Lane lines found in one frame, in the same pixel units as the image that was passed in. */
data class LaneResult(
    val yTop: Float,
    val yBottom: Float,
    val left: LaneLine?,
    val right: LaneLine?,
    /** Horizon row (vanishing point of the lane lines). */
    val horizonY: Float,
    /** Meters from the lane center, + = the car is right of center. Null without both lines. */
    val offsetM: Float?,
    /** Lane width at the bottom row, px. */
    val widthPx: Float?,
) {
    fun xAt(l: LaneLine, y: Float): Float =
        l.curve?.let { it[0] + it[1] * y + it[2] * y * y } ?: (l.xTop + (l.xBottom - l.xTop) * (y - yTop) / (yBottom - yTop))

    /** Whether the point (a box's bottom center) is in our lane; null when the lane isn't known. */
    fun inLane(x: Float, y: Float, marginFrac: Float = 0.1f): Boolean? {
        val l = left ?: return null; val r = right ?: return null
        if (y < horizonY) return null
        val lx = xAt(l, y); val rx = xAt(r, y)
        val m = (rx - lx) * marginFrac
        return x > lx - m && x < rx + m
    }

    fun scaled(k: Float) = mapped(k, 0f)

    /** Into another image: x' = k·x, y' = k·y + dy (a crop that was scaled). */
    fun mapped(k: Float, dy: Float) = LaneResult(
        yTop * k + dy, yBottom * k + dy, left?.mapped(k, dy), right?.mapped(k, dy),
        horizonY * k + dy, offsetM, widthPx?.times(k),
    )
}

/**
 * Finds the two lines of our lane in a small grayscale frame, without a learned model:
 *  1. Below the horizon, each row is scanned for bright stripes about as wide as a lane marking
 *     at that distance (a marking is brighter than the road on both sides; a car or the sky is not
 *     a narrow stripe).
 *  2. Stripe centers left and right of the current lane center are fitted with a straight line
 *     each (RANSAC, so a car's edge or a crack doesn't pull the line).
 *  3. Lines are smoothed over frames, kept for a moment when a dashed marking has a gap, and the
 *     missing side is guessed from the last lane width. The horizon follows their vanishing point.
 * Lane position assumes the camera is near the car's center line and the lane is [LANE_M] wide.
 */
class LaneFinder(private val cameraOffsetFrac: Float = 0f) {
    private var horizon = 0.45f            // fraction of height
    private var left: LaneLine? = null
    private var right: LaneLine? = null
    private var leftAge = 99
    private var rightAge = 99
    private var lastWidthFrac: Float? = null
    private var rnd = java.util.Random(7)

    fun reset() { left = null; right = null; leftAge = 99; rightAge = 99; horizon = 0.45f; lastWidthFrac = null }

    /** [lum]: w×h luminance 0..255, row by row. Result is in the same pixels. */
    fun update(lum: IntArray, w: Int, h: Int): LaneResult {
        val yTop = (horizon + 0.06f) * h
        val yBottom = h * 0.94f
        val center = { y: Float ->
            val l = left; val r = right
            if (l != null && r != null) (xAt(l, y, yTop, yBottom) + xAt(r, y, yTop, yBottom)) / 2 else w / 2f
        }
        val ptsL = ArrayList<FloatArray>(); val ptsR = ArrayList<FloatArray>()
        var y = yTop.toInt()
        while (y < yBottom) {
            val d = (y - horizon * h) / (h - horizon * h)
            val wm = max(2, (0.03f * w * d).roundToInt())
            val c = center(y.toFloat())
            var runStart = -1
            val base = y * w
            for (x in wm until w - wm) {
                val a = lum[base + x - wm]; val m = lum[base + x]; val b = lum[base + x + wm]
                val r = 2 * m - a - b - abs(a - b)
                if (r > MIN_CONTRAST && m > 90) { if (runStart < 0) runStart = x }
                else if (runStart >= 0) {
                    // Run width must look like a marking at this distance, not a bright car or sky.
                    if (x - runStart <= wm * 2) {
                        val px = (runStart + x - 1) / 2f
                        (if (px < c) ptsL else ptsR) += floatArrayOf(px, y.toFloat())
                    }
                    runStart = -1
                }
            }
            y += 2
        }
        val minSpan = (yBottom - yTop) * 0.25f
        val fitL = fit(ptsL, w, yTop, yBottom, minSpan, left = true)
        val fitR = fit(ptsR, w, yTop, yBottom, minSpan, left = false)
        left = smooth(left, fitL, leftAge).also { leftAge = if (fitL != null) 0 else leftAge + 1 }
        right = smooth(right, fitR, rightAge).also { rightAge = if (fitR != null) 0 else rightAge + 1 }
        if (leftAge > KEEP_FRAMES) left = null
        if (rightAge > KEEP_FRAMES) right = null

        var l = left; var r = right
        if (l != null && r != null && !l.inferred && !r.inferred) {
            val wb = r.xBottom - l.xBottom
            if (wb < w * 0.15f || r.xTop <= l.xTop - 2) { left = null; right = null; l = null; r = null }   // crossed: nonsense
            else {
                lastWidthFrac = wb / w
                // Vanishing point of the two lines: the horizon follows it slowly.
                val dl = (l.xBottom - l.xTop) / (yBottom - yTop); val dr = (r.xBottom - r.xTop) / (yBottom - yTop)
                if (dr - dl > 1e-3f) {
                    val yv = yTop + (l.xTop - r.xTop) / (dr - dl)
                    val f = (yv / h).coerceIn(0.25f, 0.65f)
                    horizon += (f - horizon) * 0.05f
                }
            }
        }
        // One line missing (a gap in a dashed marking, a worn line): guess it from the last width.
        val wf = lastWidthFrac
        if (wf != null) {
            val shift = wf * w
            if (l != null && r == null && !l.inferred) r = LaneLine(l.xTop + shift * TOP_RATIO(horizon, yTop, yBottom, h), l.xBottom + shift, inferred = true)
            else if (r != null && l == null && !r.inferred) l = LaneLine(r.xTop - shift * TOP_RATIO(horizon, yTop, yBottom, h), r.xBottom - shift, inferred = true)
        }
        val offset = if (l != null && r != null) {
            val mid = (l.xBottom + r.xBottom) / 2; val width = r.xBottom - l.xBottom
            if (width > 0) (w / 2f + cameraOffsetFrac * w - mid) / width * LANE_M else null
        } else null
        return LaneResult(yTop, yBottom, l, r, horizon * h, offset, if (l != null && r != null) r.xBottom - l.xBottom else null)
    }

    private fun xAt(l: LaneLine, y: Float, yTop: Float, yBottom: Float) = l.xTop + (l.xBottom - l.xTop) * (y - yTop) / (yBottom - yTop)

    private fun smooth(old: LaneLine?, new: LaneLine?, age: Int): LaneLine? {
        if (new == null) return old
        if (old == null || age > KEEP_FRAMES) return new
        return LaneLine(old.xTop + (new.xTop - old.xTop) * ALPHA, old.xBottom + (new.xBottom - old.xBottom) * ALPHA)
    }

    /** RANSAC line x = a + b·y through the stripe points; checks the slope fits the side. */
    private fun fit(pts: List<FloatArray>, w: Int, yTop: Float, yBottom: Float, minSpan: Float, left: Boolean): LaneLine? {
        if (pts.size < MIN_POINTS) return null
        val tol = 2f + 0.012f * w
        var bestIn: List<FloatArray> = emptyList()
        repeat(80) {
            val p = pts[rnd.nextInt(pts.size)]; val q = pts[rnd.nextInt(pts.size)]
            if (abs(p[1] - q[1]) < minSpan / 3) return@repeat
            val b = (q[0] - p[0]) / (q[1] - p[1]); val a = p[0] - b * p[1]
            if (!slopeOk(b, left)) return@repeat
            val inl = pts.filter { abs(a + b * it[1] - it[0]) < tol }
            if (inl.size > bestIn.size) bestIn = inl
        }
        if (bestIn.size < MIN_POINTS) return null
        val span = bestIn.maxOf { it[1] } - bestIn.minOf { it[1] }
        if (span < minSpan) return null
        // Least squares on the inliers.
        var n = 0.0; var sy = 0.0; var sx = 0.0; var syy = 0.0; var sxy = 0.0
        for (p in bestIn) { n++; sy += p[1]; sx += p[0]; syy += p[1] * p[1]; sxy += p[0] * p[1] }
        val d = n * syy - sy * sy
        if (d <= 0) return null
        val b = ((n * sxy - sy * sx) / d).toFloat(); val a = ((sx - b * sy) / n).toFloat()
        if (!slopeOk(b, left)) return null
        return LaneLine(a + b * yTop, a + b * yBottom)
    }

    /** Going down the image, our left line moves left and the right line moves right. */
    private fun slopeOk(b: Float, left: Boolean) = if (left) b < -0.15f && b > -6f else b > 0.15f && b < 6f

    companion object {
        const val LANE_M = 3.6f
        const val MIN_CONTRAST = 40
        const val MIN_POINTS = 10
        const val KEEP_FRAMES = 8
        const val ALPHA = 0.4f
        /** How much narrower the lane is at the top row than at the bottom (perspective). */
        private fun TOP_RATIO(hz: Float, yTop: Float, yBottom: Float, h: Int): Float {
            val hy = hz * h
            return ((yTop - hy) / (yBottom - hy)).coerceIn(0f, 1f)
        }
    }
}
