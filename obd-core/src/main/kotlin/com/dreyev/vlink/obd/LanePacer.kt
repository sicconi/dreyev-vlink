package com.dreyev.vlink.obd

import kotlin.math.abs
import kotlin.math.max

/**
 * How often to run the lane model: slowly on a steady straight road (a highway), as fast as it
 * can while the road bends or the lines move around, and for [holdMs] after that.
 *
 * - Bend: how far each line bows away from the straight chord between its top and bottom, at
 *   mid height, as a share of the lane width at the bottom.
 * - Unsteady: how far the lines moved since the last result (bottom and mid height), same scale.
 */
class LanePacer(
    private val slowMs: Long = SLOW_MS,
    private val fastMs: Long = FAST_MS,
    private val holdMs: Long = HOLD_MS,
) {
    private var prev: LaneResult? = null
    private var fastUntil = Long.MIN_VALUE
    /** Why the lanes run fast now ("bend" or "unsteady"), null when slow. */
    @Volatile var reason: String? = null; private set
    /** Time between lane runs to use now, ms. */
    @Volatile var intervalMs: Long = slowMs; private set
    /** Last measures, for tests and the log. */
    var bend = 0f; private set
    var jitter = 0f; private set

    fun update(r: LaneResult?, tMs: Long): Long {
        val p = prev
        prev = r
        bend = r?.let { bendOf(it) } ?: 0f
        jitter = if (r != null && p != null) jitterOf(p, r) else 0f
        val why = when {
            bend > BEND -> "bend"
            jitter > JITTER -> "unsteady"
            else -> null
        }
        if (why != null) { fastUntil = tMs + holdMs; reason = why }
        else if (tMs >= fastUntil) reason = null
        intervalMs = if (reason != null) fastMs else slowMs
        return intervalMs
    }

    fun reset() { prev = null; fastUntil = Long.MIN_VALUE; reason = null; intervalMs = slowMs }

    companion object {
        const val SLOW_MS = 330L      // ~3 a second on a straight
        const val FAST_MS = 0L        // as fast as the model can go
        const val HOLD_MS = 2_000L
        const val BEND = 0.12f
        const val JITTER = 0.08f

        private fun width(r: LaneResult): Float? {
            r.widthPx?.takeIf { it > 4f }?.let { return it }
            val l = r.left ?: return null; val rt = r.right ?: return null
            return (r.xAt(rt, r.yBottom) - r.xAt(l, r.yBottom)).takeIf { it > 4f }
        }

        fun bendOf(r: LaneResult): Float {
            val w = width(r) ?: return 0f
            val yMid = (r.yTop + r.yBottom) / 2
            var b = 0f
            for (l in listOfNotNull(r.left, r.right)) {
                if (l.inferred) continue
                val chord = (r.xAt(l, r.yTop) + r.xAt(l, r.yBottom)) / 2
                b = max(b, abs(r.xAt(l, yMid) - chord) / w)
            }
            return b
        }

        fun jitterOf(a: LaneResult, b: LaneResult): Float {
            val w = width(b) ?: width(a) ?: return 0f
            val yMid = (b.yTop + b.yBottom) / 2
            var j = 0f
            for ((la, lb) in listOf(a.left to b.left, a.right to b.right)) {
                if (la == null || lb == null) continue
                for (y in floatArrayOf(b.yBottom, yMid)) j = max(j, abs(b.xAt(lb, y) - a.xAt(la, y)) / w)
            }
            return j
        }
    }
}
