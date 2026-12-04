package com.dreyev.vlink.obd

import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Synthetic drives: a sideways path y(t) at constant speed is turned into the yaw rate,
 * lateral g and steering the phone and car would report, then fed to the detector at 20 Hz.
 */
class ManeuverDetectorTest {
    private val v = 100 / 3.6

    private fun drive(
        totalS: Double,
        y: (Double) -> Double,
        road: (Double) -> Double = { 0.0 },
        left: (Double) -> Boolean = { false },
        right: (Double) -> Boolean = { false },
        noise: Double = 0.15,
        bias: Double = 0.0,
        phoneMovingAt: (Double) -> Boolean = { false },
        tuning: ManeuverTuning = ManeuverTuning(),
        reportedAt: MutableList<Long>? = null,
    ): List<ManeuverEvent> {
        var nowMs = 0L
        val d = ManeuverDetector(onEvent = { reportedAt?.add(nowMs) }).apply { trace = { println(it) }; this.tuning = tuning }
        val phoneMoving = phoneMovingAt
        val dt = 0.05
        val rnd = java.util.Random(7)
        fun psi(t: Double) = atan((y(t + 0.01) - y(t - 0.01)) / 0.02 / v)
        var steerT = 0L
        var steer = 0.0
        var t = 0.0
        while (t < totalS) {
            val yaw = (psi(t + 0.02) - psi(t - 0.02)) / 0.04 * 180 / PI + road(t) + bias + noise * rnd.nextGaussian()
            val lat = -v * yaw * PI / 180 / 9.81
            val ms = (t * 1000).toLong()
            nowMs = ms
            // The car reports steering about every 0.3 s.
            if (ms - steerT >= 300) { steerT = ms; steer = -yaw * 1.5 }
            d.add(ManeuverSample(ms, yaw, lat, 100.0, steer, steerT, left(t), right(t), null, phoneMoving(t)))
            t += dt
        }
        d.finish()
        return d.events
    }

    /** Smooth move of [dist] metres starting at [t0] and lasting [dur] seconds. */
    private fun ramp(t: Double, t0: Double, dur: Double, dist: Double): Double {
        val u = min(1.0, max(0.0, (t - t0) / dur))
        return dist * (1 - cos(PI * u)) / 2
    }

    @Test fun calmSignaledLaneChangeIsSmooth() {
        val ev = drive(40.0, { ramp(it, 15.0, 5.0, 3.5) }, left = { it in 13.0..19.0 })
        assertEquals(1, ev.size, "$ev")
        assertEquals(ManeuverType.LANE_CHANGE_SMOOTH, ev[0].type)
        assertEquals(1, ev[0].side)
        assertTrue(ev[0].netOffsetM in 2.8..4.2, "${ev[0].netOffsetM}")
        assertTrue(!ev[0].needsReview)
    }

    @Test fun calmUnsignaledLaneChangeIsAPossibleDrift() {
        val ev = drive(40.0, { ramp(it, 15.0, 5.0, -3.5) })
        assertEquals(1, ev.size, "$ev")
        assertEquals(ManeuverType.LANE_CHANGE_UNSIGNALED, ev[0].type)
        assertEquals(-1, ev[0].side)
        assertTrue(ev[0].needsReview)
    }

    @Test fun wrongSideSignalStillCountsAsUnsignaled() {
        val ev = drive(40.0, { ramp(it, 15.0, 5.0, 3.5) }, right = { it in 13.0..19.0 })
        assertEquals(ManeuverType.LANE_CHANGE_UNSIGNALED, ev.single().type)
        assertTrue(ev.single().wrongSignal)
    }

    @Test fun quickLaneChange() {
        val ev = drive(40.0, { ramp(it, 15.0, 2.0, -3.5) }, right = { it in 14.0..18.0 })
        assertEquals(ManeuverType.QUICK_LANE_CHANGE, ev.single().type, "$ev")
        assertEquals(-1, ev.single().side)
    }

    @Test fun abortedLaneChange() {
        // Out 1.5 m to the left and straight back within 3 s.
        val ev = drive(40.0, { t -> if (t in 15.0..18.0) 0.75 * (1 - cos(2 * PI * (t - 15) / 3)) else 0.0 })
        assertEquals(ManeuverType.ABORTED_LANE_CHANGE, ev.single().type, "$ev")
        assertEquals(1, ev.single().side)
    }

    @Test fun driftThenCorrection() {
        // Creep 0.7 m to the right over 6 s with a still wheel, then snap back in 1 s.
        val ev = drive(45.0, { t ->
            when {
                t < 12 -> 0.0
                t < 18 -> -0.7 * (t - 12) / 6
                t < 19 -> -0.7 + ramp(t, 18.0, 1.0, 0.7)
                else -> 0.0
            }
        })
        assertEquals(ManeuverType.DRIFT_CORRECTED, ev.single().type, "$ev")
        assertEquals(-1, ev.single().side)
        assertTrue(ev.single().creepM >= 0.4, "${ev.single()}")
    }

    @Test fun straightDrivingWithSensorNoiseIsQuiet() {
        assertEquals(emptyList(), drive(120.0, { 0.0 }, noise = 0.3))
    }

    @Test fun enteringACurveIsNotALaneChange() {
        // Road starts turning at 3°/s and keeps turning (a long bend), no GPS.
        val ev = drive(60.0, { 0.0 }, road = { t -> if (t > 20) 3.0 else 0.0 })
        assertEquals(emptyList(), ev)
    }

    @Test fun gentleCurveWithEasedEntryIsQuiet() {
        // Highway bend: 1.5°/s reached over 4 s, held 20 s, eased out.
        val ev = drive(70.0, { 0.0 }, road = { t -> 1.5 * (ramp(t, 15.0, 4.0, 1.0) - ramp(t, 39.0, 4.0, 1.0)) })
        assertEquals(emptyList(), ev)
    }

    @Test fun laneChangeInsideABendIsStillFound() {
        val ev = drive(50.0, { ramp(it, 25.0, 5.0, 3.5) }, road = { t -> 1.0 * ramp(t, 5.0, 4.0, 1.0) }, left = { it in 23.0..29.0 })
        assertEquals(ManeuverType.LANE_CHANGE_SMOOTH, ev.single().type, "$ev")
    }

    @Test fun laneChangeSurvivesGyroNoiseAndBias() {
        val ev = drive(45.0, { ramp(it, 18.0, 5.0, 3.5) }, left = { it in 16.0..22.0 }, noise = 0.15, bias = 0.7)
        assertEquals(ManeuverType.LANE_CHANGE_SMOOTH, ev.single().type, "$ev")
    }

    @Test fun phoneMovedInTheMountIsIgnored() {
        val ev = drive(40.0, { ramp(it, 15.0, 2.0, 3.5) }, phoneMovingAt = { it in 15.5..16.0 })
        assertEquals(emptyList(), ev)
    }

    @Test fun objectionsTightenAndAcceptanceEasesBack() {
        val path = { t: Double -> ramp(t, 15.0, 5.0, -3.5) }
        var tuning = ManeuverTuning()
        assertEquals(ManeuverType.LANE_CHANGE_UNSIGNALED, drive(40.0, path, tuning = tuning).single().type)
        val fit = drive(40.0, path).single().fitT
        // Once the threshold passes this event's fit strength it is no longer reported.
        assertEquals(emptyList(), drive(40.0, path, tuning = tuning.copy(unsignaledT = kotlin.math.abs(fit) + 1)))
        repeat(3) { tuning = tuning.objected(ManeuverType.LANE_CHANGE_UNSIGNALED) }
        assertEquals(ManeuverTuning().unsignaledT + 3, tuning.unsignaledT)
        repeat(200) { tuning = tuning.accepted(ManeuverType.LANE_CHANGE_UNSIGNALED) }
        assertEquals(ManeuverTuning().unsignaledT, tuning.unsignaledT)
        assertEquals(tuning, ManeuverTuning.decode(tuning.encode()))
    }

    @Test fun laneChangeIsReportedWithinAFewSeconds() {
        val at = mutableListOf<Long>()
        val ev = drive(40.0, { ramp(it, 15.0, 5.0, 3.5) }, left = { it in 13.0..19.0 }, reportedAt = at)
        assertEquals(1, ev.size, "$ev")
        val lag = at.single() - ev[0].endMs
        println("reported ${lag} ms after the lane change ended")
        assertTrue(lag in 0..3_500, "lag $lag ms")
    }
}
