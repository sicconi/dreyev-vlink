package com.dreyev.vlink.obd

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sin

/**
 * One 20 Hz sample for the maneuver detector.
 * Sign conventions: [yawDps] + = turning left (counter-clockwise seen from above);
 * [latG] + = pushed toward the right side of the car (the car accelerating right);
 * [steerDeg] + = wheel turned right.
 */
data class ManeuverSample(
    val timeMs: Long,
    val yawDps: Double,
    val latG: Double,
    val speedKmh: Double?,
    val steerDeg: Double? = null,
    /** When the steering value was read from the car, so repeats of an old value aren't counted as new. */
    val steerTimeMs: Long? = null,
    val turnLeft: Boolean = false,
    val turnRight: Boolean = false,
    val headingDeg: Double? = null,
    /** The phone itself rotated (bumped, moved in the mount): the gyro saw the phone, not the car. */
    val phoneMoving: Boolean = false,
)

enum class ManeuverType(val label: String, val severity: Int) {
    LANE_CHANGE_SMOOTH("Smooth lane change (signaled)", 1),
    LANE_CHANGE_UNSIGNALED("Unsignaled lane change (possible drift)", 2),
    QUICK_LANE_CHANGE("Quick lane change", 3),
    ABORTED_LANE_CHANGE("Aborted lane change", 4),
    DRIFT_CORRECTED("Drift, then correction", 5),
    // From the road camera + braking ([NearMissDetector]); need the camera running during the trip.
    HARD_BRAKE("Hard braking", 3),
    HARSH_CORNERING("Harsh cornering", 2),
    STEERING_REVERSAL("Rapid steering reversal", 3),
    /** Trip summary only (no chip): a risk pattern, not a near miss. */
    TAILGATING("Following too close", 2),
    UNSAFE_LANE_CHANGE("Lane change into a tight gap", 5),
    CLOSE_CALL("Close call: very short time to collision", 6),
    EVASIVE_SWERVE("Swerve to avoid a vehicle ahead", 6),
    NEAR_MISS("Near miss: hard braking, short time to collision", 7),
    NEAR_MISS_SWERVE("Near miss: braked and swerved", 8),
    // From the cabin camera ([DriverMonitor]).
    DISTRACTED("Eyes off the road too long", 5),
    DROWSY("Drowsy: eyes closing", 6),
    /** Something the driver asked to be told about ([SceneWatch]); not a driving event. */
    SIGHTING("Requested sight", 0),
}

/** A detected maneuver. Side: +1 = left, −1 = right. */
data class ManeuverEvent(
    val type: ManeuverType,
    val side: Int,
    val startMs: Long,
    val endMs: Long,
    val speedKmh: Double,
    /** Net sideways move (m, + = left) and the largest excursion during the event. */
    val netOffsetM: Double,
    val peakOffsetM: Double,
    val peakHeadingDeg: Double,
    val peakLatG: Double,
    val peakJerkGps: Double,
    val signaled: Boolean,
    /** Turn signal for the opposite side was on instead. */
    val wrongSignal: Boolean,
    /** Drift only: sideways creep before the correction (m), and how quiet the wheel was. */
    val creepM: Double = 0.0,
    val creepSteerRateDps: Double? = null,
    val steerReversals: Int = 0,
    /** Steering reversals per 10 s in the 15 s after the event, against the trip's usual rate. */
    val busyAfterRatio: Double? = null,
    /** Share of samples where lateral g and speed × yaw rate disagreed by more than 0.05 g. */
    val mismatchPct: Double = 0.0,
    /** Other candidates within 8 s that were folded into this one. */
    val merged: Int = 0,
    /** How clearly the lane-change shape stood out from the gyro noise (template fit t-value). */
    val fitT: Double = 0.0,
    // ---- Road camera and braking (null when not measured) ----
    /** Strongest deceleration, in g. */
    val peakDecelG: Double? = null,
    /** Shortest time to collision with the vehicle ahead in our path, around the event (s). */
    val minTtcS: Double? = null,
    /** Shortest gap to the vehicle ahead, in seconds at our speed (distance / speed). */
    val minHeadwayS: Double? = null,
    /** Nearest distance to the vehicle ahead (m). */
    val minDistanceM: Double? = null,
    /** What was ahead ("car", "truck", ...). */
    val leadLabel: String? = null,
    /** The camera saw us cross a lane line (true), stay in lane (false), or couldn't tell (null). */
    val laneCrossed: Boolean? = null,
    /** Sideways speed across the lane line, from the camera (m/s). */
    val lateralMps: Double? = null,
    /** Steered sharply away during braking. */
    val swerved: Boolean = false,
    /** Sideways move during a swerve (m). */
    val swerveM: Double? = null,
    /** In-cabin camera, the 3 s before the event: "eyes on road", "looking away", "eyes closed", "no face"; null = camera off. */
    val driverLook: String? = null,
    /** Seconds looking away from the road in those 3 s. */
    val driverOffRoadS: Double? = null,
    /** Longest single look away overlapping those 3 s. */
    val driverGlanceS: Double? = null,
    /** Seconds with eyes closed in those 3 s. */
    val driverEyesClosedS: Double? = null,
    /**
     * What the driver's state added to a risky event (from the cabin camera, the few seconds
     * before it): "drowsy" or "distracted", else null. A near miss with one of these is a
     * compound event: driver state + the traffic situation.
     */
    val driverFactor: String? = null,
    /** Sightings: what was asked for, and the saved photo of the match (file path). */
    val note: String? = null,
    val photo: String? = null,
) {
    val durationS get() = (endMs - startMs) / 1000.0
    val needsReview get() = type != ManeuverType.LANE_CHANGE_SMOOTH && type != ManeuverType.SIGHTING
    val sideName get() = if (side > 0) "left" else if (side < 0) "right" else "ahead"

    companion object {
        /** A watch-task match as an event (shown in the events list with its photo). */
        fun sighting(t: Long, speedKmh: Double, side: Int, note: String, photo: String?) = ManeuverEvent(
            ManeuverType.SIGHTING, side, t, t + 1_000, speedKmh, 0.0, 0.0, 0.0, 0.0, 0.0, false, false, note = note, photo = photo,
        )
    }
}

/**
 * Detects quick lane changes, aborted lane changes, drift-then-correction and (un)signaled
 * calm lane changes from the phone's yaw rate, following the design doc:
 *  1. road turn rate = centered 16 s average of the yaw rate; driver's part r_d = r − road
 *     (the design doc said 6 s, but that eats most of a calm 5 s lane change);
 *  2. heading error ψ = ∫ r_d dt, sideways offset y = ∫ v sin ψ dt (+ = left);
 *  3. an event is a stretch where |ψ| rises above 0.5°, classified by the shape of y.
 * Everything is evaluated [DELAY_MS] behind real time (the centered average needs the future),
 * and each event is reported [SETTLE_MS] after it ends, once the busy-wheel phase is known.
 */
class ManeuverDetector(
    private val onEvent: (ManeuverEvent) -> Unit = {},
) {
    /** The delayed, processed sample, for logging. */
    data class Debug(val timeMs: Long, val roadDps: Double, val driverDps: Double, val psiDeg: Double, val yM: Double, val bad: Boolean)

    private class P(
        val s: ManeuverSample,
        val road: Double,
        val rd: Double,
        val psi: Double,
        val y: Double,
        val bad: Boolean,
        val latSmooth: Double,
    )

    private val raw = ArrayDeque<ManeuverSample>()
    private val hist = ArrayDeque<P>()
    private var psi = 0.0
    private var y = 0.0
    private var latSmooth = 0.0
    private var lastT = 0L
    private var segStart: Long? = null     // index in hist (absolute counter) where |ψ| went active
    private var quietSince: Long? = null
    private var waitQuiet = false          // after a too-long stretch: wait for ψ to settle first
    private var counter = 0L               // absolute index of hist.last()
    private val pending = mutableListOf<ManeuverEvent>()
    private val candidates = mutableListOf<Pair<Long, Long>>()
    private var lastEmittedEnd = Long.MIN_VALUE / 2

    // Driver's usual steering reversal rate at speed (per 10 s), learned over the trip.
    private var usualReversalsPer10s: Double? = null
    private var reversalLearnSince = 0L

    var lastDebug: Debug? = null; private set
    /** Thresholds the driver's objections have tightened (see [ManeuverTuning]). */
    var tuning = ManeuverTuning()
    /** Why a stretch of steering was not reported (for the app log while tuning). */
    var trace: (String) -> Unit = {}
    val events = mutableListOf<ManeuverEvent>()

    private val fitter = LaneChangeFitter().apply { onFit = ::onFit }
    private var cluster: LaneChangeFitter.Fit? = null
    private var decidedEnd = Long.MIN_VALUE
    private val signalLog = ArrayDeque<Triple<Long, Boolean, Boolean>>()
    private var realNow = 0L

    fun add(s: ManeuverSample) {
        if (s.turnLeft || s.turnRight) signalLog.addLast(Triple(s.timeMs, s.turnLeft, s.turnRight))
        while (signalLog.isNotEmpty() && s.timeMs - signalLog.first().first > 60_000) signalLog.removeFirst()
        fitter.add(s)
        // Lane changes come from the fitter in real time: report them now, not when the
        // smoothed pipeline below (which runs HALF_WINDOW_MS behind) catches up.
        realNow = s.timeMs
        flush(lastT)
        raw.addLast(s)
        while (raw.isNotEmpty() && s.timeMs - raw.first().timeMs > 2 * HALF_WINDOW_MS + 1_000) raw.removeFirst()
        // Process the sample that now has HALF_WINDOW_MS of future behind it.
        val target = raw.lastOrNull { it.timeMs <= s.timeMs - HALF_WINDOW_MS } ?: return
        if (target.timeMs <= lastT) return
        var sum = 0.0; var n = 0
        for (r in raw) if (abs(r.timeMs - target.timeMs) <= HALF_WINDOW_MS) { sum += r.yawDps; n++ }
        // Only trust the average once the window is (nearly) full on both sides.
        if (raw.first().timeMs > target.timeMs - HALF_WINDOW_MS + 200) { lastT = target.timeMs; return }
        process(target, sum / n)
    }

    private fun process(s: ManeuverSample, road: Double) {
        val dt = if (lastT == 0L) 0.05 else ((s.timeMs - lastT) / 1000.0).coerceIn(0.001, 0.5)
        lastT = s.timeMs
        val v = (s.speedKmh ?: 0.0) / 3.6
        val rd = s.yawDps - road
        // Leaks keep baseline errors (a bend entered, warm-up) from holding the detector "busy".
        // ψ here only finds stretches of activity; each stretch is measured again in classify().
        psi += rd * dt - psi * dt / PSI_LEAK_S
        y += v * sin(psi * PI / 180) * dt - y * dt / Y_LEAK_S
        latSmooth += dt / (0.2 + dt) * (s.latG - latSmooth)
        val predicted = -v * s.yawDps * PI / 180 / G
        val bad = v > 5 && abs(latSmooth - predicted) > 0.05
        hist.addLast(P(s, road, rd, psi, y, bad, latSmooth))
        counter++
        while (hist.isNotEmpty() && s.timeMs - hist.first().s.timeMs > HISTORY_MS) hist.removeFirst()
        lastDebug = Debug(s.timeMs, road, rd, psi, y, bad)

        learnReversals(s.timeMs, v)
        segment(s.timeMs, v)
        val due = candidates.filter { s.timeMs - it.second >= AFTER_WINDOW_MS }
        candidates -= due.toSet()
        due.forEach { (a, b) -> classify(a, b) }
        flush(s.timeMs)
    }

    private fun idx(abs: Long): Int = (abs - (counter - hist.size + 1)).toInt()

    private fun segment(now: Long, v: Double) {
        val cur = hist.last()
        val active = abs(cur.psi) > ACTIVE_DEG
        val start = segStart
        if (waitQuiet) { if (abs(cur.psi) < QUIET_DEG) waitQuiet = false; return }
        if (start == null) {
            if (active && v * 3.6 >= MIN_KMH - 5) {
                // Walk back to where the heading began to move.
                var i = hist.size - 1
                while (i > 0 && abs(hist[i - 1].psi) > ONSET_DEG && sign(hist[i - 1].psi) == sign(cur.psi) &&
                    cur.s.timeMs - hist[i - 1].s.timeMs < MAX_ONSET_MS) i--
                segStart = counter - (hist.size - 1 - i)
                quietSince = null
            }
            return
        }
        if (abs(cur.psi) < QUIET_DEG) {
            val q = quietSince ?: now.also { quietSince = it }
            if (now - q >= QUIET_HOLD_MS) {
                val i0 = idx(start)
                val endIdx = hist.indexOfLast { it.s.timeMs <= q }
                segStart = null; quietSince = null
                // Classified a few seconds later, once the road after the stretch is known.
                if (i0 >= 0 && endIdx > i0) candidates += hist[i0].s.timeMs to hist[endIdx].s.timeMs
                return
            }
        } else quietSince = null
        // A "maneuver" longer than 15 s is a curve or a ramp, not a lane change.
        val i0 = idx(start)
        if (i0 < 0 || now - hist[i0].s.timeMs > MAX_EVENT_MS) { segStart = null; quietSince = null; waitQuiet = true }
    }

    /** A history point with heading and offset recomputed against a local road baseline. */
    private class R(val p: P, val rd: Double, val psi: Double, val v: Double, val dt: Double) {
        val t get() = p.s.timeMs
        /** Sideways offset (m) measured from the start of the stretch, against the heading there. */
        var y = 0.0
        /** Lateral g from speed × turn rate: the gyro matched GPS heading changes within 1 % on the
         *  Dec 2 drives, while the phone's accelerometer read ~25 % low in bends (road banking). */
        val latG get() = -v * p.s.yawDps * PI / 180 / G
    }

    /** Sideways offset between two points of [ref], with the heading at [from] taken as straight ahead. */
    private fun yBetween(ref: List<R>, from: Int, to: Int): Double {
        val h0 = ref[from].psi
        var y = 0.0
        for (k in from + 1..to) y += ref[k].v * sin((ref[k].psi - h0) * PI / 180) * ref[k].dt
        return y
    }

    /**
     * The detection stream's centered average leaves small opposite "tails" around every maneuver,
     * which add up to metres of fake offset. So each stretch is measured again against the road's
     * turn rate just before and just after it, joined by a straight line.
     */
    private fun classify(tStart: Long, tEnd: Long) {
        val before = hist.filter { it.s.timeMs in (tStart - AFTER_WINDOW_MS)..(tStart - 500) }.map { it.s.yawDps }
        val after = hist.filter { it.s.timeMs in (tEnd + 500)..(tEnd + AFTER_WINDOW_MS) }.map { it.s.yawDps }
        if (before.size < 10 || after.size < 10) return
        val rb = before.average(); val ra = after.average()
        // Entering or leaving a bend: a lane change leaves the road's turn rate where it was.
        if (abs(ra - rb) > ROAD_CHANGE_DPS) { trace("skip $tStart: road turn rate went %.1f → %.1f °/s (bend)".format(rb, ra)); return }
        val tb = tStart - AFTER_WINDOW_MS / 2; val ta = tEnd + AFTER_WINDOW_MS / 2
        fun roadAt(t: Long) = when {
            t <= tb -> rb
            t >= ta -> ra
            else -> rb + (ra - rb) * (t - tb) / (ta - tb).toDouble()
        }
        val pts = hist.filter { it.s.timeMs in (tStart - CREEP_MAX_MS - 500)..(tEnd + 500) }
        if (pts.size < 2) return
        val ref = ArrayList<R>(pts.size)
        var ps = 0.0; var last = pts.first().s.timeMs
        for (p in pts) {
            val dt = (p.s.timeMs - last) / 1000.0; last = p.s.timeMs
            val v = (p.s.speedKmh ?: 0.0) / 3.6
            val rd = p.s.yawDps - roadAt(p.s.timeMs)
            ps += rd * dt
            ref += R(p, rd, ps, v, dt)
        }
        // Trim to where the refined heading really moved; measure from just before that.
        val inWin = ref.indices.filter { ref[it].t in (tStart - 500)..(tEnd + 500) }
        if (inWin.isEmpty()) return
        val moving = inWin.filter { abs(ref[it].psi - ref[inWin.first()].psi) > QUIET_DEG }
        if (moving.isEmpty()) return
        val psiRef = ref[inWin.first()].psi
        val a = maxOf(inWin.first(), moving.first() - 1); val b = minOf(inWin.last(), moving.last() + 1)
        val span = ref.subList(a, b + 1)
        // Offsets measured against the heading just before the stretch (an earlier version
        // integrated from 10 s back, so any heading error there became metres of fake offset).
        run { var yy = 0.0; for (k in span.indices) { if (k > 0) yy += span[k].v * sin((span[k].psi - psiRef) * PI / 180) * span[k].dt; span[k].y = yy } }
        val t0 = span.first().t
        val t1 = span.last().t
        if (span.any { it.p.s.phoneMoving }) { trace("skip $t0: phone moved"); return }
        val speeds = span.mapNotNull { it.p.s.speedKmh }
        if (speeds.isEmpty()) return
        val speed = speeds.average()
        if (speed < MIN_KMH) return
        // Took a ramp or turned: the GPS heading changed for good.
        val h0 = headingNear(t0 - 3_000)
        val h1 = headingNear(t1 + 3_000)
        if (h0 != null && h1 != null && abs(angleDiff(h1, h0)) > RAMP_DEG) { trace("skip $t0: heading changed (ramp/turn)"); return }

        val y0 = span.first().y
        val dy = span.last().y - y0
        val peakP = span.maxBy { abs(it.y - y0) }
        val peak = peakP.y - y0
        val psiPeak = span.maxBy { abs(it.psi - psiRef) }.psi - psiRef
        val psiEnd = span.last().psi - psiRef
        val peakLat = span.maxOf { abs(it.latG) }
        // Jerk over 0.2 s steps, so gyro noise doesn't read as jerk.
        var jerk = 0.0
        for (k in 4 until span.size) {
            val dt = (span[k].t - span[k - 4].t) / 1000.0
            if (dt > 0) jerk = maxOf(jerk, abs(span[k].latG - span[k - 4].latG) / dt)
        }
        val mismatch = span.count { it.p.bad } * 100.0 / span.size
        val lobes = lobes(span.map { it.psi - psiRef })
        val (reversals, _) = steering(span.map { it.p.s })

        fun signals(side: Int): Pair<Boolean, Boolean> {
            val window = hist.filter { it.s.timeMs in (t0 - SIGNAL_BEFORE_MS)..t1 }.map { it.s }
            val left = window.any { it.turnLeft }
            val right = window.any { it.turnRight }
            val matching = if (side > 0) left else right
            val other = if (side > 0) right else left
            return matching to (other && !matching)
        }

        val absDy = abs(dy)
        trace("stretch $t0..$t1: dy %.2f m, peak %.2f m, ψ %.1f° (end %.1f°), %.2f g, jerk %.2f g/s, lobes $lobes".format(dy, peak, psiPeak, psiEnd, peakLat, jerk))
        // A lane change or a correction ends lined up with the road again.
        if (abs(psiEnd) > END_HEADING_DEG) { trace("skip $t0: heading didn't come back (%.1f°)".format(psiEnd)); return }
        // 2. Drift then correction: slow creep before the event, then a snap back.
        if (speed >= DRIFT_MIN_KMH) {
            val snapDir = sign(psiPeak)                 // the correction heads this way
            val tPeakRate = span.maxBy { abs(it.rd) }
            // Time from the start of the correction to the largest heading change.
            val snapS = (span.maxBy { abs(it.psi - psiRef) }.t - t0) / 1000.0
            var creep = 0.0; var creepFrom = t0
            for (tau in (CREEP_MIN_MS..CREEP_MAX_MS step 500)) {
                val i = ref.indexOfLast { it.t <= t0 - tau }.takeIf { it >= 0 && t0 - tau - ref[it].t < 500 } ?: continue
                val c = yBetween(ref, i, a) * -snapDir
                if (c > creep) { creep = c; creepFrom = t0 - tau }
            }
            if (creep >= tuning.driftCreepM && snapS <= SNAP_MAX_S && abs(tPeakRate.rd) >= SNAP_MIN_DPS) {
                val creepPts = ref.filter { it.t in creepFrom until t0 }
                val (creepRev, creepRate) = steering(creepPts.map { it.p.s })
                val creepLat = creepPts.maxOfOrNull { abs(it.latG) } ?: 0.0
                val quietWheel = creepRev <= 1 && (creepRate == null || creepRate < CREEP_STEER_DPS)
                val sharper = peakLat >= maxOf(0.05, 1.5 * creepLat)
                if (quietWheel && sharper) {
                    val side = -snapDir.toInt()          // the side it drifted toward
                    val (signaled, wrong) = signals(side)
                    add(
                        ManeuverEvent(
                            ManeuverType.DRIFT_CORRECTED, side, creepFrom, t1, speed, dy, peak, psiPeak, peakLat, jerk, signaled, wrong,
                            creepM = creep, creepSteerRateDps = creepRate, steerReversals = reversals, mismatchPct = mismatch,
                        ),
                    )
                    return
                }
            }
        }

    }

    /**
     * Lane changes and aborted ones come from the template fitter. Overlapping fits are one
     * maneuver: keep the strongest, and decide once nothing overlapping has come for a while.
     */
    private fun onFit(f: LaneChangeFitter.Fit) {
        val strongEnough = when (f.kind) {
            LaneChangeFitter.Kind.LANE -> abs(f.sizeM) in FIT_LANE_MIN_M..FIT_LANE_MAX_M && abs(f.t) >= minOf(tuning.laneT, tuning.unsignaledT, tuning.quickT)
            LaneChangeFitter.Kind.ABORT -> abs(f.sizeM) in ABORT_MIN_M..ABORT_MAX_M && abs(f.t) >= tuning.abortT
            LaneChangeFitter.Kind.CURVE -> false
        }
        val c = cluster
        // Decide as soon as the road after the best fit has been seen (plus a short hold for a
        // stronger overlapping fit), rather than waiting for the next unrelated window.
        val now = fitter.bins.lastOrNull()?.timeMs ?: f.endMs
        if (c != null && (f.startMs > c.endMs + FIT_GAP_MS || now > c.endMs + LaneChangeFitter.AFTER_BINS * LaneChangeFitter.BIN_MS + DECIDE_HOLD_MS)) {
            if (decide(c)) decidedEnd = c.endMs
            cluster = null
        }
        if (!strongEnough) return
        // A longer window over the maneuver just reported is the same maneuver, not a new one.
        if (cluster == null && f.startMs < decidedEnd) return
        val cur = cluster
        if (cur == null || abs(f.t) > abs(cur.t)) cluster = f
    }

    /** Returns true when the fit became an event. */
    private fun decide(f: LaneChangeFitter.Fit): Boolean {
        val side = if (f.sizeM > 0) 1 else -1
        val win = signalLog.filter { it.first in (f.startMs - SIGNAL_BEFORE_MS)..f.endMs }
        val left = win.any { it.second }; val right = win.any { it.third }
        val signaled = if (side > 0) left else right
        val wrong = (if (side > 0) right else left) && !signaled
        val speed = f.speedMs * 3.6
        if (speed < MIN_KMH) return false
        val steerPts = fitter.bins.filter { it.timeMs in f.startMs..f.endMs }
            .mapNotNull { b -> b.steerDeg?.let { ManeuverSample(b.timeMs, 0.0, 0.0, null, it, b.steerTimeMs) } }
        val reversals = steering(steerPts).first
        trace("fit ${f.kind} at ${f.startMs}: %.1f m in %.1f s, t %.1f, rms %.2f°/s, road change %.2f°/s vs peak %.2f°/s, %.0f km/h, signal %s".format(
            f.sizeM, f.durationS, f.t, f.rmsDps, f.roadChangeDps, f.peakYawDps, speed, if (signaled) "yes" else if (wrong) "wrong side" else "no"))
        // Entering or leaving a bend leaves an S-shaped residue too, but the road's own turn rate
        // then changes across the window. On the Dec 2 drives signaled lane changes had a road
        // change under ~1× the maneuver's peak yaw rate; most unsignaled look-alikes were 1.5–5×.
        val bendLike = abs(f.roadChangeDps) > ROAD_CHANGE_RATIO * f.peakYawDps
        if (bendLike && !signaled) { trace("bend-like candidate at ${f.startMs} not reported"); return false }
        val type = when (f.kind) {
            LaneChangeFitter.Kind.ABORT -> ManeuverType.ABORTED_LANE_CHANGE
            LaneChangeFitter.Kind.CURVE -> return false
            LaneChangeFitter.Kind.LANE -> when {
                f.durationS <= QUICK_FIT_S || f.peakLatG > QUICK_G -> ManeuverType.QUICK_LANE_CHANGE
                signaled -> ManeuverType.LANE_CHANGE_SMOOTH
                // Unsignaled needs a cleaner fit: a bend can leave a weak S-shaped residue.
                abs(f.t) >= tuning.unsignaledT && speed >= UNSIGNALED_MIN_KMH -> ManeuverType.LANE_CHANGE_UNSIGNALED
                else -> { trace("weak unsignaled candidate at ${f.startMs} not reported"); return false }
            }
        }
        if (type == ManeuverType.LANE_CHANGE_SMOOTH && abs(f.t) < tuning.laneT) return false
        if (type == ManeuverType.QUICK_LANE_CHANGE && abs(f.t) < (if (signaled) tuning.laneT else tuning.quickT)) {
            trace("weak quick candidate at ${f.startMs} not reported"); return false
        }
        add(
            ManeuverEvent(
                type, side, f.startMs, f.endMs, speed,
                netOffsetM = if (f.kind == LaneChangeFitter.Kind.LANE) f.sizeM else 0.0,
                peakOffsetM = f.sizeM, peakHeadingDeg = f.peakHeadingDeg, peakLatG = f.peakLatG,
                peakJerkGps = 0.0, signaled = signaled, wrongSignal = wrong, steerReversals = reversals,
                fitT = f.t,
            ),
        )
        return true
    }

    /** Heading-error lobes: stretches of |ψ| > 0.5° that alternate in sign. */
    private fun lobes(psis: List<Double>): Int {
        var n = 0; var last = 0.0
        for (p in psis) if (abs(p) > ACTIVE_DEG && sign(p) != last) { n++; last = sign(p) }
        return n
    }

    /** Reversals (direction changes larger than 2°) and the typical steering rate (deg/s) over [pts]. */
    private fun steering(pts: List<ManeuverSample>): Pair<Int, Double?> {
        val reads = pts.filter { it.steerDeg != null && it.steerTimeMs != null }.distinctBy { it.steerTimeMs }
        if (reads.size < 2) return 0 to null
        var reversals = 0
        var dir = 0
        var extreme = reads.first().steerDeg!!
        val rates = mutableListOf<Double>()
        for (k in 1 until reads.size) {
            val a = reads[k - 1]; val b = reads[k]
            val dt = (b.steerTimeMs!! - a.steerTimeMs!!) / 1000.0
            if (dt > 0) rates += abs(b.steerDeg!! - a.steerDeg!!) / dt
            val d = b.steerDeg!! - extreme
            when {
                dir >= 0 && d > 0 -> { extreme = b.steerDeg; if (dir == 0 && d > REVERSAL_DEG) dir = 1 }
                dir <= 0 && d < 0 -> { extreme = b.steerDeg; if (dir == 0 && d < -REVERSAL_DEG) dir = -1 }
                dir > 0 && d < -REVERSAL_DEG -> { reversals++; dir = -1; extreme = b.steerDeg }
                dir < 0 && d > REVERSAL_DEG -> { reversals++; dir = 1; extreme = b.steerDeg }
            }
        }
        return reversals to rates.sorted().getOrNull(rates.size / 2)
    }

    private fun learnReversals(now: Long, v: Double) {
        if (v * 3.6 < MIN_KMH) { reversalLearnSince = 0; return }
        if (reversalLearnSince == 0L) reversalLearnSince = now
        if (now - reversalLearnSince < 30_000) return
        reversalLearnSince = now
        val pts = hist.filter { it.s.timeMs > now - 30_000 }.map { it.s }
        val per10 = steering(pts).first / 3.0
        usualReversalsPer10s = usualReversalsPer10s?.let { it * 0.8 + per10 * 0.2 } ?: per10
    }

    private fun add(e: ManeuverEvent) { pending += e }

    /** End of a drive: report everything still waiting (busy-wheel phase may be cut short). */
    fun finish() {
        cluster?.let { decide(it) }; cluster = null
        val end = hist.lastOrNull()?.s?.timeMs ?: return
        candidates.toList().also { candidates.clear() }.forEach { (a, b) -> classify(a, b) }
        realNow = Long.MAX_VALUE / 4
        flush(Long.MAX_VALUE / 4, end)
    }

    /** Report events once 15 s have passed after them; candidates within 8 s count as one. */
    private fun flush(now: Long, @Suppress("UNUSED_PARAMETER") histEnd: Long = now) {
        pending.sortBy { it.startMs }
        // Drift waits 15 s (on the delayed pipeline's clock, [now]) for the busy-wheel phase;
        // the rest are reported as soon as they are found (live chip).
        fun ready(e: ManeuverEvent) = if (e.type == ManeuverType.DRIFT_CORRECTED) now - e.endMs >= SETTLE_MS else realNow >= e.endMs
        while (true) {
            val first = pending.firstOrNull(::ready) ?: break
            pending.remove(first)
            val group = mutableListOf(first)
            while (true) {
                val next = pending.firstOrNull { ready(it) && it.startMs >= first.startMs && it.startMs - group.last().endMs < MERGE_MS } ?: break
                pending.remove(next); group += next
            }
            val best = group.maxWith(compareBy<ManeuverEvent> { it.type.severity }.thenBy { it.peakLatG })
            if (best.startMs - lastEmittedEnd < MERGE_MS && best.type.severity <= 1) continue
            val after = hist.filter { it.s.timeMs in best.endMs..(best.endMs + SETTLE_MS) }.map { it.s }
            val rev = steering(after).first / (SETTLE_MS / 10_000.0)
            val usual = usualReversalsPer10s
            val ratio = if (usual != null && usual > 0.1) rev / usual else null
            val e = best.copy(busyAfterRatio = ratio, merged = group.size - 1)
            lastEmittedEnd = e.endMs
            events += e
            onEvent(e)
        }
    }

    private fun headingNear(t: Long): Double? = hist.lastOrNull { it.s.timeMs <= t && it.s.headingDeg != null }?.s?.headingDeg
    private fun angleDiff(a: Double, b: Double): Double { var d = (a - b) % 360; if (d > 180) d -= 360; if (d < -180) d += 360; return d }

    companion object {
        const val HALF_WINDOW_MS = 8_000L
        const val DELAY_MS = HALF_WINDOW_MS
        const val SETTLE_MS = 15_000L
        const val AFTER_WINDOW_MS = 4_000L
        const val MERGE_MS = 8_000L
        const val HISTORY_MS = 45_000L
        const val MAX_EVENT_MS = 15_000L
        const val MAX_ONSET_MS = 3_000L
        const val PSI_LEAK_S = 6.0
        const val Y_LEAK_S = 30.0
        const val ACTIVE_DEG = 0.5
        const val ONSET_DEG = 0.15
        const val QUIET_DEG = 0.3
        const val QUIET_HOLD_MS = 800L
        const val MIN_KMH = 50.0
        const val DRIFT_MIN_KMH = 60.0
        const val RAMP_DEG = 8.0
        const val FIT_LANE_MIN_M = 1.5
        const val FIT_LANE_MAX_M = 6.0
        const val FIT_T_MIN = 6.0
        const val FIT_T_UNSIGNALED = 10.0
        const val FIT_T_ABORT = 8.0
        const val FIT_GAP_MS = 4_000L
        /** Wait this long after a fit's window closes for a stronger overlapping one. */
        const val DECIDE_HOLD_MS = 600L
        const val QUICK_FIT_S = 3.0
        const val ROAD_CHANGE_RATIO = 0.8
        /** Two-lane roads start around here; below it an S-bend is far likelier than a lane change. */
        const val UNSIGNALED_MIN_KMH = 70.0
        const val END_HEADING_DEG = 1.5
        const val ROAD_CHANGE_DPS = 0.4
        const val LANE_MIN_M = 2.2
        const val LANE_MAX_M = 5.0
        const val QUICK_S = 3.0
        const val QUICK_G = 0.20
        const val SIGNAL_BEFORE_MS = 3_000L
        const val ABORT_RETURN_M = 0.6
        const val ABORT_MIN_M = 0.6
        const val ABORT_MAX_M = 2.5
        const val ABORT_MAX_S = 4.0
        const val ABORT_JERK = 0.3
        const val CREEP_MIN_MS = 2_000L
        const val CREEP_MAX_MS = 10_000L
        const val CREEP_MIN_M = 0.4
        const val CREEP_STEER_DPS = 2.0
        const val SNAP_MAX_S = 1.0
        const val SNAP_MIN_DPS = 2.0
        const val REVERSAL_DEG = 2.0
        const val G = 9.80665
    }
}

/**
 * Detection thresholds that adapt to the driver's feedback: every event counts as right unless
 * the driver objects; an objection makes that kind of event stricter, and a drive with
 * unobjected events of a kind slowly eases it back toward the default.
 */
data class ManeuverTuning(
    val laneT: Double = ManeuverDetector.FIT_T_MIN,
    val unsignaledT: Double = ManeuverDetector.FIT_T_UNSIGNALED,
    val quickT: Double = ManeuverDetector.FIT_T_UNSIGNALED,
    val abortT: Double = ManeuverDetector.FIT_T_ABORT,
    val driftCreepM: Double = ManeuverDetector.CREEP_MIN_M,
) {
    fun objected(type: ManeuverType): ManeuverTuning = when (type) {
        ManeuverType.LANE_CHANGE_SMOOTH -> copy(laneT = minOf(laneT + 0.5, ManeuverDetector.FIT_T_MIN + 4))
        ManeuverType.LANE_CHANGE_UNSIGNALED -> copy(unsignaledT = minOf(unsignaledT + 1.0, ManeuverDetector.FIT_T_UNSIGNALED + 6))
        ManeuverType.QUICK_LANE_CHANGE -> copy(quickT = minOf(quickT + 1.0, ManeuverDetector.FIT_T_UNSIGNALED + 6))
        ManeuverType.ABORTED_LANE_CHANGE -> copy(abortT = minOf(abortT + 1.0, ManeuverDetector.FIT_T_ABORT + 6))
        ManeuverType.DRIFT_CORRECTED -> copy(driftCreepM = minOf(driftCreepM + 0.1, 1.0))
        else -> this   // camera / braking events: fixed thresholds for now (objections are logged)
    }

    /** A kind that was flagged and not objected to during a drive: ease back a little. */
    fun accepted(type: ManeuverType): ManeuverTuning = when (type) {
        ManeuverType.LANE_CHANGE_SMOOTH -> copy(laneT = maxOf(laneT - 0.1, ManeuverDetector.FIT_T_MIN))
        ManeuverType.LANE_CHANGE_UNSIGNALED -> copy(unsignaledT = maxOf(unsignaledT - 0.2, ManeuverDetector.FIT_T_UNSIGNALED))
        ManeuverType.QUICK_LANE_CHANGE -> copy(quickT = maxOf(quickT - 0.2, ManeuverDetector.FIT_T_UNSIGNALED))
        ManeuverType.ABORTED_LANE_CHANGE -> copy(abortT = maxOf(abortT - 0.2, ManeuverDetector.FIT_T_ABORT))
        ManeuverType.DRIFT_CORRECTED -> copy(driftCreepM = maxOf(driftCreepM - 0.02, ManeuverDetector.CREEP_MIN_M))
        else -> this
    }

    fun encode() = listOf(laneT, unsignaledT, quickT, abortT, driftCreepM).joinToString(",")

    companion object {
        fun decode(s: String?): ManeuverTuning? {
            val v = s?.trim()?.split(",")?.mapNotNull { it.toDoubleOrNull() } ?: return null
            return if (v.size == 5) ManeuverTuning(v[0], v[1], v[2], v[3], v[4]) else null
        }

        /** Smoothness 0–100: calm signaled lane changes raise it, flagged events lower it. */
        fun smoothness(events: List<ManeuverEvent>): Int {
            val good = 1 + events.count { it.type == ManeuverType.LANE_CHANGE_SMOOTH }
            val bad = events.sumOf {
                when (it.type) {
                    ManeuverType.LANE_CHANGE_SMOOTH -> 0.0
                    ManeuverType.LANE_CHANGE_UNSIGNALED -> 1.0
                    ManeuverType.QUICK_LANE_CHANGE -> 1.5
                    ManeuverType.ABORTED_LANE_CHANGE -> 2.5
                    ManeuverType.DRIFT_CORRECTED -> 4.0
                    ManeuverType.HARD_BRAKE -> 2.0
                    ManeuverType.HARSH_CORNERING -> 1.5
                    ManeuverType.STEERING_REVERSAL -> 2.5
                    ManeuverType.TAILGATING -> 1.0
                    ManeuverType.UNSAFE_LANE_CHANGE -> 4.0
                    ManeuverType.CLOSE_CALL, ManeuverType.EVASIVE_SWERVE -> 5.0
                    ManeuverType.NEAR_MISS, ManeuverType.NEAR_MISS_SWERVE -> 6.0
                    ManeuverType.DISTRACTED -> 3.0
                    ManeuverType.DROWSY -> 4.0
                    ManeuverType.SIGHTING -> 0.0
                }
            }
            return (100.0 * good / (good + bad)).toInt()
        }
    }
}
