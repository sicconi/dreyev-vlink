package com.dreyev.vlink.obd

import kotlin.math.hypot

/**
 * One in-cabin camera frame, already reduced to numbers by the face model (app side).
 * Angles in degrees. [headYawDeg] / [gazeYawDeg]: + = toward the driver's own left.
 * [headPitchDeg] / [gazePitchDeg]: + = up. [eyeClosed]: 0 (open) .. 1 (shut), both eyes averaged.
 * [face] false = no face found (the other fields are ignored).
 */
data class FaceSample(
    val timeMs: Long,
    val face: Boolean,
    val headYawDeg: Double = 0.0,
    val headPitchDeg: Double = 0.0,
    val gazeYawDeg: Double = 0.0,
    val gazePitchDeg: Double = 0.0,
    val eyeClosed: Double = 0.0,
    val speedKmh: Double = 0.0,
    /** Head tilt (roll), + = toward the camera's clockwise; only logged and shown. */
    val headRollDeg: Double = 0.0,
    /** Mouth opening (face model jawOpen, 0..1), for yawns. */
    val mouthOpen: Double = 0.0,
    /** Each eye's closure (driver's own left / right), shown for checking; [eyeClosed] is what counts. */
    val eyeClosedLeft: Double? = null,
    val eyeClosedRight: Double? = null,
)

enum class Attention(val label: String) {
    CALIBRATING("Learning where the road is"),
    NO_FACE("No face in view"),
    ATTENTIVE("Eyes on road"),
    GLANCING("Glancing away"),
    DISTRACTED("Eyes off road too long"),
    TIRED("Tired: eyes closing often"),
    DROWSY("Drowsy"),
}

/** Where the driver was looking around an event: what the cabin camera saw just before it. */
data class DriverLook(
    /** Total seconds looking away from the road in the window. */
    val offRoadS: Double,
    /** Longest single look away that overlaps the window, in seconds (may have begun earlier). */
    val longestGlanceS: Double,
    /** Total seconds with eyes closed (blinks included) in the window. */
    val eyesClosedS: Double,
    /** Share of the window with a face in view, 0..1. */
    val faceSeen: Double,
) {
    val summary: String get() = when {
        faceSeen < 0.5 -> "no face"
        eyesClosedS >= 0.5 -> "eyes closed"
        longestGlanceS >= 1.0 || offRoadS >= 1.0 -> "looking away"
        offRoadS > 0.2 -> "glanced away"
        else -> "eyes on road"
    }
}

data class DriverState(
    val timeMs: Long,
    val attention: Attention,
    val face: Boolean,
    /** Off the road right now (null while calibrating or without a face). */
    val onRoad: Boolean?,
    val eyesClosed: Boolean,
    /** Current look away, seconds (0 when on the road). */
    val glanceS: Double,
    /** Longest look away in the last 30 s. */
    val longestGlance30S: Double,
    /** Total time looking away in the last 30 s. */
    val offRoad30S: Double,
    /** PERCLOS: share of the last 60 s with eyes closed, once 20 s of face are in. */
    val perclos: Double?,
    val blinksPerMin: Double?,
    val meanBlinkMs: Double?,
    /** Eye closures of [microsleepMs] or longer in the last 5 minutes. */
    val microsleeps5Min: Int,
    /** Where the driver looks now, relative to the learned road direction (degrees). */
    val yawOffDeg: Double?,
    val pitchOffDeg: Double?,
    /** This frame's eye closure score (0 open .. 1 shut) and the level taken as closed for this driver. */
    val eyeScore: Double? = null,
    val closedLevel: Double = DriverMonitor.CLOSED,
    /** Seconds since the last microsleep, if one happened in the last 5 minutes. */
    val lastMicrosleepAgoS: Double? = null,
    /** Why the state is Drowsy / Tired, in words. */
    val reason: String? = null,
    /** Yawns in the last 15 minutes. */
    val yawns15Min: Int = 0,
    /** Mouth opening now (0..1) and whether a yawn is under way. */
    val mouthOpen: Double? = null,
    val yawning: Boolean = false,
    /**
     * Sleepiness on the Karolinska Sleepiness Scale (KSS, extended 1-10: 1 extremely alert,
     * 5 neither alert nor sleepy, 7 sleepy but no effort to stay awake, 8 some effort, 9 great
     * effort / fighting sleep, 10 falling asleep), estimated from the face; null until 20 s of face.
     */
    val kss: Double? = null,
    /** Each eye's closure score now (driver's left / right). */
    val eyeLeft: Double? = null,
    val eyeRight: Double? = null,
    /** Each eye's own "closed" level (its usual open score + margin), for the per-eye display. */
    val closedLevelLeft: Double = DriverMonitor.CLOSED,
    val closedLevelRight: Double = DriverMonitor.CLOSED,
    /** How long a look away may last at the current speed before it counts as distraction. */
    val glanceLimitS: Double = DriverMonitor.glanceLimitS(0.0),
)

/**
 * Driver attention from the in-cabin camera: eyes on/off the road, glance length, eye closure
 * (PERCLOS, blinks, microsleeps). Not thread safe; feed it from one thread, ~10 frames a second.
 *
 * "The road" is learned: the phone sits off to the side, so the driver's head and eyes point
 * somewhere off-axis while watching the road. The median direction over the last minute of
 * driving (eyes open) is taken as the road; a look more than [OFF_DEG] away is off the road
 * (back on below [ON_DEG]). References: NHTSA visual-manual distraction guidelines (single
 * glance over 2 s), PERCLOS (share of time eyes >= 80% closed; ~0.15 over a minute = drowsy),
 * microsleep = closure of [microsleepMs] or more (normal blinks are 0.1-0.4 s).
 */
class DriverMonitor(private val onEvent: (String) -> Unit = {}) {
    /** Shortest eye closure that counts as a microsleep (Settings slider, 1-4 s). */
    @Volatile var microsleepMs: Long = MICROSLEEP_MS
    private class Rec(val t: Long, val face: Boolean, val off: Boolean, val closed: Boolean)

    private val history = ArrayDeque<Rec>()          // last HISTORY_MS (3 min, for PERCLOS and sleepiness)
    private val dirs = ArrayDeque<Pair<Double, Double>>() // calibration samples (yaw, pitch)
    private var lastDirT = 0L
    private val blinks = ArrayDeque<Pair<Long, Long>>() // (end time, duration) of closures < microsleepMs
    private val sleeps = ArrayDeque<Pair<Long, Long>>() // (end time, duration) of closures >= microsleepMs
    private val glances = ArrayDeque<Pair<Long, Long>>() // (end time, duration) of finished looks away
    private val longGlances = ArrayDeque<Long>()          // end times of looks away past the limit
    private val yawns = ArrayDeque<Long>()
    private var yawnSince = -1L
    private var yawnCounted = false
    private var lastMouthOpenT = -1L
    private var kssSmooth: Double? = null
    private var lastKssT = 0L
    private var closedSince = -1L
    /** Last frame judged closed, and the first open frame after it (a closure ends after [CLOSED_GAP_MS] open). */
    private var lastClosedT = -1L
    private var reopenedT = -1L
    private var wasClosed = false
    private var sleepReported = false
    private var offSince = -1L
    private var lastFaceT = -1L
    private var off = false
    private var road: Pair<Double, Double>? = null
    /** Recent eye scores with a face (for this driver's "open" level). */
    private val scores = ArrayDeque<Double>()
    private var yawningNow = false
    private var closedLevel = CLOSED
    private val scoresL = ArrayDeque<Double>()
    private val scoresR = ArrayDeque<Double>()
    private var levelL = CLOSED
    private var levelR = CLOSED
    var state: DriverState? = null; private set
    /** Distraction and drowsiness as events, shown like the driving ones (chip, review, map pin). */
    var onDriverEvent: (ManeuverEvent) -> Unit = {}
    /** Eyes still shut after a microsleep was reported: called every [STILL_CLOSED_MS] (seconds shut so far). */
    var onStillClosed: (Double) -> Unit = {}
    private var lastStillT = 0L
    private var glanceReported = false
    private var lastDistractedT = 0L
    private var lastDrowsyT = 0L
    private var wasKssHigh = false

    private fun driverEvent(type: ManeuverType, start: Long, end: Long, speed: Double, look: String, glanceS: Double? = null, closedS: Double? = null) {
        // Parking lots and creeping traffic: looking around is normal there (Roberto, Dec 2026).
        if (speed < EVENT_MIN_KMH) return
        onDriverEvent(
            ManeuverEvent(type, 0, start, end, speed, 0.0, 0.0, 0.0, 0.0, 0.0, false, false,
                driverLook = look, driverGlanceS = glanceS, driverEyesClosedS = closedS),
        )
    }

    fun reset() {
        history.clear(); dirs.clear(); blinks.clear(); sleeps.clear(); glances.clear(); longGlances.clear(); yawns.clear()
        yawnSince = -1; yawnCounted = false; lastMouthOpenT = -1; kssSmooth = null; lastKssT = 0
        glanceReported = false; lastDistractedT = 0; lastDrowsyT = 0; wasKssHigh = false
        closedSince = -1; lastClosedT = -1; reopenedT = -1; wasClosed = false; sleepReported = false; offSince = -1; lastFaceT = -1; off = false; road = null; state = null; lastDirT = 0
        scores.clear(); closedLevel = CLOSED; scoresL.clear(); scoresR.clear(); levelL = CLOSED; levelR = CLOSED
    }

    fun add(s: FaceSample): DriverState {
        val t = s.timeMs
        val yaw = s.headYawDeg + s.gazeYawDeg
        val pitch = s.headPitchDeg + s.gazePitchDeg
        var closed = false
        var yawOff: Double? = null; var pitchOff: Double? = null
        if (s.face) {
            lastFaceT = t
            // Calibrate: ~4 directions a second while driving with eyes open, last CAL_N kept.
            if (s.eyeClosed < closedLevel && t - lastDirT >= 250 && (s.speedKmh >= CAL_KMH || dirs.size < CAL_MIN)) {
                lastDirT = t
                dirs.addLast(yaw to pitch); while (dirs.size > CAL_N) dirs.removeFirst()
                if (dirs.size >= CAL_MIN) road = median(dirs.map { it.first }) to median(dirs.map { it.second })
            }
            val r = road
            if (r != null) {
                yawOff = yaw - r.first; pitchOff = pitch - r.second
                val d = hypot(yawOff, pitchOff)
                off = if (off) d > ON_DEG else d > OFF_DEG
            }
            // Eyes look shut when glancing far down (at the phone, the console): count that as
            // looking away, not as eyes closed.
            val lookingDown = (pitchOff ?: 0.0) < -DOWN_DEG
            // Some eyes look half shut to the model even when open (shape, glasses, a camera
            // below eye level): "closed" is measured from this driver's usual open level.
            scores.addLast(s.eyeClosed); while (scores.size > SCORE_N) scores.removeFirst()
            if (scores.size >= 30) {
                val open = scores.sorted()[scores.size / 5]
                closedLevel = (open + CLOSED_ABOVE_OPEN).coerceIn(CLOSED, CLOSED_MAX)
            }
            fun eyeLevel(q: ArrayDeque<Double>, v: Double?, now: Double): Double {
                if (v == null) return now
                q.addLast(v); while (q.size > SCORE_N) q.removeFirst()
                return if (q.size >= 30) (q.sorted()[q.size / 5] + CLOSED_ABOVE_OPEN).coerceIn(EYE_CLOSED_MIN, CLOSED_MAX) else now
            }
            levelL = eyeLevel(scoresL, s.eyeClosedLeft, levelL)
            levelR = eyeLevel(scoresR, s.eyeClosedRight, levelR)
            // Yawn: mouth wide open for [YAWN_MS] or more (talking opens it only briefly).
            // Short dips (the jaw wobbles mid-yawn) don't end it.
            if (s.mouthOpen >= YAWN_OPEN) { lastMouthOpenT = t; if (yawnSince < 0) yawnSince = t }
            val yawning = yawnSince >= 0 && t - lastMouthOpenT <= YAWN_GAP_MS
            if (yawning) {
                if (!yawnCounted && t - yawnSince >= YAWN_MS) { yawnCounted = true; yawns.addLast(t); onEvent("yawn") }
            } else { yawnSince = -1; yawnCounted = false }
            yawningNow = yawning && t - yawnSince >= 500
            // Eyes squeeze shut during a yawn: that isn't drowsy eye closure.
            // Until ~3 s of eye scores are in, this driver's "open" level is unknown: don't judge yet.
            // Once shut, the eyes stay "closed" down to a lower score: the score wobbles from frame
            // to frame, and a single wobble used to cut a 3 s closure into short blinks (Dec 2026).
            val level = if (wasClosed) closedLevel - CLOSED_HYST else closedLevel
            closed = scores.size >= 30 && s.eyeClosed >= level && !lookingDown && !yawning
        } else if (lastFaceT >= 0 && t - lastFaceT > FACE_LOST_MS) {
            off = false
        }
        // Eye closures: blink or microsleep.
        wasClosed = closed
        if (closed) { if (closedSince < 0) closedSince = t; lastClosedT = t; reopenedT = -1 }
        else if (closedSince >= 0 && reopenedT < 0) reopenedT = t
        // Every closure past the limit is reported at once (Dec 2026 log: a 30 s pause after each
        // warning let a 12 s closure go unannounced), and the alarm repeats while the eyes stay shut.
        if (closedSince >= 0 && reopenedT < 0) {
            val shutMs = t - closedSince
            if (!sleepReported && shutMs >= microsleepMs) {
                sleepReported = true; lastDrowsyT = t; lastStillT = t
                driverEvent(ManeuverType.DROWSY, closedSince, t, s.speedKmh, "eyes closed %.1f s".format(shutMs / 1000.0), closedS = shutMs / 1000.0)
            } else if (sleepReported && t - lastStillT >= STILL_CLOSED_MS) {
                lastStillT = t
                if (s.speedKmh >= EVENT_MIN_KMH) onStillClosed(shutMs / 1000.0)
            }
        }
        // A closure ends once the eyes have been open for [CLOSED_GAP_MS]: a frame or two of
        // "open" in the middle of a long closure doesn't split it.
        if (!closed && closedSince >= 0 && t - lastClosedT > CLOSED_GAP_MS) {
            val dur = reopenedT - closedSince
            if (dur >= microsleepMs) {
                sleeps.addLast(t to dur); onEvent("eyes closed %.1f s".format(dur / 1000.0))
            }
            else if (dur >= MIN_BLINK_MS) blinks.addLast(t to dur)
            closedSince = -1; reopenedT = -1; sleepReported = false
        }
        // Looks away.
        val isOff = s.face && off && road != null
        if (isOff && offSince < 0) offSince = t
        // Report a look away as soon as it passes the limit (not when it ends), once per look.
        if (isOff && offSince >= 0 && !glanceReported && t - offSince >= glanceLimitS(s.speedKmh) * 1000 && t - lastDistractedT >= DISTRACTED_QUIET_MS) {
            glanceReported = true; lastDistractedT = t
            driverEvent(ManeuverType.DISTRACTED, offSince, t, s.speedKmh, "looking away", glanceS = (t - offSince) / 1000.0)
        }
        if (!isOff && offSince >= 0) {
            glanceReported = false
            val dur = t - offSince
            glances.addLast(t to dur)
            if (dur >= glanceLimitS(s.speedKmh) * 1000) { longGlances.addLast(t); onEvent("looked away %.1f s".format(dur / 1000.0)) }
            offSince = -1
        }
        history.addLast(Rec(t, s.face, isOff, closed))
        while (history.isNotEmpty() && t - history.first().t > HISTORY_MS) history.removeFirst()
        while (blinks.isNotEmpty() && t - blinks.first().first > KSS_WINDOW_MS) blinks.removeFirst()
        while (sleeps.isNotEmpty() && t - sleeps.first().first > 300_000) sleeps.removeFirst()
        while (glances.isNotEmpty() && t - glances.first().first > 30_000) glances.removeFirst()
        while (longGlances.isNotEmpty() && t - longGlances.first() > 30_000) longGlances.removeFirst()
        while (yawns.isNotEmpty() && t - yawns.first() > 15 * 60_000L) yawns.removeFirst()
        val limitS = glanceLimitS(s.speedKmh)

        val glanceNow = if (offSince >= 0) (t - offSince) / 1000.0 else 0.0
        val longest = maxOf(glanceNow, (glances.maxOfOrNull { it.second } ?: 0L) / 1000.0)
        val offRoad30 = timeWhere(t - 30_000, t) { it.off }
        val faceS60 = timeWhere(t - 60_000, t) { it.face }
        val perclos = if (faceS60 >= PERCLOS_MIN_S) timeWhere(t - 60_000, t) { it.closed } / faceS60 else null
        val blinks60 = blinks.filter { t - it.first <= 60_000 }
        val blinkRate = if (faceS60 >= PERCLOS_MIN_S) blinks60.size * 60.0 / faceS60 else null
        val meanBlink = blinks60.takeIf { it.isNotEmpty() }?.map { it.second.toDouble() }?.average()
        // Sleepiness uses the last 3 minutes: it builds up over many minutes, not seconds.
        val faceLong = timeWhere(t - KSS_WINDOW_MS, t) { it.face }
        val perclosLong = if (faceLong >= PERCLOS_MIN_S) timeWhere(t - KSS_WINDOW_MS, t) { it.closed } / faceLong else null
        val meanBlinkLong = blinks.takeIf { it.isNotEmpty() }?.map { it.second.toDouble() }?.average()
        val closedNowMs = if (closedSince >= 0) (if (reopenedT >= 0) reopenedT else t) - closedSince else 0L
        val lastSleep = sleeps.lastOrNull()?.first
        val recentSleep = (lastSleep != null && t - lastSleep <= MICROSLEEP_HOLD_MS) || closedNowMs >= microsleepMs
        val noFace = lastFaceT < 0 || t - lastFaceT > FACE_LOST_MS
        val recentLong = longGlances.any { t - it <= 5_000 }
        val kss = estimateKss(t, perclosLong, meanBlinkLong)
        val attention = when {
            noFace -> Attention.NO_FACE
            recentSleep || (kss ?: 0.0) > KSS_DROWSY -> Attention.DROWSY
            road == null -> Attention.CALIBRATING
            glanceNow >= limitS || recentLong -> Attention.DISTRACTED
            (kss ?: 0.0) > KSS_TIRED -> Attention.TIRED
            isOff -> Attention.GLANCING
            else -> Attention.ATTENTIVE
        }
        // Sleepiness level crossing into red.
        val kssHigh = (kss ?: 0.0) > KSS_DROWSY
        if (kssHigh && !wasKssHigh && t - lastDrowsyT >= DROWSY_QUIET_MS) {
            lastDrowsyT = t; driverEvent(ManeuverType.DROWSY, t - 1_000, t, s.speedKmh, "sleepiness %.1f (KSS)".format(kss))
        }
        wasKssHigh = kssHigh
        val reason = when {
            closedNowMs >= microsleepMs -> "eyes closed %.1f s".format(closedNowMs / 1000.0)
            recentSleep && lastSleep != null -> "microsleep %.0f s ago".format((t - lastSleep) / 1000.0)
            (perclos ?: 0.0) >= PERCLOS_TIRED -> "eyes closed %.0f%% of the last minute".format((perclos ?: 0.0) * 100)
            yawns.size >= YAWNS_TIRED -> "${yawns.size} yawns in 15 min"
            (meanBlink ?: 0.0) >= 300 -> "slow blinks (%.0f ms)".format(meanBlink)
            else -> null
        }
        return DriverState(
            t, attention, s.face, if (s.face && road != null) !isOff else null, closed, glanceNow, longest, offRoad30,
            perclos, blinkRate, meanBlink, sleeps.size + if (closedNowMs >= microsleepMs) 1 else 0, yawOff, pitchOff,
            eyeScore = if (s.face) s.eyeClosed else null, closedLevel = closedLevel, lastMicrosleepAgoS = lastSleep?.let { (t - it) / 1000.0 }, reason = reason,
            yawns15Min = yawns.size, glanceLimitS = limitS, mouthOpen = if (s.face) s.mouthOpen else null, yawning = yawningNow, kss = kss,
            eyeLeft = s.eyeClosedLeft?.takeIf { s.face }, eyeRight = s.eyeClosedRight?.takeIf { s.face },
            closedLevelLeft = levelL, closedLevelRight = levelR,
        ).also { state = it }
    }

    /**
     * What the camera saw from [fromMs] to [toMs] (e.g. the 3 s before a hard brake began).
     * Null if the cabin camera wasn't running then.
     */
    fun look(fromMs: Long, toMs: Long): DriverLook? {
        val span = (toMs - fromMs) / 1000.0
        if (span <= 0 || history.isEmpty() || history.first().t > toMs || history.last().t < fromMs) return null
        val face = timeWhere(fromMs, toMs) { it.face }
        // Longest look away overlapping the window, including the part before it.
        var longest = 0L; var start = -1L
        for (r in history) {
            if (r.t > toMs) break
            if (r.off && start < 0) start = r.t
            if (!r.off && start >= 0) { if (r.t >= fromMs) longest = maxOf(longest, r.t - start); start = -1 }
        }
        if (start >= 0) longest = maxOf(longest, minOf(toMs, history.last().t) - start)
        return DriverLook(timeWhere(fromMs, toMs) { it.off }, longest / 1000.0, timeWhere(fromMs, toMs) { it.closed }, face / span)
    }

    /** The driver's look in the [LOOK_BEFORE_MS] before an event starts, added to the event. */
    fun annotate(e: ManeuverEvent): ManeuverEvent {
        val l = look(e.startMs - LOOK_BEFORE_MS, e.startMs + 300) ?: return e
        val st = state
        val drowsyNow = st != null && st.attention == Attention.DROWSY && kotlin.math.abs(st.timeMs - e.startMs) <= 10_000
        val factor = when {
            e.type == ManeuverType.DISTRACTED || e.type == ManeuverType.DROWSY || e.type == ManeuverType.SIGHTING -> null
            l.faceSeen < 0.5 -> null
            l.eyesClosedS >= 0.5 || drowsyNow -> "drowsy"
            l.longestGlanceS >= 1.0 || l.offRoadS >= 1.0 -> "distracted"
            else -> null
        }
        return e.copy(driverLook = l.summary, driverOffRoadS = l.offRoadS, driverGlanceS = l.longestGlanceS, driverEyesClosedS = l.eyesClosedS, driverFactor = factor)
    }

    /**
     * KSS estimate from the face: a target level from the last few minutes (PERCLOS, blink
     * length, yawns, microsleeps), approached slowly. Sleepiness builds over many minutes:
     * Roberto (Dec 2026): reaching 10 takes at least ~15 min even for a driver who starts very
     * tired, so the level moves toward the target with a ~4 min time constant (capped at 0.45 points a
     * minute: 3 -> 8 in >=11 min of strong signs, -> 10 in >=15) and recovers with a ~2 min time constant. Single microsleeps are reported
     * as Drowsy events on their own, without waiting for the level.
     */
    /**
     * Lowest KSS the microsleeps of the last 5 minutes allow: 1 -> 7, 2 -> 8.3, 3 -> 8.8,
     * 4+ or one of 4 s+ -> 9.3. It holds for a minute after the latest one, then eases off to
     * nothing over the next two (Roberto, Dec 2026: it must come down once the signs stop).
     */
    private fun microsleepFloor(t: Long): Double {
        val recent = sleeps.filter { t - it.first <= 300_000 }
        val shutNow = closedSince >= 0 && reopenedT < 0 && t - closedSince >= microsleepMs
        val n = recent.size + if (shutNow) 1 else 0
        if (n == 0) return 0.0
        val long = recent.any { it.second >= 4_000 } || (closedSince >= 0 && reopenedT < 0 && t - closedSince >= 4_000)
        val peak = when {
            long || n >= 4 -> 9.3
            n == 3 -> 8.8
            n == 2 -> 8.3
            else -> 7.0
        }
        val age = if (shutNow) 0L else t - recent.maxOf { it.first }
        val fade = ((age - FLOOR_HOLD_MS).toDouble() / FLOOR_FADE_MS).coerceIn(0.0, 1.0)
        return KSS_ALERT + (peak - KSS_ALERT) * (1 - fade)
    }

    private fun estimateKss(t: Long, perclos: Double?, meanBlinkMs: Double?): Double? {
        if (perclos == null) return null
        var target = KSS_ALERT
        target += ((perclos - 0.03) / 0.12 * 3.5).coerceIn(0.0, 5.0)
        meanBlinkMs?.let { target += ((it - 200) / 300 * 2.0).coerceIn(0.0, 2.0) }
        // Older yawns and microsleeps count less and less, so the level comes back down.
        target += yawns.sumOf { 1.2 * (1.0 - (t - it) / (15 * 60_000.0)).coerceIn(0.0, 1.0) }.coerceAtMost(3.5)
        target += sleeps.filter { t - it.first <= 300_000 }.sumOf { 1.5 * (1.0 - (t - it.first) / 300_000.0).coerceIn(0.0, 1.0) }.coerceAtMost(4.0)
        target = target.coerceIn(1.0, 10.0)
        val prev = kssSmooth ?: KSS_ALERT
        val dt = if (lastKssT > 0) ((t - lastKssT) / 1000.0).coerceIn(0.0, 2.0) else 0.0
        lastKssT = t
        val tau = if (target > prev) KSS_RISE_S else KSS_FALL_S
        var next = prev + (target - prev) * (dt / (tau + dt))
        // Never faster than ~0.45 points a minute: 3 -> 10 takes at least ~15 min.
        next = next.coerceAtMost(prev + KSS_MAX_RISE_PER_S * dt)
        // Microsleeps are the sure sign: they set a floor at once, whatever the slow build-up
        // says (Roberto, Dec 2026: repeated 2-3 s closures only moved it 3.9 -> 4.3). The level
        // then comes down slowly from there.
        next = maxOf(next, microsleepFloor(t))
        kssSmooth = next
        return next
    }

    /** Seconds within [from, to] where [pred] held, each record counting until the next one (max 0.5 s). */
    private fun timeWhere(from: Long, to: Long, pred: (Rec) -> Boolean): Double {
        var ms = 0L
        var prev: Rec? = null
        for (r in history) {
            val p = prev
            if (p != null && pred(p)) {
                val a = maxOf(p.t, from); val b = minOf(r.t, to, p.t + 500)
                if (b > a) ms += b - a
            }
            prev = r
        }
        return ms / 1000.0
    }

    private fun median(v: List<Double>): Double = v.sorted().let { s -> if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2 }

    companion object {
        /** Eye closure score (face model blendshape, 0..1) taken as closed. Tune with drive logs. */
        const val CLOSED = 0.55
        /** Closed = at least this much above the driver's usual open score (capped at [CLOSED_MAX]). */
        const val CLOSED_ABOVE_OPEN = 0.30
        const val CLOSED_MAX = 0.80
        const val SCORE_N = 300        // ~30 s at 10 frames a second
        /** Drowsy stays on this long after a microsleep. */
        const val MICROSLEEP_HOLD_MS = 30_000L
        const val OFF_DEG = 18.0
        const val ON_DEG = 12.0
        const val DOWN_DEG = 25.0
        const val CAL_KMH = 20.0
        const val CAL_N = 240          // ~60 s at 4 a second
        const val CAL_MIN = 20
        const val MIN_BLINK_MS = 60L
        /** Default. Roberto (Dec 2026): 0.5 s is the textbook microsleep; he prefers 1.5 s to avoid false ones. */
        const val MICROSLEEP_MS = 1_500L
        /** How far the score may fall below the closed level before shut eyes count as open again. */
        const val CLOSED_HYST = 0.15
        const val CLOSED_GAP_MS = 250L
        const val STILL_CLOSED_MS = 2_500L
        /** Distracted / Drowsy events and their alarms only from 20 mph up. */
        const val EVENT_MIN_KMH = 32.2
        /**
         * Look-away limit: the time to drive ~[BLIND_M] m without seeing the road, between 2 s
         * (NHTSA, highway speeds) and 4 s (Roberto, Dec 2026: ~4 s in town). 50 km/h -> 4 s,
         * 100 km/h -> 2 s.
         */
        const val BLIND_M = 55.0
        fun glanceLimitS(speedKmh: Double): Double = if (speedKmh < 5) 4.0 else (BLIND_M / (speedKmh / 3.6)).coerceIn(2.0, 4.0)
        const val DISTRACTED_QUIET_MS = 10_000L
        const val DROWSY_QUIET_MS = 30_000L
        const val YAWN_OPEN = 0.4
        const val YAWN_MS = 1_200L
        const val YAWN_GAP_MS = 400L
        const val KSS_ALERT = 3.0
        /** Bar colors (Roberto): green up to 6, orange past 6, red past 8. */
        const val KSS_TIRED = 6.0
        const val KSS_DROWSY = 8.0
        const val YAWNS_TIRED = 3
        const val FACE_LOST_MS = 2_000L
        const val PERCLOS_MIN_S = 20.0
        const val PERCLOS_TIRED = 0.08
        const val PERCLOS_DROWSY = 0.15
        const val HISTORY_MS = 180_000L
        const val KSS_WINDOW_MS = 180_000L
        const val KSS_RISE_S = 240.0
        const val KSS_FALL_S = 120.0
        const val FLOOR_HOLD_MS = 60_000L
        const val FLOOR_FADE_MS = 120_000L
        const val KSS_MAX_RISE_PER_S = 0.45 / 60
        /** Lowest per-eye "closed" level (display only): the far eye's lids move less on camera. */
        const val EYE_CLOSED_MIN = 0.40
        const val LOOK_BEFORE_MS = 3_000L
    }
}
