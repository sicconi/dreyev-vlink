package com.dreyev.vlink.obd

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Finds lane changes (and aborted ones) by fitting their yaw-rate shape to the gyro, with the
 * road's own turn rate modelled as a straight line (constant + slope) over the same window.
 *
 * A lane change of W metres done in T seconds along a smooth S (y = W(1 − cos πu)/2, u = t/T)
 * has a yaw rate of W·π²/(2vT²)·cos(πu): one lobe toward the new lane, one back. An aborted one
 * that goes out P metres and back has y = P(1 − cos 2πu)/2 and yaw P·2π²/(vT²)·cos(2πu).
 * Least squares gives W (or P) directly in metres, plus how far above the noise it stands (t).
 *
 * Tested on the Dec 2 drives: all 21 signaled highway lane changes fit with |t| 4–12, while a
 * gentle bend leaves no template-shaped residue. Works on 200 ms bins (5 Hz).
 */
class LaneChangeFitter {
    enum class Kind { LANE, ABORT, CURVE }

    class Bin(
        val timeMs: Long, val yawDps: Double, val speedMs: Double, val left: Boolean, val right: Boolean,
        val moving: Boolean, val steerDeg: Double?, val steerTimeMs: Long?,
    )

    /** One fit: the maneuver starts at [startMs] and lasts [durationS]; [sizeM] is W or P (+ = left). */
    data class Fit(
        val kind: Kind, val startMs: Long, val durationS: Double, val sizeM: Double, val t: Double, val rmsDps: Double, val speedMs: Double,
        /** Change of the road's own turn rate across the window (°/s), from the fitted trend. */
        val roadChangeDps: Double = 0.0,
    ) {
        /** Peak yaw rate of the maneuver itself (°/s). */
        val peakYawDps get() = abs(peakLatG) * 9.80665 / speedMs * 180 / PI
        val endMs get() = startMs + (durationS * 1000).toLong()
        /** Peak heading change (deg) and peak lateral g implied by the fitted shape. */
        val peakHeadingDeg get() = when (kind) {
            Kind.LANE, Kind.CURVE -> sizeM * PI / (2 * speedMs * durationS) * 180 / PI
            Kind.ABORT -> sizeM * PI / (speedMs * durationS) * 180 / PI
        }
        val peakLatG get() = when (kind) {
            Kind.LANE, Kind.CURVE -> abs(sizeM) * PI * PI / (2 * durationS * durationS) / 9.80665
            Kind.ABORT -> abs(sizeM) * 2 * PI * PI / (durationS * durationS) / 9.80665
        }
    }

    val bins = ArrayList<Bin>()
    private var acc = 0
    private var accT = 0L
    private var yawSum = 0.0; private var vSum = 0.0; private var vN = 0
    private var left = false; private var right = false; private var moving = false
    private var steer: Double? = null; private var steerT: Long? = null

    /** Called with each new fit as soon as its window is complete. */
    var onFit: (Fit) -> Unit = {}

    fun add(s: ManeuverSample) {
        val bin = s.timeMs / BIN_MS
        if (acc > 0 && bin != accT) closeBin()
        if (acc == 0) accT = bin
        acc++
        yawSum += s.yawDps
        s.speedKmh?.let { vSum += it / 3.6; vN++ }
        left = left || s.turnLeft; right = right || s.turnRight; moving = moving || s.phoneMoving
        if (s.steerDeg != null) { steer = s.steerDeg; steerT = s.steerTimeMs }
    }

    private fun closeBin() {
        bins += Bin(accT * BIN_MS + BIN_MS / 2, yawSum / acc, if (vN > 0) vSum / vN else 0.0, left, right, moving, steer, steerT)
        acc = 0; yawSum = 0.0; vSum = 0.0; vN = 0; left = false; right = false; moving = false
        while (bins.size > MAX_BINS) bins.removeAt(0)
        evaluate()
    }

    private fun evaluate() {
        val last = bins.size - 1
        for (kind in listOf(Kind.LANE, Kind.ABORT)) {
            val durations = if (kind == Kind.LANE) LANE_T else ABORT_T
            for (T in durations) {
                val nT = (T * 1000 / BIN_MS).toInt()
                val s = last - AFTER_BINS - nT + 1           // first bin of the maneuver
                val a = s - MARGIN_BINS
                if (a < 0) continue
                val f = fit(kind, a, s, nT, last, T) ?: continue
                onFit(f)
            }
        }
    }

    private fun fit(kind: Kind, a: Int, s: Int, nT: Int, b: Int, T: Double): Fit? {
        var v = 0.0
        for (k in s until s + nT) v += bins[k].speedMs
        v /= nT
        if (v < MIN_SPEED_MS) return null
        for (k in a..b) if (bins[k].moving) return null
        val t0 = bins[s].timeMs - BIN_MS / 2
        // Normal equations for yaw = c0 + c1·τ + w·g(τ)
        var s11 = 0.0; var s12 = 0.0; var s13 = 0.0; var s22 = 0.0; var s23 = 0.0; var s33 = 0.0
        var r1 = 0.0; var r2 = 0.0; var r3 = 0.0; var yy = 0.0
        val n = b - a + 1
        val scale = when (kind) {
            Kind.LANE -> PI * PI / (2 * v * T * T)
            Kind.ABORT -> 2 * PI * PI / (v * T * T)
            Kind.CURVE -> 1.0
        } * 180 / PI
        for (k in a..b) {
            val tau = (bins[k].timeMs - t0) / 1000.0
            val u = tau / T
            val g = when (kind) {
                // Eased change of the road's turn rate (a clothoid into or out of a bend).
                Kind.CURVE -> if (u < 0) 0.0 else if (u > 1) 1.0 else (1 - cos(PI * u)) / 2
                else -> if (u < 0 || u > 1) 0.0 else scale * cos((if (kind == Kind.LANE) PI else 2 * PI) * u)
            }
            val y = bins[k].yawDps
            s11 += 1.0; s12 += tau; s13 += g; s22 += tau * tau; s23 += tau * g; s33 += g * g
            r1 += y; r2 += tau * y; r3 += g * y; yy += y * y
        }
        // Solve the 3×3 system by Cramer's rule.
        val det = s11 * (s22 * s33 - s23 * s23) - s12 * (s12 * s33 - s23 * s13) + s13 * (s12 * s23 - s22 * s13)
        if (abs(det) < 1e-9) return null
        val inv33 = (s11 * s22 - s12 * s12) / det
        val c0 = (r1 * (s22 * s33 - s23 * s23) - s12 * (r2 * s33 - s23 * r3) + s13 * (r2 * s23 - s22 * r3)) / det
        val c1 = (s11 * (r2 * s33 - s23 * r3) - r1 * (s12 * s33 - s23 * s13) + s13 * (s12 * r3 - r2 * s13)) / det
        val w = (s11 * (s22 * r3 - r2 * s23) - s12 * (s12 * r3 - r2 * s13) + r1 * (s12 * s23 - s22 * s13)) / det
        val sse = yy - (c0 * r1 + c1 * r2 + w * r3)
        val s2 = maxOf(sse, 1e-12) / (n - 3)
        val se = sqrt(s2 * inv33)
        val span = (bins[b].timeMs - bins[a].timeMs) / 1000.0
        return Fit(kind, t0, T, w, w / se, sqrt(s2), v, c1 * span)
    }

    companion object {
        const val BIN_MS = 200L
        const val MARGIN_BINS = 15                       // 3 s of road before the maneuver
        /** Road after the maneuver before it is fitted: shorter, so the driver hears about it sooner. */
        /** 1.6 s: on the Dec 2 drives it kept every confirmed event; 1 s started adding false unsignaled ones. */
        var AFTER_BINS = 8
        val LANE_T = doubleArrayOf(2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0)
        val ABORT_T = doubleArrayOf(2.0, 2.5, 3.0, 4.0)
        val CURVE_T = doubleArrayOf(2.0, 4.0, 6.0, 8.0)
        const val MAX_BINS = 300                          // 60 s
        const val MIN_SPEED_MS = 45 / 3.6
    }
}
