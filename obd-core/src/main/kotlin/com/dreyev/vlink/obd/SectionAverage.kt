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
    )

    enum class Level { OK, CLOSE, OVER }

    var startMs = -1L; private set
    var distanceKm = 0.0; private set
    private var lastT = -1L
    private var lastKmh = 0.0
    private var stoppedAt = -1L

    val running get() = startMs >= 0 && stoppedAt < 0

    /** [kmh]: speed at the start (the car is usually already moving at the entrance). */
    fun start(t: Long, kmh: Double = 0.0) { startMs = t; distanceKm = 0.0; lastT = t; lastKmh = kmh.coerceAtLeast(0.0); stoppedAt = -1 }

    /** Ends the section; [status] then gives the final numbers. */
    fun stop(t: Long) { if (running) { add(t, null); stoppedAt = t } }

    fun clear() { startMs = -1; stoppedAt = -1; distanceKm = 0.0 }

    /** Restore after an app restart. */
    fun restore(startMs: Long, distanceKm: Double, lastT: Long, lastKmh: Double) {
        this.startMs = startMs; this.distanceKm = distanceKm; this.lastT = lastT; this.lastKmh = lastKmh; stoppedAt = -1
    }
    val lastSampleMs get() = lastT
    val lastSpeedKmh get() = lastKmh

    /** A speed reading (null = none now: the last one is assumed for up to [HOLD_MS]). */
    fun add(t: Long, kmh: Double?) {
        if (!running || t <= lastT) return
        val dt = (t - lastT).coerceAtMost(HOLD_MS) / 3_600_000.0
        // Trapezoid between readings; with no reading, hold the last one for a while.
        val v = kmh?.let { (it + lastKmh) / 2 } ?: lastKmh
        distanceKm += v.coerceAtLeast(0.0) * dt
        lastT = t
        if (kmh != null) lastKmh = kmh.coerceAtLeast(0.0)
    }

    fun status(t: Long, limitKmh: Double, marginKmh: Double): Status {
        val end = if (stoppedAt >= 0) stoppedAt else t
        val thr = limitKmh + marginKmh
        val elapsedS = if (startMs >= 0) (end - startMs) / 1000.0 else 0.0
        val avg = if (elapsedS >= 10 && distanceKm >= 0.05) distanceKm / (elapsedS / 3600) else null
        val legalS = distanceKm / thr * 3600
        val ahead = legalS - elapsedS
        // v such that (d + D) / (T + D / v) = thr  ->  v = D / ((d + D) / thr - T)
        val recover = if (ahead > 0) {
            val room = (distanceKm + RECOVER_KM) / thr - elapsedS / 3600
            if (room > 0) RECOVER_KM / room else null
        } else null
        val level = when {
            avg == null -> Level.OK
            avg > thr -> Level.OVER
            avg > thr - CLOSE_KMH -> Level.CLOSE
            else -> Level.OK
        }
        return Status(running, startMs, elapsedS, distanceKm, avg, thr, ahead, recover, level)
    }

    companion object {
        const val HOLD_MS = 5_000L
        /** Distance over which the "keep under" speed brings the average back: ~5 miles. */
        const val RECOVER_KM = 8.0
        /** Within this of the threshold: amber. */
        const val CLOSE_KMH = 3.0
    }
}
