package com.dreyev.vlink.obd

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Synthetic drives at 20 Hz with camera frames at 10 fps: our speed, braking, steering, the
 * lane offset and the vehicle ahead are simulated, and the TTC is what the camera would report
 * (distance / closing speed).
 */
class NearMissDetectorTest {
    private class World(
        var v: Double,                 // our speed, m/s
        var leadGap: Double? = null,   // m to the vehicle ahead in our lane
        var leadV: Double = 0.0,
        var decel: Double = 0.0,       // m/s², our braking
        var leadDecel: Double = 0.0,
        var yaw: Double = 0.0,
        var offset: Double? = 0.0,
        var left: Boolean = false,
        var right: Boolean = false,
    )

    private fun run(
        seconds: Double, w: World,
        annotate: ((NearMissDetector, Long) -> Unit)? = null,
        script: (Double, World) -> Unit,
    ): List<ManeuverEvent> {
        val out = ArrayList<ManeuverEvent>()
        val d = NearMissDetector { out += it }.apply { trace = { println(it) } }
        var t = 0.0
        var view: RoadView? = null
        var step = 0
        while (t < seconds) {
            script(t, w)
            val dt = 0.05
            w.v = max(0.0, w.v - w.decel * dt)
            w.leadV = max(0.0, w.leadV - w.leadDecel * dt)
            w.leadGap = w.leadGap?.let { it + (w.leadV - w.v) * dt }
            val ms = (t * 1000).toLong()
            if (step % 2 == 0) {
                val g = w.leadGap
                val closing = w.v - w.leadV
                view = RoadView(ms, w.offset, if (g != null) "car" else null, g, if (g != null && closing > 0.3) g / closing else null)
            }
            d.add(NearMissSample(ms, w.v * 3.6, -w.decel / 9.81, w.yaw, w.left, w.right, road = view))
            annotate?.invoke(d, ms)
            t += dt; step++
        }
        d.finish()
        return out
    }

    @Test
    fun suddenStopAheadIsANearMiss() {
        // Following at 0.9 s; the car ahead slams on the brakes, we react 1.2 s later.
        val ev = run(20.0, World(60 / 3.6, leadGap = 15.0, leadV = 60 / 3.6)) { t, w ->
            if (t >= 8.0 && t < 8.05) w.leadDecel = 8.0
            if (t >= 9.2 && w.v > 0) w.decel = 8.0
            if (w.v <= 0.0) w.decel = 0.0
        }
        val e = ev.single()
        assertEquals(ManeuverType.NEAR_MISS, e.type, "$ev")
        assertTrue(e.minTtcS!! < 1.5, "$e")
        assertTrue(e.peakDecelG!! > 0.6)
    }

    @Test
    fun ordinaryStopBehindAStoppedCarIsNothing() {
        // 50 km/h, car stopped 60 m ahead; brake at 0.27 g to stop ~4 m behind it.
        val ev = run(25.0, World(50 / 3.6, leadGap = 60.0, leadV = 0.0)) { t, w ->
            val a = 0.27 * 9.81
            if (w.decel == 0.0 && w.v > 0 && w.leadGap!! - 4.0 <= w.v * w.v / (2 * a)) w.decel = a
            if (w.v <= 0.0) w.decel = 0.0
        }
        assertTrue(ev.isEmpty(), "$ev")
    }

    @Test
    fun firmStopBehindAStoppedCarIsHardBrakingNotANearMiss() {
        val ev = run(25.0, World(50 / 3.6, leadGap = 60.0, leadV = 0.0)) { t, w ->
            val a = 0.42 * 9.81
            if (w.decel == 0.0 && w.v > 0 && w.leadGap!! - 4.0 <= w.v * w.v / (2 * a)) w.decel = a
            if (w.v <= 0.0) w.decel = 0.0
        }
        assertEquals(listOf(ManeuverType.HARD_BRAKE), ev.map { it.type }, "$ev")
    }

    @Test
    fun hardBrakingWithNothingAheadIsHardBraking() {
        val ev = run(15.0, World(80 / 3.6, leadGap = null)) { t, w ->
            w.decel = if (t in 5.0..7.0) 5.0 else 0.0
        }
        val e = ev.single()
        assertEquals(ManeuverType.HARD_BRAKE, e.type)
        assertNull(e.minTtcS)
    }

    @Test
    fun brakeAndSwerveIsANearMissWithSwerve() {
        val ev = run(20.0, World(70 / 3.6, leadGap = 18.0, leadV = 70 / 3.6)) { t, w ->
            if (t >= 8.0 && t < 8.05) w.leadDecel = 9.0
            if (t >= 9.1 && w.v > 0) w.decel = 5.0
            if (w.v <= 0.0) w.decel = 0.0
            // Steer left and back: a yaw doublet of 12 °/s.
            w.yaw = if (t in 9.3..10.9) 12 * kotlin.math.sin((t - 9.3) / 1.6 * 2 * PI) else 0.0
            if (t > 9.2 && w.leadGap != null && w.leadGap!! < 8) w.leadGap = null   // we got around it
        }
        val e = ev.single()
        assertEquals(ManeuverType.NEAR_MISS_SWERVE, e.type, "$ev")
        assertTrue(e.swerved)
        assertEquals(1, e.side)
    }

    @Test
    fun evasiveSwerveWithoutBraking() {
        val ev = run(15.0, World(90 / 3.6, leadGap = 40.0, leadV = 90 / 3.6)) { t, w ->
            if (t >= 5.0 && t < 5.05) w.leadV = 30 / 3.6                // something slow ahead
            w.yaw = if (t in 6.2..7.4) -15 * kotlin.math.sin((t - 6.2) / 1.2 * 2 * PI) else 0.0
            if (t > 6.8) w.leadGap = null
        }
        val e = ev.single()
        assertEquals(ManeuverType.EVASIVE_SWERVE, e.type, "$ev")
        assertEquals(-1, e.side)
    }

    @Test
    fun closeCallWithNoReaction() {
        // Gap shrinks fast (TTC < 1 s) but the other car pulls away again; we never brake.
        val ev = run(15.0, World(60 / 3.6, leadGap = 20.0, leadV = 60 / 3.6)) { t, w ->
            w.leadV = when { t in 5.0..5.9 -> 5 / 3.6; t > 5.9 -> 100 / 3.6; else -> 60 / 3.6 }
        }
        assertEquals(listOf(ManeuverType.CLOSE_CALL), ev.map { it.type }, "$ev")
    }

    /** Offset: 0 -> −1.8 m (toward the left line), jump to +1.8, back to 0 over [dur] s. */
    private fun laneChangeLeft(t: Double, start: Double, dur: Double): Double? {
        if (t < start || t > start + dur) return 0.0
        val p = (t - start) / dur
        val y = 3.6 * (1 - cos(p * PI)) / 2          // 0 .. 3.6 m to the left
        return if (y < 1.8) -y else 3.6 - y
    }

    @Test
    fun signaledCameraLaneChangeIsSmooth() {
        val ev = run(25.0, World(100 / 3.6)) { t, w ->
            w.offset = laneChangeLeft(t, 5.0, 5.0)
            w.left = t in 3.0..8.0
        }
        val e = ev.single()
        assertEquals(ManeuverType.LANE_CHANGE_SMOOTH, e.type, "$ev")
        assertEquals(1, e.side)
        assertEquals(true, e.laneCrossed)
    }

    @Test
    fun laneChangeRightBehindACloseCarIsATightGap() {
        val ev = run(25.0, World(100 / 3.6)) { t, w ->
            w.offset = laneChangeLeft(t, 5.0, 4.0)?.let { -it }   // mirror: to the right
            w.right = t in 3.0..7.0
            // In the new lane a car is 7 m ahead at our speed (0.25 s gap).
            if (t > 7.0 && t < 12.0) { w.leadGap = 7.0; w.leadV = w.v } else w.leadGap = null
        }.filter { it.type != ManeuverType.TAILGATING }   // staying that close is reported separately
        val e = ev.single()
        assertEquals(ManeuverType.UNSAFE_LANE_CHANGE, e.type, "$ev")
        assertEquals(-1, e.side)
        assertTrue(e.minHeadwayS!! < 0.6)
    }

    @Test
    fun flickeringLaneLinesAreNotALaneChange() {
        val ev = run(20.0, World(100 / 3.6)) { t, w ->
            w.offset = when {
                t in 5.0..5.15 -> -1.0
                t in 5.15..5.25 -> 1.0       // one frame on the other side
                t in 5.25..6.0 -> -1.0
                else -> 0.0
            }
        }
        assertTrue(ev.isEmpty(), "$ev")
    }

    @Test
    fun gyroLaneChangeIsAnnotatedAndUpgraded() {
        val upgraded = ArrayList<ManeuverEvent>()
        val ev = run(25.0, World(100 / 3.6), script = { t, w ->
            w.offset = laneChangeLeft(t, 5.0, 4.0)
            if (t > 7.0 && t < 12.0) { w.leadGap = 8.0; w.leadV = w.v } else w.leadGap = null
        }, annotate = { d, ms ->
            // The gyro detector reports the change ~2.4 s after it ends.
            if (ms == 11_400L) upgraded += d.annotate(
                ManeuverEvent(ManeuverType.LANE_CHANGE_UNSIGNALED, 1, 5_000, 9_000, 100.0, 3.5, 3.5, 2.0, 0.06, 0.0, false, false),
            )
        })
        assertEquals(ManeuverType.UNSAFE_LANE_CHANGE, upgraded.single().type)
        assertEquals(true, upgraded.single().laneCrossed)
        assertTrue(ev.none { it.type != ManeuverType.TAILGATING }, "claimed by the gyro event, not reported twice: $ev")
    }

    @Test
    fun harshCorneringFromSpeedAndYaw() {
        // 60 km/h with 25 deg/s yaw = 0.74 g... use 15 deg/s = 0.44 g for 1.5 s.
        val ev = run(12.0, World(60 / 3.6)) { t, w -> w.yaw = if (t in 4.0..5.5) 15.0 else 0.0 }
        val e = ev.single()
        assertEquals(ManeuverType.HARSH_CORNERING, e.type, "$ev")
        assertEquals(1, e.side)
    }

    @Test
    fun ordinaryBendIsNotHarsh() {
        val ev = run(12.0, World(60 / 3.6)) { t, w -> w.yaw = if (t in 4.0..8.0) 8.0 else 0.0 }   // 0.24 g
        assertTrue(ev.isEmpty(), "$ev")
    }

    @Test
    fun rapidSteeringReversal() {
        val ev = run(12.0, World(80 / 3.6)) { t, w ->
            w.yaw = when { t in 4.0..4.4 -> 10.0; t in 4.4..4.9 -> -10.0; else -> 0.0 }
        }
        assertEquals(listOf(ManeuverType.STEERING_REVERSAL), ev.map { it.type }, "$ev")
    }

    @Test
    fun tailgatingIsReportedOnce() {
        // 100 km/h, 12 m behind (0.43 s) for 10 s, then drops back.
        val ev = run(25.0, World(100 / 3.6)) { t, w ->
            if (t in 3.0..13.0) { w.leadGap = 12.0; w.leadV = w.v } else w.leadGap = 60.0
        }
        val e = ev.single()
        assertEquals(ManeuverType.TAILGATING, e.type, "$ev")
        assertTrue(e.minHeadwayS!! < 0.5)
    }

    @Test
    fun steppySpeedDuringAFirmStopIsNotAHardBrake() {
        // 0.3 g stop from 80 km/h; the car's speed reading pauses for 1.2 s at a time and then jumps,
        // and arrives in whole km/h. The phone sees a steady 0.3 g.
        val out = ArrayList<ManeuverEvent>()
        val d = NearMissDetector { out += it }
        var v = 80 / 3.6; var shown = 80.0; var lastUpdate = 0L
        var t = 0L
        while (t < 20_000) {
            val braking = t in 5_000..12_000 && v > 0
            if (braking) v = max(0.0, v - 0.3 * 9.81 * 0.05)
            if (t - lastUpdate >= 1_200) { shown = kotlin.math.floor(v * 3.6); lastUpdate = t }
            d.add(NearMissSample(t, shown, if (braking) -0.3 else 0.0, 0.0, false, false, road = null))
            t += 50
        }
        d.finish()
        assertTrue(out.none { it.type == ManeuverType.HARD_BRAKE }, "$out")
    }

    @Test
    fun phoneOffsetIsTakenOffBraking() {
        // Dec 13 log: the phone read -0.15 g while cruising at a steady 39 km/h, so a 0.3 g stop
        // read 0.45 g and became a hard brake. With the offset learned, it's an ordinary stop.
        val out = ArrayList<ManeuverEvent>()
        val d = NearMissDetector { out += it }
        var v = 39 / 3.6
        var t = 0L
        while (t < 20_000) {
            val braking = t in 8_000..14_000 && v > 0
            if (braking) v = max(0.0, v - 0.3 * 9.81 * 0.05)
            d.add(NearMissSample(t, kotlin.math.floor(v * 3.6), -0.15 + if (braking) -0.3 else 0.0, 0.0, false, false, road = null))
            t += 50
        }
        d.finish()
        assertTrue(out.none { it.type == ManeuverType.HARD_BRAKE }, "$out")
    }

    @Test
    fun sCurveRampWithACarAheadIsNotASwerve() {
        // Dec 13: exit ramp turning left (+8 °/s), then right (-15 °/s) for 4 s, a car close ahead.
        val ev = run(16.0, World(36 / 3.6, leadGap = 12.0, leadV = 36 / 3.6)) { t, w ->
            if (t >= 4.0 && t < 4.05) w.leadV = 26 / 3.6
            w.yaw = when { t < 6.0 -> 8.0; t < 10.0 -> -15.0; else -> 0.0 }
        }
        assertTrue(ev.none { it.type == ManeuverType.EVASIVE_SWERVE }, "$ev")
    }
}
