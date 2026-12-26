package com.dreyev.vlink.obd

/**
 * Average speed over a stretch of road, for section ("average speed") cameras that time a car
 * between two points: the driver starts it at the entrance and stops it at the exit. Distance is
 * integrated from speed (GPS preferred: the car's speedometer reads a little high); time is wall
 * time, stops included, as the cameras count it.
 *
 * All speeds km/h, distances km, times ms.
 */
class SectionAverage {
    data class Status(
        val running: Boolean,
        val startMs: Long,
        val elapsedS: Double,
        val distanceKm: Double,
        /** Average so far (null for the first few seconds / 50 m, when it means nothing yet). */
        val avgKmh: Double?,
        /** Posted limit + margin: above this, a ticket. */
        val thresholdKmh: Double,
        /**
         * Seconds ahead of the fastest legal pace (> 0 = over the threshold; how long you would
         * have to "lose" to be back at it). Negative = seconds to spare.
         */
        val aheadS: Double,
        /** When over: highest speed for the next [RECOVER_KM] that brings the average back to the threshold (null = can't). */
        val recoverKmh: Double?,
        val level: Level,
        /** Limit + margin right now (differs from [thresholdKmh] when the limit changed along the way). */
        val thresholdNowKmh: Double = thresholdKmh,
        /** The limit comes from the map, per stretch of road. */
        val fromMap: Boolean = false,
    )

    enum class Level { OK, CLOSE, OVER }

    var startMs = -1L; private set
    var distanceKm = 0.0; private set
    private var lastT = -1L
    private var lastKmh = 0.0
    private var stoppedAt = -1L
    /**
     * Legal time so far (hours): each bit of distance divided by the limit + margin in force
     * there. Used when [perSegment] (limits from the map, which can change along the section).
     */
    var legalH = 0.0; private set
    var perSegment = false

    val running get() = startMs >= 0 && stoppedAt < 0

    /** [kmh]: speed at the start (the car is usually already moving at the entrance). */
    fun start(t: Long, kmh: Double = 0.0) { startMs = t; distanceKm = 0.0; lastT = t; lastKmh = kmh.coerceAtLeast(0.0); stoppedAt = -1; legalH = 0.0 }

    /** Ends the section; [status] then gives the final numbers. */
    fun stop(t: Long, thresholdKmh: Double? = null) { if (running) { add(t, null, thresholdKmh); stoppedAt = t } }

    fun clear() { startMs = -1; stoppedAt = -1; distanceKm = 0.0; legalH = 0.0 }

    /** Restore after an app restart. */
    fun restore(startMs: Long, distanceKm: Double, lastT: Long, lastKmh: Double, legalH: Double = 0.0, perSegment: Boolean = false) {
        this.startMs = startMs; this.distanceKm = distanceKm; this.lastT = lastT; this.lastKmh = lastKmh; stoppedAt = -1
        this.legalH = legalH; this.perSegment = perSegment
    }
    val lastSampleMs get() = lastT
    val lastSpeedKmh get() = lastKmh

    /**
     * A speed reading (null = none now: the last one is assumed for up to [HOLD_MS]).
     * [thresholdKmh]: limit + margin where this bit was driven (for [perSegment]).
     */
    fun add(t: Long, kmh: Double?, thresholdKmh: Double? = null) {
        if (!running || t <= lastT) return
        val dt = (t - lastT).coerceAtMost(HOLD_MS) / 3_600_000.0
        // Trapezoid between readings; with no reading, hold the last one for a while.
        val v = kmh?.let { (it + lastKmh) / 2 } ?: lastKmh
        val dd = v.coerceAtLeast(0.0) * dt
        distanceKm += dd
        if (thresholdKmh != null && thresholdKmh > 0) legalH += dd / thresholdKmh
        lastT = t
        if (kmh != null) lastKmh = kmh.coerceAtLeast(0.0)
    }

    /** [limitKmh]: the limit now; with [perSegment] the section's legal time is the sum per stretch. */
    fun status(t: Long, limitKmh: Double, marginKmh: Double): Status {
        val end = if (stoppedAt >= 0) stoppedAt else t
        val thrNow = limitKmh + marginKmh
        val elapsedS = if (startMs >= 0) (end - startMs) / 1000.0 else 0.0
        val avg = if (elapsedS >= 10 && distanceKm >= 0.05) distanceKm / (elapsedS / 3600) else null
        val legalH = if (perSegment && this.legalH > 0) this.legalH else distanceKm / thrNow
        // The average speed that would be exactly legal over the whole section so far.
        val thr = if (perSegment && legalH > 0 && distanceKm > 0) distanceKm / legalH else thrNow
        val ahead = legalH * 3600 - elapsedS
        // v such that (T + D / v) = L + D / thrNow  ->  v = D / (L + D / thrNow - T)
        val recover = if (ahead > 0) {
            val room = legalH + RECOVER_KM / thrNow - elapsedS / 3600
            if (room > 0) RECOVER_KM / room else null
        } else null
        val level = when {
            avg == null -> Level.OK
            avg > thr -> Level.OVER
            avg > thr - CLOSE_KMH -> Level.CLOSE
            else -> Level.OK
        }
        return Status(running, startMs, elapsedS, distanceKm, avg, thr, ahead, recover, level, thrNow, perSegment)
    }

    companion object {
        const val HOLD_MS = 5_000L
        /** Distance over which the "keep under" speed brings the average back: ~5 miles. */
        const val RECOVER_KM = 8.0
        /** Within this of the threshold: amber. */
        const val CLOSE_KMH = 3.0
    }
}
