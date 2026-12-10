package com.dreyev.vlink.obd

/**
 * Cut-in warning: for vehicles outside our lane, how fast they move sideways toward it and how
 * soon they will be in it.
 *
 * Each frame, the gap between the vehicle's near side (the box edge facing our lane, at the row
 * where it touches the road) and our lane line is measured in meters, using the lane width at
 * that row as the scale ([LaneFinder.LANE_M]). A line fitted to the last [WINDOW_MS] of gaps gives
 * the sideways speed; gap / speed is the time until it reaches our lane.
 */
class CutInEstimator(private val window: Long = WINDOW_MS) {
    /** A vehicle moving into our lane. */
    data class CutIn(
        /** Seconds until its near side reaches our lane line (0 = already on the line). */
        val enterS: Float,
        /** Sideways speed toward our lane, m/s. */
        val speedMs: Float,
        /** Gap to our lane line now, m. */
        val gapM: Float,
    )

    private val history = HashMap<Int, ArrayDeque<Pair<Long, Float>>>()

    /** Vehicles cutting in now, by track id. Objects in our lane (or with no lane) are skipped. */
    fun update(vehicles: List<TrackedVehicle>, lanes: LaneResult?, tMs: Long): Map<Int, CutIn> {
        val out = HashMap<Int, CutIn>()
        val seen = HashSet<Int>()
        val l = lanes?.left; val r = lanes?.right
        if (lanes != null && l != null && r != null) for (v in vehicles) {
            if (v.group != ObjectGroup.VEHICLE && v.group != ObjectGroup.PERSON && v.group != ObjectGroup.ANIMAL) continue
            val b = v.box
            val y = b.bottom
            if (y < lanes.horizonY) continue
            val lx = lanes.xAt(l, y); val rx = lanes.xAt(r, y)
            val widthPx = rx - lx
            if (widthPx <= 4f) continue
            val cx = (b.left + b.right) / 2
            if (cx in lx..rx) continue                  // already in our lane: the normal TTC applies
            val gapPx = if (cx < lx) lx - b.right else b.left - rx
            val gapM = gapPx * LaneFinder.LANE_M / widthPx
            // Far off to the side (a parked car, the next lane but one): not a cut-in candidate.
            if (gapM > MAX_GAP_M) continue
            seen += v.id
            val h = history.getOrPut(v.id) { ArrayDeque() }
            h.addLast(tMs to gapM)
            while (h.size > 2 && tMs - h.first().first > window) h.removeFirst()
            val speed = closingSpeed(h) ?: continue
            if (speed < MIN_SPEED_MS) continue
            val enter = (gapM.coerceAtLeast(0f) / speed)
            if (enter <= MAX_ENTER_S) out[v.id] = CutIn(enter, speed, gapM)
        }
        history.keys.retainAll(seen)
        return out
    }

    fun clear() { history.clear() }

    /** Least-squares slope of the gap, negated: m/s toward our lane. Null until enough history. */
    private fun closingSpeed(h: ArrayDeque<Pair<Long, Float>>): Float? {
        if (h.size < 4 || h.last().first - h.first().first < window / 2) return null
        val t0 = h.first().first
        var n = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for ((t, g) in h) { val x = (t - t0) / 1000.0; n++; sx += x; sy += g; sxx += x * x; sxy += x * g }
        val d = n * sxx - sx * sx
        if (d <= 0) return null
        return (-(n * sxy - sx * sy) / d).toFloat()
    }

    companion object {
        const val WINDOW_MS = 1_000L
        /** Slower sideways drift than this is lane wobble, not a cut-in. */
        const val MIN_SPEED_MS = 0.3f
        const val MAX_GAP_M = 2.5f
        const val MAX_ENTER_S = 4f
    }
}
