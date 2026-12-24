package com.dreyev.vlink.data

import android.content.Context
import com.dreyev.vlink.obd.EngineState
import com.dreyev.vlink.obd.ManeuverDetector
import com.dreyev.vlink.obd.ManeuverEvent
import com.dreyev.vlink.obd.ManeuverSample
import com.dreyev.vlink.obd.VehicleStore
import com.dreyev.vlink.sensors.PhoneMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 1 of the maneuver detector: silent logging, no alerts.
 *
 * Runs by itself: a drive log starts the first time the car goes above 25 km/h and ends when
 * READY goes off for 5 s, after 10 minutes below 15 km/h, or when the app closes. Each drive
 * writes two files, copied to Downloads/dreyev-vlink:
 *  - maneuver-<time>.csv: 20 rows a second (yaw rate, lateral g, steering, speed, signals, GPS,
 *    and the detector's own heading and offset), for tuning;
 *  - maneuvers-<time>.csv: one row per event the detector would have flagged, plus marks.
 */
class ManeuverLogger(
    private val context: Context,
    private val store: VehicleStore,
    private val motion: PhoneMotion,
    private val scope: CoroutineScope,
    /** The road camera, for near misses and camera-seen lane changes (when it runs). */
    private val vision: LiveDetector? = null,
    private val driverCam: DriverCam? = null,
) {
    private var job: Job? = null
    private val pendingMark = MutableStateFlow(false)

    private val _active = MutableStateFlow(false)
    /** True while a drive log is being written. */
    val active: StateFlow<Boolean> = _active
    private val _lastEvent = MutableStateFlow<ManeuverEvent?>(null)
    val lastEvent: StateFlow<ManeuverEvent?> = _lastEvent
    private val _marks = MutableStateFlow(0)
    /** Marks placed in the current drive. */
    val marks: StateFlow<Int> = _marks

    /** An event of the current (or last) drive, and whether the driver objected to it. */
    data class Reviewed(val id: Long, val event: ManeuverEvent, val objected: Boolean = false, val lat: Double? = null, val lon: Double? = null)
    private val _review = MutableStateFlow<List<Reviewed>>(emptyList())
    /** Events of the current drive, or of the last one until the next drive starts. */
    val review: StateFlow<List<Reviewed>> = _review
    private val _live = MutableStateFlow<ManeuverEvent?>(null)
    /** The event to show as a chip right now (for [CHIP_MS] after it is detected). */
    val live: StateFlow<ManeuverEvent?> = _live
    private var liveJob: Job? = null

    private val tuningFile get() = File(context.filesDir, "maneuver-tuning.txt")
    private val feedbackFile get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "maneuver-feedback.csv")
    @Volatile var tuning: com.dreyev.vlink.obd.ManeuverTuning =
        com.dreyev.vlink.obd.ManeuverTuning.decode(runCatching { tuningFile.readText() }.getOrNull()) ?: com.dreyev.vlink.obd.ManeuverTuning()
        private set
    private var currentDetector: ManeuverDetector? = null

    /** Driver says this one is wrong: drop it from the score and make that kind of event stricter. */
    fun objectTo(id: Long) = setObjected(id, true)
    /** "Not right" tapped on the live chip: object to that event and hide the chip. */
    fun rejectLive(e: ManeuverEvent) {
        setObjected(e.startMs, true)
        if (_live.value === e) _live.value = null
    }
    fun undoObjection(id: Long) = setObjected(id, false)

    private fun setObjected(id: Long, on: Boolean) {
        val item = _review.value.firstOrNull { it.id == id } ?: return
        if (item.objected == on) return
        _review.value = _review.value.map { if (it.id == id) it.copy(objected = on) else it }
        val e = item.event
        // Undo steps back by what one objection adds.
        tuning = if (on) tuning.objected(e.type) else diffBack(tuning, tuning.objected(e.type))
        saveTuning()
        scope.launch(Dispatchers.IO) {
            try {
                val f = feedbackFile
                val head = !f.exists()
                f.appendText(
                    (if (head) "time_ms,action,type,side,start_ms,speed_kmh,net_offset_m,peak_lat_g,signaled,fit_t,creep_m,tuning\n" else "") +
                        listOf(
                            System.currentTimeMillis(), if (on) "OBJECT" else "UNDO", e.type.name, e.sideName, e.startMs,
                            "%.0f".format(Locale.US, e.speedKmh), "%.2f".format(Locale.US, e.netOffsetM), "%.3f".format(Locale.US, e.peakLatG),
                            if (e.signaled) 1 else 0, "%.1f".format(Locale.US, e.fitT), "%.2f".format(Locale.US, e.creepM), "\"${tuning.encode()}\"",
                        ).joinToString(",") + "\n",
                )
                Downloads.save(context, f)
            } catch (x: Exception) { AppLog.event("maneuver: feedback not saved: ${x.message}") }
        }
        AppLog.event("maneuver: driver ${if (on) "objected to" else "took back objection on"} ${e.type.label} at ${e.startMs}; thresholds now ${tuning.encode()}")
    }

    /** Undoing an objection: lower the threshold by what one objection raises it (never below defaults). */
    private fun diffBack(cur: com.dreyev.vlink.obd.ManeuverTuning, up: com.dreyev.vlink.obd.ManeuverTuning) = com.dreyev.vlink.obd.ManeuverTuning().let { d ->
        com.dreyev.vlink.obd.ManeuverTuning(
            maxOf(d.laneT, cur.laneT - (up.laneT - cur.laneT)),
            maxOf(d.unsignaledT, cur.unsignaledT - (up.unsignaledT - cur.unsignaledT)),
            maxOf(d.quickT, cur.quickT - (up.quickT - cur.quickT)),
            maxOf(d.abortT, cur.abortT - (up.abortT - cur.abortT)),
            maxOf(d.driftCreepM, cur.driftCreepM - (up.driftCreepM - cur.driftCreepM)),
        )
    }

    /** Kinds flagged in the last drive without an objection ease their thresholds back a little. */
    private fun settleLastDrive() {
        val last = _review.value
        if (last.isEmpty()) return
        val objected = last.filter { it.objected }.map { it.event.type }.toSet()
        last.filter { !it.objected && it.event.type !in objected }.map { it.event.type }.distinct().forEach { tuning = tuning.accepted(it) }
        saveTuning()
    }

    private fun saveTuning() {
        runCatching { tuningFile.writeText(tuning.encode()) }
        currentDetector?.tuning = tuning
    }

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { loop() }
    }

    fun stop() { job?.cancel(); job = null }

    /** "Something happened": a passenger marks this moment so the log can be checked around it. */
    fun mark() { pendingMark.value = true; _marks.value++ }

    private class Drive(val samples: File, val events: File, val w: BufferedWriter, val ev: BufferedWriter, val detector: ManeuverDetector, val nearMiss: com.dreyev.vlink.obd.NearMissDetector)

    private suspend fun loop() {
        var drive: Drive? = null
        var slowSince = 0L
        var offSince = 0L
        try {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
                // Cabin camera events (distracted, drowsy): logged with the drive, or only shown.
                while (true) {
                    val de = driverEvents.poll() ?: break
                    val d = drive
                    if (d != null) write(d, de)
                    else {
                        // A sighting belongs in the events list even with no drive log running.
                        if (de.type == com.dreyev.vlink.obd.ManeuverType.SIGHTING) _review.value = _review.value + Reviewed(de.startMs, de)
                        showLive(de)
                    }
                }
                val s = store.state.value
                val speedR = s.speedKmh?.takeIf { now - it.timeMs < 3_000 }
                val gps = s.gps?.takeIf { now - it.timeMs < 3_000 }?.value
                val speed = speedR?.value ?: gps?.speedKmh
                val ready = s.engine?.takeIf { now - it.timeMs < 5_000 }?.value

                if (drive == null) {
                    if (speed != null && speed >= START_KMH) {
                        drive = open(now)
                        slowSince = 0L; offSince = 0L
                    }
                } else {
                    slowSince = if (speed == null || speed < SLOW_KMH) (if (slowSince == 0L) now else slowSince) else 0L
                    offSince = if (ready == EngineState.OFF) (if (offSince == 0L) now else offSince) else 0L
                    val end = (offSince != 0L && now - offSince > 5_000) || (slowSince != 0L && now - slowSince > 10 * 60_000)
                    if (end) { close(drive, "drive ended"); drive = null }
                }

                drive?.let { d ->
                    val other = motion.takeOtherAxisPeak()
                    val steer = s.steeringDeg?.takeIf { now - it.timeMs < 2_000 }
                    val mark = pendingMark.value.also { if (it) pendingMark.value = false }
                    val sample = ManeuverSample(
                        timeMs = now,
                        yawDps = motion.yawDps,
                        latG = motion.latG,
                        speedKmh = speed,
                        steerDeg = steer?.value,
                        steerTimeMs = steer?.timeMs,
                        turnLeft = s.turnLeft?.value == true,
                        turnRight = s.turnRight?.value == true,
                        headingDeg = gps?.headingDeg?.takeIf { (gps.speedKmh ?: 0.0) > 20 },
                        phoneMoving = other > PHONE_MOVED_DPS,
                    )
                    recordFix()
                    // Road camera view, if it is running and the frame is recent.
                    val frame = vision?.frame?.value?.takeIf { now - it.timeMs < 700 }
                    val road = frame?.roadView()
                    d.detector.add(sample)
                    d.nearMiss.add(
                        com.dreyev.vlink.obd.NearMissSample(
                            now, speed, motion.longG, motion.yawDps, sample.turnLeft, sample.turnRight, sample.phoneMoving, road,
                        ),
                    )
                    val dbg = d.detector.lastDebug
                    fun f(v: Double?, digits: Int = 3) = v?.let { "%.${digits}f".format(Locale.US, it) } ?: ""
                    d.w.write(
                        listOf(
                            now.toString(), f(speed, 1), speedR?.tag ?: (if (gps != null) "GPS" else ""), f(motion.yawDps), f(motion.latG),
                            f(motion.longG), f(motion.vertG), f(other, 1), f(steer?.value, 1), steer?.let { (now - it.timeMs).toString() } ?: "",
                            if (sample.turnLeft) "1" else "0", if (sample.turnRight) "1" else "0", f(gps?.headingDeg, 1), f(gps?.lat, 6), f(gps?.lon, 6),
                            f(s.brakePressureBar?.value, 1), if (mark) "1" else "0",
                            dbg?.timeMs?.toString() ?: "", f(dbg?.roadDps), f(dbg?.driverDps), f(dbg?.psiDeg), f(dbg?.yM, 2),
                            frame?.let { (now - it.timeMs).toString() } ?: "", f(road?.laneOffsetM, 2), road?.leadLabel ?: "", f(road?.leadDistanceM, 1), f(road?.leadTtcS, 2),
                        ).joinToString(",") + driverColumns(now),
                    )
                    d.w.newLine()
                    if (mark) {
                        val row = MutableList(35) { "" }
                        row[0] = now.toString(); row[1] = "MARK"; row[18] = f(gps?.lat, 6); row[19] = f(gps?.lon, 6)
                        d.ev.write(row.joinToString(",")); d.ev.newLine(); d.ev.flush()
                        AppLog.event("maneuver: passenger mark")
                    }
                }
                // 20 Hz, aligned to wall time so rows are evenly spaced.
                delay(STEP_MS - (System.currentTimeMillis() % STEP_MS))
            }
        } finally {
            drive?.let { close(it, "app closed") }
        }
    }

    /** Cabin camera columns: the last face numbers if fresh (under 500 ms), else blanks. */
    private fun driverColumns(now: Long): String {
        fun f(v: Double?, digits: Int = 1) = v?.let { "%.${digits}f".format(Locale.US, it) } ?: ""
        val s = driverCam?.last?.value?.takeIf { now - it.timeMs < 500 }
        val st = driverCam?.state?.value?.takeIf { now - it.timeMs < 500 }
        if (s == null) return ",,,,,,,,,,,"
        return "," + listOf(
            if (s.face) "1" else "0", f(s.headYawDeg), f(s.headPitchDeg), f(s.gazeYawDeg), f(s.gazePitchDeg), f(s.eyeClosed, 2),
            f(st?.yawOffDeg), f(st?.pitchOffDeg), st?.attention?.name ?: "", f(s.headRollDeg), f(s.mouthOpen, 2),
        ).joinToString(",")
    }

    private fun open(now: Long): Drive {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "maneuvers").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val samples = File(dir, "maneuver-$stamp.csv")
        val events = File(dir, "maneuvers-$stamp.csv")
        val w = samples.bufferedWriter()
        w.write(
            "time_ms,speed_kmh,speed_src,yaw_dps,lat_g,long_g,vert_g,phone_rot_dps,steer_deg,steer_age_ms,turn_l,turn_r," +
                "gps_heading,lat,lon,brake_bar,mark,det_time_ms,road_dps,driver_dps,psi_deg,y_m,cam_age_ms,lane_off_m,lead,lead_m,lead_ttc_s," +
                "drv_face,drv_head_yaw,drv_head_pitch,drv_gaze_yaw,drv_gaze_pitch,drv_eyes_closed,drv_yaw_off,drv_pitch_off,drv_attention,drv_head_roll,drv_mouth\n",
        )
        val ev = events.bufferedWriter()
        ev.write(
            "time_ms,type,side,start_ms,end_ms,duration_s,speed_kmh,net_offset_m,peak_offset_m,peak_heading_deg,peak_lat_g," +
                "peak_jerk_gps,signaled,wrong_signal,creep_m,creep_steer_dps,steer_reversals,busy_after_ratio,lat,lon,mismatch_pct,merged,fit_t," +
                "peak_decel_g,min_ttc_s,min_headway_s,min_dist_m,lead,lane_crossed,lateral_mps,swerved,driver_look,driver_off_road_s,driver_glance_s,driver_eyes_closed_s,note,photo\n",
        )
        lateinit var drive: Drive
        lateinit var nearMiss: com.dreyev.vlink.obd.NearMissDetector
        // Gyro events get what the camera saw (lane line crossed, gap ahead) before they are shown.
        val detector = ManeuverDetector { e -> write(drive, nearMiss.annotate(e)) }
        // Every event also gets where the driver was looking just before (cabin camera, if on).
        nearMiss = com.dreyev.vlink.obd.NearMissDetector { e -> write(drive, e) }
        nearMiss.trace = { AppLog.event("maneuver: $it") }
        detector.trace = { AppLog.event("maneuver: $it") }
        detector.tuning = tuning
        currentDetector = detector
        settleLastDrive()
        _review.value = emptyList()
        drive = Drive(samples, events, w, ev, detector, nearMiss)
        _active.value = true
        _marks.value = 0
        AppLog.event("maneuver log started: ${samples.name}" + if (!motion.hasGyro) " (no gyroscope on this phone!)" else "")
        return drive
    }

    private val driverEvents = java.util.concurrent.ConcurrentLinkedQueue<ManeuverEvent>()

    /** A cabin camera event (any thread). */
    fun reportDriver(e: ManeuverEvent) {
        driverEvents.add(e)
        AppLog.event("driver event: ${e.type.label}, ${e.driverLook}")
    }

    /** A watch-task match: into the events list (with the drive log, or shown only). */
    fun reportSighting(e: ManeuverEvent) {
        driverEvents.add(e)
        AppLog.event("sighting: ${e.note} (${e.sideName})")
    }

    private fun showLive(e: ManeuverEvent) {
        _live.value = e
        liveJob?.cancel()
        liveJob = scope.launch { kotlinx.coroutines.delay(CHIP_MS); if (_live.value === e) _live.value = null }
    }

    /** Called for every detected event (the app saves a camera clip around it when enabled). */
    var onEvent: (ManeuverEvent) -> Unit = {}

    private fun write(d: Drive, ev: ManeuverEvent) {
        val fromCabin = ev.type == com.dreyev.vlink.obd.ManeuverType.DISTRACTED || ev.type == com.dreyev.vlink.obd.ManeuverType.DROWSY ||
            ev.type == com.dreyev.vlink.obd.ManeuverType.SIGHTING
        val e = if (fromCabin) ev else driverCam?.takeIf { it.running.value }?.let { c -> try { synchronized(c.monitor) { c.monitor.annotate(ev) } } catch (_: Exception) { ev } } ?: ev
        try { onEvent(e) } catch (x: Exception) { AppLog.error("maneuver: onEvent failed", x) }
        _lastEvent.value = e
        recordFix()
        // Pinned where the maneuver was halfway through.
        val mid = gpsAt((e.startMs + e.endMs) / 2)
        _review.value = _review.value + Reviewed(e.startMs, e, lat = mid?.first, lon = mid?.second)
        // Following too close is a pattern for the trip summary, not a live alert.
        if (e.type != com.dreyev.vlink.obd.ManeuverType.TAILGATING) {
            _live.value = e
            liveJob?.cancel()
            liveJob = scope.launch { kotlinx.coroutines.delay(CHIP_MS); if (_live.value === e) _live.value = null }
        }
        val where = gpsAt(e.startMs)
        fun f(v: Double?, digits: Int = 2) = v?.let { "%.${digits}f".format(Locale.US, it) } ?: ""
        d.ev.write(
            listOf(
                System.currentTimeMillis().toString(), e.type.name, e.sideName, e.startMs.toString(), e.endMs.toString(), f(e.durationS, 1),
                f(e.speedKmh, 0), f(e.netOffsetM), f(e.peakOffsetM), f(e.peakHeadingDeg, 1), f(e.peakLatG, 3), f(e.peakJerkGps),
                if (e.signaled) "1" else "0", if (e.wrongSignal) "1" else "0", f(e.creepM), f(e.creepSteerRateDps, 1), e.steerReversals.toString(),
                f(e.busyAfterRatio), f(where?.first, 6), f(where?.second, 6), f(e.mismatchPct, 0), e.merged.toString(), f(e.fitT, 1),
                f(e.peakDecelG), f(e.minTtcS), f(e.minHeadwayS), f(e.minDistanceM, 1), e.leadLabel ?: "",
                e.laneCrossed?.let { if (it) "1" else "0" } ?: "", f(e.lateralMps), if (e.swerved) "1" else "0",
                e.driverLook ?: "", f(e.driverOffRoadS), f(e.driverGlanceS), f(e.driverEyesClosedS),
                e.note?.replace(",", ";")?.replace("\n", " ") ?: "", e.photo?.substringAfterLast('/') ?: "",
            ).joinToString(","),
        )
        d.ev.newLine(); d.ev.flush()
        AppLog.event(
            "maneuver: ${e.type.label}, ${e.sideName}, %.1f s, %.0f km/h, offset %.1f m, %.2f g%s".format(
                Locale.US, e.durationS, e.speedKmh, e.netOffsetM, e.peakLatG, if (e.needsReview) " (review)" else "",
            ),
        )
    }

    // Recent GPS fixes, so an event (reported a few seconds late) is placed where it happened.
    private val fixes = ArrayDeque<Triple<Long, Double, Double>>()
    private fun recordFix() {
        val s = store.state.value.gps ?: return
        if (fixes.isEmpty() || fixes.last().first != s.timeMs) fixes.addLast(Triple(s.timeMs, s.value.lat, s.value.lon))
        while (fixes.size > 120) fixes.removeFirst()
    }

    private fun gpsAt(t: Long): Pair<Double, Double>? {
        return fixes.lastOrNull { it.first <= t }?.let { it.second to it.third } ?: fixes.firstOrNull()?.let { it.second to it.third }
    }

    private fun close(d: Drive, why: String) {
        try { d.detector.finish() } catch (e: Exception) { AppLog.event("maneuver: finish failed: ${e.message}") }
        try { d.nearMiss.finish() } catch (e: Exception) { AppLog.event("maneuver: near-miss finish failed: ${e.message}") }
        try { d.w.close() } catch (_: Exception) {}
        try { d.ev.close() } catch (_: Exception) {}
        _active.value = false
        currentDetector = null
        val n = d.detector.events.size
        AppLog.event("maneuver log closed ($why): $n events" + d.detector.events.groupingBy { it.type.name }.eachCount().let { if (it.isEmpty()) "" else " $it" })
        Downloads.save(context, d.samples)
        Downloads.save(context, d.events)
        // The app log has every detection and skip reason; put today's copy next to the drive files.
        AppLog.latest(context)?.let { Downloads.save(context, it, "text/plain") }
    }

    companion object {
        const val STEP_MS = 50L
        /** Low enough for city streets, where most near misses happen. */
        const val START_KMH = 25.0
        const val SLOW_KMH = 15.0
        const val PHONE_MOVED_DPS = 25.0
        const val CHIP_MS = 10_000L
    }
}
