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
 * Runs by itself: a drive log starts the first time the car goes above 40 km/h and ends when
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

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { loop() }
    }

    fun stop() { job?.cancel(); job = null }

    /** "Something happened": a passenger marks this moment so the log can be checked around it. */
    fun mark() { pendingMark.value = true; _marks.value++ }

    private class Drive(val samples: File, val events: File, val w: BufferedWriter, val ev: BufferedWriter, val detector: ManeuverDetector)

    private suspend fun loop() {
        var drive: Drive? = null
        var slowSince = 0L
        var offSince = 0L
        try {
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                val now = System.currentTimeMillis()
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
                    d.detector.add(sample)
                    val dbg = d.detector.lastDebug
                    fun f(v: Double?, digits: Int = 3) = v?.let { "%.${digits}f".format(Locale.US, it) } ?: ""
                    d.w.write(
                        listOf(
                            now.toString(), f(speed, 1), speedR?.tag ?: (if (gps != null) "GPS" else ""), f(motion.yawDps), f(motion.latG),
                            f(motion.longG), f(motion.vertG), f(other, 1), f(steer?.value, 1), steer?.let { (now - it.timeMs).toString() } ?: "",
                            if (sample.turnLeft) "1" else "0", if (sample.turnRight) "1" else "0", f(gps?.headingDeg, 1), f(gps?.lat, 6), f(gps?.lon, 6),
                            f(s.brakePressureBar?.value, 1), if (mark) "1" else "0",
                            dbg?.timeMs?.toString() ?: "", f(dbg?.roadDps), f(dbg?.driverDps), f(dbg?.psiDeg), f(dbg?.yM, 2),
                        ).joinToString(","),
                    )
                    d.w.newLine()
                    if (mark) {
                        val row = MutableList(23) { "" }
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

    private fun open(now: Long): Drive {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "maneuvers").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        val samples = File(dir, "maneuver-$stamp.csv")
        val events = File(dir, "maneuvers-$stamp.csv")
        val w = samples.bufferedWriter()
        w.write(
            "time_ms,speed_kmh,speed_src,yaw_dps,lat_g,long_g,vert_g,phone_rot_dps,steer_deg,steer_age_ms,turn_l,turn_r," +
                "gps_heading,lat,lon,brake_bar,mark,det_time_ms,road_dps,driver_dps,psi_deg,y_m\n",
        )
        val ev = events.bufferedWriter()
        ev.write(
            "time_ms,type,side,start_ms,end_ms,duration_s,speed_kmh,net_offset_m,peak_offset_m,peak_heading_deg,peak_lat_g," +
                "peak_jerk_gps,signaled,wrong_signal,creep_m,creep_steer_dps,steer_reversals,busy_after_ratio,lat,lon,mismatch_pct,merged,fit_t\n",
        )
        lateinit var drive: Drive
        val detector = ManeuverDetector { e -> write(drive, e) }
        detector.trace = { AppLog.event("maneuver: $it") }
        drive = Drive(samples, events, w, ev, detector)
        _active.value = true
        _marks.value = 0
        AppLog.event("maneuver log started: ${samples.name}" + if (!motion.hasGyro) " (no gyroscope on this phone!)" else "")
        return drive
    }

    private fun write(d: Drive, e: ManeuverEvent) {
        _lastEvent.value = e
        val where = gpsAt(e.startMs)
        fun f(v: Double?, digits: Int = 2) = v?.let { "%.${digits}f".format(Locale.US, it) } ?: ""
        d.ev.write(
            listOf(
                System.currentTimeMillis().toString(), e.type.name, e.sideName, e.startMs.toString(), e.endMs.toString(), f(e.durationS, 1),
                f(e.speedKmh, 0), f(e.netOffsetM), f(e.peakOffsetM), f(e.peakHeadingDeg, 1), f(e.peakLatG, 3), f(e.peakJerkGps),
                if (e.signaled) "1" else "0", if (e.wrongSignal) "1" else "0", f(e.creepM), f(e.creepSteerRateDps, 1), e.steerReversals.toString(),
                f(e.busyAfterRatio), f(where?.first, 6), f(where?.second, 6), f(e.mismatchPct, 0), e.merged.toString(), f(e.fitT, 1),
            ).joinToString(","),
        )
        d.ev.newLine(); d.ev.flush()
        AppLog.event(
            "maneuver: ${e.type.label}, ${e.sideName}, %.1f s, %.0f km/h, offset %.1f m, %.2f g%s".format(
                Locale.US, e.durationS, e.speedKmh, e.netOffsetM, e.peakLatG, if (e.needsReview) " (review)" else "",
            ),
        )
    }

    // Recent GPS fixes, so an event (reported ~20 s late) is placed where it started.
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
        try { d.w.close() } catch (_: Exception) {}
        try { d.ev.close() } catch (_: Exception) {}
        _active.value = false
        val n = d.detector.events.size
        AppLog.event("maneuver log closed ($why): $n events" + d.detector.events.groupingBy { it.type.name }.eachCount().let { if (it.isEmpty()) "" else " $it" })
        Downloads.save(context, d.samples)
        Downloads.save(context, d.events)
        // The app log has every detection and skip reason; put today's copy next to the drive files.
        AppLog.latest(context)?.let { Downloads.save(context, it, "text/plain") }
    }

    companion object {
        const val STEP_MS = 50L
        const val START_KMH = 40.0
        const val SLOW_KMH = 15.0
        const val PHONE_MOVED_DPS = 25.0
    }
}
