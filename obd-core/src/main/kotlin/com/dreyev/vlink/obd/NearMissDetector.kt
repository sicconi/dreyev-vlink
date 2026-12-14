package com.dreyev.vlink.obd

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sin

/** What the road camera saw at one moment, reduced to what [NearMissDetector] needs. */
data class RoadView(
    /** When the frame was taken; a new value means a new frame. */
    val timeMs: Long,
    /** Car's offset from our lane's center (m, + = right of center); null when both lane lines aren't known. */
    val laneOffsetM: Double?,
    /** The nearest vehicle, person or animal in our path, if any. */
    val leadLabel: String? = null,
    val leadDistanceM: Double? = null,
    /** Time to collision with it (s); null when not closing. */
    val leadTtcS: Double? = null,
)

/** One 20 Hz sample for [NearMissDetector]. */
data class NearMissSample(
    val timeMs: Long,
    val speedKmh: Double?,
    /** Forward acceleration from the phone (g; braking is negative); null when unknown. */
    val longG: Double?,
    /** Car turn rate (°/s, + = turning left). */
    val yawDps: Double,
    val turnLeft: Boolean = false,
    val turnRight: Boolean = false,
    /** The phone moved in its mount: its gyro and accelerometer don't show the car right now. */
    val phoneMoving: Boolean = false,
    /** The latest camera view; null when the road camera isn't running or its last frame is old. */
    val road: RoadView? = null,
)

/**
 * Close calls from the road camera plus braking and steering:
 *  - **Near miss**: braking (≥ [MODERATE_G]) around which the vehicle ahead in our path came
 *    within [NEAR_TTC_S] of a collision; **with swerve** when we also steered sharply away
 *    (gyro: a sideways move of ≥ [SWERVE_M], or the camera saw us leave the lane center).
 *  - **Hard braking** (≥ [HARD_G] for [HARD_MS]) without a short time to collision.
 *  - **Evasive swerve**: a sharp steer (≥ [SWERVE_DPS] beyond the road's own turn) right after
 *    a short time to collision, without braking.
 *  - **Close call**: time to collision under [CLOSE_TTC_S] for a few frames with no reaction.
 *  - **Lane changes seen by the camera**: our lane offset jumps from one side to the other when
 *    the lane lines move under the car. Each crossing gets its sideways speed and the gap to the
 *    vehicle ahead in the new lane; a gap under [TIGHT_HEADWAY_S] (or TTC under [TIGHT_TTC_S])
 *    makes it a lane change into a tight gap. Gyro events from [ManeuverDetector] are matched to
 *    crossings with [annotate]; crossings the gyro missed are reported on their own.
 *
 *  - **Harsh cornering**: speed × yaw rate ≥ [CORNER_G] for [CORNER_MS] (the phone's own lateral g
 *    reads low in banked bends, so it isn't used).
 *  - **Rapid steering reversal** (SHRP2's yaw trigger): yaw rate swings from ±[REVERSAL_DPS] to the
 *    opposite ±[REVERSAL_DPS] within [REVERSAL_MS] at ≥ [REVERSAL_MIN_KMH], with no near miss around it.
 *  - **Following too close**: gap to the vehicle ahead under [TAILGATE_S] for [TAILGATE_MS] at
 *    ≥ [TAILGATE_MIN_KMH]; for the trip summary, not a live alert.
 *
 * Times to collision are checked against our speed (a vehicle ahead can't close faster than we
 * drive plus a little), which drops most box-jitter TTCs. Feed [add] at ~20 Hz, in time order.
 */
class NearMissDetector(private val onEvent: (ManeuverEvent) -> Unit) {
    var trace: (String) -> Unit = {}

    private val hist = ArrayDeque<NearMissSample>()
    /** One entry per new camera frame: (time, view, our speed in m/s). */
    private val views = ArrayDeque<Triple<Long, RoadView, Double?>>()
    private val offsets = ArrayDeque<Pair<Long, Double>>()
    private var lastViewT = Long.MIN_VALUE
    private var newView = false
    private var quietUntil = 0L
    private var now = 0L

    private class Brake(val startMs: Long, val speedKmh: Double, val yawBase: Double, val offBase: Double?) {
        var peakG = 0.0; var hardMs = 0L; var endMs = 0L; var lowSince = 0L
        var psi = 0.0; var y = 0.0; var maxY = 0.0; var peakYawDev = 0.0; var camMove = 0.0
        var crossed = 0
    }
    private var brake: Brake? = null

    private class Swerve(val startMs: Long, val side: Int, val speedKmh: Double, val ttcBefore: Lead, val baseDps: Double) {
        var peakYawDev = 0.0; var endMs = startMs
        /** Heading change against the road's turn rate before the swerve (°): near 0 when we steered out and back. */
        var netDeg = 0.0; var lastT = startMs
    }
    private var swerve: Swerve? = null

    private class Close(val startMs: Long, val speedKmh: Double) { var endMs = startMs; var lead = Lead() }
    private var close: Close? = null
    private var closeRun = 0

    /** The closest approach to the vehicle ahead over a stretch of time. */
    data class Lead(val ttcS: Double? = null, val headwayS: Double? = null, val distanceM: Double? = null, val label: String? = null)

    private class Crossing(val tMs: Long, val side: Int, val speedKmh: Double) {
        var startMs = tMs; var endMs = tMs; var lateralMps: Double? = null; var signaled = false
        var after = Lead(); var before = Lead()
        var confirmed = 0; var finalized = false; var claimed = false
        val tight get() = (after.ttcS ?: 99.0) <= TIGHT_TTC_S || (after.headwayS ?: 99.0) <= TIGHT_HEADWAY_S
    }
    private val crossings = ArrayList<Crossing>()

    private class Corner(val startMs: Long, val side: Int, val speedKmh: Double) { var endMs = startMs; var peakG = 0.0; var heldMs = 0L }
    private var corner: Corner? = null
    private var cornerQuietUntil = 0L

    /** Last time the yaw rate was beyond +/-[REVERSAL_DPS], per sign. */
    private var lastPosYawT = Long.MIN_VALUE / 2
    private var lastNegYawT = Long.MIN_VALUE / 2
    private class Reversal(val tMs: Long, val side: Int, val speedKmh: Double, val swingDps: Double)
    private var reversal: Reversal? = null
    private var reversalQuietUntil = 0L
    /** Near-miss style events already reported (start, end): a reversal inside one is part of it. */
    private val reported = ArrayDeque<Pair<Long, Long>>()

    private class Tailgate(val startMs: Long, val speedKmh: Double) { var endMs = startMs; var minHeadway = 99.0; var minDist = 99.0; var label: String? = null; var okSince = 0L }
    private var tailgate: Tailgate? = null
    private var tailgateCandidate = 0L
    private var tailgateQuietUntil = 0L

    fun add(s: NearMissSample) {
        now = s.timeMs
        hist.addLast(s)
        while (hist.isNotEmpty() && s.timeMs - hist.first().timeMs > HIST_MS) hist.removeFirst()
        val r = s.road
        newView = r != null && r.timeMs != lastViewT
        if (r != null && newView) {
            lastViewT = r.timeMs
            views.addLast(Triple(r.timeMs, r, s.speedKmh?.div(3.6)))
            while (views.isNotEmpty() && r.timeMs - views.first().first > HIST_MS) views.removeFirst()
            r.laneOffsetM?.let { onOffset(r.timeMs, it, s) }
        }
        val v = s.speedKmh ?: 0.0
        val decel = smoothDecel(s.timeMs, decelG(s))
        val yawDev = s.yawDps - yawBase(s.timeMs)
        stepBrake(s, v, decel, yawDev)
        if (brake == null) { stepSwerve(s, v, yawDev); stepClose(s, v) }
        stepCorner(s, v)
        stepReversal(s, v)
        if (newView && r != null) stepTailgate(s.timeMs, r, v)
        stepCrossings(s.timeMs)
    }

    /** Drive over: report whatever is still open. */
    fun finish() {
        brake?.let { if (it.endMs == 0L) it.endMs = now; finishBrake(it) }; brake = null
        swerve?.let { finishSwerve(it) }; swerve = null
        close?.let { finishClose(it) }; close = null
        corner?.let { if (it.heldMs >= CORNER_MS) finishCorner(it) }; corner = null
        reversal?.let { finishReversal(it) }; reversal = null
        tailgate?.let { if (it.endMs - it.startMs >= TAILGATE_MS) finishTailgate(it) }; tailgate = null
        for (c in crossings.toList()) { if (!c.finalized) finalizeCrossing(c); if (!c.claimed) emitCrossing(c) }
        crossings.clear()
    }

    // ---------------------------------------------------------------- braking

    private fun stepBrake(s: NearMissSample, v: Double, decel: Double?, yawDev: Double) {
        val b = brake
        if (b == null) {
            if (decel != null && decel >= START_G && v >= MIN_KMH && !s.phoneMoving) {
                // The average lags by half its window: braking really began that much earlier.
                val t0 = s.timeMs - DECEL_AVG_MS / 2
                val nb = Brake(t0, v, yawBase(t0), medianOffset(t0 - 1_500, t0))
                brake = nb
                swerve = null; close = null; closeRun = 0   // braking explains these: one event, not three
                // Catch up the sideways move over that lag.
                for (h in hist) if (h.timeMs in t0 until s.timeMs && !h.phoneMoving) {
                    val dev = h.yawDps - nb.yawBase
                    if (abs(dev) > abs(nb.peakYawDev)) nb.peakYawDev = dev
                    nb.psi += dev * PI / 180 * 0.05
                    nb.y += (h.speedKmh ?: v) / 3.6 * sin(nb.psi) * 0.05
                    if (abs(nb.y) > abs(nb.maxY)) nb.maxY = nb.y
                }
            }
            return
        }
        val dt = 0.05
        if (b.endMs == 0L) {
            val d = decel ?: 0.0
            if (d > b.peakG) b.peakG = d
            if (d >= HARD_G) b.hardMs += 50
            b.lowSince = if (d < END_G) (if (b.lowSince == 0L) s.timeMs else b.lowSince) else 0L
            if ((b.lowSince != 0L && s.timeMs - b.lowSince >= END_HOLD_MS) || v < 3 || s.timeMs - b.startMs > MAX_BRAKE_MS) b.endMs = s.timeMs
        }
        // Sideways move from the gyro, relative to the road's turn before braking began.
        if (s.timeMs - b.startMs <= MAX_BRAKE_MS + POST_MS && !s.phoneMoving) {
            val dev = s.yawDps - b.yawBase
            if (abs(dev) > abs(b.peakYawDev)) b.peakYawDev = dev
            b.psi += dev * PI / 180 * dt
            b.y += v / 3.6 * sin(b.psi) * dt
            if (abs(b.y) > abs(b.maxY)) b.maxY = b.y
        }
        s.road?.laneOffsetM?.let { o -> b.offBase?.let { base -> if (abs(o - base) > abs(b.camMove) && abs(o - base) < 1.5) b.camMove = o - base } }
        if (b.endMs != 0L && s.timeMs - b.endMs >= POST_MS) { finishBrake(b); brake = null }
    }

    private fun finishBrake(b: Brake) {
        val lead = closest(b.startMs - PRE_MS, b.endMs + 1_000)
        val onset = closest(b.startMs - ONSET_BEFORE_MS, b.startMs + ONSET_AFTER_MS)
        val crossing = crossings.firstOrNull { !it.claimed && it.tMs in (b.startMs - 1_000)..(b.endMs + POST_MS) }
        val swerved = (abs(b.maxY) >= SWERVE_M && abs(b.peakYawDev) >= SWERVE_DPS_BRAKING) || abs(b.camMove) >= CAM_SWERVE_M || crossing != null
        val hard = (b.peakG >= HARD_G && b.hardMs >= HARD_MS) || b.peakG >= VERY_HARD_G
        // An ordinary stop behind a stopped car also ends with a short TTC (TTC = v / 2a + gap / v),
        // so the threat must already have been close when braking began, or very close later.
        val minTtc = lead.ttcS ?: 99.0
        val near = b.peakG >= MODERATE_G && ((onset.ttcS ?: 99.0) <= NEAR_TTC_S || minTtc <= VERY_NEAR_TTC_S)
        val type = when {
            near && swerved -> ManeuverType.NEAR_MISS_SWERVE
            near -> ManeuverType.NEAR_MISS
            hard -> ManeuverType.HARD_BRAKE
            else -> null
        }
        if (type == null) return
        if (crossing != null) { if (!crossing.finalized) finalizeCrossing(crossing); crossing.claimed = true }
        val side = when {
            crossing != null -> crossing.side
            swerved -> if (abs(b.camMove) >= CAM_SWERVE_M) -sign(b.camMove).toInt() else sign(b.maxY).toInt()
            else -> 0
        }
        val dir = if (swerved) ", swerved ${if (side > 0) "left" else "right"}" else ""
        trace("near-miss: ${type.label}: peak %.2f g, hard %d ms, ttc %s (at onset %s), headway %s$dir".format(b.peakG, b.hardMs, f(lead.ttcS), f(onset.ttcS), f(lead.headwayS)))
        emit(
            ManeuverEvent(
                type, side, b.startMs, b.endMs, b.speedKmh, netOffsetM = if (abs(b.camMove) >= CAM_SWERVE_M) -b.camMove else b.maxY, peakOffsetM = b.maxY,
                peakHeadingDeg = b.psi * 180 / PI, peakLatG = abs(b.peakYawDev) * PI / 180 * b.speedKmh / 3.6 / G, peakJerkGps = 0.0,
                signaled = false, wrongSignal = false,
                peakDecelG = b.peakG, minTtcS = lead.ttcS, minHeadwayS = lead.headwayS, minDistanceM = lead.distanceM, leadLabel = lead.label,
                laneCrossed = crossing?.let { true }, lateralMps = crossing?.lateralMps, swerved = swerved,
                swerveM = if (swerved) maxOf(abs(b.maxY), abs(b.camMove)) else null,
            ),
        )
    }

    // ---------------------------------------------------------------- swerve without braking

    private fun stepSwerve(s: NearMissSample, v: Double, yawDev: Double) {
        val sw = swerve
        if (sw == null) {
            if (abs(yawDev) >= SWERVE_DPS && v >= SWERVE_MIN_KMH && !s.phoneMoving && s.timeMs >= quietUntil) {
                val before = closest(s.timeMs - 2_500, s.timeMs)
                if ((before.ttcS ?: 99.0) <= SWERVE_TTC_S) {
                    swerve = Swerve(s.timeMs, sign(yawDev).toInt(), v, before, s.yawDps - yawDev).also { it.peakYawDev = yawDev }
                    close = null; closeRun = 0   // the swerve is the reaction to it
                }
            }
            return
        }
        if (abs(yawDev) > abs(sw.peakYawDev)) sw.peakYawDev = yawDev
        sw.netDeg += (s.yawDps - sw.baseDps) * (s.timeMs - sw.lastT) / 1000.0; sw.lastT = s.timeMs
        if (abs(yawDev) >= SWERVE_DPS / 2) sw.endMs = s.timeMs
        if (s.timeMs - sw.endMs >= POST_MS) { finishSwerve(sw); swerve = null }
    }

    private fun finishSwerve(sw: Swerve) {
        // A swerve steers away and back, so the heading ends up about where it was. A lasting change
        // is the road bending (Dec 13: an S-shaped exit ramp, -55° in 4 s, read as a swerve).
        if (abs(sw.netDeg) > SWERVE_MAX_NET_DEG) { trace("near-miss: swerve-like turn not reported (heading changed %.0f°: the road)".format(sw.netDeg)); return }
        val crossing = crossings.firstOrNull { !it.claimed && it.tMs in (sw.startMs - 1_000)..(sw.endMs + POST_MS) }
        if (crossing != null) { if (!crossing.finalized) finalizeCrossing(crossing); crossing.claimed = true }
        trace("near-miss: evasive swerve ${if (sw.side > 0) "left" else "right"}, peak %.1f °/s, ttc before %s".format(sw.peakYawDev, f(sw.ttcBefore.ttcS)))
        emit(
            ManeuverEvent(
                ManeuverType.EVASIVE_SWERVE, crossing?.side ?: sw.side, sw.startMs, sw.endMs, sw.speedKmh, 0.0, 0.0, 0.0,
                abs(sw.peakYawDev) * PI / 180 * sw.speedKmh / 3.6 / G, 0.0, signaled = false, wrongSignal = false,
                minTtcS = sw.ttcBefore.ttcS, minHeadwayS = sw.ttcBefore.headwayS, minDistanceM = sw.ttcBefore.distanceM, leadLabel = sw.ttcBefore.label,
                laneCrossed = crossing?.let { true }, lateralMps = crossing?.lateralMps, swerved = true,
            ),
        )
    }

    // ---------------------------------------------------------------- very short TTC, no reaction

    private fun stepClose(s: NearMissSample, v: Double) {
        val r = s.road
        if (newView && r != null) {
            val ttc = validTtc(r, v / 3.6)
            if (ttc != null && ttc <= CLOSE_TTC_S && (r.leadDistanceM ?: 99.0) <= CLOSE_MAX_M && v >= MIN_KMH) closeRun++ else closeRun = 0
        }
        val c = close
        if (c == null) {
            if (swerve == null && closeRun >= CLOSE_FRAMES && s.timeMs >= quietUntil) close = Close(s.timeMs, v)
            return
        }
        if (closeRun > 0) c.endMs = s.timeMs
        if (s.timeMs - c.endMs >= POST_MS) { finishClose(c); close = null }
    }

    private fun finishClose(c: Close) {
        val lead = closest(c.startMs - 1_000, c.endMs + 500)
        trace("near-miss: close call, ttc %s, %s m".format(f(lead.ttcS), f(lead.distanceM)))
        emit(
            ManeuverEvent(
                ManeuverType.CLOSE_CALL, 0, c.startMs, c.endMs, c.speedKmh, 0.0, 0.0, 0.0, 0.0, 0.0, signaled = false, wrongSignal = false,
                minTtcS = lead.ttcS, minHeadwayS = lead.headwayS, minDistanceM = lead.distanceM, leadLabel = lead.label,
            ),
        )
    }

    // ---------------------------------------------------------------- harsh cornering

    private fun stepCorner(s: NearMissSample, v: Double) {
        val latG = v / 3.6 * s.yawDps * PI / 180 / G       // + = turning left
        val c = corner
        val strong = abs(latG) >= CORNER_G && v >= CORNER_MIN_KMH && !s.phoneMoving
        if (c == null) {
            if (strong && s.timeMs >= cornerQuietUntil) corner = Corner(s.timeMs, sign(latG).toInt(), v).also { it.peakG = abs(latG); it.heldMs = 50 }
            return
        }
        if (strong && sign(latG).toInt() == c.side) { c.heldMs += 50; c.endMs = s.timeMs; if (abs(latG) > c.peakG) c.peakG = abs(latG) }
        if (s.timeMs - c.endMs >= 1_000) { if (c.heldMs >= CORNER_MS) finishCorner(c); corner = null }
    }

    private fun finishCorner(c: Corner) {
        cornerQuietUntil = c.endMs + 5_000
        trace("harsh cornering ${if (c.side > 0) "left" else "right"}: %.2f g for %d ms".format(c.peakG, c.heldMs))
        onEvent(ManeuverEvent(ManeuverType.HARSH_CORNERING, c.side, c.startMs, c.endMs, c.speedKmh, 0.0, 0.0, 0.0, c.peakG, 0.0, signaled = false, wrongSignal = false))
    }

    // ---------------------------------------------------------------- rapid steering reversal (SHRP2 yaw trigger)

    private fun stepReversal(s: NearMissSample, v: Double) {
        val t = s.timeMs
        if (!s.phoneMoving) {
            if (s.yawDps >= REVERSAL_DPS) lastPosYawT = t
            if (s.yawDps <= -REVERSAL_DPS) lastNegYawT = t
        }
        if (reversal == null && v >= REVERSAL_MIN_KMH && t >= reversalQuietUntil && !s.phoneMoving) {
            val side = when {
                s.yawDps <= -REVERSAL_DPS && t - lastPosYawT <= REVERSAL_MS -> +1   // left, then snapped right
                s.yawDps >= REVERSAL_DPS && t - lastNegYawT <= REVERSAL_MS -> -1
                else -> 0
            }
            if (side != 0) { reversal = Reversal(t, side, v, abs(s.yawDps)); reversalQuietUntil = t + 4_000 }
        }
        // Wait for any braking or swerve event around it to be reported first.
        reversal?.let { if (t - it.tMs >= 3_000 + POST_MS) { finishReversal(it); reversal = null } }
        while (reported.isNotEmpty() && t - reported.first().second > 20_000) reported.removeFirst()
    }

    private fun finishReversal(r: Reversal) {
        if (reported.any { r.tMs in (it.first - 2_000)..(it.second + 2_000) }) { trace("steering reversal at ${r.tMs}: part of a reported event"); return }
        trace("rapid steering reversal (first ${if (r.side > 0) "left" else "right"}) at %.0f km/h".format(r.speedKmh))
        onEvent(
            ManeuverEvent(
                ManeuverType.STEERING_REVERSAL, r.side, r.tMs - REVERSAL_MS, r.tMs, r.speedKmh, 0.0, 0.0, 0.0,
                r.swingDps * PI / 180 * r.speedKmh / 3.6 / G, 0.0, signaled = false, wrongSignal = false, swerved = true,
            ),
        )
    }

    // ---------------------------------------------------------------- following too close

    private fun stepTailgate(t: Long, r: RoadView, v: Double) {
        val d = r.leadDistanceM
        val hw = if (d != null && d >= 0 && v >= TAILGATE_MIN_KMH) d / (v / 3.6) else null
        val close = hw != null && hw < TAILGATE_S
        val tg = tailgate
        if (tg == null) {
            if (!close) { tailgateCandidate = 0L; return }
            if (tailgateCandidate == 0L) tailgateCandidate = t
            if (t - tailgateCandidate >= TAILGATE_MS && t >= tailgateQuietUntil) tailgate = Tailgate(tailgateCandidate, v)
            return
        }
        if (close) {
            tg.endMs = t; tg.okSince = 0L
            if (hw!! < tg.minHeadway) { tg.minHeadway = hw; tg.minDist = d!!; tg.label = r.leadLabel }
        } else {
            if (tg.okSince == 0L) tg.okSince = t
            if (t - tg.okSince >= 2_000) { finishTailgate(tg); tailgate = null; tailgateCandidate = 0L }
        }
    }

    private fun finishTailgate(tg: Tailgate) {
        tailgateQuietUntil = tg.endMs + 30_000
        trace("following too close for %.0f s: gap down to %.2f s".format((tg.endMs - tg.startMs) / 1000.0, tg.minHeadway))
        onEvent(
            ManeuverEvent(
                ManeuverType.TAILGATING, 0, tg.startMs, tg.endMs, tg.speedKmh, 0.0, 0.0, 0.0, 0.0, 0.0, signaled = false, wrongSignal = false,
                minHeadwayS = tg.minHeadway, minDistanceM = tg.minDist, leadLabel = tg.label,
            ),
        )
    }

    // ---------------------------------------------------------------- lane changes seen by the camera

    private fun onOffset(t: Long, o: Double, s: NearMissSample) {
        val last = offsets.lastOrNull()
        // Waiting crossings: the next frames must agree with the new side (lane lines that
        // flicker from one side to the other aren't a lane change).
        for (c in crossings) if (c.confirmed in 0 until CONFIRM_FRAMES) {
            // Moved left -> now right of the new lane's center (+), and the other way round.
            if (o * c.side >= -FLIP_TOL_M) c.confirmed++ else { c.confirmed = -1; trace("lane crossing at ${c.tMs} dropped: lane lines flickered") }
        }
        crossings.removeAll { it.confirmed < 0 }
        offsets.addLast(t to o)
        while (offsets.isNotEmpty() && t - offsets.first().first > HIST_MS) offsets.removeFirst()
        if (last == null || t - last.first > MAX_GAP_MS) return
        val (lt, lo) = last
        val side = when {
            lo <= -JUMP_SIDE_M && o >= JUMP_SIDE_M && o - lo >= JUMP_M -> +1   // was left of center, now right of the next lane's: moved left
            lo >= JUMP_SIDE_M && o <= -JUMP_SIDE_M && lo - o >= JUMP_M -> -1
            else -> 0
        }
        if (side == 0) return
        if (crossings.any { t - it.tMs < 3_000 }) return
        // The offset must have been on the old side for a moment (one flickering frame isn't a lane).
        val before = offsets.toList().dropLast(1).lastOrNull { lt - it.first in 1..MAX_GAP_MS }
        if (before == null || before.second * lo <= 0) return
        val c = Crossing((lt + t) / 2, side, s.speedKmh ?: 0.0)
        // Sideways speed: how fast the offset moved toward the line in the 1.5 s before.
        val pre = offsets.filter { it.first in (lt - 1_500)..lt }
        if (pre.size >= 2 && pre.last().first > pre.first().first) c.lateralMps = abs(slope(pre))
        c.startMs = offsets.lastOrNull { it.first <= lt && abs(it.second) < CENTER_M && lt - it.first < 8_000 }?.first ?: (pre.firstOrNull()?.first ?: lt)
        crossings += c
        trace("lane crossing to the ${if (side > 0) "left" else "right"} at $t (offset %.2f -> %.2f m)".format(lo, o))
    }

    private fun stepCrossings(t: Long) {
        for (c in crossings.toList()) {
            if (!c.finalized && c.confirmed >= CONFIRM_FRAMES && t - c.tMs >= AFTER_MS) finalizeCrossing(c)
            if (c.confirmed in 0 until CONFIRM_FRAMES && t - c.tMs > 4_000) { crossings.remove(c); trace("lane crossing at ${c.tMs} dropped: not confirmed"); continue }
            if (c.finalized && t - c.tMs >= CLAIM_MS) {
                crossings.remove(c)
                if (!c.claimed) emitCrossing(c)
            }
        }
    }

    private fun finalizeCrossing(c: Crossing) {
        c.finalized = true
        c.after = closest(c.tMs, c.tMs + AFTER_MS)
        c.before = closest(c.tMs - 3_000, c.tMs)
        c.endMs = offsets.firstOrNull { it.first > c.tMs && abs(it.second) < CENTER_M }?.first ?: (c.tMs + 1_500).coerceAtMost(now)
        val want = { x: NearMissSample -> if (c.side > 0) x.turnLeft else x.turnRight }
        c.signaled = hist.any { it.timeMs in (c.startMs - SIGNAL_BEFORE_MS)..c.tMs && want(it) }
    }

    private fun emitCrossing(c: Crossing) {
        if (c.speedKmh < CAMERA_LANE_MIN_KMH) return
        val dur = (c.endMs - c.startMs) / 1000.0
        val type = when {
            c.tight -> ManeuverType.UNSAFE_LANE_CHANGE
            dur < QUICK_S || (c.lateralMps ?: 0.0) >= QUICK_MPS -> ManeuverType.QUICK_LANE_CHANGE
            c.signaled -> ManeuverType.LANE_CHANGE_SMOOTH
            else -> ManeuverType.LANE_CHANGE_UNSIGNALED
        }
        trace("camera lane change ${if (c.side > 0) "left" else "right"}: ${type.label}, %.1f s, %s m/s, gap %s s, ttc %s".format(dur, f(c.lateralMps), f(c.after.headwayS), f(c.after.ttcS)))
        emit(crossingEvent(c, type, c.startMs, c.endMs), quiet = type != ManeuverType.LANE_CHANGE_SMOOTH)
    }

    private fun crossingEvent(c: Crossing, type: ManeuverType, start: Long, end: Long) = ManeuverEvent(
        type, c.side, start, end, c.speedKmh, netOffsetM = c.side * LANE_M, peakOffsetM = c.side * LANE_M, peakHeadingDeg = 0.0, peakLatG = 0.0, peakJerkGps = 0.0,
        signaled = c.signaled, wrongSignal = false,
        minTtcS = c.after.ttcS, minHeadwayS = c.after.headwayS, minDistanceM = c.after.distanceM, leadLabel = c.after.label,
        laneCrossed = true, lateralMps = c.lateralMps,
    )

    /**
     * A gyro event from [ManeuverDetector]: add what the camera saw (lane line crossed or not,
     * sideways speed, gap to the vehicle ahead). A lane change into a tight gap becomes
     * [ManeuverType.UNSAFE_LANE_CHANGE].
     */
    fun annotate(e: ManeuverEvent): ManeuverEvent {
        val laneChange = e.type == ManeuverType.LANE_CHANGE_SMOOTH || e.type == ManeuverType.LANE_CHANGE_UNSIGNALED || e.type == ManeuverType.QUICK_LANE_CHANGE
        val c = crossings.firstOrNull { !it.claimed && it.side == e.side && it.tMs in (e.startMs - 2_000)..(e.endMs + 2_000) }
        if (c != null && laneChange) {
            if (!c.finalized) finalizeCrossing(c)
            c.claimed = true
            val type = if (c.tight) ManeuverType.UNSAFE_LANE_CHANGE else e.type
            if (type != e.type) trace("lane change into a tight gap: gap %s s, ttc %s".format(f(c.after.headwayS), f(c.after.ttcS)))
            return e.copy(
                type = type, laneCrossed = true, lateralMps = c.lateralMps, minTtcS = c.after.ttcS, minHeadwayS = c.after.headwayS,
                minDistanceM = c.after.distanceM, leadLabel = c.after.label,
            )
        }
        // No crossing: say so only when the camera saw the lane through most of the event.
        val seen = offsets.count { it.first in e.startMs..e.endMs }
        val frames = views.count { it.first in e.startMs..e.endMs }
        val lead = closest(e.startMs - 1_000, e.endMs + 1_000)
        return e.copy(
            laneCrossed = if (frames > 0 && seen >= frames * 0.6) false else null,
            minTtcS = lead.ttcS, minHeadwayS = lead.headwayS, minDistanceM = lead.distanceM, leadLabel = lead.label,
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun emit(e: ManeuverEvent, quiet: Boolean = true) {
        if (quiet) quietUntil = maxOf(quietUntil, e.endMs + QUIET_MS)
        reported.addLast(e.startMs to e.endMs)
        onEvent(e)
    }

    private val decels = ArrayDeque<Pair<Long, Double>>()
    /** Phone forward reading when the car isn't speeding up or slowing (g); see [decelG]. */
    private var phoneBias: Double? = null

    /** Braking averaged over the last [DECEL_AVG_MS]: one noisy sample can't make a hard brake. */
    private fun smoothDecel(t: Long, d: Double?): Double? {
        if (d == null) { decels.clear(); return null }
        decels.addLast(t to d)
        while (decels.isNotEmpty() && t - decels.first().first > DECEL_AVG_MS) decels.removeFirst()
        return decels.sumOf { it.second } / decels.size
    }

    /**
     * Slowing down, in g (+ = braking): the speed trend over the last [SPEED_SLOPE_MS], checked
     * against the phone. Car speed arrives in steps (1 km/h, a few times a second), so a short
     * window over a step (or a late reading after a polling pause) reads far too steep (Dec 2026:
     * 0.7 g reported for ~0.3 g stops). When the two disagree the phone, which measures directly
     * and without delay, is believed; speed is used alone only when the phone can't be.
     */
    private fun decelG(s: NearMissSample): Double? {
        val pts = hist.filter { s.timeMs - it.timeMs <= SPEED_SLOPE_MS && it.speedKmh != null }.map { it.timeMs to it.speedKmh!! / 3.6 }
        val sd = if (pts.size >= 8 && pts.last().first - pts.first().first >= SPEED_SLOPE_MS * 2 / 3) -slope(pts) / G else null
        val raw = if (s.phoneMoving) null else s.longG
        // The phone's forward reading carries an offset (mount tilt, road slope): Dec 13 log showed
        // -0.15 g at a steady 39 km/h, so a ~0.34 g stop read 0.49 g. Learn the offset only while
        // the speed holds steady over the whole window (cruising or stopped), and take it off.
        val steady = sd != null && pts.maxOf { it.second } - pts.minOf { it.second } <= STEADY_MPS
        if (raw != null && steady && abs(raw) < BIAS_MAX_G) {
            phoneBias = phoneBias?.let { it + (raw - it) * BIAS_RATE } ?: raw
        }
        val pd = raw?.let { -(it - (phoneBias ?: 0.0)) }
        return when {
            sd != null && pd != null -> if (abs(sd - pd) < 0.15) (sd + pd) / 2 else pd
            sd != null -> sd
            else -> pd
        }
    }

    /** The road's own turn rate: average yaw between 4 s and 1 s ago (before any reaction). */
    private fun yawBase(t: Long): Double {
        var sum = 0.0; var n = 0
        for (h in hist) if (t - h.timeMs in 1_000..4_000) { sum += h.yawDps; n++ }
        return if (n > 0) sum / n else 0.0
    }

    private fun medianOffset(from: Long, to: Long): Double? {
        val v = offsets.filter { it.first in from..to }.map { it.second }.sorted()
        return if (v.isEmpty()) null else v[v.size / 2]
    }

    /**
     * The view's lead vehicle is real: not inside our own hood ([MIN_LEAD_M]), and seen at about
     * that distance in at least [CONFIRM_VIEWS] other frames of the last [CONFIRM_MS]. Dec 13 log:
     * one frame showed a "car" 1.4 m ahead during a signaled lane change -> false unsafe lane change.
     */
    private fun confirmed(r: RoadView): Boolean {
        val d = r.leadDistanceM ?: return false
        if (d < MIN_LEAD_M) return false
        var n = 0
        for ((t, o, _) in views) {
            if (o === r || t > r.timeMs || r.timeMs - t > CONFIRM_MS) continue
            val od = o.leadDistanceM ?: continue
            if (kotlin.math.abs(od - d) <= d * NEAR_SAME) n++
        }
        return n >= CONFIRM_VIEWS
    }

    /**
     * A view's TTC, if it is believable at our speed [mps]. The camera's TTC comes from how fast the
     * box grows, which jumps when boxes merge or a car cuts in; so it must also agree with how fast
     * the distance itself is shrinking. Dec 13 log: TTC 0.78 s while the distance fell ~7.5 m/s
     * from 29 m (really ~3 s) -> false close call.
     */
    private fun validTtc(r: RoadView, mps: Double?): Double? {
        val ttc = r.leadTtcS ?: return null
        val d = r.leadDistanceM ?: return null
        val v = mps ?: return null
        if (ttc <= 0 || d > MAX_LEAD_M || v < MIN_KMH / 3.6) return null
        if (d / ttc > v * 1.3 + 4.0) return null
        if (!confirmed(r)) return null
        val pts = views.filter { (t, o, _) -> t <= r.timeMs && r.timeMs - t <= TREND_MS &&
            o.leadDistanceM?.let { kotlin.math.abs(it - d) <= d * NEAR_SAME } == true }
            .map { (t, o, _) -> t to o.leadDistanceM!! }
        if (pts.size >= 4 && pts.last().first - pts.first().first >= TREND_MS / 2) {
            val closing = -slope(pts)
            if (closing <= 0.3) return null
            if (d / closing > ttc * 2 + 0.5) return null
        }
        return ttc
    }

    /** Closest approach to the vehicle ahead between [from] and [to]. */
    private fun closest(from: Long, to: Long): Lead {
        var ttc: Double? = null; var hw: Double? = null; var dist: Double? = null; var label: String? = null
        for ((t, r, v) in views) {
            if (t < from || t > to) continue
            val d = r.leadDistanceM ?: continue
            if (d > MAX_LEAD_M || d < 0 || !confirmed(r)) continue
            validTtc(r, v)?.let { if (ttc == null || it < ttc!!) { ttc = it; label = r.leadLabel } }
            if (v != null && v >= MIN_KMH / 3.6) { val h = d / v; if (hw == null || h < hw!!) hw = h }
            if (dist == null || d < dist!!) { dist = d; if (label == null) label = r.leadLabel }
        }
        return Lead(ttc, hw, dist, label)
    }

    private fun slope(p: List<Pair<Long, Double>>): Double {
        val t0 = p.first().first
        var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
        for ((t, y) in p) { val x = (t - t0) / 1000.0; sx += x; sy += y; sxx += x * x; sxy += x * y }
        val n = p.size; val d = n * sxx - sx * sx
        return if (d == 0.0) 0.0 else (n * sxy - sx * sy) / d
    }

    private fun f(v: Double?) = v?.let { "%.2f".format(java.util.Locale.US, it) } ?: "-"

    companion object {
        const val G = 9.80665
        const val HIST_MS = 15_000L
        const val MIN_KMH = 15.0
        // Braking (g), averaged over [DECEL_AVG_MS]. Everyday stops are ~0.1–0.25 g; Roberto (Dec 2026):
        // hard brake 0.35 g, extreme 0.5 g.
        const val DECEL_AVG_MS = 500L
        /** Learn the phone's offset only while speed stays within this (m/s, ~1 km/h) for the whole
         *  speed window, and only from readings under [BIAS_MAX_G]... */
        const val STEADY_MPS = 1.0 / 3.6
        const val BIAS_MAX_G = 0.25
        /** ...at this share per sample (20 Hz: about 2.5 s to follow a new slope). */
        const val BIAS_RATE = 0.02
        const val SPEED_SLOPE_MS = 1_500L
        const val START_G = 0.25
        const val END_G = 0.12
        const val END_HOLD_MS = 600L
        const val MODERATE_G = 0.28
        const val HARD_G = 0.35
        const val HARD_MS = 500L
        const val VERY_HARD_G = 0.50
        const val MAX_BRAKE_MS = 8_000L
        /** Looked at before braking begins (the threat shows up first) and after it ends. */
        const val PRE_MS = 1_500L
        const val POST_MS = 1_500L
        /** Braking is a near miss when the time to collision was this short as it began... */
        const val NEAR_TTC_S = 1.5
        const val ONSET_BEFORE_MS = 1_000L
        const val ONSET_AFTER_MS = 0L
        /** ...or got this short at any point. */
        const val VERY_NEAR_TTC_S = 1.0
        // Swerve during braking: sideways move from the gyro, or a move in the lane from the camera.
        const val SWERVE_M = 0.5
        const val SWERVE_DPS_BRAKING = 3.0
        const val CAM_SWERVE_M = 0.6
        // Swerve without braking.
        const val SWERVE_DPS = 6.0
        const val SWERVE_MIN_KMH = 30.0
        const val SWERVE_TTC_S = 1.8
        /** Heading change over a swerve beyond which it is a bend in the road, not a swerve. */
        const val SWERVE_MAX_NET_DEG = 20.0
        // Close call with no reaction.
        const val CLOSE_TTC_S = 1.0
        const val CLOSE_MAX_M = 30.0
        const val CLOSE_FRAMES = 3
        const val MAX_LEAD_M = 60.0
        /** Nearer than this is our own hood (camera behind the windshield). */
        const val MIN_LEAD_M = 3.0
        /** A lead counts once seen at about the same distance (within [NEAR_SAME]) in this many other frames... */
        const val CONFIRM_VIEWS = 2
        /** ...of the last this many ms. */
        const val CONFIRM_MS = 600L
        const val NEAR_SAME = 0.35
        /** Distance trend window that the camera TTC must agree with. */
        const val TREND_MS = 1_200L
        const val QUIET_MS = 4_000L
        // Camera lane changes.
        const val LANE_M = 3.6
        const val JUMP_SIDE_M = 0.6
        const val JUMP_M = 1.5
        const val MAX_GAP_MS = 2_000L
        const val CENTER_M = 0.35
        const val FLIP_TOL_M = 0.5
        const val CONFIRM_FRAMES = 2
        const val AFTER_MS = 3_000L
        const val CLAIM_MS = 10_000L
        const val SIGNAL_BEFORE_MS = 3_000L
        const val TIGHT_HEADWAY_S = 0.6
        const val TIGHT_TTC_S = 2.0
        const val QUICK_S = 2.5
        const val QUICK_MPS = 1.4
        const val CAMERA_LANE_MIN_KMH = 30.0
        // Harsh cornering (telematics practice ~0.3-0.45 g for cars).
        const val CORNER_G = 0.40
        const val CORNER_MS = 500L
        const val CORNER_MIN_KMH = 20.0
        // SHRP2 yaw-rate trigger: +-8 deg/s to the opposite +-8 deg/s within 0.75 s, at 30 mph or more.
        const val REVERSAL_DPS = 8.0
        const val REVERSAL_MS = 750L
        const val REVERSAL_MIN_KMH = 48.0
        // Following too close: gap under 0.6 s for 3 s at 40 mph or more.
        const val TAILGATE_S = 0.6
        const val TAILGATE_MS = 3_000L
        const val TAILGATE_MIN_KMH = 64.0
    }
}
